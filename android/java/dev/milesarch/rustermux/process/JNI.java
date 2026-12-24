package dev.milesarch.rustermux.process;

/** Native process primitives. The caller owns any positive returned PID, even after a failed exec. */
final class JNI {

    static {
        System.loadLibrary("termux");
    }

    /** Returns a nonblocking master descriptor or -1, and fills [pid, failing operation, errno]. */
    static native int spawn(byte[] command, byte[] cwd, byte[][] arguments, byte[][] environment,
                            int[] result, int rows, int columns, int cellWidth, int cellHeight);

    /** Same startup result with zero on success and -1 on failure. Only the child PID transfers. */
    static native int spawnWithoutTerminal(byte[] command, byte[] cwd, byte[][] arguments, byte[][] environment, int[] result);

    /** Releases a master descriptor when Java adoption fails. */
    static native void closeMaster(int fd);

    static native void setPtyWindowSize(int fd, int rows, int cols, int cellWidth, int cellHeight);

    /** Waits without reaping so the process's PID cannot be reassigned until its owner clears it. */
    static native int observeExit(int processId);

    /** Returns zero or negative errno. On success writes the exit code or negated signal to status[0]. */
    static native int reap(int processId, int[] status);

    /** Signals the positive direct-child PID while its Java owner excludes reaping. */
    static native int signal(int processId, int signal);
}
