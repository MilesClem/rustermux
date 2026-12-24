package dev.milesarch.rustermux.shared.termux.shell.command.environment;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Resolves Android-native directories without touching package-managed paths. */
final class NativeShellDirectories {
    private final @Nullable Path home;
    private final @Nullable Path temporary;
    private final Path working;

    NativeShellDirectories(@Nullable Path home, @Nullable Path temporary, Path working) {
        this.home = home;
        this.temporary = temporary;
        this.working = working;
    }

    @Nullable Path home() { return home; }

    @Nullable Path temporary() { return temporary; }

    Path working() { return working; }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof NativeShellDirectories that)) return false;
        return java.util.Objects.equals(home, that.home) && java.util.Objects.equals(temporary, that.temporary)
            && java.util.Objects.equals(working, that.working);
    }

    @Override public int hashCode() { return java.util.Objects.hash(home, temporary, working); }

    @Override public String toString() {
        return "NativeShellDirectories[home=" + home + ", temporary=" + temporary
            + ", working=" + working + "]";
    }

    static NativeShellDirectories resolve(@Nullable Path files, @Nullable Path cache, @Nullable String requested,
                                          Path systemDirectory) throws IOException {
        Path home = preferred(files, "native-home");
        if (home == null) home = writable(files);
        if (home == null) home = writable(cache);
        if (home == null) home = accessible(files);
        if (home == null) home = accessible(cache);

        Path temporary = preferred(cache, "native-tmp");
        if (temporary == null) temporary = writable(cache);
        if (temporary == null) temporary = writable(home);

        Path working = null;
        if (requested != null && !requested.isEmpty()) {
            try {
                Path path = Path.of(requested);
                if (path.isAbsolute()) working = accessible(path);
                else if (home != null) working = accessible(home.resolve(path));
            } catch (InvalidPathException ignored) {
                // Leave the session usable if a previously requested working path is invalid.
            }
        }
        if (working == null) working = home;
        if (working == null) working = accessible(systemDirectory);
        if (working == null) throw new IOException("No accessible working directory for Android Native Shell");
        return new NativeShellDirectories(home, temporary, working);
    }

    @Nullable
    private static Path preferred(@Nullable Path base, String name) {
        Path parent = writable(base);
        if (parent == null) return null;
        Path path = parent.resolve(name);
        try {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(path);
        } catch (FileAlreadyExistsException ignored) {
            // Another Native Shell may have created the directory while this one was preparing.
        } catch (IOException | SecurityException unavailable) {
            return null;
        }
        try {
            return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) ? writable(path) : null;
        } catch (SecurityException unavailable) {
            return null;
        }
    }

    @Nullable
    private static Path writable(@Nullable Path path) {
        Path directory = accessible(path);
        try {
            return directory != null && Files.isWritable(directory) ? directory : null;
        } catch (SecurityException unavailable) {
            return null;
        }
    }

    @Nullable
    private static Path accessible(@Nullable Path path) {
        try {
            return path != null && Files.isDirectory(path) && Files.isReadable(path) && Files.isExecutable(path)
                ? path.toAbsolutePath() : null;
        } catch (SecurityException unavailable) {
            return null;
        }
    }
}
