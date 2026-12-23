//! The slow but always-there road: a Bluetooth serial link to a phone that is already paired in Bluetooth.
//! The same TLS runs on top, so Bluetooth itself does not have to be trusted.
use crate::crypto::AnyError;
use std::collections::HashMap;
use std::time::Duration;
use tokio::net::UnixStream;
use tokio::sync::{Mutex, mpsc};
use tokio::time::timeout;
use zbus::{Connection, OwnedVariant, Variant, interface};

pub const UUID: &str = "8c1f6e0a-6f5b-4d0e-9a53-4f6d61447264";
const PATH: &str = "/dev/perch/profile";

struct Profile(mpsc::Sender<std::os::fd::OwnedFd>);

#[interface(name = "org.bluez.Profile1")]
impl Profile {
    async fn new_connection(&self, _device: zbus::OwnedObjectPath, fd: zbus::OwnedFd, _props: HashMap<String, OwnedVariant>) { let _ = self.0.send(fd.into()).await; }
    async fn request_disconnection(&self, _device: zbus::OwnedObjectPath) {}
    async fn release(&self) {}
}

pub struct Bluetooth(Mutex<Option<(Connection, mpsc::Receiver<std::os::fd::OwnedFd>)>>);

impl Bluetooth {
    pub fn new() -> Self { Self(Mutex::new(None)) }

    /// Tries each phone that is paired in Bluetooth. TLS then decides if it is really ours.
    pub async fn connect(&self) -> Result<Vec<UnixStream>, AnyError> {
        let mut slot = self.0.lock().await;
        if slot.is_none() {
            let c = Connection::system().await?;
            let (tx, rx) = mpsc::channel(4);
            c.object_server().at(PATH, Profile(tx)).await?;
            let options: HashMap<&str, Variant> = [("Role", Variant::from("client")), ("AutoConnect", Variant::from(false)), ("RequireAuthentication", Variant::from(true)), ("Name", Variant::from("Perch"))].into();
            c.call_method(Some("org.bluez"), "/org/bluez", Some("org.bluez.ProfileManager1"), "RegisterProfile", &(zbus::ObjectPath::try_from(PATH)?, UUID, options)).await?;
            *slot = Some((c, rx));
        }
        let (c, rx) = slot.as_mut().ok_or("no Bluetooth")?;
        let found = phones(c).await;
        // BlueZ was restarted: register again next time.
        let Ok(found) = found else { *slot = None; return Err("Bluetooth is not answering".into()) };
        while rx.try_recv().is_ok() {}
        let mut roads = vec![];
        for path in found {
            let call = c.call_method(Some("org.bluez"), path.as_str(), Some("org.bluez.Device1"), "ConnectProfile", &(UUID,));
            match timeout(Duration::from_secs(20), call).await {
                Ok(Ok(_)) => {}
                Ok(Err(e)) => { if !e.to_string().contains("page-timeout") { eprintln!("bluetooth: {e}") } continue }
                Err(_) => continue,
            }
            if let Ok(Some(fd)) = timeout(Duration::from_secs(5), rx.recv()).await {
                let s = std::os::unix::net::UnixStream::from(fd); // any stream socket reads and writes the same way
                s.set_nonblocking(true)?;
                roads.push(UnixStream::from_std(s)?);
            }
        }
        Ok(roads)
    }
}

/// Moves call sound to this laptop, or back to the phone. Only during a call the user answers here,
/// so other calls never end up on the laptop's speakers.
pub async fn call_sound(on: bool) -> Result<(), AnyError> {
    const HANDSFREE: &str = "0000111f-0000-1000-8000-00805f9b34fb";
    let c = Connection::system().await?;
    let mut last: AnyError = "the phone is not paired in Bluetooth".into();
    for path in phones(&c).await? {
        let call = c.call_method(Some("org.bluez"), path.as_str(), Some("org.bluez.Device1"), if on { "ConnectProfile" } else { "DisconnectProfile" }, &(HANDSFREE,));
        match timeout(Duration::from_secs(10), call).await {
            Ok(Ok(_)) => return Ok(()),
            Ok(Err(e)) if e.to_string().contains("AlreadyConnected") => return Ok(()),
            Ok(Err(e)) => last = e.to_string().into(),
            Err(_) => last = "Bluetooth took too long".into(),
        }
    }
    Err(last)
}

async fn phones(c: &Connection) -> Result<Vec<String>, AnyError> {
    type Objects = HashMap<zbus::OwnedObjectPath, HashMap<String, HashMap<String, OwnedVariant>>>;
    let m = c.call_method(Some("org.bluez"), "/", Some("org.freedesktop.DBus.ObjectManager"), "GetManagedObjects", &()).await?;
    let all: Objects = m.body().deserialize()?;
    Ok(all.iter().filter_map(|(path, i)| {
        let d = i.get("org.bluez.Device1")?;
        let text = |k: &str| d.get(k).and_then(|v| v.downcast_ref::<&str>().ok().map(String::from)).unwrap_or_default();
        let paired = d.get("Paired").and_then(|v| v.downcast_ref::<bool>().ok()).unwrap_or(false);
        (paired && text("Icon") == "phone").then(|| path.to_string())
    }).collect())
}
