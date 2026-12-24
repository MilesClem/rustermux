package dev.milesarch.rustermux.app.terminal;

import android.app.Application;
import android.content.Context;

import dev.milesarch.rustermux.shared.termux.settings.config.ConfigKeys;
import dev.milesarch.rustermux.shared.termux.settings.config.TerminalPalette;
import dev.milesarch.rustermux.shared.termux.settings.config.TermuxConfig;
import dev.milesarch.rustermux.terminal.TerminalColorScheme;
import dev.milesarch.rustermux.terminal.TerminalColors;
import dev.milesarch.rustermux.terminal.TextStyle;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class TerminalAssetTest {
    private Context context;
    private TermuxConfig config;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        config = TermuxConfig.get(context);
        Files.write(config.file().toPath(), "version = 1\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(config.diagnostic(), config.reload());
    }

    @Test
    public void defaultPaletteAndAllEightChoicesLoad() throws Exception {
        assertEquals(8, context.getAssets().list("rustermux/palettes").length);
        assertPalette(0xff282828, 0xffd4be98);
        selectPalette("gruvbox-dark", 0xff1d2021, 0xffebdbb2);
        selectPalette("gruvbox-light", 0xfff9f5d7, 0xff3c3836);
        selectPalette("gruvbox-material-dark-hard", 0xff1d2021, 0xffd4be98);
        selectPalette("gruvbox-material-dark-medium", 0xff282828, 0xffd4be98);
        selectPalette("gruvbox-material-dark-soft", 0xff32302f, 0xffd4be98);
        selectPalette("gruvbox-material-light-hard", 0xfff9f5d7, 0xff654735);
        selectPalette("gruvbox-material-light-medium", 0xfffbf1c7, 0xff654735);
        selectPalette("gruvbox-material-light-soft", 0xfff2e5bc, 0xff654735);
    }

    @Test
    public void customColorsAndSelectionAreIndependentOfAppColors() throws Exception {
        assertTrue(config.set(ConfigKeys.TERMINAL_BACKGROUND, "#123456"));
        assertTrue(config.set(ConfigKeys.TERMINAL_FOREGROUND, "#abcdef"));
        assertTrue(config.set(ConfigKeys.TERMINAL_SELECTION, "#aabbcc"));
        assertTrue(config.set(ConfigKeys.UI_BACKGROUND, "#010203"));
        selectPalette("custom", 0xff123456, 0xffabcdef);
        TerminalColorScheme colors = new TerminalColorScheme();
        colors.updateWith(TerminalPalette.load(context, config.snapshot()));
        assertEquals(0xffaabbcc, colors.selectionColor());
    }

    @Test
    public void fontChoiceUsesBundledOrValidatedCustomPaths() throws Exception {
        assertEquals("hack-nerd-font-mono", config.snapshot().get(ConfigKeys.FONT));
        assertFontAsset("HackNerdFontMono-Regular.ttf");
        assertFontAsset("JetBrains-Mono.ttf");
        Path customFont = Path.of(config.workingDirectory("~/local.ttf"));
        Files.createDirectories(customFont.getParent());
        Files.deleteIfExists(customFont);
        try (InputStream font = context.getAssets().open("appearance/fonts/JetBrains-Mono.ttf")) {
            Files.copy(font, customFont);
        }
        assertTrue(config.set(ConfigKeys.FONT_PATH, "~/local.ttf"));
        assertTrue(config.diagnostic(), config.set(ConfigKeys.FONT, "custom"));
        assertEquals(customFont.toRealPath(), config.customFont(config.snapshot().get(ConfigKeys.FONT_PATH)).toPath());
    }

    @Test
    public void applyingDefaultsPreservesOscOverridesInEachSession() throws Exception {
        TerminalColors modified = new TerminalColors();
        TerminalColors unmodified = new TerminalColors();
        modified.tryParseColor(1, "#ff0000");
        modified.tryParseColor(TextStyle.COLOR_INDEX_BACKGROUND, "#112233");
        assertTrue(config.set(ConfigKeys.PALETTE, "gruvbox-light"));
        TerminalColors.COLOR_SCHEME.updateWith(TerminalPalette.load(context, config.snapshot()));
        modified.refreshDefaults();
        unmodified.refreshDefaults();
        assertEquals(0xffff0000, modified.mCurrentColors[1]);
        assertEquals(0xff112233, modified.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
        assertEquals(0xfff9f5d7, unmodified.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
        modified.reset(TextStyle.COLOR_INDEX_BACKGROUND);
        assertEquals(0xfff9f5d7, modified.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
    }

    private void selectPalette(String name, int background, int foreground) throws Exception {
        assertTrue(config.diagnostic(), config.set(ConfigKeys.PALETTE, name));
        assertPalette(background, foreground);
    }

    private void assertPalette(int background, int foreground) throws Exception {
        TerminalColorScheme colors = new TerminalColorScheme();
        colors.updateWith(TerminalPalette.load(context, config.snapshot()));
        assertEquals(background, colors.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND]);
        assertEquals(foreground, colors.mDefaultColors[TextStyle.COLOR_INDEX_FOREGROUND]);
    }

    private void assertFontAsset(String name) throws Exception {
        try (InputStream data = context.getAssets().open("appearance/fonts/" + name)) {
            assertEquals(12, data.readNBytes(12).length);
        }
    }
}
