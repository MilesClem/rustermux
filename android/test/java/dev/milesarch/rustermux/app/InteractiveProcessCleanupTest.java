package dev.milesarch.rustermux.app;

import android.app.Application;
import android.system.OsConstants;

import dev.milesarch.rustermux.process.LaunchSpec;
import dev.milesarch.rustermux.process.NativeProcess;
import dev.milesarch.rustermux.process.ProcessLaunchException;
import dev.milesarch.rustermux.process.PtyProcess;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34,
    shadows = InteractiveProcessCleanupTest.FailedChild.class)
public class InteractiveProcessCleanupTest {
    @Test
    public void detachedFailedStartupRetainsItsSlotUntilTheDirectChildIsReaped() throws Exception {
        InteractiveProcessBudget budget = new InteractiveProcessBudget(1);
        InteractiveProcessBudget.Lease lease = budget.tryAcquire();
        assertNotNull(lease);
        CountDownLatch startupFinished = new CountDownLatch(1);
        CountDownLatch resourcesReleased = new CountDownLatch(1);
        AtomicReference<Exception> startupFailure = new AtomicReference<>();
        AtomicInteger callbacks = new AtomicInteger();

        PtyProcess owner = new PtyProcess(new PtyProcess.Geometry(80, 24, 8, 16), event -> {
            event.run();
            return true;
        }, new PtyProcess.Listener() {
            @Override
            public void onStartup(Exception failure) {
                startupFailure.set(failure);
                callbacks.incrementAndGet();
                startupFinished.countDown();
            }

            @Override public void onOutputAvailable() { callbacks.incrementAndGet(); }
            @Override public void onTransportClosed() { callbacks.incrementAndGet(); }
            @Override public void onExit(NativeProcess.ExitStatus status) { callbacks.incrementAndGet(); }
        }, () -> {
            lease.close();
            resourcesReleased.countDown();
        });

        owner.start(() -> new LaunchSpec(LaunchSpec.Interaction.PTY, "/missing", "sh", List.of(), Map.of(), "/"));
        try {
            assertTrue(startupFinished.await(5, TimeUnit.SECONDS));
            assertTrue(startupFailure.get() instanceof ProcessLaunchException);
            assertEquals(OsConstants.ENOENT, ((ProcessLaunchException) startupFailure.get()).getErrno());
            assertTrue(FailedChild.waiting.await(5, TimeUnit.SECONDS));

            owner.detachListener();
            PtyProcess.Snapshot pending = owner.snapshot();
            assertEquals(PtyProcess.State.START_FAILED, pending.state());
            assertEquals(PtyProcess.Transport.NOT_OPEN, pending.transport());
            assertEquals(PtyProcess.Child.CHILD_REAP_PENDING, pending.child());
            assertEquals(0, FailedChild.reaps.get());
            assertEquals(1, resourcesReleased.getCount());
            assertNull(budget.tryAcquire());
        } finally {
            FailedChild.allowExit.countDown();
        }

        assertTrue(resourcesReleased.await(5, TimeUnit.SECONDS));
        assertEquals(PtyProcess.Child.CHILD_REAPED, owner.snapshot().child());
        assertEquals(1, FailedChild.reaps.get());
        assertEquals(1, callbacks.get());
        assertTrue(budget.isIdle());
    }

    @Implements(className = "dev.milesarch.rustermux.process.JNI", isInAndroidSdk = false)
    public static class FailedChild {
        static final CountDownLatch waiting = new CountDownLatch(1);
        static final CountDownLatch allowExit = new CountDownLatch(1);
        static final AtomicInteger reaps = new AtomicInteger();

        @Implementation
        protected static void __staticInitializer__() {}

        @Implementation
        protected static int spawn(byte[] command, byte[] cwd, byte[][] arguments, byte[][] environment,
                                   int[] result, int rows, int columns, int cellWidth, int cellHeight) {
            result[0] = 42;
            result[1] = 10; // execve
            result[2] = OsConstants.ENOENT;
            return -1;
        }

        @Implementation
        protected static int observeExit(int pid) {
            waiting.countDown();
            try {
                return allowExit.await(5, TimeUnit.SECONDS) ? 0 : -OsConstants.ETIMEDOUT;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return -OsConstants.EINTR;
            }
        }

        @Implementation
        protected static int reap(int pid, int[] status) {
            reaps.incrementAndGet();
            status[0] = 127;
            return 0;
        }
    }
}
