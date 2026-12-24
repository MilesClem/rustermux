# pala — Rust package manager for Rustermux

`pala` is the replacement for `apt`/`dpkg` and the removed `pkg` wrapper. Its
architecture follows Arch Linux's `paru`: a Rust core for repository and
package parsing plus a user-facing frontend (the "nala-like" layer), while the
local Termux semantics replace `pacman`/`makepkg`.

Unlike `paru`, which delegates repository operations to `pacman`, `pala` does
not call `apt` or `dpkg`. It parses the repository index and `.deb` packages
itself, resolves dependencies in Rust, and unpacks `data.tar.*` directly.

## Goals

1. Parse the Termux apt repository (deb822 `Packages` + `Release`/`InRelease`).
2. Parse `.deb` packages (ar archive → `control.tar.*` + `data.tar.*`).
3. Resolve dependencies with the Debian version and relation semantics.
4. Unpack packages and maintain a local database without `dpkg`.
5. Provide a nala-style frontend (grouped transaction preview, progress,
   colored output, interactive search) and keep a `pkg`-compatible CLI surface.
6. Remove `apt`/`dpkg` from the bootstrap entirely — **done**; `pala` ships in the APK.

## Non-goals

- No `apt`/`libapt-pkg`, no `dpkg`, no `pacman` code at runtime.
- No network signature verification reimplementation at first; reuse
  `termux-keyring` and GnuPG-shaped verification when it lands.

## Repository model

The upstream Termux repository is a standard Debian-style repository:

```
etc/apt/sources.list      # deb https://packages-cf.termux.dev/apt/termux-main stable main
dists/stable/main/
  binary-aarch64/
    Packages              # deb822 index (possibly Packages.xz/Packages.gz)
    Release               # signed repository metadata
```

`pala` reads the `sources.list` entries, downloads `Release` (checksum list)
and `Packages`, then builds an in-memory index of package records.

A package record uses the deb822 fields:

```
Package: bash
Version: 5.3.9
Architecture: aarch64
Maintainer: ...
Installed-Size: 1234
Depends: libandroid-support, libreadline (>= 8.0)
Pre-Depends: ...
Provides: sh
Conflicts: dash
Replaces: ...
Filename: pool/main/b/bash/bash_5.3.9_aarch64.deb
Size: 123456
SHA256: ...
Description: ...
```

## Package format

A `.deb` is an `ar` archive with three members:

- `debian-binary` — version marker (`2.0\n`)
- `control.tar.{gz,xz,zst}` — package metadata (`./control`, `./md5sums`,
  maintainer scripts)
- `data.tar.{gz,xz,zst}` — the filesystem payload

`pala` parses the `ar` container, decompresses and reads `control`, then
unpacks `data.tar.*` into `$PREFIX`. The same `ar` + tar path reads the local
database records without `dpkg-query`.

## Dependencies

The Debian dependency language is a disjunction of conjunctions:

```
Depends: a, b (>= 1.0) | c, d:any
```

- Relation operators: `<<`, `<=`, `=`, `>=`, `>>`.
- Version comparison is the `dpkg` algorithm over `epoch:upstream-revision`
  (non-digit runs compare lexically, digit runs numerically, `~` sorts before
  everything, `-` before letters).
- `Provides`, `Conflicts`, `Replaces`, `Pre-Depends`, `Breaks`, `Recommends`,
  `Suggests` are parsed into the same typed structure.
- `Architecture` qualifiers (`:any`, `:native`) are parsed and validated.

The solver takes the requested change (install/remove/upgrade), the index and
the local database, and emits a transaction. Transaction application is
staged: download and verify every `.deb`, unpack to a staging directory, run
maintainer scripts, then publish by rename like `BootstrapInstallation` does
today. Failure keeps the previous state.

## Crate layout

```
crates/pala/
  src/
    lib.rs          # public surface
    deb822.rs       # RFC822/deb822 paragraph and field parser
    version.rs      # Debian version compare
    dependency.rs   # dependency/relation/architecture parsing
    ar.rs           # ar archive parsing (deb container)
    deb.rs          # .deb package: control + data members
    control.rs      # typed control fields
    repo.rs         # Release + Packages index
    download.rs     # HTTP fetch with checksum verification
    unpack.rs       # data.tar.* extraction
    db.rs           # local package database
    solver.rs       # dependency resolution and transactions
    transaction.rs  # staged install/remove/upgrade
  tests/
```

`app/src/bin/pala.rs` (or `crates/pala-cli`) is the nala-like frontend:
command parsing, transaction preview, progress bars, colored grouped output
and interactive search. It only talks to `pala`'s library API; it holds no
filesystem/network logic of its own.

## Migration and compatibility

- `apt`/`dpkg` are removed from the bootstrap; `pkg` is already removed too.
- The local database is a `var/lib/dpkg/status`-compatible deb822 file so
  existing tooling and pala's own dpkg-compatible entry points interoperate.
- Sixel, OSC 52 and other terminal features are unrelated to package
  management; see `MIGRATION_FROM_RUSERBOX.md` for those.

## Verification

Every stage runs `cargo fmt --check`, `cargo clippy -- -D warnings` and
`cargo test`. The first milestone is the pure parsing core
(`deb822`, `version`, `dependency`, `ar`) with golden tests against real
Termux package records; unpacking and the solver follow with staging and
rollback tests.
