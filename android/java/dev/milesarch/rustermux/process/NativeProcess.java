package dev.milesarch.rustermux.process;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.logging.Logger;

/** Blocking background runner with sole ownership of the direct child until waitpid returns. */
public final class NativeProcess {
    private static final Logger LOG = Logger.getLogger(NativeProcess.class.getName());

    private NativeProcess() {}

    /** Exit code, terminating signal, or wait error in three distinct fields. */
    public static final class ExitStatus {
        private final int code;
        private final int signal;
        private final int errno;

        public ExitStatus(int code, int signal, int errno) {
            this.code = code;
            this.signal = signal;
            this.errno = errno;
        }

        public int code() { return code; }

        public int signal() { return signal; }

        public int errno() { return errno; }

        static ExitStatus fromNative(int status, int result) {
            if (result < 0) return new ExitStatus(0, 0, -result);
            return status < 0 ? new ExitStatus(0, -status, 0) : new ExitStatus(status, 0, 0);
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ExitStatus that)) return false;
            return code == that.code && signal == that.signal && errno == that.errno;
        }

        @Override public int hashCode() { return Objects.hash(code, signal, errno); }

        @Override public String toString() {
            return "ExitStatus[code=" + code + ", signal=" + signal + ", errno=" + errno + "]";
        }
    }

    /** Reports an exec failure promptly while retaining ownership until the direct child can be reaped. */
    public static void run(LaunchSpec launch, IntConsumer onExit,
                           Consumer<ProcessLaunchException> onStartupFailure) throws IOException {
        if (launch.interaction() != LaunchSpec.Interaction.PROCESS) {
            throw new IllegalArgumentException("Background launch requires non-interactive process input");
        }
        var encoded = launch.encode();
        int[] created = new int[3];
        int[] status = new int[1];
        if (JNI.spawnWithoutTerminal(encoded.executable(), encoded.directory(), encoded.argv(), encoded.envp(), created) < 0) {
            try {
                onStartupFailure.accept(new ProcessLaunchException(created[1], created[2]));
            } finally {
                if (created[0] > 0) {
                    int result = JNI.reap(created[0], status);
                    if (result < 0) LOG.warning("Could not reap a failed background launch (errno " + (-result) + ")");
                }
            }
            return;
        }
        int result = JNI.reap(created[0], status);
        if (result < 0) throw new IOException("Could not reap the background child (errno " + (-result) + ")");
        onExit.accept(status[0] < 0 ? 128 - status[0] : status[0]);
    }
}
