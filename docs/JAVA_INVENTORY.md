# Java inventory

The Rust rewrite is incremental. Everything below still ships as Java/DEX or
as registered Android components in the APK (105 source files under
`android/java/dev/milesarch/rustermux` plus 4 vendored `androidx.annotation`
stubs). The `TermuxService`, PTY/process ownership, Bootstrap installation and
the 20 Termux API commands are intentionally still Java until the phases listed
in [MIGRATION_FROM_RUSERBOX.md](MIGRATION_FROM_RUSERBOX.md) replace them.

## Registered Android components (`android/AndroidManifest.xml`)

| Component | Kind | Purpose |
| --- | --- | --- |
| `app.TermuxApplication` | Application | Process entry: crash handler, configuration, logging, API command install, shell environment, Activity Manager listener. |
| `app.TermuxService` | Service (private) | Foreground service that owns sessions, PTY lifecycle, bootstrap state, wake locks and SAF transfers. Exposes `LocalBinder` for frontends. |
| `api.TermuxApiReceiver` | Receiver (private) | Receives `TERMUX_API` broadcasts from the bundled client and dispatches to the API implementations; verifies the sending UID. |
| `app.TermuxOpenReceiver` | Receiver (private) | `termux-open` target: dispatches URL/file intents (`ACTION_VIEW`/`ACTION_SEND`) with URI grants. |
| `app.TermuxOpenReceiver$ContentProvider` | Provider (private, `dev.milesarch.rustermux.files`) | Read-only `FileProvider` style access for the `termux-open` share path. |
| `api.apis.ShareAPI$ContentProvider` | Provider (private, `dev.milesarch.rustermux.api.sharedfiles`) | Read-only URI grants for `termux-share`. |
| `filepicker.TermuxDocumentsProvider` | Provider (exported, `dev.milesarch.rustermux.documents`, `MANAGE_DOCUMENTS`) | Storage Access Framework root for `$HOME`; the only exported component. |
| `api.apis.SAFAPI$SAFActivity` | Activity (private, translucent) | Bridges `termux-saf-*` calls to Android's document tree picker. |
| `api.apis.StorageGetAPI$StorageActivity` | Activity (private, translucent) | Bridges `termux-storage-get` to the system document picker and copies the selection. |

## Packages

### `app` — process and service orchestration (9 files)

- `TermuxApplication` — `Application` lifecycle, config reload receiver, crash
  capture, API command install, Activity Manager socket startup.
- `TermuxService` — session registry/state machine over `TerminalSession` and
  `PtyProcess`, `LocalBinder` frontend API (`state`, `observe`,
  `requestSession`, `snapshotViewport`, `resize`, `offerInput`, `paste`,
  `reset`), foreground notification, wake lock, SAF transfer service.
- `TermuxInstaller` / `BootstrapInstallation` — pinned Bootstrap archive
  extraction, checksum verification, staging and storage link setup.
- `SessionLaunchRequests` — bounded queue of pending Userland launches waiting
  for bootstrap readiness.
- `InteractiveProcessBudget` — capacity lease pool for interactive processes.
- `StorageLinks` — deterministic storage symlink maintenance.
- `RootShellProvider` — resolves `/system/bin/su` or `/system/xbin/su` for an
  authorized Root Shell request (authorization surface still missing).
- `api/TermuxApiCommands` — installs the 20 shell wrapper scripts and the
  retired-wrapper checksum list.
- `api/file/IncomingShare`, `api/file/ReceivedFile` — validated inbound share
  payload and no-clobber download publication primitives (no Activity alias is
  registered yet; a future frontend supplies consent).
- `terminal/SessionRegistry` — ordered session list with state transitions.
- `terminal/TermuxTerminalSessionServiceClient` — process-independent session
  client used by `TerminalSession`.

### `api` — Termux API commands (12 files)

- `TermuxApiReceiver` — broadcast entry point.
- `api/apis/BatteryStatusAPI`, `ClipboardAPI`, `NotificationAPI`,
  `NotificationIcons`, `SAFAPI`, `ShareAPI`, `StorageGetAPI`, `ToastAPI`,
  `VibrateAPI`, `VolumeAPI` — the 20 command implementations.
- `api/util/ResultReturner`, `JsonUtils` — bounded UNIX-socket result transport
  with peer-UID checks and JSON serialization.
- `TermuxAPIConstants` — shared intent/socket constants.

### `am` — Activity Manager bridge (4 files)

`Am`, `BaseCommand`, `IntentCmd`, `ShellCommand` — parse and execute `am`
sub-commands received over the app-private Activity Manager socket.

### `filepicker` — documents provider (1 file)

`TermuxDocumentsProvider` — SAF access to `$HOME`; query/open/create/delete/
search document methods.

### `terminal` — Java terminal state engine (17 files, retained data source)

- `TerminalEmulator` — VT parser/state machine (CSI/OSC/DCS, modes, SGR,
  cursor, alternate screen, synchronized output, replies, OSC 52 request).
- `TerminalBuffer` / `TerminalRow` / `TerminalViewport` — cell grid, scrollback,
  reflow, bounded immutable viewport reads.
- `TerminalSession` — joins a `PtyProcess`, the emulator and a
  `TerminalSessionClient`.
- `TerminalSixel`, `TerminalBitmap`, `TerminalGraphicsBudget` — Sixel image
  storage/decode with the 48 MiB / 1,024-image process budget.
- `TerminalColors`, `TerminalColorScheme`, `TextStyle` — palette and style.
- `WcWidth` — Unicode width tables.
- `KeyHandler` — key/mouse byte encoding.
- `Osc52ClipboardRequest` — OSC 52 clipboard request value type.
- `TerminalOutput`, `TerminalSessionClient` — host callbacks (bell, title,
  colors, OSC 52, input rejection, viewport invalidation).
- `Logger` — session log helper.

### `process` — PTY and child ownership (6 files, C JNI in `android/cpp/termux.c`)

- `PtyProcess` — owns a PTY master, child PID and transport independently of
  the session; `waitid(WNOWAIT)`/reap separation.
- `NativeProcess` — background (`PROCESS`) runner with the same execve path.
- `LaunchSpec` — immutable validated executable/argv/envp encoding.
- `JNI` — `System.loadLibrary("termux")` binding to `libtermux.so`.
- `ByteQueue` — bounded byte buffer.
- `ProcessLaunchException` — startup errno carrier.

### `shared` — Termux shared library (48 files)

- `shared/termux/TermuxConstants`, `TermuxBootstrap`, `TermuxFileUtils`,
  `TermuxUrlUtils` — prefix/path constants, bootstrap metadata, helpers.
- `shared/termux/settings/config/*` — `TermuxConfig` facade over the Rust
  `config-core` JNI bridge, `NativeConfig`, `ConfigKeys`, `LegacySettings`,
  `TerminalPalette`, `SessionShortcut`.
- `shared/termux/shell/command/environment/*` — `TermuxShellEnvironment`,
  `CommandPreparation`, `NativeShellDirectories` (Userland / Android Native
  Shell launch preparation).
- `shared/termux/shell/am/TermuxAmSocketServer` — JNI binding to
  `librustermux.so` Activity Manager listener.
- `shared/shell/am/AmSocketServer` — Java side of the Activity Manager socket
  command dispatch.
- `shared/shell/command/ExecutionRequest`, `runner/app/AppShell`,
  `runner/app/BackgroundWorkers` — typed execution requests and four worker
  admission slots.
- `shared/file/FileUtils`, `RecursiveFileDelete`, `FileUtilsErrno`,
  `shared/file/filesystem/*` — bounded filesystem helpers and `stat`/permission
  wrappers used by Bootstrap and storage links.
- `shared/logger/Logger`, `shared/termux/crash/TermuxCrashUtils`,
  `shared/diagnostics/DiagnosticText` — logging, crash record, secret-stripped
  diagnostics text.
- `shared/android/PermissionUtils`, `PackageUtils`, `activity/ActivityUtils`,
  `data/{DataUtils,IntentUtils}`, `net/uri/{UriScheme,UriUtils}`,
  `notification/NotificationUtils`, `errors/{Errno,Error,FunctionErrno}`,
  `termux/state/OperationalState`, `termux/data/TermuxUrlUtils`,
  `shell/ArgumentTokenizer`, `shared/termux/shell/TermuxShellUtils` — supporting
  platform helpers.

### `androidx/annotation` — vendored stubs (4 files)

`NonNull`, `Nullable`, `MainThread`, `DrawableRes` — compile-only replacement
for the AndroidX annotation artifact.

## Planned migration order (still Java today)

1. Phase 4 bridges `TermuxService` / `TerminalSession` / `PtyProcess` through
   JNI to the Rust renderer; the Java `TerminalEmulator` stays the data source
   until the Rust VT core reaches parity (Sixel, OSC 52, wcwidth, selection,
   search, bell/title/colors, key encoding).
2. Only then can `terminal/*` shrink; `process/*` + `android/cpp/termux.c`
   (PTY ownership) and `bootstrap`/Termux API remain Java/C by design for now.
