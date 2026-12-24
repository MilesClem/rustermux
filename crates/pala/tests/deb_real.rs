//! End-to-end parsing of a real Termux package.

use pala::deb;
use std::fs;

const TERMUX_TOOLS: &[u8] = include_bytes!("fixtures/termux-tools.deb");

#[test]
fn parses_real_control() {
    let package = deb::parse(TERMUX_TOOLS).unwrap();
    assert_eq!(package.control.name(), Some("termux-tools"));
    let version = package.control.version().unwrap();
    assert_eq!(version.upstream, "1.46.0+really1.45.0");
    assert_eq!(version.revision.as_deref(), Some("1"));
    assert_eq!(package.control.architecture(), Some("aarch64"));
    let depends = package.control.depends().unwrap();
    assert!(depends.iter().any(|d| d[0].name == "coreutils"));
    assert!(depends.iter().any(|d| d[0].name == "termux-am"));
    assert!(package.control.essential());
}

#[test]
fn extracts_maintainer_scripts() {
    let package = deb::parse(TERMUX_TOOLS).unwrap();
    assert!(package.control_files.contains_key("preinst"));
    assert!(package.control_files.contains_key("conffiles"));
    assert!(package.control_files.contains_key("control"));
}

#[test]
fn extracts_real_data_payload() {
    let package = deb::parse(TERMUX_TOOLS).unwrap();
    let dir = tempfile::tempdir().unwrap();
    let files = deb::extract_data(&package.data, package.data_compression, dir.path()).unwrap();
    assert!(files.iter().any(|f| f == "bin/login"));
    // termux-tools ships the login/chsh/ping wrappers under bin/.
    assert!(dir.path().join("bin/login").is_file());
    assert!(dir.path().join("bin/chsh").is_file());
    assert!(dir.path().join("bin/ping").is_file());
    // And a relative symlink xdg-open -> termux-open.
    assert_eq!(
        fs::read_link(dir.path().join("bin/xdg-open")).unwrap(),
        std::path::Path::new("termux-open")
    );
}
