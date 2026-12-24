package dev.milesarch.rustermux.shared.diagnostics;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DiagnosticTextTest {
    @Test
    public void redactsCredentialsAndControlCharacters() {
        String cleaned = DiagnosticText.sanitize(
            "Authorization: Bearer header-value\r\n"
                + "export GITHUB_TOKEN=github-value\n"
                + "password: 'a password with spaces'\n"
                + "https://name:user-info-value@example.org\n"
                + "-----BEGIN OPENSSH PRIVATE KEY-----\nprivate-data\n"
                + "-----END OPENSSH PRIVATE KEY-----\n"
                + "failure\u001b[31m\u0007");
        assertTrue(cleaned.contains("Authorization: [redacted]\n"));
        assertTrue(cleaned.contains("GITHUB_TOKEN=[redacted]"));
        assertTrue(cleaned.contains("password: [redacted]"));
        assertTrue(cleaned.contains("https://[redacted]@example.org"));
        assertTrue(cleaned.contains("[private key omitted]"));
        assertFalse(cleaned.contains("header-value"));
        assertFalse(cleaned.contains("a password with spaces"));
        assertFalse(cleaned.contains("private-data"));
        assertFalse(cleaned.contains("\u001b"));
        assertFalse(cleaned.contains("\u0007"));
    }

    @Test
    public void diagnosticTextIsBoundedAndPreservesTheCause() {
        String longMessage = "x".repeat(40_000);
        IOException failure = new IOException(longMessage, new IllegalArgumentException("cause"));
        assertTrue(DiagnosticText.sanitize(longMessage).length() <= DiagnosticText.MAX_CHARS);
        assertTrue(DiagnosticText.describe(failure).length() <= DiagnosticText.MAX_CHARS);

        String shortDescription = DiagnosticText.describe(
            new IOException("filesystem operation failed", new IllegalArgumentException("cause")));
        assertTrue(shortDescription.contains("Caused by java.lang.IllegalArgumentException: cause"));
    }

    @Test
    public void automaticCrashRecordOmitsArbitraryExceptionMessages() {
        IllegalStateException failure = new IllegalStateException("arbitrary sensitive data");
        String record = DiagnosticText.crashRecord(Thread.currentThread(), failure);
        assertTrue(record.contains("java.lang.IllegalStateException"));
        assertTrue(record.contains("DiagnosticTextTest"));
        assertFalse(record.contains("arbitrary sensitive data"));
    }
}
