//! Keys, fingerprints, the pairing proof, and the TLS setup.
//! Both sides use self-signed certificates and trust only the exact one seen while pairing.
use ring::{digest, hmac, rand::{SecureRandom, SystemRandom}};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{CryptoProvider, verify_tls13_signature};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, Error, SignatureScheme};
use std::{fs, io, os::unix::fs::OpenOptionsExt, path::Path, sync::Arc};

pub type AnyError = Box<dyn std::error::Error + Send + Sync>;

pub struct Identity { pub cert: Vec<u8>, key: Vec<u8> }

pub fn hex(bytes: &[u8]) -> String { bytes.iter().map(|b| format!("{b:02x}")).collect() }
pub fn fingerprint(cert: &[u8]) -> String { hex(digest::digest(&digest::SHA256, cert).as_ref()) }

pub fn secret() -> Result<String, AnyError> {
    let mut b = [0u8; 16];
    SystemRandom::new().fill(&mut b).map_err(|_| "no random numbers")?;
    Ok(hex(&b))
}

/// Writes through a temporary file, readable only by the user, so a crash never leaves half a file.
pub fn write_private(path: &Path, data: &[u8]) -> io::Result<()> {
    let tmp = path.with_extension("tmp");
    let mut f = fs::OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(&tmp)?;
    io::Write::write_all(&mut f, data)?;
    f.sync_all()?;
    fs::rename(tmp, path)
}

impl Identity {
    pub fn load(dir: &Path) -> Result<Self, AnyError> {
        let (c, k) = (dir.join("laptop.crt"), dir.join("laptop.key"));
        if c.exists() && k.exists() { return Ok(Self { cert: fs::read(c)?, key: fs::read(k)? }); }
        let made = rcgen::generate_simple_self_signed(vec!["perch".into()])?;
        let me = Self { cert: made.cert.der().to_vec(), key: made.signing_key.serialize_der() };
        write_private(&k, &me.key)?;
        write_private(&c, &me.cert)?;
        Ok(me)
    }
    pub fn fingerprint(&self) -> String { fingerprint(&self.cert) }

    /// `pinned` is the phone's fingerprint. None only while pairing, where the proof decides instead.
    // rustls marks this provider deprecated only because it has no post-quantum key exchange. TLS 1.3 stays required.
    #[allow(deprecated)]
    pub fn tls(&self, pinned: Option<String>) -> Result<Arc<ClientConfig>, AnyError> {
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let check = Arc::new(PhoneCheck { pinned, provider: provider.clone() });
        let mut c = ClientConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])?
            .dangerous().with_custom_certificate_verifier(check)
            .with_client_auth_cert(vec![CertificateDer::from(self.cert.clone())], PrivateKeyDer::from(PrivatePkcs8KeyDer::from(self.key.clone())))?;
        c.resumption = rustls::client::Resumption::disabled();
        Ok(Arc::new(c))
    }
}

fn tagged(secret: &str, tag: &str, phone: &str, laptop: &str) -> hmac::Tag {
    hmac::sign(&hmac::Key::new(hmac::HMAC_SHA256, secret.as_bytes()), format!("perch1|{tag}|{phone}|{laptop}").as_bytes())
}

/// Only a phone that read the QR code can make this for its own certificate.
pub fn proof_ok(secret: &str, phone: &str, laptop: &str, proof: &str) -> bool {
    let Some(given) = unhex(proof) else { return false };
    let key = hmac::Key::new(hmac::HMAC_SHA256, secret.as_bytes());
    hmac::verify(&key, format!("perch1|proof|{phone}|{laptop}").as_bytes(), &given).is_ok()
}

/// The six digits shown on both screens.
pub fn number(secret: &str, phone: &str, laptop: &str) -> String {
    let t = tagged(secret, "number", phone, laptop);
    let b = t.as_ref();
    format!("{:06}", u32::from_be_bytes([b[0], b[1], b[2], b[3]]) % 1_000_000)
}

fn unhex(s: &str) -> Option<Vec<u8>> {
    if s.len() != 64 || !s.is_ascii() { return None; }
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).ok()).collect()
}

#[derive(Debug)]
struct PhoneCheck { pinned: Option<String>, provider: Arc<CryptoProvider> }

impl ServerCertVerifier for PhoneCheck {
    fn verify_server_cert(&self, cert: &CertificateDer<'_>, _: &[CertificateDer<'_>], _: &ServerName<'_>, _: &[u8], _: UnixTime) -> Result<ServerCertVerified, Error> {
        match &self.pinned {
            Some(p) if *p != fingerprint(cert) => Err(Error::General("this is not the paired phone".into())),
            _ => Ok(ServerCertVerified::assertion()),
        }
    }
    fn verify_tls12_signature(&self, _: &[u8], _: &CertificateDer<'_>, _: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("TLS 1.2 is not allowed".into()))
    }
    fn verify_tls13_signature(&self, m: &[u8], c: &CertificateDer<'_>, d: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        verify_tls13_signature(m, c, d, &self.provider.signature_verification_algorithms)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> { self.provider.signature_verification_algorithms.supported_schemes() }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn proof_needs_the_right_secret_and_certificates() {
        let good = hex(tagged("s1", "proof", "aa", "bb").as_ref());
        assert!(proof_ok("s1", "aa", "bb", &good));
        assert!(!proof_ok("s2", "aa", "bb", &good));
        assert!(!proof_ok("s1", "ax", "bb", &good));
        assert!(!proof_ok("s1", "aa", "bb", ""));
        assert!(!proof_ok("s1", "aa", "bb", &"é".repeat(32)));
    }
    #[test]
    fn number_has_six_digits() {
        let n = number("s", "a", "b");
        assert!(n.len() == 6 && n.bytes().all(|c| c.is_ascii_digit()));
        assert_ne!(n, number("s", "a", "c"));
    }
}
