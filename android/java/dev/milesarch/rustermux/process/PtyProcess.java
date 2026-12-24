package dev.milesarch.rustermux.process;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Logger;

/** Owns one PTY and its direct child independently of the listener's lifetime. */
public final class PtyProcess {
    public enum State { STARTING, RUNNING, TERMINATION_REQUESTED, EXITED, START_FAILED }
    public enum Transport { NOT_OPEN, PTY_OPEN, PTY_CLOSING, PTY_CLOSED }
    public enum Child { NOT_CREATED, CHILD_REAP_PENDING, CHILD_REAPED, CHILD_NO_LONGER_WAITABLE }
    public enum Termination { ACCEPTED, ALREADY_EXITED, PERMISSION_DENIED, UNAVAILABLE, CLEANUP_PENDING }

    public static final class Snapshot {
        private final State state;
        private final Transport transport;
        private final Child child;
        private final int pid;
        private final NativeProcess.ExitStatus exitStatus;

        public Snapshot(State state, Transport transport, Child child, int pid, NativeProcess.ExitStatus exitStatus) {
            this.state = state;
            this.transport = transport;
            this.child = child;
            this.pid = pid;
            this.exitStatus = exitStatus;
        }

        public State state() { return state; }

        public Transport transport() { return transport; }

        public Child child() { return child; }

        public int pid() { return pid; }

        public NativeProcess.ExitStatus exitStatus() { return exitStatus; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Snapshot that)) return false;
            return Objects.equals(state, that.state) && Objects.equals(transport, that.transport) && Objects.equals(child, that.child) && Objects.equals(pid, that.pid) && Objects.equals(exitStatus, that.exitStatus);
        }

        @Override public int hashCode() { return Objects.hash(state, transport, child, pid, exitStatus); }

        @Override public String toString() {
            return "Snapshot[" + "state=" + state + ", " + "transport=" + transport + ", " + "child=" + child + ", " + "pid=" + pid + ", " + "exitStatus=" + exitStatus + "]";
        }
    }
    public static final class Geometry {
        private final int columns;
        private final int rows;
        private final int cellWidth;
        private final int cellHeight;

        public Geometry(int columns, int rows, int cellWidth, int cellHeight) {
            if (columns < 1 || columns > 65535 || rows < 1 || rows > 65535 || cellWidth < 1 || cellHeight < 1) {
                throw new IllegalArgumentException("Invalid PTY geometry");
            }
            this.columns = columns;
            this.rows = rows;
            this.cellWidth = cellWidth;
            this.cellHeight = cellHeight;
        }

        public int columns() { return columns; }

        public int rows() { return rows; }

        public int cellWidth() { return cellWidth; }

        public int cellHeight() { return cellHeight; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Geometry that)) return false;
            return columns == that.columns && rows == that.rows && cellWidth == that.cellWidth
                && cellHeight == that.cellHeight;
        }

        @Override public int hashCode() { return Objects.hash(columns, rows, cellWidth, cellHeight); }

        @Override public String toString() {
            return "Geometry[columns=" + columns + ", rows=" + rows + ", cellWidth=" + cellWidth
                + ", cellHeight=" + cellHeight + "]";
        }
    }

    @FunctionalInterface
    public interface Preparation {
        LaunchSpec prepare() throws IOException;
    }

    /** Events are submitted to the supplied serial dispatcher. A null startup failure indicates native adoption. */
    public interface Listener {
        void onStartup(Exception failure);
        void onOutputAvailable();
        void onTransportClosed();
        void onExit(NativeProcess.ExitStatus status);
    }

    public static final int OUTPUT_CAPACITY = 64 * 1024;
    private static final int INPUT_CAPACITY = 1024 * 1024;
    private static final int IO_CHUNK = 4096;
    private static final int POLL_MILLIS = 100;
    private static final int EXIT_DRAIN_MILLIS = 500;
    private static final Logger LOG = Logger.getLogger(PtyProcess.class.getName());

    private final ByteQueue input = new ByteQueue(INPUT_CAPACITY);
    private final ByteQueue output = new ByteQueue(OUTPUT_CAPACITY);
    private final AtomicBoolean outputNoticePending = new AtomicBoolean();
    private final Predicate<Runnable> dispatcher;
    private final Runnable onResourcesReleased;
    private volatile Listener listener;
    private State state = State.STARTING;
    private Transport transport = Transport.NOT_OPEN;
    private Child child = Child.NOT_CREATED;
    private NativeProcess.ExitStatus exitStatus;
    private Geometry geometry;
    private boolean started;
    private boolean startupReported;
    private boolean resourcesReported;
    private boolean signalDelivered;
    private volatile boolean transportStopping;
    private volatile int pid;
    private ParcelFileDescriptor master;
    private int borrowers;

    public PtyProcess(Geometry geometry, Predicate<Runnable> dispatcher, Listener listener, Runnable onResourcesReleased) {
        this.geometry = Objects.requireNonNull(geometry);
        this.dispatcher = Objects.requireNonNull(dispatcher);
        this.listener = Objects.requireNonNull(listener);
        this.onResourcesReleased = Objects.requireNonNull(onResourcesReleased);
    }

    public void start(Preparation preparation) {
        Objects.requireNonNull(preparation);
        synchronized (this) {
            if (started) throw new IllegalStateException("Process already started");
            started = true;
        }
        try {
            new Thread(() -> run(preparation), "PTY owner").start();
        } catch (RuntimeException failure) {
            reportStartupFailure(failure);
            releaseIfFinished();
        }
    }

    private void run(Preparation preparation) {
        int[] created = new int[3];
        int[] waited = new int[1];
        int descriptor;
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch readerFinished = new CountDownLatch(1);
        CountDownLatch ioFinished = new CountDownLatch(2);
        try {
            checkStartupCancellation();
            LaunchSpec launch = preparation.prepare();
            if (launch.interaction() != LaunchSpec.Interaction.PTY) {
                throw new IllegalArgumentException("Interactive launch requires PTY input");
            }
            LaunchSpec.Encoded encoded = launch.encode();
            checkStartupCancellation();
            Geometry size;
            synchronized (this) {
                size = geometry;
            }
            descriptor = JNI.spawn(encoded.executable(), encoded.directory(), encoded.argv(), encoded.envp(), created,
                size.rows(), size.columns(), size.cellWidth(), size.cellHeight());
            if (descriptor < 0) throw new ProcessLaunchException(created[1], created[2]);
        } catch (IOException | RuntimeException failure) {
            finishFailedStartup(failure, created[0], waited);
            return;
        } catch (LinkageError failure) {
            finishFailedStartup(new IOException("Could not load the native process runner", failure), created[0], waited);
            return;
        }

        boolean adopted = false;
        boolean readerStarted = false;
        boolean writerStarted = false;
        boolean launchDelivered = false;
        try {
            FileDescriptor borrowed;
            synchronized (this) {
                pid = created[0];
                child = Child.CHILD_REAP_PENDING;
                checkStartupCancellation();
                master = ParcelFileDescriptor.adoptFd(descriptor);
                adopted = true;
                transport = Transport.PTY_OPEN;
                borrowed = master.getFileDescriptor();
                setWindowSizeLocked();
                borrowers = 2;
            }
            new Thread(() -> {
                try {
                    if (awaitReady(ready)) readPty(borrowed);
                } finally {
                    relinquishBorrow();
                    readerFinished.countDown();
                    ioFinished.countDown();
                }
            }, "PTY reader").start();
            readerStarted = true;

            new Thread(() -> {
                try {
                    if (awaitReady(ready)) writePty(borrowed);
                } finally {
                    input.discard();
                    relinquishBorrow();
                    ioFinished.countDown();
                }
            }, "PTY writer").start();
            writerStarted = true;

            synchronized (this) {
                checkStartupCancellation();
                state = State.RUNNING;
                launchDelivered = reportStartup(null);
            }
        } catch (RuntimeException failure) {
            reportStartupFailure(failure);
        } finally {
            if (!adopted) JNI.closeMaster(descriptor);
            if (!readerStarted) {
                relinquishBorrow();
                readerFinished.countDown();
                ioFinished.countDown();
            }
            if (!writerStarted) {
                relinquishBorrow();
                ioFinished.countDown();
            }
            if (!launchDelivered) {
                synchronized (this) {
                    signalLocked();
                }
                closeTransport();
            }
            ready.countDown();
            waitForExit(created[0], waited, readerFinished, ioFinished, launchDelivered);
        }
    }

    private synchronized void checkStartupCancellation() {
        if (state == State.TERMINATION_REQUESTED) {
            throw new ProcessLaunchException("start PTY", OsConstants.ECANCELED);
        }
    }

    private void reportStartupFailure(Exception failure) {
        synchronized (this) {
            state = State.START_FAILED;
        }
        reportStartup(failure);
    }

    private void finishFailedStartup(Exception failure, int childPid, int[] waited) {
        if (childPid > 0) {
            synchronized (this) {
                pid = childPid;
                child = Child.CHILD_REAP_PENDING;
            }
        }
        reportStartupFailure(failure);
        if (childPid > 0) reapChild(childPid, waited);
        releaseIfFinished();
    }

    private boolean reportStartup(Exception failure) {
        synchronized (this) {
            if (startupReported) return false;
            startupReported = true;
        }
        return dispatch(receiver -> receiver.onStartup(failure));
    }

    /** Detach presentation callbacks. The owner and its application-level release callback keep running. */
    public void detachListener() {
        listener = null;
        output.discard();
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(state, transport, child, pid, exitStatus);
    }

    public synchronized void resize(Geometry size) {
        geometry = Objects.requireNonNull(size);
        if (transport == Transport.PTY_OPEN && pid > 0) setWindowSizeLocked();
    }

    private void setWindowSizeLocked() {
        JNI.setPtyWindowSize(master.getFd(), geometry.rows(), geometry.columns(), geometry.cellWidth(), geometry.cellHeight());
    }

    public boolean writeInput(byte[] data, int offset, int length) {
        return pid > 0 && input.tryWrite(data, offset, length);
    }

    public int readOutput(byte[] data) {
        return output.read(data, false);
    }

    /** Reads cwd only while the positive direct-child PID is held under its owner lock. */
    public synchronized String workingDirectory() {
        if (pid <= 0) return null;
        try {
            return Os.readlink("/proc/" + pid + "/cwd");
        } catch (ErrnoException failure) {
            return null;
        }
    }

    /** Requests startup cancellation or sends SIGKILL to the currently owned immediate child. */
    public Termination terminate(boolean releasePty) {
        Termination result;
        synchronized (this) {
            if (state == State.STARTING) {
                state = State.TERMINATION_REQUESTED;
                result = Termination.ACCEPTED;
            } else if (state == State.TERMINATION_REQUESTED && (pid == 0 || signalDelivered)) {
                result = Termination.CLEANUP_PENDING;
            } else if (child == Child.CHILD_REAPED || child == Child.CHILD_NO_LONGER_WAITABLE || state == State.EXITED) {
                result = Termination.ALREADY_EXITED;
            } else if (pid > 0 && state != State.START_FAILED) {
                state = State.TERMINATION_REQUESTED;
                result = signalLocked();
            } else {
                result = child == Child.CHILD_REAP_PENDING ? Termination.CLEANUP_PENDING : Termination.UNAVAILABLE;
            }
        }
        if (releasePty) closeTransport();
        return result;
    }

    private Termination signalLocked() {
        if (pid <= 0) return Termination.UNAVAILABLE;
        int status = JNI.signal(pid, OsConstants.SIGKILL);
        if (status == 0) {
            signalDelivered = true;
            return Termination.ACCEPTED;
        }
        if (status == -OsConstants.ESRCH) return Termination.ALREADY_EXITED;
        LOG.warning("Could not signal PTY child (errno " + (-status) + ")");
        return status == -OsConstants.EPERM ? Termination.PERMISSION_DENIED : Termination.UNAVAILABLE;
    }

    /** Close the transport independently of the direct child's signal and wait state. */
    public void closeTransport() {
        boolean closed;
        synchronized (this) {
            if (state == State.STARTING) state = State.TERMINATION_REQUESTED;
            transportStopping = true;
            input.discard();
            output.close();
            if (transport == Transport.PTY_OPEN) transport = Transport.PTY_CLOSING;
            closed = closeIfUnborrowedLocked();
        }
        if (closed) dispatch(Listener::onTransportClosed);
    }

    private void relinquishBorrow() {
        boolean closed;
        synchronized (this) {
            if (borrowers > 0) borrowers--;
            closed = closeIfUnborrowedLocked();
        }
        if (closed) dispatch(Listener::onTransportClosed);
    }

    private boolean closeIfUnborrowedLocked() {
        if (transport != Transport.PTY_CLOSING || borrowers != 0) return false;
        try {
            master.close();
        } catch (IOException failure) {
            LOG.warning("Could not close PTY master: " + failure.getMessage());
        } finally {
            master = null;
            transport = Transport.PTY_CLOSED;
        }
        return true;
    }

    private NativeProcess.ExitStatus reapChild(int childPid, int[] waited) {
        int observed = JNI.observeExit(childPid);
        int result;
        synchronized (this) {
            // Waitid(WNOWAIT) prevents PID reuse until waitpid reaps under the signal lock.
            result = observed == 0 ? JNI.reap(childPid, waited) : observed;
            pid = 0;
        }
        if (observed < 0 && observed != -OsConstants.ECHILD) {
            // The PID can no longer be signaled through this owner. Try waitpid even if waitid failed.
            result = JNI.reap(childPid, waited);
        }
        NativeProcess.ExitStatus status = NativeProcess.ExitStatus.fromNative(waited[0], result);
        synchronized (this) {
            if (result == 0) child = Child.CHILD_REAPED;
            else if (result == -OsConstants.ECHILD) child = Child.CHILD_NO_LONGER_WAITABLE;
            exitStatus = status;
            if (state != State.START_FAILED) state = State.EXITED;
        }
        if (result < 0 && result != -OsConstants.ECHILD) {
            LOG.warning("Could not confirm PTY child reap (errno " + (-result) + ")");
        }
        return status;
    }

    private void waitForExit(int childPid, int[] waited, CountDownLatch readerFinished,
                             CountDownLatch ioFinished, boolean launchDelivered) {
        NativeProcess.ExitStatus status = reapChild(childPid, waited);
        input.discard();
        boolean interrupted = false;
        try {
            if (launchDelivered) readerFinished.await(EXIT_DRAIN_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            interrupted = true;
        }
        closeTransport();
        while (true) {
            try {
                ioFinished.await();
                break;
            } catch (InterruptedException failure) {
                interrupted = true;
            }
        }
        releaseIfFinished();
        if (launchDelivered && !dispatch(receiver -> {
            try {
                receiver.onExit(status);
            } finally {
                detachListener();
            }
        })) detachListener();
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void releaseIfFinished() {
        synchronized (this) {
            if (resourcesReported || child == Child.CHILD_REAP_PENDING ||
                transport == Transport.PTY_OPEN || transport == Transport.PTY_CLOSING) return;
            resourcesReported = true;
        }
        try {
            onResourcesReleased.run();
        } catch (RuntimeException failure) {
            LOG.warning("Could not report process release: " + failure.getMessage());
        }
    }

    private boolean dispatch(Consumer<Listener> event) {
        if (listener == null) return false;
        try {
            boolean accepted = dispatcher.test(() -> {
                Listener receiver = listener;
                if (receiver != null) event.accept(receiver);
            });
            if (!accepted) detachListener();
            return accepted;
        } catch (RuntimeException failure) {
            detachListener();
            LOG.warning("Could not dispatch process event: " + failure.getMessage());
            return false;
        }
    }

    private static boolean awaitReady(CountDownLatch ready) {
        try {
            ready.await();
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static StructPollfd[] pollDescriptor(FileDescriptor fd, int events) {
        StructPollfd descriptor = new StructPollfd();
        descriptor.fd = fd;
        descriptor.events = (short) events;
        return new StructPollfd[]{descriptor};
    }

    private void readPty(FileDescriptor fd) {
        byte[] buffer = new byte[IO_CHUNK];
        StructPollfd[] descriptors = pollDescriptor(fd, OsConstants.POLLIN);
        while (!transportStopping) {
            try {
                if (Os.poll(descriptors, POLL_MILLIS) == 0) continue;
                int count = Os.read(fd, buffer, 0, buffer.length);
                if (count == 0 || !output.write(buffer, 0, count)) return;
                if (outputNoticePending.compareAndSet(false, true) && !dispatch(receiver -> {
                    outputNoticePending.set(false);
                    receiver.onOutputAvailable();
                })) {
                    terminate(true);
                    return;
                }
            } catch (ErrnoException failure) {
                if (failure.errno == OsConstants.EINTR || failure.errno == OsConstants.EAGAIN) continue;
                if (failure.errno != OsConstants.EIO) LOG.warning("PTY read: " + failure.getMessage());
                return;
            } catch (InterruptedIOException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void writePty(FileDescriptor fd) {
        byte[] buffer = new byte[IO_CHUNK];
        StructPollfd[] descriptors = pollDescriptor(fd, OsConstants.POLLOUT);
        while (pid > 0 && !transportStopping) {
            int count = input.read(buffer, true);
            if (count < 0) return;
            for (int offset = 0; offset < count && pid > 0 && !transportStopping;) {
                try {
                    if (Os.poll(descriptors, POLL_MILLIS) != 0) {
                        int written = Os.write(fd, buffer, offset, count - offset);
                        if (written == 0) return;
                        offset += written;
                    }
                } catch (ErrnoException failure) {
                    if (failure.errno == OsConstants.EINTR || failure.errno == OsConstants.EAGAIN) continue;
                    if (failure.errno != OsConstants.EIO) LOG.warning("PTY write: " + failure.getMessage());
                    return;
                } catch (InterruptedIOException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }
}
