package dev.milesarch.rustermux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import dev.milesarch.rustermux.api.TermuxApiReceiver;
import dev.milesarch.rustermux.api.util.ResultReturner;

public final class VibrateAPI {

    private VibrateAPI() {}

    public static void onReceive(TermuxApiReceiver receiver, Context context, Intent intent) {
        int milliseconds = intent.getIntExtra("duration_ms", 1000);
        if (milliseconds <= 0) {
            ResultReturner.returnError(receiver, intent, "Vibration duration must be positive");
            return;
        }
        VibratorManager manager = context.getSystemService(VibratorManager.class);
        Vibrator vibrator = manager == null ? null : manager.getDefaultVibrator();
        if (vibrator == null || !vibrator.hasVibrator()) {
            ResultReturner.returnError(receiver, intent, "No vibrator is available");
            return;
        }
        AudioManager audioManager = context.getSystemService(AudioManager.class);
        boolean force = intent.getBooleanExtra("force", false);
        ResultReturner.returnData(receiver, intent, out -> {
            if (!force && audioManager != null && audioManager.getRingerMode() == AudioManager.RINGER_MODE_SILENT) return;
            vibrator.vibrate(VibrationEffect.createOneShot(milliseconds, VibrationEffect.DEFAULT_AMPLITUDE),
                VibrationAttributes.createForUsage(force ? VibrationAttributes.USAGE_ALARM : VibrationAttributes.USAGE_NOTIFICATION));
        });
    }
}
