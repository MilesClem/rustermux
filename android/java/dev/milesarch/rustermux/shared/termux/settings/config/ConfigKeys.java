package dev.milesarch.rustermux.shared.termux.settings.config;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Typed Android setting identifiers and safe defaults for an unavailable engine. */
public final class ConfigKeys {
    private static final Map<String, Key<?>> KEYS = new LinkedHashMap<>();

    public static final Key<Integer> VERSION = register("version", 1);
    public static final Key<String> BELL = register("terminal.bell", "vibrate");
    public static final Key<String> CURSOR_STYLE = register("terminal.cursor-style", "block");
    public static final Key<Integer> CURSOR_BLINK = register("terminal.cursor-blink-ms", 0);
    public static final Key<Integer> TRANSCRIPT_ROWS = register("terminal.transcript-rows", 2000);
    public static final Key<Integer> MARGIN_HORIZONTAL = register("terminal.margin-horizontal", 3);
    public static final Key<Integer> MARGIN_VERTICAL = register("terminal.margin-vertical", 0);
    public static final Key<String> WORKING_DIRECTORY = register("terminal.working-directory", "~");
    public static final Key<Integer> TMP_CLEANUP_DAYS = register("terminal.tmp-cleanup-days", 3);
    public static final Key<Boolean> OPEN_LINK_ON_TAP = register("terminal.open-link-on-tap", false);
    public static final Key<String> OSC52_CLIPBOARD = register("terminal.osc52-clipboard", "disabled");
    public static final Key<Boolean> AM_SOCKET = register("terminal.am-socket", true);

    public static final Key<String> FONT = register("fonts.family", "hack-nerd-font-mono");
    public static final Key<String> FONT_PATH = register("fonts.custom-path", "~/.termux/font.ttf");
    public static final int MIN_FONT_SIZE = 4;
    public static final int MAX_FONT_SIZE = 256;
    public static final Key<Integer> FONT_SIZE = register("fonts.size-px", 0);
    public static final Key<String> PALETTE = register("colors.palette", "gruvbox-material-dark-medium");
    public static final Key<String> TERMINAL_BACKGROUND = register("colors.background", "");
    public static final Key<String> TERMINAL_FOREGROUND = register("colors.foreground", "");
    public static final Key<String> TERMINAL_CURSOR = register("colors.cursor", "");
    public static final Key<String> TERMINAL_SELECTION = register("colors.selection", "");
    public static final Key<Map<String, String>> ANSI_COLORS = register("colors.ansi", Map.of());

    public static final Key<Boolean> SOFT_KEYBOARD = register("input.soft-keyboard", true);
    public static final Key<Boolean> SOFT_KEYBOARD_WITHOUT_HARDWARE = register("input.soft-keyboard-without-hardware", false);
    public static final Key<Boolean> HIDE_SOFT_KEYBOARD_ON_START = register("input.hide-soft-keyboard-on-start", false);
    public static final Key<String> KEYBOARD_TOGGLE = register("input.keyboard-toggle", "show/hide");
    public static final Key<String> BACK_KEY = register("input.back-key", "back");
    public static final Key<String> VOLUME_KEYS = register("input.volume-keys", "virtual");
    public static final Key<Boolean> CHAR_BASED_INPUT = register("input.character-based-input", false);
    public static final Key<Boolean> CTRL_SPACE_WORKAROUND = register("input.ctrl-space-workaround", false);

    public static final Key<Boolean> SHOW_EXTRA_KEYS = register("extra-keys.visible", true);
    public static final Key<Boolean> EXTRA_KEYS_ALL_CAPS = register("extra-keys.all-caps", true);
    public static final Key<String> EXTRA_KEYS_STYLE = register("extra-keys.style", "default");
    public static final Key<Double> EXTRA_KEYS_HEIGHT = register("extra-keys.height-scale", 1.0);
    public static final Key<List<List<Object>>> EXTRA_KEYS = register("extra-keys.rows", defaultExtraKeys());

    public static final Key<String> NIGHT_MODE = register("interface.night-mode", "system");
    public static final Key<Boolean> KEEP_SCREEN_ON = register("interface.keep-screen-on", false);
    public static final Key<Boolean> KEYBOARD_MARGIN = register("interface.keyboard-insets", true);
    public static final Key<Boolean> FULL_SCREEN = register("interface.fullscreen", false);
    public static final Key<Boolean> FULL_SCREEN_WORKAROUND = register("interface.fullscreen-workaround", false);
    public static final Key<String> UI_BACKGROUND = register("interface.background", "");
    public static final Key<String> UI_FOREGROUND = register("interface.foreground", "");
    public static final Key<String> UI_ACCENT = register("interface.accent", "");
    public static final Key<Boolean> SHOW_TAB_BAR = register("sessions.show-tab-bar", true);
    public static final Key<Boolean> SHOW_SESSION_TOAST = register("sessions.show-switch-toast", true);

    public static final Key<String> SHORTCUT_TOGGLE_CONTROL = register("shortcuts.toggle-control", "ctrl+alt+shift+space");
    public static final Key<String> SHORTCUT_CREATE = register("shortcuts.create", "n");
    public static final Key<String> SHORTCUT_PREVIOUS = register("shortcuts.previous", "left");
    public static final Key<String> SHORTCUT_NEXT = register("shortcuts.next", "right");
    public static final Key<String> SHORTCUT_RENAME = register("shortcuts.rename", "r");
    public static final Key<String> SHORTCUT_TERMINATE = register("shortcuts.terminate", "x");
    public static final Key<String> SHORTCUT_CLOSE = register("shortcuts.close", "c");
    public static final Key<String> SHORTCUT_MOVE_LEFT = register("shortcuts.move-left", "shift+left");
    public static final Key<String> SHORTCUT_MOVE_RIGHT = register("shortcuts.move-right", "shift+right");
    public static final Key<String> SHORTCUT_TOGGLE_TAB_BAR = register("shortcuts.toggle-tab-bar", "b");

    public static final Key<Integer> LOG_LEVEL = register("preferences.log-level", 1);
    public static final Key<Boolean> KEY_LOGGING = register("preferences.key-logging", false);
    public static final Key<Boolean> CRASH_NOTIFICATIONS = register("preferences.crash-notifications", true);
    public static final Key<Boolean> FILE_SHARE_DISABLED = register("preferences.disable-file-share-receiver", false);
    public static final Key<Boolean> FILE_VIEW_DISABLED = register("preferences.disable-file-view-receiver", false);

    public static final Key<Integer> ICON_KEYBOARD = register("icons.keyboard", 0xf030c);
    public static final Key<Integer> ICON_SETTINGS = register("icons.settings", 0xeb51);
    public static final Key<Integer> ICON_NEW_SESSION = register("icons.new-session", 0xf067);
    public static final Key<Integer> ICON_SESSION_MODE = register("icons.session-mode", 0xf03a);

    private ConfigKeys() {}

    /** The Rust engine validates setting values. Java projects their wire types. */
    public static final class Key<T> {
        public final String path;
        final T fallback;

        private Key(String path, T fallback) {
            this.path = path;
            this.fallback = fallback;
        }

        Object project(Object value) throws IOException {
            if (fallback instanceof Integer) {
                if (value instanceof Long number && number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE)
                    return number.intValue();
            } else if (fallback instanceof Map<?, ?>) {
                if (value instanceof Map<?, ?> map && map.values().stream().allMatch(String.class::isInstance)) return map;
            } else if (fallback instanceof List<?>) {
                if (value instanceof List<?> list && list.stream().allMatch(List.class::isInstance)) return list;
            } else if (fallback.getClass().isInstance(value)) {
                return value;
            }
            throw new IOException("Native configuration response has an invalid type for " + path + ".");
        }
    }

    private static <T> Key<T> register(String path, T fallback) {
        Key<T> key = new Key<>(path, fallback);
        KEYS.put(path, key);
        return key;
    }

    static Map<Key<?>, Object> project(Object raw) throws IOException {
        if (!(raw instanceof Map<?, ?> values) || !values.keySet().equals(KEYS.keySet())) {
            throw new IOException("Native configuration schema does not match the application.");
        }
        Map<Key<?>, Object> snapshot = new LinkedHashMap<>();
        for (Key<?> key : KEYS.values()) snapshot.put(key, key.project(values.get(key.path)));
        return Map.copyOf(snapshot);
    }

    static Map<Key<?>, Object> fallbackValues() {
        Map<Key<?>, Object> values = new LinkedHashMap<>();
        for (Key<?> key : KEYS.values()) values.put(key, key.fallback);
        return Map.copyOf(values);
    }

    static boolean isColor(String value) {
        return value.matches("#[0-9a-fA-F]{6}");
    }

    private static List<List<Object>> defaultExtraKeys() {
        return List.of(
            List.of("ESC", "/", Map.of("key", "-", "popup", "|"), "HOME", "UP", "END", "PGUP"),
            List.of("TAB", "CTRL", "ALT", "LEFT", "DOWN", "RIGHT", "PGDN"));
    }
}
