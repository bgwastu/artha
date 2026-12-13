//! End-to-end encrypted sync records: the shared key, the device link, and the item formats. Port of
//! `SyncKey`, `SyncLink`, `LedgerItems` and `SyncEngine.open`. The Worker only ever sees the token, keyed
//! record names and sealed bodies.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use base64::alphabet;
use base64::engine::general_purpose::{GeneralPurpose, GeneralPurposeConfig, URL_SAFE_NO_PAD};
use base64::engine::{DecodePaddingMode, Engine};
use hmac::{Hmac, Mac};
use serde_json::{json, Value};
use sha2::Sha256;

use crate::analysis::SyncItem;
use crate::json::{self, Obj};
use crate::model::{Direction, Money, Pocket, Provider, Transaction};
use crate::observations;
use crate::text;

const KEY_BYTES: usize = 32;
pub const IV_BYTES: usize = 12;
const LEDGER_PREFIX: &str = "tx:";

/// Java's `Base64` decoders: padding optional, unused bits ignored.
const LENIENT: GeneralPurposeConfig = GeneralPurposeConfig::new()
    .with_decode_padding_mode(DecodePaddingMode::Indifferent)
    .with_decode_allow_trailing_bits(true);
const URL_DECODER: GeneralPurpose = GeneralPurpose::new(&alphabet::URL_SAFE, LENIENT);
const DECODER: GeneralPurpose = GeneralPurpose::new(&alphabet::STANDARD, LENIENT);
const ENCODER: GeneralPurpose = base64::engine::general_purpose::STANDARD;

pub(crate) fn hmac(key: &[u8], text: &str) -> [u8; 32] {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("HMAC takes any key length");
    mac.update(text.as_bytes());
    mac.finalize().into_bytes().into()
}

/// The one random secret a person's devices share.
#[derive(Clone)]
pub struct SyncKey {
    token: String,
    data_key: [u8; 32],
    id_key: [u8; 32],
}

impl SyncKey {
    pub fn new(secret: &str) -> Result<SyncKey, String> {
        let bytes = URL_DECODER
            .decode(secret)
            .ok()
            .filter(|b| b.len() == KEY_BYTES)
            .ok_or("This device link is incomplete. Copy it again")?;
        Ok(SyncKey {
            token: URL_SAFE_NO_PAD.encode(hmac(&bytes, "artha-sync/auth")),
            data_key: hmac(&bytes, "artha-sync/data"),
            id_key: hmac(&bytes, "artha-sync/id"),
        })
    }

    /// What the Worker checks; it cannot read or forge records with it.
    pub fn token(&self) -> &str {
        &self.token
    }

    pub fn record_id(&self, local_id: &str) -> String {
        URL_SAFE_NO_PAD.encode(hmac(&self.id_key, local_id))
    }

    fn cipher(&self) -> Aes256Gcm {
        Aes256Gcm::new_from_slice(&self.data_key).expect("32-byte key")
    }

    /// [record_id] and [ts] are authenticated, so the server cannot move a body or change its age.
    /// [iv] must be fresh random bytes for every call.
    pub fn seal(&self, record_id: &str, ts: i64, text: &str, iv: [u8; IV_BYTES]) -> String {
        let aad = format!("{record_id}:{ts}");
        let sealed = self
            .cipher()
            .encrypt(
                Nonce::from_slice(&iv),
                Payload {
                    msg: text.as_bytes(),
                    aad: aad.as_bytes(),
                },
            )
            .expect("AES-GCM encrypts any message this size");
        ENCODER.encode([iv.as_slice(), &sealed].concat())
    }

    pub fn open(&self, record_id: &str, ts: i64, data: &str) -> Result<String, String> {
        let sealed = DECODER.decode(data).map_err(|_| "Unreadable record")?;
        if sealed.len() <= IV_BYTES {
            return Err("Unreadable record".into());
        }
        let aad = format!("{record_id}:{ts}");
        let plain = self
            .cipher()
            .decrypt(
                Nonce::from_slice(&sealed[..IV_BYTES]),
                Payload {
                    msg: &sealed[IV_BYTES..],
                    aad: aad.as_bytes(),
                },
            )
            .map_err(|_| "Unreadable record")?;
        Ok(String::from_utf8_lossy(&plain).into_owned())
    }
}

/// A Worker address, plus the sync key when it was copied from another device.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SyncLink {
    pub url: String,
    pub secret: Option<String>,
}

impl SyncLink {
    pub fn parse(input: &str) -> Result<SyncLink, String> {
        let text = text::trim(input);
        let address = text::before(text, "#").trim_end_matches('/');
        let address = address.strip_suffix("/sync").unwrap_or(address);
        let url = if address.contains("://") {
            address.to_string()
        } else {
            format!("https://{address}")
        };
        if !https_with_host(&url) {
            return Err("Enter your Worker's https address".into());
        }
        let secret = text
            .split_once('#')
            .map(|(_, s)| s)
            .filter(|s| !text::is_blank(s));
        if let Some(secret) = secret {
            SyncKey::new(secret)?;
        }
        Ok(SyncLink {
            url,
            secret: secret.map(str::to_string),
        })
    }
}

/// What `java.net.URI` must report for a link: scheme "https", a dotted host, and no query.
fn https_with_host(url: &str) -> bool {
    let Some(rest) = url.strip_prefix("https://") else {
        return false;
    };
    let legal = |c: char| {
        c.is_ascii_alphanumeric()
            || "-_.!~*'();/?:@&=+$,%[]".contains(c)
            || (!c.is_ascii() && !c.is_control() && !c.is_whitespace())
    };
    if !rest.chars().all(legal) || rest.contains('?') {
        return false;
    }
    let authority = rest.split('/').next().unwrap_or_default();
    let host_port = authority.rsplit_once('@').map_or(authority, |(_, h)| h);
    let host = match host_port.rsplit_once(':') {
        Some((host, port)) if port.chars().all(|c| c.is_ascii_digit()) => host,
        Some(_) => return false,
        None => host_port,
    };
    let labels: Vec<&str> = host.split('.').collect();
    let label_ok = |l: &&str| {
        !l.is_empty()
            && l.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
            && !l.starts_with('-')
            && !l.ends_with('-')
    };
    let top = labels
        .iter()
        .rev()
        .find(|l| !l.is_empty())
        .copied()
        .unwrap_or_default();
    let ipv4 = labels.len() == 4
        && labels
            .iter()
            .all(|l| !l.is_empty() && l.len() <= 3 && l.chars().all(|c| c.is_ascii_digit()));
    host.contains('.')
        && (ipv4
            || (labels[..labels.len() - 1].iter().all(label_ok)
                && (labels.last().is_some_and(|l| l.is_empty())
                    || label_ok(&labels[labels.len() - 1]))
                && top.starts_with(|c: char| c.is_ascii_alphabetic())))
}

/// A record as the Worker stores it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Record {
    pub id: String,
    pub ts: i64,
    pub data: String,
}

pub fn open_record(key: &SyncKey, record: &Record) -> Result<SyncItem, String> {
    let plain = json::parse_object(&key.open(&record.id, record.ts, &record.data)?)
        .ok_or("Unreadable record")?;
    let id = json::get_string(&plain, "id").ok_or("Unreadable record")?;
    if key.record_id(&id) != record.id {
        return Err("Record does not match its name".into());
    }
    let body = json::opt_object(&plain, "body")
        .ok_or("Unreadable record")?
        .clone();
    Ok(SyncItem {
        id,
        ts: record.ts,
        body,
    })
}

pub fn seal_item(key: &SyncKey, item: &SyncItem, iv: [u8; IV_BYTES]) -> Record {
    let id = key.record_id(&item.id);
    let text = json::write(&json!({ "id": item.id, "body": Value::Object(item.body.clone()) }));
    Record {
        data: key.seal(&id, item.ts, &text, iv),
        id,
        ts: item.ts,
    }
}

pub fn is_ledger(id: &str) -> bool {
    id.starts_with(LEDGER_PREFIX)
}

pub fn ledger_id(tx: &Transaction) -> String {
    format!(
        "{LEDGER_PREFIX}{}:{}",
        tx.provider.name(),
        tx.provider_transaction_id
    )
}

/// `LedgerItems.item`.
pub fn ledger_item(tx: &Transaction) -> SyncItem {
    let body = json!({
        "provider": tx.provider.name(),
        "providerTransactionId": tx.provider_transaction_id,
        "direction": tx.direction.name(),
        "amountMinor": tx.money.amount_minor,
        "currencyCode": tx.money.currency,
        "occurredAt": tx.occurred_at,
        "description": tx.description,
        "rawPayload": tx.raw_payload,
        "pocketId": tx.pocket.as_ref().map(|p| p.id.clone()),
        "pocketName": tx.pocket.as_ref().map(|p| p.name.clone()),
    });
    let Value::Object(body) = body else {
        unreachable!()
    };
    SyncItem {
        id: ledger_id(tx),
        ts: 0,
        body,
    }
}

/// `LedgerItems.transaction`, then read back as the phone's ledger stores it.
pub fn ledger_transaction(item: &SyncItem) -> Result<Transaction, String> {
    let unreadable = || "Unreadable payment".to_string();
    let body: &Obj = &item.body;
    let s = |name: &str| json::get_string(body, name).ok_or_else(unreadable);
    let raw_payload = s("rawPayload")?;
    json::parse_object(&raw_payload).ok_or_else(unreadable)?;
    let pocket = if json::is_null(body, "pocketId") {
        None
    } else {
        Some(Pocket::new(s("pocketId")?, s("pocketName")?)?)
    };
    let tx = Transaction::new(
        Provider::from_name(&s("provider")?).ok_or_else(unreadable)?,
        s("providerTransactionId")?,
        Direction::from_name(&s("direction")?).ok_or_else(unreadable)?,
        Money::new(
            json::get_long(body, "amountMinor").ok_or_else(unreadable)?,
            s("currencyCode")?,
        )?,
        json::get_long(body, "occurredAt").ok_or_else(unreadable)?,
        s("description")?,
        raw_payload,
        pocket,
    )?;
    if ledger_id(&tx) != item.id {
        return Err("Payment does not match its name".into());
    }
    // An invalid revision row would break every later read of the ledger.
    if observations::is_observation(&tx) {
        observations::require_readable(&tx)?;
    }
    Ok(tx.with_stored_flags())
}

/// The order the phone reads its ledger in: newest first, then provider and id.
pub fn ledger_order(rows: &mut [Transaction]) {
    rows.sort_by(|a, b| {
        b.occurred_at
            .cmp(&a.occurred_at)
            .then_with(|| a.provider.name().cmp(b.provider.name()))
            .then_with(|| a.provider_transaction_id.cmp(&b.provider_transaction_id))
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    const SECRET: &str = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";

    #[test]
    fn records_round_trip_and_bind_their_name() {
        let key = SyncKey::new(SECRET).unwrap();
        let item = SyncItem {
            id: "note:JAGO:1".into(),
            ts: 42,
            body: json::parse_object(r#"{"value":"a/b"}"#).unwrap(),
        };
        let record = seal_item(&key, &item, [7; IV_BYTES]);
        assert_eq!(open_record(&key, &record).unwrap(), item);
        assert!(open_record(
            &key,
            &Record {
                ts: 43,
                ..record.clone()
            }
        )
        .is_err());
        assert!(open_record(
            &key,
            &Record {
                id: key.record_id("note:JAGO:2"),
                ..record
            }
        )
        .is_err());
    }

    #[test]
    fn links_parse_like_the_phone() {
        let link =
            SyncLink::parse(&format!("  artha.example.workers.dev/sync/#{SECRET} ")).unwrap();
        assert_eq!(
            link,
            SyncLink {
                url: "https://artha.example.workers.dev".into(),
                secret: Some(SECRET.into())
            }
        );
        assert_eq!(SyncLink::parse("https://a.b.dev/").unwrap().secret, None);
        for bad in [
            "http://a.b.dev",
            "https://localhost",
            "https://a.b.dev?x=1",
            "https://a b.dev",
            "https://a.b.dev#short",
        ] {
            assert!(SyncLink::parse(bad).is_err(), "{bad}");
        }
    }
}
