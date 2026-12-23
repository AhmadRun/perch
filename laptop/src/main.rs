mod bt;
mod control;
mod crypto;
mod direct;
mod fetch;
mod keyboard;
mod link;
mod notes;
mod plugins;
mod remote;
mod rules;
mod screen;
mod store;
mod theme;
mod transfer;

use serde_json::{Value, json};
use std::path::PathBuf;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{UnixListener, UnixStream};

const HELP: &str = "Use: perch <command>
  daemon     run the service (started by systemd)
  status     show the current state as JSON
  watch      show the state as JSON each time it changes
  pair       show a QR code and pair a phone
  cancel     stop pairing
  ring       make the phone ring
  ring-stop  stop the ringing
  unpair     forget the phone
  send       send files: perch send [file...], or choose them in a window
  stop       stop the running transfer
  open       open a web link on the phone: perch open <link>
  phone-link open the copied web link on the phone";

fn socket() -> Result<PathBuf, crypto::AnyError> {
    Ok(PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR").ok_or("XDG_RUNTIME_DIR is not set")?).join("perch.sock"))
}

#[tokio::main(flavor = "current_thread")]
async fn main() {
    let cmd = std::env::args().nth(1).unwrap_or_default();
    let result = match cmd.as_str() {
        "daemon" => daemon().await,
        "status" | "watch" | "pair" | "cancel" | "ring" | "ring-stop" | "unpair" | "stop" | "phone-link" | "call-answer" | "call-end" | "call-to-phone" | "sms-list" | "screen" | "screen-stop" | "remote-allow" | "remote-refuse" | "quiet" | "hotspot" | "sms-close" => client(&cmd).await,
        "accept" | "refuse" | "open" | "dismiss" | "sms-open" | "store-yes" | "store-no" => client(&format!("{cmd} {}", std::env::args().nth(2).unwrap_or_default().replace(['\n', '\r'], ""))).await,
        "send" => send().await,
        "store" => { let q = std::env::args().skip(2).collect::<Vec<_>>().join(" "); println!("{}", store::Store::default().page(&q).await); Ok(()) }
        "exts" => { println!("{}", control::list().await); Ok(()) } // what the phone can control
        "cards" => { println!("{}", plugins::cards().await); Ok(()) } // to look at what plugins make
        "request" => { // one JSON line on stdin, so private text never shows in the process list
            let mut line = String::new();
            match BufReader::new(tokio::io::stdin().take(100_000)).read_line(&mut line).await { Ok(_) => client(line.trim()).await, Err(e) => Err(e.into()) }
        }
        "type" => { // types what comes on stdin, to test the virtual keyboard
            let mut text = String::new();
            let _ = tokio::io::stdin().take(4000).read_to_string(&mut text).await;
            match remote::Typist::new() { Ok(t) => t.keys(&json!({ "t": "type", "text": text })).await, Err(e) => Err(e) }
        }
        "clip-in" => clip_in().await,
        _ => { println!("{HELP}"); return }
    };
    if let Err(e) = result { eprintln!("perch: {e}"); std::process::exit(1) }
}

async fn daemon() -> Result<(), crypto::AnyError> {
    let path = socket()?;
    if UnixStream::connect(&path).await.is_ok() { return Err("the service is already running".into()) }
    let _ = std::fs::remove_file(&path); // our own old socket, nobody answers on it
    let listener = UnixListener::bind(&path)?;
    std::fs::set_permissions(&path, std::os::unix::fs::PermissionsExt::from_mode(0o600))?;
    direct::clean().await;
    let link = link::Link::open()?;
    let runner = link.clone();
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    tokio::select! {
        r = runner.run() => r,
        r = serve(listener, link) => r,
        _ = link::watch_clipboard() => Ok(()),
        _ = term.recv() => { let _ = std::fs::remove_file(&path); Ok(()) }
        _ = tokio::signal::ctrl_c() => { let _ = std::fs::remove_file(&path); Ok(()) }
    }
}

async fn serve(listener: UnixListener, link: link::Link) -> Result<(), crypto::AnyError> {
    loop {
        let (mut stream, _) = listener.accept().await?;
        let link = link.clone();
        tokio::spawn(async move {
            let (r, mut w) = stream.split();
            let mut line = String::new();
            if BufReader::new(r.take(2_000_000)).read_line(&mut line).await.is_err() { return }
            let mut changes = link.status.subscribe();
            let answer = match line.trim() {
                "status" | "watch" => Ok(()),
                other if other.starts_with('{') => request(&link, other),
                other => link.command(other),
            };
            if let Err(e) = answer {
                let _ = w.write_all(format!("{}\n", json!({ "error": e.to_string() })).as_bytes()).await;
                return;
            }
            loop {
                let text = serde_json::to_string(&*changes.borrow_and_update()).unwrap_or_default();
                if w.write_all(format!("{text}\n").as_bytes()).await.is_err() || line.trim() != "watch" { return }
                if changes.changed().await.is_err() { return }
            }
        });
    }
}

fn request(link: &link::Link, line: &str) -> Result<(), crypto::AnyError> {
    let v: Value = serde_json::from_str(line)?;
    match v["cmd"].as_str() {
        Some("clip") => { link.copied(v["text"].as_str().unwrap_or("").into()); Ok(()) }
        Some("send") => link.send_files(v["paths"].as_array().into_iter().flatten().filter_map(|p| p.as_str()).map(PathBuf::from).collect()),
        Some("reply") => link.reply(v["id"].as_str().unwrap_or(""), v["text"].as_str().unwrap_or("")),
        Some("sms") => link.sms(v["id"].as_u64().ok_or("no conversation")?, v["text"].as_str().unwrap_or("")),
        Some("dismiss-all") => link.dismiss_all(),
        _ => Err("unknown command".into()),
    }
}

async fn send() -> Result<(), crypto::AnyError> {
    let mut files: Vec<PathBuf> = std::env::args_os().skip(2).map(PathBuf::from).collect();
    if files.is_empty() {
        let o = tokio::process::Command::new("omarchy-file-select").args(["--title", "Send to the phone", "--multiple"]).output().await?;
        files = String::from_utf8_lossy(&o.stdout).lines().filter(|l| !l.is_empty()).map(PathBuf::from).collect();
        if files.is_empty() { return Ok(()) }
    }
    let paths = files.iter().map(|p| std::path::absolute(p)?.into_os_string().into_string().map_err(|_| "a file name is not readable text".into())).collect::<Result<Vec<_>, crypto::AnyError>>()?;
    client(&json!({ "cmd": "send", "paths": paths }).to_string()).await
}

/// Started by `wl-paste --watch` for each copy. Anything marked as a password is dropped here.
async fn clip_in() -> Result<(), crypto::AnyError> {
    if std::env::var("CLIPBOARD_STATE").as_deref() != Ok("data") { return Ok(()) }
    let mut b = vec![];
    tokio::io::stdin().take(100_001).read_to_end(&mut b).await?;
    if b.len() > 100_000 { return Ok(()) }
    let Ok(text) = String::from_utf8(b) else { return Ok(()) };
    client(&json!({ "cmd": "clip", "text": text }).to_string()).await
}

async fn client(cmd: &str) -> Result<(), crypto::AnyError> {
    let ask = async |c: &str| -> Result<BufReader<UnixStream>, crypto::AnyError> {
        let mut s = UnixStream::connect(socket()?).await.map_err(|_| "the service is not running. Start it with: systemctl --user start perch")?;
        s.write_all(format!("{c}\n").as_bytes()).await?;
        Ok(BufReader::new(s))
    };
    let mut lines = ask(cmd).await?.lines();
    if cmd != "pair" {
        while let Some(l) = lines.next_line().await? {
            if let Some(e) = serde_json::from_str::<Value>(&l)?.get("error") { return Err(e.as_str().unwrap_or("failed").into()) }
            if matches!(cmd, "status" | "watch") { println!("{l}") }
        }
        return Ok(());
    }
    if let Some(l) = lines.next_line().await? && let Some(e) = serde_json::from_str::<Value>(&l)?.get("error") { return Err(e.as_str().unwrap_or("failed").into()) }
    let mut lines = ask("watch").await?.lines();
    let (mut shown, mut number) = (false, false);
    while let Some(l) = lines.next_line().await? {
        let v: Value = serde_json::from_str(&l)?;
        let Some(p) = v.get("pairing").filter(|p| !p.is_null()) else {
            if v["paired"] == true { println!("\nPaired with {}", v["phone"].as_str().unwrap_or("the phone")); return Ok(()) }
            return Err("pairing stopped".into());
        };
        if !shown { shown = true; print_qr(p); println!("Scan this with the Perch app. It works for 3 minutes.") }
        if let Some(n) = p["number"].as_str() && !number { number = true; println!("\nThe phone must show this number: {} {}", &n[..3], &n[3..]) }
    }
    Ok(())
}

fn print_qr(p: &Value) {
    let rows: Vec<Vec<bool>> = p["qr"].as_array().into_iter().flatten().filter_map(|r| r.as_str()).map(|r| r.bytes().map(|b| b == b'1').collect()).collect();
    let n = rows.len() as i32;
    let on = |x: i32, y: i32| y >= 0 && x >= 0 && rows.get(y as usize).and_then(|r| r.get(x as usize)).copied().unwrap_or(false);
    for y in (-2..n + 2).step_by(2) {
        let line: String = (-2..n + 2).map(|x| match (on(x, y), on(x, y + 1)) { (true, true) => '█', (true, false) => '▀', (false, true) => '▄', _ => ' ' }).collect();
        println!("\x1b[30;107m{line}\x1b[0m");
    }
}
