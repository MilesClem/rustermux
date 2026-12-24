//! `ar` archive parsing for the `.deb` container.
//!
//! A `.deb` is a Unix `ar` archive (`!<arch>\n`) holding `debian-binary`,
//! `control.tar.*` and `data.tar.*` members.

use std::io;

const GLOBAL_HEADER: &[u8] = b"!<arch>\n";
const MEMBER_HEADER_LEN: usize = 60;

/// One `ar` member.
#[derive(Clone, Debug)]
pub struct Member {
    pub name: String,
    pub data: Vec<u8>,
}

#[derive(Clone, Debug)]
pub enum ArError {
    NotAnArArchive,
    TruncatedHeader,
    TruncatedData,
    BadName,
}

impl std::fmt::Display for ArError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NotAnArArchive => f.write_str("not an ar archive"),
            Self::TruncatedHeader => f.write_str("truncated ar member header"),
            Self::TruncatedData => f.write_str("truncated ar member data"),
            Self::BadName => f.write_str("malformed ar member name"),
        }
    }
}

impl std::error::Error for ArError {}

impl From<ArError> for io::Error {
    fn from(error: ArError) -> Self {
        io::Error::new(io::ErrorKind::InvalidData, error)
    }
}

/// Parse an `ar` archive into its members.
pub fn parse(bytes: &[u8]) -> Result<Vec<Member>, ArError> {
    if !bytes.starts_with(GLOBAL_HEADER) {
        return Err(ArError::NotAnArArchive);
    }
    let mut members = Vec::new();
    let mut offset = GLOBAL_HEADER.len();
    while offset < bytes.len() {
        if offset + MEMBER_HEADER_LEN > bytes.len() {
            return Err(ArError::TruncatedHeader);
        }
        let header = &bytes[offset..offset + MEMBER_HEADER_LEN];
        let name = parse_name(&header[0..16])?;
        let size = parse_decimal(&header[48..58])?;
        let data_start = offset + MEMBER_HEADER_LEN;
        let data_end = data_start.checked_add(size).ok_or(ArError::TruncatedData)?;
        if data_end > bytes.len() {
            return Err(ArError::TruncatedData);
        }
        members.push(Member {
            name,
            data: bytes[data_start..data_end].to_vec(),
        });
        // Member data is padded to an even boundary.
        offset = data_end + (size & 1);
    }
    Ok(members)
}

fn parse_name(field: &[u8]) -> Result<String, ArError> {
    // GNU ar names end with `/`, BSD/POSIX names are space- or NUL-padded.
    let end = field
        .iter()
        .position(|&b| b == b'/' || b == b' ' || b == b'\0')
        .unwrap_or(field.len());
    String::from_utf8(field[..end].to_vec()).map_err(|_| ArError::BadName)
}

fn parse_decimal(field: &[u8]) -> Result<usize, ArError> {
    let text = std::str::from_utf8(field).map_err(|_| ArError::TruncatedHeader)?;
    text.trim()
        .parse::<usize>()
        .map_err(|_| ArError::TruncatedHeader)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn member(name: &str, data: &[u8]) -> Vec<u8> {
        let mut header = [b' '; MEMBER_HEADER_LEN];
        let mut name_field = [b' '; 16];
        let n = name.len().min(15);
        name_field[..n].copy_from_slice(&name.as_bytes()[..n]);
        name_field[n] = b'/'; // GNU ar name terminator
        header[0..16].copy_from_slice(&name_field);
        let size = format!("{}", data.len());
        header[48..48 + size.len()].copy_from_slice(size.as_bytes());
        header[58] = b'`'; // ar header magic
        header[59] = b'\n';
        let mut out = Vec::new();
        out.extend_from_slice(&header);
        out.extend_from_slice(data);
        if data.len() & 1 == 1 {
            out.push(b'\n');
        }
        out
    }

    #[test]
    fn parses_deb_members() {
        let mut deb = GLOBAL_HEADER.to_vec();
        deb.extend(member("debian-binary", b"2.0\n"));
        deb.extend(member("control.tar.gz", b"CONTROL"));
        deb.extend(member("data.tar.xz", b"DATA"));
        let members = parse(&deb).unwrap();
        assert_eq!(members.len(), 3);
        assert_eq!(members[0].name, "debian-binary");
        assert_eq!(members[0].data, b"2.0\n");
        assert_eq!(members[1].name, "control.tar.gz");
        assert_eq!(members[2].name, "data.tar.xz");
        assert_eq!(members[2].data, b"DATA");
    }

    #[test]
    fn rejects_non_archive() {
        assert!(parse(b"not an archive").is_err());
    }

    #[test]
    fn handles_odd_size_padding() {
        let mut deb = GLOBAL_HEADER.to_vec();
        deb.extend(member("debian-binary", b"x")); // size 1 -> padded
        let members = parse(&deb).unwrap();
        assert_eq!(members[0].data, b"x");
    }
}
