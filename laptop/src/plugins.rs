//! Phone parts of Omarchy plugins. Each one runs in a bubblewrap box, prints one card, and ends.
//! The box has no internet, no home folder, and sees only the files named in phone.json, read-only.
use crate::crypto::AnyError;
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashMap};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::{process::Stdio, time::{Duration, SystemTime}};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

const DAYS: u32 = 30;
const MOST_OUT: u64 = 256 * 1024;

#[derive(Deserialize)]
struct Part {
    api: u32, id: String, name: String,
    /// Draws the card, inside the box.
    run: Vec<String>,
    /// Files the box may read.
    #[serde(default)] read: Vec<String>,
    /// Files that only tell "something changed". The box does not see them.
    #[serde(default)] watch: Vec<String>,
    /// Names of settings that hold a sound file the phone may copy.
    #[serde(default)] sounds: Vec<String>,
    /// Fixed commands run outside the box. Their output is given to `run`.
    #[serde(default)] outside: BTreeMap<String, Vec<String>>,
    /// Fixed commands behind buttons. "{value}" is the only part the phone may fill.
    #[serde(default)] actions: BTreeMap<String, Vec<String>>,
}

fn home() -> PathBuf { PathBuf::from(std::env::var_os("HOME").unwrap_or_default()) }
fn parts_dir() -> PathBuf { std::env::var_os("XDG_DATA_HOME").map(PathBuf::from).unwrap_or(home().join(".local/share")).join("perch/plugins") }
fn plugin_dir(id: &str) -> PathBuf { home().join(".config/omarchy/plugins").join(id) }
fn shell_json() -> PathBuf { home().join(".config/omarchy/shell.json") }
pub fn good_id(id: &str) -> bool { !id.is_empty() && id.len() <= 80 && !id.starts_with('.') && !id.contains("..") && id.bytes().all(|b| b.is_ascii_alphanumeric() || b".-_".contains(&b)) }

fn load(dir: &Path) -> Result<Part, AnyError> {
    let p: Part = serde_json::from_slice(&std::fs::read(dir.join("phone.json"))?)?;
    if p.api != 1 || !good_id(&p.id) || dir.file_name().and_then(|n| n.to_str()) != Some(&p.id) || p.run.is_empty() { return Err("phone.json is not right".into()) }
    Ok(p)
}
fn parts() -> Vec<(PathBuf, Part)> {
    let mut all: Vec<_> = std::fs::read_dir(parts_dir()).into_iter().flatten().flatten().map(|e| e.path())
        .filter_map(|d| match load(&d) { Ok(p) => Some((d, p)), Err(e) => { eprintln!("plugin {}: {e}", d.display()); None } })
        .filter(|(_, p)| plugin_dir(&p.id).is_dir()).collect();
    all.sort_by(|a, b| a.1.name.cmp(&b.1.name));
    all
}
fn full(p: &str) -> PathBuf { p.strip_prefix("~/").map(|r| home().join(r)).unwrap_or_else(|| p.into()) }

/// Changes when a plugin, its settings or its files change, or a new day starts.
pub fn stamp() -> Vec<Option<SystemTime>> {
    let time = |p: PathBuf| std::fs::metadata(p).and_then(|m| m.modified()).ok();
    let mut s = vec![time(shell_json()), time(parts_dir())];
    for (d, p) in parts() {
        s.push(time(d.join("phone.json"))); s.push(time(plugin_dir(&p.id).join("manifest.json")));
        s.extend(p.read.iter().chain(&p.watch).map(|f| time(full(f))));
    }
    s
}

/// The settings the user chose for this plugin in the bar, and nothing about other plugins.
fn settings(v: &Value, id: &str) -> Option<Value> {
    match v {
        Value::Object(o) if o.get("id").and_then(|i| i.as_str()) == Some(id) => Some(v.clone()),
        Value::Object(o) => o.values().find_map(|x| settings(x, id)),
        Value::Array(a) => a.iter().find_map(|x| settings(x, id)),
        _ => None,
    }
}

async fn boxed(dir: &Path, plugin: &Path, p: &Part, input: &Value) -> Result<String, AnyError> {
    let mut c = tokio::process::Command::new("bwrap");
    c.args(["--unshare-all", "--die-with-parent", "--new-session", "--clearenv", "--setenv", "PATH", "/usr/bin", "--setenv", "HOME", "/tmp", "--setenv", "LANG", "C.UTF-8",
        "--ro-bind", "/usr", "/usr", "--symlink", "usr/lib", "/lib", "--symlink", "usr/lib", "/lib64", "--symlink", "usr/bin", "/bin",
        "--ro-bind-try", "/etc/localtime", "/etc/localtime", "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp"]);
    c.arg("--ro-bind").arg(dir).arg("/part").arg("--ro-bind").arg(plugin).arg("/plugin").args(["--dir", "/read"]);
    for f in &p.read {
        let from = full(f);
        if let Some(name) = from.file_name() { c.arg("--ro-bind-try").arg(&from).arg(Path::new("/read").join(name)); }
    }
    let mut child = c.args(["--chdir", "/part", "--"]).args(&p.run).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::inherit()).kill_on_drop(true).spawn()?;
    let (mut i, o) = (child.stdin.take().ok_or("no input")?, child.stdout.take().ok_or("no output")?);
    let work = async {
        let _ = i.write_all(input.to_string().as_bytes()).await;
        drop(i);
        let mut out = String::new();
        o.take(MOST_OUT + 1).read_to_string(&mut out).await?;
        if out.len() as u64 > MOST_OUT { return Err::<_, AnyError>("the card is too big".into()) }
        if !child.wait().await?.success() { return Err("the plugin stopped with an error".into()) }
        Ok(out)
    };
    tokio::time::timeout(Duration::from_secs(10), work).await.map_err(|_| "the plugin took too long")?
}

/// Plain values only, so a button can never add options or reach other files.
fn good_value(v: &str) -> bool { v.len() <= 60 && !v.starts_with('-') && !v.contains("..") && v.bytes().all(|b| b.is_ascii_alphanumeric() || b" ._-".contains(&b)) }

async fn outside(plugin: &Path, argv: &[String], value: &str) -> Result<String, AnyError> {
    let first = argv.first().ok_or("empty command")?;
    // "bin/x" is a file of the plugin itself. A bare name is a program of the system.
    let program = if first.contains('/') { let p = plugin.join(first).canonicalize()?; if !p.starts_with(plugin.canonicalize()?) { return Err("the command is outside the plugin".into()) } p } else { first.into() };
    if argv.iter().any(|a| a == "{value}") && (value.is_empty() || !good_value(value)) { return Err("this value is not allowed".into()) }
    let child = tokio::process::Command::new(program).args(argv[1..].iter().map(|a| if a == "{value}" { value } else { a.as_str() }))
        .stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::null()).kill_on_drop(true).spawn()?;
    let mut out = String::new();
    let mut child = child;
    let o = child.stdout.take().ok_or("no output")?;
    tokio::time::timeout(Duration::from_secs(30), o.take(MOST_OUT).read_to_string(&mut out)).await.map_err(|_| "the plugin took too long")??;
    Ok(out)
}

/// Sound files the phone may ask for, by the hash of their content.
static SOUNDS: Mutex<Option<HashMap<String, (SystemTime, PathBuf)>>> = Mutex::new(None);
fn sound(path: &str) -> Option<String> {
    let p = full(path);
    let m = std::fs::metadata(&p).ok().filter(|m| m.is_file() && m.len() <= 20_000_000)?;
    if !matches!(p.extension()?.to_str()?.to_lowercase().as_str(), "mp3" | "ogg" | "opus" | "wav" | "flac" | "m4a") { return None }
    let mut all = SOUNDS.lock().unwrap();
    let all = all.get_or_insert_default();
    let time = m.modified().ok()?;
    if let Some((h, _)) = all.iter().find(|(_, v)| **v == (time, p.clone())) { return Some(h.clone()) }
    let h = crate::crypto::fingerprint(&std::fs::read(&p).ok()?);
    all.insert(h.clone(), (time, p));
    Some(h)
}
pub fn sound_file(hash: &str) -> Option<PathBuf> { SOUNDS.lock().unwrap().as_ref()?.get(hash).map(|v| v.1.clone()) }

fn words(v: &Value, most: usize) -> Value {
    let cut = |s: &str| s.chars().filter(|c| !c.is_control() || *c == '\n').take(most).collect::<String>();
    match v { Value::String(s) => json!({ "en": cut(s) }), Value::Object(o) => o.iter().take(8).filter_map(|(k, s)| Some((k.clone(), json!(cut(s.as_str()?))))).collect(), _ => json!({ "en": "" }) }
}
fn rows(v: &Value, most: usize, f: impl Fn(&Value) -> Option<Value>) -> Value { Value::Array(v.as_array().into_iter().flatten().take(most).filter_map(f).collect()) }

fn panel(v: &Value, actions: &BTreeMap<String, Vec<String>>) -> Value {
    let act = |b: &Value| b["action"].as_str().filter(|a| actions.contains_key(*a)).map(String::from);
    let value = |b: &Value| b["value"].as_str().filter(|x| good_value(x)).unwrap_or("").to_string();
    json!({
        "big": v["big"].as_str().map(|s| words(&json!(s), 120)["en"].clone()), "copy": v["copy"] == true, "until": v["until"].as_u64(), "text": words(&v["text"], 200),
        "meters": rows(&v["meters"], 6, |m| Some(json!({ "name": words(&m["name"], 20), "percent": m["percent"].as_u64()?.min(100) }))),
        "choices": rows(&v["choices"], 6, |b| Some(json!({ "name": words(&b["name"], 24), "action": act(b)?, "value": value(b), "on": b["on"] == true }))),
        "buttons": rows(&v["buttons"], 6, |b| Some(json!({ "name": words(&b["name"], 30), "action": act(b)?, "value": value(b), "main": b["main"] == true, "sure": if b["sure"].is_null() { Value::Null } else { words(&b["sure"], 120) } }))),
        "rows": rows(&v["rows"], 30, |b| Some(json!({ "title": words(&b["title"], 80), "text": words(&b["text"], 160), "at": b["at"].as_u64(), "bold": b["bold"] == true, "action": act(b), "value": value(b) }))),
    })
}

/// Keeps only what the phone app can draw, in sane sizes.
fn check(p: &Part, v: &Value, sounds: &HashMap<String, String>) -> Result<Value, AnyError> {
    let (id, name) = (&p.id, &p.name);
    let title = if v["title"].is_null() { json!({ "en": name }) } else { words(&v["title"], 40) };
    if v["kind"] == "panel" {
        let mut c = panel(v, &p.actions);
        c["id"] = json!(id); c["kind"] = json!("panel"); c["title"] = title; c["note"] = words(&v["note"], 60);
        return Ok(c);
    }
    if v["kind"] != "times" { return Err("unknown kind of card".into()) }
    let items: Vec<Value> = v["items"].as_array().ok_or("no items")?.iter().take(400)
        .filter_map(|i| Some(json!({ "name": words(&i["name"], 30), "at": i["at"].as_u64()?, "minor": i["minor"] == true, "sound": i["sound"].as_str().and_then(|s| sounds.get(s)) }))).collect();
    Ok(json!({ "remind": v["remind"].as_u64().map(|m| m.min(120)), "id": id, "kind": "times", "title": title, "note": words(&v["note"], 60), "h12": v["h12"] == true, "items": items }))
}

async fn input(p: &Part, plugin: &Path) -> (Value, HashMap<String, String>) {
    let shell: Value = std::fs::read(shell_json()).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default();
    let manifest: Value = std::fs::read(plugin.join("manifest.json")).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default();
    let defaults = manifest["barWidget"]["defaults"].as_object().cloned().unwrap_or_default();
    let mine = settings(&shell, &p.id).unwrap_or(json!({}));
    let sounds = p.sounds.iter().filter_map(|k| Some((k.clone(), sound(mine.get(k).and_then(|v| v.as_str())?)?))).collect();
    let mut out = serde_json::Map::new();
    for (k, argv) in &p.outside { out.insert(k.clone(), json!(outside(plugin, argv, "").await.unwrap_or_default())); }
    (json!({ "settings": mine, "defaults": defaults, "days": DAYS, "out": out }), sounds)
}

/// Runs one button of a card. A plugin may answer with a page to read.
pub async fn act(id: &str, action: &str, value: &str) -> Result<Option<Value>, AnyError> {
    let (dir, p) = parts().into_iter().find(|(_, p)| p.id == id).ok_or("this plugin is gone")?;
    let plugin = plugin_dir(&p.id);
    let out = outside(&plugin, p.actions.get(action).ok_or("unknown button")?, value).await?;
    let v: Value = serde_json::from_str(&boxed(&dir, &plugin, &p, &json!({ "settings": {}, "defaults": {}, "days": 0, "out": {}, "action": action, "result": out })).await?)?;
    if let Some(e) = v["error"].as_str() { return Err(e.chars().filter(|c| !c.is_control()).take(120).collect::<String>().into()) }
    Ok(v.get("page").filter(|p| p.is_object()).map(|g| json!({ "t": "card-page", "id": id, "title": words(&g["title"], 120), "note": words(&g["note"], 120), "text": words(&g["text"], 20_000) })))
}

pub async fn cards() -> Value {
    let mut list = vec![];
    for (dir, p) in parts() {
        let plugin = plugin_dir(&p.id);
        let (input, sounds) = input(&p, &plugin).await;
        let card = async { check(&p, &serde_json::from_str(&boxed(&dir, &plugin, &p, &input).await?)?, &sounds) };
        match card.await { Ok(c) => list.push(c), Err(e) => eprintln!("plugin {}: {e}", p.id) }
    }
    json!({ "t": "cards", "list": list })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn settings_belong_to_one_plugin() {
        let v = json!({ "bar": { "layout": { "right": [{ "id": "a", "secret": 1 }, { "id": "b", "method": "MWL" }] } } });
        assert_eq!(settings(&v, "b").unwrap()["method"], "MWL");
        assert!(settings(&v, "b").unwrap().get("secret").is_none() && settings(&v, "c").is_none());
        assert!(good_id("io.github.x-y") && !good_id("../x") && !good_id("a/b") && !good_id(".hidden"));
    }
    #[test]
    fn cards_are_cut_to_size() {
        let part: Part = serde_json::from_value(json!({ "api": 1, "id": "a", "name": "A", "run": ["x"], "actions": { "go": ["bin/x"] } })).unwrap();
        let none = HashMap::new();
        let c = check(&part, &json!({ "kind": "times", "note": "x".repeat(900), "items": vec![json!({ "name": "n", "at": 5, "sound": "/etc/passwd" }); 999] }), &none).unwrap();
        assert!(c["items"][0]["sound"].is_null());
        assert_eq!((c["items"].as_array().unwrap().len(), c["note"]["en"].as_str().unwrap().len()), (400, 60));
        assert!(check(&part, &json!({ "kind": "web" }), &none).is_err());
        let c = check(&part, &json!({ "kind": "panel", "buttons": [{ "name": "ok", "action": "go", "value": "--x" }, { "name": "bad", "action": "rm" }] }), &none).unwrap();
        assert_eq!((c["buttons"].as_array().unwrap().len(), c["buttons"][0]["value"].as_str()), (1, Some("")));
    }
    #[tokio::test]
    async fn buttons_only_run_fixed_commands() {
        let d = Path::new("/usr/share");
        let v = |a: &[&str]| a.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        assert_eq!(outside(d, &v(&["echo", "a", "{value}"]), "b; ls").await.map_err(|e| e.to_string()), Err("this value is not allowed".into()));
        for bad in ["--help", "../x", "$(id)", "a/b", "", "a\nb"] { assert!(outside(d, &v(&["echo", "{value}"]), bad).await.is_err(), "{bad}") }
        assert_eq!(outside(d, &v(&["echo", "{value}"]), "mode anc").await.unwrap(), "mode anc\n");
        assert!(outside(d, &v(&["../bin/ls"]), "").await.is_err());
    }
    /// A plugin tries to read the home folder, write to its own folder, and use the network.
    #[tokio::test]
    async fn the_box_holds() {
        let dir = std::env::temp_dir().join(format!("perch-box-{}", crate::crypto::secret().unwrap()));
        std::fs::create_dir(&dir).unwrap();
        let script = format!("ls {h} >/dev/null 2>&1 && echo HOME; ls {h}/.ssh >/dev/null 2>&1 && echo SSH; touch /part/x 2>/dev/null && echo WRITE; [ $(ls /sys/class/net 2>/dev/null | wc -l) -gt 0 ] && echo SYS; grep -vc lo: /proc/net/dev; (echo > /dev/tcp/192.168.1.1/80) 2>/dev/null && echo NET; [ -n \"$WAYLAND_DISPLAY$DBUS_SESSION_BUS_ADDRESS\" ] && echo ENV; echo end", h = home().display());
        let p = Part { api: 1, id: "t".into(), name: "T".into(), run: vec!["bash".into(), "-c".into(), script], read: vec![], watch: vec![], sounds: vec![], outside: Default::default(), actions: Default::default() };
        let out = boxed(&dir, &dir, &p, &json!({})).await;
        std::fs::remove_dir(&dir).unwrap();
        assert_eq!(out.unwrap().trim(), "2\nend"); // two header lines, no network card besides lo
    }
}
