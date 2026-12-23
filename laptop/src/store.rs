//! The official Omarchy plugin store for the phone. The phone asks, the laptop's user confirms, and exactly the
//! version that the store looked at is installed, not whatever is newest at that moment.
use crate::crypto::AnyError;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

const CATALOG: &str = "https://plugins.omarchy.org/catalog.json";

#[derive(Clone, Serialize, Deserialize, Debug)]
pub struct Entry { pub id: String, pub name: String, text: String, pub author: String, kind: String, stars: u64, pub verified: bool, repo: String, commit: String, words: String }

fn home() -> PathBuf { PathBuf::from(std::env::var_os("HOME").unwrap_or_default()) }
fn cache() -> PathBuf { std::env::var_os("XDG_CACHE_HOME").map(PathBuf::from).unwrap_or(home().join(".cache")).join("perch") }
fn plugins() -> PathBuf { home().join(".config/omarchy/plugins") }
fn is_commit(s: &str) -> bool { s.len() == 40 && s.bytes().all(|b| b.is_ascii_hexdigit()) }

/// Only what can really be installed: a plain https address, a known commit, and a good id.
fn entry(p: &Value) -> Option<Entry> {
    let text = |k: &str, most: usize| p[k].as_str().unwrap_or("").chars().filter(|c| !c.is_control()).take(most).collect::<String>();
    let id = p["id"].as_str().filter(|i| crate::plugins::good_id(i))?;
    if p["installAvailable"] != true || p["status"] != "Available" || p["manifestPath"] != "manifest.json" { return None }
    let repo = p["repo"].as_str().filter(|r| r.starts_with("https://") && r.len() < 300 && !r.contains(|c: char| c.is_whitespace() || c.is_control()))?;
    let verified = p["verificationStatus"] == "verified" && p["verificationCommit"].as_str().is_some_and(is_commit);
    let commit = if verified { &p["verificationCommit"] } else { &p["upstreamValidatedCommit"] }.as_str().filter(|c| is_commit(c))?;
    let (name, about, author) = (text("name", 60), text("description", 400), text("author", 60));
    let tags: Vec<&str> = p["tags"].as_array().into_iter().flatten().take(20).filter_map(|t| t.as_str()).collect();
    let words = format!("{name} {about} {author} {} {} {id}", text("category", 40), tags.join(" ")).to_lowercase();
    Some(Entry { id: id.into(), name, text: about, author, kind: text("kind", 30), stars: p["stars"].as_u64().unwrap_or(0), verified, repo: repo.into(), commit: commit.into(), words })
}

fn search<'a>(all: &'a [Entry], q: &str) -> Vec<&'a Entry> {
    let want: Vec<String> = q.to_lowercase().split_whitespace().take(8).map(String::from).collect();
    let mut hit: Vec<(i64, &Entry)> = all.iter().filter(|e| want.iter().all(|w| e.words.contains(w.as_str()))).map(|e| {
        let name = e.name.to_lowercase();
        let near: i64 = want.iter().map(|w| if name == *w { 400 } else if name.starts_with(w.as_str()) { 200 } else if name.contains(w.as_str()) { 120 } else { 0 }).sum();
        (near + if e.verified { 60 } else { 0 } + (e.stars.min(400) as f64).sqrt() as i64 * 6, e)
    }).collect();
    hit.sort_by(|a, b| b.0.cmp(&a.0).then(a.1.name.cmp(&b.1.name)));
    hit.into_iter().map(|h| h.1).collect()
}

async fn run(program: &str, args: &[&str], dir: Option<&Path>, limit: u64) -> Result<String, AnyError> {
    let mut c = tokio::process::Command::new(program);
    c.args(args).stdin(Stdio::null()).env("GIT_TERMINAL_PROMPT", "0").kill_on_drop(true);
    if let Some(d) = dir { c.current_dir(d); }
    let o = tokio::time::timeout(Duration::from_secs(limit), c.output()).await.map_err(|_| "this took too long")??;
    if !o.status.success() { return Err(String::from_utf8_lossy(&o.stderr).lines().last().unwrap_or("it failed").chars().take(200).collect::<String>().into()) }
    Ok(String::from_utf8_lossy(&o.stdout).into_owned())
}

#[derive(Default)]
pub struct Store(tokio::sync::Mutex<Option<(std::time::Instant, Arc<Vec<Entry>>)>>);
impl Store {
    /// Asks the internet only when someone opens the store, at most twice a day.
    async fn all(&self) -> Result<Arc<Vec<Entry>>, AnyError> {
        let mut slot = self.0.lock().await;
        if let Some((t, a)) = &*slot && t.elapsed() < Duration::from_secs(12 * 3600) { return Ok(a.clone()) }
        std::fs::create_dir_all(cache())?;
        let (small, big) = (cache().join("store.json"), cache().join("catalog.part"));
        let fresh = std::fs::metadata(&small).and_then(|m| m.modified()).ok().and_then(|t| t.elapsed().ok()).is_some_and(|a| a < Duration::from_secs(12 * 3600));
        if !fresh {
            let got = run("curl", &["-fsSL", "--proto", "=https", "--compressed", "--max-time", "40", "--max-filesize", "60000000", "-o", &big.to_string_lossy(), CATALOG], None, 45).await;
            match got.and_then(|_| Ok(serde_json::from_slice::<Value>(&std::fs::read(&big)?)?)) {
                Ok(v) => { let l: Vec<Entry> = v["plugins"].as_array().into_iter().flatten().filter_map(entry).collect(); if l.is_empty() { return Err("the store sent nothing".into()) } crate::crypto::write_private(&small, &serde_json::to_vec(&l)?)?; }
                // Offline: an older list is better than none.
                Err(e) if small.exists() => eprintln!("store: {e}"),
                Err(e) => return Err(e),
            }
            let _ = std::fs::remove_file(&big);
        }
        let a: Arc<Vec<Entry>> = Arc::new(serde_json::from_slice(&std::fs::read(&small)?)?);
        *slot = Some((std::time::Instant::now(), a.clone()));
        Ok(a)
    }

    pub async fn page(&self, q: &str) -> Value {
        match self.all().await {
            Ok(a) => { let hit = search(&a, q); json!({ "t": "store", "q": q, "total": hit.len(), "list": hit.iter().take(40).map(|e| json!({ "id": e.id, "name": e.name, "text": e.text, "author": e.author, "kind": e.kind, "stars": e.stars, "verified": e.verified, "have": plugins().join(&e.id).exists() })).collect::<Vec<_>>() }) }
            Err(e) => json!({ "t": "store", "q": q, "total": 0, "list": [], "error": e.to_string() }),
        }
    }
    pub async fn find(&self, id: &str) -> Result<Entry, AnyError> { self.all().await?.iter().find(|e| e.id == id).cloned().ok_or_else(|| "this plugin is not in the store".into()) }
}

/// A folder for the new plugin. Whatever goes wrong, nothing half-made stays.
struct Stage(PathBuf);
impl Drop for Stage { fn drop(&mut self) { let _ = std::fs::remove_dir_all(&self.0); } }

pub async fn install(e: &Entry) -> Result<(), AnyError> {
    let to = plugins().join(&e.id);
    if to.exists() { return Err("it is already installed".into()) }
    let url = if e.repo.ends_with(".git") { e.repo.clone() } else { format!("{}.git", e.repo) };
    run("omarchy-git-url-check", &[&url], None, 10).await?;
    // Next to the plugins, with a leading dot: the shell skips it, and moving it in place is one step.
    let stage = Stage(plugins().join(format!(".perch-{}", &crate::crypto::secret()?[..12])));
    let at = stage.0.to_string_lossy().into_owned();
    run("git", &["-c", "core.hooksPath=/dev/null", "clone", "--quiet", "--", &url, &at], None, 120).await?;
    run("git", &["-c", "core.hooksPath=/dev/null", "reset", "--quiet", "--hard", &e.commit], Some(&stage.0), 30).await.map_err(|_| "the version the store looked at is gone")?;
    let now = run("git", &["rev-parse", "HEAD"], Some(&stage.0), 10).await?;
    if now.trim() != e.commit { return Err("this is not the version the store looked at".into()) }
    run("omarchy-plugin-validate", &[&at], None, 30).await?;
    let m: Value = serde_json::from_slice(&std::fs::read(stage.0.join("manifest.json"))?)?;
    if m["id"] != e.id.as_str() { return Err("the plugin has another name than in the store".into()) }
    std::fs::rename(&stage.0, &to)?;
    let _ = run("omarchy-shell", &["shell", "rescanPlugins"], None, 10).await;
    tokio::time::sleep(Duration::from_secs(1)).await;
    run("omarchy", &["plugin", "enable", &e.id], None, 20).await.map_err(|e| format!("installed, but not turned on: {e}"))?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn raw(id: &str, name: &str, verified: bool, stars: u64) -> Value {
        json!({ "id": id, "name": name, "description": "Shows things", "author": "A", "kind": "Bar widget", "status": "Available", "installAvailable": true, "manifestPath": "manifest.json", "repo": "https://github.com/a/b", "stars": stars,
            "verificationStatus": if verified { "verified" } else { "unverified" }, "verificationCommit": "a".repeat(40), "upstreamValidatedCommit": "b".repeat(40) })
    }
    #[test]
    fn only_installable_plugins_are_listed() {
        assert_eq!((entry(&raw("x.y", "N", true, 1)).unwrap().commit, entry(&raw("x.y", "N", false, 1)).unwrap().commit), ("a".repeat(40), "b".repeat(40)));
        for (k, v) in [("repo", json!("git@github.com:a/b")), ("repo", json!("https://a b")), ("id", json!("../x")), ("installAvailable", json!(false)), ("verificationCommit", json!("--upload-pack=x")), ("manifestPath", json!("sub/manifest.json"))] {
            let mut p = raw("x.y", "N", true, 1);
            p[k] = v;
            if k == "verificationCommit" { assert!(!entry(&p).unwrap().verified) } else { assert!(entry(&p).is_none(), "{k}") }
        }
    }
    #[test]
    fn the_best_match_comes_first() {
        let l: Vec<Entry> = [raw("a", "Weather", false, 0), raw("b", "My weather thing", true, 300), raw("c", "Clock", true, 900)].iter().filter_map(entry).collect();
        let names = |q| search(&l, q).iter().map(|e| e.id.as_str()).collect::<Vec<_>>();
        assert_eq!(names("weather"), ["a", "b"]);
        assert_eq!((names("").len(), names("")[2]), (3, "a"));
        assert!(names("weather clock").is_empty());
    }
    /// Needs the internet: HOME=/some/empty/folder cargo test -- --ignored real_install
    #[tokio::test]
    #[ignore]
    async fn real_install() {
        assert!(std::fs::read_dir(home()).unwrap().next().is_none(), "run this with an empty HOME");
        std::fs::create_dir_all(plugins()).unwrap();
        let mut e = Store::default().find("io.github.salemsayed.omaprayers").await.unwrap();
        let r = install(&e).await.map_err(|e| e.to_string());
        println!("result {r:?}");
        let head = run("git", &["rev-parse", "HEAD"], Some(&plugins().join(&e.id)), 10).await.unwrap();
        assert_eq!(head.trim(), e.commit);
        assert_eq!(install(&e).await.unwrap_err().to_string(), "it is already installed");
        // A version that does not exist, and a wrong name: nothing may stay behind.
        e.id = "some.other".into();
        println!("wrong name: {:?}", install(&e).await.map_err(|e| e.to_string()));
        e.commit = "0".repeat(40);
        println!("wrong version: {:?}", install(&e).await.map_err(|e| e.to_string()));
        assert_eq!(std::fs::read_dir(plugins()).unwrap().count(), 1);
    }
}
