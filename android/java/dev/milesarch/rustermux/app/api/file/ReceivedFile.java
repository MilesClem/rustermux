package dev.milesarch.rustermux.app.api.file;

import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import dev.milesarch.rustermux.shared.logger.Logger;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;

/** A bounded intake transaction rooted in the app's private downloads directory. */
final class ReceivedFile {
    static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final String LOG_TAG = "ReceivedFile";

    private ReceivedFile() {}

    interface CopyControl {
        void checkCancellation() throws IOException;
        void reportProgress(long bytes);
        void beginPublication() throws IOException;
    }

    interface Check {
        void run() throws IOException;
    }

    static boolean isBasename(String name) {
        return name != null && name.length() <= 255 && !name.isBlank() && !name.equals(".") && !name.equals("..")
            && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.codePoints().noneMatch(Character::isISOControl)
            && StandardCharsets.UTF_8.newEncoder().canEncode(name)
            && name.getBytes(StandardCharsets.UTF_8).length <= 255;
    }

    static final class Published {
        private final Path filesDirectory;
        private final Path path;
        private final StructStat directory;
        private final StructStat entry;

        Published(Path filesDirectory, Path path, StructStat directory, StructStat entry) {
            this.filesDirectory = filesDirectory;
            this.path = path;
            this.directory = directory;
            this.entry = entry;
        }

        Path filesDirectory() { return filesDirectory; }

        Path path() { return path; }

        StructStat directory() { return directory; }

        StructStat entry() { return entry; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Published that)) return false;
            return java.util.Objects.equals(filesDirectory, that.filesDirectory)
                && java.util.Objects.equals(path, that.path)
                && java.util.Objects.equals(directory, that.directory)
                && java.util.Objects.equals(entry, that.entry);
        }

        @Override public int hashCode() {
            return java.util.Objects.hash(filesDirectory, path, directory, entry);
        }

        @Override public String toString() {
            return "Published[filesDirectory=" + filesDirectory + ", path=" + path
                + ", directory=" + directory + ", entry=" + entry + "]";
        }

        void verifyCurrentPath() throws IOException {
            try (ParcelFileDescriptor current = openDownloads(filesDirectory, false)) {
                requireSameEntry(directory, stat(current));
                requireSameEntry(entry, statRegularFile(fdPath(current).resolve(path.getFileName())));
            }
        }
    }

    static Published receive(Path filesDirectory, String name, InputStream input, CopyControl control) throws IOException {
        Path publicDirectory = filesDirectory.resolve("home/downloads");
        try (ParcelFileDescriptor directory = openDownloads(filesDirectory, true)) {
            Path anchor = fdPath(directory);
            StructStat identity = stat(directory);
            copyAndPublish(anchor, name, input, MAX_BYTES, control, () -> {
                try (ParcelFileDescriptor current = openDownloads(filesDirectory, false)) {
                    requireSameEntry(identity, stat(current));
                }
            });
            return new Published(filesDirectory, publicDirectory.resolve(name), identity,
                statRegularFile(anchor.resolve(name)));
        }
    }

    private static void requireSameEntry(StructStat expected, StructStat current) throws IOException {
        if (expected.st_dev != current.st_dev || expected.st_ino != current.st_ino)
            throw new IOException("The attachment destination changed during import");
    }

    private static StructStat statRegularFile(Path path) throws IOException {
        try {
            StructStat status = Os.lstat(path.toString());
            if (OsConstants.S_ISREG(status.st_mode) && status.st_uid == Process.myUid()) return status;
            throw new IOException("The imported attachment changed type or owner");
        } catch (ErrnoException failure) {
            throw failure.rethrowAsIOException();
        }
    }

    static void copyAndPublish(Path directory, String name, InputStream input, long maxBytes,
                               CopyControl control, Check verifyDirectory) throws IOException {
        if (!isBasename(name)) throw new IOException("Invalid download name");
        Path stage = directory.resolve(".incoming-" + UUID.randomUUID());
        Path destination = directory.resolve(name);
        boolean stageCreated = false;
        boolean published = false;
        Throwable copyFailure = null;
        try {
            control.checkCancellation();
            try (FileChannel output = FileChannel.open(stage,
                Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                stageCreated = true;
                byte[] buffer = new byte[BUFFER_SIZE];
                long bytes = 0;
                while (true) {
                    control.checkCancellation();
                    int count = input.read(buffer);
                    control.checkCancellation();
                    if (count < 0) break;
                    if (count == 0) throw new IOException("Attachment stream made no progress");
                    if (count > maxBytes - bytes) throw new FileTooLargeException();
                    ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, count);
                    while (chunk.hasRemaining()) {
                        if (output.write(chunk) <= 0) throw new IOException("Attachment write made no progress");
                    }
                    bytes += count;
                    control.reportProgress(bytes);
                }
                output.force(true);
            }

            verifyDirectory.run();
            control.beginPublication();
            // A same-directory hard link publishes the inode atomically. An existing
            // destination, including a symlink, makes the kernel reject publication.
            Files.createLink(destination, stage);
            published = true;
        } catch (IOException | RuntimeException | Error failure) {
            copyFailure = failure;
            throw failure;
        } finally {
            if (stageCreated) {
                try {
                    Files.deleteIfExists(stage);
                } catch (IOException | RuntimeException cleanupFailure) {
                    if (copyFailure != null) copyFailure.addSuppressed(cleanupFailure);
                    else if (published) Logger.logWarn(LOG_TAG, "Imported file published with an unremoved staging link");
                    else throw cleanupFailure;
                }
            }
        }
    }

    static final class FileTooLargeException extends IOException {}

    private static ParcelFileDescriptor openDownloads(Path filesDirectory, boolean create) throws IOException {
        try (ParcelFileDescriptor files = openDirectory(filesDirectory);
             ParcelFileDescriptor home = openChildDirectory(files, "home", create)) {
            return openChildDirectory(home, "downloads", create);
        }
    }

    private static ParcelFileDescriptor openChildDirectory(ParcelFileDescriptor parent, String name, boolean create)
        throws IOException {
        Path path = fdPath(parent).resolve(name);
        if (create) {
            try {
                Os.mkdir(path.toString(), 0700);
            } catch (ErrnoException failure) {
                if (failure.errno != OsConstants.EEXIST) throw failure.rethrowAsIOException();
            }
        }
        return openDirectory(path);
    }

    private static ParcelFileDescriptor openDirectory(Path path) throws IOException {
        try {
            FileDescriptor descriptor = Os.open(path.toString(),
                OsConstants.O_RDONLY | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
            try {
                StructStat status = Os.fstat(descriptor);
                if (!OsConstants.S_ISDIR(status.st_mode) || status.st_uid != Process.myUid())
                    throw new IOException("Invalid app-private download directory");
                return ParcelFileDescriptor.dup(descriptor);
            } finally {
                Os.close(descriptor);
            }
        } catch (ErrnoException failure) {
            throw failure.rethrowAsIOException();
        }
    }

    private static StructStat stat(ParcelFileDescriptor directory) throws IOException {
        try {
            return Os.fstat(directory.getFileDescriptor());
        } catch (ErrnoException failure) {
            throw failure.rethrowAsIOException();
        }
    }

    private static Path fdPath(ParcelFileDescriptor directory) {
        return Path.of("/proc/self/fd", Integer.toString(directory.getFd()));
    }
}
