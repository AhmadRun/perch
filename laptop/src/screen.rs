//! The phone's screen in a window. scrcpy does the work over Android's wireless debugging.
//! The phone tells us the port over the encrypted link, because Android changes it all the time.
use crate::crypto::AnyError;
use std::net::IpAddr;
use std::process::Stdio;
use std::time::Duration;
use tokio::process::{Child, Command};
use tokio::time::{sleep, timeout};

async fn adb(args: &[&str]) -> Result<String, AnyError> {
    let o = timeout(Duration::from_secs(12), Command::new("adb").args(args).kill_on_drop(true).output()).await.map_err(|_| "adb took too long")??;
    Ok(String::from_utf8_lossy(&o.stdout).into_owned() + &String::from_utf8_lossy(&o.stderr))
}

/// The state Android gives this laptop, or None when the phone is not in the list.
fn state(list: &str, at: &str) -> Option<String> {
    list.lines().skip(1).find_map(|l| { let mut p = l.split_whitespace(); (p.next() == Some(at)).then(|| p.next().unwrap_or("").to_string()) })
}

pub async fn connect(ip: IpAddr, port: u16) -> Result<String, AnyError> {
    let at = format!("{ip}:{port}");
    for _ in 0..3 {
        let said = adb(&["connect", &at]).await?;
        sleep(Duration::from_millis(500)).await;
        match state(&adb(&["devices"]).await?, &at).as_deref() {
            Some("device") => return Ok(at),
            Some("offline") => { let _ = adb(&["disconnect", &at]).await; }
            Some("unauthorized") => return Err("pair".into()),
            _ if said.contains("failed to authenticate") || said.contains("pair") => return Err("pair".into()),
            _ => {}
        }
        sleep(Duration::from_secs(1)).await;
    }
    Err("connect".into())
}
pub async fn disconnect(at: &str) { let _ = adb(&["disconnect", at]).await; }

pub fn window(at: &str, name: &str, sound: bool) -> Result<Child, AnyError> {
    Ok(Command::new("scrcpy").arg(format!("--serial={at}")).arg(format!("--window-title={name}")).arg("--stay-awake").args((!sound).then_some("--no-audio"))
        .stdin(Stdio::null()).stdout(Stdio::null()).kill_on_drop(true).spawn()?)
}

#[cfg(test)]
mod tests {
    #[test]
    fn reads_the_device_list() {
        let l = "List of devices attached\n192.168.1.2:4000\toffline\n192.168.1.20:41617\tdevice\n\n";
        assert_eq!(super::state(l, "192.168.1.20:41617").as_deref(), Some("device"));
        assert_eq!(super::state(l, "192.168.1.20:4161"), None);
        assert_eq!(super::state(l, "of"), None);
    }
}
