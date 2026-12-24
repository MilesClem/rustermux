//! The local package database, compatible with `var/lib/dpkg/status`.

use std::collections::HashMap;
use std::path::Path;

use crate::control::PackageRecord;
use crate::deb822;
use crate::dependency::DependencyList;
use crate::version::{Version, VersionError};

/// The installation state of one package.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PackageStatus {
    /// `install ok installed` — fully installed.
    Installed,
    /// `deinstall ok config-files` — removed but config files remain.
    ConfigFiles,
    /// `install ok half-installed` — unpack failed partway.
    HalfInstalled,
    /// `install ok unpacked` — unpacked but not configured.
    Unpacked,
    /// `install ok half-configured` — configuration failed partway.
    HalfConfigured,
    /// Any other status.
    Other,
}

/// A package record from the local database.
#[derive(Clone, Debug)]
pub struct InstalledPackage {
    pub name: String,
    pub version: Version,
    pub architecture: String,
    pub status: PackageStatus,
    pub essential: bool,
    pub automatic: bool,
    pub depends: Option<DependencyList>,
    pub pre_depends: Option<DependencyList>,
    pub provides: Vec<String>,
}

impl InstalledPackage {
    fn from_record(record: PackageRecord) -> Result<Self, VersionError> {
        let status = parse_status(record.field("Status"));
        Ok(Self {
            name: record.name().unwrap_or_default().to_string(),
            version: record.version()?,
            architecture: record.architecture().unwrap_or_default().to_string(),
            status,
            essential: record.essential(),
            automatic: record.field("Automatic") == Some("yes"),
            depends: record.depends(),
            pre_depends: record.pre_depends(),
            provides: record.provides().into_iter().map(str::to_string).collect(),
        })
    }
}

fn parse_status(text: Option<&str>) -> PackageStatus {
    // `want status error`, e.g. `install ok installed`.
    match text {
        Some(s) if s.split_whitespace().nth(2) == Some("installed") => PackageStatus::Installed,
        Some(s) if s.split_whitespace().nth(2) == Some("config-files") => {
            PackageStatus::ConfigFiles
        }
        Some(s) if s.split_whitespace().nth(2) == Some("half-installed") => {
            PackageStatus::HalfInstalled
        }
        Some(s) if s.split_whitespace().nth(2) == Some("unpacked") => PackageStatus::Unpacked,
        Some(s) if s.split_whitespace().nth(2) == Some("half-configured") => {
            PackageStatus::HalfConfigured
        }
        _ => PackageStatus::Other,
    }
}

/// The local package database.
#[derive(Clone, Debug, Default)]
pub struct Database {
    packages: HashMap<String, InstalledPackage>,
}

impl Database {
    /// Load a `status`-format deb822 document.
    pub fn from_status(input: &str) -> Result<Self, VersionError> {
        let mut packages = HashMap::new();
        for record in deb822::parse(input)
            .into_iter()
            .map(PackageRecord::from_paragraph)
        {
            let package = InstalledPackage::from_record(record)?;
            packages.insert(package.name.clone(), package);
        }
        Ok(Self { packages })
    }

    /// Load the database from `$PREFIX/var/lib/dpkg/status`.
    pub fn load(status_path: &Path) -> Result<Self, DatabaseError> {
        let input =
            std::fs::read_to_string(status_path).map_err(|e| DatabaseError::Io(e.to_string()))?;
        Self::from_status(&input).map_err(|e| DatabaseError::Version(e.to_string()))
    }

    pub fn package(&self, name: &str) -> Option<&InstalledPackage> {
        self.packages.get(name)
    }

    pub fn version_of(&self, name: &str) -> Option<&Version> {
        self.packages.get(name).map(|p| &p.version)
    }

    /// Whether a package is fully installed.
    pub fn is_installed(&self, name: &str) -> bool {
        self.packages
            .get(name)
            .is_some_and(|p| p.status == PackageStatus::Installed)
    }

    /// Whether `name` is installed or provided by an installed package.
    pub fn is_satisfied(&self, name: &str) -> bool {
        self.is_installed(name)
            || self.packages.values().any(|p| {
                p.status == PackageStatus::Installed && p.provides.iter().any(|v| v == name)
            })
    }

    /// The installed package that provides `name`, if any.
    pub fn provider_of(&self, name: &str) -> Option<&InstalledPackage> {
        if let Some(package) = self
            .packages
            .get(name)
            .filter(|p| p.status == PackageStatus::Installed)
        {
            return Some(package);
        }
        self.packages
            .values()
            .find(|p| p.status == PackageStatus::Installed && p.provides.iter().any(|v| v == name))
    }

    pub fn iter(&self) -> impl Iterator<Item = &InstalledPackage> {
        self.packages.values()
    }
}

#[derive(Clone, Debug)]
pub enum DatabaseError {
    Io(String),
    Version(String),
}

impl std::fmt::Display for DatabaseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Io(e) => write!(f, "database io error: {e}"),
            Self::Version(e) => write!(f, "database version error: {e}"),
        }
    }
}

impl std::error::Error for DatabaseError {}

#[cfg(test)]
mod tests {
    use super::*;

    const STATUS: &str = "\
Package: bash
Status: install ok installed
Version: 5.3.20
Architecture: aarch64
Depends: libandroid-support, readline (>= 8.3)
Essential: yes

Package: dash
Status: install ok installed
Version: 0.5.12
Architecture: aarch64
Provides: sh

Package: removed-tools
Status: deinstall ok config-files
Version: 1.0
Architecture: aarch64
";

    #[test]
    fn loads_status_and_queries() {
        let db = Database::from_status(STATUS).unwrap();
        assert!(db.is_installed("bash"));
        assert!(db.is_installed("dash"));
        assert!(!db.is_installed("removed-tools"));
        assert_eq!(db.version_of("bash").unwrap().upstream, "5.3.20");
        assert!(db.package("bash").unwrap().essential);
        assert_eq!(
            db.package("removed-tools").unwrap().status,
            PackageStatus::ConfigFiles
        );
    }

    #[test]
    fn matches_provided_names() {
        let db = Database::from_status(STATUS).unwrap();
        // `sh` is provided by dash, not installed as its own package.
        assert!(!db.is_installed("sh"));
        assert!(db.is_satisfied("sh"));
        assert_eq!(db.provider_of("sh").unwrap().name, "dash");
        assert!(db.provider_of("missing").is_none());
    }

    #[test]
    fn parses_all_statuses() {
        assert_eq!(
            parse_status(Some("install ok installed")),
            PackageStatus::Installed
        );
        assert_eq!(
            parse_status(Some("deinstall ok config-files")),
            PackageStatus::ConfigFiles
        );
        assert_eq!(
            parse_status(Some("install reinstreq half-installed")),
            PackageStatus::HalfInstalled
        );
        assert_eq!(
            parse_status(Some("install ok unpacked")),
            PackageStatus::Unpacked
        );
        assert_eq!(parse_status(None), PackageStatus::Other);
    }
}
