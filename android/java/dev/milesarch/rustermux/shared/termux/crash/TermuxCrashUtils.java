package dev.milesarch.rustermux.shared.termux.crash;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.AtomicFile;

import dev.milesarch.rustermux.R;
import dev.milesarch.rustermux.shared.diagnostics.DiagnosticText;
import dev.milesarch.rustermux.shared.logger.Logger;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;
import dev.milesarch.rustermux.shared.termux.settings.config.ConfigKeys;
import dev.milesarch.rustermux.shared.termux.settings.config.TermuxConfig;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Keeps only the latest crash in app-private storage. */
public final class TermuxCrashUtils {
    private static final String LOG_TAG = "CrashDiagnostics";
    private static final String NOTIFICATION_TAG = "diagnostics";
    private static final int NOTIFICATION_ID = 2;
    private static final long RETENTION_MILLIS = TimeUnit.DAYS.toMillis(14);
    private static boolean checkedForCrash;

    private TermuxCrashUtils() {}

    public static void setDefaultCrashHandler(Context context) {
        Context app = context.getApplicationContext();
        Thread.UncaughtExceptionHandler delegate = Thread.getDefaultUncaughtExceptionHandler();
        if (delegate == null) return;
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
            try {
                saveCrash(app, DiagnosticText.crashRecord(thread, failure));
            } finally {
                delegate.uncaughtException(thread, failure);
            }
        });
    }

    private static AtomicFile crashFile(Context context) {
        return new AtomicFile(new File(context.getFilesDir(), "diagnostic-crash.txt"));
    }

    private static synchronized void saveCrash(Context context, String record) {
        AtomicFile file = crashFile(context);
        FileOutputStream stream = null;
        try {
            stream = file.startWrite();
            stream.write(record.getBytes(StandardCharsets.UTF_8));
            file.finishWrite(stream);
        } catch (IOException exception) {
            file.failWrite(stream);
            Logger.logWarn(LOG_TAG, "Could not save crash diagnostics");
        }
    }

    public static synchronized String readLastCrash(Context context) {
        AtomicFile file = crashFile(context);
        try (FileInputStream input = file.openRead()) {
            if (System.currentTimeMillis() - file.getBaseFile().lastModified() > RETENTION_MILLIS) {
                file.delete();
                return null;
            }
            byte[] bytes = input.readNBytes(DiagnosticText.MAX_CHARS * 4 + 1);
            if (bytes.length == 0 || bytes.length > DiagnosticText.MAX_CHARS * 4) return null;
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (FileNotFoundException ignored) {
            return null;
        } catch (IOException exception) {
            Logger.logWarn(LOG_TAG, "Could not read crash diagnostics");
            return null;
        }
    }

    public static synchronized void notifyLastCrash(Context context) {
        if (checkedForCrash) return;
        checkedForCrash = true;
        Context app = context.getApplicationContext();
        new Thread(() -> {
            if (readLastCrash(app) != null) {
                notify(app, app.getString(R.string.diagnostics_crash_title));
            }
        }, "check-crash-diagnostics").start();
    }

    public static void showFailure(Context context, String title, String summary, Throwable cause) {
        String details = DiagnosticText.sanitize(summary);
        if (cause != null) details += "\n\n" + DiagnosticText.describe(cause);
        Logger.logErrorPrivateExtended(LOG_TAG, DiagnosticText.sanitize(details));
        notify(context, title);
    }

    private static void notify(Context context, String title) {
        if (!TermuxConfig.get(context).snapshot().get(ConfigKeys.CRASH_NOTIFICATIONS)
            || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return;

        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return;
        String channel = TermuxConstants.TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID;
        try {
            manager.createNotificationChannel(new NotificationChannel(channel,
                context.getString(R.string.diagnostics_title), NotificationManager.IMPORTANCE_DEFAULT));
            manager.notify(NOTIFICATION_TAG, NOTIFICATION_ID, new Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_error_notification)
                .setContentTitle(title)
                .build());
        } catch (SecurityException ignored) {
            // Android may revoke notification permission after the check.
        }
    }
}
