package dev.milesarch.rustermux.shared.termux.shell.command.environment;

import androidx.annotation.Nullable;

import dev.milesarch.rustermux.process.LaunchSpec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Portable path, argument and environment handling for process launches. */
public final class CommandPreparation {

    private CommandPreparation() {}

    /** Native spawn consumes the executable path and an independent argv[0]. */
    public static final class Prepared {
        private final Path directory;
        private final List<String> command;
        private final Map<String, String> environment;
        private final String argv0;

        public Prepared(Path directory, List<String> command, Map<String, String> environment, String argv0) {
            this.directory = directory;
            this.command = List.copyOf(command);
            this.environment = Map.copyOf(environment);
            this.argv0 = argv0;
        }

        public Path directory() { return directory; }

        public List<String> command() { return command; }

        public Map<String, String> environment() { return environment; }

        public String argv0() { return argv0; }

        public LaunchSpec nativeLaunch(LaunchSpec.Interaction interaction) {
            return new LaunchSpec(interaction, command.get(0), argv0, command.subList(1, command.size()),
                environment, directory.toString());
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Prepared that)) return false;
            return java.util.Objects.equals(directory, that.directory)
                && java.util.Objects.equals(command, that.command)
                && java.util.Objects.equals(environment, that.environment)
                && java.util.Objects.equals(argv0, that.argv0);
        }

        @Override public int hashCode() {
            return java.util.Objects.hash(directory, command, environment, argv0);
        }

        @Override public String toString() {
            return "Prepared[directory=" + directory + ", command=" + command
                + ", environment=" + environment + ", argv0=" + argv0 + "]";
        }
    }

    // Android init and derive_classpath export the system/runtime values below. Fixed
    // executable directories avoid trusting PATH or loader and startup variables from the app.
    private static final String ANDROID_PATH =
        "/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:" +
            "/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin";
    private static final List<String> ANDROID_RUNTIME_VARIABLES = List.of(
        "ANDROID_ASSETS", "ANDROID_DATA", "ANDROID_ROOT", "ANDROID_STORAGE", "EXTERNAL_STORAGE",
        "ANDROID_RUNTIME_ROOT", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
        "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH");

    static Map<String, String> androidEnvironment(Map<String, String> inherited) {
        Map<String, String> result = new TreeMap<>();
        for (String name : ANDROID_RUNTIME_VARIABLES) {
            String value = inherited.get(name);
            if (value != null) result.put(name, value);
        }
        result.put("PATH", ANDROID_PATH);
        result.put("LANG", "en_US.UTF-8");
        result.put("TERM", "xterm-256color");
        result.put("COLORTERM", "truecolor");
        return result;
    }

    static Path resolveDirectory(Path home, @Nullable String value) throws IOException {
        if (value != null && value.isEmpty()) {
            throw new IOException("The working directory is empty");
        }
        if (value == null) Files.createDirectories(home);
        Path directory = value == null ? home : home.resolve(value);
        if (Files.isDirectory(directory)) return directory.toAbsolutePath();
        throw new IOException("The requested working directory is unavailable: " + directory);
    }

    static Path resolveExecutable(Path directory, String executable, @Nullable String path) throws IOException {
        if (executable.isEmpty()) throw new IOException("The executable is empty");
        if (executable.indexOf('/') >= 0) {
            Path candidate = directory.resolve(executable);
            // For an explicit path, let execve report the definitive access or format error.
            if (Files.isRegularFile(candidate)) return candidate;
        } else if (path != null) {
            for (String element : path.split(":", -1)) {
                Path candidate = directory.resolve(element).resolve(executable);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate;
            }
        }
        throw new IOException("The requested executable is unavailable: " + executable);
    }

    /** Translate legacy /bin and /usr/bin shebangs without interpreting the user's arguments. */
    static List<String> prepareArguments(Path executable, List<String> arguments,
                                         @Nullable Path legacyInterpreterDirectory) throws IOException {
        List<String> command = new ArrayList<>();
        if (legacyInterpreterDirectory != null) {
            addTermuxInterpreter(command, executable, legacyInterpreterDirectory);
        }
        command.add(executable.toString());
        command.addAll(arguments);
        return command;
    }

    private static void addTermuxInterpreter(List<String> command, Path executable,
                                           Path interpreterDirectory) throws IOException {
        byte[] header;
        try (InputStream input = Files.newInputStream(executable)) {
            header = input.readNBytes(256);
        } catch (AccessDeniedException failure) {
            // An execute-only binary may still be launched by the kernel.
            if (!Files.isExecutable(executable)) throw failure;
            return;
        }
        if (header.length < 2 || header[0] != '#' || header[1] != '!') return;
        int end = 2;
        while (end < header.length && header[end] != '\n' && header[end] != 0) end++;
        if (end == header.length && header.length == 256)
            throw new IOException("The interpreter directive exceeds the supported length");
        if (end < header.length && header[end] == 0)
            throw new IOException("The interpreter directive contains a NUL byte");
        String directive = StandardCharsets.UTF_8.newDecoder()
            .decode(ByteBuffer.wrap(header, 2, end - 2)).toString().trim();
        if (directive.isEmpty()) throw new IOException("The interpreter directive is empty");
        int split = 0;
        while (split < directive.length() && directive.charAt(split) != ' ' &&
                directive.charAt(split) != '\t') split++;
        String interpreter = directive.substring(0, split);
        int directoryLength = interpreter.startsWith("/bin/") ? 5 : interpreter.startsWith("/usr/bin/") ? 9 : 0;
        if (directoryLength > 0 && interpreter.length() > directoryLength &&
            interpreter.indexOf('/', directoryLength) < 0) {
            command.add(interpreterDirectory.resolve(interpreter.substring(directoryLength)).toString());
            String option = directive.substring(split).trim();
            if (!option.isEmpty()) command.add(option);
        }
    }

    static String dotenv(Map<String, String> values) {
        StringBuilder output = new StringBuilder();
        new TreeMap<>(values).forEach((name, value) -> {
            output.append("export ").append(name).append("=\"");
            for (int i = 0; i < value.length(); i++) {
                char character = value.charAt(i);
                if (character == '"' || character == '\\' || character == '$' || character == '`') output.append('\\');
                output.append(character);
            }
            output.append("\"\n");
        });
        return output.toString();
    }
}
