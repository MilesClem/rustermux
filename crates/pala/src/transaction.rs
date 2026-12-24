//! Install a `.deb` payload with staging and atomic publication, and record
//! the result in the local package database.
//!
//! Maintainer scripts (`preinst`/`postinst`/`prerm`/`postrm`) are not executed
//! yet; they are tracked in `docs/PALA_PARITY.md`.

use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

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

    let mut installed: Vec<(bool, deb::Deb, Vec<String>)> = Vec::new();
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
        installed.push((install.automatic, package, files));
    }

    // Preserve user-edited conffiles across upgrades: keep the installed
    // version and leave the new one as `<file>.dpkg-new`.
    for (_, package, _) in &installed {
        if let Some(conffiles) = package.control_files.get("conffiles") {
            let text = String::from_utf8_lossy(conffiles);
            for line in text
                .lines()
                .filter(|l| !l.is_empty() && !l.starts_with('#'))
            {
                let relative = line.trim_start_matches('/');
                let old = prefix.join(relative);
                let new = staging.join(relative);
                if old.is_file() && new.is_file() && fs::read(&old).ok() != fs::read(&new).ok() {
                    let mut dpkg_new = new.clone().into_os_string();
                    dpkg_new.push(".dpkg-new");
                    let _ = fs::rename(&new, dpkg_new);
                }
            }
        }
    }

    publish(&staging, prefix)?;

    // Write maintainer scripts and per-package file lists into the database.
    let info_dir = prefix.join("var/lib/dpkg/info");
    fs::create_dir_all(&info_dir).map_err(|e| InstallError(e.to_string()))?;
    let prefix_str = prefix.to_string_lossy().into_owned();
    for (_, package, files) in &installed {
        let name = package.control.name().unwrap_or_default();
        for (script, bytes) in &package.control_files {
            if matches!(
                script.as_str(),
                "preinst" | "postinst" | "prerm" | "postrm" | "conffiles" | "md5sums"
            ) {
                // Re-root the Termux prefix in script shebangs and paths.
                let text = String::from_utf8_lossy(bytes);
                let text = text.replace(crate::unpack::TERMUX_ABSOLUTE_ROOT, &prefix_str);
                fs::write(info_dir.join(format!("{name}.{script}")), text)
                    .map_err(|e| InstallError(e.to_string()))?;
            }
        }
        let mut list = files.join("\n");
        list.push('\n');
        fs::write(info_dir.join(format!("{name}.list")), list)
            .map_err(|e| InstallError(e.to_string()))?;
    }

    // Run maintainer scripts for every newly installed/upgraded package.
    for (_, package, _) in &installed {
        let name = package.control.name().unwrap_or_default();
        let version = package.control.field("Version").unwrap_or_default();
        if package.control_files.contains_key("preinst") {
            run_maintainer_script(prefix, "preinst", name, version, "install", None)?;
        }
        if package.control_files.contains_key("postinst") {
            run_maintainer_script(prefix, "postinst", name, version, "configure", None)?;
        }
    }

    // Update the status database.
    let status_file = prefix.join("var/lib/dpkg/status");
    let existing = fs::read_to_string(&status_file).unwrap_or_default();
    let records: Vec<(&PackageRecord, &str, bool)> = installed
        .iter()
        .map(|(automatic, package, _)| (&package.control, "install ok installed", *automatic))
        .collect();
    let updated = update_status(&existing, &records);
    if let Some(dir) = status_file.parent() {
        fs::create_dir_all(dir).map_err(|e| InstallError(e.to_string()))?;
    }
    fs::write(&status_file, updated).map_err(|e| InstallError(e.to_string()))?;

    Ok(())
}

/// Run one maintainer script from the database directory.
fn run_maintainer_script(
    prefix: &Path,
    script_name: &str,
    package: &str,
    version: &str,
    action: &str,
    old_version: Option<&str>,
) -> Result<(), InstallError> {
    use std::os::unix::fs::PermissionsExt;

    let script_path = prefix
        .join("var/lib/dpkg/info")
        .join(format!("{package}.{script_name}"));
    if !script_path.is_file() {
        return Ok(());
    }
    let _ = fs::set_permissions(&script_path, fs::Permissions::from_mode(0o755));

    let shell = prefix.join("bin/sh");
    let shell = if shell.is_file() {
        shell
    } else {
        PathBuf::from("/bin/sh")
    };
    let mut arguments = vec![script_name.to_string(), action.to_string()];
    if let Some(old) = old_version {
        arguments.push(old.to_string());
    }

    let status = Command::new(&shell)
        .arg(&script_path)
        .args(&arguments)
        .current_dir(prefix)
        .env(
            "PATH",
            format!(
                "{}/bin:{}/bin/applets:/system/bin:/system/xbin",
                prefix.display(),
                prefix.display()
            ),
        )
        .env("TERMUX_PREFIX", prefix)
        .env("PREFIX", prefix)
        .env("HOME", prefix.join("home"))
        .env("TMPDIR", prefix.join("tmp"))
        .env("LANG", "en_US.UTF-8")
        .env("DPKG_MAINTSCRIPT_NAME", script_name)
        .env("DPKG_MAINTSCRIPT_PACKAGE", package)
        .env("DPKG_MAINTSCRIPT_VERSION", version)
        .env("DPKG_ROOT", "")
        .status()
        .map_err(|e| InstallError(e.to_string()))?;

    if !status.success() {
        return Err(InstallError(format!(
            "{package} 的 {script_name} 退出码 {}",
            status.code().unwrap_or(-1)
        )));
    }
    Ok(())
}

/// Remove one package: run `prerm remove`, delete its files, run
/// `postrm remove` and update the status database.
pub fn remove_package(name: &str, prefix: &Path, purge: bool) -> Result<(), InstallError> {
    use crate::db::Database;

    let status_path = prefix.join("var/lib/dpkg/status");
    let db = Database::load(&status_path).map_err(|e| InstallError(e.to_string()))?;
    let package = db
        .package(name)
        .ok_or_else(|| InstallError(format!("未安装 {name}")))?;
    let version = package.version.upstream.clone();

    run_maintainer_script(prefix, "prerm", name, &version, "remove", None)?;

    // Delete every file recorded in the .list, then the metadata itself.
    let info = prefix.join("var/lib/dpkg/info");
    let list_path = info.join(format!("{name}.list"));
    if let Ok(list) = fs::read_to_string(&list_path) {
        for line in list.lines().filter(|l| !l.is_empty()) {
            let path = prefix.join(line);
            let _ = fs::remove_file(&path);
        }
    }

    run_maintainer_script(
        prefix,
        "postrm",
        name,
        &version,
        if purge { "purge" } else { "remove" },
        None,
    )?;

    // Drop the database metadata.
    for suffix in [
        ".list",
        ".preinst",
        ".postinst",
        ".prerm",
        ".postrm",
        ".conffiles",
        ".md5sums",
    ] {
        let _ = fs::remove_file(info.join(format!("{name}{suffix}")));
    }

    // Update the status document.
    let existing = fs::read_to_string(&status_path).unwrap_or_default();
    let mut paragraphs: Vec<String> = crate::deb822::parse(&existing)
        .into_iter()
        .map(|p| p.render())
        .collect();
    if purge {
        paragraphs.retain(|p| !p.lines().any(|l| l == format!("Package: {name}")));
    } else if let Some(index) = paragraphs
        .iter()
        .position(|p| p.lines().any(|l| l == format!("Package: {name}")))
    {
        paragraphs[index] = record_to_status(
            &PackageRecord::from_paragraph(
                crate::deb822::parse(&existing)
                    .into_iter()
                    .find(|p| p.field("Package") == Some(name))
                    .unwrap(),
            ),
            "deinstall ok config-files",
            false,
        );
    }
    fs::write(&status_path, paragraphs.join("\n\n")).map_err(|e| InstallError(e.to_string()))?;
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
fn record_to_status(record: &PackageRecord, status: &str, automatic: bool) -> String {
    let mut out = String::new();
    if let Some(name) = record.name() {
        out.push_str(&format!("Package: {name}\n"));
    }
    out.push_str(&format!("Status: {status}\n"));
    if automatic {
        out.push_str("Automatic: yes\n");
    }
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
pub fn update_status(existing: &str, installed: &[(&PackageRecord, &str, bool)]) -> String {
    let mut paragraphs: Vec<String> = deb822::parse(existing)
        .into_iter()
        .map(|p| p.render())
        .collect();

    for (record, status, automatic) in installed {
        let name = record.name().unwrap_or_default();
        let replacement = record_to_status(record, status, *automatic);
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
        let updated = update_status(existing, &[(&record, "install ok installed", false)]);
        assert!(updated.contains("Package: termux-tools"));
        assert!(updated.contains("Package: bash"));
    }
}
