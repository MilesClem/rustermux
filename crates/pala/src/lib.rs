//! `pala` package-manager core.
//!
//! Repository and `.deb` parsing, Debian dependency resolution and staged
//! installation. No `apt`/`dpkg` code is called; the nala-style frontend
//! lives in `app/src/bin`.

pub mod ar;
pub mod control;
pub mod db;
pub mod deb;
pub mod deb822;
pub mod dependency;
pub mod download;
pub mod lock;
pub mod repo;
pub mod solver;
pub mod transaction;
pub mod unpack;
pub mod version;
