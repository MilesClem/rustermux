//! Typed access to deb822 package records (`Packages`, `control`, `status`).

use crate::deb822::Paragraph;
use crate::dependency::{DependencyList, parse_list};
use crate::version::{Version, VersionError};

/// A package record backed by a deb822 paragraph.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PackageRecord(Paragraph);

impl PackageRecord {
    pub fn from_paragraph(paragraph: Paragraph) -> Self {
        Self(paragraph)
    }

    pub fn field(&self, name: &str) -> Option<&str> {
        self.0.field(name)
    }

    pub fn name(&self) -> Option<&str> {
        self.0.field("Package")
    }

    pub fn version(&self) -> Result<Version, VersionError> {
        match self.0.field("Version") {
            Some(text) => Version::parse(text),
            None => Err(VersionError::Empty),
        }
    }

    pub fn architecture(&self) -> Option<&str> {
        self.0.field("Architecture")
    }

    pub fn filename(&self) -> Option<&str> {
        self.0.field("Filename")
    }

    pub fn size(&self) -> Option<u64> {
        self.0.field("Size").and_then(|s| s.parse().ok())
    }

    pub fn sha256(&self) -> Option<&str> {
        self.0.field("SHA256")
    }

    pub fn md5sum(&self) -> Option<&str> {
        self.0.field("MD5sum")
    }

    pub fn installed_size(&self) -> Option<u64> {
        self.0
            .field("Installed-Size")
            .and_then(|s| s.parse().ok())
            .map(|kib: u64| kib * 1024)
    }

    pub fn essential(&self) -> bool {
        self.0.field("Essential").is_some_and(|v| v == "yes")
    }

    pub fn depends(&self) -> Option<DependencyList> {
        self.0.field("Depends").and_then(|s| parse_list(s).ok())
    }

    pub fn pre_depends(&self) -> Option<DependencyList> {
        self.0.field("Pre-Depends").and_then(|s| parse_list(s).ok())
    }

    pub fn conflicts(&self) -> Option<DependencyList> {
        self.0.field("Conflicts").and_then(|s| parse_list(s).ok())
    }

    pub fn breaks(&self) -> Option<DependencyList> {
        self.0.field("Breaks").and_then(|s| parse_list(s).ok())
    }

    pub fn provides(&self) -> Vec<&str> {
        self.0
            .field("Provides")
            .map(|s| {
                s.split(',')
                    .map(str::trim)
                    .filter(|p| !p.is_empty())
                    .collect()
            })
            .unwrap_or_default()
    }

    pub fn description(&self) -> Option<&str> {
        self.0.field("Description")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::deb822;

    #[test]
    fn extracts_typed_fields() {
        let paragraph = deb822::parse(
            "\
Package: bash
Version: 5.3.20
Architecture: aarch64
Depends: libandroid-support, readline (>= 8.3)
Installed-Size: 956
Filename: pool/main/b/bash/bash_5.3.20_aarch64.deb
Size: 956852
SHA256: abc123
",
        )
        .remove(0);
        let record = PackageRecord::from_paragraph(paragraph);
        assert_eq!(record.name(), Some("bash"));
        assert_eq!(record.version().unwrap().upstream, "5.3.20");
        assert_eq!(record.architecture(), Some("aarch64"));
        assert_eq!(record.size(), Some(956852));
        assert_eq!(record.installed_size(), Some(956 * 1024));
        assert_eq!(record.sha256(), Some("abc123"));
        let depends = record.depends().unwrap();
        assert_eq!(depends.len(), 2);
        assert_eq!(depends[0][0].name, "libandroid-support");
        assert_eq!(depends[1][0].name, "readline");
    }

    #[test]
    fn missing_optional_fields_are_none() {
        let paragraph = deb822::parse("Package: a\nVersion: 1\n").remove(0);
        let record = PackageRecord::from_paragraph(paragraph);
        assert_eq!(record.depends(), None);
        assert_eq!(record.sha256(), None);
        assert!(!record.essential());
    }
}
