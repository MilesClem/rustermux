# Rustermux

[English README](README.md)

Rustermux 为运行 Android 14 及以上版本的 ARM64 设备提供本地终端基础设施，以及兼容 Termux 的 APT 用户空间。

## 当前状态

当前版本供开发和集成验证使用。安装后没有启动器入口，暂时无法打开交互式终端。现有后端保留 Java 终端状态引擎、PTY 与后台进程管理、Android API 命令和系统文档选择器，并继续通过校验和验证 Bootstrap 归档。

Rust 负责 TOML v1 配置和 Activity Manager 的 Unix 套接字通信，包括验证套接字客户端的身份。应用进程内的会话后端支持启动 Termux 用户空间 Shell 和 Android 原生 Shell。Root 会话、由终端发起的剪贴板写入，以及需要用户确认的传入分享，均有待可信前端接入。现有配置项、Gruvbox 配色和按原许可随附的字体继续保留，供新前端使用。

## 构建

构建已改为单一的 cargo-apk2 流水线（cargo-apk2 内置 cargo-ndk 的 NDK 接线），不再依赖 Gradle 与 AGP。请按开发指南安装 JDK 25、指定版本的 Rust 工具链、`cargo-apk2` 1.5.0，以及 Android SDK 和 NDK。在仓库根目录运行：

```sh
scripts/build-apk.sh debug     # target/debug/apk/rustermux.apk，调试签名
scripts/build-apk.sh release   # dist/rustermux-arm64-release.apk，通过 RUSTERMUX_KEYSTORE* 签名
```

每次构建结束后都会运行校验脚本 `scripts/verify_apk.py`。应用 ID 仍为 `com.termux`。如需覆盖更新已有安装，必须使用原签名密钥，并确保 APK 版本兼容。

## 文档

[构建与后端约定](docs/development.md) · [前端兼容性约定](docs/frontend-contract.md) · [Android API 命令](docs/android-api.md) · [许可证](LICENSE.md)
