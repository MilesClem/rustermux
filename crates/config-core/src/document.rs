//! A bounded, source-preserving TOML v1 document.

use crate::schema::{ConfigValue, Snapshot, defaults, paths, validate_shortcuts, validate_value};
use serde::Serialize;
use std::{collections::BTreeMap, ops::Range};
use toml_edit::{Document as Parsed, Item, Key, TableLike, Value, ser::ValueSerializer};

pub const MAX_BYTES: usize = 128 * 1024;

#[derive(Debug)]
pub struct Document {
    pub source: String,
    pub snapshot: Snapshot,
    pub warnings: Vec<String>,
    has_version: bool,
}

impl Document {
    pub fn parse(source: &str) -> Result<Self, String> {
        let parsed = syntax(source)?;
        let mut snapshot = defaults();
        let has_version = parsed.as_table().contains_key("version");
        if let Some(version) = parsed.as_table().get("version")
            && version.as_integer() != Some(1)
        {
            return Err(format!(
                "Unsupported config version at {}. Expected version = 1.",
                location(source, parsed.as_table().key("version").and_then(Key::span))
            ));
        }

        let mut unknown = Vec::new();
        validate_table(source, parsed.as_table(), "", &mut snapshot, &mut unknown)?;
        validate_shortcuts(&snapshot)?;

        let mut warnings = Vec::new();
        if !has_version {
            warnings.push("Missing version; using version 1.".into());
        }
        if !unknown.is_empty() {
            unknown.sort_unstable_by(|a, b| a.encode_utf16().cmp(b.encode_utf16()));
            let mut text = format!(
                "Unknown settings ignored: {}",
                unknown[..unknown.len().min(8)].join(", ")
            );
            text.push_str(if unknown.len() > 8 { ", …." } else { "." });
            warnings.push(text);
        }
        Ok(Self {
            source: source.into(),
            snapshot,
            warnings,
            has_version,
        })
    }

    pub fn has_version(&self) -> bool {
        self.has_version
    }

    pub fn set(&self, path: &str, value: ConfigValue) -> Result<Self, String> {
        Self::parse(&patch(&self.source, path, value)?)
    }

    /// Apply all missing-file migration values before checking cross-key constraints.
    pub fn apply_legacy(
        &self,
        edits: impl IntoIterator<Item = (String, ConfigValue)>,
    ) -> Result<Self, String> {
        let mut source = self.source.clone();
        for (path, value) in edits {
            source = patch(&source, &path, value)?;
        }
        Self::parse(&source)
    }
}

fn syntax(source: &str) -> Result<Parsed<&str>, String> {
    if source.len() > MAX_BYTES {
        return Err(format!("Configuration exceeds {MAX_BYTES} bytes."));
    }
    Parsed::parse(source)
        .map_err(|error| format!("{} at {}", error.message(), location(source, error.span())))
}

fn validate_table(
    source: &str,
    table: &dyn TableLike,
    parent: &str,
    snapshot: &mut Snapshot,
    unknown: &mut Vec<String>,
) -> Result<(), String> {
    for (key, item) in table.iter() {
        let key_path = Key::new(key).to_string();
        let path = if parent.is_empty() {
            key_path
        } else {
            format!("{parent}.{key_path}")
        };
        let known = snapshot.contains_key(&path);
        let section = paths().any(|known_path| {
            known_path
                .strip_prefix(path.as_str())
                .is_some_and(|rest| rest.starts_with('.'))
        });
        let invalid = || {
            let at = location(
                source,
                table.key(key).and_then(Key::span).or_else(|| item.span()),
            );
            format!("Invalid value for {path} at {at}. Compare the bundled defaults.")
        };
        if known {
            let decoded = config_item(item)
                .and_then(|value| validate_value(&path, value))
                .ok_or_else(invalid)?;
            snapshot.insert(path, decoded);
            continue;
        }
        if !section {
            unknown.push(path.clone());
        }
        if let Some(child) = item.as_table_like() {
            validate_table(source, child, &path, snapshot, unknown)?;
        } else if section {
            return Err(invalid());
        }
    }
    Ok(())
}

fn location(source: &str, span: Option<Range<usize>>) -> String {
    let offset = span.map_or(0, |span| span.start.min(source.len()));
    let before = source.get(..offset).unwrap_or("");
    let line = before
        .as_bytes()
        .iter()
        .filter(|&&byte| byte == b'\n')
        .count()
        + 1;
    let column = before.rsplit('\n').next().unwrap_or("").chars().count() + 1;
    format!("line {line}, column {column}")
}

fn config_item(item: &Item) -> Option<ConfigValue> {
    if let Some(table) = item.as_table_like() {
        let values = table
            .iter()
            .map(|(key, value)| Some((key.into(), config_item(value)?)))
            .collect::<Option<BTreeMap<_, _>>>()?;
        return Some(ConfigValue::Table(values));
    }
    config_value(item.as_value()?)
}

fn config_value(value: &Value) -> Option<ConfigValue> {
    match value {
        Value::String(value) => Some(ConfigValue::String(value.value().clone())),
        Value::Boolean(value) => Some(ConfigValue::Boolean(*value.value())),
        Value::Integer(value) => Some(ConfigValue::Integer(*value.value())),
        Value::Float(value) => Some(ConfigValue::Float(*value.value())),
        Value::Array(array) => array
            .iter()
            .map(config_value)
            .collect::<Option<Vec<_>>>()
            .map(ConfigValue::Array),
        Value::InlineTable(table) => table
            .iter()
            .map(|(key, value)| Some((key.into(), config_value(value)?)))
            .collect::<Option<BTreeMap<_, _>>>()
            .map(ConfigValue::Table),
        // Unknown TOML datetimes stay in the source instead of becoming configuration values.
        Value::Datetime(_) => None,
    }
}

fn patch(source: &str, path: &str, value: ConfigValue) -> Result<String, String> {
    let expected =
        validate_value(path, value).ok_or_else(|| format!("Invalid value for {path}."))?;
    let original = syntax(source)?;
    let parts: Vec<_> = path.split('.').collect();
    let encoded = expected
        .serialize(ValueSerializer::new())
        .map_err(|error| format!("Could not encode {path}: {error}"))?
        .to_string();
    let newline = if source.contains("\r\n") {
        "\r\n"
    } else {
        "\n"
    };
    let valid = |candidate: &str| {
        let Ok(changed) = syntax(candidate) else {
            return false;
        };
        let actual = find_item(changed.as_table(), &parts)
            .and_then(config_item)
            .and_then(|value| validate_value(path, value));
        actual.as_ref() == Some(&expected)
            && unaffected(original.as_table(), changed.as_table(), &parts)
    };
    let try_patch = |span: Range<usize>, replacement: &str| {
        let prefix = source.get(..span.start)?;
        let suffix = source.get(span.end..)?;
        let candidate = [prefix, replacement, suffix].concat();
        valid(&candidate).then_some(candidate)
    };

    if let Some(item) = find_item(original.as_table(), &parts) {
        if let Some(span) = item.as_value().and_then(Value::span)
            && let Some(candidate) = try_patch(span, &encoded)
        {
            return Ok(candidate);
        }
    } else if let Some((section, leaf)) = path.split_once('.') {
        if let Some(parent) = original.as_table().get(section) {
            if let Some(table) = parent.as_table()
                && !table.is_implicit()
                && !table.is_dotted()
                && let Some(span) = table.span()
            {
                let newline_at = source[span.start..]
                    .find('\n')
                    .map(|offset| span.start + offset + 1);
                let index = newline_at.unwrap_or(source.len());
                let separator = if newline_at.is_some() { "" } else { newline };
                let line = format!("{separator}{leaf} = {encoded}{newline}");
                if let Some(candidate) = try_patch(index..index, &line) {
                    return Ok(candidate);
                }
            } else if let Some(table) = parent.as_inline_table()
                && !table.is_dotted()
                && let Some(span) = table.span()
            {
                let index = span.end - 1;
                let separator = if table.is_empty() { " " } else { ", " };
                let insert = format!("{separator}{leaf} = {encoded} ");
                if let Some(candidate) = try_patch(index..index, &insert) {
                    return Ok(candidate);
                }
            }
        }
        let append = format!("{newline}[{section}]{newline}{leaf} = {encoded}{newline}");
        if let Some(candidate) = try_patch(source.len()..source.len(), &append) {
            return Ok(candidate);
        }
        let dotted = format!("{path} = {encoded}{newline}");
        if let Some(candidate) = try_patch(0..0, &dotted) {
            return Ok(candidate);
        }
    } else if let Some(candidate) = try_patch(0..0, &format!("{path} = {encoded}{newline}")) {
        return Ok(candidate);
    }

    Err(format!(
        "Cannot safely edit {path} in this TOML layout. Edit the key in the file and reload."
    ))
}

fn find_item<'a>(table: &'a dyn TableLike, parts: &[&str]) -> Option<&'a Item> {
    let (first, remaining) = parts.split_first()?;
    let item = table.get(first)?;
    if remaining.is_empty() {
        Some(item)
    } else {
        find_item(item.as_table_like()?, remaining)
    }
}

// The patch may add the missing parent table. Apart from the selected path,
// all existing TOML values and all unrelated key names must remain identical.
fn unaffected(original: &dyn TableLike, changed: &dyn TableLike, parts: &[&str]) -> bool {
    let Some((first, remaining)) = parts.split_first() else {
        return false;
    };
    for (name, value) in original.iter() {
        if name != *first
            && !changed
                .get(name)
                .is_some_and(|other| equivalent(value, other))
        {
            return false;
        }
    }
    if changed
        .iter()
        .any(|(name, _)| name != *first && !original.contains_key(name))
    {
        return false;
    }
    if remaining.is_empty() {
        return true;
    }
    let Some(new_table) = changed.get(first).and_then(Item::as_table_like) else {
        return false;
    };
    match original.get(first) {
        Some(item) => item
            .as_table_like()
            .is_some_and(|table| unaffected(table, new_table, remaining)),
        None => new_table.len() == 1 && new_table.contains_key(remaining[0]),
    }
}

fn equivalent(a: &Item, b: &Item) -> bool {
    match (a, b) {
        (Item::None, Item::None) => true,
        (Item::ArrayOfTables(a), Item::ArrayOfTables(b)) => {
            a.len() == b.len() && a.iter().zip(b.iter()).all(|(a, b)| equal_tables(a, b))
        }
        (a, b) if a.is_table_like() && b.is_table_like() => {
            equal_tables(a.as_table_like().unwrap(), b.as_table_like().unwrap())
        }
        (Item::Value(a), Item::Value(b)) => equal_values(a, b),
        _ => false,
    }
}

fn equal_tables(a: &dyn TableLike, b: &dyn TableLike) -> bool {
    a.len() == b.len()
        && a.iter()
            .all(|(key, value)| b.get(key).is_some_and(|other| equivalent(value, other)))
}

fn equal_values(a: &Value, b: &Value) -> bool {
    match (a, b) {
        (Value::String(a), Value::String(b)) => a.value() == b.value(),
        (Value::Boolean(a), Value::Boolean(b)) => a.value() == b.value(),
        (Value::Integer(a), Value::Integer(b)) => a.value() == b.value(),
        (Value::Float(a), Value::Float(b)) => {
            a.value().to_bits() == b.value().to_bits() || (a.value().is_nan() && b.value().is_nan())
        }
        (Value::Datetime(a), Value::Datetime(b)) => a.value() == b.value(),
        (Value::InlineTable(a), Value::InlineTable(b)) => equal_tables(a, b),
        (Value::Array(a), Value::Array(b)) => {
            a.len() == b.len() && a.iter().zip(b.iter()).all(|(a, b)| equal_values(a, b))
        }
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_version_one_values_match_all_compiled_defaults() {
        let template = include_str!("../../../android/assets/rustermux/default-config.toml");
        let parsed = Document::parse(template).expect("bundled defaults");
        assert!(parsed.has_version());
        assert!(parsed.warnings.is_empty(), "{:?}", parsed.warnings);
        assert_eq!(parsed.snapshot, defaults());
    }

    #[test]
    fn patches_only_the_selected_literal_and_preserves_future_data() {
        let source = "# title\r\nversion = 1\r\n[interface] # heading\r\nkeep-screen-on = false   # 📱 preserve\r\nunknown = [\"# not a comment\", 1987-07-05]\r\n[[custom.targets]]\r\nname = \"copy me\"\r\n";
        let parsed = Document::parse(source).expect("valid configuration");
        assert!(parsed.warnings[0].contains("Unknown settings ignored"));
        let changed = parsed
            .set("interface.keep-screen-on", ConfigValue::Boolean(true))
            .unwrap();
        assert_eq!(changed.source, source.replace("false", "true"));
        assert_eq!(changed.warnings, parsed.warnings);
    }

    #[test]
    fn inserts_into_standard_inline_or_dotted_layouts() {
        for source in [
            "version = 1\n[terminal] # comment\nbell = \"beep\"\n",
            "version = 1\nterminal = { bell = \"beep\" } # comment\n",
            "version = 1\nterminal.bell = \"beep\" # comment\n",
            "version = 1\n# comment\n",
        ] {
            let parsed = Document::parse(source).unwrap();
            let changed = parsed
                .set(
                    "terminal.osc52-clipboard",
                    ConfigValue::String("confirm".into()),
                )
                .unwrap();
            assert!(changed.source.contains("# comment"));
            assert_eq!(
                changed.snapshot["terminal.osc52-clipboard"],
                ConfigValue::String("confirm".into())
            );
            assert_eq!(
                changed.snapshot["terminal.bell"],
                parsed.snapshot["terminal.bell"]
            );
        }
    }

    #[test]
    fn rejects_invalid_types_bounds_version_and_derived_rules() {
        for (source, diagnostic) in [
            ("version = 2", "Unsupported config version"),
            (
                "terminal.cursor-blink-ms = 99",
                "Invalid value for terminal.cursor-blink-ms",
            ),
            (
                "terminal.osc52-clipboard = true",
                "Invalid value for terminal.osc52-clipboard",
            ),
            ("terminal = 1", "Invalid value for terminal"),
            (
                "fonts.custom-path = 'sub/../custom.ttf'",
                "Invalid value for fonts.custom-path",
            ),
            (
                "colors.ansi = { '01' = '#ffffff' }",
                "Invalid value for colors.ansi",
            ),
            (
                "icons.keyboard = 0xd800",
                "Invalid value for icons.keyboard",
            ),
            (
                "extra-keys.rows = [[{ key = 'X', popup = { key = 'Y', popup = 'Z' } }]]",
                "Invalid value for extra-keys.rows",
            ),
            (
                "shortcuts.toggle-control = 'ctrl+space'",
                "Invalid value for shortcuts.toggle-control",
            ),
            (
                "shortcuts.rename = 'N'",
                "shortcuts.rename conflicts with shortcuts.create",
            ),
            (
                "shortcuts.rename = 'Escape'",
                "shortcuts.rename uses Escape",
            ),
            (
                "shortcuts.rename = 'shift+ctrl+shift+r'",
                "Invalid value for shortcuts.rename",
            ),
        ] {
            let error = Document::parse(source).unwrap_err();
            assert!(error.contains(diagnostic), "{error}");
        }
        assert!(
            Document::parse(&"#".repeat(MAX_BYTES + 1))
                .unwrap_err()
                .contains(&MAX_BYTES.to_string())
        );
        let nested = format!("invalid = {}1{}", "[".repeat(10_000), "]".repeat(10_000));
        assert!(Document::parse(&nested).is_err());
    }

    #[test]
    fn checks_shortcut_conflicts_after_all_legacy_edits() {
        let parsed = Document::parse("version = 1\n").unwrap();
        let updated = parsed
            .apply_legacy([
                ("shortcuts.create".into(), ConfigValue::String("r".into())),
                ("shortcuts.rename".into(), ConfigValue::String("n".into())),
            ])
            .unwrap();
        assert_eq!(
            updated.snapshot["shortcuts.create"],
            ConfigValue::String("r".into())
        );
        assert_eq!(
            updated.snapshot["shortcuts.rename"],
            ConfigValue::String("n".into())
        );
    }
}
