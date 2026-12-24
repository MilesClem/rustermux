package dev.milesarch.rustermux.app;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/** Application-scoped admission for PTY creation and direct-child cleanup. */
final class InteractiveProcessBudget {
    private final Semaphore slots;
    private final int capacity;

    InteractiveProcessBudget(int capacity) {
        slots = new Semaphore(capacity);
        this.capacity = capacity;
    }

    Lease tryAcquire() {
        return slots.tryAcquire() ? new Lease() : null;
    }

    boolean isIdle() {
        return slots.availablePermits() == capacity;
    }

    final class Lease implements AutoCloseable {
        private final AtomicBoolean released = new AtomicBoolean();

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) slots.release();
        }
    }
}
