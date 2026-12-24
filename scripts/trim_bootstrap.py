#!/usr/bin/env python3
"""Trim and re-prefix the upstream Termux bootstrap for Rustermux.

The upstream archive hardcodes ``/data/data/com.termux`` in ELF RUNPATHs, shell
shebangs, the SYMLINKS manifest and configuration files. Rustermux installs at
``/data/data/dev.milesarch.rustermux``, so this script:

* removes ``pkg`` and its package-manager selection/switch helpers,
* removes the unused pacman backend and development/documentation content, and
* re-prefixes text files and rewrites the absolute ELF RUNPATH/RPATH to the
  relative ``$ORIGIN/../lib`` (shorter, so it fits in the existing DT_STRTAB).

apt/dpkg are removed; ``pala`` (packaged in the APK as ``libpala.so``) is the
package manager and installs to ``$PREFIX/bin/pala`` on first launch.
"""

import argparse
import hashlib
import io
import struct
import zipfile
from pathlib import Path

OLD_PREFIX = b"/data/data/com.termux"
NEW_PREFIX = b"/data/data/dev.milesarch.rustermux"
OLD_RPATH = b"/data/data/com.termux/files/usr/lib"
NEW_RPATH = b"$ORIGIN/../lib"

# Exact file paths or directory prefixes (with trailing slash) to drop.
REMOVE = [
    "bin/pkg",
    "bin/termux-setup-package-manager",
    "bin/termux-change-repo",
    "etc/termux/mirrors/",
    "share/pacman/",
    "share/termux-keyring/termux-pacman.gpg",
    "include/",
    "lib/pkgconfig/",
    "lib/cmake/",
    "share/man/",
    "share/doc/",
    "share/info/",
    "share/gtk-doc/",
    "share/aclocal/",
    "libexec/telnetd",
    "libexec/syslogd",
    "libexec/inetd",
    "libexec/tftpd",
    "libexec/rmt",
    # apt and dpkg are replaced by pala.
    "bin/apt",
    "bin/apt-get",
    "bin/apt-cache",
    "bin/apt-config",
    "bin/apt-mark",
    "bin/apt-key",
    "bin/dpkg",
    "bin/dpkg-query",
    "bin/dpkg-deb",
    "bin/dpkg-split",
    "bin/dpkg-trigger",
    "bin/dpkg-divert",
    "bin/dpkg-realpath",
    "bin/dpkg-fsys-usrunmess",
    "bin/dpkg-buildapi",
    "bin/dpkg-buildtree",
    "lib/libapt-pkg.so",
    "lib/libapt-private.so",
    "lib/apt/",
    "etc/apt/",
    "share/termux-keyring/",
]


def should_remove(name: str) -> bool:
    for prefix in REMOVE:
        if prefix.endswith("/"):
            if name.startswith(prefix):
                return True
        elif name == prefix:
            return True
    if name.startswith("lib/") and (name.endswith(".a") or name.endswith(".la")):
        return True
    return False


def is_binary(data: bytes) -> bool:
    return b"\0" in data[:4096]


def load_segments(data: bytes):
    """Return PT_LOAD segments as (vaddr, filesz, file_off)."""
    phoff = struct.unpack_from("<Q", data, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 54)
    segments = []
    for i in range(phnum):
        off = phoff + i * phentsize
        ptype, _, foff, vaddr, _, filesz, _, _ = struct.unpack_from("<IIQQQQQQ", data, off)
        if ptype == 1:  # PT_LOAD
            segments.append((vaddr, filesz, foff))
    return segments


def vaddr_to_off(segments, vaddr: int) -> int | None:
    for seg_vaddr, seg_size, seg_off in segments:
        if seg_vaddr <= vaddr < seg_vaddr + seg_size:
            return seg_off + (vaddr - seg_vaddr)
    return None


def rewrite_rpath(path: bytes):
    """Return a re-prefixed RPATH/RUNPATH, or None when unchanged."""
    if path == OLD_RPATH:
        return NEW_RPATH
    if b":" not in path:
        return None
    parts = path.split(b":")
    changed = False
    deduped = []
    seen = set()
    for part in parts:
        if part == OLD_RPATH:
            part = NEW_RPATH
            changed = True
        if part not in seen:
            seen.add(part)
            deduped.append(part)
    if changed:
        return b":".join(deduped)
    return None


def patch_runpath(data: bytes) -> bytes:
    """Rewrite the absolute Termux RUNPATH/RPATH to ``$ORIGIN/../lib``."""
    if data[:4] != b"\x7fELF" or data[4] != 2:  # ELF64 little-endian
        return data

    segments = load_segments(data)
    phoff = struct.unpack_from("<Q", data, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 54)
    dyn_off = dyn_size = None
    for i in range(phnum):
        off = phoff + i * phentsize
        ptype, _, foff, _, _, filesz, _, _ = struct.unpack_from("<IIQQQQQQ", data, off)
        if ptype == 2:  # PT_DYNAMIC
            dyn_off, dyn_size = foff, filesz
    if dyn_off is None:
        return data

    strtab_vaddr = None
    entries = []
    for i in range(0, dyn_size, 16):
        tag, val = struct.unpack_from("<QQ", data, dyn_off + i)
        if tag == 0:
            break
        entries.append((tag, val))
        if tag == 5:  # DT_STRTAB
            strtab_vaddr = val

    if strtab_vaddr is None:
        return data
    strtab_off = vaddr_to_off(segments, strtab_vaddr)
    if strtab_off is None:
        return data

    out = bytearray(data)
    for tag, val in entries:
        if tag not in (15, 29):  # DT_RPATH, DT_RUNPATH
            continue
        end = out.find(b"\0", strtab_off + val)
        if end < 0:
            continue
        old = bytes(out[strtab_off + val:end])
        new = rewrite_rpath(old)
        if new is None:
            continue
        assert len(new) <= len(old)
        out[strtab_off + val:strtab_off + val + len(new)] = new
        out[strtab_off + val + len(new):end] = b"\0" * (end - strtab_off - val - len(new))
    return bytes(out)


def transform(in_zip: Path, out_zip: Path) -> dict:
    removed = 0
    patched_text = 0
    patched_elf = 0
    kept = 0

    with zipfile.ZipFile(in_zip) as src, zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as dst:
        for info in src.infolist():
            name = info.filename
            if should_remove(name):
                removed += 1
                continue
            data = src.read(info.filename)
            if name == "SYMLINKS.txt" or (not is_binary(data) and data[:4] != b"\x7fELF"):
                updated = data.replace(OLD_PREFIX, NEW_PREFIX)
                # The second stage no longer depends on dpkg --version.
                updated = updated.replace(
                    b'dpkg_version=$(dpkg --version | head -n 1 | sed -E \'s/.*version ([^ ]+) .*/\\1/\')',
                    b'dpkg_version="1.22.6-pala"',
                )
                if updated != data:
                    patched_text += 1
                    data = updated
            elif data[:4] == b"\x7fELF":
                updated = patch_runpath(data)
                if updated != data:
                    patched_elf += 1
                    data = updated
            dst.writestr(info, data)
            kept += 1

    return {"removed": removed, "patched_text": patched_text, "patched_elf": patched_elf, "kept": kept}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as file:
        for chunk in iter(lambda: file.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("in_zip", type=Path)
    parser.add_argument("out_zip", type=Path)
    args = parser.parse_args()
    args.out_zip.parent.mkdir(parents=True, exist_ok=True)
    result = transform(args.in_zip, args.out_zip)
    print(f"trimmed {args.in_zip.name}: removed={result['removed']} "
          f"patched_text={result['patched_text']} patched_elf={result['patched_elf']} "
          f"kept={result['kept']}")
    print(f"{args.out_zip.name} sha256={sha256(args.out_zip)}")


if __name__ == "__main__":
    main()
