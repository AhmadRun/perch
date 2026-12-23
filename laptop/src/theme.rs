//! Turns the live Omarchy colors into the few the phone needs, always readable.
use serde_json::{Value, json};
use std::path::PathBuf;

type Rgb = [u8; 3];

pub fn path() -> PathBuf {
    std::env::var_os("XDG_STATE_HOME").map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(std::env::var_os("HOME").unwrap_or_default()).join(".local/state"))
        .join("omarchy/current/theme/colors.toml")
}

fn parse(s: &str) -> Option<Rgb> {
    let h = s.strip_prefix('#')?;
    if h.len() != 6 || !h.is_ascii() { return None; }
    let p = |i| u8::from_str_radix(&h[i..i + 2], 16).ok();
    Some([p(0)?, p(2)?, p(4)?])
}
fn mix(a: Rgb, b: Rgb, part: f64) -> Rgb { std::array::from_fn(|i| (a[i] as f64 * (1.0 - part) + b[i] as f64 * part).round() as u8) }
fn light(c: Rgb) -> f64 {
    let l = |v: u8| { let v = v as f64 / 255.0; if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) } };
    0.2126 * l(c[0]) + 0.7152 * l(c[1]) + 0.0722 * l(c[2])
}
fn contrast(a: Rgb, b: Rgb) -> f64 { let (x, y) = (light(a), light(b)); (x.max(y) + 0.05) / (x.min(y) + 0.05) }
/// Moves `c` toward black or white until it can be read on `on`.
fn readable(c: Rgb, on: Rgb, need: f64) -> Rgb {
    let end = if contrast([255; 3], on) > contrast([0; 3], on) { [255; 3] } else { [0; 3] };
    (0..=20).map(|i| mix(c, end, i as f64 / 20.0)).find(|x| contrast(*x, on) >= need).unwrap_or(end)
}

pub fn colors(text: &str) -> Option<Value> {
    let t: toml::Table = text.parse().ok()?;
    let get = |k: &str| t.get(k).and_then(|v| v.as_str()).and_then(parse);
    let (bg, fg) = (get("background")?, get("foreground")?);
    let acc = get("accent").unwrap_or(fg);
    let card = get("lighter_background").filter(|c| *c != bg).unwrap_or_else(|| mix(bg, fg, 0.09));
    let ink = readable(fg, card, 7.0);
    let pin = get("yellow").unwrap_or(acc);
    let on = |c: Rgb| if contrast(bg, c) >= 4.5 { bg } else { readable(bg, c, 4.5) };
    let h = |c: Rgb| format!("#{:02x}{:02x}{:02x}", c[0], c[1], c[2]);
    Some(json!({ "t": "theme", "dark": light(bg) < 0.18, "bg": h(bg), "card": h(card), "line": h(mix(card, ink, 0.18)),
        "ink": h(ink), "mut": h(readable(mix(ink, card, 0.35), card, 4.5)), "acc": h(acc), "on": h(on(acc)), "pin": h(pin), "pinInk": h(on(pin)) }))
}

pub fn current() -> Option<Value> { colors(&std::fs::read_to_string(path()).ok()?) }

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn low_contrast_theme_becomes_readable() {
        let v = colors("background='#777777'\nforeground='#808080'\naccent='#7a7a7a'").unwrap();
        let c = |k: &str| parse(v[k].as_str().unwrap()).unwrap();
        for (a, b) in [("ink", "card"), ("mut", "card"), ("on", "acc"), ("pinInk", "pin")] { assert!(contrast(c(a), c(b)) >= 4.4, "{a} on {b}: {v}"); }
    }
    #[test]
    fn bad_files_give_nothing() {
        for s in ["", "background='red'\nforeground='#ffffff'", "background='#ééé'\nforeground='#ffffff'", "[["] { assert!(colors(s).is_none()); }
    }
}
