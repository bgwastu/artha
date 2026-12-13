//! Which payments wait for the user, and a month by merchant. Port of `attentionSource`,
//! `CategoryReviewLogic` and `MerchantMemory.displayMerchant`.

use indexmap::{IndexMap, IndexSet};
use serde_json::{json, Value};

use crate::analysis::{
    self, Snapshot, AI_REASON_PREFIX, MERCHANT_REASON_PREFIX, TRUSTED_ABOVE_PERCENT,
};
use crate::json;
use crate::model::{Money, Transaction, TransactionType};
use crate::text;
use crate::view::{self, is_space};

/// A name for the merchant that stays the same across its payments, if the source says one.
pub fn merchant(tx: &Transaction) -> Option<String> {
    let payload = json::parse_object(&tx.raw_payload);
    let field = |name: &str| {
        payload
            .as_ref()
            .map(|p| view::opt_text(p, name))
            .filter(|v| !text::is_blank(v))
    };
    let qris = tx.is_qris
        || payload
            .as_ref()
            .is_some_and(|p| json::opt_bool(p, "isQris"));
    let raw = field("merchantName")
        .or_else(|| qris.then(|| field("localized")).flatten())
        .or_else(|| field("counterpart"))
        .or_else(|| field("shopName"))
        .or_else(|| field("restaurantName"))
        .unwrap_or_else(|| tx.description.clone());
    let cleaned = clean(&view::usable_merchant(&raw)?);
    cleaned
        .chars()
        .any(char::is_alphanumeric)
        .then_some(cleaned)
}

fn clean(raw: &str) -> String {
    let mut text = text::trim(&view::strip_reversal_markers(raw)).to_string();
    if text.to_ascii_lowercase().starts_with("qris") {
        let rest = text[4..].trim_start_matches(is_space);
        let rest = rest.strip_prefix(['-', ':']).unwrap_or(rest);
        text = text::trim(rest).to_string();
    }
    text = text::trim(view::strip_qris_suffix(&text)).to_string();

    let parts = dashed(&text);
    if parts.len() >= 2 {
        let platform = ["gofood", "grabfood", "shopeefood"]
            .iter()
            .any(|p| text::equals_ignore_case(parts[0], p));
        if platform {
            text = parts[1].to_string();
        } else if parts[0].chars().count() >= 2 {
            text = parts[0].to_string();
        }
    }

    // A terminal number such as " JAK0922". ASCII lowercasing keeps the byte offsets.
    let kept = view::strip_terminal_number(&text.to_ascii_lowercase()).len();
    text.truncate(kept);
    let text = text
        .split(is_space)
        .filter(|w| !w.is_empty())
        .collect::<Vec<_>>()
        .join(" ");

    if text.chars().count() > 3
        && text == text.to_uppercase()
        && text.chars().any(char::is_alphabetic)
    {
        text.to_lowercase()
            .split(' ')
            .map(view::title_word)
            .collect::<Vec<_>>()
            .join(" ")
    } else {
        text
    }
}

/// Splits on `\s+-\s+`, dropping blank parts.
fn dashed(text: &str) -> Vec<&str> {
    let mut parts = Vec::new();
    let mut rest = text;
    while let Some((at, _)) = rest
        .match_indices('-')
        .find(|&(at, _)| rest[..at].ends_with(is_space) && rest[at + 1..].starts_with(is_space))
    {
        parts.push(&rest[..at]);
        rest = rest[at + 1..].trim_start_matches(is_space);
    }
    parts.push(rest);
    parts
        .into_iter()
        .map(text::trim)
        .filter(|p| !text::is_blank(p))
        .collect()
}

/// `transactionMerchant`: the name the review shows.
fn name(tx: &Transaction, merchant: Option<String>) -> String {
    merchant.unwrap_or_else(|| {
        let line = text::or_if_blank(text::trim(&view::title(tx)).to_string(), || {
            text::trim(&tx.description).to_string()
        });
        text::or_if_blank(line, || "Payment".into())
    })
}

/// `txMerchantKey`: what groups payments of one merchant.
fn group_key(tx: &Transaction, merchant: Option<&String>) -> String {
    match merchant {
        Some(m) => text::trim(&text::lower(m)).to_string(),
        None => text::or_if_blank(
            text::trim(&text::lower(&tx.description)).to_string(),
            || tx.key(),
        ),
    }
}

fn category<'a>(tx: &'a Transaction, s: &'a Snapshot) -> Option<&'a str> {
    s.categories
        .get(&tx.key())
        .or(tx.category.as_ref())
        .map(String::as_str)
}

/// A category worth offering: set and not blank.
fn used<'a>(tx: &'a Transaction, s: &'a Snapshot) -> Option<&'a str> {
    category(tx, s)
        .map(text::trim)
        .filter(|c| !text::is_blank(c))
}

/// The AI was 90% sure or less, or gave up.
fn needs_review(tx: &Transaction, s: &Snapshot) -> bool {
    let key = tx.key();
    tx.is_expense()
        && !tx.classification_is_manual
        && !s.manual_categories.contains(&key)
        && s.ai_records.get(&key).is_some_and(|r| {
            r.failure.is_some() || r.confidence.is_some_and(|c| c <= TRUSTED_ABOVE_PERCENT)
        })
}

fn unprefixed(reason: &str) -> Option<&str> {
    reason
        .strip_prefix(AI_REASON_PREFIX)
        .or_else(|| reason.strip_prefix(MERCHANT_REASON_PREFIX))
}

fn why(tx: &Transaction, s: &Snapshot) -> Option<String> {
    let key = tx.key();
    if let Some(failure) = s.ai_records.get(&key).and_then(|r| r.failure.as_ref()) {
        return Some(text::or_if_blank(failure.clone(), || {
            "AI couldn't categorize".into()
        }));
    }
    s.reasons
        .get(&key)
        .and_then(|r| unprefixed(r))
        .or_else(|| tx.ai_reasoning.as_ref().map(|r| unprefixed(r).unwrap_or(r)))
        .map(text::trim)
        .filter(|r| !text::is_blank(r))
        .map(str::to_string)
}

/// Most used first; ties by name.
fn most_used<'a>(categories: impl Iterator<Item = &'a str>) -> Vec<&'a str> {
    let mut counts = IndexMap::<&str, usize>::new();
    for c in categories {
        *counts.entry(c).or_insert(0) += 1;
    }
    counts.sort_by(|a, x, b, y| y.cmp(x).then(a.cmp(b)));
    counts.into_keys().collect()
}

fn in_month(tx: &Transaction, month: &str) -> bool {
    view::iso_day(tx.occurred_at).starts_with(month)
}

/// One month's payments to look at, newest first, each with what the one-by-one review offers.
/// `previous` is the label as it is now, which "restore" puts back.
pub fn queue(transactions: &[Transaction], s: &Snapshot, month: &str) -> Value {
    let rows: Vec<(&Transaction, Option<String>)> = transactions
        .iter()
        .filter(|t| t.is_confirmed)
        .map(|t| (t, merchant(t)))
        .collect();
    let mut peers = IndexMap::<String, Vec<&Transaction>>::new();
    for (tx, merchant) in &rows {
        peers
            .entry(group_key(tx, merchant.as_ref()))
            .or_default()
            .push(tx);
    }
    let mut waiting: Vec<&(&Transaction, Option<String>)> = rows
        .iter()
        .filter(|(t, _)| in_month(t, month) && needs_review(t, s))
        .collect();
    waiting.sort_by_cached_key(|(t, _)| std::cmp::Reverse((t.occurred_at, t.key())));
    let overall = most_used(rows.iter().filter_map(|(t, _)| used(t, s)));
    let keys: Vec<String> = waiting
        .iter()
        .map(|(t, m)| group_key(t, m.as_ref()))
        .collect();
    waiting
        .iter()
        .zip(&keys)
        .map(|((tx, merchant), group)| {
            let key = tx.key();
            let suggested = category(tx, s).unwrap_or_default();
            let own = s.categories_for(tx.tx_type());
            let from_peers = most_used(
                peers[group]
                    .iter()
                    .filter(|p| p.key() != key)
                    .filter_map(|p| used(p, s))
                    .filter(|&c| c != suggested),
            );
            let habits = overall
                .iter()
                .copied()
                .filter(|c| own.iter().any(|o| o == c))
                .chain(
                    own.iter()
                        .map(String::as_str)
                        .filter(|c| !overall.contains(c)),
                )
                .filter(|&c| c != suggested);
            let alternatives: IndexSet<&str> = from_peers.into_iter().chain(habits).collect();
            json!({
                "key": key,
                "merchant": name(tx, merchant.clone()),
                "category": suggested,
                "confidence": s.ai_records.get(&key).and_then(|r| r.confidence),
                "reason": why(tx, s),
                "alternatives": alternatives.into_iter().take(2).collect::<Vec<_>>(),
                "similar": waiting.iter().zip(&keys).filter(|((t, _), k)| *k == group && t.key() != key).map(|((t, _), _)| t.key()).collect::<Vec<_>>(),
                "previous": analysis::find(s, &format!("cat:{key}")).map_or_else(|| r#"{"manual":false}"#.into(), |item| json::write_object(&item.body)),
            })
        })
        .collect()
}

/// One month by merchant, largest first, with the categories offered as one-tap chips.
pub fn groups(
    transactions: &[Transaction],
    s: &Snapshot,
    month: &str,
    kind: TransactionType,
) -> Value {
    let rows: Vec<&Transaction> = transactions
        .iter()
        .filter(|t| t.is_confirmed && t.tx_type() == kind)
        .collect();
    let own = s.categories_for(kind);
    let mut counts = IndexMap::<&str, usize>::new();
    for c in rows.iter().filter_map(|t| category(t, s)) {
        if own.iter().any(|o| o == c) {
            *counts.entry(c).or_insert(0) += 1;
        }
    }
    // A stable sort, so equally used categories stay in the order they were met.
    counts.sort_by(|_, x, _, y| y.cmp(x));
    let chips: IndexSet<&str> = counts
        .into_keys()
        .chain(own.iter().map(String::as_str))
        .collect();

    let mut merchants = IndexMap::<String, (String, Vec<&Transaction>)>::new();
    for tx in rows
        .into_iter()
        .filter(|t| t.money.currency == "IDR" && in_month(t, month))
    {
        let found = merchant(tx);
        merchants
            .entry(group_key(tx, found.as_ref()))
            .or_insert_with(|| (name(tx, found), Vec::new()))
            .1
            .push(tx);
    }
    let mut groups: Vec<(i64, Value)> = merchants
        .into_iter()
        .map(|(id, (name, mut txs))| {
            txs.sort_by_key(|t| std::cmp::Reverse(t.occurred_at));
            let categories: IndexSet<Option<&str>> = txs.iter().map(|t| category(t, s)).collect();
            let total: i64 = txs.iter().map(|t| t.money.amount_minor).sum();
            let group = json!({
                "id": id,
                "merchant": name,
                "keys": txs.iter().map(|t| t.key()).collect::<Vec<_>>(),
                "total": view::money(&Money { amount_minor: total, currency: "IDR".into() }),
                "totalMinor": total,
                "category": categories.first().copied().flatten().filter(|_| categories.len() == 1),
                "mixed": categories.len() > 1,
            });
            (total, group)
        })
        .collect();
    groups.sort_by_key(|&(total, _)| std::cmp::Reverse(total));
    json!({
        "chips": chips.into_iter().take(4).collect::<Vec<_>>(),
        "groups": groups.into_iter().map(|(_, g)| g).collect::<Vec<_>>(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::{Direction, Provider};

    fn tx(description: &str, payload: &str) -> Transaction {
        Transaction::new(
            Provider::Jago,
            "1".into(),
            Direction::Debit,
            Money::new(100, "IDR".into()).unwrap(),
            0,
            description.into(),
            payload.into(),
            None,
        )
        .unwrap()
    }

    #[test]
    fn merchants_read_like_the_app() {
        let cases = [
            (
                r#"{"merchantName":"CIRCLE K - JAK0922 - QRIS"}"#,
                Some("Circle K"),
            ),
            (
                r#"{"merchantName":"GoFood - Warung Sate - 12"}"#,
                Some("Warung Sate"),
            ),
            (
                r#"{"merchantName":"QRIS: Kopi  Tuku ab123 (Reversed)"}"#,
                Some("Kopi Tuku"),
            ),
            (r#"{"merchantName":null,"counterpart":"PLN"}"#, Some("PLN")),
            (r#"{"merchantName":"GoPay"}"#, None),
            (r#"{"counterpart":"•• 1234"}"#, None),
        ];
        for (payload, expected) in cases {
            assert_eq!(
                merchant(&tx("x", payload)).as_deref(),
                expected,
                "{payload}"
            );
        }
    }
}
