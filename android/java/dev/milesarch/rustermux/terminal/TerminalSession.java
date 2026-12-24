package dev.milesarch.rustermux.terminal;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import dev.milesarch.rustermux.process.NativeProcess;
import dev.milesarch.rustermux.process.PtyProcess;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Consumer;

/** Main-thread terminal model attached to a separately owned native PTY process. */
public final class TerminalSession extends TerminalOutput {
    public final String mHandle = UUID.randomUUID().toString();
    TerminalEmulator mEmulator;
    private final TerminalSessionClient mClient;
    private final Integer mTranscriptRows;
    private final byte[] mUtf8InputBuffer = new byte[5];
    private PtyProcess mProcess;
    private long mViewportGeneration;

    public TerminalSession(Integer transcriptRows, TerminalSessionClient client) {
        mTranscriptRows = transcriptRows;
        mClient = client;
    }

    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) return;
        mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        if (mProcess != null) mProcess.resize(new PtyProcess.Geometry(columns, rows, cellWidthPixels, cellHeightPixels));
    }

    public String getTitle() {
        return mEmulator == null ? null : mEmulator.getTitle();
    }

    public void initializeEmulatorAsync(int columns, int rows, int cellWidthPixels, int cellHeightPixels,
                                        PtyProcess.Preparation preparation, Consumer<Exception> completion,
                                        Runnable onResourcesReleased) {
        if (mEmulator != null) throw new IllegalStateException("Terminal session already started");
        mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels,
            mTranscriptRows, mClient);
        Handler main = new Handler(Looper.getMainLooper());
        mProcess = new PtyProcess(new PtyProcess.Geometry(columns, rows, cellWidthPixels, cellHeightPixels),
            main::post, new PtyProcess.Listener() {
                private final byte[] receiveBuffer = new byte[PtyProcess.OUTPUT_CAPACITY];

                @Override
                public void onStartup(Exception failure) {
                    try {
                        completion.accept(failure);
                    } finally {
                        if (failure != null) detachProcessCallbacks();
                    }
                }

                @Override
                public void onOutputAvailable() {
                    int bytesRead = mProcess.readOutput(receiveBuffer);
                    if (bytesRead > 0) {
                        mEmulator.append(receiveBuffer, bytesRead);
                        notifyScreenUpdate();
                    }
                }

                @Override
                public void onTransportClosed() {
                    mClient.onSessionTransportClosed(TerminalSession.this);
                }

                @Override
                public void onExit(NativeProcess.ExitStatus exit) {
                    onOutputAvailable();
                    appendExitStatus(exit);
                    notifyScreenUpdate();
                    mClient.onSessionFinished(TerminalSession.this);
                }
            }, onResourcesReleased);
        mProcess.start(preparation);
    }

    /** Relinquish presentation callbacks while the process owner continues to watch its child. */
    public void detachProcessCallbacks() {
        if (mProcess != null) mProcess.detachListener();
    }

    public PtyProcess.Snapshot processSnapshot() {
        return mProcess == null ? null : mProcess.snapshot();
    }

    /** Offer one complete input batch. Returns false when the transport cannot accept it. */
    public boolean offerInput(byte[] data, int offset, int count) {
        return mProcess != null && mProcess.writeInput(data, offset, count);
    }

    public boolean paste(String text) {
        if (mEmulator == null || mProcess == null) return false;
        byte[] encoded = mEmulator.formatPaste(text).getBytes(StandardCharsets.UTF_8);
        return offerInput(encoded, 0, encoded.length);
    }

    @Override
    public void write(byte[] data, int offset, int count) {
        if (!offerInput(data, offset, count) && isRunning()) {
            mClient.onInputRejected(this);
        }
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint < 0 || codePoint > Character.MAX_CODE_POINT || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) is the highest code point, [0xD800,0xDFFF] is the surrogate range.
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* We have checked codePoint <= 1114111 above, so we have max 21 bits = 0b111111111111111111111 */
            /* 11110xxx leading byte with leading 3 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    /**
     * Copy up to one screen of requested rows, including scrollback at negative row coordinates.
     * The generation is a capture ordinal scoped to this session. A zero row count reads metadata.
     */
    public @Nullable TerminalViewport snapshotViewport(int topRow, int rowCount) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("Terminal viewports are captured on the main looper");
        }
        return mEmulator == null ? null : mEmulator.snapshotViewport(mHandle, ++mViewportGeneration, topRow, rowCount);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        if (mEmulator != null) {
            mEmulator.reset();
            notifyScreenUpdate();
        }
    }

    public enum Termination { ACCEPTED, ALREADY_EXITED, PERMISSION_DENIED, UNAVAILABLE, CLEANUP_PENDING }

    public Termination terminate(boolean releasePty) {
        if (mProcess == null) return Termination.UNAVAILABLE;
        return switch (mProcess.terminate(releasePty)) {
            case ACCEPTED -> Termination.ACCEPTED;
            case ALREADY_EXITED -> Termination.ALREADY_EXITED;
            case PERMISSION_DENIED -> Termination.PERMISSION_DENIED;
            case UNAVAILABLE -> Termination.UNAVAILABLE;
            case CLEANUP_PENDING -> Termination.CLEANUP_PENDING;
        };
    }

    public void closeProcessTransport() {
        if (mProcess != null) mProcess.closeTransport();
    }

    public boolean finishIfRunning() {
        return terminate(false) == Termination.ACCEPTED;
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    public boolean isRunning() {
        PtyProcess.Snapshot current = processSnapshot();
        return current != null && current.pid() > 0 && current.transport() == PtyProcess.Transport.PTY_OPEN;
    }

    /** Only valid after the direct child exited. */
    public int getExitStatus() {
        PtyProcess.Snapshot current = processSnapshot();
        NativeProcess.ExitStatus exit = current == null ? null : current.exitStatus();
        if (exit == null) return 0;
        if (exit.errno() != 0) return Integer.MIN_VALUE;
        return exit.signal() == 0 ? exit.code() : -exit.signal();
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public boolean acceptsOsc52ClipboardRequest() {
        return mClient.acceptsOsc52ClipboardRequest(this);
    }

    @Override
    public void onOsc52ClipboardRequest(String text) {
        mClient.onOsc52ClipboardRequest(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }

    public int getPid() {
        PtyProcess.Snapshot current = processSnapshot();
        if (current == null) return 0;
        return current.child() == PtyProcess.Child.CHILD_REAPED ||
            current.child() == PtyProcess.Child.CHILD_NO_LONGER_WAITABLE ? -1 : current.pid();
    }

    public String getCwd() {
        return mProcess == null ? null : mProcess.workingDirectory();
    }

    private void appendExitStatus(NativeProcess.ExitStatus exit) {
        mEmulator.finishInput();
        String description = "\r\n[Process completed";
        if (exit.errno() != 0) description += " (status unavailable)";
        else if (exit.signal() != 0) description += " (signal " + exit.signal() + ")";
        else if (exit.code() != 0) description += " (code " + exit.code() + ")";
        byte[] text = (description + "]").getBytes(StandardCharsets.UTF_8);
        mEmulator.append(text, text.length);
    }
}
