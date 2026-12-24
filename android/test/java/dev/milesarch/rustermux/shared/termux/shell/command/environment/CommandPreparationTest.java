package dev.milesarch.rustermux.shared.termux.shell.command.environment;

import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest;
import dev.milesarch.rustermux.process.LaunchSpec;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public class CommandPreparationTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void preservesScriptOptionsAndEveryUserArgument() throws IOException {
        Path script = temp.newFile("tool 雪 'name'").toPath();
        Files.write(script, "#!  /usr/bin/env\t-S bash -x\nprintf test\n".getBytes(StandardCharsets.UTF_8));
        List<String> arguments = List.of("", "two words", "$HOME", "echo; id", "'雪'");
        List<String> command = CommandPreparation.prepareArguments(script, arguments, Path.of("/termux/bin"));
        assertEquals(List.of("/termux/bin/env", "-S bash -x", script.toString(),
            "", "two words", "$HOME", "echo; id", "'雪'"), command);
    }

    @Test
    public void acceptsRelativeExecutableUnderTheActualDirectory() throws IOException {
        Path directory = temp.newFolder("selected work directory").toPath();
        Path script = Files.createFile(directory.resolve("my script"));
        assertEquals(script, CommandPreparation.resolveExecutable(directory, "./my script", "/system/bin").normalize());
        assertThrows(IOException.class, () -> CommandPreparation.resolveExecutable(directory,
            "./missing", "/system/bin"));
        assertThrows(IOException.class, () -> CommandPreparation.resolveDirectory(directory, "absent"));
    }

    @Test
    public void unknownBinaryIsNotPassedToTheShell() throws IOException {
        Path executable = temp.newFile("binary").toPath();
        Files.write(executable, new byte[]{9, 8, 0, 1, 2});
        assertEquals(List.of(executable.toString(), "arg"),
            CommandPreparation.prepareArguments(executable, List.of("arg"), Path.of("/termux/bin")));
    }

    @Test
    public void nativeDirectoriesFallBackWithoutCreatingOrUsingUserlandPaths() throws IOException {
        Path files = temp.newFolder("files").toPath();
        Path cache = temp.newFolder("cache").toPath();
        Path packageHome = files.resolve("home");
        Files.createSymbolicLink(files.resolve("native-home"), packageHome);
        Files.createFile(cache.resolve("native-tmp"));

        NativeShellDirectories directories = NativeShellDirectories.resolve(files, cache, "missing", Path.of("/"));

        assertEquals(files, directories.home());
        assertEquals(cache, directories.temporary());
        assertEquals(files, directories.working());
        assertFalse(Files.exists(packageHome));
    }

    @Test
    public void nativeDirectoriesOmitUnavailablePrivatePathsAndUseSystemWorkingDirectory() throws IOException {
        Path blocked = temp.newFile("not a directory").toPath();
        Path system = temp.newFolder("system").toPath();
        NativeShellDirectories directories = NativeShellDirectories.resolve(blocked, null, "unknown", system);

        assertNull(directories.home());
        assertNull(directories.temporary());
        assertEquals(system, directories.working());
    }

    @Test
    public void androidLaunchLeavesShebangResolutionToTheKernel() throws IOException {
        Path script = temp.newFile("native-script").toPath();
        Files.write(script, "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(script.toString(), "two words"),
            CommandPreparation.prepareArguments(script, List.of("two words"), null));
    }

    @Test
    public void rejectsInvalidInterpreterDirectivesWithoutInvokingAShell() throws IOException {
        Path script = temp.newFile("bad-shebang").toPath();
        Path legacy = Path.of("/termux/bin");
        for (String directive : List.of("#!   \n", "#!/bin/" + "x".repeat(256), "#!/bin/sh\0ignored")) {
            Files.write(script, directive.getBytes(StandardCharsets.UTF_8));
            assertThrows(IOException.class, () -> CommandPreparation.prepareArguments(script, List.of(), legacy));
        }
        Files.write(script, "echo test\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(script.toString()), CommandPreparation.prepareArguments(script, List.of(), legacy));
    }

    @Test
    public void nativeProfileRetainsRuntimePathsAndDiscardsApplicationOverrides() {
        Map<String, String> nativeEnvironment = CommandPreparation.androidEnvironment(Map.of(
            "ANDROID_ART_ROOT", "/apex/com.android.art", "BOOTCLASSPATH", "/apex/javalib/core.jar",
            "PATH", ":/app/bin", "HOME", "/some/home", "TMPDIR", "/data/local/tmp",
            "PREFIX", "/app/usr", "ENV", "/app/startup", "LD_PRELOAD", "/app/lib.so",
            "BASH_ENV", "/app/bashrc", "TERMUX_VERSION", "1"));
        assertEquals("/apex/com.android.art", nativeEnvironment.get("ANDROID_ART_ROOT"));
        assertEquals("/apex/javalib/core.jar", nativeEnvironment.get("BOOTCLASSPATH"));
        for (String excluded : List.of("HOME", "TMPDIR", "PREFIX", "ENV", "LD_PRELOAD", "BASH_ENV", "TERMUX_VERSION"))
            assertFalse(nativeEnvironment.containsKey(excluded));
        for (String directory : nativeEnvironment.get("PATH").split(":", -1))
            assertEquals('/', directory.charAt(0));
    }

    @Test
    public void keepsArgvZeroSeparateFromTheExecutable() {
        CommandPreparation.Prepared launch = new CommandPreparation.Prepared(Path.of("/"), List.of("/path/sh", ""), Map.of(), "-sh");
        LaunchSpec prepared = launch.nativeLaunch(LaunchSpec.Interaction.PTY);
        assertEquals("/path/sh", prepared.executable());
        assertEquals("-sh", prepared.argv0());
        assertEquals(List.of(""), prepared.arguments());
        assertEquals(List.of("/path/sh", ""), launch.command());
    }

    @Test
    public void privilegedLaunchesRejectNonInteractiveAndInjectedArguments() {
        assertThrows(IllegalArgumentException.class, () -> new ExecutionRequest(ExecutionRequest.Interaction.PROCESS,
            ExecutionRequest.Environment.ANDROID, ExecutionRequest.Privilege.AUTHORIZED_PROVIDER,
            null, null, null, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionRequest(ExecutionRequest.Interaction.PTY,
            ExecutionRequest.Environment.ANDROID, ExecutionRequest.Privilege.AUTHORIZED_PROVIDER,
            null, new String[]{"-c", "id"}, null, Map.of()));
    }

    @Test
    public void requestCopiesInputsAndEnvironmentFileEscapesShellExpansion() {
        String[] arguments = {"original"};
        Map<String, String> variables = new HashMap<>(Map.of("VAR", "$HOME`cmd`\\\""));
        ExecutionRequest request = new ExecutionRequest(ExecutionRequest.Interaction.PROCESS,
            ExecutionRequest.Environment.USERLAND, ExecutionRequest.Privilege.APPLICATION,
            "tool", arguments, null, variables);
        arguments[0] = "mutated";
        variables.put("VAR", "changed");
        assertEquals(List.of("original"), request.arguments);
        assertEquals("export VAR=\"\\$HOME\\`cmd\\`\\\\\\\"\"\n", CommandPreparation.dotenv(request.environment));
    }
}
