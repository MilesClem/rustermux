package dev.milesarch.rustermux.terminal;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/** An OSC 52 write request for the Android clipboard. */
final class Osc52ClipboardRequest {
    static final int MAX_ENCODED_BYTES = 100 * 1024;
    static final int MAX_DECODED_BYTES = 75 * 1024;

    private byte[] encoded;
    private int length;
    private int padding;
    private int lastSymbol;
    private boolean clipboardSelected;
    private boolean payloadStarted;

    boolean append(int value) {
        if (!payloadStarted) {
            // Android exposes one clipboard. Accept the default and the explicit clipboard selector.
            if (value == ';') {
                payloadStarted = true;
                return true;
            }
            if (value != 'c' || clipboardSelected) return false;
            clipboardSelected = true;
            return true;
        }

        if (length == MAX_ENCODED_BYTES) return false;
        if (value == '=') {
            if (padding == 2) return false;
            padding++;
        } else {
            int symbol = base64Value(value);
            // Queries and all nonalphabet characters are discarded without a response.
            if (symbol < 0 || padding != 0) return false;
            lastSymbol = symbol;
        }

        if (encoded == null) {
            encoded = new byte[128];
        } else if (length == encoded.length) {
            encoded = Arrays.copyOf(encoded, Math.min(MAX_ENCODED_BYTES, encoded.length * 2));
        }
        encoded[length++] = (byte) value;
        return true;
    }

    String decode() {
        if (!payloadStarted) return null;
        int symbols = length - padding;
        int remainder = symbols % 4;
        if (remainder == 1 || (padding != 0 && (remainder < 2 || padding != 4 - remainder)) ||
            (remainder == 2 && (lastSymbol & 15) != 0) || (remainder == 3 && (lastSymbol & 3) != 0)) {
            return null;
        }

        int decodedBytes = (symbols / 4) * 3 + (remainder == 0 ? 0 : remainder - 1);
        if (decodedBytes > MAX_DECODED_BYTES) return null;
        if (decodedBytes == 0) return "";
        try {
            ByteBuffer bytes = Base64.getDecoder().decode(ByteBuffer.wrap(encoded, 0, length));
            return StandardCharsets.UTF_8.newDecoder().decode(bytes).toString();
        } catch (IllegalArgumentException | CharacterCodingException malformed) {
            return null;
        }
    }

    private static int base64Value(int value) {
        if (value >= 'A' && value <= 'Z') return value - 'A';
        if (value >= 'a' && value <= 'z') return value - 'a' + 26;
        if (value >= '0' && value <= '9') return value - '0' + 52;
        if (value == '+') return 62;
        return value == '/' ? 63 : -1;
    }
}
