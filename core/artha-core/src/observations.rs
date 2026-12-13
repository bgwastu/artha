//! Immutable import revisions: a newer reading of a wallet payment replaces how it is shown, never its
//! original ledger row. Port of `ProviderObservations`.

use std::collections::HashMap;

use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::json::{self, Obj};
use crate::model::{Direction, Money, Pocket, Provider, Transaction};

const PREFIX: &str = "artha:observation:";
const ORIGIN: &str = "artha-provider-observation";

pub fn is_observation(tx: &Transaction) -> bool {
    tx.provider_transaction_id.starts_with(PREFIX)
}

fn encode(tx: &Transaction) -> Obj {
    let value = json!({
        "provider": tx.provider.name(),
        "providerTransactionId": tx.provider_transaction_id,
        "direction": tx.direction.name(),
        "amountMinor": tx.money.amount_minor,
        "currencyCode": tx.money.currency,
        "occurredAtEpochMillis": tx.occurred_at,
        "description": tx.description,
        "rawPayload": tx.raw_payload,
        "pocketId": tx.pocket.as_ref().map(|p| p.id.clone()),
        "pocketName": tx.pocket.as_ref().map(|p| p.name.clone()),
        "isQris": tx.is_qris,
        "cardLast4": tx.card_last4,
    });
    match value {
        Value::Object(o) => o,
        _ => unreachable!(),
    }
}

fn decode(object: &Obj) -> Option<Transaction> {
    let payload = json::get_string(object, "rawPayload")?;
    json::parse_object(&payload)?;
    let pocket = if json::is_null(object, "pocketId") {
        None
    } else {
        Some(
            Pocket::new(
                json::get_string(object, "pocketId")?,
                json::get_string(object, "pocketName")?,
            )
            .ok()?,
        )
    };
    let mut tx = Transaction::new(
        Provider::from_name(&json::get_string(object, "provider")?)?,
        json::get_string(object, "providerTransactionId")?,
        Direction::from_name(&json::get_string(object, "direction")?)?,
        Money::new(
            json::get_long(object, "amountMinor")?,
            json::get_string(object, "currencyCode")?,
        )
        .ok()?,
        json::get_long(object, "occurredAtEpochMillis")?,
        json::get_string(object, "description")?,
        payload,
        pocket,
    )
    .ok()?;
    tx.is_qris = json::get_bool(object, "isQris")?;
    tx.card_last4 = if json::is_null(object, "cardLast4") {
        None
    } else {
        Some(json::get_string(object, "cardLast4")?)
    };
    Some(tx)
}

fn fingerprint(tx: &Transaction) -> Option<String> {
    let mut object = encode(tx);
    object.insert(
        "rawPayload".into(),
        Value::Object(json::parse_object(&tx.raw_payload)?),
    );
    let digest = Sha256::digest(json::canonical_decimal(&Value::Object(object)).as_bytes());
    Some(hex(&digest))
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn eligible(tx: &Transaction) -> bool {
    if tx.provider == Provider::Jago || is_observation(tx) {
        return false;
    }
    let Some(raw) = json::parse_object(&tx.raw_payload) else {
        return false;
    };
    let origin = json::opt_string(&raw, "origin");
    let evidence = json::opt_string(&raw, "paymentEvidence");
    match tx.provider {
        Provider::Shopee => {
            ([
                "shopee-order-api",
                "shopeefood-order-api",
                "shopee-digital-api",
            ]
            .contains(&origin.as_str())
                && json::opt_bool(&raw, "paymentDetailVerified"))
                || (origin == "shopee-refund-api"
                    && json::opt_bool(&raw, "verifiedRefund")
                    && json::opt_long(&raw, "sourceRefundStatus", 0) == 5)
        }
        Provider::Gojek => {
            origin == "gopay-order-history"
                && ["settled-wallet-history", "gopay-screen"].contains(&evidence.as_str())
        }
        Provider::Grab => {
            ["grab-wallet-api", "grab-rides-api"].contains(&origin.as_str())
                && (evidence == "settled-charge-history"
                    || json::opt_bool(&raw, "paymentDetailVerified"))
        }
        Provider::Jago => false,
    }
}

struct Revision {
    transaction: Transaction,
    time: i64,
}

fn revision(record: &Transaction) -> Result<Revision, String> {
    let invalid = || "Unreadable provider observation".to_string();
    if record.provider == Provider::Jago {
        return Err("Provider observations cannot replace bank facts".into());
    }
    let raw = json::parse_object(&record.raw_payload).ok_or_else(invalid)?;
    if json::get_string(&raw, "origin").as_deref() != Some(ORIGIN) {
        return Err(invalid());
    }
    let time = json::get_long(&raw, "observedAtEpochMillis")
        .filter(|t| (1..=4_102_444_800_000).contains(t))
        .ok_or_else(invalid)?;
    let tx = json::opt_object(&raw, "transaction")
        .and_then(decode)
        .ok_or_else(invalid)?;
    if tx.provider != record.provider || !eligible(&tx) {
        return Err("Unsupported provider observation".into());
    }
    let hash = fingerprint(&tx).ok_or_else(invalid)?;
    if record.provider_transaction_id
        != format!("{PREFIX}{}:{time}:{hash}", tx.provider_transaction_id)
    {
        return Err("Invalid provider observation identity".into());
    }
    if record.money != tx.money
        || record.direction != tx.direction
        || record.occurred_at != tx.occurred_at
        || record.description != tx.description
    {
        return Err(invalid());
    }
    Ok(Revision {
        transaction: tx,
        time,
    })
}

/// Fails when [record] claims to be a revision but cannot be read.
pub fn require_readable(record: &Transaction) -> Result<(), String> {
    revision(record).map(|_| ())
}

/// Each original row, replaced by its newest revision; revision rows themselves are dropped.
pub fn resolve(records: &[Transaction]) -> Result<Vec<Transaction>, String> {
    let mut newest: HashMap<String, (i64, String, Transaction)> = HashMap::new();
    for record in records.iter().filter(|r| is_observation(r)) {
        let revision = revision(record)?;
        let original = revision.transaction.key();
        let key = record.key();
        // The newest observation wins; on a tie the first one seen stays, as `maxWith` keeps it.
        let replace = newest.get(&original).is_none_or(|(time, seen, _)| {
            revision.time > *time
                || (revision.time == *time && json::compare_utf16(&key, seen).is_gt())
        });
        if replace {
            newest.insert(original, (revision.time, key, revision.transaction));
        }
    }
    Ok(records
        .iter()
        .filter(|r| !is_observation(r))
        .map(|original| {
            newest
                .get(&original.key())
                .map(|(_, _, tx)| tx.clone())
                .unwrap_or_else(|| original.clone())
        })
        .collect())
}
