package dev.milesarch.rustermux.shared.termux.state;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Map;

/** Process-wide owner of app-private counters and one-time initialization markers. */
public final class OperationalState {
    private static final String PENDING_INTENT_ID = "last_pending_intent_request_code";
    private static final String MOTD_INITIALIZED = "motd_initialized";
    private static final String MIGRATED = "state_v1";

    private static OperationalState instance;
    private final SharedPreferences state;

    public static synchronized OperationalState get(Context context) {
        if (instance == null) instance = new OperationalState(context.getApplicationContext());
        return instance;
    }

    private OperationalState(Context context) {
        state = context.getSharedPreferences("rustermux_state", Context.MODE_PRIVATE);
        if (state.getBoolean(MIGRATED, false)) return;
        Map<String, ?> api = context.getSharedPreferences("dev.milesarch.rustermux.api", Context.MODE_PRIVATE).getAll();
        boolean motd = Boolean.TRUE.equals(context.getSharedPreferences("termux_shell_defaults",
            Context.MODE_PRIVATE).getAll().get(MOTD_INITIALIZED));
        state.edit()
            .putInt(PENDING_INTENT_ID, counter(api.get(PENDING_INTENT_ID)))
            .putBoolean(MOTD_INITIALIZED, motd).putBoolean(MIGRATED, true).apply();
    }

    private static int counter(Object value) {
        return value instanceof Integer ? Math.max(0, (Integer) value) : 0;
    }

    public synchronized int nextPendingIntentId() {
        int previous = state.getInt(PENDING_INTENT_ID, 0);
        int next = previous == Integer.MAX_VALUE ? 0 : previous + 1;
        state.edit().putInt(PENDING_INTENT_ID, next).apply();
        return next;
    }

    public boolean isMotdInitialized() {
        return state.getBoolean(MOTD_INITIALIZED, false);
    }

    public void markMotdInitialized() {
        state.edit().putBoolean(MOTD_INITIALIZED, true).apply();
    }
}
