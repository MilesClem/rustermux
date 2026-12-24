package dev.milesarch.rustermux.app.api.file;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ReceivedFileTest {
    private static final ReceivedFile.CopyControl CONTINUE = new ReceivedFile.CopyControl() {
        @Override public void checkCancellation() {}
        @Override public void reportProgress(long bytes) {}
        @Override public void beginPublication() {}
    };

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void acceptsOneBoundedBasename() {
        assertTrue(ReceivedFile.isBasename("雪 and 'quotes'.txt"));
        for (String name : List.of("", " ", ".", "..", "nested/file.txt", "a\\b", "a\u0000b", "é".repeat(128)))
            assertFalse(name, ReceivedFile.isBasename(name));
    }

    @Test
    public void publishesEmptyAndCompleteFiles() throws IOException {
        Path downloads = temporary.newFolder().toPath();
        importBytes(downloads, "empty.txt", new byte[0], 5);
        importBytes(downloads, "data.txt", new byte[]{1, 2, 3}, 3);
        assertArrayEquals(new byte[0], Files.readAllBytes(downloads.resolve("empty.txt")));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(downloads.resolve("data.txt")));
        assertEquals(List.of("data.txt", "empty.txt"), entries(downloads));
    }

    @Test
    public void refusesCollisionAndSymlinkWithoutTouchingEitherDestination() throws IOException {
        Path downloads = temporary.newFolder().toPath();
        Path existing = Files.write(downloads.resolve("existing"), "original".getBytes(StandardCharsets.UTF_8));
        Path outside = temporary.newFile().toPath();
        Files.write(outside, "outside".getBytes(StandardCharsets.UTF_8));
        Path symlink = Files.createSymbolicLink(downloads.resolve("linked"), outside);

        assertThrows(FileAlreadyExistsException.class, () -> importBytes(downloads, "existing", new byte[]{1}, 5));
        assertThrows(FileAlreadyExistsException.class, () -> importBytes(downloads, "linked", new byte[]{1}, 5));
        assertEquals("original", new String(Files.readAllBytes(existing), StandardCharsets.UTF_8));
        assertEquals("outside", new String(Files.readAllBytes(outside), StandardCharsets.UTF_8));
        assertTrue(Files.isSymbolicLink(symlink));
        assertEquals(List.of("existing", "linked"), entries(downloads));
    }

    @Test
    public void cleansStagingWhenTheByteLimitOrProviderFails() throws IOException {
        Path downloads = temporary.newFolder().toPath();
        assertThrows(ReceivedFile.FileTooLargeException.class, () -> importBytes(downloads, "big", new byte[]{1, 2, 3}, 2));

        InputStream interrupted = new InputStream() {
            @Override public int read() throws IOException {
                throw new IOException("Provider interrupted the read");
            }
        };
        assertThrows(IOException.class, () ->
            ReceivedFile.copyAndPublish(downloads, "partial", interrupted, 10, CONTINUE, () -> {}));
        assertEquals(List.of(), entries(downloads));
    }

    @Test
    public void cancellationAtPublicationDoesNotLeaveAnAttachmentOrStage() throws IOException {
        Path downloads = temporary.newFolder().toPath();
        ReceivedFile.CopyControl canceled = new ReceivedFile.CopyControl() {
            @Override public void checkCancellation() {}
            @Override public void reportProgress(long bytes) {}
            @Override public void beginPublication() throws IOException {
                assertFalse(Files.exists(downloads.resolve("canceled")));
                throw new IOException("Canceled after copying");
            }
        };

        assertThrows(IOException.class, () -> ReceivedFile.copyAndPublish(downloads, "canceled",
            new ByteArrayInputStream(new byte[]{1}), 10, canceled, () -> {}));
        assertEquals(List.of(), entries(downloads));
    }

    @Test
    public void validatesDirectoryBeforePublishing() throws IOException {
        Path downloads = temporary.newFolder().toPath();

        assertThrows(IOException.class, () -> ReceivedFile.copyAndPublish(downloads, "changed",
            new ByteArrayInputStream(new byte[]{1}), 10, CONTINUE, () -> { throw new IOException("Directory changed"); }));
        assertEquals(List.of(), entries(downloads));
    }

    private static void importBytes(Path downloads, String name, byte[] data, long limit) throws IOException {
        ReceivedFile.copyAndPublish(downloads, name, new ByteArrayInputStream(data), limit, CONTINUE, () -> {});
    }

    private static List<String> entries(Path downloads) throws IOException {
        try (var paths = Files.list(downloads)) {
            return paths.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }
}
