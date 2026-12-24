#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define TERMUX_UNUSED(x) x __attribute__((__unused__))
#define STARTUP_TIMEOUT_MS 10000

enum LaunchOperation {
    OPEN_MASTER = 1, UNLOCK_MASTER, READ_SLAVE_NAME, STARTUP_PIPE, FORK_CHILD,
    CREATE_SESSION, OPEN_SLAVE, DUPLICATE_SLAVE, CHANGE_DIRECTORY, EXECUTE, READ_STARTUP_RESULT,
    SET_CONTROLLING_TERMINAL, OPEN_NULL_DEVICE, DUPLICATE_PROCESS_IO
};

struct LaunchFailure {
    int operation;
    int error;
};

struct DirectoryEntry {
    uint64_t inode;
    int64_t offset;
    unsigned short length;
    unsigned char type;
    char name[];
};

static int fail(struct LaunchFailure *failure, enum LaunchOperation operation, int error)
{
    *failure = (struct LaunchFailure) {operation, error};
    return -1;
}

static _Noreturn void fail_child(int fd, enum LaunchOperation operation)
{
    struct LaunchFailure failure = {operation, errno};
    ssize_t written;
    do {
        written = write(fd, &failure, sizeof(failure));
    } while (written < 0 && errno == EINTR);
    _exit(127);
}

/* Use kernel directory iteration after fork. libc directory streams may allocate or lock. */
static void close_inherited_descriptors(int error_fd, long descriptor_limit)
{
    int directory = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (directory >= 0) {
        union {
            uint64_t alignment;
            char bytes[1024];
        } buffer;

        while (1) {
            long count = syscall(SYS_getdents64, directory, buffer.bytes, sizeof(buffer.bytes));
            if (count == 0) {
                close(directory);
                return;
            }
            if (count < 0) {
                if (errno == EINTR) continue;
                break;
            }
            for (long offset = 0; offset < count;) {
                const struct DirectoryEntry *entry = (const void *) (buffer.bytes + offset);
                offset += entry->length;
                if (entry->name[0] < '0' || entry->name[0] > '9') continue;
                int fd = 0;
                for (const char *digit = entry->name; *digit; ++digit) {
                    fd = fd * 10 + (*digit - '0');
                }
                if (fd > STDERR_FILENO && fd != directory && fd != error_fd) close(fd);
            }
        }
        close(directory);
    }
    for (int fd = STDERR_FILENO + 1; fd < descriptor_limit; fd++) {
        if (fd != error_fd) close(fd);
    }
}

static void reap_failed_child(pid_t pid)
{
    while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {
        // Retry an interrupted wait.
    }
}

static int create_subprocess(const char *cmd, const char *cwd, char *const argv[],
                             char *const envp[], struct winsize *size, pid_t *process_id,
                             struct LaunchFailure *failure)
{
    int master = -1;
    int error;
    char slave_name[64];
    if (size != NULL) {
        master = open("/dev/ptmx", O_RDWR | O_CLOEXEC | O_NONBLOCK);
        if (master < 0) return fail(failure, OPEN_MASTER, errno);

        if (grantpt(master) < 0 || unlockpt(master) < 0) {
            error = errno;
            close(master);
            return fail(failure, UNLOCK_MASTER, error);
        }
        error = ptsname_r(master, slave_name, sizeof(slave_name));
        if (error != 0) {
            if (error < 0) error = errno;
            close(master);
            return fail(failure, READ_SLAVE_NAME, error);
        }

        struct termios terminal;
        if (tcgetattr(master, &terminal) == 0) {
            terminal.c_iflag |= IUTF8;
            terminal.c_iflag &= ~(IXON | IXOFF);
            tcsetattr(master, TCSANOW, &terminal);
        }
        ioctl(master, TIOCSWINSZ, size);
    }

    int errors[2];
    if (pipe2(errors, O_CLOEXEC) < 0) {
        error = errno;
        if (master >= 0) close(master);
        return fail(failure, STARTUP_PIPE, error);
    }
    // The child must keep its reporting descriptor even if stdio was previously closed.
    if (errors[1] <= STDERR_FILENO) {
        int descriptor = fcntl(errors[1], F_DUPFD_CLOEXEC, STDERR_FILENO + 1);
        error = errno;
        close(errors[1]);
        if (descriptor < 0) {
            close(errors[0]);
            if (master >= 0) close(master);
            return fail(failure, STARTUP_PIPE, error);
        }
        errors[1] = descriptor;
    }

    long descriptor_limit = sysconf(_SC_OPEN_MAX);
    if (descriptor_limit < 0) descriptor_limit = 1024;
    pid_t pid = fork();
    if (pid < 0) {
        error = errno;
        close(errors[0]);
        close(errors[1]);
        if (master >= 0) close(master);
        return fail(failure, FORK_CHILD, error);
    }
    if (pid == 0) {
        close(errors[0]);
        if (master >= 0) close(master);
        sigset_t signals;
        sigfillset(&signals);
        sigprocmask(SIG_UNBLOCK, &signals, NULL);

        if (setsid() < 0) fail_child(errors[1], CREATE_SESSION);
        int io = size == NULL ? open("/dev/null", O_RDWR) : open(slave_name, O_RDWR | O_NOCTTY);
        if (io < 0) fail_child(errors[1], size == NULL ? OPEN_NULL_DEVICE : OPEN_SLAVE);
        if (size != NULL && ioctl(io, TIOCSCTTY, 0) < 0) fail_child(errors[1], SET_CONTROLLING_TERMINAL);
        for (int fd = STDIN_FILENO; fd <= STDERR_FILENO; fd++) {
            if (dup2(io, fd) < 0) fail_child(errors[1], size == NULL ? DUPLICATE_PROCESS_IO : DUPLICATE_SLAVE);
        }
        close_inherited_descriptors(errors[1], descriptor_limit);
        if (chdir(cwd) < 0) fail_child(errors[1], CHANGE_DIRECTORY);
        execve(cmd, argv, envp);
        fail_child(errors[1], EXECUTE);
    }

    // A successful fork transfers the direct child's identity even if exec fails.
    *process_id = pid;
    close(errors[1]);
    struct pollfd startup = { .fd = errors[0], .events = POLLIN };
    int ready;
    do {
        ready = poll(&startup, 1, STARTUP_TIMEOUT_MS);
    } while (ready < 0 && errno == EINTR);
    ssize_t received = -1;
    if (ready > 0) {
        do {
            received = read(errors[0], failure, sizeof(*failure));
        } while (received < 0 && errno == EINTR);
    }
    error = ready == 0 ? ETIMEDOUT : errno;
    close(errors[0]);

    // The pipe closes on exec, including for a successfully launched command that exits immediately.
    if (received == 0) {
        return size == NULL ? 0 : master;
    }

    if (master >= 0) close(master);
    if (received != (ssize_t) sizeof(*failure)) {
        kill(pid, SIGKILL);
        fail(failure, READ_STARTUP_RESULT, received < 0 ? error : EIO);
    }
    return -1;
}

static void invalid_launch(JNIEnv *env, const char *message)
{
    jclass error = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
    if (error != NULL) (*env)->ThrowNew(env, error, message);
}

static char *copy_bytes(JNIEnv *env, jbyteArray data)
{
    jsize size = (*env)->GetArrayLength(env, data);
    char *text = malloc((size_t) size + 1);
    if (text == NULL) return NULL;
    (*env)->GetByteArrayRegion(env, data, 0, size, (jbyte *) text);
    if ((*env)->ExceptionCheck(env)) {
        free(text);
        return NULL;
    }
    if (memchr(text, '\0', (size_t) size) != NULL) {
        free(text);
        invalid_launch(env, "Embedded NUL in native process input");
        return NULL;
    }
    text[size] = '\0';
    return text;
}

static void free_strings(char **strings)
{
    if (strings == NULL) return;
    for (char **string = strings; *string != NULL; string++) free(*string);
    free(strings);
}

static char **copy_strings(JNIEnv *env, jobjectArray data)
{
    jsize size = (*env)->GetArrayLength(env, data);
    char **strings = calloc((size_t) size + 1, sizeof(char *));
    if (strings == NULL) return NULL;
    for (jsize index = 0; index < size; index++) {
        jbyteArray bytes = (*env)->GetObjectArrayElement(env, data, index);
        if (bytes != NULL) {
            strings[index] = copy_bytes(env, bytes);
            (*env)->DeleteLocalRef(env, bytes);
        } else if (!(*env)->ExceptionCheck(env)) {
            invalid_launch(env, "Null entry in native process vector");
        }
        if (strings[index] == NULL) {
            free_strings(strings);
            return NULL;
        }
    }
    return strings;
}

static unsigned short pty_pixels(jint cells, jint pixels_per_cell)
{
    int64_t pixels = (int64_t) cells * pixels_per_cell;
    return pixels > UINT16_MAX ? UINT16_MAX : (unsigned short) pixels;
}

static jint spawn_process(JNIEnv *env, jbyteArray command, jbyteArray cwd,
                          jobjectArray args, jobjectArray environment, jintArray result,
                          struct winsize *size)
{
    if (command == NULL || cwd == NULL || args == NULL || environment == NULL || result == NULL ||
        (*env)->GetArrayLength(env, args) == 0 || (*env)->GetArrayLength(env, result) < 3) {
        invalid_launch(env, "Invalid native process input or result buffer");
        return -1;
    }
    char *native_command = copy_bytes(env, command);
    char *native_cwd = NULL;
    char **argv = NULL;
    char **envp = NULL;
    if (native_command != NULL) native_cwd = copy_bytes(env, cwd);
    if (native_cwd != NULL) argv = copy_strings(env, args);
    if (argv != NULL) envp = copy_strings(env, environment);

    struct LaunchFailure failure = {0, 0};
    pid_t pid = 0;
    int status = -1;
    if (envp != NULL) {
        status = create_subprocess(native_command, native_cwd, argv, envp, size, &pid, &failure);
    } else if (!(*env)->ExceptionCheck(env)) {
        jclass error = (*env)->FindClass(env, "java/lang/OutOfMemoryError");
        if (error != NULL) (*env)->ThrowNew(env, error, "Cannot allocate PTY arguments");
    }
    free(native_command);
    free(native_cwd);
    free_strings(argv);
    free_strings(envp);

    if (!(*env)->ExceptionCheck(env)) {
        jint values[] = {pid, failure.operation, failure.error};
        (*env)->SetIntArrayRegion(env, result, 0, 3, values);
    }
    if ((*env)->ExceptionCheck(env) && pid > 0) {
        if (size != NULL && status >= 0) close(status);
        kill(pid, SIGKILL);
        reap_failed_child(pid);
        return -1;
    }
    return status;
}

JNIEXPORT jint JNICALL Java_dev_milesarch_rustermux_process_JNI_spawn(
        JNIEnv *env, jclass TERMUX_UNUSED(clazz), jbyteArray command, jbyteArray cwd,
        jobjectArray args, jobjectArray environment, jintArray result, jint rows, jint columns,
        jint cell_width, jint cell_height)
{
    struct winsize size = {
        .ws_row = (unsigned short) rows, .ws_col = (unsigned short) columns,
        .ws_xpixel = pty_pixels(columns, cell_width),
        .ws_ypixel = pty_pixels(rows, cell_height)
    };
    return spawn_process(env, command, cwd, args, environment, result, &size);
}

JNIEXPORT jint JNICALL Java_dev_milesarch_rustermux_process_JNI_spawnWithoutTerminal(
        JNIEnv *env, jclass TERMUX_UNUSED(clazz), jbyteArray command, jbyteArray cwd,
        jobjectArray args, jobjectArray environment, jintArray result)
{
    return spawn_process(env, command, cwd, args, environment, result, NULL);
}

JNIEXPORT void JNICALL Java_dev_milesarch_rustermux_process_JNI_closeMaster(
        JNIEnv *TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd)
{
    close(fd);
}

JNIEXPORT void JNICALL Java_dev_milesarch_rustermux_process_JNI_setPtyWindowSize(
        JNIEnv *TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd,
        jint rows, jint cols, jint cell_width, jint cell_height)
{
    struct winsize size = {
        .ws_row = (unsigned short) rows, .ws_col = (unsigned short) cols,
        .ws_xpixel = (unsigned short) ((int64_t) cols * cell_width),
        .ws_ypixel = pty_pixels(rows, cell_height)
    };
    ioctl(fd, TIOCSWINSZ, &size);
}

JNIEXPORT jint JNICALL Java_dev_milesarch_rustermux_process_JNI_observeExit(
        JNIEnv *TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint pid)
{
    if (pid <= 0) return -EINVAL;
    siginfo_t status;
    int result;
    do {
        result = waitid(P_PID, (id_t) pid, &status, WEXITED | WNOWAIT);
    } while (result < 0 && errno == EINTR);
    return result == 0 ? 0 : -errno;
}

JNIEXPORT jint JNICALL Java_dev_milesarch_rustermux_process_JNI_reap(
        JNIEnv *env, jclass TERMUX_UNUSED(clazz), jint pid, jintArray output)
{
    if (pid <= 0 || output == NULL || (*env)->GetArrayLength(env, output) < 1) return -EINVAL;
    int status;
    pid_t result;
    do {
        result = waitpid(pid, &status, 0);
    } while (result < 0 && errno == EINTR);

    if (result < 0) return -errno;
    jint exit_status;
    if (WIFEXITED(status)) {
        exit_status = WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        exit_status = -WTERMSIG(status);
    } else {
        return -EIO;
    }
    (*env)->SetIntArrayRegion(env, output, 0, 1, &exit_status);
    return 0;
}

JNIEXPORT jint JNICALL Java_dev_milesarch_rustermux_process_JNI_signal(
        JNIEnv *TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint pid, jint signal)
{
    if (pid <= 0) return -EINVAL;
    return kill(pid, signal) == 0 ? 0 : -errno;
}
