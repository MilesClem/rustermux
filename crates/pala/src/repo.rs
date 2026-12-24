//! Repository index parsing: `Release` checksum lists and `Packages` records.

use crate::control::PackageRecord;
use crate::deb822;

/// One entry in a `Release` checksum list: `hash`, `size`, `path`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Checksum {
    pub hash: String,
    pub size: u64,
    pub path: String,
}

/// The signed `Release` metadata of a repository.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Release {
    pub sha256: Vec<Checksum>,
    pub md5: Vec<Checksum>,
}

impl Release {
    /// Find the checksum for a path, preferring SHA256.
    pub fn checksum_for(&self, path: &str) -> Option<&Checksum> {
        self.sha256
            .iter()
            .find(|c| c.path == path)
            .or_else(|| self.md5.iter().find(|c| c.path == path))
    }
}

/// Parse a `Release` file.
pub fn parse_release(input: &str) -> Release {
    let mut release = Release::default();
    let mut section: Option<&mut Vec<Checksum>> = None;

    for line in input.lines() {
        let line = line.strip_suffix('\r').unwrap_or(line);
        match line.trim_end() {
            "SHA256:" => section = Some(&mut release.sha256),
            "MD5Sum:" => section = Some(&mut release.md5),
            _ if line.starts_with(' ') || line.starts_with('\t') => {
                if let Some(list) = section.as_deref_mut() {
                    let fields: Vec<&str> = line.split_whitespace().collect();
                    if fields.len() >= 3 {
                        list.push(Checksum {
                            hash: fields[0].to_string(),
                            size: fields[1].parse().unwrap_or(0),
                            path: fields[2].to_string(),
                        });
                    }
                }
            }
            _ => section = None,
        }
    }
    release
}

/// Parse a `Packages` index into package records.
pub fn parse_packages(input: &str) -> Vec<PackageRecord> {
    deb822::parse(input)
        .into_iter()
        .map(PackageRecord::from_paragraph)
        .collect()
}

/// SHA-256 of a buffer as lowercase hex.
pub fn sha256(bytes: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    Sha256::digest(bytes)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_release_checksums() {
        let input = "\
Origin: termux-main
SHA256:
 abc123 1911932 main/binary-aarch64/Packages
 def456  744150 main/binary-aarch64/Packages.gz
MD5Sum:
 111222 1911932 main/binary-aarch64/Packages
";
        let release = parse_release(input);
        assert_eq!(release.sha256.len(), 2);
        assert_eq!(release.md5.len(), 1);
        let packages = release
            .checksum_for("main/binary-aarch64/Packages")
            .unwrap();
        assert_eq!(packages.hash, "abc123");
        assert_eq!(packages.size, 1911932);
    }

    #[test]
    fn parses_packages_index() {
        let input = "\
Package: a
Version: 1.0

Package: b
Version: 2.0
";
        let records = parse_packages(input);
        assert_eq!(records.len(), 2);
        assert_eq!(records[0].name(), Some("a"));
        assert_eq!(records[1].name(), Some("b"));
    }

    #[test]
    fn hashes_with_sha256() {
        assert_eq!(
            sha256(b"hello"),
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        );
    }

    #[test]
    fn checksum_prefers_sha256() {
        let release = Release {
            sha256: vec![Checksum {
                hash: "s".into(),
                size: 1,
                path: "p".into(),
            }],
            md5: vec![Checksum {
                hash: "m".into(),
                size: 1,
                path: "p".into(),
            }],
        };
        assert_eq!(release.checksum_for("p").unwrap().hash, "s");
    }
}
