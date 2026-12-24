package dev.milesarch.rustermux.shared.termux.settings.config;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import dev.milesarch.rustermux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** One authoritative user configuration, with immutable snapshots for its consumers. */
public final class TermuxConfig {
    static final int MAX_BYTES = 128 * 1024;
    private static final String DEFAULT_ASSET = "rustermux/default-config.toml";
    private static TermuxConfig instance;

    private final Path home;
    private final Path file;
    private final Path lastGoodFile;
    private final Supplier<String> bundledSource;
    private final Supplier<LegacySettings> migration;
    private final Executor worker;
    private final Executor dispatcher;
    private final List<Runnable> observers = new CopyOnWriteArrayList<>();
    private final AtomicReference<Publication> published;

    private boolean hasLoadedSavedConfig;
    private Publication latestIo;

    public static synchronized TermuxConfig get(Context context) {
        if (instance == null) {
            Context app = context.getApplicationContext();
            File files = app.getFilesDir();
            Path home = (files == null ? app.getDataDir().toPath().resolve("files") : files.toPath()).resolve("home");
            File checkpointDirectory = app.getNoBackupFilesDir();
            Path lastGood = checkpointDirectory == null ? null
                : checkpointDirectory.toPath().resolve("rustermux-last-good.toml");
            Handler main = new Handler(Looper.getMainLooper());
            Executor worker = Executors.newSingleThreadExecutor(task -> new Thread(task, "configuration-io"));
            instance = new TermuxConfig(home, () -> readBundled(app), () -> LegacySettings.read(home,
                app.getSharedPreferences(TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION,
                    Context.MODE_PRIVATE).getAll()), lastGood, worker, main::post);
            instance.loadAtStartup();
        }
        return instance;
    }

    private static String readBundled(Context context) {
        try (InputStream input = context.getAssets().open(DEFAULT_ASSET)) {
            return readUtf8(input);
        } catch (IOException e) {
            return null;
        }
    }

    TermuxConfig(Path home, String bundled, Supplier<LegacySettings> migration) {
        this(home, bundled, migration, null);
    }

    TermuxConfig(Path home, String bundled, Supplier<LegacySettings> migration, Path lastGoodFile) {
        this(home, bundled, migration, lastGoodFile, Runnable::run, Runnable::run);
    }

    TermuxConfig(Path home, String bundled, Supplier<LegacySettings> migration, Path lastGoodFile,
                 Executor worker, Executor dispatcher) {
        this(home, () -> bundled, migration, lastGoodFile, worker, dispatcher);
    }

    private TermuxConfig(Path home, Supplier<String> bundledSource, Supplier<LegacySettings> migration, Path lastGoodFile,
                         Executor worker, Executor dispatcher) {
        this.home = home.toAbsolutePath();
        this.file = this.home.resolve(".config/rustermux/config.toml");
        this.lastGoodFile = lastGoodFile == null ? null : lastGoodFile.toAbsolutePath();
        this.migration = migration;
        this.worker = worker;
        this.dispatcher = dispatcher;
        this.bundledSource = bundledSource;
        latestIo = new Publication(0, new Update(new Snapshot(ConfigKeys.fallbackValues()), null, 0, true));
        published = new AtomicReference<>(latestIo);
    }

    public File file() {
        return file.toFile();
    }

    /** The latest applied values. Objects reachable from this snapshot are immutable. */
    public Snapshot snapshot() {
        return state().snapshot();
    }

    /** The latest load or write diagnostic, or null after a clean operation. */
    public String diagnostic() {
        return state().diagnostic();
    }

    /** Atomically reads the snapshot, its reload generation, and its diagnostic. */
    public Update state() {
        return published.get().update;
    }

    /** Startup settings must be visible before integrations such as the Activity Manager bridge start. */
    synchronized void loadAtStartup() {
        publish(load(false, true));
    }

    /** Synchronous entry point for host tests. Runtime reloads use {@link #reloadAsync}. */
    public synchronized boolean reload() {
        return publish(load(false, false)).succeeded();
    }

    private synchronized Publication load(boolean deliberate, boolean deferCheckpoint) {
        try {
            NativeConfig.Stored stored;
            String migrationWarning = null;
            try {
                stored = NativeConfig.load(home);
            } catch (NoSuchFileException absent) {
                Initialization initialized = initialize();
                stored = initialized.stored();
                migrationWarning = initialized.migrationWarning();
            }
            String warning = joinWarnings(stored.warning(), migrationWarning);
            Publication publication = finish(new Snapshot(stored.values()), warning, true, deliberate);
            hasLoadedSavedConfig = true;
            if (deferCheckpoint && lastGoodFile != null) {
                String source = stored.source();
                worker.execute(() -> {
                    synchronized (this) {
                        if (latestIo == publication) checkpoint(source);
                    }
                });
            } else {
                checkpoint(stored.source());
            }
            return publication;
        } catch (IOException | RuntimeException e) {
            return finish(lastGoodSnapshot(), "Could not reload " + file + ". " + e.getMessage(), false, false);
        }
    }

    /** Reads and validates off the UI thread, in order with writes. */
    public void reloadAsync(Consumer<Update> completion) {
        execute(() -> load(true, false), completion);
    }

    /** Commits an edit only if that key is unchanged since the originating snapshot. */
    public <T> void setAsync(ConfigKeys.Key<T> key, T expected, T value, Consumer<Update> completion) {
        execute(() -> write(key, Objects.requireNonNull(expected), value), completion);
    }

    public void addObserver(Runnable observer) {
        observers.add(observer);
    }

    public void removeObserver(Runnable observer) {
        observers.remove(observer);
    }

    private void execute(Supplier<Publication> operation, Consumer<Update> completion) {
        worker.execute(() -> {
            Publication result = operation.get();
            dispatcher.execute(() -> {
                Update update = publish(result);
                try {
                    completion.accept(update);
                } finally {
                    if (update.succeeded() && isCurrent(update)) {
                        for (Runnable observer : observers) {
                            try {
                                observer.run();
                            } catch (RuntimeException failure) {
                                Logger.getLogger(TermuxConfig.class.getName()).warning("Configuration observer failed: " +
                                    failure.getClass().getSimpleName());
                            }
                        }
                    }
                }
            });
        });
    }

    /** Tests whether an operation's snapshot is still the current publication. */
    public boolean isCurrent(Update operation) {
        return state() == operation;
    }

    private Update publish(Publication result) {
        // Synchronous startup/test operations can publish while an earlier callback waits.
        published.updateAndGet(previous -> previous.sequence < result.sequence ? result : previous);
        return result.update;
    }

    private Publication finish(Snapshot snapshot, String diagnostic, boolean succeeded, boolean reloaded) {
        Update previous = latestIo.update;
        if (previous.snapshot().values.equals(snapshot.values)) snapshot = previous.snapshot();
        long generation = previous.reloadGeneration() + (reloaded ? 1 : 0);
        return latestIo = new Publication(latestIo.sequence + 1, new Update(snapshot, diagnostic, generation, succeeded));
    }

    /** Synchronous entry point for host tests. Runtime edits use {@link #setAsync}. */
    public synchronized <T> boolean set(ConfigKeys.Key<T> key, T value) {
        return publish(write(key, null, value)).succeeded();
    }

    synchronized <T> boolean setIfCurrent(ConfigKeys.Key<T> key, T expected, T value) {
        return publish(write(key, Objects.requireNonNull(expected), value)).succeeded();
    }

    private synchronized <T> Publication write(ConfigKeys.Key<T> key, T expected, T value) {
        Snapshot previous = latestIo.update.snapshot();
        if (key == ConfigKeys.VERSION || value == null) {
            return finish(previous, "Invalid value for " + key.path + ".", false, false);
        }
        try {
            NativeConfig.Stored stored;
            String initializationWarning = null;
            try {
                stored = NativeConfig.set(home, key, expected, value);
            } catch (NoSuchFileException absent) {
                NativeConfig.validateSetting(key, value);
                Initialization initialized = initialize();
                initializationWarning = joinWarnings(initialized.stored().warning(), initialized.migrationWarning());
                stored = NativeConfig.set(home, key, expected, value);
            }
            hasLoadedSavedConfig = true;
            checkpoint(stored.source());
            return finish(new Snapshot(stored.values()), joinWarnings(initializationWarning, stored.warning()), true, false);
        } catch (IOException | RuntimeException e) {
            return finish(previous, "Could not save " + key.path + " in " + file + ". " + e.getMessage(), false, false);
        }
    }

    public File customFont(String path) throws IOException {
        return checkFont(home, resolveHomePath(path)).toFile();
    }

    public String workingDirectory(String path) {
        return resolveHomePath(path).toString();
    }

    private Path resolveHomePath(String path) {
        if ("~".equals(path)) return home;
        if (path.startsWith("~/")) return home.resolve(path.substring(2)).normalize();
        return home.resolve(path).normalize();
    }

    private void checkpoint(String source) {
        if (lastGoodFile != null) {
            try {
                NativeConfig.checkpoint(home, lastGoodFile, source);
            } catch (IOException | RuntimeException ignored) {
                // The authoritative file remains usable if the private recovery copy cannot be updated.
            }
        }
    }

    private Snapshot lastGoodSnapshot() {
        if (!hasLoadedSavedConfig && lastGoodFile != null) {
            try {
                Snapshot recovered = new Snapshot(NativeConfig.recover(home, lastGoodFile).values());
                hasLoadedSavedConfig = true;
                return recovered;
            } catch (IOException | RuntimeException ignored) {
                // The application can start with compiled defaults when recovery is unavailable.
            }
        }
        return latestIo.update.snapshot();
    }

    private Initialization initialize() throws IOException {
        boolean migrated = hasLoadedSavedConfig || (lastGoodFile != null && Files.exists(lastGoodFile));
        LegacySettings legacy = migrated ? new LegacySettings() : migration.get();
        NativeConfig.Stored stored = NativeConfig.initialize(home, bundledSource.get(), legacy.values);
        return new Initialization(stored, stored.created() ? legacy.warning() : null);
    }

    static String readFile(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
            throw new IOException("Expected a regular file at " + path + ".");
        }
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return readUtf8(input);
        }
    }

    static String readUtf8(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int length;
        while ((length = input.read(buffer)) != -1) {
            if (output.size() + length > MAX_BYTES) throw new IOException("Configuration exceeds " + MAX_BYTES + " bytes.");
            output.write(buffer, 0, length);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(output.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("Use valid UTF-8 text.", e);
        }
    }

    static Path checkFont(Path home, Path font) throws IOException {
        try {
            Path actual = font.toRealPath();
            if (!actual.startsWith(home.toRealPath()) || !Files.isRegularFile(actual) ||
                Files.size(actual) < 12 || Files.size(actual) > 64L * 1024 * 1024) throw new IOException();
            try (DataInputStream input = new DataInputStream(Files.newInputStream(actual, LinkOption.NOFOLLOW_LINKS))) {
                int tag = input.readInt();
                if (tag != 0x00010000 && tag != 0x4f54544f && tag != 0x74746366 && tag != 0x74727565) {
                    throw new IOException();
                }
            }
            return actual;
        } catch (IOException e) {
            throw new IOException("fonts.custom-path must point to a readable TrueType or OpenType font under the Termux home directory.", e);
        }
    }

    private static String joinWarnings(String first, String second) {
        if (first == null) return second;
        if (second == null) return first;
        return first + " " + second;
    }

    public static final class Snapshot {
        private final Map<ConfigKeys.Key<?>, Object> values;

        private Snapshot(Map<ConfigKeys.Key<?>, Object> values) {
            this.values = Map.copyOf(values);
        }

        @SuppressWarnings("unchecked")
        public <T> T get(ConfigKeys.Key<T> key) {
            return (T) values.getOrDefault(key, key.fallback);
        }

    }

    /** The outcome and values from one serialized operation. */
    public static final class Update {
        private final Snapshot snapshot;
        private final String diagnostic;
        private final long reloadGeneration;
        private final boolean succeeded;

        public Update(Snapshot snapshot, String diagnostic, long reloadGeneration, boolean succeeded) {
            this.snapshot = snapshot;
            this.diagnostic = diagnostic;
            this.reloadGeneration = reloadGeneration;
            this.succeeded = succeeded;
        }

        public Snapshot snapshot() { return snapshot; }

        public String diagnostic() { return diagnostic; }

        public long reloadGeneration() { return reloadGeneration; }

        public boolean succeeded() { return succeeded; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Update that)) return false;
            return Objects.equals(snapshot, that.snapshot) && Objects.equals(diagnostic, that.diagnostic) && Objects.equals(reloadGeneration, that.reloadGeneration) && Objects.equals(succeeded, that.succeeded);
        }

        @Override public int hashCode() { return Objects.hash(snapshot, diagnostic, reloadGeneration, succeeded); }

        @Override public String toString() {
            return "Update[" + "snapshot=" + snapshot + ", " + "diagnostic=" + diagnostic + ", " + "reloadGeneration=" + reloadGeneration + ", " + "succeeded=" + succeeded + "]";
        }
    }

    private static final class Publication {
        private final long sequence;
        private final Update update;

        Publication(long sequence, Update update) {
            this.sequence = sequence;
            this.update = update;
        }

        long sequence() { return sequence; }

        Update update() { return update; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Publication that)) return false;
            return Objects.equals(sequence, that.sequence) && Objects.equals(update, that.update);
        }

        @Override public int hashCode() { return Objects.hash(sequence, update); }

        @Override public String toString() {
            return "Publication[" + "sequence=" + sequence + ", " + "update=" + update + "]";
        }
    }
    private static final class Initialization {
        private final NativeConfig.Stored stored;
        private final String migrationWarning;

        Initialization(NativeConfig.Stored stored, String migrationWarning) {
            this.stored = stored;
            this.migrationWarning = migrationWarning;
        }

        NativeConfig.Stored stored() { return stored; }

        String migrationWarning() { return migrationWarning; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Initialization that)) return false;
            return Objects.equals(stored, that.stored) && Objects.equals(migrationWarning, that.migrationWarning);
        }

        @Override public int hashCode() { return Objects.hash(stored, migrationWarning); }

        @Override public String toString() {
            return "Initialization[" + "stored=" + stored + ", " + "migrationWarning=" + migrationWarning + "]";
        }
    }
}
