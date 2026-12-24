//! Finds the phone, pairs with it, and keeps one encrypted connection. The laptop always dials out.
use crate::crypto::{self, AnyError, Identity};
use crate::notes::{self, Note};
use crate::plugins;
use crate::theme;
use crate::transfer::{self, Ask, Moving};
use futures_util::{SinkExt, StreamExt, stream::FuturesUnordered};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering::Relaxed};
use std::{path::PathBuf, sync::{Arc, Mutex}, time::Duration};
use tokio::net::TcpStream;
use tokio::sync::{Notify, mpsc, oneshot, watch};
use tokio::time::{Instant, MissedTickBehavior, interval, sleep, timeout};
use tokio_rustls::{TlsConnector, client::TlsStream};
use tokio_util::codec::{Framed, LinesCodec};

pub const PORT: u16 = 47115;
const PAIR_TIME: Duration = Duration::from_secs(180);
const PING: Duration = Duration::from_secs(15);

#[derive(Clone, PartialEq, Serialize)]
pub struct Version(&'static str);
impl Default for Version { fn default() -> Self { Version(env!("CARGO_PKG_VERSION")) } }

#[derive(Clone, Default, PartialEq, Serialize)]
pub struct Status {
    /// The bar plugin compares it with its own version.
    pub version: Version,
    pub paired: bool,
    pub connected: bool,
    /// "wifi" or "bluetooth"
    pub via: &'static str,
    pub phone: String,
    pub battery: Option<u8>,
    pub charging: bool,
    pub ringing: bool,
    pub pairing: Option<Pairing>,
    pub ask: Option<Ask>,
    pub transfer: Option<Moving>,
    pub link: bool,
    pub notes: Vec<Note>,
    /// The phone allowed calls and SMS.
    pub calls: bool,
    pub call: Option<Call>,
    /// Conversations, only while the Messages view is open.
    pub sms: Option<Value>,
    pub sms_open: Option<Value>,
    pub sms_sent: Option<bool>,
    /// The phone screen, while it opens or runs.
    pub show: Option<Show>,
    /// The laptop is ringing because the phone looks for it.
    pub ringing_here: bool,
}
#[derive(Clone, PartialEq, Serialize)]
pub struct Show { pub kind: &'static str, pub open: bool }
#[derive(Clone, PartialEq, Serialize)]
pub struct Call { pub state: String, pub name: String, pub number: String, /// Messenger, WhatsApp... Empty for a normal call.
    pub app: String, pub can_answer: bool, pub can_end: bool, pub video: bool, pub incoming: bool, /// The sound is on the laptop.
    pub here: bool }
#[derive(Clone, PartialEq, Serialize)]
pub struct Pairing { pub qr: Vec<String>, pub number: Option<String>, #[serde(skip)] secret: String, #[serde(skip)] end: Instant }

#[derive(Clone, Serialize, Deserialize)]
struct Phone { name: String, fingerprint: String, address: Option<IpAddr>, /// The user allowed the phone to move the mouse and type.
    #[serde(default)] remote: bool }

/// Wi-Fi or Bluetooth: TLS does not care what carries it.
pub trait Road: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send {}
impl<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send> Road for T {}
type Wire = Framed<TlsStream<Box<dyn Road>>, LinesCodec>;

#[derive(Clone)]
pub struct Link {
    pub status: watch::Sender<Status>,
    phone: Arc<Mutex<Option<Phone>>>,
    out: Arc<Mutex<Option<mpsc::Sender<Value>>>>,
    wake: Arc<Notify>,
    me: Arc<Identity>,
    dir: PathBuf,
    /// No address means the link runs over Bluetooth.
    peer: Arc<Mutex<Option<(Option<IpAddr>, String)>>>,
    bluetooth: Arc<crate::bt::Bluetooth>,
    group: Arc<Mutex<Option<oneshot::Sender<Value>>>>,
    adb: Arc<Mutex<Option<oneshot::Sender<Value>>>>,
    showing: Arc<Mutex<Option<Stop>>>,
    remote: Arc<Mutex<Option<Remote>>>,
    ring: Arc<Mutex<Option<Stop>>>,
    outgoing: Arc<Mutex<Option<(String, Vec<PathBuf>)>>>,
    job: Arc<Mutex<Option<tokio::task::AbortHandle>>>,
    clip: Arc<Mutex<Clip>>,
    popups: Arc<Mutex<Vec<Instant>>>,
    toast: Arc<Mutex<Option<String>>>,
    rules: Arc<Mutex<Vec<crate::rules::Rule>>>,
    battery: Arc<Mutex<crate::rules::Battery>>,
    away: Arc<Mutex<Option<Stop>>>,
    gone: Arc<AtomicBool>,
    store: Arc<crate::store::Store>,
    wanted: Arc<Mutex<Option<(String, crate::store::Entry)>>>,
    looking: Arc<AtomicBool>,
    /// The phone screen was opened for a video call, so it closes with it.
    for_call: Arc<AtomicBool>,
    drawing: Arc<tokio::sync::Mutex<()>>,
}

/// The last text seen on either side, so a copy never bounces back and forth.
#[derive(Default)]
struct Clip { last: String, wanted: bool }
const CLIP_MOST: usize = 100_000;

impl Link {
    pub fn open() -> Result<Self, AnyError> {
        let base = std::env::var_os("XDG_DATA_HOME").map(PathBuf::from)
            .unwrap_or(PathBuf::from(std::env::var_os("HOME").ok_or("HOME is not set")?).join(".local/share"));
        let dir = base.join("perch");
        std::os::unix::fs::DirBuilderExt::mode(std::fs::DirBuilder::new().recursive(true), 0o700).create(&dir)?;
        let phone: Option<Phone> = match std::fs::read(dir.join("phone.json")) {
            Ok(b) => Some(serde_json::from_slice(&b)?),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
            Err(e) => return Err(e.into()),
        };
        let status = Status { paired: phone.is_some(), phone: phone.as_ref().map(|p| p.name.clone()).unwrap_or_default(), ..Default::default() };
        Ok(Self { status: watch::Sender::new(status), phone: Arc::new(Mutex::new(phone)), out: Default::default(), wake: Default::default(), me: Arc::new(Identity::load(&dir)?), rules: Arc::new(Mutex::new(crate::rules::load(&dir))), battery: Default::default(), away: Default::default(), gone: Default::default(), dir,
            peer: Default::default(), outgoing: Default::default(), job: Default::default(), clip: Default::default(), popups: Default::default(), toast: Default::default(), store: Default::default(), wanted: Default::default(), looking: Default::default(), for_call: Default::default(), drawing: Default::default(),
            bluetooth: Arc::new(crate::bt::Bluetooth::new()), group: Default::default(), adb: Default::default(), showing: Default::default(), remote: Default::default(), ring: Default::default() })
    }

    fn change(&self, f: impl FnOnce(&mut Status)) {
        self.status.send_if_modified(|s| { let before = s.clone(); f(s); *s != before });
    }
    fn save(&self, p: Option<Phone>) -> Result<(), AnyError> {
        let file = self.dir.join("phone.json");
        match &p {
            Some(p) => crypto::write_private(&file, &serde_json::to_vec(p)?)?,
            None => if let Err(e) = std::fs::remove_file(&file) && e.kind() != std::io::ErrorKind::NotFound { return Err(e.into()) },
        }
        *self.phone.lock().unwrap() = p;
        Ok(())
    }
    fn send(&self, v: Value) -> Result<(), AnyError> {
        self.out.lock().unwrap().as_ref().ok_or("the phone is not connected")?.try_send(v).map_err(|_| "the phone is not answering".into())
    }

    pub fn command(&self, cmd: &str) -> Result<(), AnyError> {
        match cmd {
            "pair" => {
                let secret = crypto::secret()?;
                let uri = format!("perch://pair?v=1&s={secret}&f={}", self.me.fingerprint());
                let code = qrcode::QrCode::with_error_correction_level(uri.as_bytes(), qrcode::EcLevel::L)?;
                let colors = code.to_colors();
                let qr = colors.chunks(code.width()).map(|r| r.iter().map(|c| if *c == qrcode::Color::Dark { '1' } else { '0' }).collect()).collect();
                self.change(|s| s.pairing = Some(Pairing { qr, number: None, secret, end: Instant::now() + PAIR_TIME }));
                self.wake.notify_one();
            }
            "cancel" => { self.change(|s| s.pairing = None); self.wake.notify_one() }
            "unpair" => {
                let _ = self.send(json!({ "t": "unpair" }));
                self.save(None)?;
                self.change(|s| *s = Status::default());
                self.wake.notify_one();
            }
            "ring" | "ring-stop" => self.send(json!({ "t": "ring", "on": cmd == "ring" }))?,
            "stop" => self.stop_transfer(true),
            "call-answer" => {
                if !self.status.borrow().call.as_ref().is_some_and(|c| c.state == "ringing" && c.can_answer) { return Err("no call can be answered here".into()) }
                let me = self.clone();
                tokio::spawn(async move {
                    match crate::bt::call_sound(true).await {
                        Ok(()) => {
                            // The phone needs a moment to choose the laptop as its headset.
                            sleep(Duration::from_millis(700)).await;
                            if me.status.borrow().call.is_none() { let _ = crate::bt::call_sound(false).await; return }
                            me.change(|s| if let Some(c) = &mut s.call { c.here = true });
                            let _ = me.send(json!({ "t": "call-answer" }));
                        }
                        Err(e) => { eprintln!("call sound: {e}"); notify(&["-u", "critical", "-t", "8000", "Answer on the phone", "The call sound could not move to the laptop"]) }
                    }
                });
            }
            "screen" => {
                // During a call the sound already comes by Bluetooth. A second copy would echo.
                let call = self.status.borrow().call.is_some();
                self.show(if call { "call" } else { "screen" })?
            }
            "screen-stop" => { *self.showing.lock().unwrap() = None; self.change(|s| s.show = None); let _ = self.send(json!({ "t": "adb", "on": false })); }
            "remote-allow" | "remote-refuse" => {
                let yes = cmd == "remote-allow";
                let p = self.phone.lock().unwrap().clone().map(|mut p| { p.remote = yes; p });
                if p.is_some() { self.save(p)? }
                if yes { self.remote_on() }
                self.send(json!({ "t": "remote", "allowed": yes }))?;
            }
            "quiet" => self.ring_here(false),
            "hotspot" => {
                self.send(json!({ "t": "hotspot" }))?;
                notify(&["-t", "8000", "Turn on the hotspot on the phone", "The page is open there. The first time, choose its network in the Wi-Fi menu"]);
                // A known hotspot joins by itself as soon as the laptop sees it.
                tokio::spawn(async { for _ in 0..8 { sleep(Duration::from_secs(6)).await; let _ = tokio::process::Command::new("nmcli").args(["dev", "wifi", "rescan"]).stderr(std::process::Stdio::null()).status().await; } });
            }
            "call-end" => self.send(json!({ "t": "call-end" }))?,
            "call-to-phone" => { self.change(|s| if let Some(c) = &mut s.call { c.here = false }); tokio::spawn(async { let _ = crate::bt::call_sound(false).await; }); }
            "sms-list" => { self.change(|s| { s.sms_open = None; s.sms_sent = None }); self.send(json!({ "t": "sms-list" }))? }
            "sms-close" => { self.change(|s| { s.sms = None; s.sms_open = None; s.sms_sent = None }); let _ = self.send(json!({ "t": "sms-close" })); }
            "phone-link" => {
                let url = web_link(&self.clip.lock().unwrap().last).ok_or("copy a web link first")?;
                self.send(json!({ "t": "link", "url": url }))?;
            }
            _ => match cmd.split_once(' ') {
                Some(("accept", id)) => self.answer(id, true)?,
                Some(("refuse", id)) => self.answer(id, false)?,
                Some(("dismiss", id)) if notes::is_id(id) => {
                    self.send(json!({ "t": "note-dismiss", "id": id }))?;
                    self.change(|s| s.notes.retain(|n| n.id != id));
                }
                Some(("sms-open", id)) => { let id: u64 = id.parse()?; self.change(|s| { s.sms_open = None; s.sms_sent = None }); self.send(json!({ "t": "sms-open", "id": id }))? }
                Some((yes @ ("store-yes" | "store-no"), key)) => {
                    let e = self.wanted.lock().unwrap().take_if(|w| w.0 == key).ok_or("this question is too old")?.1;
                    let me = self.clone();
                    let said = move |me: &Self, state: &str, text: String| { let _ = me.send(json!({ "t": "store-said", "state": state, "text": text })); };
                    if yes == "store-no" { said(&me, "refused", String::new()); return Ok(()) }
                    said(&me, "working", String::new());
                    tokio::spawn(async move {
                        match crate::store::install(&e).await {
                            Ok(()) => { said(&me, "done", String::new()); notify(&["-t", "6000", &notes::safe(&format!("{} is installed", e.name), "").0]) }
                            Err(x) => { eprintln!("store: {}: {x}", e.id); said(&me, "failed", x.to_string()); notify(&["-u", "critical", "-t", "10000", &notes::safe(&format!("{} was not installed", e.name), "").0, &notes::safe("", &x.to_string()).1]) }
                        }
                    });
                }
                Some(("open", url)) => self.send(json!({ "t": "link", "url": web_link(url).ok_or("this is not a web link")? }))?,
                _ => return Err("unknown command".into()),
            },
        }
        Ok(())
    }

    pub fn reply(&self, id: &str, text: &str) -> Result<(), AnyError> {
        let text = text.trim();
        if !self.status.borrow().notes.iter().any(|n| n.id == id && n.reply) { return Err("this message can no longer be answered".into()) }
        if text.is_empty() || text.len() > 8000 { return Err("write a shorter answer".into()) }
        self.send(json!({ "t": "note-reply", "id": id, "text": text }))
    }
    fn show(&self, kind: &'static str) -> Result<(), AnyError> {
        let (ip, _) = self.peer.lock().unwrap().clone().ok_or("the phone is not connected")?;
        let Some(ip) = ip else { notify(&["-t", "8000", "Use the same Wi-Fi", "The phone screen does not work over Bluetooth"]); return Err("the phone screen needs Wi-Fi".into()) };
        let me = self.clone();
        self.change(|s| s.show = Some(Show { kind, open: false }));
        let task = tokio::spawn(async move {
            if let Err(e) = me.show_now(ip, kind).await {
                let e = e.to_string();
                eprintln!("{kind}: {e}");
                let (head, body) = match e.as_str() {
                    "off" => ("Turn on Wireless debugging", "On the phone: Developer options, Wireless debugging"),
                    "pair" => ("Pair this laptop for debugging", "On the phone: Wireless debugging, Pair device with pairing code"),
                    "scrcpy stopped" => ("The phone screen did not open", "The phone is fine, but the window closed at once on this laptop. Try again"),
                    _ => ("The phone screen did not open", "Check Wireless debugging on the phone and try again"),
                };
                notify(&["-u", "critical", "-t", "10000", head, body]);
            }
            me.change(|s| s.show = None);
            let _ = me.send(json!({ "t": "adb", "on": false }));
        });
        *self.showing.lock().unwrap() = Some(Stop(task.abort_handle()));
        Ok(())
    }
    async fn show_now(&self, ip: IpAddr, kind: &str) -> Result<(), AnyError> {
        let (tx, rx) = oneshot::channel();
        *self.adb.lock().unwrap() = Some(tx);
        self.send(json!({ "t": "adb", "on": true }))?;
        let a = timeout(Duration::from_secs(22), rx).await.map_err(|_| "port")??;
        if let Some(e) = a["error"].as_str() { return Err(e.into()) }
        let port = a["port"].as_u64().and_then(|p| u16::try_from(p).ok()).filter(|p| *p > 1023).ok_or("port")?;
        let at = crate::screen::connect(ip, port).await?;
        let name = self.status.borrow().phone.clone();
        let mut child = crate::screen::window(&at, &name, kind != "call")?;
        self.change(|s| if let Some(x) = &mut s.show { x.open = true });
        let began = Instant::now();
        let end = child.wait().await?;
        crate::screen::disconnect(&at).await;
        if !end.success() && began.elapsed() < Duration::from_secs(5) { return Err("scrcpy stopped".into()) }
        Ok(())
    }

    /// Runs the rules for one event.
    fn event(&self, what: &str) {
        let todo: Vec<String> = self.rules.lock().unwrap().iter().filter(|r| r.on && r.when == what).map(|r| r.act.clone()).collect();
        if todo.is_empty() { return }
        eprintln!("rule: {what} -> {}", todo.join(", "));
        let words = match what { "battery-low" => "The phone's battery is low", "battery-full" => "The phone is fully charged", "charging" => "The phone is charging", "away" => "The phone left", "near" => "The phone is back", "prayer" => "It is prayer time", _ => "A call on the phone" };
        for t in &todo { if t == "notify" { notify(&["-t", "10000", words, "From your rule in Perch"]) } }
        tokio::spawn(async move { for t in todo { match t.as_str() {
            "pause" => crate::remote::pause_all().await,
            "mute" => crate::remote::mute(true).await,
            "unmute" => crate::remote::mute(false).await,
            "lock" => crate::remote::lock().await,
            _ => {}
        } } });
    }
    fn send_rules(&self) { let _ = self.send(json!({ "t": "rules", "list": *self.rules.lock().unwrap() })); }

    fn ring_here(&self, on: bool) {
        *self.ring.lock().unwrap() = None;
        self.change(|s| s.ringing_here = on);
        let _ = self.send(json!({ "t": "ring-laptop", "on": on }));
        if !on { return }
        let me = self.clone();
        let exe = std::env::current_exe().unwrap_or_default().to_string_lossy().into_owned();
        notify(&["-u", "critical", "-t", "30000", "--transient", "Your phone is looking for this laptop", "Click to stop the sound", "--action", "Stop", &exe, "quiet"]);
        let task = tokio::spawn(async move { crate::remote::ring().await; me.change(|s| s.ringing_here = false); let _ = me.send(json!({ "t": "ring-laptop", "on": false })); });
        *self.ring.lock().unwrap() = Some(Stop(task.abort_handle()));
    }

    fn ask_remote(&self) {
        let me = std::env::current_exe().unwrap_or_default().to_string_lossy().into_owned();
        notify(&["-u", "critical", "-t", "60000", "--transient", "Let the phone control this laptop?", "It can move the mouse, type and use your plugins. You are asked only once", "--action", "Allow", &me, "remote-allow", "--action", "Refuse", &me, "remote-refuse"]);
    }

    fn remote_on(&self) {
        // The media page must work even when the mouse or keyboard does not.
        let mouse = crate::remote::pointer().inspect_err(|e| eprintln!("mouse: {e}")).ok();
        let (keys, mut next) = mpsc::channel::<Value>(200);
        let me = self.clone();
        // One queue, so letters never change places.
        let work = tokio::spawn(async move {
            let Ok(bus) = zbus::Connection::session().await else { return };
            let typist = crate::remote::Typist::new().map_err(|e| eprintln!("keyboard: {e}")).ok();
            let mut who = crate::remote::Players::default();
            let (mut last, mut tick) = (Value::Null, interval(Duration::from_secs(2)));
            loop {
                tokio::select! {
                    v = next.recv() => match v {
                        Some(v) if v["t"] == "media" => { crate::remote::media(&bus, &mut who, v["do"].as_str().unwrap_or("")).await; sleep(Duration::from_millis(150)).await; tick.reset_immediately() }
                        Some(v) if v["t"] == "ws" => crate::remote::workspace(v["next"] == true).await,
                        Some(v) => if let Some(t) = &typist && let Err(e) = t.keys(&v).await { eprintln!("remote: {e}") },
                        None => return,
                    },
                    _ = tick.tick() => { let n = crate::remote::now_playing(&bus, &mut who).await; if n != last && me.send(n.clone()).is_ok() { last = n } }
                }
            }
        });
        *self.remote.lock().unwrap() = Some(Remote { mouse, keys, _work: Stop(work.abort_handle()) });
    }

    pub fn sms(&self, id: u64, text: &str) -> Result<(), AnyError> {
        let text = text.trim();
        if text.is_empty() || text.chars().count() > 1000 { return Err("write a shorter message".into()) }
        self.change(|s| s.sms_sent = None);
        self.send(json!({ "t": "sms-send", "id": id, "text": text }))
    }
    fn close_toast(&self) {
        let Some(id) = self.toast.lock().unwrap().take() else { return };
        tokio::spawn(async move { let _ = tokio::process::Command::new("busctl").args(["--user", "call", "org.freedesktop.Notifications", "/org/freedesktop/Notifications", "org.freedesktop.Notifications", "CloseNotification", "u", &id]).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null()).status().await; });
    }
    fn call(&self, v: &Value) {
        let plain = |k: &str| -> String { v[k].as_str().unwrap_or("").chars().filter(|c| !c.is_control()).take(60).collect() };
        let state = match v["state"].as_str() { Some("ringing") => "ringing", Some("active") => "active", _ => "ended" };
        let before = self.status.borrow().call.clone();
        if state != "ringing" { self.close_toast() }
        if state == "ended" {
            self.change(|s| s.call = None);
            if self.for_call.swap(false, Relaxed) { let _ = self.command("screen-stop"); }
            // Always give the sound back, so the next call rings and talks on the phone.
            if before.is_some_and(|c| c.here) { tokio::spawn(async { let _ = crate::bt::call_sound(false).await; }); }
            return;
        }
        let c = Call { state: state.into(), name: plain("name"), number: plain("number"), app: plain("app"), can_answer: v["can_answer"] != false, can_end: v["can_end"] != false, video: v["video"] == true, incoming: v["in"] == true, here: before.as_ref().is_some_and(|c| c.here) };
        if before.as_ref().is_none_or(|b| b.state == "ringing") && (state == "ringing" && before.is_none() || state == "active" && before.is_none()) { self.event("call") }
        let who = [&c.name, &c.number].into_iter().find(|s| !s.is_empty()).cloned().unwrap_or("Unknown number".into());
        let new = before.as_ref().is_none_or(|b| b.state != "ringing" || b.name != c.name || b.number != c.number || b.can_answer != c.can_answer);
        // Until the user answers here, the ringing and the talking stay on the phone.
        if !c.here && before.is_none() { tokio::spawn(async { let _ = crate::bt::call_sound(false).await; }); }
        let more = match (c.app.is_empty(), c.can_answer) {
            (_, false) => format!("{}Answer on the phone", if c.app.is_empty() { String::new() } else { format!("{} call. ", c.app) }),
            (false, _) => format!("{} call", c.app),
            _ => if c.name.is_empty() { "Call from your phone".to_string() } else { c.number.clone() },
        };
        let (can_answer, can_end) = (c.can_answer, c.can_end);
        // A video call that was answered here: show the phone, so you see the other person.
        let picture = c.video && c.here && state == "active" && before.as_ref().is_some_and(|b| b.state == "ringing");
        self.change(|s| s.call = Some(c));
        if picture && self.status.borrow().show.is_none() { self.for_call.store(true, Relaxed); if let Err(e) = self.show("call") { eprintln!("video: {e}") } }
        if state != "ringing" || !new { return }
        self.close_toast();
        let (me, slot, link) = (std::env::current_exe().unwrap_or_default().to_string_lossy().into_owned(), self.toast.clone(), self.clone());
        tokio::spawn(async move {
            let (head, body) = notes::safe(&format!("{who} is calling"), &more);
            let mut args = vec!["--app-name", "Perch", "-g", "󰏲", "-u", "critical", "--sticky", "--transient", "-p", &head, &body];
            if can_answer { args.extend(["--action", "Answer on laptop", &me, "call-answer"]) }
            if can_end { args.extend(["--action", "Refuse", &me, "call-end"]) }
            let o = tokio::process::Command::new("omarchy-notification-send").args(args).output().await;
            if let Ok(o) = o && let Some(id) = String::from_utf8_lossy(&o.stdout).split_whitespace().last().filter(|s| s.bytes().all(|b| b.is_ascii_digit())) { *slot.lock().unwrap() = Some(id.into()) }
            if !link.status.borrow().call.as_ref().is_some_and(|c| c.state == "ringing") { link.close_toast() }
        });
    }

    /// One at a time, so slow plugins never pile up.
    fn refresh_cards(&self) {
        let me = self.clone();
        tokio::spawn(async move {
            let Ok(_one) = timeout(Duration::from_secs(20), me.drawing.lock()).await else { return };
            let c = plugins::cards().await;
            let _ = me.send(c);
        });
    }
    async fn give_sound(&self, hash: &str, file: PathBuf) -> Result<(), AnyError> {
        let (ip, fp) = self.peer.lock().unwrap().clone().ok_or("the phone is not connected")?;
        // Not worth a change of network: the phone asks again on Wi-Fi.
        let Some(ip) = ip else { return Ok(()) };
        let (mut w, _) = self.dial(ip, Some(fp)).await?;
        put(&mut w, json!({ "t": "sound", "hash": hash })).await?;
        let mut s = w.into_inner();
        transfer::send_all(&mut s, &[file], |_| {}).await?;
        timeout(Duration::from_secs(30), get(&mut Framed::new(s, LinesCodec::new_with_max_length(4096)))).await??;
        Ok(())
    }
    pub fn dismiss_all(&self) -> Result<(), AnyError> { self.send(json!({ "t": "note-clear" })) }

    /// At most five popups in ten seconds. The rest is still in the list.
    fn popup_allowed(&self) -> bool {
        let mut p = self.popups.lock().unwrap();
        p.retain(|t| t.elapsed() < Duration::from_secs(10));
        if p.len() >= 5 { return false }
        p.push(Instant::now());
        true
    }

    /// Something was copied on the laptop. Passwords never get here: see `clip-in` in main.rs.
    pub fn copied(&self, text: String) {
        let send = {
            let mut c = self.clip.lock().unwrap();
            if c.last == text { return }
            c.last = text.clone();
            c.wanted
        };
        self.change(|s| s.link = web_link(&text).is_some());
        if send && !text.trim().is_empty() && text.len() <= CLIP_MOST { let _ = self.send(json!({ "t": "clip", "text": text })); }
    }

    pub fn send_files(&self, paths: Vec<PathBuf>) -> Result<(), AnyError> {
        if self.busy() { return Err("another transfer is running".into()) }
        let id = crypto::secret()?;
        let (msg, items) = transfer::offer(&id, &paths)?;
        self.send(msg)?;
        *self.outgoing.lock().unwrap() = Some((id.clone(), paths));
        self.change(|s| s.transfer = Some(Moving { id, out: true, name: items[0].name.clone(), count: items.len(), size: transfer::total(&items), done: 0, state: "waiting" }));
        Ok(())
    }

    fn busy(&self) -> bool { let s = self.status.borrow(); s.ask.is_some() || s.transfer.as_ref().is_some_and(|t| matches!(t.state, "waiting" | "moving")) }
    fn ended(&self, id: &str, state: &'static str) {
        self.change(|s| if let Some(t) = &mut s.transfer && t.id == id { t.state = state });
    }

    fn stop_transfer(&self, tell: bool) {
        if let Some(j) = self.job.lock().unwrap().take() { j.abort() }
        *self.outgoing.lock().unwrap() = None;
        let active = self.status.borrow().transfer.clone().filter(|t| matches!(t.state, "waiting" | "moving"));
        if let Some(t) = active {
            if tell { let _ = self.send(json!({ "t": "cancel", "id": t.id })); }
            self.ended(&t.id, "stopped");
        } else if tell { self.change(|s| s.transfer = None) } // the same button also clears a finished one
        self.change(|s| s.ask = None);
    }

    fn answer(&self, id: &str, ok: bool) -> Result<(), AnyError> {
        let ask = self.status.borrow().ask.clone().filter(|a| a.id == id).ok_or("this file is no longer waiting")?;
        self.change(|s| s.ask = None);
        self.send(json!({ "t": "answer", "id": id, "ok": ok }))?;
        if ok {
            self.change(|s| s.transfer = Some(Moving { id: ask.id.clone(), out: false, name: ask.name.clone(), count: ask.count, size: ask.size, done: 0, state: "moving" }));
            self.start(ask.id, Work::Save(ask.items));
        }
        Ok(())
    }

    fn start(&self, id: String, work: Work) {
        let me = self.clone();
        let task = tokio::spawn(async move {
            let saving = matches!(work, Work::Save(_));
            match me.carry(&id, work).await {
                Ok(saved) => {
                    me.ended(&id, "done");
                    if saving && let Some(first) = saved.first() {
                        let name = first.file_name().unwrap_or_default().to_string_lossy().into_owned();
                        let more = if saved.len() > 1 { format!(" and {} more", saved.len() - 1) } else { String::new() };
                        notify(&["-t", "8000", "Saved in Downloads", &format!("{name}{more}"), "--action", "Show", "xdg-open", "--with", &first.parent().unwrap_or(first).to_string_lossy()]);
                    }
                }
                Err(e) => { eprintln!("transfer: {e}"); me.ended(&id, "failed"); let _ = me.send(json!({ "t": "cancel", "id": id })); }
            }
        });
        *self.job.lock().unwrap() = Some(task.abort_handle());
    }

    async fn carry(&self, id: &str, work: Work) -> Result<Vec<PathBuf>, AnyError> {
        let (mut w, _direct) = self.data_road().await?;
        put(&mut w, json!({ "t": "data", "id": id })).await?;
        let mut s = w.into_inner(); // nothing was read yet, so no bytes are lost
        let (mut done, mut shown) = (0u64, Instant::now());
        let mut moved = |n: u64| {
            done += n;
            if shown.elapsed() > Duration::from_millis(200) { shown = Instant::now(); self.change(|s| if let Some(t) = &mut s.transfer { t.done = done }) }
        };
        let saved = match &work {
            Work::Send(paths) => { transfer::send_all(&mut s, paths, &mut moved).await?; vec![] }
            Work::Save(items) => transfer::save_all(&mut s, items, &downloads().await, &mut moved).await?,
        };
        let mut w = Framed::new(s, LinesCodec::new_with_max_length(4096));
        // The receiver says it saved everything, so "done" is never only a guess.
        if saved.is_empty() {
            if timeout(Duration::from_secs(30), get(&mut w)).await??["ok"] != true { return Err("the phone could not save it".into()) }
        } else { put(&mut w, json!({ "t": "saved", "ok": true })).await?; let _ = SinkExt::<String>::close(&mut w).await; }
        self.change(|s| if let Some(t) = &mut s.transfer { t.done = done });
        Ok(saved)
    }

    /// Everything the phone may send besides its status.
    fn message(&self, v: &Value) {
        match v["t"].as_str() {
            Some("offer") => {
                let Some(ask) = transfer::read_offer(v) else { let _ = self.send(json!({ "t": "answer", "id": v["id"], "ok": false })); return };
                if self.busy() { let _ = self.send(json!({ "t": "answer", "id": ask.id, "ok": false, "busy": true })); return }
                let what = if ask.count == 1 { format!("Save {}?", ask.name) } else { format!("Save {} files?", ask.count) };
                let from = format!("From {}{}", self.status.borrow().phone, ask.size.map(|n| format!(", {}", nice_size(n))).unwrap_or_default());
                let me = std::env::current_exe().unwrap_or_default().to_string_lossy().into_owned();
                let id = ask.id.clone();
                self.change(|s| { s.ask = Some(ask); s.transfer = None });
                notify(&["-u", "critical", "-t", "120000", "--transient", &what, &from, "--action", "Save in Downloads", &me, "accept", "--action", "Refuse", &me, "refuse", "--with", &id]);
                let link = self.clone();
                tokio::spawn(async move { sleep(Duration::from_secs(120)).await; let _ = link.answer(&id, false); });
            }
            Some("answer") => {
                let Some((id, paths)) = self.outgoing.lock().unwrap().take_if(|o| v["id"] == o.0.as_str()) else { return };
                if v["ok"] == true {
                    self.change(|s| if let Some(t) = &mut s.transfer { t.state = "moving" });
                    self.start(id, Work::Send(paths));
                } else { self.ended(&id, "refused") }
            }
            Some("cancel") => {
                let s = self.status.borrow().clone();
                if s.ask.is_some_and(|a| v["id"] == a.id.as_str()) || s.transfer.is_some_and(|t| v["id"] == t.id.as_str()) { self.stop_transfer(false) }
            }
            Some("clip") => {
                let Some(text) = v["text"].as_str().filter(|t| !t.is_empty() && t.len() <= CLIP_MOST) else { return };
                self.clip.lock().unwrap().last = text.into();
                self.change(|s| s.link = web_link(text).is_some());
                let text = text.to_string();
                tokio::spawn(async move { if let Err(e) = set_clipboard(&text).await { eprintln!("clipboard: {e}") } });
                notify(&["-t", "2500", "--transient", "Copied from the phone", "Ready to paste"]);
            }
            Some("note") => {
                let Some(n) = notes::read(v) else { return };
                let mut new = false;
                self.change(|s| new = notes::add(&mut s.notes, n.clone()));
                if !new || !self.popup_allowed() { return }
                let (head, body) = notes::words(&n);
                let me = std::env::current_exe().unwrap_or_default().to_string_lossy().into_owned();
                let mut args = vec!["--transient", &head, &body];
                if n.reply { args.extend(["--action", "Reply", "omarchy-shell", "perch", "reply"]) }
                args.extend(["--action", "Dismiss", &me, "dismiss", "--with", &n.id]);
                notify(&args);
            }
            // Everything the phone shows right now. No popups: these are not new.
            Some("notes") => { let l: Vec<Note> = v["list"].as_array().into_iter().flatten().take(notes::MOST).filter_map(notes::read).collect(); self.change(|s| s.notes = l) }
            Some("note-gone") => self.change(|s| s.notes.retain(|n| v["id"] != n.id.as_str())),
            Some("note-failed") => notify(&["-u", "critical", "-t", "8000", "Your answer was not sent", "Answer it on the phone"]),
            Some("cards-open") => { self.looking.store(v["on"] == true, Relaxed); if v["on"] == true { self.refresh_cards() } }
            Some("card-do") => {
                let get = |k: &str| v[k].as_str().unwrap_or("").to_string();
                let (me, id, action, value) = (self.clone(), get("id"), get("action"), get("value"));
                tokio::spawn(async move {
                    match plugins::act(&id, &action, &value).await {
                        Ok(Some(page)) => { let _ = me.send(page); }
                        Ok(None) => {}
                        Err(e) => { eprintln!("plugin {id}: {e}"); let _ = me.send(json!({ "t": "card-failed", "id": id, "text": e.to_string() })); }
                    }
                    me.refresh_cards();
                });
            }
            Some("sound") => {
                let Some(hash) = v["hash"].as_str().map(String::from) else { return };
                let Some(file) = plugins::sound_file(&hash) else { return };
                let me = self.clone();
                tokio::spawn(async move { if let Err(e) = me.give_sound(&hash, file).await { eprintln!("sound: {e}") } });
            }
            Some("can") => self.change(|s| s.calls = v["calls"] == true),
            Some("call-failed") => {
                self.change(|s| if let Some(c) = &mut s.call { c.here = false; c.can_answer = false });
                tokio::spawn(async { let _ = crate::bt::call_sound(false).await; });
                notify(&["-u", "critical", "-t", "8000", "Answer on the phone", "This call could not be answered from the laptop"]);
            }
            Some("call") => self.call(v),
            Some("sms-list") => self.change(|s| s.sms = Some(notes::cut(&v["list"], 30))),
            Some("sms-thread") => self.change(|s| s.sms_open = Some(json!({ "id": v["id"].as_u64(), "name": notes::cut(&v["name"], 1), "reply": v["reply"] == true, "list": notes::cut(&v["list"], 40) }))),
            Some("sms-sent") => self.change(|s| s.sms_sent = Some(v["ok"] == true)),
            Some("m" | "s" | "b") => if let Some(r) = &*self.remote.lock().unwrap() && let Some(mouse) = &r.mouse { for m in crate::remote::read_move(v) { let _ = mouse.send(m); } },
            Some("key" | "type" | "media" | "ws") => if let Some(r) = &*self.remote.lock().unwrap() { let _ = r.keys.try_send(v.clone()); },
            Some("rules") => {
                let new = crate::rules::read(&v["list"]);
                match serde_json::to_vec(&new).map_err(AnyError::from).and_then(|b| Ok(crate::crypto::write_private(&self.dir.join("rules.json"), &b)?)) { Ok(()) => *self.rules.lock().unwrap() = new, Err(e) => eprintln!("rules: {e}") }
                self.send_rules();
            }
            Some("prayer") => self.event("prayer"),
            Some("exts" | "ext-set" | "ext-run" | "ext-on") => {
                if !self.phone.lock().unwrap().as_ref().is_some_and(|p| p.remote) {
                    self.ask_remote();
                    let _ = self.send(json!({ "t": "exts", "allowed": false, "list": [] }));
                    return;
                }
                let (me, v) = (self.clone(), v.clone());
                tokio::spawn(async move {
                    let _one = me.drawing.lock().await;
                    let get = |k: &str| v[k].as_str().unwrap_or("");
                    let r = match get("t") {
                        "ext-set" => crate::control::set(get("id"), get("key"), &v["value"]).await,
                        "ext-run" => crate::control::press(get("id"), get("target"), get("name"), v["arg"].as_str()).await,
                        "ext-on" => crate::control::turn(get("id"), v["on"] == true).await,
                        _ => Ok(String::new()),
                    };
                    if v["t"] != "exts" { let _ = me.send(json!({ "t": "ext-said", "id": v["id"], "ok": r.is_ok(), "text": r.unwrap_or_else(|e| e.to_string()) })); }
                    if v["t"] != "ext-run" { let l = crate::control::list().await; let _ = me.send(l); }
                });
            }
            Some("store") => { let (me, q) = (self.clone(), v["q"].as_str().unwrap_or("").chars().take(100).collect::<String>()); tokio::spawn(async move { let p = me.store.page(&q).await; let _ = me.send(p); }); }
            Some("store-add") => {
                let (me, id) = (self.clone(), v["id"].as_str().unwrap_or("").to_string());
                tokio::spawn(async move {
                    let e = match me.store.find(&id).await { Ok(e) => e, Err(x) => { let _ = me.send(json!({ "t": "store-said", "state": "failed", "text": x.to_string() })); return } };
                    let Ok(key) = crypto::secret() else { return };
                    let exe = std::env::current_exe().unwrap_or_default().to_string_lossy().into_owned();
                    let (head, _) = notes::safe(&format!("Install {}?", e.name), "");
                    let (_, body) = notes::safe("", &format!("By {}. {} It runs with full access to your account.", e.author, if e.verified { "Checked by the Omarchy store." } else { "NOT checked by the store." }));
                    *me.wanted.lock().unwrap() = Some((key.clone(), e));
                    let _ = me.send(json!({ "t": "store-said", "state": "asking", "text": "" }));
                    notify(&["-u", "critical", "-t", "120000", "--transient", &head, &body, "--action", "Install", &exe, "store-yes", "--action", "Refuse", &exe, "store-no", "--with", &key]);
                    sleep(Duration::from_secs(120)).await;
                    if me.wanted.lock().unwrap().take_if(|w| w.0 == key).is_some() { let _ = me.send(json!({ "t": "store-said", "state": "refused", "text": "" })); }
                });
            }
            Some("remote") => {
                *self.remote.lock().unwrap() = None;
                if v["on"] != true { return }
                let allowed = self.phone.lock().unwrap().as_ref().is_some_and(|p| p.remote);
                if allowed { self.remote_on() } else { self.ask_remote() }
                let _ = self.send(json!({ "t": "remote", "allowed": allowed }));
            }
            Some("ring-laptop") => self.ring_here(v["on"] == true),
            Some("lock") => { tokio::spawn(crate::remote::lock()); }
            Some("adb") => if let Some(tx) = self.adb.lock().unwrap().take() { let _ = tx.send(v.clone()); },
            Some("direct") => if let Some(tx) = self.group.lock().unwrap().take() { let _ = tx.send(v.clone()); },
            Some("want") => self.clip.lock().unwrap().wanted = v["clip"] == true,
            Some("link") => match v["url"].as_str().and_then(web_link) {
                // Its own unit: the browser must not close when this service restarts.
                Some(url) => { if let Err(e) = std::process::Command::new("systemd-run").args(["--user", "--collect", "--quiet", "--", "xdg-open", &url]).spawn() { eprintln!("link: {e}") } }
                None => eprintln!("link: not a web link"),
            },
            _ => {}
        }
    }

    pub async fn run(self) -> Result<(), AnyError> {
        let mut wait = 2;
        loop {
            let pairing = self.status.borrow().pairing.clone();
            let phone = self.phone.lock().unwrap().clone();
            if let Some(p) = pairing {
                if Instant::now() >= p.end { self.change(|s| s.pairing = None); continue }
                tokio::select! { _ = self.pair_round(&p) => {} _ = self.wake.notified() => {} }
                wait = 2;
            } else if let Some(p) = phone {
                let work = async {
                    let road = match self.find(&p).await { Some((w, ip)) => Some((w, Some(ip))), None => self.by_bluetooth(&p).await.map(|w| (w, None)) };
                    match road {
                        Some((wire, ip)) => { eprintln!("connected by {}", if ip.is_some() { "Wi-Fi" } else { "Bluetooth" }); let r = self.session(wire, p.clone(), ip).await; eprintln!("disconnected: {}", r.err().map(|e| e.to_string()).unwrap_or_default()); true }
                        None => false,
                    }
                };
                let worked = tokio::select! { r = work => r, _ = self.wake.notified() => true };
                *self.out.lock().unwrap() = None;
                *self.peer.lock().unwrap() = None;
                *self.remote.lock().unwrap() = None;
                self.stop_transfer(false);
                self.change(|s| { s.connected = false; s.battery = None; s.charging = false; s.ringing = false; s.notes.clear(); s.calls = false; s.call = None; s.sms = None; s.sms_open = None });
                self.close_toast();
                if worked && self.phone.lock().unwrap().is_some() {
                    let me = self.clone();
                    // Wi-Fi and Bluetooth both get a chance first.
                    let t = tokio::spawn(async move { sleep(Duration::from_secs(90)).await; me.gone.store(true, Relaxed); me.event("away"); *me.away.lock().unwrap() = None; });
                    *self.away.lock().unwrap() = Some(Stop(t.abort_handle()));
                }
                wait = if worked { 2 } else { (wait * 2).min(30) };
                tokio::select! { _ = sleep(Duration::from_secs(wait)) => {} _ = self.wake.notified() => {} }
            } else { self.wake.notified().await }
        }
    }

    async fn dial(&self, ip: IpAddr, pinned: Option<String>) -> Result<(Wire, String), AnyError> {
        let tcp = timeout(Duration::from_secs(2), TcpStream::connect(SocketAddr::new(ip, PORT))).await??;
        tcp.set_nodelay(true)?;
        self.secure(Box::new(tcp), pinned).await
    }

    async fn secure(&self, road: Box<dyn Road>, pinned: Option<String>) -> Result<(Wire, String), AnyError> {
        let tls = TlsConnector::from(self.me.tls(pinned)?).connect("perch".try_into()?, road);
        let tls = timeout(Duration::from_secs(12), tls).await??;
        let cert = tls.get_ref().1.peer_certificates().and_then(|c| c.first()).ok_or("the phone sent no certificate")?;
        let fp = crypto::fingerprint(cert);
        Ok((Framed::new(tls, LinesCodec::new_with_max_length(1024 * 1024)), fp))
    }

    async fn by_bluetooth(&self, p: &Phone) -> Option<Wire> {
        let roads = match self.bluetooth.connect().await { Ok(r) => r, Err(e) => { eprintln!("bluetooth: {e}"); return None } };
        for r in roads { if let Ok((w, _)) = self.secure(Box::new(r), Some(p.fingerprint.clone())).await { return Some(w) } }
        None
    }

    /// A second connection for big data. Over Bluetooth the phone first opens its own Wi-Fi for it.
    /// Keep the guard until the data is through: dropping it brings the old network back.
    async fn data_road(&self) -> Result<(Wire, Option<Direct>), AnyError> {
        let (ip, fp) = self.peer.lock().unwrap().clone().ok_or("the phone is not connected")?;
        if let Some(ip) = ip { return Ok((self.dial(ip, Some(fp)).await?.0, None)) }
        let (tx, rx) = oneshot::channel();
        *self.group.lock().unwrap() = Some(tx);
        self.send(json!({ "t": "direct", "on": true }))?;
        let mut guard = Direct { link: self.clone(), _net: None };
        let g = timeout(Duration::from_secs(25), rx).await.map_err(|_| "the phone did not open its Wi-Fi")??;
        let (Some(ssid), Some(pass)) = (g["ssid"].as_str(), g["pass"].as_str()) else {
            if g["error"] == "wifi" { notify(&["-t", "8000", "Turn on Wi-Fi on the phone", "Files need it, also without a network"]) }
            return Err(format!("the phone could not open its Wi-Fi: {}", g["error"]).into());
        };
        guard._net = Some(crate::direct::join(ssid, pass).await?);
        let mut last = "no answer".into();
        for _ in 0..5 {
            match self.dial(crate::direct::PHONE, Some(fp.clone())).await { Ok((w, _)) => return Ok((w, Some(guard))), Err(e) => last = e }
            sleep(Duration::from_millis(700)).await;
        }
        Err(last)
    }

    /// Last address first, then what the phone announces, then its last network.
    async fn find(&self, p: &Phone) -> Option<(Wire, IpAddr)> {
        if std::env::var_os("PERCH_NO_WIFI").is_some() { return None } // only for tests of the Bluetooth road
        let mut tried = vec![];
        if let Some(ip) = p.address { tried.push(ip); if let Ok((w, _)) = self.dial(ip, Some(p.fingerprint.clone())).await { return Some((w, ip)) } }
        let mut more = announced().await;
        // Only look around on the network where the phone was last seen, never on a strange Wi-Fi.
        if let Some(IpAddr::V4(last)) = p.address { more.extend(open_hosts(Some(last)).await) }
        for ip in more {
            if tried.contains(&ip) { continue }
            tried.push(ip);
            if let Ok((w, _)) = self.dial(ip, Some(p.fingerprint.clone())).await { return Some((w, ip)) }
        }
        None
    }

    async fn pair_round(&self, p: &Pairing) {
        let mut hosts = announced().await;
        hosts.extend(open_hosts(None).await);
        hosts.sort(); hosts.dedup();
        for ip in hosts {
            match self.pair_with(ip, p).await {
                Ok(()) => return,
                Err(e) => { eprintln!("pairing: {e}"); self.change(|s| if let Some(x) = &mut s.pairing { x.number = None }) }
            }
        }
        sleep(Duration::from_secs(1)).await;
    }

    async fn pair_with(&self, ip: IpAddr, p: &Pairing) -> Result<(), AnyError> {
        let (mut w, fp) = self.dial(ip, None).await?;
        let mine = self.me.fingerprint();
        put(&mut w, json!({ "t": "pair", "name": laptop_name() })).await?;
        let hello = timeout(Duration::from_secs(6), get(&mut w)).await??;
        if !crypto::proof_ok(&p.secret, &fp, &mine, hello["proof"].as_str().unwrap_or("")) { return Err("a device answered without the right code".into()) }
        let name = clean(hello["name"].as_str().unwrap_or("Phone"));
        self.change(|s| if let Some(x) = &mut s.pairing { x.number = Some(crypto::number(&p.secret, &fp, &mine)) });
        let left = p.end.saturating_duration_since(Instant::now());
        let answer = timeout(left, get(&mut w)).await??;
        if answer["t"] != "paired" { return Err("the phone said no".into()) }
        self.save(Some(Phone { name: name.clone(), fingerprint: fp, address: Some(ip), remote: false }))?;
        put(&mut w, json!({ "t": "paired" })).await?;
        self.change(|s| *s = Status { paired: true, phone: name, ..Default::default() });
        let _ = SinkExt::<String>::close(&mut w).await;
        Ok(())
    }

    async fn session(&self, mut w: Wire, mut p: Phone, ip: Option<IpAddr>) -> Result<(), AnyError> {
        let (tx, mut rx) = mpsc::channel(32);
        *self.out.lock().unwrap() = Some(tx);
        *self.peer.lock().unwrap() = Some((ip, p.fingerprint.clone()));
        let via = if ip.is_some() { "wifi" } else { "bluetooth" };
        put(&mut w, json!({ "t": "hello", "name": laptop_name(), "via": via })).await?;
        // On Bluetooth, look now and then if the phone is back on the same Wi-Fi.
        let (found_tx, mut found) = mpsc::channel::<()>(1);
        let look = ip.is_none().then(|| {
            let (me, p) = (self.clone(), p.clone());
            Stop(tokio::spawn(async move { loop {
                sleep(Duration::from_secs(20)).await;
                if me.group.lock().unwrap().is_none() && !me.busy() && me.find(&p).await.is_some() { let _ = found_tx.send(()).await; return }
            } }).abort_handle())
        });
        let _look = look;
        let (mut theme_now, mut battery_now) = (Value::Null, Value::Null);
        // fastfetch for the home page: now, and then every ten minutes if it changed.
        let me = self.clone();
        let _fetch = Stop(tokio::spawn(async move { let mut last = vec![]; loop { if let Some(v) = crate::fetch::read().await { let m = crate::fetch::mark(&v); if m != last && me.send(v).is_ok() { last = m } } sleep(Duration::from_secs(600)).await } }).abort_handle());
        let (mut plugins_now, mut plugins_at) = (vec![], Instant::now());
        self.looking.store(false, Relaxed);
        let mut tick = interval(Duration::from_secs(2));
        tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
        let (mut heard, mut pinged) = (Instant::now(), Instant::now());
        loop {
            tokio::select! {
                line = w.next() => {
                    let v = decode(line)?;
                    heard = Instant::now();
                    match v["t"].as_str() {
                        Some("status") => {
                            if let Some(n) = v["name"].as_str() { p.name = clean(n) }
                            if ip.is_some() && p.address != ip { p.address = ip; self.save(Some(p.clone()))? }
                            if let Some(b) = v["battery"].as_u64() { let e = self.battery.lock().unwrap().events(b, v["charging"] == true); for e in e { self.event(e) } }
                            if !self.status.borrow().connected {
                                self.send_rules();
                                // "Back" only after the phone was really gone, not after a short change of Wi-Fi.
                                if self.away.lock().unwrap().take().is_none() && self.gone.swap(false, Relaxed) { self.event("near") }
                            }
                            self.change(|s| {
                                s.connected = true; s.via = via; s.phone = p.name.clone();
                                s.battery = v["battery"].as_u64().filter(|b| *b <= 100).map(|b| b as u8);
                                s.charging = v["charging"] == true;
                            });
                        }
                        Some("ring") => self.change(|s| s.ringing = v["on"] == true),
                        Some("unpair") => { self.save(None)?; self.change(|s| *s = Status::default()); return Err("the phone removed this laptop".into()) }
                        _ => self.message(&v),
                    }
                }
                Some(v) = rx.recv() => put(&mut w, v).await?,
                Some(()) = found.recv() => return Err("changing to Wi-Fi".into()),
                _ = tick.tick() => {
                    if let Some(t) = theme::current() && t != theme_now { put(&mut w, t.clone()).await?; theme_now = t }
                    let b = laptop_battery();
                    if b != battery_now { put(&mut w, b.clone()).await?; battery_now = b }
                    let s = plugins::stamp();
                    // Often only while the Plugins page is open on the phone, because some plugins ask the internet.
                    let every = if self.looking.load(Relaxed) { 10 } else { 3600 };
                    if s != plugins_now || plugins_at.elapsed() > Duration::from_secs(every) {
                        (plugins_now, plugins_at) = (s, Instant::now());
                        self.refresh_cards();
                    }
                    if pinged.elapsed() >= PING { put(&mut w, json!({ "t": "ping" })).await?; pinged = Instant::now() }
                    if let Some(IpAddr::V4(a)) = ip && !same_network(a) { return Err("the laptop left this Wi-Fi".into()) }
                    if heard.elapsed() > PING * 2 { return Err("the phone stopped answering".into()) }
                }
            }
        }
    }
}

/// The phone's own Wi-Fi is open. Dropping this closes it and brings the laptop's old network back.
struct Direct { link: Link, _net: Option<crate::direct::Joined> }
impl Drop for Direct {
    fn drop(&mut self) { *self.link.group.lock().unwrap() = None; let _ = self.link.send(json!({ "t": "direct", "on": false })); }
}
/// Dropping this lets go of the mouse buttons and stops the keyboard queue.
struct Remote { mouse: Option<std::sync::mpsc::Sender<crate::remote::Move>>, keys: mpsc::Sender<Value>, _work: Stop }
struct Stop(tokio::task::AbortHandle);
impl Drop for Stop { fn drop(&mut self) { self.0.abort() } }

enum Work { Send(Vec<PathBuf>), Save(Vec<transfer::Item>) }

/// Only normal web addresses, so a message can never start another program or open a local file.
pub fn web_link(text: &str) -> Option<String> {
    let t = text.trim();
    let rest = t.get(..8).filter(|p| p.eq_ignore_ascii_case("https://")).map(|_| &t[8..]).or_else(|| t.get(..7).filter(|p| p.eq_ignore_ascii_case("http://")).map(|_| &t[7..]))?;
    let host = rest.split(['/', '?', '#']).next().unwrap_or("");
    (t.len() <= 4096 && !host.is_empty() && !t.chars().any(|c| c.is_whitespace() || c.is_control() || "\"'<>\\`".contains(c))).then(|| t.into())
}
fn nice_size(n: u64) -> String {
    match n { 0..1000 => format!("{n} bytes"), 1000..1_000_000 => format!("{} KB", n / 1000), 1_000_000..1_000_000_000 => format!("{:.1} MB", n as f64 / 1e6), _ => format!("{:.1} GB", n as f64 / 1e9) }
}
fn notify(args: &[&str]) {
    if let Ok(mut c) = tokio::process::Command::new("omarchy-notification-send").args(["--app-name", "Perch", "-g", "󰄜"]).args(args).stdout(std::process::Stdio::null()).spawn() {
        tokio::spawn(async move { let _ = c.wait().await; });
    }
}
async fn downloads() -> PathBuf {
    let home = PathBuf::from(std::env::var_os("HOME").unwrap_or_default());
    let out = tokio::process::Command::new("xdg-user-dir").arg("DOWNLOAD").output().await;
    match out.map(|o| PathBuf::from(String::from_utf8_lossy(&o.stdout).trim())) { Ok(p) if p.is_absolute() && p != home => p, _ => home.join("Downloads") }
}
async fn set_clipboard(text: &str) -> Result<(), AnyError> {
    let mut c = tokio::process::Command::new("wl-copy").args(["--type", "text/plain;charset=utf-8"]).stdin(std::process::Stdio::piped()).spawn()?;
    let mut i = c.stdin.take().ok_or("no input")?;
    tokio::io::AsyncWriteExt::write_all(&mut i, text.as_bytes()).await?;
    drop(i);
    if !c.wait().await?.success() { return Err("wl-copy could not reach the desktop".into()) }
    Ok(())
}
/// Runs `wl-paste --watch` for as long as the service lives.
pub async fn watch_clipboard() {
    let Ok(me) = std::env::current_exe() else { return };
    loop {
        let run = tokio::process::Command::new("wl-paste").args(["--type", "text", "--watch"]).arg(&me).arg("clip-in").stderr(std::process::Stdio::null()).kill_on_drop(true).status();
        let _ = run.await;
        sleep(Duration::from_secs(10)).await;
    }
}

async fn put(w: &mut Wire, v: Value) -> Result<(), AnyError> { Ok(timeout(Duration::from_secs(10), w.send(v.to_string())).await??) }
async fn get(w: &mut Wire) -> Result<Value, AnyError> { decode(w.next().await) }
fn decode(line: Option<Result<String, tokio_util::codec::LinesCodecError>>) -> Result<Value, AnyError> { Ok(serde_json::from_str(&line.ok_or("closed")??)?) }

/// Names come from the other device: keep them short and plain.
fn clean(s: &str) -> String {
    let s: String = s.chars().filter(|c| !c.is_control() && !"<>&".contains(*c)).take(40).collect();
    if s.trim().is_empty() { "Phone".into() } else { s.trim().into() }
}
fn laptop_name() -> String { clean(&std::fs::read_to_string("/etc/hostname").unwrap_or_else(|_| "Laptop".into())) }

fn laptop_battery() -> Value {
    let read = |b: &std::path::Path, f: &str| std::fs::read_to_string(b.join(f)).map(|s| s.trim().to_string()).unwrap_or_default();
    let found = std::fs::read_dir("/sys/class/power_supply").into_iter().flatten().flatten().map(|e| e.path())
        .find(|p| read(p, "type") == "Battery" && read(p, "scope") != "Device");
    match found {
        Some(b) => json!({ "t": "laptop", "battery": read(&b, "capacity").parse::<u8>().ok(), "charging": read(&b, "status") == "Charging" }),
        None => json!({ "t": "laptop", "battery": null, "charging": false }),
    }
}

/// Phones announce themselves on the local network. Some routers drop this, so it is only one of the ways.
async fn announced() -> Vec<IpAddr> {
    let run = tokio::process::Command::new("avahi-browse").args(["-rpt", "_perch._tcp"]).stderr(std::process::Stdio::null()).kill_on_drop(true).output();
    let Ok(Ok(o)) = timeout(Duration::from_secs(3), run).await else { return vec![] };
    let mut found: Vec<IpAddr> = String::from_utf8_lossy(&o.stdout).lines().filter(|l| l.starts_with('='))
        .filter_map(|l| l.split(';').nth(7)?.parse::<Ipv4Addr>().ok()).filter(|ip| ip.is_private()).map(IpAddr::V4).collect();
    found.sort(); found.dedup(); found.truncate(16);
    found
}

/// Addresses next to ours, at most one /24 per network card.
fn neighbours(ip: Ipv4Addr, mask: Ipv4Addr) -> Vec<Ipv4Addr> {
    let m = u32::from(mask) | 0xffff_ff00;
    let net = u32::from(ip) & m;
    (net + 1..net | !m).filter(|a| *a != u32::from(ip)).map(Ipv4Addr::from).collect()
}

fn same_network(phone: Ipv4Addr) -> bool {
    if_addrs::get_if_addrs().unwrap_or_default().iter().any(|i| matches!(&i.addr, if_addrs::IfAddr::V4(a) if u32::from(a.ip) & u32::from(a.netmask) == u32::from(phone) & u32::from(a.netmask)))
}

async fn open_hosts(near: Option<Ipv4Addr>) -> Vec<IpAddr> {
    let mut all = vec![];
    for i in if_addrs::get_if_addrs().unwrap_or_default() {
        if i.name.starts_with("docker") || i.name.starts_with("br-") || i.name.starts_with("veth") { continue }
        if let if_addrs::IfAddr::V4(a) = i.addr && a.ip.is_private() && u32::from(a.netmask).count_ones() <= 30 {
            let n = neighbours(a.ip, a.netmask);
            if near.is_none_or(|l| n.contains(&l)) { all.extend(n) }
        }
    }
    let mut tries: FuturesUnordered<_> = all.into_iter().map(|ip| async move {
        timeout(Duration::from_millis(900), TcpStream::connect((ip, PORT))).await.is_ok_and(|r| r.is_ok()).then_some(IpAddr::V4(ip))
    }).collect();
    let mut open = vec![];
    while let Some(r) = tries.next().await { open.extend(r) }
    open
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn neighbours_stay_in_the_network() {
        let n = neighbours(Ipv4Addr::new(192, 168, 1, 77), Ipv4Addr::new(255, 255, 255, 0));
        assert_eq!((n.len(), n[0], *n.last().unwrap()), (253, Ipv4Addr::new(192, 168, 1, 1), Ipv4Addr::new(192, 168, 1, 254)));
        assert_eq!(neighbours(Ipv4Addr::new(10, 1, 2, 3), Ipv4Addr::new(255, 0, 0, 0)).len(), 253);
        assert_eq!(neighbours(Ipv4Addr::new(10, 0, 0, 2), Ipv4Addr::new(255, 255, 255, 252)), [Ipv4Addr::new(10, 0, 0, 1)]);
    }
    #[test]
    fn only_web_links_open() {
        for ok in ["https://omarchy.org/a?b=c#d", " http://192.168.1.1 ", "HTTPS://X.org"] { assert!(web_link(ok).is_some(), "{ok}") }
        for bad in ["file:///etc/passwd", "javascript:alert(1)", "https://", "https:///x", "http://a b", "--help", "https://a\"b", "صصصصصصصص", "", "intent://x"] { assert!(web_link(bad).is_none(), "{bad}") }
    }
    #[test]
    fn names_are_plain() {
        assert_eq!(clean("<img src=x>\nMy phone"), "img src=xMy phone");
        assert_eq!(clean("\u{7}  "), "Phone");
        assert_eq!(clean(&"a".repeat(90)).len(), 40);
    }
}
