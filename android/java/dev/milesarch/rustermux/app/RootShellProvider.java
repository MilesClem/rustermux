package dev.milesarch.rustermux.app;

import dev.milesarch.rustermux.process.LaunchSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** The conventional interactive provider delegates all authorization to the device. */
final class RootShellProvider {
    private static final List<Path> SYSTEM_PROVIDERS = List.of(Path.of("/system/bin/su"), Path.of("/system/xbin/su"));

    private RootShellProvider() {}

    static LaunchSpec prepare() throws IOException {
        for (Path provider : SYSTEM_PROVIDERS) {
            if (Files.isRegularFile(provider) && Files.isExecutable(provider)) {
                String executable = provider.toString();
                return new LaunchSpec(LaunchSpec.Interaction.PTY, executable, executable, List.of(),
                    Map.of("PATH", "/system/bin:/system/xbin", "TERM", "xterm-256color", "PWD", "/"), "/");
            }
        }
        throw new IOException("No accessible system Root provider was found");
    }
}
