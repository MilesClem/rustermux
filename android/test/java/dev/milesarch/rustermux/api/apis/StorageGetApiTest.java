package dev.milesarch.rustermux.api.apis;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class StorageGetApiTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void savesBinaryDataWithoutChangingExistingFileMode() throws IOException {
        Path output = folder.newFile("existing").toPath();
        final byte[] data = {0, 1, -1, 10, 0};
        Set<PosixFilePermission> permissions = PosixFilePermissions.fromString("rw-r-----");
        Files.setPosixFilePermissions(output, permissions);

        StorageGetAPI.saveDocument(new ByteArrayInputStream(data), output);

        assertArrayEquals(data, Files.readAllBytes(output));
        assertEquals(permissions, Files.getPosixFilePermissions(output));
    }

    @Test
    public void failedProviderCopyKeepsExistingFileAndRemovesTemporaryData() throws IOException {
        Path output = folder.newFile("existing").toPath();
        byte[] original = "keep me".getBytes(StandardCharsets.UTF_8);
        Files.write(output, original);
        InputStream interrupted = new InputStream() {
            private boolean suppliedData;

            @Override
            public int read() throws IOException {
                if (suppliedData) throw new IOException("provider disconnected");
                suppliedData = true;
                return 1;
            }
        };

        assertThrows(IOException.class, () -> StorageGetAPI.saveDocument(interrupted, output));

        assertArrayEquals(original, Files.readAllBytes(output));
        try (Stream<Path> children = Files.list(output.getParent())) {
            assertEquals(1, children.count());
        }
    }

    @Test
    public void changedDestinationSymlinkIsRejected() throws IOException {
        Path target = folder.newFile("target").toPath();
        Path output = target.resolveSibling("output");
        Files.createSymbolicLink(output, target);

        assertThrows(IOException.class,
            () -> StorageGetAPI.saveDocument(new ByteArrayInputStream(new byte[]{1}), output));

        assertEquals(0, Files.size(target));
        assertEquals(target, Files.readSymbolicLink(output));
    }
}
