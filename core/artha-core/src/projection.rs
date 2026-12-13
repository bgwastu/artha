//! The payment list as the app shows it: merged rows with the user's edits applied. Port of
//! `SpendingProjector.project`.

use std::collections::{BTreeMap, HashMap};

use serde_json::Value;

use crate::analysis::{Snapshot, INTEREST_INCOME_CATEGORY};
use crate::json;
use crate::model::{Provider, Transaction, TransactionType};
use crate::observations;
use crate::reconcile;

pub struct Projection {
    pub transactions: Vec<Transaction>,
    /// Source rows per provider, revisions excluded.
    pub provider_counts: BTreeMap<Provider, usize>,
}

/// Merged rows; matching depends only on source facts, so callers can keep this between edits.
pub fn merge(raw: &[Transaction]) -> Result<Vec<Transaction>, String> {
    Ok(reconcile::reconcile_ledger(&observations::resolve(raw)?))
}

/// Every key the user's edits may be stored under for [tx]: its own, its source's, and each merged record's.
fn aliases(tx: &Transaction) -> Vec<String> {
    let mut keys = vec![tx.key(), tx.source_key()];
    if let Some(groups) = json::parse_object(&tx.raw_payload)
        .as_ref()
        .and_then(|p| json::opt_array(p, "groupedTransactions"))
    {
        for group in groups.iter().filter_map(Value::as_object) {
            keys.push(format!(
                "{}:{}",
                json::opt_string(group, "provider"),
                json::opt_string(group, "providerTransactionId")
            ));
        }
    }
    let mut seen = std::collections::HashSet::new();
    keys.retain(|k| seen.insert(k.clone()));
    keys
}

/// Bank interest is always interest income; there is nothing for a model or the user to decide.
fn interest_category(tx: &Transaction) -> Option<String> {
    let code = json::parse_object(&tx.raw_payload)
        .map(|p| json::opt_string(&p, "code"))
        .unwrap_or_default();
    (code == "ISC99").then(|| INTEREST_INCOME_CATEGORY.to_string())
}

/// [merged] rows with [s]'s notes, categories and types.
pub fn edit(merged: &[Transaction], s: &Snapshot) -> Vec<Transaction> {
    let by_key: HashMap<String, Vec<String>> =
        merged.iter().map(|tx| (tx.key(), aliases(tx))).collect();
    merged
        .iter()
        .map(|tx| {
            let key = tx.key();
            let keys = by_key.get(&key).map(Vec::as_slice).unwrap_or_default();
            let note_key = if s.updated_at.contains_key(&format!("note:{key}")) {
                Some(key.as_str())
            } else {
                keys.iter()
                    .map(String::as_str)
                    .find(|k| s.user_notes.contains_key(*k))
            };
            let manual = keys
                .iter()
                .map(String::as_str)
                .find(|k| s.manual_categories.contains(*k));
            let category_key = manual.or_else(|| {
                keys.iter()
                    .map(String::as_str)
                    .find(|k| s.category(k).is_some())
            });
            let type_override = std::iter::once(key.as_str())
                .chain(keys.iter().map(String::as_str))
                .find_map(|k| s.type_overrides.get(k))
                .and_then(|name| TransactionType::from_name(name));
            Transaction {
                user_note: note_key.and_then(|k| s.user_notes.get(k)).cloned(),
                type_override,
                category: category_key
                    .and_then(|k| s.categories.get(k))
                    .cloned()
                    .or_else(|| interest_category(tx)),
                classification_is_manual: manual.is_some(),
                ai_reasoning: Some(
                    category_key
                        .and_then(|k| s.reasons.get(k))
                        .cloned()
                        .unwrap_or_default(),
                ),
                ..tx.clone()
            }
        })
        .collect()
}

/// Source rows per provider, revisions excluded.
pub fn provider_counts(raw: &[Transaction]) -> BTreeMap<Provider, usize> {
    let mut counts = BTreeMap::new();
    for tx in raw.iter().filter(|t| !observations::is_observation(t)) {
        *counts.entry(tx.provider).or_insert(0) += 1;
    }
    counts
}

pub fn project(raw: &[Transaction], s: &Snapshot) -> Result<Projection, String> {
    Ok(Projection {
        transactions: edit(&merge(raw)?, s),
        provider_counts: provider_counts(raw),
    })
}
