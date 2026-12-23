//! Joins the phone's own Wi-Fi for a file, then goes back to the network from before.
use crate::crypto::AnyError;
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr};
use std::time::Duration;
use tokio::process::Command;
use tokio::time::sleep;
use zbus::{Connection, ObjectPath, Variant};

/// Android always gives itself this address in a direct group.
pub const PHONE: IpAddr = IpAddr::V4(Ipv4Addr::new(192, 168, 49, 1));
const NAME: &str = "Perch direct";
const NM: &str = "org.freedesktop.NetworkManager";

async fn nmcli(args: &[&str]) -> Result<String, AnyError> {
    let o = Command::new("nmcli").args(args).env("LC_ALL", "C").kill_on_drop(true).output().await?;
    if !o.status.success() { return Err(String::from_utf8_lossy(&o.stderr).trim().to_string().into()) }
    Ok(String::from_utf8_lossy(&o.stdout).into_owned())
}

/// Goes back when dropped, so also after an error or when the user stops the transfer.
pub struct Joined { before: Option<String> }
impl Drop for Joined {
    fn drop(&mut self) { let before = self.before.take(); tokio::spawn(async move { leave(before).await }); }
}

async fn leave(before: Option<String>) {
    for wait in [0, 3, 8] {
        sleep(Duration::from_secs(wait)).await;
        let r = match &before { Some(uuid) => nmcli(&["-w", "25", "con", "up", "uuid", uuid]).await, None => nmcli(&["-w", "10", "con", "down", "id", NAME]).await };
        match r { Ok(_) => { eprintln!("direct: back on the network from before"); return } Err(e) => eprintln!("direct: {e}") }
    }
    // The old network may be gone. Leave ours, and NetworkManager picks a known one.
    let _ = nmcli(&["-w", "10", "con", "down", "id", NAME]).await;
}

/// If the service was killed in the middle of a transfer.
pub async fn clean() { let _ = nmcli(&["-w", "10", "con", "down", "id", NAME]).await; }

pub async fn join(ssid: &str, pass: &str) -> Result<Joined, AnyError> {
    if !ssid.starts_with("DIRECT-") || ssid.len() > 32 || !(8..=63).contains(&pass.len()) || !pass.is_ascii() { return Err("bad network from the phone".into()) }
    let dev = nmcli(&["-t", "-f", "DEVICE,TYPE,STATE", "dev"]).await?;
    let (iface, state) = dev.lines().find_map(|l| { let p: Vec<_> = l.split(':').collect(); (p.len() == 3 && p[1] == "wifi").then(|| (p[0].to_string(), p[2].to_string())) }).ok_or("this laptop has no Wi-Fi")?;
    if state == "unavailable" { return Err("turn on Wi-Fi on the laptop".into()) }
    let active = nmcli(&["-t", "-f", "UUID,TYPE,DEVICE,NAME", "con", "show", "--active"]).await?;
    let before = active.lines().map(|l| l.split(':').collect::<Vec<_>>()).find(|p| p.len() >= 4 && p[2] == iface && p[3] != NAME).map(|p| p[0].to_string());
    let c = Connection::system().await?;
    let device: zbus::OwnedObjectPath = c.call_method(Some(NM), "/org/freedesktop/NetworkManager", Some(NM), "GetDeviceByIpIface", &(iface.as_str(),)).await?.body().deserialize()?;
    // Over D-Bus, not nmcli: the password never shows in the process list, and "volatile" means nothing is saved.
    let settings: HashMap<&str, HashMap<&str, Variant>> = [
        ("connection", [("id", Variant::from(NAME)), ("type", "802-11-wireless".into()), ("autoconnect", false.into())].into()),
        ("802-11-wireless", [("ssid", Variant::from(ssid.as_bytes().to_vec())), ("mode", "infrastructure".into()), ("hidden", true.into())].into()),
        ("802-11-wireless-security", [("key-mgmt", Variant::from("wpa-psk")), ("psk", pass.into())].into()),
        ("ipv4", [("method", Variant::from("auto")), ("never-default", true.into())].into()),
        ("ipv6", [("method", Variant::from("ignore"))].into()),
    ].into();
    let options: HashMap<&str, Variant> = [("persist", Variant::from("volatile"))].into();
    c.call_method(Some(NM), "/org/freedesktop/NetworkManager", Some(NM), "AddAndActivateConnection2", &(settings, device, ObjectPath::try_from("/")?, options)).await?;
    let joined = Joined { before };
    for _ in 0..60 {
        sleep(Duration::from_millis(500)).await;
        let s = nmcli(&["-t", "-f", "NAME,STATE", "con", "show", "--active"]).await.unwrap_or_default();
        if s.lines().any(|l| l == format!("{NAME}:activated")) { return Ok(joined) }
    }
    Err("could not join the phone's network".into())
}
