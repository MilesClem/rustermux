# Rustermux

[Simplified Chinese translation](README.zh-CN.md)

Rustermux provides the infrastructure for a local Android terminal and a Termux-compatible APT userland on ARM64 devices running Android 14 or later. The application ID is `dev.milesarch.rustermux`.

## Current status

This development build (`0.1.0-alpha`) has no launcher entry or interactive terminal frontend. It retains the Java terminal state engine, PTY and background process management, checksum-verified Bootstrap, Android API commands, and system document pickers.

Rust handles TOML v1 configuration and the authenticated Activity Manager Unix socket. The in-process session backend supports Userland and Android Native Shell launches. Root sessions, clipboard writes initiated by the terminal, and inbound shares that require confirmation await a trusted frontend. The project keeps its configuration keys, Gruvbox palettes, and licensed fonts for that frontend.

`pala` (crates/pala + crates/pala-cli) is the Rust package manager that
replaces `apt`/`dpkg`; it ships in the APK and is installed to
`$PREFIX/bin/pala`. See [docs/PALA.md](docs/PALA.md) and
[docs/PALA_PARITY.md](docs/PALA_PARITY.md).

The package rename from `com.termux` to `dev.milesarch.rustermux` changes the app data directory to `/data/data/dev.milesarch.rustermux/files/usr`. The embedded upstream Termux bootstrap binaries still hardcode the old `/data/data/com.termux/files/usr` prefix, so the package-managed userland does not run until that bootstrap is replaced.

## Build

The build is a single cargo-apk2 pipeline (cargo-apk2 embeds the cargo-ndk NDK wiring); there is no Gradle or AGP. Toolchain pins live in `android/toolchain.toml` and `rust-toolchain.toml`:

| Tool | Version |
| --- | --- |
| Rust | nightly (snapshot 1.103.0-nightly, 2026-12-23, edition 2024) (`aarch64-linux-android`) |
| cargo-apk2 | 1.7.0 |
| JDK | 25 |
| Android SDK platform | android-37.2 (compile SDK 37) |
| Build Tools | 37.0.0 |
| NDK | 30.0.16248370 |
| min / target SDK | 34 / 28, native API 34, ABI `arm64-v8a` |
| cargo-ndk / cmdline-tools pins | 4.1.2 (embedded in cargo-apk2) / 24.0 |


The renderer requires Vulkan 1.1 (the manifest declares the `android.hardware.vulkan.version` 1.1 uses-feature) and takes the single-pass render-pass path on Vulkan 1.1/1.2 devices such as the Dimensity 8100 (Mali-G610); only Vulkan 1.3 devices use dynamic rendering.
Set `JAVA_HOME` and `ANDROID_HOME`, then build from the repository root:

```sh
scripts/build-apk.sh check     # clippy for aarch64-linux-android
scripts/build-apk.sh debug     # target/debug/apk/rustermux.apk, debug-signed
scripts/build-apk.sh release   # dist/rustermux-arm64-release.apk, signed via RUSTERMUX_KEYSTORE*
```

The verifier (`scripts/verify_apk.py`) runs at the end of each build. Release signing uses the same four environment variables as before (`RUSTERMUX_KEYSTORE`, `RUSTERMUX_KEYSTORE_PASSWORD`, `RUSTERMUX_KEY_ALIAS`, `RUSTERMUX_KEY_PASSWORD`).

## License

[Licenses](LICENSE.md)