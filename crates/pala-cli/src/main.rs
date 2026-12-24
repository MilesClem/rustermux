//! `pala` — the nala-style package-manager frontend.
//!
//! A thin command-line layer over the `pala` core. It parses `sources.list`,
//! downloads the `Packages` index, resolves dependencies and prints a grouped
//! transaction preview before installing.

use std::path::PathBuf;

use pala::control::PackageRecord;
use pala::db::Database;
use pala::repo::{self, SourceEntry};
use pala::solver::{Solver, Transaction};

const GREEN: &str = "\x1b[32m";
const BLUE: &str = "\x1b[34m";
const YELLOW: &str = "\x1b[33m";
const RED: &str = "\x1b[31m";
const BOLD: &str = "\x1b[1m";
const RESET: &str = "\x1b[0m";

fn prefix() -> PathBuf {
    std::env::var_os("PALA_PREFIX")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/data/data/dev.milesarch.rustermux/files/usr"))
}

fn sources_path(prefix: &std::path::Path) -> PathBuf {
    prefix.join("etc/apt/sources.list")
}

fn index_path(prefix: &std::path::Path) -> PathBuf {
    prefix.join("var/lib/pala/Packages")
}

fn status_path(prefix: &std::path::Path) -> PathBuf {
    prefix.join("var/lib/dpkg/status")
}

fn load_sources(prefix: &std::path::Path) -> Vec<SourceEntry> {
    let text = std::fs::read_to_string(sources_path(prefix)).unwrap_or_default();
    repo::parse_sources(&text)
}

fn packages_url(entry: &SourceEntry, arch: &str) -> String {
    format!(
        "{}/dists/{}/{}/binary-{}/Packages",
        entry.url, entry.suite, entry.components[0], arch
    )
}

fn load_index(prefix: &std::path::Path) -> Vec<PackageRecord> {
    let text = std::fs::read_to_string(index_path(prefix)).unwrap_or_default();
    repo::parse_packages(&text)
}

fn cmd_update(prefix: &std::path::Path) -> i32 {
    let sources = load_sources(prefix);
    if sources.is_empty() {
        eprintln!(
            "{RED}没有可用的软件源（{}{}）{RESET}",
            sources_path(prefix).display(),
            RED
        );
        return 1;
    }
    let arch = "aarch64";
    let mut combined = String::new();
    for entry in sources.iter().filter(|e| e.kind == repo::SourceKind::Deb) {
        let url = packages_url(entry, arch);
        println!("{BLUE}==> 获取 {url}{RESET}");
        match pala::download::get(&url) {
            Ok(bytes) => {
                let text = String::from_utf8_lossy(&bytes);
                combined.push_str(&text);
                combined.push('\n');
                println!("{GREEN}    完成{RESET}");
            }
            Err(error) => eprintln!("{RED}    失败: {error}{RESET}"),
        }
    }
    if combined.is_empty() {
        eprintln!("{RED}未获取到任何索引{RESET}");
        return 1;
    }
    if let Some(dir) = index_path(prefix).parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    if let Err(error) = std::fs::write(index_path(prefix), &combined) {
        eprintln!("{RED}写入索引失败: {error}{RESET}");
        return 1;
    }
    let count = repo::parse_packages(&combined).len();
    println!("{GREEN}索引已更新（{count} 个包）{RESET}");
    0
}

fn cmd_search(prefix: &std::path::Path, query: &str) -> i32 {
    let query = query.to_ascii_lowercase();
    let mut hits = 0;
    for record in load_index(prefix) {
        let name = record.name().unwrap_or_default().to_ascii_lowercase();
        let description = record
            .description()
            .unwrap_or_default()
            .to_ascii_lowercase();
        if name.contains(&query) || description.contains(&query) {
            let version = record.version().map(|v| v.upstream).unwrap_or_default();
            let desc = record
                .description()
                .unwrap_or_default()
                .lines()
                .next()
                .unwrap_or("");
            println!("{GREEN}{}{RESET} {version}", record.name().unwrap_or("?"));
            println!("  {desc}");
            hits += 1;
        }
    }
    if hits == 0 {
        println!("{YELLOW}没有匹配 `{query}` 的软件包{RESET}");
    }
    0
}

fn cmd_show(prefix: &std::path::Path, name: &str) -> i32 {
    for record in load_index(prefix) {
        if record.name() == Some(name) {
            println!("{BOLD}Package{}{RESET}: {}", GREEN, name);
            if let Ok(v) = record.version() {
                println!("Version: {}", v.upstream);
            }
            if let Some(arch) = record.architecture() {
                println!("Architecture: {arch}");
            }
            if let Some(size) = record.size() {
                println!("Size: {size}");
            }
            if let Some(desc) = record.description() {
                println!("\n{desc}");
            }
            return 0;
        }
    }
    eprintln!("{RED}未找到软件包 `{name}`{RESET}");
    1
}

fn cmd_list(prefix: &std::path::Path) -> i32 {
    let Ok(db) = Database::load(&status_path(prefix)) else {
        eprintln!("{RED}无法读取本地数据库{RESET}");
        return 1;
    };
    for package in db.iter() {
        println!("{} {}", package.name, package.version.upstream);
    }
    0
}

fn print_transaction(tx: &Transaction) {
    if tx.install.is_empty() && tx.remove.is_empty() {
        println!("{GREEN}没有需要更改的软件包{RESET}");
        return;
    }
    if !tx.install.is_empty() {
        println!("\n{BOLD}要安装的软件包{RESET} ({})", tx.install.len());
        for install in &tx.install {
            let tag = if install.automatic { "  " } else { "◆ " };
            let from = install
                .from
                .as_ref()
                .map(|v| format!("（从 {} 升级）", v.upstream))
                .unwrap_or_default();
            println!(
                "  {GREEN}{tag}{}{RESET} {}{from}",
                install.name, install.version.upstream
            );
        }
    }
    if !tx.remove.is_empty() {
        println!("\n{BOLD}要移除的软件包{RESET} ({})", tx.remove.len());
        for name in &tx.remove {
            println!("  {RED}  {name}{RESET}");
        }
    }
    println!();
}

fn confirm() -> bool {
    use std::io::Write;
    print!("{YELLOW}是否继续？[y/N] {RESET}");
    let _ = std::io::stdout().flush();
    let mut line = String::new();
    let _ = std::io::stdin().read_line(&mut line);
    matches!(line.trim().to_ascii_lowercase().as_str(), "y" | "yes")
}

fn cmd_install(prefix: &std::path::Path, packages: &[String]) -> i32 {
    let index = load_index(prefix);
    if index.is_empty() {
        eprintln!("{YELLOW}索引为空，先运行 `pala update`{RESET}");
        return 1;
    }
    let db = Database::load(&status_path(prefix)).unwrap_or_default();
    let solver = Solver::new(&index, db);
    let mut transaction = Transaction::default();
    for package in packages {
        match solver.resolve_install(package) {
            Ok(mut resolved) => {
                transaction.install.append(&mut resolved.install);
                transaction.remove.append(&mut resolved.remove);
            }
            Err(error) => {
                eprintln!("{RED}{error}{RESET}");
                return 1;
            }
        }
    }
    print_transaction(&transaction);
    if transaction.install.is_empty() && transaction.remove.is_empty() {
        return 0;
    }
    if !confirm() {
        println!("{YELLOW}已取消{RESET}");
        return 0;
    }
    let base_url = load_sources(prefix)
        .into_iter()
        .find(|s| s.kind == repo::SourceKind::Deb)
        .map(|s| s.url)
        .unwrap_or_default();
    match pala::transaction::install_transaction(&transaction, &index, &base_url, prefix) {
        Ok(()) => {
            println!("{GREEN}安装完成{RESET}");
            0
        }
        Err(error) => {
            eprintln!("{RED}{error}{RESET}");
            1
        }
    }
}

fn usage() {
    println!(
        "{BOLD}pala{RESET} — Rustermux 的包管理器（pala core）\n\n\
用法:\n\
  pala update              获取软件源索引\n\
  pala search <关键词>      搜索软件包\n\
  pala show <软件包>        显示软件包信息\n\
  pala list                列出已安装的软件包\n\
  pala install <软件包...>  解析依赖并预览安装\n\
  pala remove <软件包...>   预览移除（开发中）\n\
  pala upgrade             预览升级（开发中）\n"
    );
}

fn cmd_remove(prefix: &std::path::Path, packages: &[String]) -> i32 {
    let index = load_index(prefix);
    let db = Database::load(&status_path(prefix)).unwrap_or_default();
    let solver = Solver::new(&index, db);
    let mut transaction = Transaction::default();
    for package in packages {
        match solver.resolve_remove(package) {
            Ok(mut resolved) => transaction.remove.append(&mut resolved.remove),
            Err(error) => {
                eprintln!("{RED}{error}{RESET}");
                return 1;
            }
        }
    }
    print_transaction(&transaction);
    if transaction.remove.is_empty() || !confirm() {
        return 0;
    }
    for name in &transaction.remove {
        match pala::transaction::remove_package(name, prefix, false) {
            Ok(()) => println!("{GREEN}已移除 {name}{RESET}"),
            Err(error) => {
                eprintln!("{RED}{error}{RESET}");
                return 1;
            }
        }
    }
    0
}

fn cmd_upgrade(prefix: &std::path::Path) -> i32 {
    let index = load_index(prefix);
    if index.is_empty() {
        eprintln!("{YELLOW}索引为空，先运行 `pala update`{RESET}");
        return 1;
    }
    let db = Database::load(&status_path(prefix)).unwrap_or_default();
    let solver = Solver::new(&index, db);
    let transaction = match solver.resolve_upgrade() {
        Ok(tx) => tx,
        Err(error) => {
            eprintln!("{RED}{error}{RESET}");
            return 1;
        }
    };
    print_transaction(&transaction);
    if transaction.install.is_empty() || !confirm() {
        return 0;
    }
    let base_url = load_sources(prefix)
        .into_iter()
        .find(|s| s.kind == repo::SourceKind::Deb)
        .map(|s| s.url)
        .unwrap_or_default();
    match pala::transaction::install_transaction(&transaction, &index, &base_url, prefix) {
        Ok(()) => {
            println!("{GREEN}升级完成{RESET}");
            0
        }
        Err(error) => {
            eprintln!("{RED}{error}{RESET}");
            1
        }
    }
}

fn cmd_autoremove(prefix: &std::path::Path) -> i32 {
    let index = load_index(prefix);
    let db = Database::load(&status_path(prefix)).unwrap_or_default();
    let solver = Solver::new(&index, db);
    let transaction = match solver.resolve_autoremove() {
        Ok(tx) => tx,
        Err(error) => {
            eprintln!("{RED}{error}{RESET}");
            return 1;
        }
    };
    print_transaction(&transaction);
    if transaction.remove.is_empty() || !confirm() {
        return 0;
    }
    for name in &transaction.remove {
        match pala::transaction::remove_package(name, prefix, true) {
            Ok(()) => println!("{GREEN}已移除 {name}{RESET}"),
            Err(error) => {
                eprintln!("{RED}{error}{RESET}");
                return 1;
            }
        }
    }
    0
}

fn cmd_print_arch() -> i32 {
    println!("aarch64");
    0
}

fn cmd_compare_versions(args: &[String]) -> i32 {
    // dpkg --compare-versions <a> <op> <b>; exit 0 when true.
    if args.len() < 3 {
        eprintln!("用法: pala compare-versions <a> <op> <b>");
        return 2;
    }
    let Ok(a) = pala::version::Version::parse(&args[0]) else {
        return 2;
    };
    let Ok(b) = pala::version::Version::parse(&args[2]) else {
        return 2;
    };
    let ok = match args[1].as_str() {
        "<<" | "lt" => a.compare(&b).is_lt(),
        "<=" | "le" => !a.compare(&b).is_gt(),
        "=" | "eq" => a.compare(&b).is_eq(),
        ">=" | "ge" => !a.compare(&b).is_lt(),
        ">>" | "gt" => a.compare(&b).is_gt(),
        _ => return 2,
    };
    if ok { 0 } else { 1 }
}

fn cmd_query(prefix: &std::path::Path, name: &str) -> i32 {
    let db = Database::load(&status_path(prefix)).unwrap_or_default();
    match db.package(name) {
        Some(package) => {
            println!("{} {}", package.name, package.version.upstream);
            0
        }
        None => 1,
    }
}

fn cmd_clean(prefix: &std::path::Path) -> i32 {
    let cache = prefix.join("var/lib/pala");
    match std::fs::remove_dir_all(&cache) {
        Ok(()) => {
            println!("{GREEN}缓存已清理{RESET}");
            0
        }
        Err(error) => {
            eprintln!("{RED}{error}{RESET}");
            1
        }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    // Multi-call dispatch: dpkg-query/dpkg-divert/update-alternatives symlink here.
    if let Some(argv0) = std::env::args_os().next() {
        let name = std::path::Path::new(&argv0)
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default();
        if let Some(command) = args.get(1).map(String::as_str) {
            let prefix = prefix();
            let code = match (name.as_str(), command) {
                ("dpkg-query", "-W") | ("dpkg-query", "--show") => {
                    let db = Database::load(&status_path(&prefix)).unwrap_or_default();
                    for package in db.iter() {
                        println!("{}\t{}", package.name, package.version.upstream);
                    }
                    0
                }
                _ => 127,
            };
            if code != 127 {
                std::process::exit(code);
            }
        }
    }

    let command = args.get(1).map(String::as_str);
    let prefix = prefix();
    let exit = match command {
        Some("update") => cmd_update(&prefix),
        Some("search") => cmd_search(&prefix, args.get(2).map(String::as_str).unwrap_or("")),
        Some("show") => cmd_show(&prefix, args.get(2).map(String::as_str).unwrap_or("")),
        Some("list") => cmd_list(&prefix),
        Some("install") | Some("i") => cmd_install(&prefix, &args[2..]),
        Some("remove") => cmd_remove(&prefix, &args[2..]),
        Some("upgrade") => cmd_upgrade(&prefix),
        Some("autoremove") => cmd_autoremove(&prefix),
        Some("clean") => cmd_clean(&prefix),
        Some("print-arch") | Some("print-architecture") => cmd_print_arch(),
        Some("compare-versions") => cmd_compare_versions(&args[2..]),
        Some("query") => cmd_query(&prefix, args.get(2).map(String::as_str).unwrap_or("")),
        _ => {
            usage();
            0
        }
    };
    std::process::exit(exit);
}
