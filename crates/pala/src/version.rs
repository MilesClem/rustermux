//! Debian version comparison, matching `dpkg --compare-versions`.

use std::cmp::Ordering;

/// A parsed Debian version: `[epoch:]upstream[-revision]`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Version {
    pub epoch: u32,
    pub upstream: String,
    pub revision: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum VersionError {
    Empty,
    InvalidEpoch,
    InvalidCharacter,
}

impl std::fmt::Display for VersionError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Empty => f.write_str("version string is empty"),
            Self::InvalidEpoch => f.write_str("epoch is not a number"),
            Self::InvalidCharacter => f.write_str("version contains a non-ASCII character"),
        }
    }
}

impl std::error::Error for VersionError {}

impl Version {
    /// Parse `1:2.3.4-5`, `2.3.4`, or `2.3.4-5ubuntu1`.
    pub fn parse(text: &str) -> Result<Self, VersionError> {
        if text.is_empty() {
            return Err(VersionError::Empty);
        }
        if !text.is_ascii() {
            return Err(VersionError::InvalidCharacter);
        }

        let (epoch, rest) = match text.split_once(':') {
            Some((epoch, rest)) => {
                let epoch = epoch
                    .parse::<u32>()
                    .map_err(|_| VersionError::InvalidEpoch)?;
                (epoch, rest)
            }
            None => (0, text),
        };

        let (upstream, revision) = match rest.split_once('-') {
            Some((upstream, revision)) => (upstream, Some(revision)),
            None => (rest, None),
        };
        if upstream.is_empty() {
            return Err(VersionError::Empty);
        }

        Ok(Self {
            epoch,
            upstream: upstream.to_string(),
            revision: revision.map(str::to_string),
        })
    }

    pub fn compare(&self, other: &Self) -> Ordering {
        self.epoch
            .cmp(&other.epoch)
            .then_with(|| compare_version_part(&self.upstream, &other.upstream))
            .then_with(|| compare_revision(self.revision.as_deref(), other.revision.as_deref()))
    }
}

fn compare_revision(a: Option<&str>, b: Option<&str>) -> Ordering {
    match (a, b) {
        (None, None) => Ordering::Equal,
        // A missing revision sorts before any present revision.
        (None, Some(_)) => Ordering::Less,
        (Some(_), None) => Ordering::Greater,
        (Some(a), Some(b)) => compare_version_part(a, b),
    }
}

/// Compare one dot-separated version component.
///
/// Non-digit runs compare lexically, digit runs compare numerically; `~`
/// sorts before everything, letters sort after digits.
fn compare_version_part(a: &str, b: &str) -> Ordering {
    let mut ai = a.as_bytes().iter().copied().peekable();
    let mut bi = b.as_bytes().iter().copied().peekable();

    loop {
        let a_char = ai.peek().copied();
        let b_char = bi.peek().copied();

        let order = match (a_char, b_char) {
            (None, None) => return Ordering::Equal,
            (None, Some(_)) => return Ordering::Less,
            (Some(a), None) => {
                // `~` sorts before the end of the string (a pre-release marker).
                return if a == b'~' {
                    Ordering::Less
                } else {
                    Ordering::Greater
                };
            }
            (Some(a), Some(b)) => compare_char(a, b),
        };
        if order != Ordering::Equal {
            return order;
        }

        if a_char.is_some_and(|c| c.is_ascii_digit()) {
            let an = read_number(&mut ai);
            let bn = read_number(&mut bi);
            match an.cmp(&bn) {
                Ordering::Equal => continue,
                other => return other,
            }
        } else {
            ai.next();
            bi.next();
        }
    }
}

fn compare_char(a: u8, b: u8) -> Ordering {
    if a == b {
        return Ordering::Equal;
    }
    if a == b'~' {
        return Ordering::Less;
    }
    if b == b'~' {
        return Ordering::Greater;
    }
    // Letters sort after every digit (e.g. `1.0a` > `1.0.1`).
    let a_digit = a.is_ascii_digit();
    let b_digit = b.is_ascii_digit();
    // Two digits compare as a numeric run (handled by read_number), not
    // character by character, so report them equal here.
    if a_digit && b_digit {
        return Ordering::Equal;
    }
    if a_digit && !b_digit {
        return Ordering::Less;
    }
    if !a_digit && b_digit {
        return Ordering::Greater;
    }
    a.cmp(&b)
}

fn read_number<I: Iterator<Item = u8>>(iter: &mut std::iter::Peekable<I>) -> u64 {
    let mut value = 0u64;
    while let Some(&c) = iter.peek() {
        if !c.is_ascii_digit() {
            break;
        }
        value = value.saturating_mul(10).saturating_add(u64::from(c - b'0'));
        iter.next();
    }
    value
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cmp::Ordering::*;

    fn assert_order(a: &str, b: &str, expected: Ordering) {
        let a = Version::parse(a).unwrap();
        let b = Version::parse(b).unwrap();
        assert_eq!(a.compare(&b), expected, "{a:?} vs {b:?}");
    }

    #[test]
    fn dpkg_reference_comparisons() {
        assert_order("1.0", "1.1", Less);
        assert_order("1.1", "1.10", Less);
        assert_order("1.10", "1.2", Greater);
        assert_order("1.0~rc1", "1.0", Less);
        assert_order("1.0", "1.0-1", Less);
        assert_order("1.0-1", "1.0-2", Less);
        assert_order("1.0-1ubuntu1", "1.0-2", Less);
        assert_order("2.0", "10.0", Less);
        assert_order("1.0a", "1.0", Greater);
        assert_order("1.0", "1.0.0", Less);
        assert_order("1:1.0", "2.0", Greater);
        assert_order("1:1.0", "1:1.0", Equal);
        assert_order("1.0-1", "1.0.1-1", Less);
    }

    #[test]
    fn epoch_dominates_upstream() {
        assert_order("1:0.1", "2:0.0", Less);
        assert_order("0:1.0", "1.0", Equal);
    }

    #[test]
    fn parse_errors() {
        assert!(Version::parse("").is_err());
        assert!(Version::parse("1:").is_err());
        assert!(Version::parse("x:1.0").is_err());
        assert!(Version::parse("1.é").is_err());
    }
}
