package dev.milesarch.rustermux.shared.termux.settings.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

public class TermuxConfigTest {
    private static final String DEFAULTS = "# bundled\nversion = 1\n[terminal]\nmargin-horizontal = 3\n"
        + "[interface]\nkeep-screen-on = false\n[sessions]\nshow-tab-bar = true\n"
        + "[colors]\npalette = \"gruvbox-material-dark-medium\"\nansi = {}\n";

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void nativeCompiledDefaultsMatchEveryAndroidFallback() throws IOException {
        assertEquals(ConfigKeys.fallbackValues(), NativeConfig.defaults());
    }

    @Test
    public void nativeSnapshotsKeepNestedSettingValuesImmutable() throws Exception {
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), DEFAULTS, LegacySettings::new);
        assertTrue(store.diagnostic(), store.reload());
        assertThrows(UnsupportedOperationException.class, () -> store.snapshot().get(ConfigKeys.ANSI_COLORS).put("1", "#ff0000"));
        assertThrows(UnsupportedOperationException.class, () -> store.snapshot().get(ConfigKeys.EXTRA_KEYS).get(0).add("ESC"));
        assertEquals(1.0, store.snapshot().get(ConfigKeys.EXTRA_KEYS_HEIGHT), 0.0);
    }

    @Test
    public void aMalformedJavaStringDoesNotReplaceTheAuthoritativeDocument() throws Exception {
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), DEFAULTS, LegacySettings::new);
        assertTrue(store.diagnostic(), store.reload());
        String original = read(store.file().toPath());
        assertFalse(store.set(ConfigKeys.WORKING_DIRECTORY, "bad" + (char) 0xd800));
        assertEquals(original, read(store.file().toPath()));
    }

    @Test
    public void initializesAndMigratesOnlyWhenTheAuthoritativeFileIsAbsent() throws Exception {
        Path home = temp.newFolder("home").toPath();
        Path properties = home.resolve(".termux/termux.properties");
        Files.createDirectories(properties.getParent());
        String primary = "terminal-margin-horizontal=11\nunknown-legacy=ignored\n";
        write(properties, primary);
        Path secondary = home.resolve(".config/termux/termux.properties");
        Files.createDirectories(secondary.getParent());
        write(secondary, "terminal-margin-horizontal=22\n");
        Path colors = home.resolve(".termux/colors.properties");
        write(colors, "background=#123456\ncolor1=#ff0000\ncolor2=rgb:ffff/0101/0000\ncolor3=#08f\n");
        TermuxConfig store = new TermuxConfig(home, DEFAULTS,
            () -> LegacySettings.read(home, Map.of("screen_always_on", true)));
        assertTrue(store.diagnostic(), store.reload());
        assertEquals(11, (int) store.snapshot().get(ConfigKeys.MARGIN_HORIZONTAL));
        assertTrue(store.snapshot().get(ConfigKeys.KEEP_SCREEN_ON));
        assertEquals("custom", store.snapshot().get(ConfigKeys.PALETTE));
        assertEquals("#ff0000", store.snapshot().get(ConfigKeys.ANSI_COLORS).get("1"));
        assertEquals("#ff0100", store.snapshot().get(ConfigKeys.ANSI_COLORS).get("2"));
        assertEquals("#0088ff", store.snapshot().get(ConfigKeys.ANSI_COLORS).get("3"));
        assertEquals(primary, read(properties));

        write(properties, "terminal-margin-horizontal=99\n");
        assertTrue(store.reload());
        assertEquals(11, (int) store.snapshot().get(ConfigKeys.MARGIN_HORIZONTAL));
    }

    @Test
    public void startupPublishesSettingsBeforeWritingTheRecoveryCheckpoint() throws Exception {
        Path home = temp.newFolder("home").toPath();
        Path lastGood = home.resolve("last-known-good.toml");
        Queue<Runnable> io = new ArrayDeque<>();
        TermuxConfig store = new TermuxConfig(home, DEFAULTS, LegacySettings::new, lastGood, io::add, Runnable::run);
        Path file = store.file().toPath();
        Files.createDirectories(file.getParent());
        String source = "version = 1\n[terminal]\nam-socket = false\n";
        write(file, source);

        store.loadAtStartup();

        assertFalse(store.snapshot().get(ConfigKeys.AM_SOCKET));
        assertFalse(Files.exists(lastGood));
        assertEquals(1, io.size());
        io.remove().run();
        assertEquals(source, read(lastGood));
    }

    @Test
    public void anOlderStartupCheckpointCannotReplaceANewerWrite() throws Exception {
        Path home = temp.newFolder("home").toPath();
        Path lastGood = home.resolve("last-known-good.toml");
        Queue<Runnable> io = new ArrayDeque<>();
        TermuxConfig store = new TermuxConfig(home, DEFAULTS, LegacySettings::new, lastGood, io::add, Runnable::run);

        store.loadAtStartup();
        assertTrue(store.set(ConfigKeys.AM_SOCKET, false));
        io.remove().run();

        assertEquals(read(store.file().toPath()), read(lastGood));
        assertFalse(store.snapshot().get(ConfigKeys.AM_SOCKET));
    }

    @Test
    public void rejectsMalformedDuplicateInvalidUtf8VersionAndValuesWithRecovery() throws Exception {
        Path home = temp.newFolder("home").toPath();
        Path lastGood = temp.getRoot().toPath().resolve("last-good.toml");
        TermuxConfig store = new TermuxConfig(home, DEFAULTS, LegacySettings::new, lastGood);
        assertTrue(store.reload());
        assertTrue(store.set(ConfigKeys.MARGIN_HORIZONTAL, 12));
        TermuxConfig.Snapshot good = store.snapshot();
        Path file = store.file().toPath();

        for (String invalid : new String[] {
            "version = 2\n",
            "version = 1\n[terminal]\nmargin-horizontal = 200\n",
            "version = 1\n[terminal]\nmargin-horizontal = 1\nmargin-horizontal = 2\n",
            "version = 1\n[colors]\nforeground = \"#oops\"\n",
            "version = 1\n[fonts]\nfamily = \"custom\"\ncustom-path = \"~/.missing.ttf\"\n",
            "version = 1\nbroken = " + repeat('[', 10000) + "1" + repeat(']', 10000)
        }) {
            write(file, invalid);
            assertFalse(store.reload());
            assertSame(good, store.snapshot());
            assertEquals(invalid, read(file));
            assertNotNull(store.diagnostic());
        }
        Files.write(file, new byte[] {(byte) 0xc3, 0x28});
        assertFalse(store.reload());
        assertTrue(store.diagnostic().contains("UTF-8"));
        assertSame(good, store.snapshot());

        TermuxConfig restarted = new TermuxConfig(home, DEFAULTS, LegacySettings::new, lastGood);
        assertFalse(restarted.reload());
        assertEquals(12, (int) restarted.snapshot().get(ConfigKeys.MARGIN_HORIZONTAL));
        assertFalse(restarted.set(ConfigKeys.SHOW_TAB_BAR, false));
        assertTrue(restarted.snapshot().get(ConfigKeys.SHOW_TAB_BAR));

        write(file, repeat('#', TermuxConfig.MAX_BYTES + 1));
        assertFalse(restarted.reload());
        assertTrue(restarted.diagnostic().contains("exceeds"));
    }

    @Test
    public void osc52ClipboardDefaultsToDisabledAndAcceptsOnlyExplicitConfirmation() throws IOException {
        Path home = temp.newFolder("home").toPath();
        TermuxConfig store = new TermuxConfig(home, DEFAULTS, LegacySettings::new);
        assertTrue(store.reload());
        assertEquals("disabled", store.snapshot().get(ConfigKeys.OSC52_CLIPBOARD));

        Path file = store.file().toPath();
        String configured = "version = 1\n[terminal]\nosc52-clipboard = \"confirm\" # Review each request\n";
        write(file, configured);
        assertTrue(store.diagnostic(), store.reload());
        assertEquals("confirm", store.snapshot().get(ConfigKeys.OSC52_CLIPBOARD));

        for (String invalid : List.of("true", "\"enabled\"")) {
            write(file, configured.replace("\"confirm\"", invalid));
            assertFalse(store.reload());
            assertEquals("confirm", store.snapshot().get(ConfigKeys.OSC52_CLIPBOARD));
        }

        write(file, configured);
        assertTrue(store.set(ConfigKeys.OSC52_CLIPBOARD, "disabled"));
        assertEquals(configured.replace("\"confirm\"", "\"disabled\""), read(file));
        assertEquals("disabled", store.snapshot().get(ConfigKeys.OSC52_CLIPBOARD));
    }

    @Test
    public void writesOnlyTheTargetValueAndPreservesUnrecognizedSettings() throws Exception {
        Path home = temp.newFolder("home").toPath();
        TermuxConfig store = new TermuxConfig(home, DEFAULTS, LegacySettings::new);
        assertTrue(store.reload());
        String source = "version = 1\r\n[interface] # heading\r\nkeep-screen-on = false  # 😀 note\r\n"
            + "third-party = [\"# not a comment\", 2]\r\n[future]\r\nname = \"copy me\"\r\n";
        write(store.file().toPath(), source);
        assertTrue(store.reload());
        assertTrue(store.diagnostic().contains("Unknown"));
        assertTrue(store.diagnostic(), store.set(ConfigKeys.KEEP_SCREEN_ON, true));
        assertEquals(source.replace("= false", "= true"), read(store.file().toPath()));
        assertTrue(store.diagnostic(), store.set(ConfigKeys.KEYBOARD_MARGIN, false));
        assertTrue(read(store.file().toPath()).contains("keyboard-insets = false\r\n"));
        assertFalse(store.snapshot().get(ConfigKeys.KEYBOARD_MARGIN));
    }

    @Test
    public void serializesSettingsChanges() throws Exception {
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), DEFAULTS, LegacySettings::new);
        assertTrue(store.reload());
        ExecutorService writers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = writers.submit(() -> store.set(ConfigKeys.MARGIN_HORIZONTAL, 17));
            Future<Boolean> second = writers.submit(() -> store.set(ConfigKeys.SHOW_TAB_BAR, false));
            assertTrue(first.get());
            assertTrue(second.get());
        } finally {
            writers.shutdownNow();
        }
        assertTrue(store.reload());
        assertEquals(17, (int) store.snapshot().get(ConfigKeys.MARGIN_HORIZONTAL));
        assertFalse(store.snapshot().get(ConfigKeys.SHOW_TAB_BAR));
    }

    @Test
    public void publishesQueuedOutcomesInOrderWithTheirOwnDiagnosticsAndSnapshots() throws Exception {
        Queue<Runnable> main = new ArrayDeque<>();
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), DEFAULTS, LegacySettings::new,
            null, Runnable::run, main::add);
        assertTrue(store.reload());
        TermuxConfig.Update initial = store.state();
        List<TermuxConfig.Update> outcomes = new ArrayList<>();
        List<TermuxConfig.Update> changes = new ArrayList<>();
        store.addObserver(() -> changes.add(store.state()));

        store.setAsync(ConfigKeys.FONT_SIZE, 18, 30, outcomes::add);
        write(store.file().toPath(), "version = 1\n[fonts]\nsize-px = 20\n");
        store.reloadAsync(outcomes::add);
        store.setAsync(ConfigKeys.FONT_SIZE, 20, 24, outcomes::add);
        assertSame(initial, store.state());

        main.remove().run();
        TermuxConfig.Update conflict = outcomes.get(0);
        assertFalse(conflict.succeeded());
        assertTrue(conflict.diagnostic(), conflict.diagnostic().contains("changed since"));
        assertSame(initial.snapshot(), conflict.snapshot());
        assertSame(conflict, store.state());
        assertTrue(changes.isEmpty());

        main.remove().run();
        TermuxConfig.Update reloaded = outcomes.get(1);
        assertTrue(reloaded.succeeded());
        assertNull(reloaded.diagnostic());
        assertEquals(20, (int) reloaded.snapshot().get(ConfigKeys.FONT_SIZE));
        assertEquals(1, reloaded.reloadGeneration());
        assertSame(reloaded, changes.get(0));
        assertSame(reloaded, store.state());

        main.remove().run();
        TermuxConfig.Update persisted = outcomes.get(2);
        assertTrue(persisted.succeeded());
        assertEquals(24, (int) persisted.snapshot().get(ConfigKeys.FONT_SIZE));
        assertEquals(1, persisted.reloadGeneration());
        assertSame(persisted, changes.get(1));
        assertSame(persisted, store.state());
    }

    @Test
    public void delayedCallbackCannotReplaceNewerState() throws Exception {
        Queue<Runnable> main = new ArrayDeque<>();
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), DEFAULTS, LegacySettings::new,
            null, Runnable::run, main::add);
        assertTrue(store.reload());
        List<TermuxConfig.Update> outcomes = new ArrayList<>();
        List<TermuxConfig.Update> changes = new ArrayList<>();
        store.addObserver(() -> changes.add(store.state()));

        store.setAsync(ConfigKeys.FONT_SIZE, 0, 20, outcomes::add);
        assertTrue(store.set(ConfigKeys.FONT_SIZE, 24));
        main.remove().run();

        assertEquals(20, (int) outcomes.get(0).snapshot().get(ConfigKeys.FONT_SIZE));
        assertFalse(store.isCurrent(outcomes.get(0)));
        assertEquals(24, (int) store.snapshot().get(ConfigKeys.FONT_SIZE));
        assertTrue(changes.isEmpty());
    }

    @Test
    public void oneBrokenObserverDoesNotPreventNotificationOfTheNext() throws IOException {
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), DEFAULTS, LegacySettings::new);
        assertTrue(store.reload());
        List<TermuxConfig.Update> states = new ArrayList<>();
        store.addObserver(() -> { throw new IllegalStateException("observer"); });
        store.addObserver(() -> states.add(store.state()));
        store.reloadAsync(update -> assertTrue(store.isCurrent(update)));
        assertEquals(List.of(store.state()), states);
    }

    @Test
    public void rejectsExternalChangesToTheEditedKeyAndKeepsOtherEdits() throws Exception {
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), DEFAULTS, LegacySettings::new);
        assertTrue(store.reload());
        Path path = store.file().toPath();
        String original = read(path);
        write(path, original + "[fonts]\nsize-px = 20\n");
        assertFalse(store.setIfCurrent(ConfigKeys.FONT_SIZE, 0, 26));
        assertEquals(0, (int) store.snapshot().get(ConfigKeys.FONT_SIZE));
        assertTrue(store.diagnostic().contains("changed since"));
        assertTrue(read(path).contains("size-px = 20"));

        assertTrue(store.setIfCurrent(ConfigKeys.KEEP_SCREEN_ON, false, true));
        assertEquals(20, (int) store.snapshot().get(ConfigKeys.FONT_SIZE));
        assertTrue(read(path).contains("size-px = 20"));
    }

    @Test
    public void rejectsShortcutConflictsAndKeepsDisabledBindings() throws Exception {
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), DEFAULTS, LegacySettings::new);
        assertTrue(store.reload());
        Path path = store.file().toPath();
        for (String bindings : new String[]{
            "create = \"CTRL+ALT+N\"\nrename = \"alt+ctrl+n\"",
            "create = \"shift+alt+ctrl+space\"",
            "move-left = \"shift+escape\"",
            "previous = \"RIGHT\""
        }) {
            write(path, "version = 1\n[shortcuts]\n" + bindings + "\n");
            assertFalse(store.reload());
            assertEquals("n", store.snapshot().get(ConfigKeys.SHORTCUT_CREATE));
            assertNotNull(store.diagnostic());
        }
        write(path, "version = 1\n[shortcuts]\ntoggle-control = \"\"\ncreate = \"\"\n");
        assertTrue(store.diagnostic(), store.reload());
        assertEquals("", store.snapshot().get(ConfigKeys.SHORTCUT_CREATE));
    }

    @Test
    public void compiledDefaultsWorkWithMissingOrInconsistentBundle() throws Exception {
        for (String bundled : new String[]{null, "version = 1\n[fonts]\nsize-px = 20\n"}) {
            Path home = Files.createTempDirectory(temp.getRoot().toPath(), "fallback");
            TermuxConfig store = new TermuxConfig(home, bundled, LegacySettings::new);
            assertTrue(store.diagnostic(), store.reload());
            assertEquals(0, (int) store.snapshot().get(ConfigKeys.FONT_SIZE));
            assertTrue(store.diagnostic().contains("compiled schema defaults"));
            assertTrue(store.set(ConfigKeys.FONT_SIZE, 24));
            assertEquals(24, (int) store.snapshot().get(ConfigKeys.FONT_SIZE));
        }
    }

    @Test
    public void bundledTemplateAgreesWithTheCompiledSchema() throws Exception {
        Path bundled = Path.of("src/main/assets/rustermux/default-config.toml");
        TermuxConfig store = new TermuxConfig(temp.newFolder("home").toPath(), read(bundled), LegacySettings::new);
        assertTrue(store.diagnostic(), store.reload());
        assertNull(store.diagnostic());
        assertEquals(read(bundled), read(store.file().toPath()));
    }

    @Test
    public void doesNotWriteThroughASymlinkedConfigurationDirectory() throws Exception {
        Path home = temp.newFolder("home").toPath();
        Path outside = temp.newFolder("outside").toPath();
        Files.createSymbolicLink(home.resolve(".config"), outside);
        TermuxConfig store = new TermuxConfig(home, DEFAULTS, LegacySettings::new);
        assertFalse(store.reload());
        assertFalse(Files.exists(outside.resolve("rustermux")));
        assertFalse(store.set(ConfigKeys.SHOW_TAB_BAR, false));
        assertTrue(store.snapshot().get(ConfigKeys.SHOW_TAB_BAR));
    }

    private static void write(Path file, String source) throws IOException {
        Files.write(file, source.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }
}
