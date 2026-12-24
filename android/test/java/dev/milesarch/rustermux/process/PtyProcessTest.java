package dev.milesarch.rustermux.process;

import org.junit.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PtyProcessTest {
    @Test
    public void cancellationDuringPreparationReportsStartupAndReleasesExactlyOnce() throws Exception {
        checkCancellationBeforeSpawn(process -> assertEquals(PtyProcess.Termination.ACCEPTED, process.terminate(true)));
    }

    @Test
    public void closingTransportDuringPreparationPreventsPtyAdoption() throws Exception {
        checkCancellationBeforeSpawn(PtyProcess::closeTransport);
    }

    private static void checkCancellationBeforeSpawn(Consumer<PtyProcess> cancel) throws Exception {
        var preparing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        var startupFailure = new AtomicReference<Exception>();
        var events = new AtomicInteger();
        var process = new PtyProcess(new PtyProcess.Geometry(80, 24, 8, 16), event -> {
            event.run();
            return true;
        }, new PtyProcess.Listener() {
            @Override public void onStartup(Exception failure) {
                startupFailure.set(failure);
                events.incrementAndGet();
            }
            @Override public void onOutputAvailable() {}
            @Override public void onTransportClosed() {}
            @Override public void onExit(NativeProcess.ExitStatus status) { events.incrementAndGet(); }
        }, released::countDown);

        process.start(() -> {
            preparing.countDown();
            try {
                if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("Preparation wait timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            return new LaunchSpec(LaunchSpec.Interaction.PTY, "/bin/sh", "sh", List.of(), Map.of(), "/");
        });

        try {
            assertTrue(preparing.await(5, TimeUnit.SECONDS));
            cancel.accept(process);
            assertEquals(PtyProcess.State.TERMINATION_REQUESTED, process.snapshot().state());
        } finally {
            resume.countDown();
        }
        assertTrue(released.await(5, TimeUnit.SECONDS));
        assertTrue(startupFailure.get() instanceof ProcessLaunchException);
        assertEquals(1, events.get());
        assertEquals(PtyProcess.State.START_FAILED, process.snapshot().state());
        assertEquals(PtyProcess.Child.NOT_CREATED, process.snapshot().child());
        assertEquals(PtyProcess.Transport.NOT_OPEN, process.snapshot().transport());
    }
}
