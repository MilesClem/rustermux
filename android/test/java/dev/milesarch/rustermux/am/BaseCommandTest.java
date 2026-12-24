package dev.milesarch.rustermux.am;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class BaseCommandTest {
    @Test
    public void helpSucceedsAndMalformedCommandFails() {
        var output = new ByteArrayOutputStream();
        var error = new ByteArrayOutputStream();
        var command = new BaseCommand(new PrintStream(output, false, StandardCharsets.UTF_8),
                new PrintStream(error, false, StandardCharsets.UTF_8)) {
            @Override
            public void onShowUsage(PrintStream out) {
                out.println("Usage: request value");
            }

            @Override
            public void onRun() {
                nextArgRequired();
                nextArgRequired();
            }
        };
        assertEquals(0, command.run(new String[0]));
        assertEquals("Usage: request value", output.toString(StandardCharsets.UTF_8).strip());
        assertEquals(0, error.size());
        assertEquals(1, command.run(new String[]{"request"}));
        assertTrue(error.toString(StandardCharsets.UTF_8).contains("Error:"));
        assertEquals(0, command.run(new String[]{"request", "value"}));
    }
}
