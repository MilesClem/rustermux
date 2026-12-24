#!/usr/bin/env python3
"""Check the Android surface, native files, and embedded Bootstrap in a Rustermux APK."""

import argparse
from hashlib import sha256
import os
from pathlib import Path, PurePosixPath
import re
import struct
import subprocess
import tempfile
import tomllib
from zipfile import BadZipFile, ZipFile


ROOT = Path(__file__).resolve().parents[1]
TOOLCHAIN = tomllib.loads((ROOT / "android" / "toolchain.toml").read_text())
ABI = TOOLCHAIN["abi"]
PACKAGE = "dev.milesarch.rustermux"
COMPILE_SDK = TOOLCHAIN["compile_sdk"]
MIN_SDK = TOOLCHAIN["min_sdk"]
TARGET_SDK = TOOLCHAIN["target_sdk"]
NATIVE_API = TOOLCHAIN["native_api"]
BUILD_TOOLS = TOOLCHAIN["build_tools"]
PUBLIC_TEST_CERTIFICATE = "b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1"
APK_SIGNING_MAGIC = b"APK Sig Block 42"
BOOTSTRAP_PIN = ROOT / "android/bootstrap.sha256"
EM_AARCH64 = 183
ET_DYN = 3
PT_LOAD = 1
PT_INTERP = 3
PT_NOTE = 4
PT_GNU_STACK = 0x6474E551
PT_GNU_RELRO = 0x6474E552
PF_X = 1
MIN_LOAD_ALIGNMENT = 16384
API_EXECUTABLE = "libtermux-api-client.so"
# PIE executables shipped under a .so name so Android installs them.
PIE_EXECUTABLES = {API_EXECUTABLE, "libpala.so"}
EXPECTED_LIBRARIES = {
    "librustermux.so",
    "libtermux.so",
    API_EXECUTABLE,
    "libtermux-bootstrap.so",
    "libpala.so",
}
JNI_EXPORTS = {
    "librustermux.so": {
        "Java_dev_milesarch_rustermux_shared_termux_settings_config_NativeConfig_invoke",
        "Java_dev_milesarch_rustermux_shared_termux_shell_am_TermuxAmSocketServer_nativeStart",
        "Java_dev_milesarch_rustermux_shared_termux_shell_am_TermuxAmSocketServer_nativeStatus",
        "Java_dev_milesarch_rustermux_shared_termux_shell_am_TermuxAmSocketServer_nativeStop",
    },
    "libtermux.so": {
        "Java_dev_milesarch_rustermux_process_JNI_" + name for name in (
            "spawn", "spawnWithoutTerminal", "closeMaster", "setPtyWindowSize", "observeExit", "reap", "signal",
        )
    },
    "libtermux-bootstrap.so": {"Java_dev_milesarch_rustermux_app_TermuxInstaller_getZip"},
}
API_WRAPPERS = {
    f"termux-{command}" for command in (
        "battery-status", "clipboard-get", "clipboard-set", "notification",
        "notification-channel", "notification-remove", "share", "storage-get",
        "toast", "vibrate", "volume", "saf-create", "saf-dirs", "saf-ls",
        "saf-managedir", "saf-mkdir", "saf-read", "saf-rm", "saf-stat", "saf-write",
    )
}
DOCUMENT_PROVIDER = "dev.milesarch.rustermux.filepicker.TermuxDocumentsProvider"
EXPECTED_COMPONENTS = {
    "activity": {
        "dev.milesarch.rustermux.api.apis.SAFAPI$SAFActivity",
        "dev.milesarch.rustermux.api.apis.StorageGetAPI$StorageActivity",
    },
    "receiver": {"dev.milesarch.rustermux.app.TermuxOpenReceiver", "dev.milesarch.rustermux.api.TermuxApiReceiver"},
    "provider": {
        DOCUMENT_PROVIDER, "dev.milesarch.rustermux.app.TermuxOpenReceiver$ContentProvider",
        "dev.milesarch.rustermux.api.apis.ShareAPI$ContentProvider",
    },
    "service": {"dev.milesarch.rustermux.app.TermuxService"},
}
PROVIDER_AUTHORITIES = {
    DOCUMENT_PROVIDER: "dev.milesarch.rustermux.documents",
    "dev.milesarch.rustermux.app.TermuxOpenReceiver$ContentProvider": "dev.milesarch.rustermux.files",
    "dev.milesarch.rustermux.api.apis.ShareAPI$ContentProvider": "dev.milesarch.rustermux.api.sharedfiles",
}
FORBIDDEN_MANIFEST_NAMES = {
    "android.intent.action.MAIN", "android.intent.category.LAUNCHER", "android.intent.category.LEANBACK_LAUNCHER",
    "android.app.shortcuts",
}
EXPECTED_PERMISSIONS = {
    "android.permission." + permission for permission in (
        "INTERNET", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE",
        "WAKE_LOCK", "FOREGROUND_SERVICE", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        "SYSTEM_ALERT_WINDOW", "REQUEST_INSTALL_PACKAGES", "POST_NOTIFICATIONS", "VIBRATE",
    )
}
REQUIRED_RESOURCES = {
    "mipmap/ic_launcher", "mipmap/ic_launcher_round", "drawable/ic_foreground",
    "drawable/ic_error_notification", "drawable/ic_service_notification",
    "string/application_name", "string/shared_user_label",
} | {
    f"drawable/ic_{name}_black_24dp" for name in (
        "check_circle", "code", "email", "error", "event_note", "favorite", "file_download", "file_upload",
        "info", "message", "notifications", "play_arrow", "schedule", "star", "sync", "warning",
    )
}
RETIRED_RESOURCES = {"xml/shortcuts", "raw/bell"} | {
    f"drawable/{name}" for name in (
        "current_session", "current_session_black", "session_background_selected",
        "session_background_black_selected", "session_ripple", "session_ripple_black",
        "ic_new_session", "text_select_handle_left_material", "text_select_handle_right_material",
    )
} | {
    f"style/{name}" for name in (
        "Theme.TermuxApp.Platform", "Theme.TermuxApp.DayNight.DarkActionBar",
        "Theme.TermuxApp.DayNight.NoActionBar", "Theme.TermuxActivity.DayNight.NoActionBar",
    )
}
RETIRED_CLASSES = {
    "dev/milesarch/rustermux/app/TermuxActivity", "dev/milesarch/rustermux/app/activities/SettingsActivity",
    "dev/milesarch/rustermux/app/api/file/FileReceiverActivity", "dev/milesarch/rustermux/shared/diagnostics/DiagnosticActivity",
} | {
    "dev/milesarch/rustermux/app/terminal/" + name for name in (
        "Osc52ClipboardConfirmation", "SessionTabs", "TerminalAppearance", "TermuxActivityRootView",
        "TermuxTerminalSessionActivityClient", "TermuxTerminalViewClient", "TermuxTerminalViewClientBase",
    )
} | {"dev/milesarch/rustermux/app/ui/AppIcons", "dev/milesarch/rustermux/app/ui/TerminalScreen"}
FONT_DIRECTORY = "assets/appearance/fonts/"
FONT_HASHES = {
    "HackNerdFontMono-Regular.ttf": "e5aeb58577a8acf2b42083e4a07ce48bd53116fdd868636403cadb5b547351be",
    "JetBrains-Mono.ttf": "3c5fb9d71ef1e2363ba27503f0b80907b34138c31a09c99cb5355171c62bc810",
    "JetBrainsMonoNLNerdFontMono-Regular.ttf": "d9a80146bbf2ff23b187316a3e82ee2a2ceab8220267fe09ac150ca46ab2c3bd",
}
PALETTE_DIRECTORY = "assets/rustermux/palettes/"
PALETTE_FILES = {
    "gruvbox-dark.properties", "gruvbox-light.properties",
} | {
    f"gruvbox-material-{tone}-{contrast}.properties"
    for tone in ("dark", "light") for contrast in ("hard", "medium", "soft")
}
REQUIRED_ASSETS = {
    "assets/rustermux/default-config.toml", "assets/shell/motd.sh", "assets/shell/termux-reload-settings",
} | {
    f"assets/appearance/licenses/{name}" for name in (
        "APPEARANCE-SOURCES.md", "Gruvbox-Material-LICENSE.txt", "Hack-Nerd-Font-LICENSE.md",
        "Hack-Nerd-Font-README.md", "JetBrains-Mono-LICENSE.txt", "JetBrains-Mono.txt",
        "Nerd-Fonts-LICENSE.txt", "Termux-Styling-LICENSE.md",
    )
} | {
    f"assets/termux-api/{name}" for name in (
        "ANDROID-LICENSE.md", "GPL-3.0.txt", "LICENSE", "UPSTREAM.md", "retired-wrappers.sha256",
    )
}


def verify_aarch64(name, binary):
    if binary[:6] != b"\x7fELF\x02\x01":
        raise ValueError(f"{name} is not a 64-bit little-endian ELF")
    if struct.unpack_from("<H", binary, 18)[0] != EM_AARCH64:
        raise ValueError(f"{name} does not target AArch64")



def android_sdk_notes(notes):
    offset = 0
    while offset < len(notes):
        namesz, descsz, kind = struct.unpack_from("<III", notes, offset)
        name_offset = offset + 12
        desc_offset = name_offset + ((namesz + 3) & ~3)
        offset = desc_offset + ((descsz + 3) & ~3)
        if offset > len(notes):
            raise ValueError("Invalid ELF note bounds")
        if kind == 1 and notes[name_offset:name_offset + namesz] == b"Android\0" and descsz >= 4:
            yield struct.unpack_from("<I", notes, desc_offset)[0]


def verify_elf(name, binary, *, native_api=None, executable=False):
    verify_aarch64(name, binary)
    table_offset = struct.unpack_from("<Q", binary, 32)[0]
    entry_size, entry_count = struct.unpack_from("<HH", binary, 54)
    if entry_size != 56 or table_offset + entry_size * entry_count > len(binary):
        raise ValueError(f"{name} has an invalid ELF program header table")

    load_count = 0
    interpreters = []
    sdk_notes = []
    stack_flags = []
    relro = False
    for offset in range(table_offset, table_offset + entry_size * entry_count, entry_size):
        segment_type, flags, file_offset, virtual_address, _, file_size, _, alignment = (
            struct.unpack_from("<II6Q", binary, offset)
        )
        if segment_type == PT_LOAD:
            load_count += 1
            if alignment < MIN_LOAD_ALIGNMENT or (
                virtual_address - file_offset
            ) % MIN_LOAD_ALIGNMENT:
                raise ValueError(f"{name} has a load segment incompatible with 16 KiB pages")
        elif native_api is not None:
            if segment_type in (PT_INTERP, PT_NOTE) and file_offset + file_size > len(binary):
                raise ValueError(f"{name} has an ELF segment outside the file")
            if segment_type == PT_INTERP:
                interpreters.append(binary[file_offset:file_offset + file_size])
            elif segment_type == PT_NOTE:
                sdk_notes.extend(android_sdk_notes(binary[file_offset:file_offset + file_size]))
            elif segment_type == PT_GNU_STACK:
                stack_flags.append(flags)
            elif segment_type == PT_GNU_RELRO:
                relro = True
    if load_count == 0:
        raise ValueError(f"{name} has no ELF load segments")
    if native_api is not None:
        if sdk_notes != [native_api]:
            raise ValueError(f"{name} must declare Android native API {native_api}, found {sdk_notes}")
        if struct.unpack_from("<H", binary, 16)[0] != ET_DYN:
            raise ValueError(f"{name} must be a shared object or a PIE executable")
        if not stack_flags or any(flags & PF_X for flags in stack_flags) or not relro:
            raise ValueError(f"{name} requires a non-executable stack and RELRO")
        expected_interpreters = [b"/system/bin/linker64\0"] if executable else []
        if interpreters != expected_interpreters:
            raise ValueError(f"{name} has an unexpected Android ELF interpreter")
        if executable and not struct.unpack_from("<Q", binary, 24)[0]:
            raise ValueError(f"{name} has no executable entry point")


def verify_jni_exports(name, binary, expected):
    section_offset = struct.unpack_from("<Q", binary, 40)[0]
    entry_size, entry_count = struct.unpack_from("<HH", binary, 58)
    if entry_size != 64 or section_offset + entry_size * entry_count > len(binary):
        raise ValueError(f"{name} has an invalid ELF section header table")

    def read_section(index):
        return struct.unpack_from("<IIQQQQIIQQ", binary, section_offset + entry_size * index)

    exports = set()
    for index in range(entry_count):
        _, kind, _, _, offset, size, link, _, _, symbol_size = read_section(index)
        if kind != 11:  # SHT_DYNSYM
            continue
        if symbol_size != 24 or size % symbol_size or link >= entry_count or offset + size > len(binary):
            raise ValueError(f"{name} has an invalid dynamic symbol table")
        _, string_kind, _, _, string_offset, string_size, *_ = read_section(link)
        if string_kind != 3 or string_offset + string_size > len(binary):
            raise ValueError(f"{name} has an invalid dynamic symbol string table")
        strings = binary[string_offset:string_offset + string_size]
        for cursor in range(offset, offset + size, symbol_size):
            start, info, visibility, section, _, _ = struct.unpack_from("<IBBHQQ", binary, cursor)
            if section == 0 or (info >> 4) not in (1, 2) or (visibility & 3) not in (0, 3):
                continue
            end = strings.find(b"\0", start)
            if end == -1:
                raise ValueError(f"{name} has an invalid dynamic symbol name")
            symbol = strings[start:end]
            if symbol.startswith((b"Java_", b"JNI_")):
                exports.add(symbol.decode("ascii"))

    if exports != expected:
        raise ValueError(f"{name} JNI exports changed: {', '.join(sorted(exports ^ expected))}")


def verify_manifest(apk_path, build_tools):
    badging = subprocess.check_output(
        [build_tools / "aapt2", "dump", "badging", apk_path], text=True
    ).splitlines()
    package = re.fullmatch(r"package: name='([^']+)'.*", badging[0]) if badging else None
    if package is None or package.group(1) != PACKAGE:
        raise ValueError(f"APK package must be {PACKAGE}")
    if f"compileSdkVersion='{COMPILE_SDK}'" not in badging[0]:
        raise ValueError(f"APK must declare compile SDK {COMPILE_SDK}")
    if any(line.startswith("launchable-activity:") for line in badging):
        raise ValueError("Headless APK must have no launchable activity")
    if f"minSdkVersion:'{MIN_SDK}'" not in badging or f"targetSdkVersion:'{TARGET_SDK}'" not in badging:
        raise ValueError(f"APK must declare minimum SDK {MIN_SDK} and target SDK {TARGET_SDK}")
    if [line.strip() for line in badging if line.startswith("native-code:")] != [
        f"native-code: '{ABI}'"
    ]:
        raise ValueError(f"APK must declare only the {ABI} ABI")
    if "application-debuggable" in badging:
        raise ValueError("APK is debuggable")
    permissions = {
        match.group(1) for line in badging
        if (match := re.match(r"uses-permission(?:-sdk-\d+)?: name='([^']+)'", line))
    }
    unexpected = sorted(permissions - EXPECTED_PERMISSIONS)
    missing = sorted(EXPECTED_PERMISSIONS - permissions)
    if unexpected or missing:
        raise ValueError(f"APK permissions changed (unexpected: {unexpected}, missing: {missing})")
    print(f"Verified {PACKAGE}, minimum SDK {MIN_SDK}, target SDK {TARGET_SDK}, and a non-debuggable manifest")


def manifest_nodes(lines):
    ancestors = []
    for index, line in enumerate(lines):
        element = re.match(r"^( +)E: (\S+)", line)
        if element is None:
            continue
        depth = len(element.group(1))
        while ancestors and ancestors[-1][0] >= depth:
            ancestors.pop()
        indent = " " * (depth + 2)
        attrs = {}
        for attribute in lines[index + 1:]:
            if not attribute.startswith(indent + "A: "):
                break
            match = re.match(
                r'\s+A: http://schemas.android.com/apk/res/android:(\w+)\([^)]*\)=("[^"]*"|\S+)', attribute
            )
            if match:
                attrs[match.group(1)] = match.group(2).strip('"')
        kind = element.group(2)
        yield kind, attrs, tuple((parent_kind, parent_name) for _, parent_kind, parent_name in ancestors)
        ancestors.append((depth, kind, attrs.get("name")))


def verify_headless_manifest(apk_path, build_tools, resources):
    lines = subprocess.check_output(
        [build_tools / "aapt2", "dump", "xmltree", apk_path, "--file", "AndroidManifest.xml"], text=True
    ).splitlines()
    nodes = list(manifest_nodes(lines))
    manifest = [attrs for kind, attrs, _ in nodes if kind == "manifest"]
    application = [attrs for kind, attrs, _ in nodes if kind == "application"]
    if len(manifest) != 1 or any(manifest[0].get(key) != value for key, value in {
        "installLocation": "1", "sharedUserId": PACKAGE, "sharedUserMaxSdkVersion": "32",
        "sharedUserLabel": resources["string/shared_user_label"],
    }.items()):
        raise ValueError("APK must preserve internal installation and shared-UID migration identity")
    if len(application) != 1 or any(application[0].get(key) != value for key, value in {
        "name": "dev.milesarch.rustermux.app.TermuxApplication", "allowBackup": "false", "requestLegacyExternalStorage": "true",
        "extractNativeLibs": "true",
        "icon": resources["mipmap/ic_launcher"], "roundIcon": resources["mipmap/ic_launcher_round"],
        "label": resources["string/application_name"],
    }.items()) or "theme" in application[0]:
        raise ValueError("APK application identity, storage, or native extraction settings changed")
    if not any(kind == "uses-feature" and attrs == {"name": "android.hardware.touchscreen", "required": "false"}
               for kind, attrs, _ in nodes):
        raise ValueError("APK must retain optional touchscreen support")
    if not any(kind == "uses-feature" and attrs.get("name") == "android.hardware.vulkan.version"
               and attrs.get("version") in ("0x00401000", "4198400")
               and attrs.get("required") == "true"
               for kind, attrs, _ in nodes):
        raise ValueError("APK must require Vulkan 1.1")

    components = {kind: {} for kind in EXPECTED_COMPONENTS}
    for kind, attrs, ancestors in nodes:
        name = attrs.get("name")
        if kind == "activity-alias" or name in FORBIDDEN_MANIFEST_NAMES:
            raise ValueError("Headless APK retains a launcher or shortcut declaration")
        if kind in components:
            if (name is None or name in components[kind] or not ancestors
                    or ancestors[-1] != ("application", "dev.milesarch.rustermux.app.TermuxApplication")):
                raise ValueError(f"APK has an invalid or duplicate {kind} declaration")
            components[kind][name] = attrs
    for kind, expected in EXPECTED_COMPONENTS.items():
        if components[kind].keys() != expected:
            changed = ", ".join(sorted(components[kind].keys() ^ expected))
            raise ValueError(f"Unexpected APK {kind} changes: {changed}")
        for name, attrs in components[kind].items():
            if attrs.get("exported") != ("true" if name == DOCUMENT_PROVIDER else "false"):
                raise ValueError(f"Unexpected Android component export policy: {name}")
    for name, authority in PROVIDER_AUTHORITIES.items():
        provider = components["provider"][name]
        if provider.get("authorities") != authority or provider.get("grantUriPermissions") != "true":
            raise ValueError(f"APK provider must preserve its authority and per-URI grants: {name}")
    if (components["provider"][DOCUMENT_PROVIDER].get("permission") != "android.permission.MANAGE_DOCUMENTS"
            or not any(kind == "action" and attrs.get("name") == "android.content.action.DOCUMENTS_PROVIDER"
                       and ancestors[-2:] == (("provider", DOCUMENT_PROVIDER), ("intent-filter", None))
                       for kind, attrs, ancestors in nodes)):
        raise ValueError("The exported documents provider must retain its platform registration and MANAGE_DOCUMENTS")
    # Framework resource android:style/Theme.Translucent.NoTitleBar.
    if any(attrs.get("excludeFromRecents") != "true" or attrs.get("theme") != "@0x01030010"
           for attrs in components["activity"].values()):
        raise ValueError("Private document pickers must preserve their platform themes and task behavior")


def verify_headless_resources(apk, apk_path, build_tools):
    resources = subprocess.check_output([build_tools / "aapt2", "dump", "resources", apk_path], text=True)
    identifiers = {name: "@" + identifier for identifier, name in
                   re.findall(r"^\s+resource\s+(0x[\da-f]+) (\S+/\S+)", resources, re.M)}
    missing = REQUIRED_RESOURCES - identifiers.keys()
    retired = RETIRED_RESOURCES & identifiers.keys()
    if missing or retired:
        raise ValueError(f"APK resource boundary changed (missing: {sorted(missing)}, retired: {sorted(retired)})")

    entries = set(apk.namelist())
    if missing := REQUIRED_ASSETS - entries:
        raise ValueError(f"APK is missing required assets: {', '.join(sorted(missing))}")
    for directory, expected in ((FONT_DIRECTORY, FONT_HASHES.keys()), (PALETTE_DIRECTORY, PALETTE_FILES)):
        actual = {entry[len(directory):] for entry in entries if entry.startswith(directory) and not entry.endswith("/")}
        if actual != expected:
            raise ValueError(f"APK assets changed in {directory}: {', '.join(sorted(actual ^ expected))}")
    for name, checksum in FONT_HASHES.items():
        if sha256(apk.read(FONT_DIRECTORY + name)).hexdigest() != checksum:
            raise ValueError(f"APK bundled font does not match its pinned SHA-256: {name}")
    return identifiers


def verify_headless_dex(apk, build_tools):
    dex_entries = [entry for entry in apk.namelist() if re.fullmatch(r"classes(?:\d+)?\.dex", entry)]
    if not dex_entries:
        raise ValueError("APK contains no application DEX files")
    required_backend = {
        "dev/milesarch/rustermux/app/TermuxService$LocalBinder",
        "dev/milesarch/rustermux/app/TermuxService$SessionObserver",
        "dev/milesarch/rustermux/app/terminal/SessionRegistry$SessionInfo",
        "dev/milesarch/rustermux/terminal/TerminalViewport",
    }
    with tempfile.TemporaryDirectory(prefix="rustermux-dex-") as temporary:
        for entry in dex_entries:
            dex = Path(temporary) / entry
            dex.write_bytes(apk.read(entry))
            dump = subprocess.check_output([build_tools / "dexdump", dex], text=True)
            descriptors = re.findall(r"^\s*Class descriptor\s+: 'L([^']+);'$", dump, re.M)
            if not descriptors:
                raise ValueError(f"Cannot read class definitions in {entry}")
            required_backend.difference_update(descriptors)
            for descriptor in descriptors:
                if descriptor.startswith("dev/milesarch/rustermux/view/") or descriptor.split("$", 1)[0] in RETIRED_CLASSES:
                    raise ValueError(f"APK retains a retired Java frontend class: {descriptor}")
    if required_backend:
        raise ValueError(f"APK is missing frontend-independent backend types: {', '.join(sorted(required_backend))}")


def verify_surface(apk, apk_path, build_tools):
    wrapper_dir = "assets/termux-api/bin/"
    wrappers = {entry[len(wrapper_dir):] for entry in apk.namelist() if entry.startswith(wrapper_dir) and not entry.endswith("/")}
    if wrappers != API_WRAPPERS:
        raise ValueError(f"Unexpected bundled API wrapper changes: {', '.join(sorted(wrappers ^ API_WRAPPERS))}")
    resources = verify_headless_resources(apk, apk_path, build_tools)
    verify_headless_manifest(apk_path, build_tools, resources)
    verify_headless_dex(apk, build_tools)
    print(f"Verified {len(wrappers)} API wrappers, retained Android bridges, and headless APK boundaries")


def verify_signature(apk, apk_path, build_tools, allow_debug_signature):
    has_jar_signature = any(
        entry.startswith("META-INF/") and entry.upper().endswith((".RSA", ".DSA", ".EC", ".SF"))
        for entry in apk.namelist()
    )
    apk.fp.seek(apk.start_dir - len(APK_SIGNING_MAGIC))
    has_apk_signature = apk.fp.read(len(APK_SIGNING_MAGIC)) == APK_SIGNING_MAGIC
    if not (has_jar_signature or has_apk_signature):
        print("Unsigned Release APK")
        return
    signers = subprocess.check_output(
        [build_tools / "apksigner", "verify", "--print-certs", apk_path], text=True
    )
    debug_signed = "CN=Android Debug" in signers or PUBLIC_TEST_CERTIFICATE in signers.lower()
    if debug_signed and not allow_debug_signature:
        raise ValueError("APK is signed with an unsupported debug or public test certificate")
    print("Verified debug APK signature" if debug_signed else "Verified Release APK signature")


def verify_apk(apk_path, bootstrap_path, build_tools, allow_debug_signature=False):
    subprocess.run([build_tools / "zipalign", "-c", "-P", "16", "4", apk_path], check=True)
    verify_manifest(apk_path, build_tools)
    bootstrap = bootstrap_path.read_bytes()
    if sha256(bootstrap).hexdigest() != BOOTSTRAP_PIN.read_text().strip():
        raise ValueError("The bootstrap archive does not match the pinned SHA-256")
    bootstrap_elfs = 0
    with ZipFile(bootstrap_path) as archive:
        archive.getinfo("bin/bash")
        for entry in archive.infolist():
            with archive.open(entry) as file:
                header = file.read(4)
                if header == b"\x7fELF" or entry.filename == "bin/bash":
                    verify_elf(f"bootstrap {entry.filename}", header + file.read())
                    bootstrap_elfs += 1

    with ZipFile(apk_path) as apk:
        verify_surface(apk, apk_path, build_tools)
        libraries = set()
        for entry in apk.infolist():
            parts = PurePosixPath(entry.filename).parts
            if entry.is_dir() or not parts:
                continue
            if parts[0] != "lib":
                with apk.open(entry) as file:
                    if file.read(4) == b"\x7fELF":
                        raise ValueError(f"Unexpected ELF file outside lib/: {entry.filename}")
                continue
            if len(parts) != 3 or parts[1] != ABI or parts[2] in libraries:
                raise ValueError(f"Unexpected APK native entry {entry.filename}")
            library = parts[2]
            libraries.add(library)
            binary = apk.read(entry)
            verify_elf(entry.filename, binary, native_api=NATIVE_API, executable=library in PIE_EXECUTABLES)
            if library in JNI_EXPORTS:
                verify_jni_exports(entry.filename, binary, JNI_EXPORTS[library])
            if library == "libtermux-bootstrap.so" and binary.count(bootstrap) != 1:
                raise ValueError("The bootstrap library must contain one copy of the AArch64 archive")

        if libraries != EXPECTED_LIBRARIES:
            raise ValueError(f"APK native libraries changed: {', '.join(sorted(libraries ^ EXPECTED_LIBRARIES))}")
        verify_signature(apk, apk_path, build_tools, allow_debug_signature)
    print(
        f"Verified {len(libraries)} AArch64 APK libraries and "
        f"{bootstrap_elfs} AArch64 ELF files in its embedded bootstrap"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument(
        "--bootstrap", type=Path, default=Path("target/android-bootstrap/bootstrap-aarch64.zip")
    )
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    parser.add_argument(
        "--build-tools", type=Path,
        default=Path(sdk) / "build-tools" / BUILD_TOOLS if sdk else None,
    )
    parser.add_argument(
        "--allow-debug-signature", action="store_true",
        help="accept the Android debug certificate used by cargo-apk2 debug packages",
    )
    args = parser.parse_args()
    if args.build_tools is None:
        parser.error("set ANDROID_HOME or pass --build-tools")
    try:
        verify_apk(args.apk, args.bootstrap, args.build_tools, args.allow_debug_signature)
    except (BadZipFile, OSError, ValueError, KeyError, struct.error, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
