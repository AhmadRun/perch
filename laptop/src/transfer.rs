//! File sending. An offer goes over the main link; the bytes use their own connection, so the link stays quick.
//! Each file is a row of [length][bytes] pieces, ended by length 0. That way a file of unknown size works too.
use crate::crypto::AnyError;
use serde::Serialize;
use serde_json::{Value, json};
use std::fs::{File, OpenOptions};
use std::io::{ErrorKind, Read, Write};
use std::path::{Path, PathBuf};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

const PIECE: usize = 256 * 1024;
pub const MOST_FILES: usize = 500;

#[derive(Clone, PartialEq, Serialize)]
pub struct Item { pub name: String, pub size: Option<u64> }

#[derive(Clone, PartialEq, Serialize)]
pub struct Ask { pub id: String, pub name: String, pub count: usize, pub size: Option<u64>, #[serde(skip)] pub items: Vec<Item> }

#[derive(Clone, PartialEq, Serialize)]
pub struct Moving { pub id: String, pub out: bool, pub name: String, pub count: usize, pub size: Option<u64>, pub done: u64, pub state: &'static str }

/// A plain file name: no folders, no hidden files, no control characters, and short enough for the disk.
pub fn safe_name(raw: &str) -> String {
    let last = raw.rsplit(['/', '\\']).next().unwrap_or("");
    let s: String = last.chars().filter(|c| !c.is_control() && !"<>&\u{202a}\u{202b}\u{202c}\u{202d}\u{202e}\u{2066}\u{2067}\u{2068}\u{2069}".contains(*c)).collect();
    let s = s.trim().trim_start_matches('.').trim();
    let (stem, ext) = match s.rsplit_once('.') { Some((a, b)) if !a.is_empty() && b.len() <= 12 => (a, format!(".{b}")), _ => (s, String::new()) };
    let mut out = String::new();
    for c in stem.chars() { if out.len() + c.len_utf8() > 180 { break } out.push(c) }
    if out.trim().is_empty() { out = "file".into() }
    out + &ext
}

pub fn total(items: &[Item]) -> Option<u64> { items.iter().try_fold(0u64, |a, i| a.checked_add(i.size?)) }

pub fn read_offer(v: &Value) -> Option<Ask> {
    let id = v["id"].as_str().filter(|s| s.len() == 32 && s.bytes().all(|b| b.is_ascii_hexdigit()))?;
    let files = v["files"].as_array().filter(|f| !f.is_empty() && f.len() <= MOST_FILES)?;
    let items: Vec<Item> = files.iter().map(|f| Some(Item { name: safe_name(f["name"].as_str()?), size: f["size"].as_u64() })).collect::<Option<_>>()?;
    Some(Ask { id: id.into(), name: items[0].name.clone(), count: items.len(), size: total(&items), items })
}

pub fn offer(id: &str, paths: &[PathBuf]) -> Result<(Value, Vec<Item>), AnyError> {
    if paths.is_empty() { return Err("choose at least one file".into()) }
    if paths.len() > MOST_FILES { return Err(format!("at most {MOST_FILES} files at once").into()) }
    let mut items = vec![];
    for p in paths {
        let m = std::fs::metadata(p).map_err(|e| format!("{}: {e}", p.display()))?;
        if !m.is_file() { return Err(format!("{} is not a file. Folders are not supported yet.", p.display()).into()) }
        File::open(p).map_err(|e| format!("{}: {e}", p.display()))?;
        items.push(Item { name: safe_name(&p.file_name().unwrap_or_default().to_string_lossy()), size: Some(m.len()) });
    }
    Ok((json!({ "t": "offer", "id": id, "files": items }), items))
}

pub async fn send_all<S: AsyncWrite + Unpin>(s: &mut S, paths: &[PathBuf], mut moved: impl FnMut(u64)) -> Result<(), AnyError> {
    let mut buf = vec![0u8; PIECE];
    for p in paths {
        let mut f = File::open(p)?;
        loop {
            let n = f.read(&mut buf)?;
            s.write_u32(n as u32).await?;
            if n == 0 { break }
            s.write_all(&buf[..n]).await?;
            moved(n as u64);
        }
    }
    s.flush().await?;
    Ok(())
}

/// Saves under the asked names and never replaces a file that is already there.
pub async fn save_all<S: AsyncRead + Unpin>(s: &mut S, items: &[Item], dir: &Path, mut moved: impl FnMut(u64)) -> Result<Vec<PathBuf>, AnyError> {
    std::fs::create_dir_all(dir)?;
    let mut buf = vec![0u8; PIECE];
    let mut saved = vec![];
    for i in items {
        let mut part = Part::new(dir)?;
        let mut got = 0u64;
        loop {
            let n = s.read_u32().await? as usize;
            if n == 0 { break }
            if n > PIECE { return Err("a piece is too big".into()) }
            s.read_exact(&mut buf[..n]).await?;
            part.file.write_all(&buf[..n])?;
            got += n as u64;
            moved(n as u64);
        }
        if i.size.is_some_and(|x| x != got) { return Err(format!("{} changed while sending", i.name).into()) }
        saved.push(part.finish(dir, &i.name)?);
    }
    Ok(saved)
}

/// A half-finished file. It removes itself if the transfer stops.
struct Part { path: PathBuf, file: File }
impl Part {
    fn new(dir: &Path) -> Result<Self, AnyError> {
        let path = dir.join(format!(".perch-{}.part", crate::crypto::secret()?));
        Ok(Self { file: OpenOptions::new().write(true).create_new(true).open(&path)?, path })
    }
    fn finish(self, dir: &Path, name: &str) -> Result<PathBuf, AnyError> {
        self.file.sync_all()?;
        let (stem, ext) = match name.rsplit_once('.') { Some((a, b)) if !a.is_empty() => (a, format!(".{b}")), _ => (name, String::new()) };
        for n in 0..10_000 {
            let to = dir.join(if n == 0 { name.into() } else { format!("{stem} ({n}){ext}") });
            // A hard link fails when the name is taken, so nothing can be replaced by accident.
            match std::fs::hard_link(&self.path, &to) {
                Ok(()) => return Ok(to),
                Err(e) if e.kind() == ErrorKind::AlreadyExists => {}
                Err(e) => return Err(e.into()),
            }
        }
        Err("too many files with this name".into())
    }
}
impl Drop for Part { fn drop(&mut self) { let _ = std::fs::remove_file(&self.path); } }

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn names_cannot_leave_the_folder() {
        for (a, b) in [("../../.bashrc", "bashrc"), ("/etc/passwd", "passwd"), ("a\\b.txt", "b.txt"), ("..", "file"), ("", "file"), ("صورة.jpg", "صورة.jpg"), ("x\n<b>.pdf", "xb.pdf"), ("photo\u{202e}gpj.exe", "photogpj.exe")] {
            assert_eq!(safe_name(a), b);
        }
        assert!(safe_name(&("ص".repeat(400) + ".jpeg")).len() < 200);
    }
    #[test]
    fn bad_offers_are_refused() {
        let id = "0".repeat(32);
        assert!(read_offer(&json!({ "id": id, "files": [{ "name": "a", "size": 3 }] })).is_some());
        assert!(read_offer(&json!({ "id": id, "files": [] })).is_none());
        assert!(read_offer(&json!({ "id": "../x", "files": [{ "name": "a" }] })).is_none());
        assert!(read_offer(&json!({ "id": id, "files": vec![json!({ "name": "a" }); 501] })).is_none());
    }
    #[tokio::test]
    async fn files_arrive_whole_and_replace_nothing() {
        let dir = std::env::temp_dir().join(format!("perch-test-{}", crate::crypto::secret().unwrap()));
        let (from, to) = (dir.join("from"), dir.join("to"));
        std::fs::create_dir_all(&from).unwrap(); std::fs::create_dir_all(&to).unwrap();
        let big: Vec<u8> = (0..700_001u32).map(|i| (i * 7) as u8).collect();
        std::fs::write(from.join("a.bin"), &big).unwrap(); std::fs::write(from.join("empty"), b"").unwrap();
        std::fs::write(to.join("a.bin"), b"old").unwrap();
        let paths = [from.join("a.bin"), from.join("empty")];
        let (_, items) = offer("x", &paths).unwrap();
        let (mut a, mut b) = tokio::io::duplex(1000);
        let mut n = 0;
        let (s, r) = tokio::join!(send_all(&mut a, &paths, |_| {}), save_all(&mut b, &items, &to, |x| n += x));
        s.unwrap();
        assert_eq!(r.unwrap(), [to.join("a (1).bin"), to.join("empty")]);
        assert_eq!((std::fs::read(to.join("a (1).bin")).unwrap() == big, n), (true, big.len() as u64));
        assert_eq!(std::fs::read(to.join("a.bin")).unwrap(), b"old");
        // A cut connection leaves nothing behind.
        let (mut a, mut b) = tokio::io::duplex(1000);
        a.write_u32(50).await.unwrap(); a.write_all(b"half").await.unwrap(); drop(a);
        assert!(save_all(&mut b, &items[..1], &to, |_| {}).await.is_err());
        assert_eq!(std::fs::read_dir(&to).unwrap().count(), 3);
        for f in ["to/a.bin", "to/a (1).bin", "to/empty", "from/a.bin", "from/empty"] { std::fs::remove_file(dir.join(f)).unwrap() }
        for d in ["to", "from", ""] { std::fs::remove_dir(dir.join(d)).unwrap() }
    }
}
