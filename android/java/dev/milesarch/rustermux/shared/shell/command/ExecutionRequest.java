package dev.milesarch.rustermux.shared.shell.command;

import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable launch inputs. Process handles and results belong to the corresponding runner. */
public final class ExecutionRequest {
    public enum Interaction { PTY, PROCESS }
    public enum Environment { USERLAND, ANDROID }
    public enum Privilege { APPLICATION, AUTHORIZED_PROVIDER }

    public final Interaction interaction;
    public final Environment profile;
    public final Privilege privilege;
    @Nullable public final String executable;
    @Nullable public final String workingDirectory;
    public final List<String> arguments;
    public final Map<String, String> environment;

    public ExecutionRequest(Interaction interaction, Environment profile, Privilege privilege,
                            @Nullable String executable, @Nullable String[] arguments,
                            @Nullable String workingDirectory, Map<String, String> environment) {
        this.interaction = Objects.requireNonNull(interaction);
        this.profile = Objects.requireNonNull(profile);
        this.privilege = Objects.requireNonNull(privilege);
        this.executable = executable;
        this.workingDirectory = workingDirectory;
        this.arguments = arguments == null ? Collections.emptyList() : List.copyOf(Arrays.asList(arguments));
        this.environment = Map.copyOf(environment);
        if (privilege == Privilege.AUTHORIZED_PROVIDER) {
            if (interaction != Interaction.PTY || profile != Environment.ANDROID || executable != null ||
                workingDirectory != null || !this.arguments.isEmpty() || !this.environment.isEmpty()) {
                throw new IllegalArgumentException("Root provider requests require their fixed interactive launch settings");
            }
        }
        if (profile == Environment.ANDROID && !this.environment.isEmpty())
            throw new IllegalArgumentException("The Android profile does not accept environment overrides");
    }

    public boolean requiresBootstrap() {
        return profile == Environment.USERLAND;
    }
}
