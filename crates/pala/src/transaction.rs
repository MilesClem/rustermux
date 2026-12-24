//! Install a `.deb` payload with staging and atomic publication, and record
//! the result in the local package database.
//!
//! Maintainer scripts (`preinst`/`postinst`/`prerm`/`postrm`) are not executed
//! yet; they are tracked in `docs/PALA_PARITY.md`.

use std::fs;
use std::path::{Path, PathBuf};

use crate::control::PackageRecord;
use crate::deb;
use crate::deb822;
use crate::download;
use crate::solver::Transaction;

#[derive(Clone, Debug)]
pub struct InstallError(pub String);

impl std::fmt::Display for InstallError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "install error: {}", self.0)
    }
}

impl std::error::Error for InstallError {}

/// Unpack a `.deb` into `prefix` (the `.../files/usr` directory).
///
/// The payload is extracted to a sibling `usr-staging` directory and published
/// with one rename, mirroring `BootstrapInstallation`.
pub fn install_deb(deb_bytes: &[u8], prefix: &Path) -> Result<PackageRecord, InstallError> {
    let package = deb::parse(deb_bytes).map_err(|e| InstallError(e.to_string()))?;
    let staging = staging_for(prefix);

    fs::create_dir_all(&staging).map_err(|e| InstallError(e.to_string()))?;
    if let Err(e) = deb::extract_data(&package.data, package.data_compression, &staging) {
        let _ = fs::remove_dir_all(&staging);
        return Err(InstallError(e.to_string()));
    }

    // Publish atomically; a previous broken install is replaced.
    publish(&staging, prefix)?;

    Ok(package.control)
}

/// Install a resolved transaction: download every `.deb`, unpack into one
/// staging directory, publish it atomically and update the local database.
pub fn install_transaction(
    tx: &Transaction,
    index: &[PackageRecord],
    base_url: &str,
    prefix: &Path,
) -> Result<(), InstallError> {
    let staging = staging_for(prefix);
    fs::create_dir_all(&staging).map_err(|e| InstallError(e.to_string()))?;

    let mut installed: Vec<(PackageRecord, Vec<String>)> = Vec::new();
    for install in &tx.install {
        let record = index
            .iter()
            .find(|r| {
                r.name() == Some(install.name.as_str())
                    && r.version().map(|v| v == install.version).unwrap_or(false)
            })
            .ok_or_else(|| {
                InstallError(format!(
                    "index 中缺少 {} {}",
                    install.name, install.version.upstream
                ))
            })?;
        let filename = record
            .filename()
            .ok_or_else(|| InstallError(format!("{} 缺少 Filename", install.name)))?;
        let url = format!("{base_url}/{filename}");
        let bytes = match record.sha256() {
            Some(sha) => {
                download::get_verified(&url, sha).map_err(|e| InstallError(e.to_string()))?
            }
            None => download::get(&url).map_err(|e| InstallError(e.to_string()))?,
        };
        let package = deb::parse(&bytes).map_err(|e| InstallError(e.to_string()))?;
        let files = deb::extract_data(&package.data, package.data_compression, &staging)
            .map_err(|e| InstallError(e.to_string()))?;
        installed.push((package.control, files));
    }

    publish(&staging, prefix)?;

    // Update the status database and the per-package file lists.
    let status_file = prefix.join("var/lib/dpkg/status");
    let existing = fs::read_to_string(&status_file).unwrap_or_default();
    let records: Vec<(&PackageRecord, &str)> = installed
        .iter()
        .map(|(record, _)| (record, "install ok installed"))
        .collect();
    let updated = update_status(&existing, &records);
    if let Some(dir) = status_file.parent() {
        fs::create_dir_all(dir).map_err(|e| InstallError(e.to_string()))?;
    }
    fs::write(&status_file, updated).map_err(|e| InstallError(e.to_string()))?;

    let info_dir = prefix.join("var/lib/dpkg/info");
    fs::create_dir_all(&info_dir).map_err(|e| InstallError(e.to_string()))?;
    for (record, files) in &installed {
        let name = record.name().unwrap_or_default();
        let mut list = files.join("\n");
        list.push('\n');
        fs::write(info_dir.join(format!("{name}.list")), list)
            .map_err(|e| InstallError(e.to_string()))?;
    }

    Ok(())
}

fn publish(staging: &Path, prefix: &Path) -> Result<(), InstallError> {
    if prefix.exists() {
        let backup = prefix.with_extension("usr-old");
        let _ = fs::remove_dir_all(&backup);
        fs::rename(prefix, &backup).map_err(|e| InstallError(e.to_string()))?;
        if let Err(e) = fs::rename(staging, prefix) {
            let _ = fs::rename(&backup, prefix);
            return Err(InstallError(e.to_string()));
        }
        let _ = fs::remove_dir_all(&backup);
    } else if let Err(e) = fs::rename(staging, prefix) {
        let _ = fs::remove_dir_all(staging);
        return Err(InstallError(e.to_string()));
    }
    Ok(())
}

fn staging_for(prefix: &Path) -> PathBuf {
    prefix
        .parent()
        .map(|p| p.join("usr-staging"))
        .unwrap_or_else(|| PathBuf::from("usr-staging"))
}

/// Serialize a package record back to deb822 status form.
fn record_to_status(record: &PackageRecord, status: &str) -> String {
    let mut out = String::new();
    if let Some(name) = record.name() {
        out.push_str(&format!("Package: {name}\n"));
    }
    out.push_str(&format!("Status: {status}\n"));
    if let Some(text) = record.field("Version") {
        out.push_str(&format!("Version: {text}\n"));
    }
    if let Some(arch) = record.architecture() {
        out.push_str(&format!("Architecture: {arch}\n"));
    }
    for field in [
        "Maintainer",
        "Installed-Size",
        "Depends",
        "Pre-Depends",
        "Provides",
        "Conflicts",
        "Description",
    ] {
        if let Some(value) = record.field(field) {
            out.push_str(&format!("{field}: {value}\n"));
        }
    }
    out
}

/// Record installed packages in a `var/lib/dpkg/status` document, replacing
/// previous entries with the same name and appending new ones.
pub fn update_status(existing: &str, installed: &[(&PackageRecord, &str)]) -> String {
    let mut paragraphs: Vec<String> = deb822::parse(existing)
        .into_iter()
        .map(|p| p.render())
        .collect();

    for (record, status) in installed {
        let name = record.name().unwrap_or_default();
        let replacement = record_to_status(record, status);
        if let Some(index) = paragraphs
            .iter()
            .position(|p| p.lines().any(|l| l == format!("Package: {name}")))
        {
            paragraphs[index] = replacement;
        } else {
            paragraphs.push(replacement);
        }
    }
    paragraphs.join("\n\n")
}

#[cfg(test)]
mod tests {
    use super::*;

    const TERMUX_TOOLS: &[u8] = include_bytes!("../tests/fixtures/termux-tools.deb");

    #[test]
    fn installs_and_publishes_a_package() {
        let dir = tempfile::tempdir().unwrap();
        let prefix = dir.path().join("files/usr");
        let control = install_deb(TERMUX_TOOLS, &prefix).unwrap();
        assert_eq!(control.name(), Some("termux-tools"));
        assert!(prefix.join("bin/login").is_file());
        assert!(!dir.path().join("files/usr-staging").exists());
    }

    #[test]
    fn replaces_a_previous_install() {
        let dir = tempfile::tempdir().unwrap();
        let prefix = dir.path().join("files/usr");
        fs::create_dir_all(prefix.join("bin")).unwrap();
        fs::write(prefix.join("bin/old"), b"x").unwrap();

        install_deb(TERMUX_TOOLS, &prefix).unwrap();
        // The new payload replaces the old directory content.
        assert!(prefix.join("bin/login").is_file());
        assert!(!prefix.join("bin/old").exists());
        assert!(!dir.path().join("files/usr-old").exists());
    }

    #[test]
    fn updates_status_document() {
        let existing = "Package: bash\nStatus: install ok installed\nVersion: 5.3.20\n\n";
        let record = deb::parse(TERMUX_TOOLS).unwrap().control;
        let updated = update_status(existing, &[(&record, "install ok installed")]);
        assert!(updated.contains("Package: termux-tools"));
        assert!(updated.contains("Package: bash"));
    }
}
