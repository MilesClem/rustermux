package dev.milesarch.rustermux.api;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Process;

import dev.milesarch.rustermux.api.apis.BatteryStatusAPI;
import dev.milesarch.rustermux.api.apis.ClipboardAPI;
import dev.milesarch.rustermux.api.apis.NotificationAPI;
import dev.milesarch.rustermux.api.apis.SAFAPI;
import dev.milesarch.rustermux.api.apis.ShareAPI;
import dev.milesarch.rustermux.api.apis.StorageGetAPI;
import dev.milesarch.rustermux.api.apis.ToastAPI;
import dev.milesarch.rustermux.api.apis.VibrateAPI;
import dev.milesarch.rustermux.api.apis.VolumeAPI;
import dev.milesarch.rustermux.api.util.ResultReturner;
import dev.milesarch.rustermux.shared.logger.Logger;

/** Private Activity Manager entry point for the bundled shell commands. */
public final class TermuxApiReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        // Android also enforces the manifest's non-exported receiver boundary.
        int senderUid = getSentFromUid();
        if (senderUid >= 0 && senderUid != Process.myUid()) return;
        boolean notificationReply = NotificationAPI.ACTION_NOTIFICATION_REPLY.equals(intent.getAction());
        try {
            if (notificationReply) {
                NotificationAPI.onReceiveReplyToNotification(context, intent);
                return;
            }
            if (!ResultReturner.hasOutputSocket(intent)) return;
            String method = intent.getStringExtra("api_method");
            if (method == null || method.isEmpty()) {
                ResultReturner.returnError(this, intent, "Missing API method");
                return;
            }
            dispatch(context, intent, method);
        } catch (RuntimeException exception) {
            Logger.logError("TermuxApiReceiver", "API request failed: " + exception.getClass().getSimpleName());
            if (!notificationReply) ResultReturner.returnError(this, intent, "API request failed");
        }
    }

    private void dispatch(Context context, Intent intent, String method) {
        switch (method) {
            case "BatteryStatus":
                BatteryStatusAPI.onReceive(this, context, intent);
                break;
            case "Clipboard":
                ClipboardAPI.onReceive(this, context, intent);
                break;
            case "Notification":
                NotificationAPI.onReceiveShowNotification(this, context, intent);
                break;
            case "NotificationChannel":
                NotificationAPI.onReceiveChannel(this, context, intent);
                break;
            case "NotificationRemove":
                NotificationAPI.onReceiveRemoveNotification(this, context, intent);
                break;
            case "SAF":
                SAFAPI.onReceive(this, context, intent);
                break;
            case "Share":
                ShareAPI.onReceive(this, context, intent);
                break;
            case "StorageGet":
                StorageGetAPI.onReceive(this, context, intent);
                break;
            case "Toast":
                ToastAPI.onReceive(this, context, intent);
                break;
            case "Vibrate":
                VibrateAPI.onReceive(this, context, intent);
                break;
            case "Volume":
                VolumeAPI.onReceive(this, context, intent);
                break;
            default:
                ResultReturner.returnError(this, intent, "Unsupported API method: " + method);
        }
    }
}
