//! Builds the bundled AArch64 native libraries and the API client executable
//! with the NDK clang driver and stages them for cargo-apk2 packaging.

use std::env;
use std::path::{Path, PathBuf};
use std::process::Command;

const NATIVE_API: u32 = 34;
const ABI: &str = "arm64-v8a";
const ARCHIVE_NAME: &str = "bootstrap-aarch64.zip";
const INCLUDE_NAME: &str = "termux-bootstrap-archive.inc";

/// Native flags for every bundled library: hidden visibility, 16 KiB page alignment,
/// RELRO, non-writable/executable stack and no exported native dependencies.
const NATIVE_CFLAGS: &[&str] = &[
    "-fvisibility=hidden",
    "-std=c11",
    "-Wall",
    "-Wextra",
    "-Werror",
    "-Os",
];
const NATIVE_LDFLAGS: &[&str] = &[
    "-Wl,-z,max-page-size=16384",
    "-Wl,-z,relro",
    "-Wl,-z,now",
    "-Wl,-z,noexecstack",
    "-Wl,--exclude-libs,ALL",
];

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-env-changed=ANDROID_NDK_HOME");
    println!("cargo:rerun-if-env-changed=ANDROID_NDK_ROOT");
    for source in ["config.rs", "config_wire.rs", "ipc.rs", "lib.rs"] {
        println!("cargo:rerun-if-changed=src/{source}");
    }

    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let root = manifest_dir
        .parent()
        .expect("app crate lives in the workspace")
        .to_path_buf();
    let android = root.join("android");
    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();

    if target_os != "android" {
        // Host tests of the graphics stack compile the same SPIR-V for lavapipe.
        if target_os == "linux" && env::var_os("CARGO_FEATURE_SDF_VALIDATION").is_some() {
            compile_shaders(&android, &None);
        }
        return;
    }

    let cpp = android.join("cpp");
    let output = manifest_dir.join("native-libs").join(ABI);

    for source in [
        "cpp/termux.c",
        "cpp/termux-bootstrap.c",
        "cpp/termux-bootstrap-zip.S",
        "cpp/termux-api.c",
        "bootstrap.sha256",
    ] {
        println!("cargo:rerun-if-changed={}", android.join(source).display());
    }
    println!(
        "cargo:rerun-if-changed={}",
        root.join("scripts/prepare_bootstrap.py").display()
    );

    let clang = ndk_clang();
    compile_shaders(
        &android,
        &env::var_os("ANDROID_NDK_HOME")
            .or_else(|| env::var_os("ANDROID_NDK_ROOT"))
            .map(PathBuf::from),
    );
    let bootstrap_dir = prepare_bootstrap(&root);
    let include_dir = &bootstrap_dir;
    let archive = bootstrap_dir.join(ARCHIVE_NAME);
    assert!(
        archive.is_file() && include_dir.join(INCLUDE_NAME).is_file(),
        "prepare_bootstrap.py did not produce {ARCHIVE_NAME} and {INCLUDE_NAME} in {}",
        bootstrap_dir.display()
    );

    std::fs::create_dir_all(&output).unwrap();

    // libtermux.so: PTY and child ownership JNI (dev.milesarch.rustermux.process.JNI).
    link(
        &clang,
        &output.join("libtermux.so"),
        &["-shared".into(), cpp.join("termux.c")],
        &[],
    );

    // libtermux-bootstrap.so: embedded bootstrap archive plus TermuxInstaller.getZip.
    link(
        &clang,
        &output.join("libtermux-bootstrap.so"),
        &[
            "-shared".into(),
            cpp.join("termux-bootstrap.c"),
            cpp.join("termux-bootstrap-zip.S"),
        ],
        &[format!("-I{}", include_dir.display())],
    );

    // libtermux-api-client.so: PIE executable installed under a JNI library name.
    link(
        &clang,
        &output.join("libtermux-api-client.so"),
        &[
            "-fPIE".into(),
            "-pie".into(),
            "-pthread".into(),
            cpp.join("termux-api.c"),
        ],
        &[],
    );
}

fn compile_shaders(android: &Path, ndk: &Option<PathBuf>) {
    println!("cargo:rerun-if-env-changed=RUSTERMUX_GLSLC");
    println!("cargo:rerun-if-env-changed=RUSTERMUX_SPIRV_VAL");
    let out = PathBuf::from(env::var("OUT_DIR").unwrap());
    std::fs::create_dir_all(&out).unwrap();
    let (default_glslc, default_val) = ndk
        .as_ref()
        .map(|ndk| {
            let host = env::var("HOST").unwrap_or_default();
            let tag = if host.contains("linux") || cfg!(target_os = "linux") {
                "linux-x86_64"
            } else if host.contains("darwin") || cfg!(target_os = "macos") {
                "darwin-x86_64"
            } else {
                "windows-x86_64"
            };
            let dir = ndk.join("shader-tools").join(tag);
            (dir.join("glslc"), dir.join("spirv-val"))
        })
        .unwrap_or_else(|| (PathBuf::from("glslc"), PathBuf::from("spirv-val")));
    let glslc = env::var_os("RUSTERMUX_GLSLC")
        .map(PathBuf::from)
        .unwrap_or(default_glslc);
    let validator = env::var_os("RUSTERMUX_SPIRV_VAL")
        .map(PathBuf::from)
        .unwrap_or(default_val);
    for name in ["msdf.comp", "terminal.vert", "terminal.frag"] {
        let shader = android.join("shaders").join(name);
        println!("cargo:rerun-if-changed={}", shader.display());
        let artifact = out.join(format!("{name}.spv"));
        // Vulkan 1.1 accepts SPIR-V up to 1.3; keeping the shaders at 1.3 avoids
        // SPIR-V 1.6 LocalSizeId, which requires maintenance4.
        run(Command::new(&glslc)
            .args(["--target-env=vulkan1.1", "--target-spv=spv1.3"])
            .arg(&shader)
            .arg("-o")
            .arg(&artifact));
        run(Command::new(&validator)
            .args(["--target-env", "vulkan1.1"])
            .arg(&artifact));
    }
}

fn run(command: &mut Command) {
    let status = command
        .status()
        .unwrap_or_else(|error| panic!("failed to run {command:?}: {error}"));
    assert!(status.success(), "{command:?} returned {status}");
}

fn ndk_clang() -> PathBuf {
    let ndk = env::var_os("ANDROID_NDK_HOME")
        .or_else(|| env::var_os("ANDROID_NDK_ROOT"))
        .map(PathBuf::from)
        .expect("set ANDROID_NDK_HOME to the Android NDK directory");
    let host = env::var("HOST").unwrap_or_default();
    let tag = if host.contains("linux") || cfg!(target_os = "linux") {
        "linux-x86_64"
    } else if host.contains("darwin") || cfg!(target_os = "macos") {
        "darwin-x86_64"
    } else if host.contains("windows") || cfg!(target_os = "windows") {
        "windows-x86_64"
    } else {
        panic!("unsupported host for the Android NDK: {host}");
    };
    let bin = ndk.join("toolchains/llvm/prebuilt").join(tag).join("bin");
    let clang = bin.join(format!("aarch64-linux-android{NATIVE_API}-clang"));
    assert!(clang.is_file(), "missing NDK clang: {}", clang.display());
    clang
}

fn prepare_bootstrap(root: &Path) -> PathBuf {
    let cache = root.join("target/android-bootstrap");
    let script = root.join("scripts/prepare_bootstrap.py");
    let output = Command::new("python3")
        .arg(&script)
        .arg(&cache)
        .output()
        .unwrap_or_else(|error| panic!("failed to run {}: {error}", script.display()));
    assert!(
        output.status.success(),
        "{} failed:\n{}{}",
        script.display(),
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    cache
}

fn link(clang: &Path, output: &Path, inputs: &[PathBuf], extra: &[String]) {
    let mut command = Command::new(clang);
    command.args(NATIVE_CFLAGS);
    command.args(NATIVE_LDFLAGS);
    command.args(extra);
    command.args(inputs);
    command.arg("-o").arg(output);
    let status = command
        .status()
        .unwrap_or_else(|error| panic!("failed to run {command:?}: {error}"));
    assert!(status.success(), "{command:?} returned {status}");
}
