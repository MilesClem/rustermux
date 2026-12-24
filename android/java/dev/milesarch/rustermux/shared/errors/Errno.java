package dev.milesarch.rustermux.shared.errors;

import java.util.Locale;

/** A domain code and message template for a legacy result-returning boundary. */
public class Errno {
    public static final String TYPE = "Error";

    private final String type;
    private final int code;
    private final String message;

    public Errno(String type, int code, String message) {
        this.type = type;
        this.code = code;
        this.message = message;
    }

    public Error getError(Object... args) {
        return getError(null, args);
    }

    public Error getError(Throwable cause, Object... args) {
        return new Error(type, code, args.length == 0 ? message : String.format(Locale.ROOT, message, args), cause);
    }

    public boolean equalsErrorTypeAndCode(Error failure) {
        return failure != null && type.equals(failure.getType()) && code == failure.getCode();
    }
}
