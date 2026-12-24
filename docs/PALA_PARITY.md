# pala ↔ apt/dpkg parity checklist

`pala` replaces `apt` (the frontend and `libapt-pkg` resolver) and `dpkg` (the
unpacker and package database). `apt`/`dpkg` stay in the bootstrap until every
item below that Rustermux needs is **Done** and verified; only then do we
remove them. Status: Done / Partial / Todo.

## Repository management

| Capability | apt equivalent | Status | Notes |
| --- | --- | --- | --- |
| `sources.list` parsing | `apt-get update` sources | Done | `repo::parse_sources` (`deb`/`deb-src`, options skipped) |
| `Release` checksum list | `apt` verifies `Release` | Done | `repo::parse_release` |
| `Packages` index (plain) | `apt` reads `Packages` | Done | `repo::parse_packages` + `deb822` |
| `Packages.gz` | gzip index | Partial | gzip decode done; downloader in `download::get` |
| `Packages.bz2` | bzip2 index | Todo | optional |
| `Packages.xz`/`.lz4`/`.zst` | compressed index | Partial | xz done; lz4/zst not linked |
| `InRelease`/`Release.gpg` signature | GnuPG verify | Todo | reuse `termux-keyring` |
| Mirror selection | `termux-change-repo` | Todo | removed with `pkg`; pala reads `sources.list` directly |

## Package parsing

| Capability | apt/dpkg equivalent | Status | Notes |
| --- | --- | --- | --- |
| `.deb` ar container | `dpkg-deb` | Done | `ar::parse` |
| `control.tar.*` | `dpkg-deb -e` | Done | `deb::parse` (xz/gz) |
| `data.tar.*` | `dpkg-deb -x` | Done | `deb::extract_data` (xz/gz) |
| Debian version compare | `dpkg --compare-versions` | Done | `version::Version` |
| Dependency relation parsing | `libapt-pkg` | Done | `dependency::parse_list` |
| `Provides`/`Conflicts`/`Replaces`/`Breaks` | `libapt-pkg` | Partial | parsed; solver not wired |
| Multi-Arch qualifiers (`:any`/`:native`) | `libapt-pkg` | Partial | parsed; not enforced |
| Architecture qualifiers (`[amd64]`/`<!nocheck>`) | `libapt-pkg` | Partial | build profiles not applied |

## Local database

| Capability | dpkg equivalent | Status | Notes |
| --- | --- | --- | --- |
| Package state file | `var/lib/dpkg/status` | Partial | `db::Database` loads and queries it; `transaction::update_status` writes it |
| Installed file metadata | `var/lib/dpkg/info/*.md5sums`, `.list` | Todo | needed for `dpkg -V` and removal |
| Conffiles | `dpkg` conffile handling | Partial | user-edited conffiles are kept and the new one becomes `.dpkg-new` |
| Alternatives | `update-alternatives` | Todo | `libalternatives`/`etc/alternatives` |

## Transactions

| Capability | apt/dpkg equivalent | Status | Notes |
| --- | --- | --- | --- |
| Download + verify `.deb` (SHA256) | `apt` acquire | Partial | `download::get_verified` over HTTPS with SHA-256 |
| Dependency resolution (install) | `libapt-pkg` solver | Done | `solver::resolve_install` walks Depends/Pre-Depends, matches versions and Provides |
| Dependency resolution (remove/upgrade) | `libapt-pkg` solver | Partial | `resolve_remove` (reverse-dep check) and `resolve_upgrade` implemented |
| Unpack `data.tar.*` | `dpkg --unpack` | Done | `unpack::extract` with prefix re-root |
| Staged install + rename rollback | `dpkg` atomic install | Partial | `transaction::install_deb` uses staging + rename for one package |
| Maintainer scripts order | `preinst/postinst/prerm/postrm` | Partial | new-install `preinst install` + `postinst configure` run with prefix re-rooting; remove/upgrade script order pending |
| Triggers | `dpkg-trigger` | Todo | |
| Locking | `/var/lib/dpkg/lock` | Done | `lock::Lock` flock at `var/lib/pala/lock` (pacman `db.lck` style) |
| `--configure -a` recovery | `dpkg --configure -a` | Todo | |
| `--fix-broken` | `apt --fix-broken` | Todo | |

## Frontend (nala-style)

| Command | apt equivalent | Status | Notes |
| --- | --- | --- | --- |
| `pala update` | `apt update` | Done | downloads and merges `Packages` indexes |
| `pala search` | `apt-cache search` | Done | name/description substring |
| `pala show` | `apt-cache show` | Done | |
| `pala install` | `apt install` | Partial | resolves, downloads, unpacks, publishes and writes status + info lists; no maintainer scripts yet |
| `pala remove` / `purge` | `apt remove`/`purge` | Partial | remove runs prerm/postrm, deletes files, marks `config-files` |
| `pala upgrade` | `apt upgrade` | Done | resolves outdated packages and reinstalls |
| `pala full-upgrade` | `apt full-upgrade` | Todo | |
| `pala list` | `apt list` | Partial | lists installed packages from the status db |
| `pala autoremove` | `apt autoremove` | Done | removes automatic packages with no reverse deps |
| `pala clean` / `autoclean` | `apt clean`/`autoclean` | Partial | `clean` removes the index cache |

## Cut-over status

`apt`/`dpkg` are **removed from the bootstrap** (see `scripts/trim_bootstrap.py`).
`pala` ships in the APK as `libpala.so` and is published to `$PREFIX/bin/pala`
with `dpkg`/`dpkg-query`/`dpkg-divert`/`update-alternatives` entry points
symlinked to it. The remaining gaps below are tracked for device verification.

## Remaining gaps

- `update-alternatives` implementation (many `postinst` scripts call it)
- `dpkg-divert` implementation
- GPG signature verification for `InRelease`/`Release.gpg`
- device verification of the full install/upgrade/remove cycle

## Cut-over gate (historical)

`apt`/`dpkg` may be removed from the bootstrap only after:

- [ ] a fresh install of every `Essential: yes` package succeeds with `pala`
      (bootstrap parity), including maintainer scripts;
- [ ] `pala upgrade` reproduces `apt upgrade` on a populated prefix;
- [ ] `pala remove`/`purge` cleans files and the database like `dpkg -r/-P`;
- [ ] conffiles are preserved across upgrades;
- [ ] `var/lib/dpkg/status` stays readable by external tooling during the
      transition (it is the deb822 format);
- [ ] the nala-style frontend covers the command surface above.
