#!/usr/bin/env bash
# Build the Rustermux APK with cargo-apk2 and cargo-ndk's NDK wiring only.
#
# Usage: scripts/build-apk.sh [check|debug|release]
#
#   check    Clippy the app crate for the Android target through the NDK driver.
#   debug    Package a debuggable-signature APK into target/debug/apk/rustermux.apk.
#   release  Package and sign a Release APK into dist/rustermux-arm64-release.apk.
#
# Release signing uses the same four variables as before (all or none):
# RUSTERMUX_KEYSTORE, RUSTERMUX_KEYSTORE_PASSWORD, RUSTERMUX_KEY_ALIAS,
# RUSTERMUX_KEY_PASSWORD. cargo-apk2 itself takes a single key alias, so the
# packaged APK is built against an ephemeral keystore and then signed with
# apksigner using the supplied alias and key password.

set -euo pipefail

repo_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd -- "$repo_dir"

: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}"
: "${JAVA_HOME:?Set JAVA_HOME to the JDK directory}"

toolchain="$(python3 scripts/native_toolchain.py build_tools ndk abi min_sdk)"
read -r build_tools ndk_version android_abi min_sdk <<< "$toolchain"

# The pinned NDK under the SDK directory wins over inherited ANDROID_NDK_*
# variables: hosted runners preinstall another NDK and export it globally.
pinned_ndk="$ANDROID_HOME/ndk/$ndk_version"
if [ -d "$pinned_ndk" ]; then
    ANDROID_NDK_HOME="$pinned_ndk"
else
    ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
fi
if [ -z "$ANDROID_NDK_HOME" ] || [ ! -d "$ANDROID_NDK_HOME" ]; then
    echo "Missing Android NDK $ndk_version. Install it into $pinned_ndk or set ANDROID_NDK_HOME." >&2
    exit 1
fi
installed_ndk="$(sed -n 's/^Pkg.Revision[[:space:]]*=[[:space:]]*//p' "$ANDROID_NDK_HOME/source.properties" 2>/dev/null || true)"
if [ -n "$installed_ndk" ] && [ "$installed_ndk" != "$ndk_version" ]; then
    echo "Android NDK revision mismatch: $ANDROID_NDK_HOME is $installed_ndk, android/toolchain.toml pins $ndk_version." >&2
    exit 1
fi
export ANDROID_NDK_HOME ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
echo "Using Android NDK $ndk_version at $ANDROID_NDK_HOME"
python3 scripts/native_toolchain.py --ndk-dir "$ANDROID_NDK_HOME" \
    --platforms-dir "$ANDROID_HOME/platforms" build_tools >/dev/null
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/build-tools/$build_tools:$PATH"

case "${1:-debug}" in
    check)
        # `cargo apk2 --` runs any cargo subcommand with the NDK toolchain
        # environment that cargo-ndk would otherwise provide.
        (cd app && cargo apk2 -- clippy --locked --all-targets -- -D warnings)
        exit
        ;;
    debug)
        profile=debug
        build_args=(--lib)
        ;;
    release)
        profile=release
        build_args=(--lib --release)
        ;;
    *)
        echo "Usage: $0 [check|debug|release]" >&2
        exit 2
        ;;
esac

target_dir="$(cargo metadata --locked --format-version 1 --no-deps | python3 -c 'import json, sys; print(json.load(sys.stdin)["target_directory"])')"

# Build the pala package manager and stage it as a native library so the APK
# installs it next to the API client; TermuxApiCommands publishes it to
# $PREFIX/bin/pala. Match the production native API 34.
if [ "$profile" = release ]; then
    # touch forces a relink so the ANDROID_API=34 .note.android lands even when
    # only the environment changed.
    touch crates/pala-cli/src/main.rs
    ANDROID_API=34 cargo build -p pala-cli --target aarch64-linux-android --release --locked
else
    touch crates/pala-cli/src/main.rs
    ANDROID_API=34 cargo build -p pala-cli --target aarch64-linux-android --locked
fi
mkdir -p app/native-libs/arm64-v8a
cp "$target_dir/aarch64-linux-android/$profile/pala" app/native-libs/arm64-v8a/libpala.so

signing_vars=(RUSTERMUX_KEYSTORE RUSTERMUX_KEYSTORE_PASSWORD RUSTERMUX_KEY_ALIAS RUSTERMUX_KEY_PASSWORD)
if [ "$profile" = release ]; then
    supplied=()
    for name in "${signing_vars[@]}"; do [ -n "${!name:-}" ] && supplied+=("$name"); done
    if [ "${#supplied[@]}" -ne "${#signing_vars[@]}" ]; then
        missing=()
        for name in "${signing_vars[@]}"; do [ -n "${!name:-}" ] || missing+=("$name"); done
        echo "Incomplete private release signing configuration. Missing: ${missing[*]}" >&2
        exit 1
    fi
    if [ ! -f "$RUSTERMUX_KEYSTORE" ]; then
        echo "Release keystore is missing: $RUSTERMUX_KEYSTORE" >&2
        exit 1
    fi
    # cargo-apk2 always signs the release profile and only accepts a keystore
    # path plus one password, so package with an ephemeral key and re-sign the
    # verified artifact with the configured alias and key password below.
    signing_dir="$(mktemp -d)"
    trap 'rm -rf -- "$signing_dir"' EXIT
    keytool -genkeypair -keystore "$signing_dir/package.p12" -storetype PKCS12 \
        -storepass package-only -keypass package-only -alias package -keyalg RSA \
        -keysize 2048 -validity 1 -dname "CN=packaging intermediary" >/dev/null 2>&1
    export CARGO_APK_RELEASE_KEYSTORE="$signing_dir/package.p12"
    export CARGO_APK_RELEASE_KEYSTORE_PASSWORD=package-only
fi

(
    # cargo-apk2 selects the newest SDK build-tools directory, independent of
    # PATH. Expose only the pinned build-tools and the installed platforms.
    sdk_dir="$(cd -- "$ANDROID_HOME" && pwd -P)"
    sdk_view="$(mktemp -d)"
    trap 'rm -rf -- "$sdk_view"' EXIT
    mkdir "$sdk_view/build-tools"
    ln -s "$sdk_dir/build-tools/$build_tools" "$sdk_view/build-tools/$build_tools"
    ln -s "$sdk_dir/platforms" "$sdk_view/platforms"
    export ANDROID_HOME="$sdk_view" ANDROID_SDK_ROOT="$sdk_view"
    if [ -n "${ANDROID_NDK_HOME:-}" ]; then export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"; fi
    cd app
    cargo apk2 build "${build_args[@]}"
)

apk="$target_dir/$profile/apk/rustermux.apk"
if [ "$profile" = release ]; then
    final_dir="$repo_dir/dist"
    mkdir -p "$final_dir"
    final="$final_dir/rustermux-arm64-release.apk"
    apksigner sign --ks "$RUSTERMUX_KEYSTORE" \
        --ks-key-alias "$RUSTERMUX_KEY_ALIAS" \
        --ks-pass "pass:$RUSTERMUX_KEYSTORE_PASSWORD" \
        --key-pass "pass:$RUSTERMUX_KEY_PASSWORD" \
        --v4-signing-enabled false \
        --in "$apk" --out "$final"
    apk="$final"
fi

verify_args=("$apk" --bootstrap "$target_dir/android-bootstrap/bootstrap-aarch64.zip")
if [ "$profile" = debug ]; then verify_args+=(--allow-debug-signature); fi
python3 scripts/verify_apk.py "${verify_args[@]}"
