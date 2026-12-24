//! `.deb` package parsing: ar container plus `control.tar.*` and `data.tar.*`.

use std::collections::HashMap;
use std::io::{self, Read};

use crate::ar;
use crate::control::PackageRecord;
use crate::deb822;
use crate::unpack;

/// A parsed `.deb` package.
#[derive(Clone, Debug)]
pub struct Deb {
    /// The `./control` record of the package.
    pub control: PackageRecord,
    /// The raw `data.tar.*` member (xz/gz/zstd), ready for `unpack::extract`.
    pub data: Vec<u8>,
    /// The compression used for `data.tar.*`.
    pub data_compression: Compression,
    /// Maintainer scripts and metadata from `control.tar.*`, keyed by their
    /// `./`-stripped name (`preinst`, `postinst`, `prerm`, `postrm`,
    /// `conffiles`, `md5sums`, ...).
    pub control_files: HashMap<String, Vec<u8>>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Compression {
    Xz,
    Gz,
    Zstd,
    Uncompressed,
}

#[derive(Clone, Debug)]
pub enum DebError {
    NotADeb,
    MissingMember(&'static str),
    InvalidControl,
    Io(String),
}

impl std::fmt::Display for DebError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NotADeb => f.write_str("not a .deb ar archive"),
            Self::MissingMember(name) => write!(f, "missing .deb member `{name}`"),
            Self::InvalidControl => f.write_str("invalid ./control in .deb"),
            Self::Io(message) => write!(f, "io error: {message}"),
        }
    }
}

impl std::error::Error for DebError {}

impl From<DebError> for io::Error {
    fn from(error: DebError) -> Self {
        io::Error::new(io::ErrorKind::InvalidData, error)
    }
}

/// Parse a `.deb` byte buffer.
pub fn parse(bytes: &[u8]) -> Result<Deb, DebError> {
    let members = ar::parse(bytes).map_err(|_| DebError::NotADeb)?;
    if members.first().map(|m| m.name.as_str()) != Some("debian-binary") {
        return Err(DebError::NotADeb);
    }

    let control = members
        .iter()
        .find(|m| m.name.starts_with("control.tar"))
        .ok_or(DebError::MissingMember("control.tar"))?;
    let data = members
        .iter()
        .find(|m| m.name.starts_with("data.tar"))
        .ok_or(DebError::MissingMember("data.tar"))?;

    let control_compression = compression_of(&control.name);
    let control_tar = decompress(&control.data, control_compression).map_err(DebError::Io)?;
    let (control_record, control_files) = extract_control(&control_tar)?;

    Ok(Deb {
        control: control_record,
        data: data.data.clone(),
        data_compression: compression_of(&data.name),
        control_files,
    })
}

fn compression_of(name: &str) -> Compression {
    if name.ends_with(".xz") {
        Compression::Xz
    } else if name.ends_with(".gz") {
        Compression::Gz
    } else if name.ends_with(".zst") {
        Compression::Zstd
    } else {
        Compression::Uncompressed
    }
}

/// Decompress a control/data member to its raw tar bytes.
pub fn decompress(bytes: &[u8], compression: Compression) -> Result<Vec<u8>, String> {
    match compression {
        Compression::Xz => {
            let mut out = Vec::new();
            lzma_rs::xz_decompress(&mut io::Cursor::new(bytes), &mut out)
                .map_err(|e| e.to_string())?;
            Ok(out)
        }
        Compression::Gz => {
            let mut out = Vec::new();
            flate2::read::GzDecoder::new(bytes)
                .read_to_end(&mut out)
                .map_err(|e| e.to_string())?;
            Ok(out)
        }
        Compression::Zstd => Err("zstd decompression is not linked yet".to_string()),
        Compression::Uncompressed => Ok(bytes.to_vec()),
    }
}

fn extract_control(
    control_tar: &[u8],
) -> Result<(PackageRecord, HashMap<String, Vec<u8>>), DebError> {
    let mut archive = tar::Archive::new(io::Cursor::new(control_tar));
    let mut control: Option<PackageRecord> = None;
    let mut files = HashMap::new();
    for entry in archive.entries().map_err(|e| DebError::Io(e.to_string()))? {
        let mut entry = entry.map_err(|e| DebError::Io(e.to_string()))?;
        let path = entry.path().map_err(|e| DebError::Io(e.to_string()))?;
        let name = path.to_string_lossy();
        let name = name.strip_prefix("./").unwrap_or(&name).to_string();
        let mut bytes = Vec::new();
        entry
            .read_to_end(&mut bytes)
            .map_err(|e| DebError::Io(e.to_string()))?;
        if name == "control" {
            let text = String::from_utf8_lossy(&bytes);
            let paragraph = deb822::parse(&text)
                .into_iter()
                .next()
                .ok_or(DebError::InvalidControl)?;
            control = Some(PackageRecord::from_paragraph(paragraph));
        }
        files.insert(name, bytes);
    }
    let control = control.ok_or(DebError::InvalidControl)?;
    Ok((control, files))
}

/// Extract the `data.tar.*` member into `dest`.
/// Extract the `data.tar.*` member into `dest`, returning the relative paths.
pub fn extract_data(
    data: &[u8],
    compression: Compression,
    dest: &std::path::Path,
) -> Result<Vec<String>, DebError> {
    let tar_bytes = decompress(data, compression).map_err(DebError::Io)?;
    unpack::extract(&tar_bytes, dest).map_err(|e| DebError::Io(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compression_detection() {
        assert_eq!(compression_of("control.tar.xz"), Compression::Xz);
        assert_eq!(compression_of("data.tar.gz"), Compression::Gz);
        assert_eq!(compression_of("data.tar.zst"), Compression::Zstd);
        assert_eq!(compression_of("data.tar"), Compression::Uncompressed);
    }

    #[test]
    fn rejects_non_deb() {
        assert!(parse(b"not a deb").is_err());
    }
}
