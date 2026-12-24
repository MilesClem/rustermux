package dev.milesarch.rustermux.api.apis;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;

import dev.milesarch.rustermux.api.TermuxApiReceiver;
import dev.milesarch.rustermux.api.util.ResultReturner;
import dev.milesarch.rustermux.shared.logger.Logger;

import java.io.PrintWriter;

public class ClipboardAPI {

    private static final String LOG_TAG = "ClipboardAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        final ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        final ClipData clipData = clipboard.getPrimaryClip();

        boolean version2 = "2".equals(intent.getStringExtra("api_version"));
        if (version2 && intent.getBooleanExtra("set", false)) {
            ResultReturner.returnData(apiReceiver, intent, new ResultReturner.WithStringInput() {
                @Override
                protected boolean trimInput() {
                    return false;
                }

                @Override
                public void writeResult(PrintWriter out) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("", inputString));
                }
            });
            return;
        }

        if (!version2) {
            String newClipText = intent.getStringExtra("text");
            if (newClipText != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("", newClipText));
                ResultReturner.returnData(apiReceiver, intent, out -> {});
                return;
            }
        }

        ResultReturner.returnData(apiReceiver, intent, out -> {
            if (clipData == null) return;
            int itemCount = clipData.getItemCount();
            for (int i = 0; i < itemCount; i++) {
                CharSequence text = clipData.getItemAt(i).coerceToText(context);
                if (!TextUtils.isEmpty(text)) out.print(text);
            }
        });
    }
}
