//! RFC822/deb822 paragraph parsing for `Packages`, `control` and `status`.

/// One deb822 paragraph: ordered `Field: value` pairs.
///
/// Values may wrap across lines (continuation lines start with a space or
/// tab). Blank lines separate paragraphs.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Paragraph {
    /// `(field, value)` in source order, field names lowercased.
    fields: Vec<(String, String)>,
}

impl Paragraph {
    pub fn field(&self, name: &str) -> Option<&str> {
        self.fields
            .iter()
            .find(|(field, _)| field.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }

    pub fn all(&self, name: &str) -> impl Iterator<Item = &str> {
        self.fields
            .iter()
            .filter(move |(field, _)| field.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }

    pub fn fields(&self) -> impl Iterator<Item = (&str, &str)> {
        self.fields
            .iter()
            .map(|(field, value)| (field.as_str(), value.as_str()))
    }

    /// Render the paragraph back to deb822 text (no trailing blank line).
    pub fn render(&self) -> String {
        let mut out = String::new();
        for (field, value) in &self.fields {
            out.push_str(field);
            out.push_str(": ");
            let mut lines = value.split('\n');
            if let Some(first) = lines.next() {
                out.push_str(first);
                out.push('\n');
            }
            for continuation in lines {
                out.push(' ');
                out.push_str(continuation);
                out.push('\n');
            }
        }
        out
    }
}

/// Parse a deb822 document into paragraphs.
pub fn parse(input: &str) -> Vec<Paragraph> {
    let mut paragraphs = Vec::new();
    let mut current = Paragraph::default();
    let mut pending: Option<(String, String)> = None;

    for line in input.split('\n') {
        let line = line.strip_suffix('\r').unwrap_or(line);

        if line.is_empty() {
            if pending.is_some() {
                current.fields.push(pending.take().unwrap());
            }
            if !current.fields.is_empty() {
                paragraphs.push(std::mem::take(&mut current));
            }
            continue;
        }

        // Continuation line: append to the previous value.
        if line.starts_with(' ') || line.starts_with('\t') {
            if let Some((_, value)) = pending.as_mut() {
                value.push('\n');
                value.push_str(line.trim_start());
            }
            continue;
        }

        // A new field ends the previous one.
        if let Some(previous) = pending.take() {
            current.fields.push(previous);
        }

        match line.split_once(':') {
            Some((name, value)) => {
                // Keep the original field spelling so `render` round-trips
                // `Packages`/`status`; lookups are case-insensitive.
                let name = name.trim();
                let value = value.trim_start();
                pending = Some((name.to_string(), value.to_string()));
            }
            None => {
                // A malformed line without a colon: treat as a continuation of
                // the previous field to match dpkg's lenient reader.
                if let Some((_, value)) = pending.as_mut() {
                    value.push('\n');
                    value.push_str(line);
                }
            }
        }
    }

    if let Some(previous) = pending.take() {
        current.fields.push(previous);
    }
    if !current.fields.is_empty() {
        paragraphs.push(current);
    }

    paragraphs
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_multiple_paragraphs() {
        let input = "\
Package: bash
Version: 5.3.9
Depends: libandroid-support

Package: dash
Version: 0.5.12
";
        let paragraphs = parse(input);
        assert_eq!(paragraphs.len(), 2);
        assert_eq!(paragraphs[0].field("Package"), Some("bash"));
        assert_eq!(paragraphs[0].field("Version"), Some("5.3.9"));
        assert_eq!(paragraphs[1].field("Package"), Some("dash"));
    }

    #[test]
    fn joins_continuation_lines() {
        let input = "\
Package: libfoo
Description: a short description
 longer description line
 even longer
";
        let paragraphs = parse(input);
        assert_eq!(paragraphs.len(), 1);
        assert_eq!(
            paragraphs[0].field("Description"),
            Some("a short description\nlonger description line\neven longer")
        );
    }

    #[test]
    fn lowercases_field_names_and_keeps_multiple() {
        let input = "Package: a\nProvides: x\nProvides: y\n";
        let paragraphs = parse(input);
        let provides: Vec<_> = paragraphs[0].all("provides").collect();
        assert_eq!(provides, ["x", "y"]);
    }

    #[test]
    fn tolerates_crlf_and_no_trailing_newline() {
        let input = "Package: a\r\nVersion: 1\r\n";
        let paragraphs = parse(input);
        assert_eq!(paragraphs[0].field("version"), Some("1"));
        assert_eq!(parse("Package: a").len(), 1);
    }
}
