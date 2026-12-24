package dev.milesarch.rustermux.shared.shell.am;

import android.app.Application;

import dev.milesarch.rustermux.am.Am;
import dev.milesarch.rustermux.R;
import dev.milesarch.rustermux.shared.android.PackageUtils;
import dev.milesarch.rustermux.shared.android.PermissionUtils;
import dev.milesarch.rustermux.shared.shell.ArgumentTokenizer;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Android command dispatch for a request already authenticated and framed by Rust. */
public final class AmSocketServer {
    private static final int STREAM_LIMIT = 256 * 1024;
    private final Application application;

    public AmSocketServer(Application application) {
        this.application = application;
    }

    /** Called synchronously on a bounded Rust blocking worker. No socket is exposed here. */
    public byte[][] dispatch(byte[] request, int peerUid, long requestId) {
        String command = new String(request, StandardCharsets.UTF_8);
        final String[] arguments;
        try {
            arguments = ArgumentTokenizer.tokenize(command).toArray(new String[0]);
        } catch (RuntimeException malformed) {
            return failure("Malformed Activity Manager arguments");
        }

        try (BoundedOutput stdout = new BoundedOutput();
             PrintStream out = new PrintStream(stdout, false, StandardCharsets.UTF_8);
             BoundedOutput stderr = new BoundedOutput();
             PrintStream err = new PrintStream(stderr, false, StandardCharsets.UTF_8)) {
            if (arguments.length >= 1 && (arguments[0].equals("start") || arguments[0].equals("startservice"))
                && !PermissionUtils.validateDisplayOverOtherAppsPermission(application, true)) {
                throw new IllegalStateException(application.getString(R.string.error_display_over_other_apps_permission_not_granted,
                    PackageUtils.getAppNameForPackage(application)));
            }
            int status = new Am(out, err, application).run(arguments);
            out.flush();
            err.flush();
            if (stdout.overflow || stderr.overflow) return failure("Activity Manager output exceeded 256 KiB per stream");
            return result(status, stdout.bytes.toByteArray(), stderr.bytes.toByteArray());
        } catch (Exception failure) {
            return failure("Activity Manager command failed (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private static byte[][] failure(String message) {
        return result(1, new byte[0], message.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[][] result(int status, byte[] stdout, byte[] stderr) {
        return new byte[][]{ByteBuffer.allocate(Integer.BYTES).putInt(status).array(), stdout, stderr};
    }

    private static final class BoundedOutput extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private boolean overflow;

        @Override
        public void write(int value) {
            if (bytes.size() == STREAM_LIMIT) overflow = true;
            if (!overflow) bytes.write(value);
        }

        @Override
        public void write(byte[] data, int offset, int count) {
            if (count > STREAM_LIMIT - bytes.size()) overflow = true;
            if (!overflow) bytes.write(data, offset, count);
        }
    }
}
