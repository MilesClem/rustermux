# Development

## Release build and verification

The APK is built by **cargo-apk2** (which embeds the cargo-ndk NDK wiring). There is no Gradle, AGP, ndk-build or AndroidX dependency. Use a JDK 25, Android SDK Platform 36, Build Tools 36.1.0 and NDK 28.2.13676358; set `JAVA_HOME` and `ANDROID_HOME`. Install `cargo-apk2` 1.5.0 and run Cargo from the repository root to select the pinned stable toolchain and Android target. [Toolchain pins](../android/toolchain.toml) · [Rust toolchain](../rust-toolchain.toml) · [App manifest](../android/AndroidManifest.xml)

| Layer | Production setting |
| --- | --- |
| Package and APK assembly | cargo-apk2 1.5.0 (`cargo apk2 build`) |
| Java compiler and dexing | JDK 25 `javac`, Build Tools `d8`, `aapt2`, `zipalign`, `apksigner` |
| Rust compiler and target | Rust 1.98.1, `aarch64-linux-android` |
| Android app and native target | Compile SDK 36, minimum SDK 34, target SDK 28, ARM64-only native API 34 |

`scripts/build-apk.sh` is the single entry point. It reads `android/toolchain.toml`, asserts the release invariants (minSdk 34, targetSdk 28, native API 34, ARM64 ABI, manifest/package/version agreement) through `scripts/native_toolchain.py`, then runs `cargo apk2 build` inside `app/`. The app crate's `build.rs` compiles the three C artifacts with NDK clang (`libtermux.so`, `libtermux-bootstrap.so` and the `libtermux-api-client.so` PIE) into `app/native-libs/arm64-v8a` and prepares the pinned bootstrap archive by running `scripts/prepare_bootstrap.py`. `cargo-apk2` packages resources, assets, the generated manifest, the Java classes and those libraries; the API client stays an executable with the Android dynamic linker.

From the checkout root, run these commands.

```bash
scripts/build-apk.sh check    # cargo apk2 -- clippy for the Android target
scripts/build-apk.sh debug    # target/debug/apk/rustermux.apk, debug-signed
scripts/build-apk.sh release  # dist/rustermux-arm64-release.apk
cargo fmt --all --check
cargo clippy --workspace --locked --all-targets -- -D warnings
cargo test --workspace --locked
cargo build --locked --release -p rustermux
RUSTERMUX_HOST_LIBRARY="$PWD/target/release/librustermux.so" \
  python3 scripts/test_api_transport.py   # Linux host with a C compiler, JDK and Python 3
```

The verifier (`scripts/verify_apk.py`) checks package identity, SDK levels, the ABI, the exact JNI exports, the application debug flag, the embedded AArch64 bootstrap, ELF hardening, 16 KiB ELF and ZIP alignment, the packaged commands, DEX class boundaries and component boundaries. It verifies the signature when the APK is signed; `--allow-debug-signature` accepts the Android debug certificate used by the `debug` profile. The Linux transport tests run the real API client source with a host Activity Manager fixture and exercise the PTY JNI and Rust IPC JNI implementations against Linux kernel primitives.

### Build notes

- Java sources are compiled by `cargo-apk2` with one `javac` invocation against `android.jar` (compile SDK 36). The old Java 17 `--source/--target` pins are gone; `d8` emits dex for `--min-api 34`. Java `record` declarations were replaced by plain immutable classes because `cargo-apk2` 1.5.0 dexes with `d8 --intermediate`, which cannot lower records.
- The legacy Gradle JVM test suites (JUnit 4, nine of them under Robolectric) are preserved in `android/test/java` and the instrumentation sources in `android/androidTest/java`. They no longer have a build runner; porting them to a plain `javac` + JUnit harness is an open task. `termux-shared/LICENSE.md` and the AndroidX annotations used by the sources are vendored (`android/java/androidx/annotation`, `android/licenses`).
- `scripts/build-apk.sh` prefers `$ANDROID_HOME/ndk/<pinned>` over an inherited `ANDROID_NDK_HOME`/`ANDROID_NDK_ROOT` and fails when `source.properties` reports another revision, so a hosted runner's preinstalled NDK cannot be picked silently. CI points `ANDROID_NDK_HOME`/`ANDROID_NDK_ROOT` at the pinned NDK and removes the non-ARM64 ABI sysroots and clang wrappers from it.
- cargo-apk2 1.5.0 validates the installed SDK platforms against the NDK's supported API range (NDK r28c: 21..=35). Install the `ndk_compat_sdk` platform (35) next to the compile SDK platform (36) that provides `android.jar`; `scripts/native_toolchain.py --ndk-dir` fails early with that instruction.
- `targetSdkVersion` 28 is a userland contract, while `cargo-apk2` resolves `android.jar` and `d8 --lib` from `[package.metadata.android.sdk] target_sdk_version = 36`. The packaged manifest is `android/AndroidManifest.xml` through `manifest_override`, so the two values are intentionally separate and cross-checked by `scripts/native_toolchain.py`.
- The app's minimum SDK and native API are 34, its compile SDK is 36, and its target SDK is 28. `scripts/native_toolchain.py` and the APK verifier treat the minimum SDK, target SDK, native API and ARM64 ABI as production invariants. Cargo uses the checked-in lockfile for exact crate versions and checksums; the bootstrap archive and the toolchain pins are explicit configuration. The target preserves the existing userland's ability to execute files from the app's writable private prefix. The upstream `apt-android-7` name identifies the userland archive that the build verifies and embeds.

Android 10 introduced the writable-app-directory executable restriction for applications targeting API 29 or later. Rustermux currently distributes through sideloaded APKs because its target is below the Google Play submission requirement. Future Android versions can also tighten sideloading requirements. Raising the target requires a separately validated userland execution architecture. [Android 10 execution change](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission) · [Google Play target requirements](https://support.google.com/googleplay/android-developer/answer/11926878)

## Signing and installation

For a signed Release APK, give `scripts/build-apk.sh release` the path to the private keystore and its credentials through `RUSTERMUX_KEYSTORE`, `RUSTERMUX_KEYSTORE_PASSWORD`, `RUSTERMUX_KEY_ALIAS`, and `RUSTERMUX_KEY_PASSWORD`. Supply them through the build environment or a secret store; all four are required. `cargo-apk2` itself signs the release profile with a single keystore password, so the build packages with an ephemeral key and then re-signs `dist/rustermux-arm64-release.apk` with `apksigner` using the configured alias and key password. Without the variables the release build fails; use the `debug` profile for local packaging.

Keep the same private signer for subsequent updates. APKs historically installed with the public development signer require users to export their data before moving to a separately signed installation. The manifest's `sharedUserMaxSdkVersion=32` makes fresh supported installs private while preserving the shared UID of a compatible same-signer upgrade. The application ID and prefix stay `com.termux` and `/data/data/com.termux/files/usr`. [Android manifest documentation](https://developer.android.com/guide/topics/manifest/manifest-element#uid)

Storage permissions and the legacy storage declaration support the target-28 shell's public storage links. The app also needs network access for the userland, wake locks and a foreground service for sessions, file install permission for opening APKs, and platform notification and vibration permissions. The Activity Manager bridge checks the Android background-launch allowance when starting activities or services. The API receiver and the terminal service are private. The exported document provider requires Android's document-management permission, and file sharing uses per-URI grants.

This milestone packages a frontend-independent APK with no launcher entry. Host checks cover the build, backends, and retained bridge contracts. Android integration, actual picker and caller permissions, SELinux, focused clipboard policy, Root providers and a replacement UI need their own device evidence.

## Configuration

The app creates `~/.config/rustermux/config.toml` when it is missing. The [bundled defaults](../android/assets/rustermux/default-config.toml) list schema version 1 and every supported key. This example uses one of the eight bundled palettes.

```toml
version = 1

[fonts]
family = "jetbrains-mono"

[colors]
palette = "gruvbox-light"

[sessions]
show-tab-bar = true

[shortcuts]
toggle-control = "ctrl+alt+shift+space"
```

The `terminal`, `fonts`, and `colors` tables control the terminal. The `interface` table controls app colors and window presentation. Input and extra keys have separate tables, with `sessions` and `shortcuts` for session controls. The `preferences` table holds diagnostics and integration switches. The `icons` table maps Android interface actions to code points in the bundled Hack Nerd Font Mono. Android notifications use compiled drawable resources.

On first use the app imports supported values from the existing properties, custom appearance files, and app preferences. It leaves the originals in place. The Rust schema uses serde for typed values and toml_edit for TOML documents and source-preserving edits. Missing keys inherit the compiled Rust defaults. The editable asset is verified against those defaults when a new file is created. Settings writes preserve unknown keys and comments outside the edited setting. An invalid file keeps the last valid snapshot when available. Use a readable TrueType or OpenType file inside the Termux home directory for `fonts.custom-path`.

The configuration adapter accepts one bounded, versioned frame per JNI call. It copies standard UTF-8 bytes and returns typed immutable values and operation diagnostics. It retains no JVM references across the call. The configuration core reads at most 128 KiB and opens configuration paths below a trusted app-private directory using descriptor-relative no-follow operations. A single writer stages the initial file, conditional edits and private checkpoints under a POSIX record lock. It syncs each temporary file and verifies its directory entry and the lock before a same-directory rename. First-time installation preserves an existing file. Edits and checkpoints verify the persisted source before replacement. The writer attempts to sync the destination directory after publication. An unrelated external editor can still write after the final check. [v1 schema parity](configuration-schema.md)

The private `termux-reload-settings` broadcast updates native-backed snapshots. Log level and backend settings still apply. Appearance, extra keys and session navigation settings stay in schema v1 for the replacement frontend. Working directory and transcript size apply to new sessions. Restart the app process after changing `terminal.am-socket`.

The Java facade serializes asynchronous loads and writes, publishes immutable snapshots in sequence and dispatches observers on the Android main looper. Operation completion describes its own persistence attempt. It may already be superseded by a newer publication. Consumers can use `state()` or `isCurrent(update)` before applying a result. The app-private `rustermux_state` store still owns separate operational markers.

## Architecture

| Module or crate | Responsibility | Direct project dependencies |
| --- | --- | --- |
| `app` | Rust `cdylib` (`librustermux.so`): JNI marshalling, Android command callback, `build.rs` native library build, cargo-apk2 metadata | `config-core`, `ipc-core` |
| `android/java` | Java packages `com.termux.app`, `com.termux.api`, `com.termux.filepicker` (Android lifecycle, private Service/session interface, Bootstrap coordination, Android APIs) | `com.termux.terminal`, `com.termux.shared` |
| `android/java` (`com.termux.terminal`) | Java terminal model, decoder, grid, scrollback, Sixel, and bounded viewport reads | `com.termux.process` |
| `android/java` (`com.termux.process`) | Process and PTY ownership, encoding, and the `libtermux.so` C JNI binding | None |
| `android/java` (`com.termux.shared`) | Java configuration facade, Userland policy, platform adapters | `com.termux.process` |
| `config-core` | Schema v1, source-preserving TOML and persistence | None |
| `ipc-core` | Unix credentials, listener and connection ownership, Tokio runtime | None |
| `android/` | Manifest override, resources, assets, C sources, bootstrap pin, toolchain pins | None |

The release uses serde 1.0.229, toml_edit 0.23.10, Tokio 1.54.1, rustix 1.1.4 and jni 0.21.1 as locked by Cargo. The platform bridge owns JNI references. The two Rust cores compile without JVM types. AndroidX Annotation is compile-only. JUnit, Robolectric and AndroidX Test stay in the test graph.

The application, foreground service, API broadcast receiver, document providers and system picker activities remain Android components. The old terminal Activity, terminal-view module, settings and diagnostics pages, launcher intents and inbound share aliases are retired. The API receiver verifies Unix socket peers. Android owns platform grants, notifications and hardware access. [Android API inventory](android-api.md) · [Frontend contract](frontend-contract.md)

### Launch and subprocess ownership

`ExecutionRequest` specifies interaction (PTY or background process), environment (Userland or Android), privilege, executable, argv, environment overrides and working directory. The Android adapter supplies profile values and the portable preparation code produces one executable, distinct PTY `argv[0]`, argument vector, environment and working directory. The background runner uses the same native `execve` startup path with `/dev/null` and keeps no PTY. Four application-scoped workers admit commands directly without a queue or a command runtime deadline. Saturation rejects the command. Stopping the foreground service detaches its callback while the worker retains admission and reaps the direct child. This avoids the implicit shell fallback in platform process launchers. A default Userland login shell gets a login name. Userland translates eligible legacy `/bin` and `/usr/bin` shebangs and preserves their optional argument as one element. Other launches leave interpreter handling to the kernel. Programs that require shell interpretation must request a shell explicitly.

The session backend supports **Android Native Shell**, which runs `/system/bin/sh` as the app UID and SELinux context. It uses an absolute Android system-partition and APEX PATH, the platform's exported directory and runtime classpath variables, an app-private home and an app cache temporary directory. App loader overrides, startup variables, Termux metadata and the Termux prefix stay outside this environment. If the preferred home or temporary path is unavailable, the Native Shell uses accessible app-private directories where possible. It omits unavailable environment paths and can use a system working directory. [Android 14 environment exports](https://github.com/aosp-mirror/platform_system_core/blob/android-14.0.0_r1/rootdir/init.environ.rc.in)

The **Authorized Root Shell** profile retains its provider preparation and ownership policies. It requires one-time authorization from a currently active, trusted frontend, so it is unavailable in this intermediate APK. Existing provider paths are `/system/bin/su` and `/system/xbin/su`. A provider launch alone cannot establish effective UID 0. Terminal-generated OSC 52 clipboard requests also remain unavailable without a trusted confirmation surface. Explicit Android API clipboard commands have their own authorization and lifecycle.

The private in-process Service API starts a shell only after a typed request. The Service sets the pending request limit. Changes to queued requests and active sessions publish state to observers and reconcile the foreground notification together. Userland requests that wait for Bootstrap retain FIFO order. Native Shell can pass pending Userland work. A failed installation drops waiting Userland requests and a new explicit request can retry. Backend subscriber detach neither restores requests from Activity state nor releases process ownership. The application-level installer rejects prefix symlinks, duplicate normalized archive paths, oversized archives, and entry size or CRC mismatches before publishing its staging directory.

The PTY startup worker adopts the native master and continues as the only waiter. Process state tracks starting, running, termination requested, exited, and startup failure. PTY state and child reap state are independent. Startup notification, descriptor closure, wait completion, and resource release each have their own event. Native startup uses a ten-second error-pipe deadline and sets up the session and controlling terminal. It transfers the master only on PTY success. Any successful fork transfers its direct-child PID, including when exec or the startup pipe fails. The Java owner reports startup failure and retains its admission slot until reaping. Closing the transport during startup cancels PTY adoption. The process owner drops callbacks when the service relinquishes a tab or when its dispatch queue rejects further events. A frontend observer can detach while the service retains the session and process. The startup worker closes or adopts the descriptor on all recoverable paths. I/O workers borrow its file descriptor. Shutdown wakes the queues, stops nonblocking I/O, and closes the PTY only after the workers release their borrow. The waiter observes exit with `waitid(WNOWAIT)` and reaps under the same lock used for signaling an owned PID. Cancellation, session removal, signaling, PTY closure and reaping are separate events. Service shutdown closes PTYs and keeps tracking a child until it exits. The app can signal the immediate child if Android permits it. A closed PTY with a direct child still awaiting reap is shown as disconnected, and its tab can be dismissed. Its cleanup slot stays occupied until Process Core releases its resources. PTY hangup can leave provider proxies or descendants alive.

The terminal reader has up to 500 ms after the immediate child exits to drain output. The Java terminal model still receives data accepted into the 64 KiB queue. The cutoff can discard later output and bytes unread in the kernel. Input batches are accepted atomically into a 1 MiB queue and report rejection when full. Terminal geometry and scrollback share fixed cell partitions. Each of the eight managed tabs has up to 128 Ki weighted cells for its main buffer and 64 Ki for its alternate buffer, including a per-row metadata allowance. Reflow can temporarily hold one old buffer. Retained Sixel images use up to 8 MiB per buffer and a process-wide cap of 48 MiB and 1,024 images. A separate 24 MiB budget covers in-progress decoding and resize copies. Allocations exceeding the quota are refused while existing visible cells are retained.

### Local IPC

The Rust Activity Manager listener admits up to four active requests with an eight-connection kernel backlog and no application queue. It authenticates with `SO_PEERCRED`. App-UID and UID-0 clients can use the same Activity Manager commands, which run under the Android app identity. The listener opens the app's files directory and walks app-owned directories without following child symlinks. Linux binds through the opened parent at `/proc/self/fd` because there is no descriptor-relative bind call. It only reclaims a socket after refusal plus type, owner, device and inode checks. Inode checks narrow the race with an independent process changing the same directory. Shutdown stops admission, lets admitted work keep its socket deadline and unlinks only this listener's verified entry.

The bridge accepts one strict UTF-8 request of at most 1 MiB, ending at the first NUL or EOF. It ignores bytes after the terminator and replies with a decimal status, stdout and stderr separated by two NUL bytes. Either output stream exceeding 256 KiB produces a failure response. One application-scoped Tokio runtime owns listener and connection tasks. The ten-second deadline applies to the entire connection even when fragments keep arriving. A dispatch already blocked in an Android framework operation keeps the same admission permit until it returns. The connection closes at the deadline and a late result is discarded. Listener restart uses the same runtime and admission pool.

Rust passes the checked request bytes, peer UID and request ID to Java for argument parsing and Android execution. The Java adapter returns bounded stdout and stderr plus a signed binary exit status. Rust normalizes the wire status and owns the socket for its entire lifetime. JNI callback threads attach to the JVM for the operation and use scoped local references. The bridge contains native panics and converts Java exceptions to generic request failures. The integrated Android API and SAF commands still use their separate framework-managed response connections.

Android API responses use four direct-admission workers and verify the app UID on their Unix peers. Duplicate output endpoints are suppressed while active and in a bounded recent-request set. Broadcast responses have an eight-second lifecycle deadline. SAF document transfers run under the existing private foreground service and use the longer response deadline shared with Activity responses. Text input is bounded to 1 MiB and decoded strictly. Binary output stays binary, and incomplete output is reported through the status connection when possible. Saturation or a dead peer may leave the CLI with no status, which is a failure. Once the response deadline expires, Android lifecycle completion runs independently of socket status delivery. The deadline uses Android’s cancellation signal for provider open and stream copy. An in-flight provider call or blocked stream syscall can outlive the deadline. Actual worker completion releases SAF transfer accounting after provider and socket cleanup.

Low-level launch and filesystem operations preserve exceptions and their causes. The surviving numeric compatibility errors are immutable and scoped to filesystem and local-socket boundaries. The app keeps the latest crash record in private storage for up to 14 days. It omits terminal transcripts, configuration files, and process environments from automatic records.

### Rust migration boundaries

| Replacement candidate | Contract to preserve |
| --- | --- |
| TOML configuration | `config-core` owns parsing, validation, edits and persistence. Android supplies paths, bundled templates and legacy data, and publishes immutable JNI snapshots to consumers. |
| Terminal parser, Unicode, and screen buffers | Byte input, ordered terminal effects, bounded storage and immutable viewport reads. Future input, shaping, accessibility, and rendering attach at the frontend boundary. |
| Launch preparation and PTY process handling | Immutable executable, argv, cwd, and environment. The native layer reports startup errno and child identity. Java retains session order, selection, and lifetime policy. |
| Local sockets and API CLI | `ipc-core` owns the Activity Manager listener and transport. The separate API executable and Android response sockets retain their current contracts. |
| Bootstrap validation and filesystem operations | The pinned archive, explicit installation roots, staged publication, and guarded deletion. Android owns app storage discovery and Bootstrap status publication. |

Use the NDK's `aarch64-linux-android` toolchain for future native work. `LaunchSpec` validates UTF-8 conversion and rejects embedded NUL before JNI. The executable and `argv[0]` are separate and every argument occupies its own byte array, including empty arguments. JNI receives byte arrays and primitive fields. The process native layer borrows argument memory only during the call and transfers returned descriptors explicitly. The Rust socket native layer owns all connection descriptors and reports control failures as negative errno. Process spawn transfers a PID after any successful fork and a master descriptor after successful PTY startup. Startup failures carry an operation and errno. Wait status distinguishes an exit code, signal, and wait error. UI listeners belong to Java and never cross the native boundary. The Java API owns its Java objects and app permissions. The backend is implemented in Rust, Java and C.

Keep future native handles opaque and their ownership explicit. JNI calls run on Java-attached threads. A future native callback thread must attach before calling Java and release its references and attachment when it finishes. Return structured errors or surface a pending Java exception at JNI. Rust panics must be contained before returning through JNI or a C ABI. Keep Android objects on the Java side of the boundary.

## Upstream sources

| Source | Pinned revision |
| --- | --- |
| [Termux app](https://github.com/termux/termux-app) | `8629e632fcb95da272221be327db653fb24befe9` |
| [Termux:Styling](https://github.com/termux/termux-styling) appearance assets | `79338cb19f4b86cae4d2e81e6de60ba7f613bb9b` |
| [Nerd Fonts v3.5.1](https://github.com/ryanoasis/nerd-fonts) Hack Nerd Font Mono | `b894ea7803af6aade63d60a4381e006098ec9c4d` |
| [Termux:API](https://github.com/termux/termux-api) Android implementation and resources | `fc26ce17e3badf85d4df191af364fcf7798047f1` |
| [Termux API Package v0.60.0](https://github.com/termux/termux-api-package) shell and native client | `9e7f1531e1aa4a9c1e261a2dbde4de93653c366e` |
| [Termux AM Library v2.0.0](https://github.com/termux/termux-am-library) Activity Manager commands | `d979ee308d52c59c6265ed9d9e254c97702ee4fb` |

See the [root license](../LICENSE.md) and the bundled Java, Android API, shell, font, and palette notices.
