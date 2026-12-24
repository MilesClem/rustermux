package dev.milesarch.rustermux.shared.shell.command.runner.app;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BackgroundWorkersTest {
    @Test
    public void rejectsQueuedWorkUntilAdmittedWorkersFinish() throws InterruptedException {
        BackgroundWorkers workers = new BackgroundWorkers(2);
        CountDownLatch running = new CountDownLatch(2);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(2);
        Runnable task = () -> {
            running.countDown();
            try {
                finish.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                returned.countDown();
            }
        };
        try {
            assertTrue(workers.tryExecute(task));
            assertTrue(workers.tryExecute(task));
            assertTrue(running.await(5, TimeUnit.SECONDS));
            assertEquals(2, workers.activeCount());
            assertFalse(workers.tryExecute(() -> {}));
        } finally {
            finish.countDown();
        }
        assertTrue(returned.await(5, TimeUnit.SECONDS));
    }
}
