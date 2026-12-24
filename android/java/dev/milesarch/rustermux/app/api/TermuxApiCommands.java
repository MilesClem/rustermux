package dev.milesarch.rustermux.app.api;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;

import dev.milesarch.rustermux.shared.logger.Logger;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Installs the APK's API and settings wrappers outside the package manager's prefix. */
public final class TermuxApiCommands {
    private static final String LOG_TAG = "TermuxApiCommands";
    private static final String ASSET_PATH = "termux-api";

    private TermuxApiCommands() {}

    public static synchronized void install(Context context) {
        File root = new File(TermuxConstants.TERMUX_APP.API_COMMANDS_DIR_PATH);
        File nativeClient = new File(context.getApplicationInfo().nativeLibraryDir, "libtermux-api-client.so");
        File marker = new File(root, "apk-state");
        File bin = new File(root, "bin");
        File libexec = new File(root, "libexec");
        File launcher = new File(libexec, "termux-api");

        try {
            if (!nativeClient.canExecute()) {
                throw new IOException("APK API executable is missing or inaccessible: " + nativeClient);
            }

            for (File directory : new File[]{root, bin, libexec}) {
                Files.createDirectories(directory.toPath());
                if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Invalid bundled commands directory");
                }
            }

            String state = nativeClient.getAbsolutePath() + "\n" +
                new File(context.getApplicationInfo().sourceDir).lastModified() + "\n";
            if (bin.isDirectory() && launcher.canExecute() && marker.isFile()) {
                try (InputStream input = new FileInputStream(marker)) {
                    if (state.equals(readText(input))) return;
                }
            }

            installAssets(context, "bin", bin);
            installScript(context, "shell/termux-reload-settings", new File(bin, "termux-reload-settings"));
            installLauncher(nativeClient, launcher);
            installPala(new File(context.getApplicationInfo().nativeLibraryDir, "libpala.so"), new File(bin, "pala"));
            // dpkg-compatible entry points dispatch through pala.
            for (String tool : new String[]{"dpkg", "dpkg-query", "dpkg-divert", "update-alternatives"}) {
                installSymlink(new File("pala"), new File(bin, tool));
            }
            try (InputStream fingerprints = context.getAssets().open(ASSET_PATH + "/retired-wrappers.sha256")) {
                removeRetiredWrappers(root.toPath(), fingerprints);
            }
            writeFile(marker, state, 0600);
        } catch (IOException | ErrnoException e) {
            Logger.logError(LOG_TAG, "Could not install the bundled Termux API commands: " + e);
        }
    }

    private static void installAssets(Context context, String subdirectory, File outputDirectory)
        throws IOException, ErrnoException {
        String assetDirectory = ASSET_PATH + "/" + subdirectory;
        String[] assets = context.getAssets().list(assetDirectory);
        if (assets == null || assets.length == 0) {
            throw new IOException("APK assets are missing from " + assetDirectory);
        }

        for (String name : assets) {
            installScript(context, assetDirectory + "/" + name, new File(outputDirectory, name));
        }
    }

    static void removeRetiredWrappers(Path root, InputStream fingerprints) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(fingerprints, StandardCharsets.US_ASCII))) {
            String record;
            while ((record = reader.readLine()) != null) {
                if (record.isEmpty() || record.startsWith("#")) continue;
                String[] parts = record.split(" ");
                if (parts.length < 2 || !parts[0].matches("(bin|libexec)/termux-[a-z0-9-]+")) {
                    throw new IOException("Invalid retired wrapper fingerprint record");
                }
                Path wrapper = root.resolve(parts[0]);
                if (!Files.isDirectory(wrapper.getParent(), LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(wrapper, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(wrapper) > 64 * 1024) continue;

                byte[] content;
                try (InputStream input = Files.newInputStream(wrapper, LinkOption.NOFOLLOW_LINKS)) {
                    content = input.readNBytes(64 * 1024 + 1);
                }
                String digest = sha256(content);
                for (int i = 1; i < parts.length; i++) {
                    if (digest.equals(parts[i])) {
                        Files.deleteIfExists(wrapper);
                        break;
                    }
                }
            }
        }
    }

    private static String sha256(byte[] content) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(content);
            StringBuilder digest = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) {
                digest.append(Character.forDigit((value >> 4) & 0xf, 16));
                digest.append(Character.forDigit(value & 0xf, 16));
            }
            return digest.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Missing SHA-256 implementation", exception);
        }
    }

    private static void installScript(Context context, String assetPath, File destination)
        throws IOException, ErrnoException {
        try (InputStream input = context.getAssets().open(assetPath)) {
            String script = readText(input)
                .replace("@TERMUX_PREFIX@", TermuxConstants.TERMUX_PREFIX_DIR_PATH)
                .replace("@TERMUX_API_ROOT@", TermuxConstants.TERMUX_APP.API_COMMANDS_DIR_PATH);
            writeFile(destination, script, 0700);
        }
    }

    private static void installLauncher(File client, File launcher) throws IOException, ErrnoException {
        File temporary = File.createTempFile("api-client", ".tmp", launcher.getParentFile());
        try {
            if (!temporary.delete()) throw new IOException("Could not replace " + temporary);
            Os.symlink(client.getAbsolutePath(), temporary.getAbsolutePath());
            Os.rename(temporary.getAbsolutePath(), launcher.getAbsolutePath());
        } finally {
            temporary.delete();
        }
    }

    private static void installPala(File client, File destination) throws IOException, ErrnoException {        if (!client.canExecute()) {
            throw new IOException("APK pala executable is missing or inaccessible: " + client);
        }
        File temporary = File.createTempFile("pala", ".tmp", destination.getParentFile());
        try {
            if (!temporary.delete()) throw new IOException("Could not replace " + temporary);
            try (FileInputStream input = new FileInputStream(client);
                 FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                output.getFD().sync();
            }
            Os.chmod(temporary.getAbsolutePath(), 0700);
            Os.rename(temporary.getAbsolutePath(), destination.getAbsolutePath());
        } finally {
            temporary.delete();
        }
    }

    private static void installSymlink(File target, File link) throws IOException, ErrnoException {
        File temporary = File.createTempFile("pala-link", ".tmp", link.getParentFile());
        try {
            if (!temporary.delete()) throw new IOException("Could not replace " + temporary);
            Os.symlink(target.getPath(), temporary.getAbsolutePath());
            Os.rename(temporary.getAbsolutePath(), link.getAbsolutePath());
        } finally {
            temporary.delete();
        }
    }

    private static void writeFile(File path, String contents, int mode) throws IOException, ErrnoException {
        File temporary = File.createTempFile("api-command", ".tmp", path.getParentFile());
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(contents.getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            Os.chmod(temporary.getAbsolutePath(), mode);
            Os.rename(temporary.getAbsolutePath(), path.getAbsolutePath());
        } finally {
            temporary.delete();
        }
    }

    private static String readText(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }
}
