package dev.milesarch.rustermux.shared.diagnostics;

import java.time.Instant;
import java.util.regex.Pattern;

/** Bounded plain text for local diagnostics. */
public final class DiagnosticText {
    public static final int MAX_CHARS = 12_288;
    private static final int MAX_CAUSES = 5;
    private static final int MAX_FRAMES = 24;
    private static final String OMITTED = "\n[details omitted]";
    private static final Pattern PRIVATE_KEY = Pattern.compile(
        "-----BEGIN [^\\n]{0,80}PRIVATE KEY-----[\\s\\S]*?(?:-----END [^\\n]{0,80}PRIVATE KEY-----|$)");
    private static final Pattern SECRET = Pattern.compile(
        "(?i)(\\b[\\w-]*(?:authorization|token|secret|password|passwd|api[_-]?key|private[_-]?key|credential|cookie)"
            + "[\\w-]*[\"']?\\s*[:=][\\t ]*)[^\\r\\n]+");
    private static final Pattern URL_CREDENTIALS = Pattern.compile(
        "(?i)(\\b[a-z][a-z0-9+.-]{0,31}://)[^\\s/@]+@");

    private DiagnosticText() {}

    public static String sanitize(String input) {
        if (input == null) return "";
        int limit = Math.min(input.length(), MAX_CHARS);
        StringBuilder safe = new StringBuilder(limit);
        for (int index = 0; index < limit; index++) {
            char value = input.charAt(index);
            if (value == '\r') {
                if (index + 1 >= limit || input.charAt(index + 1) != '\n') safe.append('\n');
            } else if (value == '\n' || value == '\t' || !Character.isISOControl(value)) {
                safe.append(value);
            }
        }
        String redacted = PRIVATE_KEY.matcher(safe).replaceAll("[private key omitted]");
        redacted = SECRET.matcher(redacted).replaceAll("$1[redacted]");
        redacted = URL_CREDENTIALS.matcher(redacted).replaceAll("$1[redacted]@");
        if (input.length() > limit || redacted.length() > MAX_CHARS) {
            redacted = redacted.substring(0, Math.min(redacted.length(), MAX_CHARS - OMITTED.length())) + OMITTED;
        }
        return redacted;
    }

    public static String describe(Throwable failure) {
        return describe(failure, true);
    }

    /** Runtime exceptions may include process data, so omit their messages by default in crash records. */
    static String describe(Throwable failure, boolean includeMessages) {
        StringBuilder text = new StringBuilder();
        for (int depth = 0; failure != null && depth < MAX_CAUSES && text.length() < MAX_CHARS; depth++) {
            if (depth != 0) text.append("\nCaused by ");
            text.append(failure.getClass().getName());
            if (includeMessages && failure.getMessage() != null) {
                text.append(": ").append(sanitize(failure.getMessage()));
            }
            StackTraceElement[] frames = failure.getStackTrace();
            for (int index = 0; index < Math.min(frames.length, MAX_FRAMES); index++) {
                text.append("\n  at ").append(frames[index]);
            }
            if (frames.length > MAX_FRAMES) text.append(OMITTED);
            failure = failure.getCause();
        }
        if (failure != null) text.append(OMITTED);
        return sanitize(text.toString());
    }

    public static String crashRecord(Thread thread, Throwable failure) {
        return sanitize("Failure: unexpected runtime error\nTime (UTC): " + Instant.now()
            + "\nThread: " + thread.getId() + "\n\n" + describe(failure, false));
    }
}
