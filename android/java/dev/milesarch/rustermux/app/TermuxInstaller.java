package dev.milesarch.rustermux.app;

import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.MainThread;

import dev.milesarch.rustermux.R;
import dev.milesarch.rustermux.shared.diagnostics.DiagnosticText;
import dev.milesarch.rustermux.shared.termux.crash.TermuxCrashUtils;
import dev.milesarch.rustermux.shared.termux.file.TermuxFileUtils;
import dev.milesarch.rustermux.shared.logger.Logger;
import dev.milesarch.rustermux.shared.errors.Error;
import dev.milesarch.rustermux.shared.android.PackageUtils;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;
import dev.milesarch.rustermux.shared.termux.state.OperationalState;
import dev.milesarch.rustermux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static dev.milesarch.rustermux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR;
import static dev.milesarch.rustermux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
import static dev.milesarch.rustermux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR;

/** Installs the packaged APT bootstrap using a staging directory. */
final class TermuxInstaller {

    private static final String LOG_TAG = "TermuxInstaller";
    private static final ThreadPoolExecutor STORAGE_SETUP = new ThreadPoolExecutor(0, 1, 15,
        TimeUnit.SECONDS, new SynchronousQueue<>(), task -> new Thread(task, "Termux-storage"));
    enum BootstrapState { UNAVAILABLE, INSTALLING, READY, FAILED }

    // Main-thread state. The worker retains only the application context.
    private static final Set<Runnable> bootstrapObservers = new LinkedHashSet<>();
    private static BootstrapState bootstrapState = BootstrapState.UNAVAILABLE;

    @MainThread
    static BootstrapState bootstrapState() {
        return bootstrapState;
    }

    @MainThread
    static void addBootstrapObserver(Runnable observer) {
        bootstrapObservers.add(observer);
    }

    @MainThread
    static void removeBootstrapObserver(Runnable observer) {
        bootstrapObservers.remove(observer);
    }

    @MainThread
    static void startBootstrap(Context context) {
        if (bootstrapState == BootstrapState.INSTALLING || bootstrapState == BootstrapState.READY) return;
        bootstrapState = BootstrapState.INSTALLING;
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            boolean ready = false;
            try {
                if (!PackageUtils.isCurrentUserThePrimaryUser(app)) {
                    throw new IOException(app.getString(R.string.bootstrap_error_not_primary_user_message,
                        TERMUX_PREFIX_DIR_PATH));
                }
                Error access = TermuxFileUtils.isTermuxFilesDirectoryAccessible(app, true, true);
                if (access != null) throw new IOException(access.getMessage(), access.getCause());
                BootstrapInstallation.State state = BootstrapInstallation.inspect(TERMUX_PREFIX_DIR.toPath());
                if (state == BootstrapInstallation.State.DAMAGED)
                    throw new BootstrapInstallation.DamagedPrefixException(TERMUX_PREFIX_DIR.toPath());
                if (state != BootstrapInstallation.State.INITIALIZED) {
                    BootstrapInstallation.install(TERMUX_PREFIX_DIR.toPath(), TERMUX_STAGING_PREFIX_DIR.toPath(),
                        loadZipBytes());
                    TermuxShellEnvironment.writeEnvironmentToFile(app);
                }
                installDefaultMotd(app);
                ready = true;
            } catch (IOException | RuntimeException | UnsatisfiedLinkError error) {
                String details = error instanceof BootstrapInstallation.DamagedPrefixException
                    ? app.getString(R.string.bootstrap_prefix_damaged, TERMUX_PREFIX_DIR_PATH)
                    : DiagnosticText.sanitize(error.getMessage());
                Logger.logErrorAndShowToast(app, LOG_TAG, details);
                TermuxCrashUtils.showFailure(app, app.getString(R.string.bootstrap_error_title), details, error);
            } finally {
                boolean result = ready;
                main.post(() -> publishBootstrapState(result ? BootstrapState.READY : BootstrapState.FAILED));
            }
        }, "Termux-bootstrap").start();
    }

    @MainThread
    private static void publishBootstrapState(BootstrapState state) {
        bootstrapState = state;
        for (Runnable observer : List.copyOf(bootstrapObservers)) {
            if (!bootstrapObservers.contains(observer)) continue;
            try {
                observer.run();
            } catch (RuntimeException error) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Bootstrap observer failed", error);
            }
        }
    }

    /** Set the stock greeting once through the login script's supported customization path. */
    private static void installDefaultMotd(Context context) {
        OperationalState state = OperationalState.get(context);
        if (state.isMotdInitialized()) return;

        Path directory = TermuxConstants.TERMUX_DATA_HOME_DIR.toPath();
        Path destination = directory.resolve("motd.sh");
        try {
            if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(directory);
                Path bundledScript = new File(TermuxConstants.TERMUX_APP.APPS_DIR_PATH, "motd.sh").toPath();
                Path temporary = Files.createTempFile(bundledScript.getParent(), "motd-install", ".tmp");
                try {
                    try (InputStream input = context.getAssets().open("shell/motd.sh")) {
                        Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
                    }
                    Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rwx------"));
                    Files.move(temporary, bundledScript, StandardCopyOption.ATOMIC_MOVE);
                    try {
                        Files.createSymbolicLink(destination, bundledScript);
                    } catch (FileAlreadyExistsException ignored) {
                        // A concurrent writer owns the destination.
                    }
                } finally {
                    Files.deleteIfExists(temporary);
                }
            }
            state.markMotdInitialized();
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "Could not set the default shell greeting: " + e);
        }
    }

    static void setupStorageSymlinks(final Context context) {
        Context app = context.getApplicationContext();
        try {
            STORAGE_SETUP.execute(() -> updateStorageSymlinks(app));
        } catch (RejectedExecutionException alreadyRunning) {
            Logger.logDebug("termux-storage", "Storage links are already being configured.");
        }
    }

    private static void updateStorageSymlinks(Context context) {
        final String LOG_TAG = "termux-storage";
        final String title = context.getString(R.string.storage_links_error);

        Logger.logInfo(LOG_TAG, "Setting up storage symlinks.");

        try {
            Map<String, Path> links = new LinkedHashMap<>();
            links.put("shared", Environment.getExternalStorageDirectory().toPath());
            links.put("documents", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).toPath());
            links.put("downloads", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).toPath());
            links.put("dcim", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).toPath());
            links.put("pictures", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).toPath());
            links.put("music", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).toPath());
            links.put("movies", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES).toPath());
            links.put("podcasts", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS).toPath());
            links.put("audiobooks", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_AUDIOBOOKS).toPath());
            addStorageVolumeLinks(links, "external-", context.getExternalFilesDirs(null));
            addStorageVolumeLinks(links, "media-", context.getExternalMediaDirs());
            StorageLinks.update(TermuxConstants.TERMUX_STORAGE_HOME_DIR.toPath(), links);
            Logger.logInfo(LOG_TAG, "Storage symlinks created successfully.");
        } catch (IOException | SecurityException e) {
            Logger.logError(LOG_TAG, DiagnosticText.sanitize(e.getMessage()));
            TermuxCrashUtils.showFailure(context, title, title, e);
        }
    }

    private static void addStorageVolumeLinks(Map<String, Path> links, String prefix, File[] directories) {
        if (directories == null) return;
        for (int i = 0; i < directories.length; i++) {
            if (directories[i] != null) links.put(prefix + i, directories[i].toPath());
        }
    }

    private static byte[] loadZipBytes() {
        // Only load the shared library when necessary to save memory usage.
        System.loadLibrary("termux-bootstrap");
        return getZip();
    }

    private static native byte[] getZip();

}
