package dev.milesarch.rustermux.shared.termux.shell.am;

import android.app.Application;
import android.content.Context;
import android.os.Process;

import dev.milesarch.rustermux.shared.logger.Logger;
import dev.milesarch.rustermux.shared.shell.am.AmSocketServer;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;
import dev.milesarch.rustermux.shared.termux.settings.config.ConfigKeys;
import dev.milesarch.rustermux.shared.termux.settings.config.TermuxConfig;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Application entry point for the Rust-owned Activity Manager listener. */
public final class TermuxAmSocketServer {
    private static final String LOG_TAG = "TermuxAmSocketServer";
    private static final int LISTENING = 2;
    private static final boolean NATIVE_AVAILABLE = loadNative();

    private TermuxAmSocketServer() {}

    private static boolean loadNative() {
        try {
            System.loadLibrary("rustermux");
            nativeStatus();
            return true;
        } catch (LinkageError | SecurityException failure) {
            Logger.logWarn(LOG_TAG, "Native Activity Manager transport unavailable.");
            return false;
        }
    }

    /** Apply the process-restart-only bridge setting. */
    public static void setupTermuxAmSocketServer(Context context) {
        if (!NATIVE_AVAILABLE || !TermuxConfig.get(context).snapshot().get(ConfigKeys.AM_SOCKET)) return;
        Path filesRoot = context.getFilesDir().toPath();
        Path socketRelative = Path.of(TermuxConstants.TERMUX_FILES_DIR_PATH).relativize(
            Path.of(TermuxConstants.TERMUX_APP.TERMUX_AM_SOCKET_FILE_PATH));
        int result = nativeStart(bytes(filesRoot.toString()), bytes(filesRoot.resolve(socketRelative).toString()), Process.myUid(),
            new AmSocketServer((Application) context.getApplicationContext()));
        if (result < 0) Logger.logWarn(LOG_TAG, "Activity Manager listener startup failed (errno " + -result + ").");
    }

    public static boolean isRunning() {
        return NATIVE_AVAILABLE && nativeStatus() == LISTENING;
    }

    public static int stop() {
        return NATIVE_AVAILABLE ? nativeStop() : 0;
    }

    private static byte[] bytes(String path) {
        return path.getBytes(StandardCharsets.UTF_8);
    }

    private static native int nativeStart(byte[] filesRoot, byte[] socketPath, int appUid, Object dispatcher);
    private static native int nativeStatus();
    private static native int nativeStop();
}
