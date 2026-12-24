//! Debian dependency and relation parsing.

use crate::version::Version;

/// A version relation in a dependency, e.g. `(>= 1.0)`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Relation {
    pub op: Op,
    pub version: Version,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Op {
    Less,
    LessEqual,
    Equal,
    GreaterEqual,
    Greater,
}

impl Op {
    pub fn matches(&self, actual: &Version, required: &Version) -> bool {
        match self {
            Op::Less => actual.compare(required).is_lt(),
            Op::LessEqual => !actual.compare(required).is_gt(),
            Op::Equal => actual.compare(required).is_eq(),
            Op::GreaterEqual => !actual.compare(required).is_lt(),
            Op::Greater => actual.compare(required).is_gt(),
        }
    }
}

/// One package name plus optional version relation and architecture
/// qualifier: `libfoo:any (>= 1.0)`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Dependency {
    pub name: String,
    pub relation: Option<Relation>,
    pub architecture: Option<Architecture>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Architecture {
    Any,
    Native,
}

impl Dependency {
    /// Whether this dependency is satisfied by a candidate name and version.
    pub fn satisfied_by(&self, version: &Version) -> bool {
        match &self.relation {
            Some(relation) => relation.op.matches(version, &relation.version),
            None => true,
        }
    }
}

/// A dependency list such as `a, b (>= 1) | c`. Disjunction groups are the
/// top-level elements; each group is satisfied when any alternative matches.
pub type DependencyList = Vec<Vec<Dependency>>;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ParseError {
    pub offset: usize,
    pub message: String,
}

impl std::fmt::Display for ParseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "dependency parse error at {}: {}",
            self.offset, self.message
        )
    }
}

impl std::error::Error for ParseError {}

/// Parse `Depends:`/`Pre-Depends:`/`Conflicts:` style lists.
pub fn parse_list(input: &str) -> Result<DependencyList, ParseError> {
    let mut result: DependencyList = Vec::new();
    let mut group: Vec<Dependency> = Vec::new();

    for alternative in split_top_level(input, ',') {
        for term in split_top_level(alternative, '|') {
            let dependency = parse_dependency(term.trim())?;
            group.push(dependency);
        }
        if !group.is_empty() {
            result.push(std::mem::take(&mut group));
        }
    }
    if !group.is_empty() {
        result.push(group);
    }
    Ok(result)
}

fn split_top_level(input: &str, separator: char) -> Vec<&str> {
    let mut parts = Vec::new();
    let mut depth = 0usize;
    let mut start = 0usize;
    for (index, ch) in input.char_indices() {
        match ch {
            '(' | '[' | '<' => depth += 1,
            ')' | ']' | '>' => depth = depth.saturating_sub(1),
            c if c == separator && depth == 0 => {
                parts.push(&input[start..index]);
                start = index + ch.len_utf8();
            }
            _ => {}
        }
    }
    parts.push(&input[start..]);
    parts
}

fn parse_dependency(input: &str) -> Result<Dependency, ParseError> {
    let input = input.trim();
    if input.is_empty() {
        return Err(ParseError {
            offset: 0,
            message: "empty dependency".into(),
        });
    }

    // The package token ends at whitespace or a relation/profile delimiter.
    let token_end = input
        .find(|c: char| c.is_whitespace() || c == '(' || c == '[' || c == '<')
        .unwrap_or(input.len());
    let token = &input[..token_end];

    // Architecture qualifier, e.g. `libfoo:any` or `libfoo:arm64`.
    let (name, architecture) = match token.split_once(':') {
        Some((name, qualifier)) => {
            let architecture = match qualifier {
                "any" => Some(Architecture::Any),
                "native" => Some(Architecture::Native),
                _ => None, // concrete architectures are parsed but not matched here
            };
            (name.trim(), architecture)
        }
        None => (token.trim(), None),
    };

    if name.is_empty() {
        return Err(ParseError {
            offset: 0,
            message: "missing package name".into(),
        });
    }

    // Version relation in the remaining parentheses.
    let rest = input[token_end..].trim();
    let relation = if let Some(open) = rest.find('(') {
        let close = rest.rfind(')').ok_or_else(|| ParseError {
            offset: token_end + open,
            message: "unterminated version relation".into(),
        })?;
        let inner = &rest[open + 1..close];
        parse_relation(inner).map_err(|message| ParseError {
            offset: token_end + open,
            message,
        })?
    } else {
        None
    };

    Ok(Dependency {
        name: name.to_string(),
        relation,
        architecture,
    })
}

fn parse_relation(inner: &str) -> Result<Option<Relation>, String> {
    let inner = inner.trim();
    if inner.is_empty() {
        return Ok(None);
    }
    for (op_text, op) in [
        ("<=", Op::LessEqual),
        (">=", Op::GreaterEqual),
        ("<<", Op::Less),
        (">>", Op::Greater),
        ("=", Op::Equal),
    ] {
        if let Some(version) = inner.strip_prefix(op_text) {
            let version = Version::parse(version.trim())
                .map_err(|e| format!("bad version in relation: {e}"))?;
            return Ok(Some(Relation { op, version }));
        }
    }
    Err(format!("unknown relation operator in `{inner}`"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_simple_and_versioned_dependencies() {
        let list = parse_list("a, b (>= 1.0), c (<< 2)").unwrap();
        assert_eq!(list.len(), 3);
        assert_eq!(list[0][0].name, "a");
        assert_eq!(list[0][0].relation, None);
        assert_eq!(list[1][0].name, "b");
        assert_eq!(list[1][0].relation.as_ref().unwrap().op, Op::GreaterEqual);
        assert_eq!(list[2][0].relation.as_ref().unwrap().op, Op::Less);
    }

    #[test]
    fn parses_alternatives() {
        let list = parse_list("a | b, c").unwrap();
        assert_eq!(list.len(), 2);
        assert_eq!(list[0].len(), 2);
        assert_eq!(list[0][0].name, "a");
        assert_eq!(list[0][1].name, "b");
        assert_eq!(list[1][0].name, "c");
    }

    #[test]
    fn parses_architecture_qualifier() {
        let list = parse_list("libfoo:any").unwrap();
        assert_eq!(list[0][0].name, "libfoo");
        assert_eq!(list[0][0].architecture, Some(Architecture::Any));
    }

    #[test]
    fn matches_relations() {
        let dep = &parse_list("b (>= 1.0)").unwrap()[0][0];
        assert!(dep.satisfied_by(&Version::parse("1.0").unwrap()));
        assert!(dep.satisfied_by(&Version::parse("2.0").unwrap()));
        assert!(!dep.satisfied_by(&Version::parse("0.9").unwrap()));
    }

    #[test]
    fn nested_parens_do_not_split_alternatives() {
        // A build profile like <!nocheck> contains angle brackets.
        let list = parse_list("a (>= 1) [amd64], b").unwrap();
        assert_eq!(list.len(), 2);
        assert_eq!(list[0][0].name, "a");
        assert_eq!(list[1][0].name, "b");
    }
}
