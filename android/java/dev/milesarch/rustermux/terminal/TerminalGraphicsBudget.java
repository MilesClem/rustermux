package dev.milesarch.rustermux.terminal;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Set;

/** Process-wide accounting for bitmap allocations used by the terminal. */
final class TerminalGraphicsBudget {
    static final int MIB = 1024 * 1024;
    static final TerminalGraphicsBudget APPLICATION = new TerminalGraphicsBudget(48 * MIB, 24 * MIB, 1024);

    private final int retainedLimit;
    private final int temporaryLimit;
    private final int retainedCountLimit;
    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final Set<Charge> live = new HashSet<>();

    private int retainedBytes;
    private int temporaryBytes;
    private int retainedCount;

    TerminalGraphicsBudget(int retainedLimit, int temporaryLimit, int retainedCountLimit) {
        this.retainedLimit = retainedLimit;
        this.temporaryLimit = temporaryLimit;
        this.retainedCountLimit = retainedCountLimit;
    }

    /** Charge a new backing store while its previous copy is still live. */
    synchronized boolean reserveTemporary(int bytes) {
        collect();
        if (bytes <= 0 || bytes > temporaryLimit - temporaryBytes) return false;
        temporaryBytes += bytes;
        return true;
    }

    synchronized Charge track(Object owner, int bytes) {
        Charge charge = new Charge(owner, bytes, collected);
        live.add(charge);
        return charge;
    }

    synchronized void releaseReservation(int bytes) {
        temporaryBytes -= bytes;
    }

    synchronized boolean retain(Charge charge) {
        collect();
        if (retainedCount >= retainedCountLimit || charge.bytes > retainedLimit - retainedBytes) return false;
        charge.retained = true;
        temporaryBytes -= charge.bytes;
        retainedBytes += charge.bytes;
        retainedCount++;
        return true;
    }

    synchronized void release(Charge charge) {
        if (!live.remove(charge)) return;
        if (charge.retained) {
            retainedBytes -= charge.bytes;
            retainedCount--;
        } else {
            temporaryBytes -= charge.bytes;
        }
        charge.clear();
    }

    private void collect() {
        Charge charge;
        while ((charge = (Charge) collected.poll()) != null) release(charge);
    }

    /** A previously rendered bitmap stays charged while its Java bitmap remains reachable. */
    static final class Charge extends WeakReference<Object> {
        final int bytes;
        boolean retained;

        private Charge(Object owner, int bytes, ReferenceQueue<Object> queue) {
            super(owner, queue);
            this.bytes = bytes;
        }
    }
}
