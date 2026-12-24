package dev.milesarch.rustermux.shared.errors;

import android.content.Context;

import dev.milesarch.rustermux.shared.diagnostics.DiagnosticText;
import dev.milesarch.rustermux.shared.logger.Logger;

import java.io.IOException;

/** A failure returned by filesystem and local-socket compatibility boundaries. */
public final class Error {
    private final String type;
    private final int code;
    private final String message;
    private final Throwable cause;

    Error(String type, int code, String message, Throwable cause) {
        this.type = type;
        this.code = code;
        this.message = message;
        this.cause = cause;
    }

    public String getType() {
        return type;
    }

    public int getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    public Throwable getCause() {
        return cause;
    }

    public IOException asIOException() {
        return new IOException(getMinimalErrorString(), cause);
    }

    public static String getMinimalErrorString(Error failure) {
        return failure == null ? "null" : failure.getMinimalErrorString();
    }

    public String getMinimalErrorString() {
        return "(" + code + ") " + type + ": " + message;
    }

    public String getErrorLogString() {
        return DiagnosticText.sanitize(getMinimalErrorString()
            + (cause == null ? "" : "\n" + DiagnosticText.describe(cause)));
    }

    @Override
    public String toString() {
        return getErrorLogString();
    }

    public static void logErrorAndShowToast(Context context, String logTag, Error failure) {
        if (failure != null) failure.logErrorAndShowToast(context, logTag);
    }

    public void logErrorAndShowToast(Context context, String logTag) {
        Logger.logErrorExtended(logTag, getErrorLogString());
        Logger.showToast(context, DiagnosticText.sanitize(message), true);
    }
}
