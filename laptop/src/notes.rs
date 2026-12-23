//! Phone notifications shown on the laptop.
use serde::Serialize;
use serde_json::Value;

pub const MOST: usize = 50;

#[derive(Clone, PartialEq, Serialize, Debug)]
pub struct Note { pub id: String, pub app: String, pub title: String, pub text: String, pub time: u64, pub reply: bool, #[serde(skip)] pub silent: bool }

fn plain(v: &Value, most: usize) -> String {
    let s: String = v.as_str().unwrap_or("").chars().map(|c| if c == '\n' { c } else if c.is_control() { ' ' } else { c }).take(most).collect();
    s.trim().into()
}
pub fn is_id(s: &str) -> bool { s.len() == 16 && s.bytes().all(|b| b.is_ascii_hexdigit()) }

pub fn read(v: &Value) -> Option<Note> {
    let n = Note { id: v["id"].as_str().filter(|s| is_id(s))?.into(), app: plain(&v["app"], 40), title: plain(&v["title"], 120), text: plain(&v["text"], 500),
        time: v["time"].as_u64().unwrap_or(0), reply: v["reply"] == true, silent: v["silent"] == true };
    (!n.title.is_empty() || !n.text.is_empty()).then_some(n)
}

/// Puts the note first. True when it says something new, so it deserves a popup.
pub fn add(list: &mut Vec<Note>, n: Note) -> bool {
    let old = list.iter().position(|o| o.id == n.id).map(|i| list.remove(i));
    let new = !n.silent && old.is_none_or(|o| o.text != n.text || o.title != n.title);
    list.insert(0, n);
    list.truncate(MOST);
    new
}

/// Text and numbers only, in sane sizes. For lists the bar shows as they are.
pub fn cut(v: &Value, most: usize) -> Value {
    match v {
        Value::String(_) => plain(v, 2000).into(),
        Value::Array(a) => a.iter().take(most).map(|x| cut(x, 0)).collect(),
        Value::Object(o) => o.iter().take(10).map(|(k, x)| (k.clone(), if x.is_object() || x.is_array() { Value::Null } else { cut(x, 0) })).collect(),
        other => other.clone(),
    }
}
pub fn safe(head: &str, body: &str) -> (String, String) {
    words(&Note { id: String::new(), app: String::new(), title: head.into(), text: body.into(), time: 0, reply: false, silent: false })
}

/// Words for Omarchy's notification command. The body allows markup there, and a leading "-" would look like an option.
pub fn words(n: &Note) -> (String, String) {
    let lead = |s: String| if s.starts_with('-') { format!("\u{200b}{s}") } else { s };
    let head = if n.title.is_empty() || n.title == n.app { n.app.clone() } else if n.app.is_empty() { n.title.clone() } else { format!("{} ({})", n.title, n.app) };
    (lead(if head.is_empty() { "Phone".into() } else { head }), lead(n.text.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    fn note(id: u8, text: &str) -> Note { read(&json!({ "id": format!("{id:016x}"), "app": "Chat", "title": "Sami", "text": text })).unwrap() }
    #[test]
    fn repeated_notes_do_not_pop_up_again() {
        let mut l = vec![];
        assert!(add(&mut l, note(1, "hi")));
        assert!(!add(&mut l, note(1, "hi")));
        assert!(add(&mut l, note(1, "are you there?")));
        for i in 2..99 { add(&mut l, note(i, "x")); }
        assert_eq!((l.len(), l[0].id.as_str()), (MOST, "0000000000000062"));
    }
    #[test]
    fn text_cannot_become_markup_or_options() {
        let mut n = note(1, "--exec <img src=x> & more");
        n.title = "--action".into();
        let (h, b) = words(&n);
        assert!(!h.starts_with('-') && !b.starts_with('-') && !b.contains('<'));
        assert!(read(&json!({ "id": "../../etc/passwd", "text": "x" })).is_none());
        assert!(read(&json!({ "id": "0000000000000001", "title": " ", "text": "" })).is_none());
    }
}
