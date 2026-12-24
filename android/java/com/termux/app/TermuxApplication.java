package com.termux.app;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import com.termux.api.util.ResultReturner;
import com.termux.app.api.TermuxApiCommands;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.termux.settings.config.ConfigKeys;
import com.termux.shared.termux.settings.config.TermuxConfig;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

public class TermuxApplication extends Application {

    private static final String LOG_TAG = "TermuxApplication";
    private boolean reloadRunning;
    private boolean reloadAgain;

    @Override
    public void onCreate() {
        super.onCreate();

        Context context = getApplicationContext();

        TermuxCrashUtils.setDefaultCrashHandler(this);
        setLogConfig(context);

        Logger.logDebug("Starting Application");
        ResultReturner.setContext(context);

        configureReload(context);
        TermuxCrashUtils.notifyLastCrash(context);
        initializeUserland(context);
    }

    private void initializeUserland(Context context) {
        // Secondary-user and external-storage installations may lack access to the Userland paths.
        Error error = TermuxFileUtils.isTermuxFilesDirectoryAccessible(this, true, true);
        if (error != null) {
            Logger.logErrorExtended(LOG_TAG, "Termux files directory is not accessible\n" + error);
            return;
        }
        Logger.logInfo(LOG_TAG, "Termux files directory is accessible");

        error = TermuxFileUtils.isAppsTermuxAppDirectoryAccessible(true, true);
        if (error != null) {
            Logger.logErrorExtended(LOG_TAG, "Create apps/termux-app directory failed\n" + error);
            return;
        }

        TermuxApiCommands.install(context);
        TermuxAmSocketServer.setupTermuxAmSocketServer(context);
        TermuxShellEnvironment.writeEnvironmentToFile(this);
    }

    private void configureReload(Context context) {
        TermuxConfig config = TermuxConfig.get(context);
        config.addObserver(() -> Logger.setLogLevel(null, config.snapshot().get(ConfigKeys.LOG_LEVEL)));
        IntentFilter filter = new IntentFilter(TermuxConstants.TERMUX_APP.ACTION_RELOAD_CONFIGURATION);
        filter.addAction(TermuxConstants.TERMUX_APP.ACTION_REQUEST_STORAGE);
        context.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ignored, Intent intent) {
                if (TermuxConstants.TERMUX_APP.ACTION_REQUEST_STORAGE.equals(intent.getAction())
                        || "storage".equals(intent.getStringExtra(TermuxConstants.TERMUX_APP.EXTRA_RELOAD_SELECTOR))) {
                    if (PermissionUtils.checkAndRequestLegacyOrManageExternalStoragePermission(context, -1, false)) {
                        TermuxInstaller.setupStorageSymlinks(context);
                    } else {
                        Logger.logWarn(LOG_TAG, "Storage permission requires an active platform permission host.");
                    }
                } else {
                    reloadConfiguration(config);
                }
            }
        }, filter, Context.RECEIVER_NOT_EXPORTED);
    }

    private void reloadConfiguration(TermuxConfig config) {
        if (reloadRunning) {
            reloadAgain = true;
            return;
        }
        reloadRunning = true;
        config.reloadAsync(update -> {
            reloadRunning = false;
            String diagnostic = update.diagnostic();
            if (diagnostic != null && config.isCurrent(update)) Logger.logError(LOG_TAG, diagnostic);
            if (reloadAgain) {
                reloadAgain = false;
                reloadConfiguration(config);
            }
        });
    }

    public static void setLogConfig(Context context) {
        Logger.setDefaultLogTag(TermuxConstants.TERMUX_APP_NAME);
        Logger.setLogLevel(null, TermuxConfig.get(context).snapshot().get(ConfigKeys.LOG_LEVEL));
    }
}
