package dev.milesarch.rustermux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import dev.milesarch.rustermux.api.TermuxApiReceiver;
import dev.milesarch.rustermux.api.util.ResultReturner;
import dev.milesarch.rustermux.shared.logger.Logger;

import java.io.PrintWriter;

public class ToastAPI {

    private static final String LOG_TAG = "ToastAPI";

    public static void onReceive(TermuxApiReceiver receiver, Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        final int durationExtra = intent.getBooleanExtra("short", false) ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG;
        final int backgroundColor = getColorExtra(intent, "background", Color.GRAY);
        final int textColor = getColorExtra(intent, "text_color", Color.WHITE);
        final int gravity = getGravityExtra(intent);

        Handler handler = new Handler(Looper.getMainLooper());

        ResultReturner.returnData(receiver, intent, new ResultReturner.WithStringInput() {
            @Override
            public void writeResult(PrintWriter out) {
                handler.post(() -> {
                    Toast toast = Toast.makeText(context, inputString, durationExtra);
                    View toastView = toast.getView();

                    if (toastView != null) {
                        Drawable background = toastView.getBackground();
                        if (background != null) background.setTint(backgroundColor);
                        TextView textView = toastView.findViewById(android.R.id.message);
                        if (textView != null) textView.setTextColor(textColor);
                        toast.setGravity(gravity, 0, 0);
                    }
                    toast.show();
                });
            }
        });
    }

    protected static int getColorExtra(Intent intent, String extra, int defaultColor) {
        int color = defaultColor;

        if (intent.hasExtra(extra)) {
            String colorExtra = intent.getStringExtra(extra);

            try {
                color = Color.parseColor(colorExtra);
            } catch (IllegalArgumentException e) {
                Logger.logError(LOG_TAG, String.format("Failed to parse color '%s' for '%s'", colorExtra, extra));
            }
        }
        return color;
    }

    protected static int getGravityExtra(Intent intent) {
        String extraGravity = intent.getStringExtra("gravity");

        switch (extraGravity == null ? "" : extraGravity) {
            case "top": return Gravity.TOP;
            case "middle": return Gravity.CENTER;
            case "bottom": return Gravity.BOTTOM;
            default: return Gravity.CENTER;
        }
    }

}
