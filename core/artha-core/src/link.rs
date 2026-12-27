//! Linking a device by QR code. The new device shows a code holding a one-time public key; a phone that
//! already syncs scans it and sends back the sync key plus a token of the new device's own. The reply goes
//! through the Worker sealed to that public key, so only the device showing the code can open it, and
//! the Worker only learns the token's hash, which is how it later lets that device in or logs it out.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use base64::Engine;
use p256::elliptic_curve::sec1::ToEncodedPoint;
use p256::{ecdh, PublicKey, SecretKey};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::sync::{hmac, SyncKey, IV_BYTES};

const PREFIX: &str = "artha://link?";
const NAME_CHARS: usize = 60;
/// Secure random bytes [Offer::new] takes: a private key and the code's id.
pub const OFFER_RANDOM: usize = 32 + 16;
/// Secure random bytes [Scanned::answer] takes: a private key, an IV and the new device's token.
pub const ANSWER_RANDOM: usize = 32 + IV_BYTES + 32;
const NOT_A_CODE: &str = "This isn't an Artha code. On the other device open your sync Worker's address and scan the code it shows";
const UNREADABLE: &str = "The answer from your phone cannot be read. Try again";

/// What a linked device keeps: the shared sync key and its own token for the Worker.
#[derive(Debug, PartialEq, Eq)]
pub struct Linked {
    pub secret: String,
    pub token: String,
}

/// The new device's side: the QR code it shows, and the key that opens the answer.
pub struct Offer {
    pub id: String,
    pub host: String,
    pub name: String,
    key: SecretKey,
}

impl Offer {
    pub fn new(host: &str, name: &str, random: &[u8]) -> Result<Offer, String> {
        let random: &[u8; OFFER_RANDOM] = random
            .try_into()
            .map_err(|_| "Linking needs more random bytes")?;
        // Fails about once in 2^128 tries; the caller can draw again.
        let key = SecretKey::from_slice(&random[..32]).map_err(|_| "Try again")?;
        Ok(Offer {
            id: URL_SAFE_NO_PAD.encode(&random[32..]),
            host: host.to_string(),
            name: clean(name),
            key,
        })
    }

    /// The text in the QR code.
    pub fn code(&self) -> String {
        format!(
            "{PREFIX}h={}&i={}&k={}&n={}",
            escape(&self.host),
            self.id,
            URL_SAFE_NO_PAD.encode(self.key.public_key().to_encoded_point(false).as_bytes()),
            escape(&self.name),
        )
    }

    pub fn open(&self, reply: &str) -> Result<Linked, String> {
        let reply: Value = serde_json::from_str(reply).map_err(|_| UNREADABLE)?;
        let theirs = reply["k"].as_str().and_then(public_key).ok_or(UNREADABLE)?;
        let sealed = reply["data"]
            .as_str()
            .and_then(|d| STANDARD.decode(d).ok())
            .filter(|d| d.len() > IV_BYTES)
            .ok_or(UNREADABLE)?;
        let plain = cipher(&self.key, &theirs, &self.id)
            .decrypt(
                Nonce::from_slice(&sealed[..IV_BYTES]),
                Payload {
                    msg: &sealed[IV_BYTES..],
                    aad: self.id.as_bytes(),
                },
            )
            .map_err(|_| UNREADABLE)?;
        let body: Value = serde_json::from_slice(&plain).map_err(|_| UNREADABLE)?;
        let secret = body["secret"]
            .as_str()
            .filter(|s| SyncKey::new(s).is_ok())
            .ok_or(UNREADABLE)?;
        let token = body["token"]
            .as_str()
            .filter(|t| is_token(t))
            .ok_or(UNREADABLE)?;
        Ok(Linked {
            secret: secret.to_string(),
            token: token.to_string(),
        })
    }
}

/// A code read by the phone that does the linking.
#[derive(Debug)]
pub struct Scanned {
    pub host: String,
    pub id: String,
    pub name: String,
    key: PublicKey,
}

/// What the linking phone sends the Worker: the sealed [reply] and the new token's hash.
pub struct Answer {
    pub reply: String,
    pub token_hash: String,
}

pub fn scan(code: &str) -> Result<Scanned, String> {
    let query = code.trim().strip_prefix(PREFIX).ok_or(NOT_A_CODE)?;
    let (mut host, mut id, mut key, mut name) = (None, None, None, None);
    for pair in query.split('&') {
        let (field, value) = pair.split_once('=').unwrap_or((pair, ""));
        let value = unescape(value).ok_or(NOT_A_CODE)?;
        match field {
            "h" => host = Some(value),
            "i" => id = Some(value),
            "k" => key = Some(value),
            "n" => name = Some(value),
            _ => {}
        }
    }
    let id = id
        .filter(|i| i.len() == 22 && URL_SAFE_NO_PAD.decode(i).is_ok())
        .ok_or(NOT_A_CODE)?;
    Ok(Scanned {
        host: host.filter(|h| !h.is_empty()).ok_or(NOT_A_CODE)?,
        key: key.as_deref().and_then(public_key).ok_or(NOT_A_CODE)?,
        name: clean(&name.unwrap_or_default()),
        id,
    })
}

impl Scanned {
    pub fn answer(&self, secret: &str, random: &[u8]) -> Result<Answer, String> {
        let random: &[u8; ANSWER_RANDOM] = random
            .try_into()
            .map_err(|_| "Linking needs more random bytes")?;
        SyncKey::new(secret)?;
        let mine = SecretKey::from_slice(&random[..32]).map_err(|_| "Try again")?;
        let iv = &random[32..32 + IV_BYTES];
        let token = URL_SAFE_NO_PAD.encode(&random[32 + IV_BYTES..]);
        let plain = json!({ "secret": secret, "token": token }).to_string();
        let sealed = cipher(&mine, &self.key, &self.id)
            .encrypt(
                Nonce::from_slice(iv),
                Payload {
                    msg: plain.as_bytes(),
                    aad: self.id.as_bytes(),
                },
            )
            .expect("AES-GCM seals any message");
        let reply = json!({
            "k": URL_SAFE_NO_PAD.encode(mine.public_key().to_encoded_point(false).as_bytes()),
            "data": STANDARD.encode([iv, &sealed].concat()),
        });
        Ok(Answer {
            reply: reply.to_string(),
            token_hash: token_hash(&token),
        })
    }
}

/// How the Worker stores a token: SHA-256 in hex.
pub fn token_hash(token: &str) -> String {
    Sha256::digest(token.as_bytes())
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

fn is_token(token: &str) -> bool {
    token.len() == 43
        && token
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn public_key(text: &str) -> Option<PublicKey> {
    PublicKey::from_sec1_bytes(&URL_SAFE_NO_PAD.decode(text).ok()?).ok()
}

/// Both sides reach the same key from their own private key and the other's public key.
fn cipher(mine: &SecretKey, theirs: &PublicKey, id: &str) -> Aes256Gcm {
    let shared = ecdh::diffie_hellman(mine.to_nonzero_scalar(), theirs.as_affine());
    Aes256Gcm::new_from_slice(&hmac(
        shared.raw_secret_bytes(),
        &format!("artha-link/v1:{id}"),
    ))
    .expect("32-byte key")
}

/// At most [NAME_CHARS] UTF-16 units, the way the Worker counts.
fn clean(name: &str) -> String {
    let name: String = name.chars().filter(|c| !c.is_control()).collect();
    let mut units = 0;
    let name: String = name
        .trim()
        .chars()
        .take_while(|c| {
            units += c.len_utf16();
            units <= NAME_CHARS
        })
        .collect();
    if name.trim().is_empty() {
        "New device".into()
    } else {
        name.trim().to_string()
    }
}

/// Percent-encodes all but unreserved characters, so `+` and spaces read the same everywhere.
fn escape(text: &str) -> String {
    text.bytes()
        .map(|b| {
            if b.is_ascii_alphanumeric() || b"-._~".contains(&b) {
                (b as char).to_string()
            } else {
                format!("%{b:02X}")
            }
        })
        .collect()
}

fn unescape(text: &str) -> Option<String> {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            let hex = text
                .get(i + 1..i + 3)
                .filter(|h| h.bytes().all(|b| b.is_ascii_hexdigit()))?;
            out.push(u8::from_str_radix(hex, 16).ok()?);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

/// The QR code as an SVG drawing.
pub fn qr_svg(text: &str) -> String {
    use qrcode::render::svg;
    qrcode::QrCode::with_error_correction_level(text, qrcode::EcLevel::M)
        .expect("a link code fits in a QR code")
        .render::<svg::Color>()
        .min_dimensions(232, 232)
        .dark_color(svg::Color("#000000"))
        .light_color(svg::Color("#ffffff"))
        .build()
}

#[cfg(test)]
mod tests {
    use super::*;

    const SECRET: &str = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";

    fn bytes(seed: u8, n: usize) -> Vec<u8> {
        (0..n)
            .map(|i| seed.wrapping_add(i as u8).wrapping_mul(7))
            .collect()
    }

    #[test]
    fn a_scanned_code_links_only_the_device_that_showed_it() {
        let offer = Offer::new(
            "artha-sync.you.workers.dev",
            "Chrome on Mac & co+",
            &bytes(1, OFFER_RANDOM),
        )
        .unwrap();
        let scanned = scan(&offer.code()).unwrap();
        assert_eq!(
            (
                scanned.host.as_str(),
                scanned.name.as_str(),
                scanned.id.as_str()
            ),
            (
                "artha-sync.you.workers.dev",
                "Chrome on Mac & co+",
                offer.id.as_str()
            )
        );

        let answer = scanned.answer(SECRET, &bytes(9, ANSWER_RANDOM)).unwrap();
        let linked = offer.open(&answer.reply).unwrap();
        assert_eq!(linked.secret, SECRET);
        assert_eq!(token_hash(&linked.token), answer.token_hash);

        // Someone who photographed the code has the public key and id, but not the private key.
        let onlooker = Offer {
            key: SecretKey::from_slice(&bytes(5, 32)).unwrap(),
            ..Offer::new("x.dev", "", &bytes(1, OFFER_RANDOM)).unwrap()
        };
        assert_eq!(onlooker.open(&answer.reply), Err(UNREADABLE.into()));
        assert!(!answer.reply.contains(&linked.token) && !answer.reply.contains(SECRET));
    }

    #[test]
    fn other_codes_are_refused() {
        for code in [
            "https://example.com",
            "artha://link?h=a.dev&i=short&k=AAAA&n=x",
            "artha://link?h=&i=AAAAAAAAAAAAAAAAAAAAAA&k=AAAA",
        ] {
            assert_eq!(scan(code).unwrap_err(), NOT_A_CODE, "{code}");
        }
        assert!(qr_svg("artha://link?h=a.dev").starts_with("<?xml"));
        assert_eq!(clean(&"😀".repeat(40)).encode_utf16().count(), 60);
        assert_eq!(clean(" \u{7}  "), "New device");
    }
}
