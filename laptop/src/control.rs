//! Every installed Omarchy plugin, controllable from the phone, with no work by its author.
//! Settings come from the plugin's own manifest, commands from the running shell. Both are checked again before use.
use crate::crypto::AnyError;
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::path::PathBuf;
use std::process::Stdio;
use std::time::Duration;

const SHELL: &str = "/usr/share/omarchy/shell";
#[derive(Clone, Debug, PartialEq)]
pub struct Command { target: String, name: String, args: Vec<(String, String)> }

async fn run(program: &str, args: &[&str]) -> Result<String, AnyError> {
    let o = tokio::time::timeout(Duration::from_secs(12), tokio::process::Command::new(program).args(args).stdin(Stdio::null()).kill_on_drop(true).output()).await.map_err(|_| "this took too long")??;
    let text = String::from_utf8_lossy(&o.stdout).into_owned();
    if !o.status.success() { return Err(cut(&(String::from_utf8_lossy(&o.stderr).into_owned() + &text), 200).into()) }
    Ok(text)
}
fn cut(s: &str, most: usize) -> String { s.trim().chars().filter(|c| !c.is_control() || *c == '\n').take(most).collect() }
fn dir() -> PathBuf { PathBuf::from(std::env::var_os("HOME").unwrap_or_default()).join(".config/omarchy") }

/// `function setMode(mode: string): void` under `target x`.
fn commands(text: &str) -> Vec<Command> {
    let (mut target, mut out) = (String::new(), vec![]);
    for l in text.lines() {
        if let Some(t) = l.strip_prefix("target ") { target = t.trim().into(); continue }
        let Some((name, rest)) = l.trim().strip_prefix("function ").and_then(|f| f.split_once('(')) else { continue };
        let Some((args, _)) = rest.split_once(')') else { continue };
        let args = args.split(',').filter(|a| !a.trim().is_empty()).map(|a| { let (n, t) = a.split_once(':').unwrap_or((a, "string")); (n.trim().to_string(), t.trim().to_string()) }).collect();
        out.push(Command { target: target.clone(), name: name.into(), args });
    }
    out
}

/// The names a plugin gives its commands. Usually its id, sometimes a word of its own, which then stands in its files.
fn targets(id: &str) -> Vec<String> {
    let mut found = vec![];
    let mut look = vec![(dir().join("plugins").join(id), 0)];
    while let Some((d, deep)) = look.pop() {
        for e in std::fs::read_dir(d).into_iter().flatten().flatten().take(200) {
            let p = e.path();
            if p.is_dir() && deep < 4 && !e.file_name().to_string_lossy().starts_with('.') { look.push((p, deep + 1)); continue }
            if p.extension().is_none_or(|x| x != "qml") { continue }
            for l in std::fs::read_to_string(&p).unwrap_or_default().lines() {
                if let Some(t) = l.trim().strip_prefix("target:").map(str::trim).and_then(|t| t.strip_prefix('"')).and_then(|t| t.split('"').next()) { found.push(t.to_string()) }
            }
        }
    }
    found
}
fn belongs(target: &str, id: &str, own: &[String]) -> bool { target == id || target.starts_with(&format!("{id}.")) || own.iter().any(|t| t == target) }

fn entry<'a>(v: &'a Value, id: &str) -> Option<&'a Value> {
    match v {
        Value::Object(o) if o.get("id").and_then(|i| i.as_str()) == Some(id) => Some(v),
        Value::Object(o) => o.values().find_map(|x| entry(x, id)),
        Value::Array(a) => a.iter().find_map(|x| entry(x, id)),
        _ => None,
    }
}
fn read(p: PathBuf) -> Value { std::fs::read(p).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default() }

/// Settings the phone can show. Colors, lists and other special kinds stay on the laptop.
fn settings(manifest: &Value, now: Option<&Value>) -> Vec<Value> {
    let w = &manifest["barWidget"];
    w["schema"].as_array().into_iter().flatten().take(80).filter_map(|s| {
        let (key, kind) = (s["key"].as_str()?, s["type"].as_str()?);
        if !matches!(kind, "enum" | "integer" | "number" | "boolean" | "string") { return None }
        let value = now.and_then(|n| n.get(key)).or(w["defaults"].get(key)).unwrap_or(&s["defaultValue"]);
        Some(json!({ "key": key, "type": kind, "label": cut(s["label"].as_str().unwrap_or(key), 80), "more": cut(s["description"].as_str().unwrap_or(""), 240),
            "options": s["options"].as_array().map(|o| o.iter().take(40).filter_map(|x| x.as_str().map(String::from).or(x["value"].as_str().map(String::from))).collect::<Vec<_>>()),
            "min": s["min"].as_f64(), "max": s["max"].as_f64(), "step": s["step"].as_f64(), "value": value }))
    }).collect()
}

pub async fn list() -> Value {
    let known: Value = run("omarchy", &["plugin", "list", "--json"]).await.ok().and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
    let all = commands(&run("quickshell", &["ipc", "-p", SHELL, "show"]).await.unwrap_or_default());
    let shell = read(dir().join("shell.json"));
    let mut out = BTreeMap::new();
    for p in known.as_array().into_iter().flatten().filter(|p| p["firstParty"] == false) {
        let Some(id) = p["id"].as_str().filter(|i| crate::plugins::good_id(i) && !i.ends_with(".perch")) else { continue };
        let (m, own) = (read(dir().join("plugins").join(id).join("manifest.json")), targets(id));
        // show/hide are second names of open/close.
        let c: Vec<Value> = all.iter().filter(|c| belongs(&c.target, id, &own) && c.args.len() <= 1 && !matches!(c.name.as_str(), "show" | "hide" | "ping" | "probe"))
            .map(|c| json!({ "target": c.target, "name": c.name, "arg": c.args.first().map(|a| a.0.clone()), "kind": c.args.first().map(|a| a.1.clone()) })).collect();
        let name = cut(p["name"].as_str().unwrap_or(id), 60);
        out.insert((name.to_lowercase(), id.to_string()), json!({ "id": id, "name": name, "text": cut(m["description"].as_str().unwrap_or(""), 300), "on": p["enabled"] == true, "can_disable": p["canDisable"] == true,
            "settings": settings(&m, entry(&shell, id)), "commands": c }));
    }
    json!({ "t": "exts", "allowed": true, "list": out.into_values().collect::<Vec<_>>() })
}

/// The value as text for `omarchy bar set`, only if the plugin's own description allows it.
fn allowed(s: &Value, v: &Value) -> Result<String, AnyError> {
    let fits = |n: f64| s["min"].as_f64().is_none_or(|m| n >= m) && s["max"].as_f64().is_none_or(|m| n <= m);
    match s["type"].as_str() {
        Some("boolean") => v.as_bool().map(|b| b.to_string()),
        Some("integer") => v.as_i64().filter(|n| fits(*n as f64)).map(|n| n.to_string()),
        Some("number") => v.as_f64().filter(|n| fits(*n)).map(|n| n.to_string()),
        Some("enum") => v.as_str().filter(|x| s["options"].as_array().is_some_and(|o| o.iter().any(|i| i == x))).map(|x| Value::from(x).to_string()),
        Some("string") => v.as_str().filter(|x| x.chars().count() <= 300 && !x.chars().any(|c| c.is_control())).map(|x| Value::from(x).to_string()),
        _ => None,
    }.ok_or_else(|| "this value is not allowed".into())
}

async fn find(id: &str) -> Result<Value, AnyError> { list().await["list"].as_array().into_iter().flatten().find(|p| p["id"] == id).cloned().ok_or_else(|| "this plugin is gone".into()) }

pub async fn set(id: &str, key: &str, value: &Value) -> Result<String, AnyError> {
    let p = find(id).await?;
    let s = p["settings"].as_array().into_iter().flatten().find(|s| s["key"] == key).ok_or("unknown setting")?;
    run("omarchy", &["bar", "set", id, key, &allowed(s, value)?, "--json"]).await.map(|_| String::new())
}
pub async fn press(id: &str, target: &str, name: &str, arg: Option<&str>) -> Result<String, AnyError> {
    let p = find(id).await?;
    let c = p["commands"].as_array().into_iter().flatten().find(|c| c["target"] == target && c["name"] == name).ok_or("unknown command")?;
    let mut a = vec![target, name];
    if !c["arg"].is_null() {
        let x = arg.filter(|x| x.chars().count() <= 300 && !x.chars().any(|c| c.is_control()) && !x.starts_with('-')).ok_or("this value is not allowed")?;
        a.push(x);
    }
    Ok(cut(&run("omarchy-shell", &a).await?, 300))
}
pub async fn turn(id: &str, on: bool) -> Result<String, AnyError> {
    let p = find(id).await?;
    if !on && p["can_disable"] != true { return Err("Omarchy needs this plugin".into()) }
    run("omarchy", &["plugin", if on { "enable" } else { "disable" }, id]).await.map(|_| String::new())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reads_the_commands_of_a_shell() {
        let c = commands("target a.b\n  function open(): void\n  function setMode(mode: string): void\ntarget other\n  function two(a: int, b: int): string\n");
        assert_eq!((c.len(), c[1].args[0].0.as_str(), c[2].args.len(), c[2].target.as_str()), (3, "mode", 2, "other"));
        assert!(belongs("a.b.mail", "a.b", &[]) && !belongs("a.bc", "a.b", &[]) && belongs("lock", "x", &["lock".into()]));
    }
    #[test]
    fn values_must_fit_the_description() {
        let s = json!({ "type": "integer", "min": 0, "max": 60 });
        assert!(allowed(&s, &json!(10)).unwrap() == "10" && allowed(&s, &json!(61)).is_err() && allowed(&s, &json!("5; ls")).is_err());
        let e = json!({ "type": "enum", "options": ["MWL", "ISNA"] });
        assert!(allowed(&e, &json!("MWL")).unwrap() == "\"MWL\"" && allowed(&e, &json!("--x")).is_err());
        assert!(allowed(&json!({ "type": "color" }), &json!("#fff")).is_err());
    }
}
