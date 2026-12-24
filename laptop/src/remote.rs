//! The phone as a touchpad, keyboard and media remote. Everything goes through the desktop's own ways, no admin rights.
use crate::crypto::AnyError;
use serde_json::{Value, json};
use std::process::Stdio;
use std::sync::mpsc;
use std::time::{Duration, Instant};
use tokio::io::AsyncWriteExt;
use wayland_client::globals::{GlobalListContents, registry_queue_init};
use wayland_client::protocol::{wl_pointer, wl_registry};
use wayland_client::{Connection, Dispatch, QueueHandle, delegate_noop};
use wayland_protocols_wlr::virtual_pointer::v1::client::{zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1, zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1};

pub enum Move { By(f64, f64), Scroll(f64, f64), Button(u32, bool) }

struct Nothing;
impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for Nothing {
    fn event(_: &mut Self, _: &wl_registry::WlRegistry, _: wl_registry::Event, _: &GlobalListContents, _: &Connection, _: &QueueHandle<Self>) {}
}
delegate_noop!(Nothing: ignore ZwlrVirtualPointerManagerV1);
delegate_noop!(Nothing: ignore ZwlrVirtualPointerV1);

/// A mouse that lives as long as the sender. Buttons that are still down are let go at the end.
pub fn pointer() -> Result<mpsc::Sender<Move>, AnyError> {
    let c = Connection::connect_to_env()?;
    let (globals, mut queue) = registry_queue_init::<Nothing>(&c)?;
    let manager: ZwlrVirtualPointerManagerV1 = globals.bind(&queue.handle(), 1..=2, ())?;
    let p = manager.create_virtual_pointer(None, &queue.handle(), ());
    queue.roundtrip(&mut Nothing)?;
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let start = Instant::now();
        let mut held = vec![];
        let press = |b: u32, down: bool| { p.button(start.elapsed().as_millis() as u32, b, if down { wl_pointer::ButtonState::Pressed } else { wl_pointer::ButtonState::Released }); p.frame(); };
        while let Ok(m) = rx.recv() {
            let t = start.elapsed().as_millis() as u32;
            match m {
                Move::By(x, y) => { p.motion(t, x, y); p.frame() }
                Move::Scroll(x, y) => {
                    p.axis_source(wl_pointer::AxisSource::Finger);
                    if y != 0.0 { p.axis(t, wl_pointer::Axis::VerticalScroll, y) }
                    if x != 0.0 { p.axis(t, wl_pointer::Axis::HorizontalScroll, x) }
                    p.frame();
                }
                Move::Button(b, down) => { held.retain(|h| *h != b); if down { held.push(b) } press(b, down) }
            }
            if c.flush().is_err() { return }
        }
        for b in held { press(b, false) }
        p.destroy();
        let _ = queue.roundtrip(&mut Nothing);
    });
    Ok(tx)
}

pub fn read_move(v: &Value) -> Vec<Move> {
    let n = |k: &str| v[k].as_f64().filter(|x| x.is_finite()).unwrap_or(0.0).clamp(-2000.0, 2000.0);
    match v["t"].as_str() {
        Some("m") => vec![Move::By(n("x"), n("y"))],
        Some("s") => vec![Move::Scroll(n("x"), n("y"))],
        Some("b") => {
            let b = match v["b"].as_str() { Some("left") => 0x110, Some("right") => 0x111, Some("middle") => 0x112, _ => return vec![] };
            match v["s"].as_str() { Some("click") => vec![Move::Button(b, true), Move::Button(b, false)], Some("down") => vec![Move::Button(b, true)], Some("up") => vec![Move::Button(b, false)], _ => vec![] }
        }
        _ => vec![],
    }
}

/// Letters we have on a keyboard go there. The rest, such as emoji, still goes through `wtype`.
pub struct Typist { map: std::sync::Arc<crate::keyboard::Map>, keys: crate::keyboard::Keys }
impl Typist {
    pub fn new() -> Result<Self, AnyError> { let map = std::sync::Arc::new(crate::keyboard::Map::new()?); Ok(Self { keys: crate::keyboard::start(map.clone())?, map }) }
    async fn press(&self, p: crate::keyboard::Press) { let (tx, rx) = tokio::sync::oneshot::channel(); if self.keys.send((p, tx)).is_ok() { let _ = rx.await; } }

    pub async fn keys(&self, v: &Value) -> Result<(), AnyError> {
        use crate::keyboard::{Press, named};
        match v["t"].as_str() {
            Some("key") => self.press(Press::Key(named(v["key"].as_str().unwrap_or("")).ok_or("unknown key")?, v["n"].as_u64().unwrap_or(1).clamp(1, 100))).await,
            Some("type") => for (ours, part) in parts(v["text"].as_str().unwrap_or(""), |c| self.map.has(c)) {
                if ours { self.press(Press::Text(part)).await; continue }
                // On stdin, so what you type never shows in the process list.
                let mut p = tokio::process::Command::new("wtype").arg("-").stdin(Stdio::piped()).spawn()?;
                let mut i = p.stdin.take().ok_or("no input")?;
                i.write_all(part.as_bytes()).await?;
                drop(i);
                p.wait().await?;
            },
            _ => {}
        }
        Ok(())
    }
}
/// Splits text into runs that our keyboard has and runs that it has not.
fn parts(text: &str, has: impl Fn(char) -> bool) -> Vec<(bool, String)> {
    let mut out: Vec<(bool, String)> = vec![];
    for c in text.chars().filter(|c| !c.is_control()).take(1000) {
        let ours = has(c);
        match out.last_mut() { Some((o, s)) if *o == ours => s.push(c), _ => out.push((ours, c.into())) }
    }
    out
}

async fn run(program: &str, args: &[&str]) -> String {
    tokio::process::Command::new(program).args(args).stderr(Stdio::null()).output().await.map(|o| String::from_utf8_lossy(&o.stdout).into_owned()).unwrap_or_default()
}
pub async fn workspace(next: bool) { run("hyprctl", &["dispatch", if next { "hl.dsp.focus({ workspace = \"r+1\" })" } else { "hl.dsp.focus({ workspace = \"r-1\" })" }]).await; }
pub async fn lock() {
    match tokio::process::Command::new("omarchy-system-lock").stdin(Stdio::null()).output().await {
        Ok(o) if !o.status.success() => eprintln!("lock: {}", String::from_utf8_lossy(&o.stderr).trim()),
        Err(e) => eprintln!("lock: {e}"),
        _ => {}
    }
}

const SINK: &str = "@DEFAULT_AUDIO_SINK@";
async fn volume() -> (f64, bool) {
    let v = run("wpctl", &["get-volume", SINK]).await;
    (v.split_whitespace().nth(1).and_then(|n| n.parse().ok()).unwrap_or(0.0), v.contains("MUTED"))
}

/// Which player the phone shows and controls: the one that started last, and after a pause still the same one.
#[derive(Default)]
pub struct Players { playing: Vec<String>, now: Option<String> }
impl Players {
    fn update(&mut self, all: &[(String, bool)]) -> Option<(String, bool)> {
        let plays = |n: &String| all.iter().any(|(a, p)| a == n && *p);
        self.playing.retain(plays);
        for (n, p) in all { if *p && !self.playing.contains(n) { self.playing.push(n.clone()) } }
        let here = self.now.take().filter(|n| all.iter().any(|(a, _)| a == n));
        self.now = self.playing.last().cloned().or(here).or_else(|| all.first().map(|(n, _)| n.clone()));
        self.now.clone().map(|n| { let p = plays(&n); (n, p) })
    }
    async fn find(&mut self, c: &zbus::Connection) -> Option<(String, bool)> { self.update(&players(c).await) }
}
async fn players(c: &zbus::Connection) -> Vec<(String, bool)> {
    let Ok(answer) = c.call_method(Some("org.freedesktop.DBus"), "/org/freedesktop/DBus", Some("org.freedesktop.DBus"), "ListNames", &()).await else { return vec![] };
    let names: Vec<String> = answer.body().deserialize().unwrap_or_default();
    let mut all = vec![];
    for n in names.into_iter().filter(|n| n.starts_with("org.mpris.MediaPlayer2.")) {
        let playing = get(c, &n, "PlaybackStatus").await.and_then(|v| v.downcast_ref::<&str>().ok().map(|s| s == "Playing")).unwrap_or(false);
        all.push((n, playing));
    }
    all
}
async fn get(c: &zbus::Connection, name: &str, what: &str) -> Option<zbus::OwnedVariant> {
    let args = ("org.mpris.MediaPlayer2.Player", what);
    let call = c.call_method(Some(name), "/org/mpris/MediaPlayer2", Some("org.freedesktop.DBus.Properties"), "Get", &args);
    let answer = tokio::time::timeout(Duration::from_secs(1), call).await.ok()?.ok()?;
    let value: Option<zbus::OwnedVariant> = answer.body().deserialize().ok();
    value
}

pub async fn now_playing(c: &zbus::Connection, who: &mut Players) -> Value {
    let (vol, muted) = volume().await;
    let (mut title, mut artist, mut playing) = (String::new(), String::new(), false);
    if let Some((n, p)) = who.find(c).await {
        playing = p;
        if let Some(m) = get(c, &n, "Metadata").await && let Ok(m) = std::collections::HashMap::<String, zbus::OwnedVariant>::try_from(m) {
            let cut = |s: &str| s.chars().filter(|c| !c.is_control()).take(120).collect::<String>();
            title = m.get("xesam:title").and_then(|v| v.downcast_ref::<&str>().ok().map(cut)).unwrap_or_default();
            artist = m.get("xesam:artist").and_then(|v| v.try_clone().ok()).and_then(|v| Vec::<String>::try_from(v).ok()).map(|a| cut(&a.join(", "))).unwrap_or_default();
        }
    }
    json!({ "t": "media", "title": title, "artist": artist, "playing": playing, "volume": (vol * 100.0).round() as u64, "muted": muted })
}

/// Stops every player that plays now. One that is already paused stays paused.
pub async fn pause_all() {
    let Ok(c) = zbus::Connection::session().await else { return };
    for (n, _) in players(&c).await.into_iter().filter(|p| p.1) {
        let _ = c.call_method(Some(n.as_str()), "/org/mpris/MediaPlayer2", Some("org.mpris.MediaPlayer2.Player"), "Pause", &()).await;
    }
}
pub async fn mute(on: bool) { run("wpctl", &["set-mute", SINK, if on { "1" } else { "0" }]).await; }

pub async fn media(c: &zbus::Connection, who: &mut Players, what: &str) {
    match what {
        "up" => { run("wpctl", &["set-volume", "-l", "1.0", SINK, "5%+"]).await; }
        "down" => { run("wpctl", &["set-volume", SINK, "5%-"]).await; }
        "mute" => { run("wpctl", &["set-mute", SINK, "toggle"]).await; }
        "play" | "next" | "prev" => if let Some((n, _)) = who.find(c).await {
            let m = match what { "play" => "PlayPause", "next" => "Next", _ => "Previous" };
            let _ = c.call_method(Some(n.as_str()), "/org/mpris/MediaPlayer2", Some("org.mpris.MediaPlayer2.Player"), m, &()).await;
        },
        _ => {}
    }
}

/// Rings this laptop for half a minute, then puts the volume back.
pub struct Ring { before: Option<(f64, bool)> }
impl Drop for Ring {
    fn drop(&mut self) {
        let Some((v, muted)) = self.before.take() else { return };
        tokio::spawn(async move { run("wpctl", &["set-volume", SINK, &format!("{v:.2}")]).await; if muted { run("wpctl", &["set-mute", SINK, "1"]).await; } });
    }
}
pub async fn ring() {
    let _back = Ring { before: Some(volume().await) };
    run("wpctl", &["set-mute", SINK, "0"]).await;
    run("wpctl", &["set-volume", SINK, "0.85"]).await;
    let began = Instant::now();
    while began.elapsed() < Duration::from_secs(30) {
        let r = tokio::process::Command::new("pw-play").arg("/usr/share/sounds/freedesktop/stereo/alarm-clock-elapsed.oga").kill_on_drop(true).status().await;
        if !r.is_ok_and(|s| s.success()) { tokio::time::sleep(Duration::from_secs(1)).await }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    /// Needs a real desktop: cargo test desktop -- --ignored --nocapture
    #[tokio::test]
    #[ignore]
    async fn the_desktop_answers() {
        let mouse = pointer().expect("mouse");
        for x in [7.0, -7.0] { mouse.send(Move::By(x, 0.0)).unwrap(); tokio::time::sleep(Duration::from_millis(150)).await; println!("cursor {}", run("hyprctl", &["cursorpos"]).await.trim()); }
        Typist::new().expect("keyboard");
        let bus = zbus::Connection::session().await.unwrap();
        println!("{}", now_playing(&bus, &mut Players::default()).await);
    }
    #[test]
    fn the_newest_player_wins() {
        let l = |a: &[(&str, bool)]| a.iter().map(|(n, p)| (n.to_string(), *p)).collect::<Vec<_>>();
        let mut w = Players::default();
        assert_eq!(w.update(&l(&[("song", true), ("video", false)])), Some(("song".into(), true)));
        assert_eq!(w.update(&l(&[("song", true), ("video", true)])), Some(("video".into(), true)));
        assert_eq!(w.update(&l(&[("song", false), ("video", false)])), Some(("video".into(), false)));
        assert_eq!(w.update(&l(&[("song", false)])), Some(("song".into(), false)));
        assert_eq!(w.update(&[]), None);
    }
    #[test]
    fn only_known_buttons_and_keys() {
        assert_eq!(read_move(&json!({ "t": "b", "b": "left", "s": "click" })).len(), 2);
        assert!(read_move(&json!({ "t": "b", "b": "power", "s": "click" })).is_empty() && read_move(&json!({ "t": "x" })).is_empty());
        assert!(matches!(read_move(&json!({ "t": "m", "x": 1e300, "y": "a" }))[..], [Move::By(2000.0, 0.0)]));
        use crate::keyboard::named;
        assert!(named("Return").is_some() && named("-k").is_none() && named("F1").is_none());
        assert_eq!(parts("hi 😀👍 x\n", |c| c.is_ascii()), [(true, "hi ".to_string()), (false, "😀👍".into()), (true, " x".into())]);
    }
}
