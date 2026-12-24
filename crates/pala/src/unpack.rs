//! Extract a Termux `data.tar.*` payload into a destination prefix.
//!
//! Termux packages store their payload under the full absolute data path
//! (`./data/data/com.termux/files/usr/...`) rather than a relative `/usr`.
//! `extract` re-roots that prefix onto the Rustermux prefix and rejects
//! escaping, traversal and absolute symlink targets outside the prefix.

use std::fs;
use std::io;
use std::path::{Component, Path, PathBuf};

use tar::EntryType;

/// The prefix carried inside Termux package archives.
pub const TERMUX_TAR_ROOT: &str = "data/data/com.termux/files/usr";
/// The absolute form used by absolute symlink targets.
pub const TERMUX_ABSOLUTE_ROOT: &str = "/data/data/com.termux/files/usr";

#[derive(Clone, Debug)]
pub struct UnpackError {
    pub message: String,
}

impl std::fmt::Display for UnpackError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "unpack error: {}", self.message)
    }
}

impl std::error::Error for UnpackError {}

impl From<UnpackError> for io::Error {
    fn from(error: UnpackError) -> Self {
        io::Error::new(io::ErrorKind::InvalidData, error)
    }
}

fn unpack_error(message: impl Into<String>) -> UnpackError {
    UnpackError {
        message: message.into(),
    }
}

/// Re-root a tar member path onto `dest`, or `None` when the member is one of
/// the parent directory entries outside the package prefix.
fn map_member(raw: &Path, dest: &Path) -> Result<Option<PathBuf>, UnpackError> {
    let normalized: PathBuf = raw
        .components()
        .filter(|c| !matches!(c, Component::CurDir))
        .collect();
    if normalized == Path::new(".") {
        return Ok(None);
    }
    let relative = match normalized.strip_prefix(TERMUX_TAR_ROOT) {
        Ok(relative) => relative,
        Err(_) => return Ok(None), // ./data, ./data/data, ... parent entries
    };
    if relative.as_os_str().is_empty() {
        return Ok(None);
    }
    let resolved = dest.join(relative);
    // Reject a symlink ancestor planted by an earlier member.
    let mut cursor = dest.to_path_buf();
    for component in resolved.strip_prefix(dest).unwrap().components() {
        cursor.push(component.as_os_str());
        if cursor != resolved && cursor.is_symlink() {
            return Err(unpack_error(format!(
                "member traverses a symlink: {}",
                raw.display()
            )));
        }
    }
    Ok(Some(resolved))
}

/// Lexically resolve `.` and `..` components for a containment check.
fn lexical_normalize(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for component in path.components() {
        match component {
            Component::ParentDir => {
                if !out.pop() {
                    out.push("..");
                }
            }
            Component::CurDir => {}
            other => out.push(other.as_os_str()),
        }
    }
    out
}

/// Map a symlink target to `(content written to the link, resolved check path)`.
///
/// Relative targets stay relative; absolute Termux-prefix targets are
/// re-rooted onto `dest`.
fn map_symlink_target(
    target: &Path,
    link_dir: &Path,
    dest: &Path,
) -> Result<(PathBuf, PathBuf), UnpackError> {
    if target.is_absolute() {
        let relative = target.strip_prefix(TERMUX_ABSOLUTE_ROOT).map_err(|_| {
            unpack_error(format!(
                "absolute symlink outside prefix: {}",
                target.display()
            ))
        })?;
        let resolved = dest.join(relative);
        return Ok((resolved.clone(), resolved));
    }
    // A relative target resolves against the link's own directory.
    let resolved = link_dir.join(target);
    Ok((target.to_path_buf(), resolved))
}

/// Extract a raw tar byte stream, re-rooting the Termux prefix onto `dest`.
///
/// Returns the extracted file and symlink paths relative to `dest`.
pub fn extract(tar_bytes: &[u8], dest: &Path) -> Result<Vec<String>, UnpackError> {
    let mut archive = tar::Archive::new(io::Cursor::new(tar_bytes));
    let entries = archive.entries().map_err(|e| unpack_error(e.to_string()))?;
    let mut files = Vec::new();

    for entry in entries {
        let mut entry = entry.map_err(|e| unpack_error(e.to_string()))?;
        let entry_type = entry.header().entry_type();
        let mode = entry
            .header()
            .mode()
            .map_err(|e| unpack_error(e.to_string()))?;
        let raw_path = entry.path().map_err(|e| unpack_error(e.to_string()))?;
        let Some(path) = map_member(&raw_path, dest)? else {
            continue;
        };

        if entry_type != EntryType::Directory
            && let Ok(relative) = path.strip_prefix(dest)
        {
            files.push(relative.to_string_lossy().into_owned());
        }

        match entry_type {
            EntryType::Directory => {
                fs::create_dir_all(&path).map_err(|e| unpack_error(e.to_string()))?;
            }
            EntryType::Regular => {
                if let Some(parent) = path.parent() {
                    fs::create_dir_all(parent).map_err(|e| unpack_error(e.to_string()))?;
                }
                let mut out = fs::File::create(&path).map_err(|e| unpack_error(e.to_string()))?;
                io::copy(&mut entry, &mut out).map_err(|e| unpack_error(e.to_string()))?;
            }
            EntryType::Symlink => {
                if let Some(parent) = path.parent() {
                    fs::create_dir_all(parent).map_err(|e| unpack_error(e.to_string()))?;
                }
                let target = entry
                    .link_name()
                    .map_err(|e| unpack_error(e.to_string()))?
                    .ok_or_else(|| unpack_error("symlink without target"))?;
                let (content, resolved) =
                    map_symlink_target(&target, path.parent().unwrap_or(dest), dest)?;
                // A relative target may still escape the prefix.
                if !lexical_normalize(&resolved).starts_with(dest) {
                    return Err(unpack_error(format!(
                        "symlink escapes prefix: {} -> {}",
                        path.display(),
                        target.display()
                    )));
                }
                let _ = fs::remove_file(&path);
                std::os::unix::fs::symlink(&content, &path)
                    .map_err(|e| unpack_error(e.to_string()))?;
            }
            EntryType::Link => {
                let target = entry
                    .link_name()
                    .map_err(|e| unpack_error(e.to_string()))?
                    .ok_or_else(|| unpack_error("hard link without target"))?;
                let target_path =
                    dest.join(target.strip_prefix(TERMUX_TAR_ROOT).map_err(|_| {
                        unpack_error(format!("hard link outside prefix: {}", target.display()))
                    })?);
                let _ = fs::remove_file(&path);
                fs::hard_link(&target_path, &path).map_err(|e| unpack_error(e.to_string()))?;
            }
            other => {
                return Err(unpack_error(format!(
                    "unsupported tar entry type {other:?} for {}",
                    raw_path.display()
                )));
            }
        }

        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&path, fs::Permissions::from_mode(mode & 0o777));
    }
    Ok(files)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn termux_tar(entries: &[(&str, EntryType, &[u8], Option<&str>)]) -> Vec<u8> {
        let mut builder = tar::Builder::new(Vec::new());
        for (path, kind, data, link) in entries {
            let mut header = tar::Header::new_gnu();
            header.set_entry_type(*kind);
            header.set_mode(0o755);
            header.set_size(data.len() as u64);
            if let Some(target) = link {
                header.set_link_name(target).unwrap();
            }
            header.set_cksum();
            builder.append_data(&mut header, path, &data[..]).unwrap();
        }
        builder.into_inner().unwrap()
    }

    #[test]
    fn reroots_the_termux_prefix() {
        let tar = termux_tar(&[
            (
                "./data/data/com.termux/files/usr/bin/tool",
                EntryType::Regular,
                b"#!/bin/sh\n",
                None,
            ),
            (
                "./data/data/com.termux/files/usr/share/doc",
                EntryType::Directory,
                b"",
                None,
            ),
        ]);
        let dir = tempfile::tempdir().unwrap();
        extract(&tar, dir.path()).unwrap();
        assert_eq!(
            fs::read_to_string(dir.path().join("bin/tool")).unwrap(),
            "#!/bin/sh\n"
        );
        assert!(dir.path().join("share/doc").is_dir());
    }

    #[test]
    fn skips_parent_directory_entries() {
        let tar = termux_tar(&[
            ("./", EntryType::Directory, b"", None),
            ("./data/", EntryType::Directory, b"", None),
            ("./data/data/", EntryType::Directory, b"", None),
            (
                "./data/data/com.termux/files/usr/bin/ok",
                EntryType::Regular,
                b"x",
                None,
            ),
        ]);
        let dir = tempfile::tempdir().unwrap();
        extract(&tar, dir.path()).unwrap();
        assert!(dir.path().join("bin/ok").is_file());
        assert!(!dir.path().join("data").exists());
    }

    #[test]
    fn keeps_relative_symlinks_and_reroots_absolute_ones() {
        let tar = termux_tar(&[
            (
                "./data/data/com.termux/files/usr/bin/xdg-open",
                EntryType::Symlink,
                b"",
                Some("termux-open"),
            ),
            (
                "./data/data/com.termux/files/usr/lib/libfoo.so",
                EntryType::Symlink,
                b"",
                Some("/data/data/com.termux/files/usr/lib/libfoo.so.1"),
            ),
        ]);
        let dir = tempfile::tempdir().unwrap();
        extract(&tar, dir.path()).unwrap();
        assert_eq!(
            fs::read_link(dir.path().join("bin/xdg-open")).unwrap(),
            Path::new("termux-open")
        );
        assert_eq!(
            fs::read_link(dir.path().join("lib/libfoo.so")).unwrap(),
            dir.path().join("lib/libfoo.so.1")
        );
    }

    #[test]
    fn rejects_symlink_escaping_the_prefix() {
        let tar = termux_tar(&[(
            "./data/data/com.termux/files/usr/bin/evil",
            EntryType::Symlink,
            b"",
            Some("../../../../system/bin/sh"),
        )]);
        let dir = tempfile::tempdir().unwrap();
        assert!(extract(&tar, dir.path()).is_err());
    }
}
