package dev.milesarch.rustermux.shared.termux.shell.command.environment;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Process;

import dev.milesarch.rustermux.shared.android.PackageUtils;
import dev.milesarch.rustermux.shared.logger.Logger;
import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest;
import dev.milesarch.rustermux.shared.termux.TermuxBootstrap;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;
import dev.milesarch.rustermux.shared.termux.shell.am.TermuxAmSocketServer;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Shared launch preparation and the package bootstrap's shell environment. */
public final class TermuxShellEnvironment {
    private static final String LOG_TAG = "TermuxShellEnvironment";
    public static final List<String> LOGIN_SHELL_BINARIES = List.of("login", "bash", "zsh", "fish", "sh");
    private static final String APP_VARIABLE = "TERMUX_APP__";

    private TermuxShellEnvironment() {}

    public static CommandPreparation.Prepared prepare(Context context, ExecutionRequest request) throws IOException {
        if (request.privilege != ExecutionRequest.Privilege.APPLICATION)
            throw new IllegalArgumentException("Privileged provider preparation belongs to the application");
        try {
            boolean userland = request.requiresBootstrap();
            Map<String, String> environment;
            Path directory;
            if (userland) {
                environment = buildUserlandEnvironment(context);
                environment.putAll(request.environment);
                directory = CommandPreparation.resolveDirectory(TermuxConstants.TERMUX_HOME_DIR.toPath(),
                    request.workingDirectory);
            } else {
                environment = CommandPreparation.androidEnvironment(System.getenv());
                File files = context.getFilesDir();
                File cache = context.getCacheDir();
                NativeShellDirectories directories = NativeShellDirectories.resolve(
                    files == null ? null : files.toPath(), cache == null ? null : cache.toPath(),
                    request.workingDirectory, Path.of("/"));
                if (directories.home() != null) environment.put("HOME", directories.home().toString());
                if (directories.temporary() != null) environment.put("TMPDIR", directories.temporary().toString());
                directory = directories.working();
            }
            environment.put("PWD", directory.toString());

            String executable = request.executable;
            boolean login = executable == null && userland && request.interaction == ExecutionRequest.Interaction.PTY;
            if (executable == null) {
                if (request.interaction == ExecutionRequest.Interaction.PROCESS)
                    throw new IOException("No executable was specified");
                else executable = userland ? findLoginShell() : "/system/bin/sh";
            }
            if (executable.indexOf('\0') >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(executable))
                throw new IOException("The requested executable is invalid");
            Path path = CommandPreparation.resolveExecutable(directory, executable, environment.get("PATH"));
            Path legacyInterpreters = userland && Files.isExecutable(path)
                ? Path.of(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH) : null;
            List<String> command = CommandPreparation.prepareArguments(path, request.arguments, legacyInterpreters);
            String argv0 = login && command.get(0).equals(path.toString()) ? "-" + path.getFileName() : command.get(0);
            return new CommandPreparation.Prepared(directory, command, environment, argv0);
        } catch (InvalidPathException invalid) {
            throw new IOException("The requested executable or working directory is invalid", invalid);
        }
    }

    private static String findLoginShell() throws IOException {
        for (String name : LOGIN_SHELL_BINARIES) {
            Path shell = Path.of(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, name);
            if (Files.isRegularFile(shell) && Files.isExecutable(shell)) return shell.toString();
        }
        throw new IOException("No executable login shell was found in the package prefix");
    }

    private static Map<String, String> buildUserlandEnvironment(Context context) {
        Map<String, String> result = CommandPreparation.androidEnvironment(System.getenv());
        ApplicationInfo app = context.getApplicationInfo();
        PackageInfo info = PackageUtils.getPackageInfoForPackage(context, context.getPackageName());
        if (info != null) {
            if (info.versionName != null) {
                result.put("TERMUX_VERSION", info.versionName);
                result.put(APP_VARIABLE + "VERSION_NAME", info.versionName);
            }
            result.put(APP_VARIABLE + "VERSION_CODE", Long.toString(info.getLongVersionCode()));
        }

        String userId = String.valueOf(PackageUtils.getUserIdForPackage(context));
        String uid = Integer.toString(Process.myUid());
        result.put(APP_VARIABLE + "PACKAGE_NAME", context.getPackageName());
        result.put(APP_VARIABLE + "PID", Integer.toString(Process.myPid()));
        result.put(APP_VARIABLE + "UID", uid);
        result.put(APP_VARIABLE + "TARGET_SDK", Integer.toString(app.targetSdkVersion));
        result.put(APP_VARIABLE + "IS_DEBUGGABLE_BUILD", Boolean.toString((app.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0));
        result.put(APP_VARIABLE + "APK_PATH", app.sourceDir);
        result.put(APP_VARIABLE + "FILES_DIR", context.getFilesDir().getAbsolutePath());
        result.put(APP_VARIABLE + "PACKAGE_MANAGER", TermuxBootstrap.PACKAGE_MANAGER);
        result.put(APP_VARIABLE + "PACKAGE_VARIANT", TermuxBootstrap.PACKAGE_VARIANT);
        result.put(APP_VARIABLE + "AM_SOCKET_SERVER_ENABLED", Boolean.toString(TermuxAmSocketServer.isRunning()));
        result.put(APP_VARIABLE + "USER_ID", userId);
        result.put("TERMUX__USER_ID", userId);
        result.put("TERMUX__UID", uid);
        result.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
        result.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
        result.put("PATH", TermuxConstants.TERMUX_APP.API_COMMANDS_DIR_PATH +
            "/bin:" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH);
        result.put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
        return result;
    }

    public static synchronized void writeEnvironmentToFile(Context context) {
        Path destination = Path.of(TermuxConstants.TERMUX_ENV_FILE_PATH);
        if (!Files.isDirectory(destination.getParent())) return;
        try {
            Path temporary = Files.createTempFile(destination.getParent(), ".termux-env-", ".tmp");
            try {
                Files.write(temporary, CommandPreparation.dotenv(buildUserlandEnvironment(context)).getBytes(StandardCharsets.UTF_8));
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException failure) {
            Logger.logError(LOG_TAG, "Could not publish the shell environment: " + failure.getMessage());
        }
    }
}
