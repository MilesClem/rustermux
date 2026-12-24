package dev.milesarch.rustermux.app.api;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TermuxApiCommandsTest {

    private static final String DIGEST = "ba7816bf8f01cfea414140de5dae2223"
        + "b00361a396177a9cb410ff61f20015ad";

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void onlyRemovesByteIdenticalKnownAppWrappers() throws Exception {
        Path root = temporary.newFolder("app-commands").toPath();
        Path bin = Files.createDirectory(root.resolve("bin"));
        Path libexec = Files.createDirectory(root.resolve("libexec"));
        Path prefixBin = temporary.newFolder("apt-bin").toPath();
        Path aptOwned = writeText(prefixBin.resolve("termux-camera-info"), "abc");
        Path old = writeText(bin.resolve("termux-camera-info"), "abc");
        Path modified = writeText(bin.resolve("termux-usb"), "user version");
        Path unrelated = writeText(bin.resolve("termux-local"), "abc");
        Path callback = writeText(libexec.resolve("termux-callback"), "abc");
        Path link = Files.createSymbolicLink(bin.resolve("termux-camera-photo"), aptOwned);

        String fingerprints = "# prior installation\n"
            + "bin/termux-camera-info " + DIGEST + "\n"
            + "bin/termux-camera-photo " + DIGEST + "\n"
            + "bin/termux-usb " + DIGEST + "\n"
            + "libexec/termux-callback " + DIGEST + "\n";

        TermuxApiCommands.removeRetiredWrappers(root, records(fingerprints));
        TermuxApiCommands.removeRetiredWrappers(root, records(fingerprints));

        assertFalse(Files.exists(old));
        assertFalse(Files.exists(callback));
        assertTrue(Files.isSymbolicLink(link));
        assertEquals("abc", readText(aptOwned));
        assertEquals("abc", readText(unrelated));
        assertEquals("user version", readText(modified));
    }

    @Test
    public void doesNotFollowReplacedCommandsDirectory() throws Exception {
        Path root = temporary.newFolder("app-commands").toPath();
        Path outside = temporary.newFolder("outside").toPath();
        Files.createSymbolicLink(root.resolve("bin"), outside);
        Path preserved = writeText(outside.resolve("termux-camera-info"), "abc");

        TermuxApiCommands.removeRetiredWrappers(root, records("bin/termux-camera-info " + DIGEST));

        assertEquals("abc", readText(preserved));
    }

    private static Path writeText(Path path, String value) throws IOException {
        return Files.write(path, value.getBytes(StandardCharsets.US_ASCII));
    }

    private static String readText(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.US_ASCII);
    }

    private static ByteArrayInputStream records(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.US_ASCII));
    }
}
