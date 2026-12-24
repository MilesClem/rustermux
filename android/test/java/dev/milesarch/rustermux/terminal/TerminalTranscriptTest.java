package dev.milesarch.rustermux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Characterizes transcript and effect ordering for the Java/Rust comparison. */
public final class TerminalTranscriptTest extends TerminalTestCase {
    public void testInteractiveTranscriptAcrossPtyChunkBoundaries() {
        for (int chunkSize : new int[]{Integer.MAX_VALUE, 1, 5}) {
            OrderedTerminalOutput output = new OrderedTerminalOutput();
            mOutput = output;
            withTerminalSized(12, 3);
            Random random = new Random(52);

            feed("\033]2;工作\033\\boot\r\n\033[31mwork\033[0m 界e\u0301\r\nready\r\n",
                chunkSize, random);
            assertLinesAre("work 界e\u0301    ", "ready       ", "            ");
            assertHistoryStartsWith("boot        ");
            assertForegroundColorAt(0, 0, 1);
            assertCursorAt(2, 0);
            assertEquals("工作", mTerminal.getTitle());

            feed("\033[?1049h\033[Heditor\033[6n\007", chunkSize, random);
            assertTrue(mTerminal.isAlternateBufferActive());
            assertLinesAre("editor      ", "            ", "            ");
            assertEquals(0, mTerminal.getScreen().getActiveTranscriptRows());
            assertEquals(List.of("title:工作", "reply:\033[1;7R", "bell"), output.events);

            feed("\033[?1049l\033[?2004h", chunkSize, random);
            assertFalse(mTerminal.isAlternateBufferActive());
            assertLinesAre("work 界e\u0301    ", "ready       ", "            ");
            assertHistoryStartsWith("boot        ");
            assertCursorAt(2, 0);
            mTerminal.paste("a\r\nb");
            assertEquals("\033[1;7R\033[200~a\rb\033[201~", output.getOutputAndClear());
            assertInvariants();
        }
    }

    public void testEndOfStreamFinalizesTextAndDiscardsPartialControl() {
        withTerminalSized(12, 3);
        enterString("text");
        mTerminal.append(new byte[]{(byte) 0xe2, (byte) 0x82}, 2);
        mTerminal.finishInput();
        assertLinesAre("text\ufffd       ", "            ", "            ");

        enterString("\033]2;unfinished");
        mTerminal.finishInput();
        enterString("\r\n[exit 7]");
        assertNull(mTerminal.getTitle());
        assertTrue(mOutput.titleChanges.isEmpty());
        assertLinesAre("text\ufffd       ", "[exit 7]    ", "            ");
    }

    private void feed(String text, int maxChunkSize, Random random) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int offset = 0;
        while (offset < bytes.length) {
            int limit = Math.min(maxChunkSize, bytes.length - offset);
            int count = maxChunkSize == Integer.MAX_VALUE ? limit : random.nextInt(limit) + 1;
            mTerminal.append(Arrays.copyOfRange(bytes, offset, offset + count), count);
            offset += count;
        }
    }

    private static final class OrderedTerminalOutput extends MockTerminalOutput {
        final List<String> events = new ArrayList<>();

        @Override
        public void titleChanged(String previousTitle, String title) {
            super.titleChanged(previousTitle, title);
            events.add("title:" + title);
        }

        @Override
        public void write(byte[] data, int offset, int count) {
            super.write(data, offset, count);
            events.add("reply:" + new String(data, offset, count, StandardCharsets.UTF_8));
        }

        @Override
        public void onBell() {
            super.onBell();
            events.add("bell");
        }
    }
}
