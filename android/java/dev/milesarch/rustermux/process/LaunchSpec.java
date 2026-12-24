package dev.milesarch.rustermux.process;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Immutable, resolved inputs to execve. Arguments are ordered and exclude argv[0]. */
public final class LaunchSpec {

    private final Interaction interaction;
    private final String executable;
    private final String argv0;
    private final List<String> arguments;
    private final Map<String, String> environment;
    private final String directory;

    public enum Interaction { PTY, PROCESS }

    private static final Pattern VARIABLE_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z_0-9]*");

    public LaunchSpec(Interaction interaction, String executable, String argv0,
                      List<String> arguments, Map<String, String> environment, String directory) {
        Objects.requireNonNull(interaction);
        validateText(executable, "executable");
        validateText(argv0, "argv[0]");
        validateText(directory, "working directory");
        if (!executable.startsWith("/") || !directory.startsWith("/")) {
            throw new IllegalArgumentException("Process executable and working directory must be absolute");
        }
        arguments = List.copyOf(arguments);
        for (String argument : arguments) validateText(argument, "argument");
        environment = Map.copyOf(environment);
        for (var variable : environment.entrySet()) {
            if (!VARIABLE_NAME.matcher(variable.getKey()).matches()) {
                throw new IllegalArgumentException("Invalid process environment variable name");
            }
            validateText(variable.getValue(), "environment variable");
        }
        this.interaction = interaction;
        this.executable = executable;
        this.argv0 = argv0;
        this.arguments = arguments;
        this.environment = environment;
        this.directory = directory;
    }

    public Interaction interaction() { return interaction; }

    public String executable() { return executable; }

    public String argv0() { return argv0; }

    public List<String> arguments() { return arguments; }

    public Map<String, String> environment() { return environment; }

    public String directory() { return directory; }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof LaunchSpec that)) return false;
        return interaction == that.interaction && Objects.equals(executable, that.executable)
            && Objects.equals(argv0, that.argv0) && Objects.equals(arguments, that.arguments)
            && Objects.equals(environment, that.environment) && Objects.equals(directory, that.directory);
    }

    @Override public int hashCode() {
        return Objects.hash(interaction, executable, argv0, arguments, environment, directory);
    }

    @Override public String toString() {
        return "LaunchSpec[interaction=" + interaction + ", executable=" + executable + ", argv0=" + argv0
            + ", arguments=" + arguments + ", environment=" + environment + ", directory=" + directory + "]";
    }

    private static void validateText(String text, String field) {
        Objects.requireNonNull(text, field);
        if (text.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException("Invalid process " + field);
        }
    }

    Encoded encode() {
        byte[][] argv = new byte[arguments.size() + 1][];
        argv[0] = bytes(argv0);
        for (int i = 0; i < arguments.size(); i++) argv[i + 1] = bytes(arguments.get(i));

        byte[][] envp = new byte[environment.size()][];
        int i = 0;
        for (var variable : new TreeMap<>(environment).entrySet()) {
            envp[i++] = bytes(variable.getKey() + "=" + variable.getValue());
        }
        return new Encoded(bytes(executable), bytes(directory), argv, envp);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static final class Encoded {
        private final byte[] executable;
        private final byte[] directory;
        private final byte[][] argv;
        private final byte[][] envp;

        Encoded(byte[] executable, byte[] directory, byte[][] argv, byte[][] envp) {
            this.executable = executable;
            this.directory = directory;
            this.argv = argv;
            this.envp = envp;
        }

        byte[] executable() { return executable; }

        byte[] directory() { return directory; }

        byte[][] argv() { return argv; }

        byte[][] envp() { return envp; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Encoded that)) return false;
            return Objects.equals(executable, that.executable) && Objects.equals(directory, that.directory)
                && Objects.equals(argv, that.argv) && Objects.equals(envp, that.envp);
        }

        @Override public int hashCode() { return Objects.hash(executable, directory, argv, envp); }

        @Override public String toString() {
            return "Encoded[executable=" + executable + ", directory=" + directory
                + ", argv=" + argv + ", envp=" + envp + "]";
        }
    }
}
