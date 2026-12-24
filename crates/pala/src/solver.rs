//! Dependency resolution: turn a requested change into a transaction.
//!
//! `resolve_install` walks `Depends`/`Pre-Depends` transitively, matches
//! version relations and `Provides`, and reports `Conflicts`/`Breaks`.

use std::collections::{HashMap, HashSet};

use crate::control::PackageRecord;
use crate::db::Database;
use crate::version::Version;

/// A package to install/upgrade, with its previous installed version if any.
#[derive(Clone, Debug)]
pub struct Install {
    pub name: String,
    pub version: Version,
    pub from: Option<Version>,
    pub automatic: bool,
}

/// The computed change set.
#[derive(Clone, Debug, Default)]
pub struct Transaction {
    pub install: Vec<Install>,
    pub remove: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SolveError {
    NoCandidate(String),
    UnsatisfiableDependency {
        package: String,
        dependency: String,
    },
    Conflict {
        package: String,
        conflicting: String,
    },
}

impl std::fmt::Display for SolveError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NoCandidate(p) => write!(f, "no installable candidate for `{p}`"),
            Self::UnsatisfiableDependency {
                package,
                dependency,
            } => {
                write!(
                    f,
                    "package `{package}` has unsatisfiable dependency `{dependency}`"
                )
            }
            Self::Conflict {
                package,
                conflicting,
            } => {
                write!(f, "package `{package}` conflicts with `{conflicting}`")
            }
        }
    }
}

impl std::error::Error for SolveError {}

/// A repository index used by the solver: package name -> available versions.
pub struct Solver {
    index: HashMap<String, Vec<PackageRecord>>,
    provides: HashMap<String, Vec<String>>,
    db: Database,
}

impl Solver {
    pub fn new(index: &[PackageRecord], db: Database) -> Self {
        let mut by_name: HashMap<String, Vec<PackageRecord>> = HashMap::new();
        for record in index {
            if let Some(name) = record.name() {
                by_name
                    .entry(name.to_string())
                    .or_default()
                    .push(record.clone());
            }
        }
        // Keep every name's versions sorted, newest first.
        for versions in by_name.values_mut() {
            versions.sort_by(|a, b| {
                b.version()
                    .unwrap_or_else(|_| Version::parse("0").unwrap())
                    .compare(&a.version().unwrap_or_else(|_| Version::parse("0").unwrap()))
            });
        }

        let mut provides: HashMap<String, Vec<String>> = HashMap::new();
        for record in index {
            if let Some(name) = record.name() {
                for provided in record.provides() {
                    provides
                        .entry(provided.to_string())
                        .or_default()
                        .push(name.to_string());
                }
            }
        }

        Self {
            index: by_name,
            provides,
            db,
        }
    }

    /// The newest available version of a package.
    pub fn candidate(&self, name: &str) -> Option<&PackageRecord> {
        self.index.get(name).and_then(|v| v.first())
    }

    /// Resolve installing `package` (and its dependencies).
    pub fn resolve_install(&self, package: &str) -> Result<Transaction, SolveError> {
        let mut transaction = Transaction::default();
        let mut visited: HashSet<String> = HashSet::new();
        self.enqueue(package, false, &mut transaction, &mut visited)?;
        Ok(transaction)
    }

    /// Resolve removing `package`, refusing when other installed packages
    /// still depend on it.
    pub fn resolve_remove(&self, package: &str) -> Result<Transaction, SolveError> {
        let provider = self
            .db
            .provider_of(package)
            .ok_or_else(|| SolveError::NoCandidate(package.to_string()))?;
        let name = provider.name.clone();
        let reverse = self.reverse_dependencies(&name);
        if !reverse.is_empty() {
            return Err(SolveError::UnsatisfiableDependency {
                package: name,
                dependency: format!("仍被依赖: {}", reverse.join(", ")),
            });
        }
        let mut transaction = Transaction::default();
        transaction.remove.push(name);
        Ok(transaction)
    }

    /// Resolve upgrading every installed package that has a newer candidate.
    pub fn resolve_upgrade(&self) -> Result<Transaction, SolveError> {
        let mut transaction = Transaction::default();
        for package in self.db.iter() {
            if package.status != crate::db::PackageStatus::Installed {
                continue;
            }
            let Some(candidate) = self.candidate(&package.name) else {
                continue;
            };
            let Ok(version) = candidate.version() else {
                continue;
            };
            if version.compare(&package.version).is_gt() {
                transaction.install.push(Install {
                    name: package.name.clone(),
                    version,
                    from: Some(package.version.clone()),
                    automatic: false,
                });
            }
        }
        Ok(transaction)
    }

    /// Resolve removing every automatically-installed package that nothing
    /// depends on any more.
    pub fn resolve_autoremove(&self) -> Result<Transaction, SolveError> {
        let mut transaction = Transaction::default();
        for package in self.db.iter() {
            if package.status != crate::db::PackageStatus::Installed {
                continue;
            }
            if package.essential || !package.automatic {
                continue;
            }
            if self.reverse_dependencies(&package.name).is_empty() {
                transaction.remove.push(package.name.clone());
            }
        }
        Ok(transaction)
    }

    /// Installed packages whose hard dependencies reference `name`.
    fn reverse_dependencies(&self, name: &str) -> Vec<String> {
        let mut reverse = Vec::new();
        for package in self.db.iter() {
            if package.status != crate::db::PackageStatus::Installed {
                continue;
            }
            let mut hard = package
                .pre_depends
                .iter()
                .chain(package.depends.iter())
                .flatten();
            if hard.any(|group| group.iter().any(|d| d.name == name)) {
                reverse.push(package.name.clone());
            }
        }
        reverse
    }

    fn enqueue(
        &self,
        name: &str,
        automatic: bool,
        transaction: &mut Transaction,
        visited: &mut HashSet<String>,
    ) -> Result<(), SolveError> {
        // Already installed and satisfying? Nothing to do.
        if self.db.is_satisfied(name) {
            return Ok(());
        }
        if visited.contains(name) {
            return Ok(());
        }

        let candidate = self
            .candidate(name)
            .or_else(|| {
                // A virtual package: the first provider is chosen.
                self.provides
                    .get(name)
                    .and_then(|providers| providers.first())
                    .and_then(|provider| self.candidate(provider))
            })
            .ok_or_else(|| SolveError::NoCandidate(name.to_string()))?;

        let package_name = candidate.name().unwrap_or(name).to_string();
        if visited.contains(&package_name) {
            return Ok(());
        }
        visited.insert(package_name.clone());

        // The candidate must not conflict with an installed package.
        for group in candidate.conflicts().into_iter().flatten() {
            for conflicting in group {
                if self.db.is_satisfied(&conflicting.name) {
                    return Err(SolveError::Conflict {
                        package: package_name.clone(),
                        conflicting: conflicting.name,
                    });
                }
            }
        }

        let version = candidate
            .version()
            .map_err(|_| SolveError::NoCandidate(name.to_string()))?;
        let from = self.db.version_of(&package_name).cloned();
        transaction.install.push(Install {
            name: package_name.clone(),
            version,
            from,
            automatic,
        });

        // Recurse into hard dependencies first.
        for dependency in candidate
            .pre_depends()
            .into_iter()
            .chain(candidate.depends())
            .flatten()
        {
            let chosen = self.satisfy_dependency(&package_name, &dependency)?;
            self.enqueue(&chosen, true, transaction, visited)?;
        }

        Ok(())
    }

    /// Pick an installed package or repository candidate that satisfies one
    /// dependency alternative group.
    fn satisfy_dependency(
        &self,
        owner: &str,
        group: &[crate::dependency::Dependency],
    ) -> Result<String, SolveError> {
        for dependency in group {
            // An installed provider satisfies the dependency directly.
            if let Some(provider) = self.db.provider_of(&dependency.name) {
                if let Some(relation) = &dependency.relation {
                    if relation.op.matches(&provider.version, &relation.version) {
                        return Ok(provider.name.clone());
                    }
                } else {
                    return Ok(provider.name.clone());
                }
            }
            // Otherwise the newest repository candidate must match.
            if let Some(candidate) = self.candidate(&dependency.name)
                && let Ok(version) = candidate.version()
            {
                match &dependency.relation {
                    Some(relation) if relation.op.matches(&version, &relation.version) => {
                        return Ok(dependency.name.clone());
                    }
                    Some(_) => {}
                    None => return Ok(dependency.name.clone()),
                }
            }
        }
        Err(SolveError::UnsatisfiableDependency {
            package: owner.to_string(),
            dependency: group
                .iter()
                .map(|d| d.name.clone())
                .collect::<Vec<_>>()
                .join(" | "),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::deb822;
    use crate::dependency;

    fn record(package: &str, version: &str, depends: &str, provides: &str) -> PackageRecord {
        let mut text = format!("Package: {package}\nVersion: {version}\nArchitecture: aarch64\n");
        if !depends.is_empty() {
            text.push_str(&format!("Depends: {depends}\n"));
        }
        if !provides.is_empty() {
            text.push_str(&format!("Provides: {provides}\n"));
        }
        PackageRecord::from_paragraph(deb822::parse(&text).remove(0))
    }

    fn solver(index: &[PackageRecord], status: &str) -> Solver {
        Solver::new(index, Database::from_status(status).unwrap())
    }

    #[test]
    fn resolves_transitive_dependencies() {
        let index = [
            record("a", "1.0", "b (>= 2.0), c", ""),
            record("b", "2.5", "", ""),
            record("b", "1.0", "", ""),
            record("c", "3.0", "d", ""),
            record("d", "1.0", "", ""),
        ];
        let solver = solver(&index, "");
        let tx = solver.resolve_install("a").unwrap();
        let names: HashSet<_> = tx.install.iter().map(|i| i.name.as_str()).collect();
        assert_eq!(names, HashSet::from(["a", "b", "c", "d"]));
        // b picks the newest matching version.
        let b = tx.install.iter().find(|i| i.name == "b").unwrap();
        assert_eq!(b.version.upstream, "2.5");
    }

    #[test]
    fn skips_already_installed_and_uses_provides() {
        let index = [
            record("meta", "1.0", "sh", ""),
            record("real-sh", "1.0", "", "sh"),
        ];
        let status = "Package: dash\nStatus: install ok installed\nVersion: 0.5\nProvides: sh\n";
        let solver = solver(&index, status);
        // `sh` is provided by installed dash, so nothing else is installed.
        let tx = solver.resolve_install("meta").unwrap();
        assert_eq!(tx.install.len(), 1);
        assert_eq!(tx.install[0].name, "meta");
    }

    #[test]
    fn reports_missing_candidates() {
        let solver = solver(&[], "");
        assert_eq!(
            solver.resolve_install("missing").unwrap_err(),
            SolveError::NoCandidate("missing".to_string())
        );
    }

    #[test]
    fn reports_conflicts_with_installed() {
        let text = "Package: a\nVersion: 1.0\nConflicts: b\n";
        let conflict_record = PackageRecord::from_paragraph(deb822::parse(text).remove(0));
        let status = "Package: b\nStatus: install ok installed\nVersion: 1.0\n";
        let solver = Solver::new(&[conflict_record], Database::from_status(status).unwrap());
        assert!(matches!(
            solver.resolve_install("a").unwrap_err(),
            SolveError::Conflict { .. }
        ));
    }

    #[test]
    fn dependency_relations_are_checked() {
        let index = [
            record("a", "1.0", "b (>= 2.0)", ""),
            record("b", "1.0", "", ""),
        ];
        let solver = solver(&index, "");
        // No b >= 2.0 exists.
        assert!(matches!(
            solver.resolve_install("a").unwrap_err(),
            SolveError::UnsatisfiableDependency { .. }
        ));
    }

    #[test]
    fn dependency_primitives_stay_wired() {
        let list = dependency::parse_list("a, b (>= 1) | c").unwrap();
        assert_eq!(list.len(), 2);
        assert_eq!(list[1].len(), 2);
    }
}

#[cfg(test)]
mod remove_upgrade_tests {
    use super::*;
    use crate::deb822;

    fn rec(package: &str, version: &str, depends: &str) -> PackageRecord {
        let mut text = format!("Package: {package}\nVersion: {version}\nArchitecture: aarch64\n");
        if !depends.is_empty() {
            text.push_str(&format!("Depends: {depends}\n"));
        }
        PackageRecord::from_paragraph(deb822::parse(&text).remove(0))
    }

    fn status(package: &str, version: &str, depends: &str) -> String {
        let mut text = format!(
            "Package: {package}\nStatus: install ok installed\nVersion: {version}\nArchitecture: aarch64\n"
        );
        if !depends.is_empty() {
            text.push_str(&format!("Depends: {depends}\n"));
        }
        format!("{text}\n")
    }

    #[test]
    fn removes_an_installed_package() {
        let index = [rec("a", "1.0", "")];
        let db = Database::from_status(&status("a", "1.0", "")).unwrap();
        let solver = Solver::new(&index, db);
        let tx = solver.resolve_remove("a").unwrap();
        assert_eq!(tx.remove, ["a"]);
        assert!(tx.install.is_empty());
    }

    #[test]
    fn refuses_removing_a_dependency() {
        let index = [];
        let db = Database::from_status(&format!(
            "{}{}",
            status("a", "1.0", ""),
            status("b", "1.0", "a")
        ))
        .unwrap();
        let solver = Solver::new(&index, db);
        assert!(solver.resolve_remove("a").is_err());
    }

    #[test]
    fn upgrades_outdated_packages() {
        let index = [rec("a", "2.0", ""), rec("b", "1.0", "")];
        let db = Database::from_status(&status("a", "1.0", "")).unwrap();
        let solver = Solver::new(&index, db);
        let tx = solver.resolve_upgrade().unwrap();
        assert_eq!(tx.install.len(), 1);
        assert_eq!(tx.install[0].name, "a");
        assert_eq!(tx.install[0].version.upstream, "2.0");
        assert_eq!(tx.install[0].from.as_ref().unwrap().upstream, "1.0");
    }

    #[test]
    fn upgrade_skips_current_versions() {
        let index = [rec("a", "1.0", "")];
        let db = Database::from_status(&status("a", "1.0", "")).unwrap();
        let solver = Solver::new(&index, db);
        let tx = solver.resolve_upgrade().unwrap();
        assert!(tx.install.is_empty());
    }
}
