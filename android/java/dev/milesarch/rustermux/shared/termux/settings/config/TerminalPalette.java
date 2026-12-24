package dev.milesarch.rustermux.shared.termux.settings.config;

import android.content.Context;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.util.Map;
import java.util.Properties;

/** Maps bundled and custom palettes to the terminal color scheme. */
public final class TerminalPalette {
    private TerminalPalette() {}

    public static Properties load(Context context, TermuxConfig.Snapshot snapshot) throws IOException {
        String theme = snapshot.get(ConfigKeys.PALETTE);
        Properties colors;
        if ("custom".equals(theme)) {
            colors = new Properties();
            put(colors, "background", snapshot.get(ConfigKeys.TERMINAL_BACKGROUND));
            put(colors, "foreground", snapshot.get(ConfigKeys.TERMINAL_FOREGROUND));
            put(colors, "cursor", snapshot.get(ConfigKeys.TERMINAL_CURSOR));
            putAnsi(colors, snapshot.get(ConfigKeys.ANSI_COLORS));
        } else {
            try (InputStream input = context.getAssets().open("rustermux/palettes/" + theme + ".properties")) {
                colors = decode(TermuxConfig.readUtf8(input));
            }
        }
        put(colors, "selection", snapshot.get(ConfigKeys.TERMINAL_SELECTION));
        return colors;
    }

    static Properties decode(String source) throws IOException {
        Properties colors = new Properties();
        colors.load(new StringReader(source));
        if (!valid(colors.getProperty("background")) || !valid(colors.getProperty("foreground"))
            || (colors.containsKey("cursor") && !valid(colors.getProperty("cursor")))) {
            throw new IOException("Invalid bundled terminal palette");
        }
        for (int i = 0; i < 16; i++) {
            if (!valid(colors.getProperty("color" + i))) throw new IOException("Invalid bundled ANSI index " + i);
        }
        return colors;
    }

    private static boolean valid(String value) {
        return value != null && ConfigKeys.isColor(value);
    }

    private static void put(Properties properties, String key, String value) {
        if (!value.isEmpty()) properties.setProperty(key, value);
    }

    private static void putAnsi(Properties properties, Map<String, String> colors) {
        for (Map.Entry<String, String> entry : colors.entrySet()) {
            properties.setProperty("color" + entry.getKey(), entry.getValue());
        }
    }
}
