package dev.milesarch.rustermux.shared.shell.command.runner.app;

import android.content.Context;

import androidx.annotation.Nullable;

import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest;
import dev.milesarch.rustermux.shared.termux.shell.command.environment.CommandPreparation;
import dev.milesarch.rustermux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import dev.milesarch.rustermux.process.LaunchSpec;
import dev.milesarch.rustermux.process.NativeProcess;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

/** Owns an independent background command and returns its outcome once. */
public final class AppShell {
    private static final BackgroundWorkers WORKERS = new BackgroundWorkers(4);
    private final AtomicReference<Listener> listener;

    private AppShell(Listener listener) {
        this.listener = new AtomicReference<>(listener);
    }

    @Nullable
    public static AppShell launch(Context context, ExecutionRequest request, Listener listener) {
        if (request.interaction != ExecutionRequest.Interaction.PROCESS ||
            request.privilege != ExecutionRequest.Privilege.APPLICATION) {
            throw new IllegalArgumentException("Background execution requires an ordinary process request");
        }
        AppShell shell = new AppShell(listener);
        Context appContext = context.getApplicationContext();
        return WORKERS.tryExecute(() -> shell.execute(appContext, request)) ? shell : null;
    }

    private void execute(Context context, ExecutionRequest request) {
        try {
            CommandPreparation.Prepared command = TermuxShellEnvironment.prepare(context, request);
            NativeProcess.run(command.nativeLaunch(LaunchSpec.Interaction.PROCESS),
                status -> notifyExit(status, null), failure -> notifyExit(null, failure));
        } catch (IOException | RuntimeException failure) {
            notifyExit(null, failure);
        } catch (LinkageError failure) {
            notifyExit(null, new IOException("Could not load the native process runner", failure));
        }
    }

    private void notifyExit(Integer exitCode, Exception startupFailure) {
        Listener finished = listener.getAndSet(null);
        if (finished != null) finished.onExit(this, exitCode, startupFailure);
    }

    /** The detached process may finish without keeping a stopped service alive. */
    public void detach() {
        listener.set(null);
    }

    public static int activeCount() {
        return WORKERS.activeCount();
    }

    public interface Listener {
        /** Exactly one of the exit code and the startup exception is available. */
        void onExit(AppShell shell, Integer exitCode, Exception startupFailure);
    }
}
