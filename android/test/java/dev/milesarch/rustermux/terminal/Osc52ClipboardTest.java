package dev.milesarch.rustermux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class Osc52ClipboardTest {
    private static final String PREFIX = "\033]52;c;";
    private static final String BEL = "\007";
    private static final String ST = "\033\\";

    @Test
    public void discardsDisabledRequestsAndRecoversAtBothTerminators() {
        Output output = new Output();
        TerminalEmulator terminal = emulator(output);
        append(terminal, PREFIX + "eA==" + BEL);
        append(terminal, PREFIX + "eQ==" + ST + "after");

        assertTrue(output.requests.isEmpty());
        assertTrue(output.clipboardPuts.isEmpty());
        assertEquals("", output.getOutputAndClear());
        assertEquals("after", terminal.getSelectedText(0, 0, 4, 0));
    }

    @Test
    public void deliversStrictUtf8AsAnOscEffectAcrossByteAndTerminatorBoundaries() {
        Output output = new Output();
        output.allowed = true;
        TerminalEmulator terminal = emulator(output);
        String text = "caf\u00e9 \ud83d\udc22\n";
        String encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        byte[] bytes = (PREFIX + encoded + ST).getBytes(StandardCharsets.UTF_8);
        for (byte b : bytes) terminal.append(new byte[]{b}, 1);

        append(terminal, "\033]52;;YQ" + BEL);
        append(terminal, PREFIX + BEL);
        assertEquals(List.of(text, "a", ""), output.requests);
        assertTrue(output.clipboardPuts.isEmpty());
    }

    @Test
    public void rejectsQueriesInvalidSelectorsAndMalformedDataWithoutWritingAReply() {
        Output output = new Output();
        output.allowed = true;
        TerminalEmulator terminal = emulator(output);
        for (String body : List.of("c;?", ";?", "p;YQ==", "cc;YQ==", "YQ==", "c;Y",
            "c;YQ=", "c;YQ===", "c;YQ==A", "c;YR==", "c;YWJ=", "c;Y Q==", "c;Y\u0080Q==",
            "c;Y\u0000Q==", "c;Y\tQ==", "c;/w==", "c;wK8=")) {
            append(terminal, "\033]52;" + body + ST);
        }
        append(terminal, "ok");

        assertTrue(output.requests.isEmpty());
        assertTrue(output.clipboardPuts.isEmpty());
        assertEquals("", output.getOutputAndClear());
        assertEquals("ok", terminal.getSelectedText(0, 0, 1, 0));
    }

    @Test
    public void checksPolicyAtTerminationAndDropsCancelledOrUnfinishedSequences() {
        Output output = new Output();
        output.allowed = true;
        TerminalEmulator terminal = emulator(output);
        append(terminal, PREFIX + "YQ==");
        output.allowed = false;
        append(terminal, BEL);
        output.allowed = true;

        append(terminal, PREFIX + "YQ==\030");
        append(terminal, PREFIX + "YQ==\032");
        append(terminal, PREFIX + "YQ==\033]2;recovered" + BEL);
        append(terminal, PREFIX + "YQ==");
        terminal.finishInput();
        terminal.reset();

        assertTrue(output.requests.isEmpty());
        assertEquals("recovered", terminal.getTitle());
    }

    @Test
    public void acceptsTheExactCapAndRejectsAnOversizedBodyWithoutWritingPartialText() {
        Output output = new Output();
        output.allowed = true;
        TerminalEmulator terminal = emulator(output);
        String text = "a".repeat(Osc52ClipboardRequest.MAX_DECODED_BYTES);
        String encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        assertEquals(Osc52ClipboardRequest.MAX_ENCODED_BYTES, encoded.length());
        append(terminal, PREFIX + encoded + "YQ==" + BEL + "ok");
        assertTrue(output.requests.isEmpty());
        assertEquals("ok", terminal.getSelectedText(0, 0, 1, 0));

        append(terminal, PREFIX + encoded + ST);
        assertEquals(List.of(text), output.requests);
    }

    private static TerminalEmulator emulator(Output output) {
        return new TerminalEmulator(output, 16, 4, 8, 12, 100, null);
    }

    private static void append(TerminalEmulator terminal, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        terminal.append(bytes, bytes.length);
    }

    private static final class Output extends TerminalTestCase.MockTerminalOutput {
        boolean allowed;
        final List<String> requests = new ArrayList<>();

        @Override
        public boolean acceptsOsc52ClipboardRequest() {
            return allowed;
        }

        @Override
        public void onOsc52ClipboardRequest(String text) {
            requests.add(text);
        }
    }
}
