#!/usr/bin/env python3
"""Fetch, trim, re-prefix and verify the Termux bootstrap for the APK build.

The upstream release archive is downloaded from termux-packages, its SHA-256 is
checked, then scripts/trim_bootstrap.py removes pkg/pacman and development
content and re-prefixes it for the Rustermux data directory. The trimmed archive
must match the SHA-256 pinned in android/bootstrap.sha256 and is embedded via
the generated termux-bootstrap-archive.inc .incbin.
"""

import argparse
import importlib.util
from hashlib import sha256
from pathlib import Path
import tempfile
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
RELEASE_ID = "2026.02.12-r1%2Bapt.android-7"
ARCHIVE_NAME = "bootstrap-aarch64.zip"
ARCHIVE_URL = (
    f"https://github.com/termux/termux-packages/releases/download/"
    f"bootstrap-{RELEASE_ID}/{ARCHIVE_NAME}"
)
# Integrity of the upstream download before trimming.
OFFICIAL_SHA256 = "ea2aeba8819e517db711f8c32369e89e7c52cee73e07930ff91185e1ab93f4f3"


def load_trim_module():
    spec = importlib.util.spec_from_file_location(
        "trim_bootstrap", ROOT / "scripts" / "trim_bootstrap.py"
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def digest_bytes(data: bytes) -> str:
    return sha256(data).hexdigest()


def prepare(out_dir: Path) -> Path:
    trim = load_trim_module()
    pin = (ROOT / "android" / "bootstrap.sha256").read_text().strip()
    out_dir.mkdir(parents=True, exist_ok=True)
    archive = out_dir / ARCHIVE_NAME

    if not archive.is_file() or digest_bytes(archive.read_bytes()) != pin:
        print(f"Downloading {ARCHIVE_URL}", flush=True)
        with urlopen(ARCHIVE_URL, timeout=120) as response:
            official = response.read()
        if digest_bytes(official) != OFFICIAL_SHA256:
            raise SystemExit(
                f"Wrong upstream checksum for {ARCHIVE_URL}: expected {OFFICIAL_SHA256}"
            )
        with tempfile.TemporaryDirectory(prefix="bootstrap-") as directory:
            upstream = Path(directory) / "upstream.zip"
            upstream.write_bytes(official)
            trimmed = Path(directory) / ARCHIVE_NAME
            trim.transform(upstream, trimmed)
            staged = Path(directory) / "staged.zip"
            staged.write_bytes(trimmed.read_bytes())
            if digest_bytes(trimmed.read_bytes()) != pin:
                raise SystemExit(
                    "The trimmed bootstrap does not match android/bootstrap.sha256; "
                    "re-run scripts/trim_bootstrap.py and update the pin."
                )
            staged.replace(archive)

    include = out_dir / "termux-bootstrap-archive.inc"
    definition = f'#define TERMUX_BOOTSTRAP_ARCHIVE "{archive.resolve().as_posix()}"\n'
    if not include.is_file() or include.read_text() != definition:
        include.write_text(definition)
    return archive


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out_dir", type=Path, help="cache directory for the archive")
    args = parser.parse_args()
    print(prepare(args.out_dir))


if __name__ == "__main__":
    main()
