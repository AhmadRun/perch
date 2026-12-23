//! A virtual keyboard with real key positions, for English and Arabic.
//! `wtype` gives every letter the position of Esc or a digit. Browsers then drop some of them, such as the space.
use crate::crypto::AnyError;
use std::collections::HashMap;
use std::io::{Seek, Write};
use std::os::fd::AsFd;
use std::sync::mpsc;
use std::time::{Duration, Instant};
use tokio::sync::oneshot;
use wayland_client::globals::{GlobalListContents, registry_queue_init};
use wayland_client::protocol::{wl_registry, wl_seat::WlSeat};
use wayland_client::{Connection, Dispatch, QueueHandle, delegate_noop};
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::{zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1, zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1};
use xkbcommon::xkb;

struct Nothing;
impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for Nothing {
    fn event(_: &mut Self, _: &wl_registry::WlRegistry, _: wl_registry::Event, _: &GlobalListContents, _: &Connection, _: &QueueHandle<Self>) {}
}
delegate_noop!(Nothing: ignore WlSeat);
delegate_noop!(Nothing: ignore ZwpVirtualKeyboardManagerV1);
delegate_noop!(Nothing: ignore ZwpVirtualKeyboardV1);

/// Where a character is: key, layout, and if Shift is needed.
#[derive(Clone, Copy, Debug, PartialEq)]
struct Spot { key: u32, layout: u32, shift: bool }
pub struct Map { chars: HashMap<char, Spot>, text: String }

impl Map {
    pub fn new() -> Result<Self, AnyError> {
        let context = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
        let map = xkb::Keymap::new_from_names(&context, "evdev", "pc105", "us,ara", "", None, xkb::KEYMAP_COMPILE_NO_FLAGS).ok_or("no keyboard layout")?;
        let mut chars = HashMap::new();
        for layout in 0..map.num_layouts() { for shift in [false, true] {
            // Only the main block of keys. The number pad has the same characters again.
            for code in 9..=65u32 {
                for sym in map.key_get_syms_by_level(code.into(), layout, shift as u32) {
                    let c = xkb::keysym_to_utf32(*sym);
                    if let Some(c) = char::from_u32(c).filter(|c| *c != '\0' && !c.is_control()) { chars.entry(c).or_insert(Spot { key: code, layout, shift }); }
                }
            }
        } }
        Ok(Self { chars, text: map.get_as_string(xkb::KEYMAP_FORMAT_TEXT_V1) })
    }
    pub fn has(&self, c: char) -> bool { self.chars.contains_key(&c) }
}

/// The same positions as on a real keyboard (evdev code + 8).
pub fn named(name: &str) -> Option<u32> {
    Some(match name { "Escape" => 9, "BackSpace" => 22, "Tab" => 23, "Return" => 36, "Up" => 111, "Left" => 113, "Right" => 114, "Down" => 116, _ => return None })
}

/// A file without a name, only for handing the layout to the desktop.
fn tempfile() -> Result<std::fs::File, AnyError> {
    let dir = std::env::var_os("XDG_RUNTIME_DIR").ok_or("XDG_RUNTIME_DIR is not set")?;
    let path = std::path::Path::new(&dir).join(format!("perch-keys-{}", crate::crypto::secret()?));
    let f = std::fs::OpenOptions::new().read(true).write(true).create_new(true).open(&path)?;
    std::fs::remove_file(&path)?;
    Ok(f)
}

pub enum Press { Text(String), Key(u32, u64) }
pub type Keys = mpsc::Sender<(Press, oneshot::Sender<()>)>;

/// Types until the sender is dropped. Nothing stays pressed: each key goes down and up at once.
pub fn start(map: std::sync::Arc<Map>) -> Result<Keys, AnyError> {
    let c = Connection::connect_to_env()?;
    let (globals, mut queue) = registry_queue_init::<Nothing>(&c)?;
    let h = queue.handle();
    let seat: WlSeat = globals.bind(&h, 1..=1, ())?;
    let manager: ZwpVirtualKeyboardManagerV1 = globals.bind(&h, 1..=1, ())?;
    let k = manager.create_virtual_keyboard(&seat, &h, ());
    let mut f = tempfile()?;
    f.write_all(map.text.as_bytes())?;
    f.write_all(&[0])?;
    f.rewind()?;
    k.keymap(1, f.as_fd(), map.text.len() as u32 + 1);
    queue.roundtrip(&mut Nothing)?;
    let (tx, rx) = mpsc::channel::<(Press, oneshot::Sender<()>)>();
    std::thread::spawn(move || {
        let start = Instant::now();
        let state = std::cell::Cell::new((0u32, 0u32));
        let hold = |now: (u32, u32)| if now != state.get() { k.modifiers(now.0, 0, 0, now.1); state.set(now) };
        let tap = |code: u32, shift: bool, layout: u32| {
            hold((shift as u32, layout));
            let t = start.elapsed().as_millis() as u32;
            k.key(t, code - 8, 1);
            k.key(t, code - 8, 0);
            let _ = c.flush();
            // Some apps lose keys that all come in the same instant.
            std::thread::sleep(Duration::from_millis(2));
        };
        while let Ok((press, done)) = rx.recv() {
            match press {
                Press::Text(t) => for ch in t.chars() { if let Some(s) = map.chars.get(&ch) { tap(s.key, s.shift, s.layout) } },
                Press::Key(code, n) => for _ in 0..n { tap(code, false, 0) },
            }
            hold((0, 0)); // Shift never stays down between two messages
            let _ = c.flush();
            let _ = done.send(());
        }
        k.destroy();
        let _ = queue.roundtrip(&mut Nothing);
    });
    Ok(tx)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn keys_have_their_real_places() {
        let m = Map::new().unwrap();
        assert_eq!(m.chars[&' '], Spot { key: 65, layout: 0, shift: false });
        assert_eq!((m.chars[&'a'], m.chars[&'A']), (Spot { key: 38, layout: 0, shift: false }, Spot { key: 38, layout: 0, shift: true }));
        for c in "The quick brown fox, 0123456789! ?@#$%&*()[]{}<>/\\'\"~`|_-+=:;. مرحبا كيف حالك؟ أإآةىئءؤ".chars() { assert!(m.has(c), "{c:?}") }
        assert!(!m.has('😀') && !m.has('\n'));
    }
}
