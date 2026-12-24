package dev.milesarch.rustermux.shared.shell.command.runner.app;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Direct admission to a fixed number of background child owners. */
final class BackgroundWorkers {
    private final ThreadPoolExecutor workers;
    private int active;

    BackgroundWorkers(int maximum) {
        workers = new ThreadPoolExecutor(0, maximum, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
            task -> new Thread(task, "background-command"));
    }

    synchronized boolean tryExecute(Runnable command) {
        try {
            workers.execute(() -> {
                try {
                    command.run();
                } finally {
                    synchronized (this) {
                        active--;
                    }
                }
            });
            active++;
            return true;
        } catch (RejectedExecutionException full) {
            return false;
        }
    }

    synchronized int activeCount() {
        return active;
    }
}
