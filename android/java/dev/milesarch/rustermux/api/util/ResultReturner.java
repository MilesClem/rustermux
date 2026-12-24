package dev.milesarch.rustermux.api.util;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.LocalSocketAddress.Namespace;
import android.os.CancellationSignal;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.JsonWriter;

import dev.milesarch.rustermux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/** Returns one response over the calling command's authenticated Unix sockets. */
public final class ResultReturner {

    private static final String LOG_TAG = "ResultReturner";
    private static final String OUTPUT_SOCKET = "socket_output";
    private static final String INPUT_SOCKET = "socket_input";
    private static final String STATUS_SOCKET = "socket_status";
    private static final int MAX_TEXT_INPUT_BYTES = 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MILLIS = 3_000;
    private static final int BROADCAST_SECONDS = 8;
    private static final int ACTIVITY_SECONDS = 120;
    private static final ThreadPoolExecutor RESPONSES = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
        new SynchronousQueue<>(), task -> new Thread(task, "rustermux-api-result"));
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1,
        task -> new Thread(task, "rustermux-api-deadline"));
    private static final Set<String> ACTIVE = new HashSet<>();
    private static final Set<String> RECENT = new LinkedHashSet<>();
    private static int activeTransfers; // Guarded by ACTIVE

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    @SuppressLint("StaticFieldLeak")
    private static Context appContext;

    private ResultReturner() {}

    public interface ResultWriter {
        void writeResult(PrintWriter out) throws Exception;
    }

    public abstract static class WithInput implements ResultWriter {
        protected InputStream in;

        public void setInput(InputStream input) throws IOException {
            in = input;
        }
    }

    public abstract static class WithStringInput extends WithInput {
        protected String inputString;

        protected boolean trimInput() {
            return true;
        }

        @Override
        public final void setInput(InputStream input) throws IOException {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > MAX_TEXT_INPUT_BYTES - text.size()) {
                    throw new IOException("Text input exceeds 1 MiB");
                }
                text.write(buffer, 0, count);
            }
            inputString = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(text.toByteArray())).toString();
            if (trimInput()) inputString = inputString.trim();
        }
    }

    public abstract static class BinaryOutput implements ResultWriter {
        private OutputStream output;

        public abstract void writeResult(OutputStream out) throws Exception;

        @Override
        public final void writeResult(PrintWriter unused) throws Exception {
            writeResult(output);
            output.flush();
        }
    }

    public abstract static class ResultJsonWriter implements ResultWriter {
        @Override
        public final void writeResult(PrintWriter out) throws Exception {
            JsonWriter writer = new JsonWriter(out);
            writer.setIndent("  ");
            writeJson(writer);
            out.println();
        }

        public abstract void writeJson(JsonWriter out) throws Exception;
    }

    public static boolean hasOutputSocket(Intent intent) {
        return intent != null && validAddress(intent.getStringExtra(OUTPUT_SOCKET));
    }

    private static boolean hasAddress(String address) {
        return address != null && !address.isEmpty();
    }

    private static boolean validAddress(String address) {
        return hasAddress(address) && address.length() <= 107 && address.indexOf(0) < 0 &&
            StandardCharsets.UTF_8.newEncoder().canEncode(address) &&
            address.getBytes(StandardCharsets.UTF_8).length <= 107;
    }

    public static void copyIntentExtras(Intent from, Intent to) {
        to.putExtra("api_method", from.getStringExtra("api_method"));
        to.putExtra(INPUT_SOCKET, from.getStringExtra(INPUT_SOCKET));
        to.putExtra(OUTPUT_SOCKET, from.getStringExtra(OUTPUT_SOCKET));
        to.putExtra(STATUS_SOCKET, from.getStringExtra(STATUS_SOCKET));
    }

    public static void setContext(Context context) {
        appContext = context.getApplicationContext();
    }

    public static void noteDone(BroadcastReceiver receiver, Intent intent) {
        returnData(receiver, intent, null);
    }

    public static void returnError(Object caller, Intent intent, String message) {
        returnData(caller, intent, new ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws IOException {
                out.beginObject().name("error").value(message).endObject();
            }
        }, true);
    }

    public static void returnTextError(Object caller, Intent intent, String message) {
        returnData(caller, intent, out -> out.println(message), true);
    }

    public static void returnData(Object caller, Intent intent, ResultWriter result) {
        returnData(caller, intent, result, false);
    }

    /**
     * Runs a foreground transfer. The callback runs after the worker closes its resources,
     * or immediately if the request cannot be admitted.
     */
    public static void returnTransferData(Intent intent, ResultWriter result, Runnable onWorkerFinished) {
        returnTransferData(intent, result, null, onWorkerFinished);
    }

    /** Requests cancellation of provider and stream work when the response deadline expires. */
    public static void returnTransferData(Intent intent, ResultWriter result, CancellationSignal cancellation,
                                          Runnable onWorkerFinished) {
        returnData(null, intent, result, false, cancellation, onWorkerFinished);
    }

    public static int activeTransfers() {
        synchronized (ACTIVE) {
            return activeTransfers;
        }
    }

    private static void returnData(Object caller, Intent intent, ResultWriter result, boolean errorResult) {
        returnData(caller, intent, result, errorResult, null, null);
    }

    private static void returnData(Object caller, Intent intent, ResultWriter result, boolean errorResult,
                                   CancellationSignal cancellation, Runnable onWorkerFinished) {
        Activity activity = caller instanceof Activity ? (Activity) caller : null;
        if (!hasOutputSocket(intent)) {
            if (activity != null) activity.finish();
            if (onWorkerFinished != null) onWorkerFinished.run();
            return;
        }
        String endpoint = intent.getStringExtra(OUTPUT_SOCKET);
        boolean claimed;
        synchronized (ACTIVE) {
            claimed = !RECENT.contains(endpoint) && ACTIVE.add(endpoint);
        }
        if (!claimed) {
            if (onWorkerFinished != null) onWorkerFinished.run();
            return;
        }
        BroadcastReceiver receiver = caller instanceof BroadcastReceiver ? (BroadcastReceiver) caller : null;
        boolean ordered = receiver != null && receiver.isOrderedBroadcast();
        int timeoutSeconds = receiver != null ? BROADCAST_SECONDS : ACTIVITY_SECONDS;
        BroadcastReceiver.PendingResult pending = receiver == null ? null : receiver.goAsync();
        WeakReference<Activity> activityRef = new WeakReference<>(activity);
        IntConsumer reportResult = status -> {
            if (pending != null) {
                try {
                    if (ordered) pending.setResultCode(status);
                } finally {
                    pending.finish();
                }
            } else {
                Activity current = activityRef.get();
                if (current != null) current.runOnUiThread(() -> {
                    Activity visible = activityRef.get();
                    if (visible != null && !visible.isDestroyed()) {
                        visible.setResult(status);
                        visible.finish();
                    }
                });
            }
        };
        ResponseCompletion completion = new ResponseCompletion(reportResult,
            () -> finishResponse(endpoint, onWorkerFinished, true));

        try {
            // Hold the accounting lock until execute() accepts the worker. An immediate
            // worker exit can only decrement the count after admission is recorded here.
            synchronized (ACTIVE) {
                RESPONSES.execute(() -> runResponse(intent, result, errorResult, cancellation,
                    timeoutSeconds, completion));
                if (onWorkerFinished != null) activeTransfers++;
            }
        } catch (RejectedExecutionException saturated) {
            Logger.logWarn(LOG_TAG, "API response capacity exhausted");
            try {
                reportResult.accept(1);
            } finally {
                finishResponse(endpoint, onWorkerFinished, false);
            }
        }
    }

    private static void runResponse(Intent intent, ResultWriter result, boolean errorResult,
                                    CancellationSignal cancellation, int timeoutSeconds,
                                    ResponseCompletion completion) {
        ResponseSockets sockets = new ResponseSockets();
        ScheduledFuture<?> deadline = null;
        int status = 1;
        try {
            deadline = DEADLINES.schedule(() -> {
                try {
                    sockets.abort();
                } finally {
                    try {
                        completion.deadlineExpired();
                    } finally {
                        if (cancellation != null) cancellation.cancel();
                    }
                }
            }, timeoutSeconds, TimeUnit.SECONDS);
            sendResponse(intent, result, sockets);
            status = errorResult ? 1 : 0;
        } catch (Exception exception) {
            Logger.logError(LOG_TAG, "API response failed: " + exception.getClass().getSimpleName());
        } finally {
            try {
                sendStatus(intent, status, sockets);
            } finally {
                if (deadline != null) deadline.cancel(false);
                completion.workerExited(status);
            }
        }
    }

    private static void finishResponse(String endpoint, Runnable onWorkerFinished, boolean admitted) {
        synchronized (ACTIVE) {
            ACTIVE.remove(endpoint);
            RECENT.add(endpoint);
            if (RECENT.size() > 256) RECENT.remove(RECENT.iterator().next());
            if (admitted && onWorkerFinished != null) activeTransfers--;
        }
        if (onWorkerFinished != null) onWorkerFinished.run();
    }

    /** Lifecycle reporting may precede resource release when the deadline wins. */
    static final class ResponseCompletion {
        private static final int RUNNING = 0;
        private static final int DEADLINE_EXPIRED = 1;
        private static final int WORKER_EXITED = 2;

        private final AtomicInteger state = new AtomicInteger(RUNNING);
        private final IntConsumer reportResult;
        private final Runnable releaseWorker;

        ResponseCompletion(IntConsumer reportResult, Runnable releaseWorker) {
            this.reportResult = reportResult;
            this.releaseWorker = releaseWorker;
        }

        void deadlineExpired() {
            if (state.compareAndSet(RUNNING, DEADLINE_EXPIRED)) reportResult.accept(1);
        }

        void workerExited(int status) {
            int previous = state.getAndSet(WORKER_EXITED);
            if (previous == WORKER_EXITED) return;
            try {
                if (previous == RUNNING) reportResult.accept(status);
            } finally {
                releaseWorker.run();
            }
        }
    }

    /** The worker closes sockets. The deadline can shut them down without releasing their FDs. */
    private static final class ResponseSockets {
        private final Set<LocalSocket> opened = new HashSet<>();
        private boolean aborted;

        synchronized void checkDeadline() throws IOException {
            if (aborted) throw new IOException("API response deadline exceeded");
        }

        synchronized LocalSocket add() throws IOException {
            checkDeadline();
            LocalSocket socket = new LocalSocket();
            opened.add(socket);
            return socket;
        }

        void close(LocalSocket socket) throws IOException {
            synchronized (this) {
                opened.remove(socket);
            }
            socket.close();
        }

        synchronized void abort() {
            aborted = true;
            for (LocalSocket socket : opened) {
                var descriptor = socket.getFileDescriptor();
                if (descriptor == null) continue;
                try {
                    Os.shutdown(descriptor, OsConstants.SHUT_RDWR);
                } catch (ErrnoException ignored) {
                    // A peer may have already disconnected.
                }
            }
        }
    }

    private static void sendResponse(Intent intent, ResultWriter result, ResponseSockets sockets) throws Exception {
        String outputAddress = intent.getStringExtra(OUTPUT_SOCKET);
        LocalSocket output = openApiSocket(outputAddress, sockets);
        try {
            if (result == null) return;
            PrintWriter writer = new PrintWriter(new OutputStreamWriter(output.getOutputStream(), StandardCharsets.UTF_8));
            try {
                if (result instanceof BinaryOutput) {
                    ((BinaryOutput) result).output = output.getOutputStream();
                }
                if (result instanceof WithInput) {
                    LocalSocket input = openApiSocket(intent.getStringExtra(INPUT_SOCKET), sockets);
                    try {
                        ((WithInput) result).setInput(input.getInputStream());
                        result.writeResult(writer);
                    } finally {
                        sockets.close(input);
                    }
                } else {
                    result.writeResult(writer);
                }
            } finally {
                // An incomplete binary result is signalled on the status socket, never by appending text.
                if (writer.checkError()) throw new IOException("Could not write API response");
            }
        } finally {
            sockets.close(output);
        }
    }

    private static void sendStatus(Intent intent, int status, ResponseSockets sockets) {
        String address = intent.getStringExtra(STATUS_SOCKET);
        if (!hasAddress(address)) return;
        try {
            LocalSocket socket = openApiSocket(address, sockets);
            try {
                socket.getOutputStream().write('0' + status);
            } finally {
                sockets.close(socket);
            }
        } catch (IOException | RuntimeException exception) {
            Logger.logDebug(LOG_TAG, "Could not deliver API completion status");
        }
    }

    private static LocalSocket openApiSocket(String address, ResponseSockets sockets) throws IOException {
        if (!hasAddress(address)) throw new IOException("Missing API socket address");
        if (!validAddress(address)) {
            throw new IOException("Invalid API socket address");
        }

        Namespace namespace = Namespace.ABSTRACT;
        if (address.startsWith("/")) {
            File path = new File(address);
            File appData = new File(appContext.getApplicationInfo().dataDir);
            if (!path.getCanonicalPath().startsWith(appData.getCanonicalPath() + "/")) {
                throw new IOException("API socket must be in the app data directory");
            }
            namespace = Namespace.FILESYSTEM;
        }

        LocalSocket socket = sockets.add();
        boolean verified = false;
        try {
            socket.connect(new LocalSocketAddress(address, namespace));
            if (socket.getPeerCredentials().getUid() != Process.myUid()) {
                throw new IOException("Unexpected UID for API socket");
            }
            socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
            sockets.checkDeadline();
            verified = true;
            return socket;
        } finally {
            if (!verified) sockets.close(socket);
        }
    }
}
