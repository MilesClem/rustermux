#!/usr/bin/env python3
"""Linux regression tests for the API CLI, Rust IPC bridge, and native PTY."""

import os
import shutil
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android/cpp/termux-api.c"
AM = """
import os
import socket
import sys

args = sys.argv[1:]
data = {args[i + 1]: args[i + 2] for i in range(len(args) - 2)
        if args[i] == '--es'}
method = data['api_method']

def endpoint(kind):
    stream = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    stream.connect(chr(0) + data['socket_' + kind])
    return stream

if method == 'Copy':
    with endpoint('input') as stream:
        incoming = stream.makefile('rb').read()
    assert data['literal'] == 'two words "雪" &'
else:
    incoming = b'{"error":"Unsupported API method"}\\n'

with endpoint('output') as stream:
    stream.sendall(incoming)
if method == 'DropStatus':
    sys.exit(0)
with endpoint('status') as stream:
    stream.sendall(b'0' if method == 'Copy' else b'1')
"""


IPC_PROBE = r"""
package dev.milesarch.rustermux.shared.termux.shell.am;

import java.io.ByteArrayOutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class TermuxAmSocketServer {
    private static native int nativeStart(byte[] filesRoot, byte[] socketPath, int appUid, Object dispatcher);
    private static native int nativeStatus();
    private static native int nativeStop();

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    public static final class Dispatcher {
        final int appUid;
        final AtomicInteger calls = new AtomicInteger();

        Dispatcher(int appUid) {
            this.appUid = appUid;
        }

        public byte[][] dispatch(byte[] request, int peerUid, long requestId) {
            check(peerUid == appUid, "JNI callback receives authenticated peer UID");
            check(requestId > 0, "JNI callback receives request ID");
            calls.incrementAndGet();
            return new byte[][] { ByteBuffer.allocate(4).putInt(7).array(), request, bytes("érr") };
        }
    }

    private static byte[] request(Path path, boolean eof, byte[]... parts) throws Exception {
        try (var peer = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            peer.connect(UnixDomainSocketAddress.of(path));
            for (byte[] part : parts) {
                ByteBuffer input = ByteBuffer.wrap(part);
                while (input.hasRemaining()) peer.write(input);
            }
            if (eof) peer.shutdownOutput();
            var response = new ByteArrayOutputStream();
            ByteBuffer buffer = ByteBuffer.allocate(128);
            for (int count; (count = peer.read(buffer)) != -1;) {
                response.write(buffer.array(), 0, count);
                check(response.size() <= 4096, "unexpected unbounded reply in fixture");
                buffer.clear();
            }
            return response.toByteArray();
        }
    }

    private static void awaitStatus(int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        int actual;
        while ((actual = nativeStatus()) != expected && System.nanoTime() - deadline < 0) {
            Thread.sleep(5);
        }
        check(actual == expected, "expected native status " + expected + ", got " + actual);
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        Path filesRoot = Files.createDirectory(Path.of(args[1], "files"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path path = filesRoot.resolve("am.sock");
        var dispatcher = new Dispatcher(Integer.parseInt(args[2]));
        check(nativeStatus() == 0, "initial bridge status");
        check(nativeStart(bytes(filesRoot.toString()), bytes(path.toString()), dispatcher.appUid, dispatcher) == 0,
            "start Rust listener");
        try {
            awaitStatus(2);
            byte[] text = bytes("broadcast --es label '雪'");
            // Deliberately split the UTF-8 character across writes.
            int split = text.length - 2;
            check(Arrays.equals(bytes("7\0broadcast --es label '雪'\0érr"),
                request(path, false, Arrays.copyOfRange(text, 0, split), Arrays.copyOfRange(text, split, text.length),
                    new byte[] { 0, (byte) 0xff })), "legacy NUL framing preserves dispatch bytes");
            check(Arrays.equals(bytes("7\0help\0érr"), request(path, true, bytes("help"))),
                "legacy EOF framing");
            check(Arrays.equals(bytes("1\0\0Input length = 1"), request(path, true, new byte[] { (byte) 0xff })),
                "malformed UTF-8 is rejected before dispatch");
            check(dispatcher.calls.get() == 2, "one Java callback for each valid request");
        } finally {
            check(nativeStop() == 0, "stop Rust listener");
        }
        awaitStatus(0);
        check(!Files.exists(path), "owned socket removed on stop");
        check(nativeStart(bytes(filesRoot.toString()), bytes(path.toString()), dispatcher.appUid, dispatcher) == 0,
            "restart Rust listener at the same path");
        try {
            awaitStatus(2);
            check(Arrays.equals(bytes("7\0help\0érr"), request(path, true, bytes("help"))),
                "restart accepts requests");
        } finally {
            check(nativeStop() == 0, "stop restarted listener");
        }
        awaitStatus(0);
    }
}
"""


PTY_PROBE = r"""
package dev.milesarch.rustermux.process;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

public class JNI {
    static native int spawn(byte[] executable, byte[] cwd, byte[][] argv, byte[][] environment,
                            int[] result, int rows, int cols, int width, int height);
    static native int spawnWithoutTerminal(byte[] executable, byte[] cwd, byte[][] argv, byte[][] environment, int[] result);
    static native void closeMaster(int fd);
    static native int observeExit(int pid);
    static native int reap(int pid, int[] status);
    static native int signal(int pid, int signal);

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    private static void checkMasterCloseKeepsChildWaitable(Path fixtureDirectory) throws Exception {
        Path ready = fixtureDirectory.resolve("pty-child-ready");
        Path release = fixtureDirectory.resolve("pty-child-release");
        byte[][] argv = {bytes("sh"), bytes("-c"),
            bytes("trap '' HUP; : > \"$1\"; while [ ! -e \"$2\" ]; do /bin/sleep 0.01; done; exit 44"),
            bytes("fixture"), bytes(ready.toString()), bytes(release.toString())};
        int[] result = new int[3];
        int[] status = new int[1];
        int descriptor = spawn(bytes("/bin/sh"), bytes("/"), argv, new byte[0][], result, 24, 80, 8, 16);
        check(descriptor >= 0 && result[0] > 0, "spawn child that survives hangup");
        boolean waitConsumed = false;
        try {
            Path master = Path.of("/proc/self/fd", Integer.toString(descriptor));
            check(Files.isSymbolicLink(master), "PTY master descriptor was handed off");
            long started = System.nanoTime();
            while (!Files.exists(ready)) {
                check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3), "child did not install its hangup handler");
                Thread.sleep(10);
            }
            closeMaster(descriptor);
            descriptor = -1;
            check(!Files.isSymbolicLink(master), "PTY master descriptor closed");
            Files.createFile(release);
            check(observeExit(result[0]) == 0, "master closure must not consume child ownership");
            int waitResult = reap(result[0], status);
            waitConsumed = waitResult == 0 || waitResult == -10;
            check(waitResult == 0 && status[0] == 44, "the child completed independently after PTY closure");
        } finally {
            if (descriptor >= 0) closeMaster(descriptor);
            if (!waitConsumed) {
                signal(result[0], 9);
                reap(result[0], status);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        checkMasterCloseKeepsChildWaitable(Path.of(args[1]).getParent());
        int[] result = new int[3];
        int[] status = new int[1];
        check(signal(0, 9) == -22 && signal(-1, 9) == -22, "reject non-child signal targets");
        byte[][] argv = {
            bytes("custom-shell-name"), bytes("-c"),
            bytes("test -t 0 && test -t 1 && : </dev/tty && " +
                  "test \"$1\" = '' && test \"$2\" = 'two words 雪' && exit 42"),
            bytes("test"), bytes(""), bytes("two words 雪")
        };
        int descriptor = spawn(bytes("/bin/sh"), bytes("/"), argv, new byte[0][], result, 24, 80, 8, 16);
        check(descriptor >= 0 && result[0] > 0, "spawn: " + Arrays.toString(result));
        try {
            check(observeExit(result[0]) == 0, "observeExit");
            check(reap(result[0], status) == 0 && status[0] == 42, "controlling terminal and argv boundaries");
            check(reap(result[0], status) == -10, "the direct child can only be reaped once");
        } finally {
            closeMaster(descriptor);
        }

        check(spawn(bytes("/nonexistent-rustermux-command"), bytes("/"), argv, new byte[0][],
              result, 24, 80, 8, 16) < 0 && result[0] > 0 && result[2] == 2,
              "exec failure reports ENOENT and transfers only child ownership");
        check(reap(result[0], status) == 0 && status[0] == 127, "failed PTY launch has a waitable child");

        byte[][] detached = {bytes("/bin/sh"), bytes("-c"),
            bytes("test ! -t 0 && test ! -t 1 && test ! -t 2 && exit 43")};
        check(spawnWithoutTerminal(bytes("/bin/sh"), bytes("/"), detached, new byte[0][], result) == 0,
            "background launch");
        check(result[0] > 0 && reap(result[0], status) == 0 && status[0] == 43, "background streams have no terminal");

        Path script = Path.of(args[1]).resolveSibling("no-shebang");
        Files.writeString(script, "exit 99");
        check(script.toFile().setExecutable(true), "prepare plain text executable");
        byte[] path = bytes(script.toString());
        check(spawnWithoutTerminal(path, bytes("/"), new byte[][]{path}, new byte[0][], result) < 0 &&
            result[0] > 0 && result[2] == 8, "background execution must report ENOEXEC without shell fallback");
        check(reap(result[0], status) == 0 && status[0] == 127, "failed background launch has a waitable child");

        try {
            spawnWithoutTerminal(bytes("/bin/sh"), bytes("/"), detached, new byte[0][], new int[2]);
            throw new AssertionError("short startup result buffer accepted");
        } catch (IllegalArgumentException expected) {
            // Invalid bridge inputs fail before creating a child.
        }
        try {
            spawnWithoutTerminal(bytes("/bin/sh"), bytes("/"), new byte[][]{bytes("sh\0x")}, new byte[0][], result);
            throw new AssertionError("embedded NUL accepted");
        } catch (IllegalArgumentException expected) {
            // The native bridge also validates direct inputs.
        }
    }
}
"""


class TransportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.directory.cleanup)
        directory = Path(cls.directory.name)
        bin_dir = directory / "bin"
        bin_dir.mkdir()
        am = bin_dir / "am"
        am.write_text("#!" + sys.executable + "\n" + AM, encoding="utf-8")
        am.chmod(0o700)
        cls.client = directory / "termux-api"
        subprocess.run([os.getenv("CC", "cc"), "-std=c11", "-pthread", "-Wall", "-Wextra",
                        "-Werror", f'-DPREFIX="{directory}"', str(SOURCE),
                        "-o", str(cls.client)], check=True)

    def call(self, method, *options, stdin=b""):
        env = {**os.environ, "TERMUX_API_TIMEOUT": "1",
               "TERMUX_APP__AM_SOCKET_SERVER_ENABLED": "false"}
        return subprocess.run([str(self.client), method, *options], input=stdin,
                              capture_output=True, timeout=5, env=env)

    def test_preserves_binary_stream_and_argument_boundaries(self):
        payload = bytes(range(256)) * 1024
        result = self.call("Copy", "--es", "literal", 'two words "雪" &',
                           "--es", "api_method", "Override",
                           "--es", "socket_output", "Override", stdin=payload)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, payload)

    def test_unsupported_method_keeps_json_and_signals_failure(self):
        result = self.call("RetiredMethod")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, b'{"error":"Unsupported API method"}\n')

    def test_eof_without_completion_cannot_signal_success(self):
        result = self.call("DropStatus")
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"completion status", result.stderr)

    def test_stdin_read_error_cannot_signal_success(self):
        env = {**os.environ, "TERMUX_API_TIMEOUT": "1",
               "TERMUX_APP__AM_SOCKET_SERVER_ENABLED": "false"}
        directory = os.open(self.directory.name, os.O_RDONLY | os.O_DIRECTORY)
        try:
            result = subprocess.run([str(self.client), "Copy", "--es", "literal", 'two words "雪" &'],
                                    stdin=directory, capture_output=True, timeout=5, env=env)
        finally:
            os.close(directory)
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"forwarding stdin", result.stderr)

    def java_compiler(self):
        javac = shutil.which("javac")
        if os.getenv("JAVA_HOME"):
            javac = Path(os.environ["JAVA_HOME"]) / "bin/javac"
        self.assertIsNotNone(javac, "JNI transport tests require a JDK")
        return Path(javac).resolve()

    def run_java_probe(self, class_name, fixture_text, library, *arguments):
        javac = self.java_compiler()
        java = javac.with_name("java")
        directory = Path(self.directory.name)
        fixture = directory / f"{class_name.rsplit('.', 1)[1]}.java"
        fixture.write_text(fixture_text, encoding="utf-8")
        subprocess.run([str(javac), "-d", str(directory), str(fixture)], check=True)
        subprocess.run([str(java), "--enable-native-access=ALL-UNNAMED", "-Xcheck:jni",
                        "-cp", str(directory), class_name, str(library), *arguments],
                       check=True, timeout=15)

    def test_rust_ipc_jni_dispatch_and_restart(self):
        if supplied_library := os.getenv("RUSTERMUX_HOST_LIBRARY"):
            library = Path(supplied_library).resolve()
        else:
            cargo = shutil.which("cargo")
            self.assertIsNotNone(cargo, "The Rust JNI transport test requires Cargo")
            target = ROOT / "target"
            subprocess.run([cargo, "build", "--locked", "--release", "-p", "rustermux"],
                           cwd=ROOT, env={**os.environ, "CARGO_TARGET_DIR": str(target)},
                           check=True, timeout=180)
            library = target / "release/librustermux.so"
        self.assertTrue(library.is_file(), f"Missing host Rust JNI library: {library}")
        self.run_java_probe("dev.milesarch.rustermux.shared.termux.shell.am.TermuxAmSocketServer",
                            IPC_PROBE, library, self.directory.name, str(os.getuid()))

    def test_pty_jni_spawn_and_reap_contract(self):
        include = self.java_compiler().parents[1] / "include"
        directory = Path(self.directory.name)
        source = ROOT / "android/cpp/termux.c"
        library = directory / "libtermux.so"
        subprocess.run([os.getenv("CC", "cc"), "-std=c11", "-Wall", "-Wextra", "-Werror",
                        "-fPIC", "-shared", "-I", str(include), "-I", str(include / "linux"),
                        str(source), "-o", str(library)], check=True)
        self.run_java_probe("dev.milesarch.rustermux.process.JNI", PTY_PROBE, library, str(directory / "am.sock"))


if __name__ == "__main__":
    unittest.main()
