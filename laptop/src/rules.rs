//! "When this happens, do that." Fixed lists on both sides, so a rule can never run a free command.
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::path::Path;

pub const WHEN: [&str; 7] = ["call", "away", "near", "battery-low", "battery-full", "charging", "prayer"];
pub const DO: [&str; 5] = ["pause", "mute", "unmute", "lock", "notify"];

#[derive(Clone, PartialEq, Debug, Serialize, Deserialize)]
pub struct Rule { pub when: String, #[serde(rename = "do")] pub act: String, pub on: bool }

/// Anything unknown is dropped, as are doubles. At most 30.
pub fn read(v: &Value) -> Vec<Rule> {
    let mut out: Vec<Rule> = vec![];
    for r in v.as_array().into_iter().flatten().take(60) {
        let Ok(r) = serde_json::from_value::<Rule>(r.clone()) else { continue };
        if WHEN.contains(&r.when.as_str()) && DO.contains(&r.act.as_str()) && !out.iter().any(|o| o.when == r.when && o.act == r.act) && out.len() < 30 { out.push(r) }
    }
    out
}
pub fn load(dir: &Path) -> Vec<Rule> { std::fs::read(dir.join("rules.json")).ok().and_then(|b| serde_json::from_slice(&b).ok()).map(|v| read(&v)).unwrap_or_default() }

/// Battery events fire once when the line is crossed, not on every percent.
#[derive(Default)]
pub struct Battery { last: Option<(u64, bool)> }
impl Battery {
    pub fn events(&mut self, level: u64, charging: bool) -> Vec<&'static str> {
        let before = self.last.replace((level, charging));
        let Some((l, c)) = before else { return vec![] };
        let mut e = vec![];
        if !charging && level <= 20 && (l > 20 || c) { e.push("battery-low") }
        if charging && level >= 100 && (l < 100 || !c) { e.push("battery-full") }
        if charging && !c { e.push("charging") }
        e
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn only_known_rules_stay() {
        let r = read(&json!([{ "when": "call", "do": "pause", "on": true }, { "when": "call", "do": "pause", "on": false }, { "when": "call", "do": "rm -rf ~", "on": true }, { "when": "x", "do": "lock", "on": true }, 5]));
        assert_eq!(r, [Rule { when: "call".into(), act: "pause".into(), on: true }]);
    }
    #[test]
    fn battery_events_fire_once() {
        let mut b = Battery::default();
        assert!(b.events(15, false).is_empty()); // the first value is no change
        assert!(b.events(50, true) == ["charging"] && b.events(99, true).is_empty() && b.events(100, true) == ["battery-full"] && b.events(100, true).is_empty());
        assert!(b.events(21, false).is_empty() && b.events(20, false) == ["battery-low"] && b.events(19, false).is_empty());
    }
}
