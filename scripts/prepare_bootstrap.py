#!/usr/bin/env python3
"""Fetch and verify the pinned Termux bootstrap archive for the APK build.

The release archive is downloaded from the termux/termux-packages release named
in RELEASE_ID and must match the SHA-256 pinned in android/bootstrap.sha256.
The generated termux-bootstrap-archive.inc feeds the .incbin in
android/cpp/termux-bootstrap-zip.S.
"""

import argparse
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


def digest(path: Path) -> str:
    result = sha256()
    with path.open("rb") as file:
        for chunk in iter(lambda: file.read(1 << 20), b""):
            result.update(chunk)
    return result.hexdigest()


def prepare(out_dir: Path) -> Path:
    pin = (ROOT / "android" / "bootstrap.sha256").read_text().strip()
    out_dir.mkdir(parents=True, exist_ok=True)
    archive = out_dir / ARCHIVE_NAME
    if not archive.is_file() or digest(archive) != pin:
        print(f"Downloading {ARCHIVE_URL}", flush=True)
        with urlopen(ARCHIVE_URL, timeout=120) as response:
            data = response.read()
        actual = sha256(data).hexdigest()
        if actual != pin:
            raise SystemExit(
                f"Wrong checksum for {ARCHIVE_URL}: expected {pin}, got {actual}"
            )
        with tempfile.NamedTemporaryFile(dir=out_dir, delete=False) as temporary:
            temporary.write(data)
            staged = Path(temporary.name)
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
