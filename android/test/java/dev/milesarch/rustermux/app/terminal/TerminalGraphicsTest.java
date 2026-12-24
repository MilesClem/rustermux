package dev.milesarch.rustermux.app.terminal;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;

import dev.milesarch.rustermux.terminal.TerminalEmulator;
import dev.milesarch.rustermux.terminal.TerminalOutput;
import dev.milesarch.rustermux.terminal.TerminalSession;
import dev.milesarch.rustermux.terminal.TerminalViewport;
import dev.milesarch.rustermux.terminal.TextStyle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalGraphicsTest {

    @Test
    public void sixelOccupiesBitmapCellsAndFollowingTextIsParsed() {
        TerminalEmulator terminal = new TerminalEmulator(new TestOutput(), 8, 4, 8, 12, 100, null);
        append(terminal, "\033Pq~\033");
        append(terminal, "\\X");

        long style = terminal.getScreen().allocateFullLineIfNecessary(
            terminal.getScreen().externalToInternalRow(0)).getStyle(0);
        assertTrue(TextStyle.isTerminalBitmap(style));
        Bitmap bitmap = terminal.getScreen().getSixelBitmap(style);
        assertNotNull(bitmap);
        assertEquals(8, bitmap.getWidth());
        assertEquals(12, bitmap.getHeight());
        assertEquals(new Rect(0, 0, 8, 12), terminal.getScreen().getSixelRect(style));
        TerminalSession session = new TerminalSession(100, null);
        ReflectionHelpers.setField(session, "mEmulator", terminal);
        TerminalViewport viewport = session.snapshotViewport(0, 1);
        assertEquals(session.mHandle, viewport.sessionId());
        assertEquals(style, viewport.rows().get(0).styleAt(0));
        assertEquals(List.of(new TerminalViewport.SixelImage(TextStyle.getTerminalBitmapNum(style), 8, 12, 8, 12)),
            viewport.images());
        assertEquals(viewport.generation() + 1, session.snapshotViewport(0, 0).generation());
        assertEquals("X", terminal.getSelectedText(0, 1, 0, 1));
    }

    @Test
    public void rasterAndRgbRepeatKeepPixelsAcrossFragments() {
        TerminalEmulator terminal = new TerminalEmulator(new TestOutput(), 8, 4, 8, 12, 100, null);
        append(terminal, "\033]10;#00ff00\007");
        append(terminal, "A\033P0;1;0q\"1;1;3;");
        append(terminal, "6#2;2;100;0;0!");
        append(terminal, "3~\033");
        append(terminal, "\\B");
        assertEquals("A", terminal.getSelectedText(0, 0, 0, 0));

        long style = terminal.getScreen().allocateFullLineIfNecessary(
            terminal.getScreen().externalToInternalRow(0)).getStyle(1);
        Bitmap bitmap = terminal.getScreen().getSixelBitmap(style);
        assertNotNull(bitmap);
        assertEquals(Color.RED, bitmap.getPixel(0, 0));
        assertEquals(Color.RED, bitmap.getPixel(2, 5));
        assertEquals(Color.TRANSPARENT, bitmap.getPixel(3, 0));

        terminal.getScreen().clearTranscript();
        assertEquals(bitmap, terminal.getScreen().getSixelBitmap(style));
        assertEquals("B", terminal.getSelectedText(1, 1, 1, 1));
    }

    @Test
    public void activeDecodersShareAProcessBudgetAndReleaseItOnCancellation() {
        TerminalEmulator first = new TerminalEmulator(new TestOutput(), 8, 4, 8, 12, 100, null);
        TerminalEmulator second = new TerminalEmulator(new TestOutput(), 8, 4, 8, 12, 100, null);
        append(first, "\033Pq~\033\\");
        long firstStyle = first.getScreen().allocateFullLineIfNecessary(
            first.getScreen().externalToInternalRow(0)).getStyle(0);
        Bitmap visible = first.getScreen().getSixelBitmap(firstStyle);
        assertNotNull(visible);

        String growingImage = "\033Pq\"1;1;1800;1800#1~";
        append(first, growingImage);
        // A second decode would hold almost 25 MiB while the first is alive.
        append(second, growingImage + "\033\\X");
        assertEquals("X", second.getSelectedText(0, 0, 0, 0));
        assertEquals(visible, first.getScreen().getSixelBitmap(firstStyle));

        append(first, "\030");
        append(second, "\r" + growingImage + "\033\\Y");
        long secondStyle = second.getScreen().allocateFullLineIfNecessary(
            second.getScreen().externalToInternalRow(0)).getStyle(0);
        assertNotNull(second.getScreen().getSixelBitmap(secondStyle));
        assertEquals("Y", second.getSelectedText(0, 1, 0, 1));
    }

    @Test
    public void osc52AcceptsUtf8AcrossFragmentsPastDefaultOscLimit() {
        TestOutput output = new TestOutput();
        TerminalEmulator terminal = new TerminalEmulator(output, 8, 4, 8, 12, 100, null);
        char[] chars = new char[18 * 1024];
        Arrays.fill(chars, 'a');
        String clipboardText = "café" + new String(chars);
        String encoded = Base64.getEncoder().encodeToString(clipboardText.getBytes(StandardCharsets.UTF_8));
        append(terminal, "\033]5");
        append(terminal, "2;c;" + encoded.substring(0, 10_000));
        append(terminal, encoded.substring(10_000) + "\033");
        append(terminal, "\\");

        assertEquals(clipboardText, output.osc52Text);
    }

    private static void append(TerminalEmulator terminal, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        terminal.append(bytes, bytes.length);
    }

    private static final class TestOutput extends TerminalOutput {
        String osc52Text;

        @Override public boolean acceptsOsc52ClipboardRequest() {
            return true;
        }

        @Override public void onOsc52ClipboardRequest(String text) {
            osc52Text = text;
        }

        @Override public void onCopyTextToClipboard(String text) {}

        @Override public void write(byte[] data, int offset, int count) {}
        @Override public void titleChanged(String oldTitle, String newTitle) {}
        @Override public void onPasteTextFromClipboard() {}
        @Override public void onBell() {}
        @Override public void onColorsChanged() {}
    }
}
