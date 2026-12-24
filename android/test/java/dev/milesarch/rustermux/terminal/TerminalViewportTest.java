package dev.milesarch.rustermux.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

public class TerminalViewportTest {
    @Test
    public void snapshotsUseImmutableTextStylePaletteAndWideCellOffsets() {
        TerminalEmulator emulator = emulator(6, 3);
        append(emulator, "\033[31mA\033[0m界\u0301B");
        TerminalViewport frame = emulator.snapshotViewport("session", 1, 0, 1);
        TerminalViewport.Row row = frame.rows().get(0);
        assertEquals("session", frame.sessionId());
        assertEquals(1, frame.generation());
        assertEquals("A界\u0301B  ", row.text());
        assertEquals(0, row.textOffset(0));
        assertEquals(1, row.textOffset(1));
        assertEquals(1, row.textOffset(2));
        assertEquals(3, row.textOffset(3));
        assertEquals(6, row.textOffset(frame.columns()));
        assertEquals(1, TextStyle.decodeForeColor(row.styleAt(0)));
        long[] copy = row.styles();
        copy[0] = 0;
        assertEquals(1, TextStyle.decodeForeColor(row.styleAt(0)));
        assertThrows(UnsupportedOperationException.class, () -> frame.rows().clear());
        assertThrows(UnsupportedOperationException.class, () -> frame.palette().set(0, 0));

        append(emulator, "\rZ\033]10;#fedcba\007");
        TerminalViewport changed = emulator.snapshotViewport("session", 2, 0, 1);
        assertEquals("A界\u0301B  ", row.text());
        assertTrue(changed.rows().get(0).text().startsWith("Z"));
        assertNotEquals(frame.palette().get(TextStyle.COLOR_INDEX_FOREGROUND),
            changed.palette().get(TextStyle.COLOR_INDEX_FOREGROUND));
    }

    @Test
    public void clampsHistoryAndRowsBeforeAllocatingAndDoesNotMaterializeBlankRows() {
        TerminalEmulator emulator = emulator(6, 3);
        append(emulator, "one\r\ntwo\r\nthree\r\nfour\r\nfive");
        TerminalViewport history = emulator.snapshotViewport("session", 1, Integer.MIN_VALUE, Integer.MAX_VALUE);
        assertEquals(-2, history.topRow());
        assertEquals(2, history.historyRows());
        assertEquals(3, history.rows().size());
        assertEquals("one   ", history.rows().get(0).text());
        assertEquals("three ", history.rows().get(2).text());

        TerminalBuffer buffer = emulator.getScreen();
        int row = buffer.externalToInternalRow(1);
        buffer.mLines[row] = null;
        TerminalViewport blank = emulator.snapshotViewport("session", 2, 1, 1);
        assertEquals("      ", blank.rows().get(0).text());
        assertFalse(blank.rows().get(0).wrapped());
        assertEquals(TextStyle.NORMAL, blank.rows().get(0).styleAt(0));
        assertNull(buffer.mLines[row]);
        assertTrue(emulator.snapshotViewport("session", 3, Integer.MAX_VALUE, 1).rows().isEmpty());
        assertTrue(emulator.snapshotViewport("session", 4, 0, 0).rows().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> emulator.snapshotViewport("session", 5, 0, -1));
    }

    @Test
    public void capturesAlternateScreenAndCursorGeometryWithoutChangingMainHistory() {
        TerminalEmulator emulator = emulator(6, 3);
        append(emulator, "one\r\ntwo\r\nthree\r\nfour");
        TerminalViewport main = emulator.snapshotViewport("session", 1, -1, 3);
        assertFalse(main.alternateScreen());
        assertEquals(1, main.historyRows());

        append(emulator, "\033[?1049h\033[?25l\033[?5h");
        emulator.resize(8, 4, 9, 13);
        TerminalViewport alternate = emulator.snapshotViewport("session", 2, -1, 4);
        assertTrue(alternate.alternateScreen());
        assertTrue(alternate.reverseVideo());
        assertFalse(alternate.cursor().visible());
        assertEquals(8, alternate.columns());
        assertEquals(4, alternate.screenRows());
        assertEquals(9, alternate.cellWidthPixels());
        assertEquals(13, alternate.cellHeightPixels());
        assertEquals(0, alternate.historyRows());
        assertEquals("one   ", main.rows().get(0).text());
    }

    private static TerminalEmulator emulator(int columns, int rows) {
        return new TerminalEmulator(new TerminalTestCase.MockTerminalOutput(), columns, rows, 8, 12, 100, null);
    }

    private static void append(TerminalEmulator emulator, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);
    }
}
