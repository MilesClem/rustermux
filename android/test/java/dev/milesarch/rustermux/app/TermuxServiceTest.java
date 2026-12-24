package dev.milesarch.rustermux.app;

import android.app.Application;
import android.content.Intent;
import android.os.Looper;

import dev.milesarch.rustermux.app.terminal.SessionRegistry;
import dev.milesarch.rustermux.app.terminal.TermuxTerminalSessionServiceClient;
import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest.Environment;
import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest.Privilege;
import dev.milesarch.rustermux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import dev.milesarch.rustermux.shared.termux.settings.config.TermuxConfig;
import dev.milesarch.rustermux.terminal.TerminalEmulator;
import dev.milesarch.rustermux.terminal.TerminalSession;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.milesarch.rustermux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR;
import static dev.milesarch.rustermux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
import static dev.milesarch.rustermux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class TermuxServiceTest {
    @Test
    public void cursorPolicyReloadUpdatesExistingSessionsWithoutAnActivity() throws Exception {
        TermuxConfig config = TermuxConfig.get(RuntimeEnvironment.getApplication());
        Files.write(config.file().toPath(), "version = 1\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(config.diagnostic(), config.reload());
        ServiceController<TermuxService> controller = Robolectric.buildService(TermuxService.class).create();
        try {
            TerminalEmulator first = registerSession(controller.get()).getEmulator();
            TerminalEmulator second = registerSession(controller.get()).getEmulator();
            byte[] underline = "\u001b[4 q".getBytes(StandardCharsets.UTF_8);
            first.append(underline, underline.length);

            reload(config, "[fonts]\nsize-px = 22\n");
            assertEquals(TERMINAL_CURSOR_STYLE_UNDERLINE, first.getCursorStyle());
            assertEquals(TERMINAL_CURSOR_STYLE_BLOCK, second.getCursorStyle());

            reload(config, "[terminal]\ncursor-style = 'bar'\n");
            assertEquals(TERMINAL_CURSOR_STYLE_BAR, first.getCursorStyle());
            assertEquals(TERMINAL_CURSOR_STYLE_BAR, second.getCursorStyle());
        } finally {
            controller.destroy();
        }
    }

    @Test
    public void privateBinderKeepsSessionsIndependentOfTheObserver() {
        ServiceController<TermuxService> controller = Robolectric.buildService(TermuxService.class).create();
        TermuxService service = controller.get();
        TermuxService.LocalBinder binder = binder(service);
        RecordingObserver former = new RecordingObserver();
        TermuxService.Observation formerSubscription = binder.observe(former);
        try {
            assertEquals(1, former.states.size());
            assertTrue(binder.state().sessions().isEmpty());

            TerminalSession terminal = registerSession(service, Environment.ANDROID);
            RecordingObserver current = new RecordingObserver();
            TermuxService.Observation currentSubscription = binder.observe(current);
            try {
                formerSubscription.close();
                TermuxService.SessionState initial = current.states.get(0);
                assertEquals(terminal.mHandle, initial.sessions().get(0).id);
                assertEquals(Environment.ANDROID, initial.sessions().get(0).environment);
                assertEquals(Privilege.APPLICATION, initial.sessions().get(0).privilege);
                assertThrows(UnsupportedOperationException.class, initial.sessions()::clear);
                assertTrue(binder.renameSession(terminal.mHandle, "  Renamed  "));
                assertNull(initial.sessions().get(0).name);
                assertEquals("Renamed", current.states.get(current.states.size() - 1).sessions().get(0).name);

                service.onTerminalEvent(TermuxService.SessionEventKind.BELL, terminal);
                assertEquals(List.of(new TermuxService.SessionEvent(TermuxService.SessionEventKind.BELL,
                    terminal.mHandle, null, 0)), current.events);
                assertEquals(List.of(), former.events);
                byte[] title = "\u001b]0;native title\u0007".getBytes(StandardCharsets.UTF_8);
                terminal.getEmulator().append(title, title.length);
                assertNull(initial.sessions().get(0).title);
                assertEquals("native title", binder.state().sessions().get(0).title);
                assertEquals(new TermuxService.SessionEvent(TermuxService.SessionEventKind.TITLE_CHANGED,
                    terminal.mHandle, "native title", 0), current.events.get(1));
                assertEquals(terminal.mHandle, binder.snapshotViewport(terminal.mHandle, 0, 1).sessionId());
                assertNull(binder.snapshotViewport("unknown", 0, 1));
                assertFalse(binder.offerInput(terminal.mHandle, new byte[]{'x'}, 0, 1));
            } finally {
                currentSubscription.close();
            }
            assertTrue(binder.renameSession(terminal.mHandle, "Still owned"));
            assertEquals("Still owned", binder.state().sessions().get(0).name);
        } finally {
            formerSubscription.close();
            controller.destroy();
        }
        assertTrue(binder.state().stopping());
        assertEquals(TermuxService.LaunchStatus.STOPPING, binder.requestSession(Environment.ANDROID).status());
    }

    @Test
    public void privateBinderRejectsOtherThreadsAndEnforcesAdmissionWithoutStartingAProcess() throws Exception {
        ServiceController<TermuxService> controller = Robolectric.buildService(TermuxService.class).create();
        try {
            TermuxService service = controller.get();
            TermuxService.LocalBinder binder = binder(service);
            AtomicReference<Throwable> outcome = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    binder.state();
                } catch (RuntimeException error) {
                    outcome.set(error);
                }
            });
            worker.start();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertTrue(outcome.get() instanceof IllegalStateException);

            service.onStartCommand(new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE), 0, 1);
            assertTrue(binder.state().sessions().isEmpty());
            assertEquals(0, binder.state().pendingRequests());
            for (int i = 0; i < TermuxService.MAX_SESSIONS; i++) registerSession(service);
            assertEquals(TermuxService.LaunchStatus.LIMIT_REACHED, binder.requestSession(Environment.ANDROID).status());
            assertEquals(TermuxService.MAX_SESSIONS, binder.state().sessions().size());
        } finally {
            controller.destroy();
        }
    }

    @Test
    public void pendingBootstrapRequestsRemainOwnedWhenTheFrontendUnbinds() {
        TermuxInstaller.BootstrapState previous = TermuxInstaller.bootstrapState();
        ReflectionHelpers.setStaticField(TermuxInstaller.class, "bootstrapState", TermuxInstaller.BootstrapState.INSTALLING);
        ServiceController<TermuxService> controller = Robolectric.buildService(TermuxService.class).create();
        try {
            TermuxService service = controller.get();
            TermuxService.LocalBinder binder = binder(service);
            service.onStartCommand(null, 0, 1);
            assertEquals(TermuxService.LaunchStatus.WAITING_FOR_BOOTSTRAP,
                binder.requestSession(Environment.USERLAND).status());
            assertTrue(service.onUnbind(new Intent()));
            assertFalse(shadowOf(service).isStoppedBySelf());
            service.onRebind(new Intent());
            assertEquals(1, binder.state().pendingRequests());

            binder.cancelPendingSessions();
            assertEquals(0, binder.state().pendingRequests());
            assertEquals(TermuxService.BootstrapStatus.INSTALLING, binder.state().bootstrap());
            assertFalse(shadowOf(service).isStoppedBySelf());
            service.onUnbind(new Intent());
            assertTrue(shadowOf(service).isStoppedBySelf());
        } finally {
            controller.destroy();
            ReflectionHelpers.setStaticField(TermuxInstaller.class, "bootstrapState", previous);
        }
    }

    private static TermuxService.LocalBinder binder(TermuxService service) {
        return (TermuxService.LocalBinder) service.onBind(new Intent());
    }

    private static final class RecordingObserver implements TermuxService.SessionObserver {
        final List<TermuxService.SessionState> states = new ArrayList<>();
        final List<TermuxService.SessionEvent> events = new ArrayList<>();

        @Override
        public void onStateChanged(TermuxService.SessionState state) {
            states.add(state);
        }

        @Override
        public void onEvent(TermuxService.SessionEvent event) {
            events.add(event);
        }
    }

    private static TerminalSession registerSession(TermuxService service) {
        return registerSession(service, Environment.USERLAND);
    }

    private static TerminalSession registerSession(TermuxService service, Environment environment) {
        SessionRegistry<TerminalSession> sessions = ReflectionHelpers.getField(service, "sessions");
        TermuxTerminalSessionServiceClient client = ReflectionHelpers.getField(service, "terminalClient");
        TerminalSession session = new TerminalSession(null, client);
        // Exercise the service-owned emulator without starting an Android PTY on the host.
        TerminalEmulator emulator = new TerminalEmulator(session, 80, 24, 8, 16, null, client);
        ReflectionHelpers.setField(session, "mEmulator", emulator);
        sessions.create(session.mHandle, null, session, Privilege.APPLICATION, environment);
        return session;
    }

    private static void reload(TermuxConfig config, String settings) throws Exception {
        Files.write(config.file().toPath(), ("version = 1\n" + settings).getBytes(StandardCharsets.UTF_8));
        AtomicReference<TermuxConfig.Update> completed = new AtomicReference<>();
        config.reloadAsync(completed::set);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (completed.get() == null && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            if (completed.get() == null) Thread.sleep(5);
        }
        assertTrue("Configuration reload did not complete", completed.get() != null);
        assertTrue(completed.get().diagnostic(), completed.get().succeeded());
    }
}
