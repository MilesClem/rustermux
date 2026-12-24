# Rustermux

[English README](README.md)

Rustermux 为运行 Android 14 及以上版本的 ARM64 设备提供本地终端基础设施，以及兼容 Termux 的 APT 用户空间。应用 ID 为 `dev.milesarch.rustermux`。

## 当前状态

当前版本（`0.1.0-alpha`）没有启动器入口，也没有交互式终端前端。现有后端保留 Java 终端状态引擎、PTY 与后台进程管理、通过校验和验证的 Bootstrap、Android API 命令和系统文档选择器。

Rust 负责 TOML v1 配置和 Activity Manager 的 Unix 套接字通信（含客户端身份验证）。应用进程内的会话后端支持启动 Termux 用户空间 Shell 和 Android 原生 Shell。Root 会话、由终端发起的剪贴板写入，以及需要用户确认的传入分享，均有待可信前端接入。现有配置项、Gruvbox 配色和按原许可随附的字体继续保留，供新前端使用。

包名从 `com.termux` 改为 `dev.milesarch.rustermux` 后，应用数据目录变为 `/data/data/dev.milesarch.rustermux/files/usr`。内嵌的上游 Termux bootstrap 二进制仍硬编码旧的 `/data/data/com.termux/files/usr` 前缀，因此在替换该 bootstrap 之前，由包管理的用户空间无法运行。

## 构建

构建为单一的 cargo-apk2 流水线（cargo-apk2 内置 cargo-ndk 的 NDK 接线），不再依赖 Gradle 与 AGP。工具链版本固定在 `android/toolchain.toml` 与 `rust-toolchain.toml`：

| 工具 | 版本 |
| --- | --- |
| Rust | nightly（快照 1.103.0-nightly，2026-12-23，edition 2024）（`aarch64-linux-android`） |
| cargo-apk2 | 1.7.0 |
| JDK | 25 |
| Android SDK Platform | android-37.2（compile SDK 37） |
| Build Tools | 37.0.0 |
| NDK | 30.0.16248370 |
| min / target SDK | 34 / 28，native API 34，ABI `arm64-v8a` |
| cargo-ndk / cmdline-tools pin | 4.1.2（由 cargo-apk2 内置）/ 24.0 |


渲染器要求 Vulkan 1.1（manifest 声明 `android.hardware.vulkan.version` 1.1 uses-feature），在 Vulkan 1.1/1.2 设备（如天玑 8100 / Mali-G610）上走单 render-pass 回退路径，仅 Vulkan 1.3 设备使用 dynamic rendering。
设置 `JAVA_HOME` 与 `ANDROID_HOME` 后，在仓库根目录运行：

```sh
scripts/build-apk.sh check     # 对 aarch64-linux-android 运行 clippy
scripts/build-apk.sh debug     # target/debug/apk/rustermux.apk，调试签名
scripts/build-apk.sh release   # dist/rustermux-arm64-release.apk，通过 RUSTERMUX_KEYSTORE* 签名
```

每次构建结束后都会运行校验脚本 `scripts/verify_apk.py`。Release 签名沿用原先的四个环境变量（`RUSTERMUX_KEYSTORE`、`RUSTERMUX_KEYSTORE_PASSWORD`、`RUSTERMUX_KEY_ALIAS`、`RUSTERMUX_KEY_PASSWORD`）。

## 许可证

[许可证](LICENSE.md)