package dev.milesarch.rustermux.process;

/** A native process startup failure with its failing operation and original POSIX errno. */
public final class ProcessLaunchException extends RuntimeException {

    private static final String[] OPERATIONS = {
        "start PTY", "open PTY", "unlock PTY", "locate PTY slave", "open startup pipe", "fork",
        "create child session", "open PTY slave", "duplicate PTY slave", "chdir", "execve",
        "read startup status", "set controlling terminal", "open /dev/null", "redirect process streams"
    };

    private final String operation;
    private final int errno;

    ProcessLaunchException(int operationCode, int errno) {
        this(OPERATIONS[operationCode], errno);
    }

    ProcessLaunchException(String operation, int errno) {
        this(operation, errno, null);
    }

    ProcessLaunchException(String operation, int errno, Throwable cause) {
        super(operation + " failed (errno " + errno + ")", cause);
        this.operation = operation;
        this.errno = errno;
    }

    public String getOperation() {
        return operation;
    }

    public int getErrno() {
        return errno;
    }
}
