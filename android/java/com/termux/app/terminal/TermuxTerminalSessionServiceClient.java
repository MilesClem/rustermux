package com.termux.app.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

/** Routes terminal model callbacks to the process-independent session API. */
public final class TermuxTerminalSessionServiceClient implements TerminalSessionClient {
    private final TermuxService service;

    public TermuxTerminalSessionServiceClient(TermuxService service) {
        this.service = service;
    }

    @Override
    public void onSessionFinished(@NonNull TerminalSession session) {
        service.onTerminalProcessFinished(session);
    }

    @Override
    public void onSessionTransportClosed(@NonNull TerminalSession session) {
        service.onTerminalTransportClosed(session);
    }

    @Override
    public Integer getTerminalCursorStyle() {
        return service.getCursorStyle();
    }

    @Override
    public void onTextChanged(@NonNull TerminalSession session) {
        service.onTerminalViewportChanged(session);
    }

    @Override
    public void onTitleChanged(@NonNull TerminalSession session) {
        service.onTerminalEvent(TermuxService.SessionEventKind.TITLE_CHANGED, session);
    }

    @Override
    public void onInputRejected(@NonNull TerminalSession session) {
        service.onTerminalEvent(TermuxService.SessionEventKind.INPUT_REJECTED, session);
    }

    @Override
    public void onBell(@NonNull TerminalSession session) {
        service.onTerminalEvent(TermuxService.SessionEventKind.BELL, session);
    }

    @Override
    public void onColorsChanged(@NonNull TerminalSession session) {
        service.onTerminalViewportChanged(session);
    }

    @Override
    public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {}

    @Override
    public void onPasteTextFromClipboard(@Nullable TerminalSession session) {}

    @Override
    public void onTerminalCursorStateChange(boolean state) {}

    @Override
    public void logError(String tag, String message) {
        Logger.logError(tag, message);
    }

    @Override
    public void logWarn(String tag, String message) {
        Logger.logWarn(tag, message);
    }

    @Override
    public void logInfo(String tag, String message) {
        Logger.logInfo(tag, message);
    }

    @Override
    public void logDebug(String tag, String message) {
        Logger.logDebug(tag, message);
    }

    @Override
    public void logVerbose(String tag, String message) {
        Logger.logVerbose(tag, message);
    }

    @Override
    public void logStackTraceWithMessage(String tag, String message, Exception error) {
        Logger.logStackTraceWithMessage(tag, message, error);
    }

    @Override
    public void logStackTrace(String tag, Exception error) {
        Logger.logStackTrace(tag, error);
    }
}
