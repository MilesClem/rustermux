package dev.milesarch.rustermux.process;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertThrows;

public class LaunchSpecTest {
    @Test
    public void keepsExecutableSeparateFromArgvZeroAndEncodesEachValue() {
        var spec = new LaunchSpec(LaunchSpec.Interaction.PTY, "/bin/sh", "-sh",
            List.of("", " '\\\";$\ud83d\ude00"), Map.of("VALUE", "a=b 雪"), "/tmp");
        var encoded = spec.encode();
        assertArrayEquals("/bin/sh".getBytes(StandardCharsets.UTF_8), encoded.executable());
        assertArrayEquals("-sh".getBytes(StandardCharsets.UTF_8), encoded.argv()[0]);
        assertArrayEquals(new byte[0], encoded.argv()[1]);
        assertArrayEquals(" '\\\";$\ud83d\ude00".getBytes(StandardCharsets.UTF_8), encoded.argv()[2]);
        assertArrayEquals("VALUE=a=b 雪".getBytes(StandardCharsets.UTF_8), encoded.envp()[0]);
    }

    @Test
    public void rejectsEmbeddedNulAndUnpairedSurrogates() {
        for (String argument : List.of("before\u0000after", "\ud83d")) {
            assertThrows(IllegalArgumentException.class, () -> new LaunchSpec(LaunchSpec.Interaction.PROCESS,
                "/bin/sh", "sh", List.of(argument), Map.of(), "/"));
        }
    }
}
