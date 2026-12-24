//! `pala` package-manager core.
//!
//! Repository and `.deb` parsing, Debian dependency resolution and staged
//! installation. No `apt`/`dpkg` code is called; the nala-style frontend
//! lives in `app/src/bin`.

pub mod ar;
pub mod deb822;
pub mod dependency;
pub mod version;
