package dev.milesarch.rustermux.shared.termux.settings.config;

import java.util.Objects;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Byte-oriented JNI boundary for the Rust configuration engine. */
final class NativeConfig {
    private static final int VERSION = 1;
    private static final int MAX_PACKET_BYTES = 1024 * 1024;
    private static final int MAX_NESTING = 32;
    private static final int LOAD = 1;
    private static final int INITIALIZE = 2;
    private static final int SET = 3;
    private static final int CHECKPOINT = 4;
    private static final int RECOVER = 5;
    private static final int VALIDATE_SETTING = 6;
    private static final int DEFAULTS = 7;
    private static final boolean LIBRARY_LOADED = loadLibrary();

    private NativeConfig() {}

    private static boolean loadLibrary() {
        try {
            String testLibrary = System.getProperty("rustermux.config.library");
            if (testLibrary == null) {
                System.loadLibrary("rustermux");
            } else {
                loadHostLibrary(testLibrary);
            }
            return true;
        } catch (IOException | LinkageError | SecurityException unavailable) {
            return false;
        }
    }

    private static void loadHostLibrary(String path) throws IOException {
        try {
            System.load(path);
        } catch (UnsatisfiedLinkError duplicate) {
            // Each Robolectric sandbox has its own class loader. The JVM cannot load the
            // same library pathname in different loaders, even when the binary is identical.
            if (duplicate.getMessage() == null || !duplicate.getMessage().contains("another classloader")) {
                throw duplicate;
            }
            Path copy = Files.createTempFile("rustermux-host-", ".jni");
            try {
                Files.copy(Path.of(path), copy, StandardCopyOption.REPLACE_EXISTING);
                System.load(copy.toString());
            } finally {
                try {
                    Files.deleteIfExists(copy);
                } catch (IOException lockedLibrary) {
                    copy.toFile().deleteOnExit();
                }
            }
        }
    }

    static final class Stored {
        private final Map<ConfigKeys.Key<?>, Object> values;
        private final String warning;
        private final String source;
        private final boolean created;

        Stored(Map<ConfigKeys.Key<?>, Object> values, String warning, String source, boolean created) {
            this.values = values;
            this.warning = warning;
            this.source = source;
            this.created = created;
        }

        Map<ConfigKeys.Key<?>, Object> values() { return values; }

        String warning() { return warning; }

        String source() { return source; }

        boolean created() { return created; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Stored that)) return false;
            return Objects.equals(values, that.values) && Objects.equals(warning, that.warning) && Objects.equals(source, that.source) && Objects.equals(created, that.created);
        }

        @Override public int hashCode() { return Objects.hash(values, warning, source, created); }

        @Override public String toString() {
            return "Stored[" + "values=" + values + ", " + "warning=" + warning + ", " + "source=" + source + ", " + "created=" + created + "]";
        }
    }

    static Stored load(Path home) throws IOException {
        return stored(call(LOAD, Map.of("home", home.toString())));
    }

    static Stored initialize(Path home, String bundle, Map<ConfigKeys.Key<?>, Object> legacy) throws IOException {
        Map<String, Object> migrations = new LinkedHashMap<>();
        legacy.forEach((key, value) -> migrations.put(key.path, value));
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("home", home.toString());
        arguments.put("bundle", bundle);
        arguments.put("legacy", migrations);
        return stored(call(INITIALIZE, arguments));
    }

    static Stored set(Path home, ConfigKeys.Key<?> key, Object expected, Object value) throws IOException {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("home", home.toString());
        arguments.put("key", key.path);
        arguments.put("expected", expected);
        arguments.put("value", value);
        return stored(call(SET, arguments));
    }

    static void checkpoint(Path home, Path checkpoint, String source) throws IOException {
        call(CHECKPOINT, Map.of("home", home.toString(), "checkpoint", checkpoint.toString(), "source", source));
    }

    static Stored recover(Path home, Path checkpoint) throws IOException {
        return stored(call(RECOVER, Map.of("home", home.toString(), "checkpoint", checkpoint.toString())));
    }

    static Object validateSetting(ConfigKeys.Key<?> key, Object value) throws IOException {
        if (value == null) throw new IOException("An empty setting value is invalid.");
        return key.project(call(VALIDATE_SETTING, Map.of("key", key.path, "value", value)).get("value"));
    }

    static Map<ConfigKeys.Key<?>, Object> defaults() throws IOException {
        return ConfigKeys.project(call(DEFAULTS, Map.of()).get("values"));
    }

    private static Stored stored(Map<String, Object> response) throws IOException {
        return new Stored(ConfigKeys.project(response.get("values")),
            optionalString(response, "warning"), requiredString(response, "source"),
            Boolean.TRUE.equals(response.get("created")));
    }

    private static String optionalString(Map<String, Object> response, String field) throws IOException {
        Object value = response.get(field);
        if (value == null) return null;
        if (value instanceof String string) return string;
        throw new IOException("Invalid native configuration response.");
    }

    private static String requiredString(Map<String, Object> response, String field) throws IOException {
        String value = optionalString(response, field);
        if (value == null) throw new IOException("Invalid native configuration response.");
        return value;
    }

    private static Map<String, Object> call(int operation, Map<String, ?> arguments) throws IOException {
        if (!LIBRARY_LOADED) throw new IOException("Native configuration library is unavailable.");
        try {
            return decode(invoke(encode(operation, arguments)));
        } catch (LinkageError unavailable) {
            throw new IOException("Native configuration entry point is unavailable.", unavailable);
        }
    }

    private static byte[] encode(int operation, Map<String, ?> arguments) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(VERSION);
            output.writeByte(operation);
            writeValue(output, arguments, 0);
        }
        return bytes.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> decode(byte[] packet) throws IOException {
        if (packet == null || packet.length > MAX_PACKET_BYTES) {
            throw new IOException("Native configuration response size is invalid.");
        }
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(packet))) {
            if (input.readInt() != VERSION) throw new IOException("Native configuration protocol version is unsupported.");
            int status = input.readUnsignedByte();
            Object raw = readValue(input, 0);
            if (!(raw instanceof Map<?, ?>) || input.available() != 0) {
                throw new IOException("Invalid native configuration response.");
            }
            Map<String, Object> response = (Map<String, Object>) raw;
            if (status == 0) return response;
            if (status == 2) throw new NoSuchFileException(optionalString(response, "message"));
            if (status == 1) throw new IOException(requiredString(response, "message"));
            throw new IOException("Native configuration status is unsupported.");
        }
    }

    private static void writeValue(DataOutputStream output, Object value, int depth) throws IOException {
        if (depth > MAX_NESTING) throw new IOException("Configuration value is nested too deeply.");
        reserve(output, 1);
        if (value == null) {
            output.writeByte(0);
        } else if (value instanceof Boolean bool) {
            output.writeByte(bool ? 2 : 1);
        } else if (value instanceof Integer number) {
            writeInteger(output, number.longValue());
        } else if (value instanceof Long number) {
            writeInteger(output, number);
        } else if (value instanceof Double number) {
            reserve(output, 1 + Double.BYTES);
            output.writeByte(4);
            output.writeDouble(number);
        } else if (value instanceof String text) {
            output.writeByte(5);
            writeString(output, text);
        } else if (value instanceof List<?> list) {
            reserve(output, 1 + Integer.BYTES);
            output.writeByte(6);
            output.writeInt(list.size());
            for (Object element : list) writeValue(output, element, depth + 1);
        } else if (value instanceof Map<?, ?> map) {
            reserve(output, 1 + Integer.BYTES);
            output.writeByte(7);
            output.writeInt(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw new IOException("Invalid configuration field name.");
                writeString(output, key);
                writeValue(output, entry.getValue(), depth + 1);
            }
        } else {
            throw new IOException("Invalid configuration value type.");
        }
    }

    private static void writeInteger(DataOutputStream output, long value) throws IOException {
        reserve(output, 1 + Long.BYTES);
        output.writeByte(3);
        output.writeLong(value);
    }

    private static void writeString(DataOutputStream output, String text) throws IOException {
        reserve(output, Integer.BYTES + (long) text.length());
        ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
        reserve(output, Integer.BYTES + (long) encoded.remaining());
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static void reserve(DataOutputStream output, long size) throws IOException {
        if (size > MAX_PACKET_BYTES - output.size()) throw new IOException("Configuration request exceeds the protocol limit.");
    }

    private static Object readValue(DataInputStream input, int depth) throws IOException {
        if (depth > MAX_NESTING) throw new IOException("Native configuration response is nested too deeply.");
        return switch (input.readUnsignedByte()) {
            case 0 -> null;
            case 1 -> Boolean.FALSE;
            case 2 -> Boolean.TRUE;
            case 3 -> input.readLong();
            case 4 -> input.readDouble();
            case 5 -> readString(input);
            case 6 -> {
                int size = readCount(input, 1);
                List<Object> list = new ArrayList<>(Math.min(size, 1024));
                for (int i = 0; i < size; i++) list.add(readValue(input, depth + 1));
                yield Collections.unmodifiableList(list);
            }
            case 7 -> {
                int size = readCount(input, Integer.BYTES + 1);
                Map<String, Object> map = new LinkedHashMap<>();
                for (int i = 0; i < size; i++) {
                    String key = readString(input);
                    if (map.containsKey(key)) throw new IOException("Duplicate native configuration response field.");
                    map.put(key, readValue(input, depth + 1));
                }
                yield Collections.unmodifiableMap(map);
            }
            default -> throw new IOException("Native configuration value type is unsupported.");
        };
    }

    private static int readCount(DataInputStream input, int minimumBytes) throws IOException {
        int count = input.readInt();
        if (count < 0 || count > input.available() / minimumBytes) {
            throw new IOException("Invalid native configuration field size.");
        }
        return count;
    }

    private static String readString(DataInputStream input) throws IOException {
        byte[] bytes = new byte[readCount(input, 1)];
        input.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static native byte[] invoke(byte[] request) throws IOException;
}
