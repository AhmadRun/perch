//! What `fastfetch` says on this laptop, with the user's own settings and picture, for the phone's home page.
use ring::digest;
use serde_json::{Value, json};
use std::path::PathBuf;
use std::process::Stdio;
use std::time::Duration;

fn home() -> PathBuf { PathBuf::from(std::env::var_os("HOME").unwrap_or_default()) }

async fn run(program: &str, args: &[&str]) -> Option<Vec<u8>> {
    let o = tokio::process::Command::new(program).args(args).stdin(Stdio::null()).stderr(Stdio::null()).kill_on_drop(true).output();
    tokio::time::timeout(Duration::from_secs(8), o).await.ok()?.ok().filter(|o| o.status.success()).map(|o| o.stdout)
}

/// Plain lines: no colors, no icons of a font the phone does not have, no rows of dots.
fn lines(text: &str) -> Vec<String> {
    let mut out = vec![];
    for l in text.lines() {
        let mut s = String::new();
        let mut it = l.chars().peekable();
        while let Some(c) = it.next() {
            if c == '\u{1b}' { if it.next() == Some('[') { while it.next().is_some_and(|x| !x.is_ascii_alphabetic()) {} } continue }
            let private = matches!(c as u32, 0xe000..=0xf8ff | 0xf0000..=0x10ffff);
            s.push(if private || c.is_control() { ' ' } else { c });
        }
        let s = s.split_whitespace().collect::<Vec<_>>().join(" ");
        if s.chars().any(|c| c.is_alphanumeric()) { out.push(s.chars().take(80).collect()) }
        if out.len() == 24 { break }
    }
    out
}

/// The picture named in the settings, made small. Text logos are left out.
async fn picture() -> Option<String> {
    let text = std::fs::read_to_string(home().join(".config/fastfetch/config.jsonc")).ok()?;
    let logo = text.split("\"logo\"").nth(1)?.split('}').next()?;
    let source = logo.split("\"source\"").nth(1)?.split('"').nth(1)?;
    let path = source.strip_prefix("~/").map(|r| home().join(r)).unwrap_or_else(|| source.into());
    let kind = path.extension()?.to_str()?.to_lowercase();
    if !matches!(kind.as_str(), "png" | "jpg" | "jpeg" | "webp" | "sixel" | "six") || std::fs::metadata(&path).ok()?.len() > 8_000_000 { return None }
    let from = format!("{}:{}", match kind.as_str() { "six" => "sixel", "jpeg" => "jpg", k => k }, path.display());
    let png = run("magick", &[&from, "-resize", "260x260>", "-strip", "png:-"]).await.filter(|p| !p.is_empty() && p.len() < 200_000)?;
    Some(base64(&png))
}
fn base64(b: &[u8]) -> String {
    const A: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut s = String::with_capacity(b.len() * 4 / 3 + 4);
    for c in b.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        for i in 0..4 { s.push(if i <= c.len() { A[(n >> (18 - 6 * i)) as usize & 63] as char } else { '=' }) }
    }
    s
}

fn colors() -> Vec<String> {
    let t: toml::Table = std::fs::read_to_string(crate::theme::path()).ok().and_then(|t| t.parse().ok()).unwrap_or_default();
    ["red", "orange", "yellow", "green", "cyan", "blue", "magenta", "foreground"].iter().filter_map(|k| t.get(*k)?.as_str()).filter(|c| c.len() == 7 && c.starts_with('#') && c[1..].bytes().all(|b| b.is_ascii_hexdigit())).map(String::from).collect()
}

pub async fn read() -> Option<Value> {
    let text = run("fastfetch", &["--pipe", "true", "--logo", "none"]).await?;
    let l = lines(&String::from_utf8_lossy(&text));
    if l.is_empty() { return None }
    Some(json!({ "t": "fetch", "lines": l, "picture": picture().await, "colors": colors() }))
}
pub fn mark(v: &Value) -> Vec<u8> { digest::digest(&digest::SHA256, v.to_string().as_bytes()).as_ref().to_vec() }

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn lines_are_plain() {
        assert_eq!(lines("● ● ●\n\u{1b}[1;31m\u{f303}  Linux 7\u{1b}[0m\n\n  \u{f08c7} 1149 (pacman)\n"), ["Linux 7", "1149 (pacman)"]);
        assert_eq!((base64(b"a"), base64(b"ab"), base64(b"abc")), ("YQ==".into(), "YWI=".into(), "YWJj".to_string()));
    }
}
