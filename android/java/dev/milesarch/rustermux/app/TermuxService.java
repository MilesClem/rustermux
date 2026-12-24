package dev.milesarch.rustermux.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import dev.milesarch.rustermux.R;
import dev.milesarch.rustermux.api.apis.SAFAPI;
import dev.milesarch.rustermux.api.util.ResultReturner;
import dev.milesarch.rustermux.app.terminal.SessionRegistry;
import dev.milesarch.rustermux.app.terminal.SessionRegistry.SessionInfo;
import dev.milesarch.rustermux.app.terminal.TermuxTerminalSessionServiceClient;
import dev.milesarch.rustermux.shared.android.PermissionUtils;
import dev.milesarch.rustermux.shared.data.IntentUtils;
import dev.milesarch.rustermux.shared.net.uri.UriUtils;
import dev.milesarch.rustermux.shared.shell.command.runner.app.AppShell;
import dev.milesarch.rustermux.shared.termux.settings.config.ConfigKeys;
import dev.milesarch.rustermux.shared.termux.settings.config.TermuxConfig;
import dev.milesarch.rustermux.shared.termux.settings.config.TerminalPalette;
import dev.milesarch.rustermux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import dev.milesarch.rustermux.shared.termux.shell.TermuxShellUtils;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;
import dev.milesarch.rustermux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import dev.milesarch.rustermux.shared.logger.Logger;
import dev.milesarch.rustermux.shared.notification.NotificationUtils;
import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest;
import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest.Environment;
import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest.Interaction;
import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest.Privilege;
import dev.milesarch.rustermux.shared.termux.shell.command.environment.CommandPreparation;
import dev.milesarch.rustermux.terminal.TerminalEmulator;
import dev.milesarch.rustermux.terminal.TerminalSession;
import dev.milesarch.rustermux.terminal.TerminalColors;
import dev.milesarch.rustermux.terminal.TerminalViewport;
import dev.milesarch.rustermux.process.LaunchSpec;
import dev.milesarch.rustermux.process.ProcessLaunchException;
import dev.milesarch.rustermux.process.PtyProcess;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.function.Consumer;

/** Private Android lifecycle adapter for session, PTY and background work. */
public final class TermuxService extends Service {
    public enum BootstrapStatus { UNAVAILABLE, INSTALLING, READY, FAILED }

    public enum LaunchStatus { STARTING, WAITING_FOR_BOOTSTRAP, QUEUED, LIMIT_REACHED, STOPPING, FAILED }

    public enum SessionEventKind {
        TITLE_CHANGED, BELL, INPUT_REJECTED, LAUNCH_FAILED, BOOTSTRAP_FAILED, QUEUED_LAUNCH_REJECTED,
        TERMINATION_UNCONFIRMED
    }

    public static final class LaunchResult {
        private final LaunchStatus status;
        private final @Nullable String sessionId;

        public LaunchResult(LaunchStatus status, @Nullable String sessionId) {
            this.status = status;
            this.sessionId = sessionId;
        }

        public LaunchStatus status() { return status; }

        public String sessionId() { return sessionId; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof LaunchResult that)) return false;
            return Objects.equals(status, that.status) && Objects.equals(sessionId, that.sessionId);
        }

        @Override public int hashCode() { return Objects.hash(status, sessionId); }

        @Override public String toString() {
            return "LaunchResult[" + "status=" + status + ", " + "sessionId=" + sessionId + "]";
        }
    }

    public static final class SessionState {
        private final List<SessionInfo> sessions;
        private final int pendingRequests;
        private final BootstrapStatus bootstrap;
        private final boolean stopping;

        public SessionState(List<SessionInfo> sessions, int pendingRequests, BootstrapStatus bootstrap,
                            boolean stopping) {
            this.sessions = List.copyOf(sessions);
            this.pendingRequests = pendingRequests;
            this.bootstrap = bootstrap;
            this.stopping = stopping;
        }

        public List<SessionInfo> sessions() { return sessions; }

        public int pendingRequests() { return pendingRequests; }

        public BootstrapStatus bootstrap() { return bootstrap; }

        public boolean stopping() { return stopping; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof SessionState that)) return false;
            return Objects.equals(sessions, that.sessions) && pendingRequests == that.pendingRequests
                && bootstrap == that.bootstrap && stopping == that.stopping;
        }

        @Override public int hashCode() { return Objects.hash(sessions, pendingRequests, bootstrap, stopping); }

        @Override public String toString() {
            return "SessionState[sessions=" + sessions + ", pendingRequests=" + pendingRequests
                + ", bootstrap=" + bootstrap + ", stopping=" + stopping + "]";
        }
    }

    /** A title is terminal-supplied text. Launch failures carry only an errno, when available. */
    public static final class SessionEvent {
        private final SessionEventKind kind;
        private final @Nullable String sessionId;
        private final @Nullable String title;
        private final int errno;

        public SessionEvent(SessionEventKind kind, @Nullable String sessionId, @Nullable String title, int errno) {
            this.kind = kind;
            this.sessionId = sessionId;
            this.title = title;
            this.errno = errno;
        }

        public SessionEventKind kind() { return kind; }

        public String sessionId() { return sessionId; }

        public String title() { return title; }

        public int errno() { return errno; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof SessionEvent that)) return false;
            return Objects.equals(kind, that.kind) && Objects.equals(sessionId, that.sessionId) && Objects.equals(title, that.title) && Objects.equals(errno, that.errno);
        }

        @Override public int hashCode() { return Objects.hash(kind, sessionId, title, errno); }

        @Override public String toString() {
            return "SessionEvent[" + "kind=" + kind + ", " + "sessionId=" + sessionId + ", " + "title=" + title + ", " + "errno=" + errno + "]";
        }
    }

    public interface SessionObserver {
        default void onStateChanged(SessionState state) {}
        default void onViewportChanged(String sessionId) {}
        default void onEvent(SessionEvent event) {}
    }

    public interface Observation extends AutoCloseable {
        @Override
        void close();
    }

    private static final class ObserverSlot {
        private final Object token;
        private final SessionObserver observer;

        ObserverSlot(Object token, SessionObserver observer) {
            this.token = token;
            this.observer = observer;
        }

        Object token() { return token; }

        SessionObserver observer() { return observer; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ObserverSlot that)) return false;
            return Objects.equals(token, that.token) && Objects.equals(observer, that.observer);
        }

        @Override public int hashCode() { return Objects.hash(token, observer); }

        @Override public String toString() {
            return "ObserverSlot[" + "token=" + token + ", " + "observer=" + observer + "]";
        }
    }

    /** A same-process API. Operations and callbacks are confined to the Android main looper. */
    public final class LocalBinder extends Binder {
        public SessionState state() {
            requireMainLooper();
            return sessionState();
        }

        /** Installs the sole observer and supplies its initial state synchronously. */
        public Observation observe(SessionObserver observer) {
            requireMainLooper();
            Object token = new Object();
            ObserverSlot slot = new ObserverSlot(token, Objects.requireNonNull(observer));
            frontendObserver = mWantsToStop ? null : slot;
            notifyObserver(slot, receiver -> receiver.onStateChanged(sessionState()));
            WeakReference<TermuxService> owner = new WeakReference<>(TermuxService.this);
            return () -> {
                requireMainLooper();
                TermuxService service = owner.get();
                if (service != null && service.frontendObserver != null && service.frontendObserver.token() == token) {
                    service.frontendObserver = null;
                }
            };
        }

        /** Enqueues or starts an ordinary interactive shell. The API supplies no privilege or argv. */
        public LaunchResult requestSession(Environment environment) {
            requireMainLooper();
            return requestShell(Objects.requireNonNull(environment));
        }

        public void cancelPendingSessions() {
            requireMainLooper();
            launchRequests.clear();
            updateSessionStateAndNotification();
        }

        public boolean selectSession(String id) {
            requireMainLooper();
            return updateRegistry(sessions.select(id));
        }

        public boolean selectNeighbor(int direction) {
            requireMainLooper();
            return updateRegistry(sessions.selectNeighbor(direction));
        }

        public boolean moveSession(String id, int direction) {
            requireMainLooper();
            return updateRegistry(sessions.move(id, direction));
        }

        public boolean renameSession(String id, String name) {
            requireMainLooper();
            String normalized = Objects.requireNonNull(name).trim();
            return updateRegistry(sessions.rename(id, normalized.isEmpty() ? null : normalized));
        }

        public boolean terminateSession(String id) {
            requireMainLooper();
            return TermuxService.this.terminateSession(id);
        }

        public boolean closeSession(String id) {
            requireMainLooper();
            return TermuxService.this.closeSession(id);
        }

        @Nullable
        public TerminalViewport snapshotViewport(String id, int topRow, int rowCount) {
            requireMainLooper();
            TerminalSession terminal = sessions.get(id);
            return terminal == null ? null : terminal.snapshotViewport(topRow, rowCount);
        }

        public boolean resize(String id, PtyProcess.Geometry geometry) {
            requireMainLooper();
            TerminalSession terminal = sessions.get(id);
            if (terminal == null) return false;
            terminal.updateSize(geometry.columns(), geometry.rows(), geometry.cellWidth(), geometry.cellHeight());
            onTerminalViewportChanged(terminal);
            return true;
        }

        public boolean offerInput(String id, byte[] data, int offset, int count) {
            requireMainLooper();
            TerminalSession terminal = sessions.get(id);
            return terminal != null && terminal.offerInput(data, offset, count);
        }

        /** Offers frontend-supplied text after terminal paste sanitization and framing. */
        public boolean paste(String id, String text) {
            requireMainLooper();
            TerminalSession terminal = sessions.get(id);
            return terminal != null && terminal.paste(Objects.requireNonNull(text));
        }

        public boolean reset(String id) {
            requireMainLooper();
            TerminalSession terminal = sessions.get(id);
            if (terminal == null) return false;
            terminal.reset();
            return true;
        }
    }

    private final IBinder mBinder = new LocalBinder();
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SessionRegistry<TerminalSession> sessions = new SessionRegistry<>();
    private final SessionLaunchRequests launchRequests = new SessionLaunchRequests(MAX_SESSIONS);
    private final List<AppShell> tasks = new ArrayList<>();
    private final TermuxTerminalSessionServiceClient terminalClient = new TermuxTerminalSessionServiceClient(this);
    private final Runnable configObserver = this::applyTerminalConfiguration;
    private final Runnable bootstrapObserver = this::onBootstrapChanged;

    public static final int MAX_SESSIONS = 8;
    private static final InteractiveProcessBudget INTERACTIVE_PROCESSES = new InteractiveProcessBudget(MAX_SESSIONS);
    private static final ThreadPoolExecutor TEMP_CLEANUP = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
        new SynchronousQueue<>(), work -> new Thread(work, "Userland temporary file cleanup"));
    private static final int INITIAL_COLUMNS = 80;
    private static final int INITIAL_ROWS = 24;

    private ObserverSlot frontendObserver;
    private TermuxConfig config;
    private TermuxConfig.Update appliedConfig;
    private boolean frontendBound;
    private boolean foreground;

    /** The wake lock and wifi lock are always acquired and released together. */
    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;

    /** If the user has executed the {@link TERMUX_SERVICE#ACTION_STOP_SERVICE} intent. */
    private boolean mWantsToStop;

    private static final String ACTION_SAF_TRANSFER = "dev.milesarch.rustermux.app.SAF_TRANSFER";
    private int activeSafTransfers;

    public static void startSafTransfer(Context context, Intent source) {
        Intent transfer = new Intent(context, TermuxService.class).setAction(ACTION_SAF_TRANSFER)
            .putExtra("safmethod", source.getStringExtra("safmethod"))
            .putExtra("uri", source.getStringExtra("uri"));
        ResultReturner.copyIntentExtras(source, transfer);
        context.startForegroundService(transfer);
    }

    private static final String LOG_TAG = "TermuxService";

    @Override
    public void onCreate() {
        Logger.logVerbose(LOG_TAG, "onCreate");

        config = TermuxConfig.get(this);
        applyTerminalConfiguration();
        config.addObserver(configObserver);
        TermuxInstaller.addBootstrapObserver(bootstrapObserver);
    }

    @SuppressLint("Wakelock")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Logger.logDebug(LOG_TAG, "onStartCommand");

        if (!mWantsToStop && !foreground) runStartForeground();

        String action = null;
        if (intent != null) {
            action = intent.getAction();
        }

        if (action != null) {
            switch (action) {
                case TERMUX_SERVICE.ACTION_STOP_SERVICE:
                    Logger.logDebug(LOG_TAG, "ACTION_STOP_SERVICE intent received");
                    actionStopService();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_LOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_LOCK intent received");
                    actionAcquireWakeLock();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_UNLOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_UNLOCK intent received");
                    actionReleaseWakeLock(true);
                    break;
                case ACTION_SAF_TRANSFER:
                    if (mWantsToStop) {
                        ResultReturner.returnTransferData(intent, out -> { throw new IOException("Terminal service is stopping"); }, () -> {});
                        break;
                    }
                    activeSafTransfers++;
                    SAFAPI.runTransfer(getApplicationContext(), intent, safWorkerCompletion());
                    updateNotification();
                    break;
                case TERMUX_SERVICE.ACTION_SERVICE_EXECUTE:
                    Logger.logDebug(LOG_TAG, "ACTION_SERVICE_EXECUTE intent received");
                    actionServiceExecute(intent);
                    break;
                default:
                    Logger.logError(LOG_TAG, "Invalid action: \"" + action + "\"");
                    break;
            }
        }

        updateNotification();
        return Service.START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        Logger.logVerbose(LOG_TAG, "onDestroy");

        TermuxInstaller.removeBootstrapObserver(bootstrapObserver);
        config.removeObserver(configObserver);
        scheduleTemporaryCleanup(config.snapshot().get(ConfigKeys.TMP_CLEANUP_DAYS));

        actionReleaseWakeLock(false);
        if (!mWantsToStop) {
            stopSessionAdmission();
        }

        runStopForeground();
        super.onDestroy();
    }

    private static void scheduleTemporaryCleanup(int days) {
        if (days < 0 || !allProcessWorkIdle()) return;
        try {
            TEMP_CLEANUP.execute(() -> {
                if (allProcessWorkIdle() && hasInitializedPrefix())
                    TermuxShellUtils.cleanTemporaryFilesOnExit(days);
            });
        } catch (RejectedExecutionException alreadyCleaning) {
            Logger.logDebug(LOG_TAG, "Temporary file cleanup already scheduled");
        }
    }

    private static boolean allProcessWorkIdle() {
        return INTERACTIVE_PROCESSES.isIdle() && AppShell.activeCount() == 0 &&
            ResultReturner.activeTransfers() == 0;
    }

    private Runnable safWorkerCompletion() {
        WeakReference<TermuxService> owner = new WeakReference<>(this);
        Handler main = mHandler;
        return () -> main.post(() -> {
            TermuxService service = owner.get();
            if (service != null) {
                service.activeSafTransfers--;
                service.updateNotification();
            }
        });
    }

    @Override
    public IBinder onBind(Intent intent) {
        frontendBound = true;
        return mBinder;
    }

    @Override
    public void onRebind(Intent intent) {
        frontendBound = true;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        frontendBound = false;
        frontendObserver = null;
        updateNotification();
        return true;
    }

    private void runStartForeground() {
        setupNotificationChannel();
        startForeground(TermuxConstants.TERMUX_APP_NOTIFICATION_ID, buildNotification());
        foreground = true;
    }

    private void runStopForeground() {
        if (!foreground) return;
        stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
    }

    /** Request to stop service. */
    private void requestStopService() {
        Logger.logDebug(LOG_TAG, "Requesting to stop service");
        runStopForeground();
        stopSelf();
    }

    /** Process action to stop service. */
    private void actionStopService() {
        stopSessionAdmission();
        requestStopService();
    }

    private void stopSessionAdmission() {
        if (mWantsToStop) return;
        mWantsToStop = true;
        launchRequests.clear();
        stopSessions();
        notifySessionsChanged();
        frontendObserver = null;
    }

    /** End interactive sessions while letting detached background commands finish. */
    private void stopSessions() {
        for (SessionInfo session : sessions.snapshot()) {
            TerminalSession terminal = sessions.get(session.id);
            if (terminal == null) continue;
            TerminalSession.Termination outcome = terminal.terminate(true);
            terminal.detachProcessCallbacks();
            if (outcome == TerminalSession.Termination.PERMISSION_DENIED ||
                outcome == TerminalSession.Termination.UNAVAILABLE) {
                Logger.logWarn(LOG_TAG, "Terminal PTY is closing with child termination " + outcome);
            }
        }
        sessions.clear();
        for (AppShell task : tasks) task.detach();
        tasks.clear();
    }

    /** Process action to acquire Power and Wi-Fi WakeLocks. */
    @SuppressLint({"WakelockTimeout", "BatteryLife"})
    private void actionAcquireWakeLock() {
        if (mWantsToStop) return;
        if (mWakeLock != null) {
            Logger.logDebug(LOG_TAG, "Ignoring acquiring WakeLocks since they are already held");
            return;
        }

        Logger.logDebug(LOG_TAG, "Acquiring WakeLocks");

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TermuxConstants.TERMUX_APP_NAME.toLowerCase() + ":service-wakelock");
        mWakeLock.acquire();

        // http://tools.android.com/tech-docs/lint-in-studio-2-3#TOC-WifiManager-Leak
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        mWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, TermuxConstants.TERMUX_APP_NAME.toLowerCase());
        mWifiLock.acquire();

        if (!PermissionUtils.checkIfBatteryOptimizationsDisabled(this)) {
            PermissionUtils.requestDisableBatteryOptimizations(this);
        }

        updateNotification();

        Logger.logDebug(LOG_TAG, "WakeLocks acquired successfully");

    }

    /** Process action to release Power and Wi-Fi WakeLocks. */
    private void actionReleaseWakeLock(boolean updateNotification) {
        if (mWakeLock == null && mWifiLock == null) {
            Logger.logDebug(LOG_TAG, "Ignoring releasing WakeLocks since none are already held");
            return;
        }

        Logger.logDebug(LOG_TAG, "Releasing WakeLocks");

        if (mWakeLock != null) {
            mWakeLock.release();
            mWakeLock = null;
        }

        if (mWifiLock != null) {
            mWifiLock.release();
            mWifiLock = null;
        }

        if (updateNotification)
            updateNotification();

        Logger.logDebug(LOG_TAG, "WakeLocks released successfully");
    }

    /** The private execution intent supports explicitly requested ordinary background work. */
    private void actionServiceExecute(Intent intent) {
        if (mWantsToStop) return;
        if (!intent.getBooleanExtra(TERMUX_SERVICE.EXTRA_BACKGROUND, false)) {
            Logger.logWarn(LOG_TAG, "Interactive execution requires an explicit frontend session request");
            return;
        }
        if (!hasInitializedPrefix()) {
            Logger.logWarn(LOG_TAG, "Background execution requires initialized Userland");
            updateNotification();
            return;
        }
        ExecutionRequest request = new ExecutionRequest(Interaction.PROCESS, Environment.USERLAND, Privilege.APPLICATION,
            intent.getData() == null ? null : UriUtils.getUriFilePathWithFragment(intent.getData()),
            IntentUtils.getStringArrayExtraIfSet(intent, TERMUX_SERVICE.EXTRA_ARGUMENTS, null),
            intent.getStringExtra(TERMUX_SERVICE.EXTRA_WORKDIR), Map.of());
        startBackground(request);
    }

    private static boolean hasInitializedPrefix() {
        try {
            return BootstrapInstallation.inspect(TermuxConstants.TERMUX_PREFIX_DIR.toPath())
                == BootstrapInstallation.State.INITIALIZED;
        } catch (IOException failure) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Could not inspect the package environment", failure);
            return false;
        }
    }

    private void startBackground(ExecutionRequest request) {
        if (mWantsToStop) return;
        WeakReference<TermuxService> owner = new WeakReference<>(this);
        Handler main = mHandler;
        AppShell task = AppShell.launch(this, request, (shell, exitCode, startupFailure) -> main.post(() -> {
            TermuxService service = owner.get();
            if (service != null) service.onBackgroundFinished(shell, exitCode, startupFailure);
        }));
        if (task == null) {
            Logger.logWarn(LOG_TAG, "Background process admission limit reached");
        } else {
            tasks.add(task);
        }
        updateNotification();
    }

    private void onBackgroundFinished(AppShell shell, Integer exitCode, Exception startupFailure) {
        if (!tasks.remove(shell)) return;
        if (startupFailure != null) reportLaunchFailure(null, startupFailure);
        else Logger.logDebug(LOG_TAG, "Background command exited with status " + exitCode);
        updateNotification();
    }

    private LaunchResult requestShell(Environment environment) {
        if (mWantsToStop) return new LaunchResult(LaunchStatus.STOPPING, null);
        TermuxInstaller.BootstrapState bootstrap = TermuxInstaller.bootstrapState();
        boolean bootstrapReady = bootstrap == TermuxInstaller.BootstrapState.READY;
        if (environment == Environment.USERLAND && (!bootstrapReady || launchRequests.size() > 0)) {
            if (bootstrap == TermuxInstaller.BootstrapState.FAILED) launchRequests.bootstrapFailed();
            if (bootstrapReady && sessions.size() >= MAX_SESSIONS) return new LaunchResult(LaunchStatus.LIMIT_REACHED, null);
            if (!launchRequests.add(environment)) return new LaunchResult(LaunchStatus.LIMIT_REACHED, null);
            if (!bootstrapReady) TermuxInstaller.startBootstrap(getApplicationContext());
            updateSessionStateAndNotification();
            return new LaunchResult(bootstrapReady ? LaunchStatus.QUEUED : LaunchStatus.WAITING_FOR_BOOTSTRAP, null);
        }
        return startTerminal(ordinaryShell(environment));
    }

    private void onBootstrapChanged() {
        if (mWantsToStop) return;
        TermuxInstaller.BootstrapState bootstrap = TermuxInstaller.bootstrapState();
        if (bootstrap == TermuxInstaller.BootstrapState.FAILED && launchRequests.bootstrapFailed() > 0) {
            notifyEvent(new SessionEvent(SessionEventKind.BOOTSTRAP_FAILED, null, null, 0));
        }
        Environment next;
        while (!mWantsToStop && (next = launchRequests.poll(bootstrap == TermuxInstaller.BootstrapState.READY)) != null) {
            LaunchResult result = startTerminal(ordinaryShell(next));
            if (result.status() == LaunchStatus.LIMIT_REACHED)
                notifyEvent(new SessionEvent(SessionEventKind.QUEUED_LAUNCH_REJECTED, null, null, 0));
        }
        updateSessionStateAndNotification();
    }

    private ExecutionRequest ordinaryShell(Environment environment) {
        String directory = null;
        if (environment == Environment.USERLAND) {
            TerminalSession active = sessions.active(Environment.USERLAND);
            directory = active == null ? null : active.getCwd();
            if (directory == null) directory = config.workingDirectory(config.snapshot().get(ConfigKeys.WORKING_DIRECTORY));
        }
        return new ExecutionRequest(Interaction.PTY, environment, Privilege.APPLICATION, null, null, directory, Map.of());
    }

    private LaunchResult startTerminal(ExecutionRequest request) {
        if (mWantsToStop) return new LaunchResult(LaunchStatus.STOPPING, null);
        if (sessions.size() >= MAX_SESSIONS) return new LaunchResult(LaunchStatus.LIMIT_REACHED, null);
        Context app = getApplicationContext();
        InteractiveProcessBudget.Lease lease = INTERACTIVE_PROCESSES.tryAcquire();
        if (lease == null) return new LaunchResult(LaunchStatus.LIMIT_REACHED, null);

        TerminalSession previous = sessions.active();
        TerminalSession created = null;
        try {
            TerminalSession terminal = new TerminalSession(config.snapshot().get(ConfigKeys.TRANSCRIPT_ROWS), terminalClient);
            created = terminal;
            sessions.create(terminal.mHandle, null, terminal, request.privilege, request.profile);
            terminal.initializeEmulatorAsync(INITIAL_COLUMNS, INITIAL_ROWS, 8, 16, () -> prepareTerminal(app, request),
                failure -> onTerminalStartup(terminal, previous, failure), lease::close);
        } catch (RuntimeException failure) {
            if (created == null || created.processSnapshot() == null) {
                lease.close();
            } else {
                created.terminate(true);
                created.detachProcessCallbacks();
            }
            if (created != null) discardFailedTerminal(created, previous);
            reportLaunchFailure(created == null ? null : created.mHandle, failure);
            updateSessionStateAndNotification();
            return new LaunchResult(LaunchStatus.FAILED, null);
        }
        updateSessionStateAndNotification();
        return new LaunchResult(LaunchStatus.STARTING, created.mHandle);
    }

    private void onTerminalStartup(TerminalSession terminal, @Nullable TerminalSession previous, Exception failure) {
        if (sessions.get(terminal.mHandle) != terminal) return;
        if (failure == null) {
            sessions.started(terminal.mHandle);
        } else {
            discardFailedTerminal(terminal, previous);
            if (!(failure instanceof ProcessLaunchException launch &&
                  launch.getErrno() == android.system.OsConstants.ECANCELED)) {
                reportLaunchFailure(terminal.mHandle, failure);
            }
        }
        updateSessionStateAndNotification();
    }

    private void discardFailedTerminal(TerminalSession terminal, @Nullable TerminalSession previous) {
        boolean wasActive = sessions.active() == terminal;
        sessions.creationFailed(terminal.mHandle);
        if (wasActive && previous != null) sessions.select(previous.mHandle);
    }

    private static LaunchSpec prepareTerminal(Context app, ExecutionRequest request) throws IOException {
        if (request.privilege == Privilege.AUTHORIZED_PROVIDER) return RootShellProvider.prepare();
        CommandPreparation.Prepared launch = TermuxShellEnvironment.prepare(app, request);
        return launch.nativeLaunch(LaunchSpec.Interaction.PTY);
    }

    private void reportLaunchFailure(@Nullable String id, Exception failure) {
        int errno = failure instanceof ProcessLaunchException launch ? launch.getErrno() : 0;
        Logger.logWarn(LOG_TAG, "Could not start command: " + failure.getClass().getSimpleName());
        notifyEvent(new SessionEvent(SessionEventKind.LAUNCH_FAILED, id, null, errno));
    }

    public void onTerminalTransportClosed(@NonNull TerminalSession terminal) {
        if (terminal.processSnapshot().child() == PtyProcess.Child.CHILD_REAP_PENDING &&
            sessions.disconnected(terminal.mHandle)) {
            updateSessionStateAndNotification();
        }
    }

    public void onTerminalProcessFinished(@NonNull TerminalSession terminal) {
        if (sessions.exited(terminal.mHandle)) {
            if (mWantsToStop) sessions.close(terminal.mHandle);
            else updateSessionStateAndNotification();
        }
    }

    private static void requireMainLooper() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("Session operations require the Android main looper");
        }
    }

    private SessionState sessionState() {
        return new SessionState(sessions.snapshot(), launchRequests.size(),
            BootstrapStatus.valueOf(TermuxInstaller.bootstrapState().name()), mWantsToStop);
    }

    private boolean updateRegistry(boolean changed) {
        if (changed) notifySessionsChanged();
        return changed;
    }

    public void onTerminalViewportChanged(@NonNull TerminalSession terminal) {
        if (sessions.get(terminal.mHandle) == terminal) {
            notifyObserver(frontendObserver, receiver -> receiver.onViewportChanged(terminal.mHandle));
        }
    }

    public void onTerminalEvent(@NonNull SessionEventKind kind, @NonNull TerminalSession terminal) {
        if (sessions.get(terminal.mHandle) != terminal) return;
        boolean titleChanged = kind == SessionEventKind.TITLE_CHANGED;
        String title = titleChanged ? terminal.getTitle() : null;
        if (titleChanged && !sessions.setTitle(terminal.mHandle, title)) return;
        notifyEvent(new SessionEvent(kind, terminal.mHandle, title, 0));
        if (titleChanged) notifySessionsChanged();
    }

    private boolean terminateSession(String id) {
        TerminalSession terminal = sessions.get(id);
        if (terminal == null) return false;
        if (sessions.isStarting(id)) {
            TerminalSession.Termination outcome = terminal.terminate(true);
            if (outcome == TerminalSession.Termination.UNAVAILABLE) return false;
            sessions.creationFailed(id);
            terminal.detachProcessCallbacks();
            updateSessionStateAndNotification();
            return true;
        }
        if (!sessions.terminating(id)) return false;
        boolean root = sessions.requestsRoot(id);
        TerminalSession.Termination outcome = terminal.terminate(root);
        if (!root && outcome == TerminalSession.Termination.PERMISSION_DENIED) terminal.closeProcessTransport();
        if (outcome == TerminalSession.Termination.PERMISSION_DENIED || root && outcome == TerminalSession.Termination.UNAVAILABLE) {
            notifyEvent(new SessionEvent(SessionEventKind.TERMINATION_UNCONFIRMED, id, null, 0));
        } else if (outcome != TerminalSession.Termination.ACCEPTED &&
            outcome != TerminalSession.Termination.ALREADY_EXITED &&
            outcome != TerminalSession.Termination.CLEANUP_PENDING) {
            sessions.terminationFailed(id);
            return false;
        }
        notifySessionsChanged();
        return true;
    }

    private boolean closeSession(String id) {
        TerminalSession terminal = sessions.get(id);
        if (!sessions.close(id)) return false;
        if (terminal != null) terminal.detachProcessCallbacks();
        updateSessionStateAndNotification();
        return true;
    }

    private void updateSessionStateAndNotification() {
        notifySessionsChanged();
        updateNotification();
    }

    private void notifySessionsChanged() {
        ObserverSlot current = frontendObserver;
        if (current != null) notifyObserver(current, receiver -> receiver.onStateChanged(sessionState()));
    }

    private void notifyEvent(SessionEvent event) {
        notifyObserver(frontendObserver, receiver -> receiver.onEvent(event));
    }

    private static void notifyObserver(@Nullable ObserverSlot slot, Consumer<SessionObserver> callback) {
        if (slot == null) return;
        try {
            callback.accept(slot.observer());
        } catch (RuntimeException failure) {
            Logger.logWarn(LOG_TAG, "Session observer callback failed: " + failure.getClass().getSimpleName());
        }
    }

    public Integer getCursorStyle() {
        switch (config.snapshot().get(ConfigKeys.CURSOR_STYLE)) {
            case "underline": return TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE;
            case "bar": return TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR;
            default: return TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
        }
    }

    private void applyTerminalConfiguration() {
        TermuxConfig.Update update = config.state();
        TermuxConfig.Update previous = appliedConfig;
        if (previous == update) return;
        appliedConfig = update;
        TermuxConfig.Snapshot settings = update.snapshot();
        boolean cursorChanged = previous == null ||
            !settings.get(ConfigKeys.CURSOR_STYLE).equals(previous.snapshot().get(ConfigKeys.CURSOR_STYLE));
        boolean paletteChanged = previous == null || update.reloadGeneration() != previous.reloadGeneration() ||
            paletteSettingsChanged(previous.snapshot(), settings);
        if (paletteChanged) {
            int[] oldColors = TerminalColors.COLOR_SCHEME.mDefaultColors.clone();
            try {
                TerminalColors.COLOR_SCHEME.updateWith(TerminalPalette.load(this, settings));
            } catch (IOException | IllegalArgumentException failure) {
                Logger.logWarn(LOG_TAG, "Could not load terminal palette: " + failure.getClass().getSimpleName());
                TerminalColors.COLOR_SCHEME.updateWith(new Properties());
            }
            paletteChanged = !Arrays.equals(oldColors, TerminalColors.COLOR_SCHEME.mDefaultColors);
        }
        if (!cursorChanged && !paletteChanged) return;
        for (SessionInfo info : sessions.snapshot()) {
            TerminalSession session = sessions.get(info.id);
            if (session == null || session.getEmulator() == null) continue;
            if (cursorChanged) session.getEmulator().setCursorStyle();
            if (paletteChanged) session.getEmulator().mColors.refreshDefaults();
            onTerminalViewportChanged(session);
        }
    }

    private static boolean paletteSettingsChanged(TermuxConfig.Snapshot before, TermuxConfig.Snapshot after) {
        for (ConfigKeys.Key<?> key : List.of(ConfigKeys.PALETTE, ConfigKeys.TERMINAL_BACKGROUND,
             ConfigKeys.TERMINAL_FOREGROUND, ConfigKeys.TERMINAL_CURSOR, ConfigKeys.TERMINAL_SELECTION, ConfigKeys.ANSI_COLORS)) {
            if (!before.get(key).equals(after.get(key))) return true;
        }
        return false;
    }

    private Notification buildNotification() {
        Resources res = getResources();

        int sessionCount = sessions.size();
        int taskCount = tasks.size() + activeSafTransfers;
        int pendingCount = launchRequests.size();
        String notificationText = sessionCount + " session" + (sessionCount == 1 ? "" : "s");
        if (taskCount > 0) {
            notificationText += ", " + taskCount + " task" + (taskCount == 1 ? "" : "s");
        }
        if (pendingCount > 0) notificationText += ", " + pendingCount + " waiting";

        boolean wakeLockHeld = mWakeLock != null;
        if (wakeLockHeld) notificationText += " (wake lock held)";

        // Wake and Wi-Fi locks raise the notification priority because they consume power.
        int priority = wakeLockHeld ? Notification.PRIORITY_HIGH : Notification.PRIORITY_LOW;

        Notification.Builder builder = NotificationUtils.geNotificationBuilder(this,
            TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID, priority,
            TermuxConstants.TERMUX_APP_NAME, notificationText, null,
            null, null, NotificationUtils.NOTIFICATION_MODE_SILENT);
        if (builder == null) return null;

        builder.setShowWhen(false);
        builder.setSmallIcon(R.drawable.ic_service_notification);
        builder.setColor(0xFF607D8B);
        builder.setOngoing(true);

        builder.addAction(android.R.drawable.ic_delete, res.getString(R.string.notification_action_exit),
            notificationAction(TERMUX_SERVICE.ACTION_STOP_SERVICE));

        String wakeAction = wakeLockHeld ? TERMUX_SERVICE.ACTION_WAKE_UNLOCK : TERMUX_SERVICE.ACTION_WAKE_LOCK;
        String actionTitle = res.getString(wakeLockHeld ? R.string.notification_action_wake_unlock : R.string.notification_action_wake_lock);
        int actionIcon = wakeLockHeld ? android.R.drawable.ic_lock_idle_lock : android.R.drawable.ic_lock_lock;
        builder.addAction(actionIcon, actionTitle, notificationAction(wakeAction));

        return builder.build();
    }

    private PendingIntent notificationAction(String action) {
        Intent intent = new Intent(this, TermuxService.class).setAction(action);
        return PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
    }

    private void setupNotificationChannel() {
        NotificationUtils.setupNotificationChannel(this, TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
    }

    /** An idle observer can stay bound without a foreground notification. */
    private void updateNotification() {
        if (mWantsToStop) return;
        if (mWakeLock == null && sessions.size() == 0 && launchRequests.size() == 0 && tasks.isEmpty() && activeSafTransfers == 0) {
            if (frontendBound) runStopForeground();
            else requestStopService();
        } else if (!foreground) {
            runStartForeground();
        } else {
            getSystemService(NotificationManager.class).notify(TermuxConstants.TERMUX_APP_NOTIFICATION_ID, buildNotification());
        }
    }

}
