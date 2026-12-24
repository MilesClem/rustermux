#!/usr/bin/env python3
"""Read and cross-check the pinned Android, manifest, and Rust build contract."""

import argparse
import tomllib
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
ANDROID = "http://schemas.android.com/apk/res/android"
PACKAGE = "com.termux"
# Production invariants: the package-managed userland runs on Android 14+ and
# keeps the target-28 legacy storage and execution behaviour.
REQUIRED = {"min_sdk": 34, "target_sdk": 28, "native_api": 34, "abi": "arm64-v8a"}


def android_toolchain():
    with (ROOT / "android" / "toolchain.toml").open("rb") as pin_file:
        pins = tomllib.load(pin_file)
    for key, value in REQUIRED.items():
        if pins[key] != value:
            raise SystemExit(f"Android toolchain pin {key} must stay {value!r}")
    # minSdk stays above targetSdk on purpose: the userland relies on the
    # target-28 legacy storage and writable-prefix execution behaviour while the
    # app only installs on Android 14+.
    if max(pins["min_sdk"], pins["target_sdk"]) > pins["compile_sdk"]:
        raise SystemExit("Android SDK pins must not exceed compile_sdk")

    with (ROOT / "app" / "Cargo.toml").open("rb") as app_file:
        package = tomllib.load(app_file)["package"]
    metadata = package["metadata"]["android"]
    if metadata.get("package") != PACKAGE:
        raise SystemExit(f"app/Cargo.toml package must be {PACKAGE}")
    if metadata.get("build_targets") != ["aarch64-linux-android"]:
        raise SystemExit("The Android client requires the ARM64 Rust target")
    sdk = metadata["sdk"]
    if (sdk["min_sdk_version"], sdk["target_sdk_version"]) != (pins["min_sdk"], pins["compile_sdk"]):
        raise SystemExit("app/Cargo.toml sdk metadata disagrees with the toolchain pins")
    for key in ("manifest_override", "java_sources", "resources", "assets"):
        path = (ROOT / "app" / metadata[key]).resolve()
        if not path.exists():
            raise SystemExit(f"app/Cargo.toml metadata path is missing: {metadata[key]}")

    manifest = ElementTree.parse((ROOT / "app" / metadata["manifest_override"]).resolve()).getroot()
    if manifest.get("package") != PACKAGE:
        raise SystemExit("AndroidManifest.xml package disagrees with app/Cargo.toml")
    uses_sdk = manifest.find("uses-sdk")
    if uses_sdk is None or (
        uses_sdk.get(f"{{{ANDROID}}}minSdkVersion"), uses_sdk.get(f"{{{ANDROID}}}targetSdkVersion")
    ) != (str(pins["min_sdk"]), str(pins["target_sdk"])):
        raise SystemExit("AndroidManifest.xml SDK versions disagree with android/toolchain.toml")
    if manifest.get(f"{{{ANDROID}}}compileSdkVersion") != str(pins["compile_sdk"]):
        raise SystemExit("AndroidManifest.xml compileSdkVersion disagrees with android/toolchain.toml")
    if manifest.get(f"{{{ANDROID}}}versionName") != package["version"]:
        raise SystemExit("AndroidManifest.xml versionName disagrees with app/Cargo.toml version")
    return dict(pins, version_code=manifest.get(f"{{{ANDROID}}}versionCode"))


def main():
    pins = android_toolchain()
    with (ROOT / "rust-toolchain.toml").open("rb") as pin_file:
        pins["rust_channel"] = tomllib.load(pin_file)["toolchain"]["channel"]
    with (ROOT / "Cargo.toml").open("rb") as cargo_file:
        pins["rust_version"] = tomllib.load(cargo_file)["workspace"]["package"]["rust-version"]
    if pins["rust_channel"] != pins["rust_version"]:
        raise SystemExit("rust-toolchain.toml channel disagrees with workspace rust-version")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pin", choices=sorted(pins), nargs="+")
    selected = [str(pins[key]) for key in parser.parse_args().pin]
    if any(not value or len(value.split()) != 1 for value in selected):
        parser.error("toolchain pins must be single words")
    print(*selected)


if __name__ == "__main__":
    main()
