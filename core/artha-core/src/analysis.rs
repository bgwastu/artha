//! The user's edits: notes, categories, type overrides, icons and category lists. Each synced item names one
//! field; the newer stamp wins. Port of `AnalysisSnapshot` and `AnalysisItems`.

use std::collections::{BTreeMap, BTreeSet};

use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::json::{self, Obj};
use crate::model::TransactionType;
use crate::observations::hex;
use crate::text;

pub const DEFAULT_EXPENSE_CATEGORIES: [&str; 10] = [
    "Groceries",
    "Dining Out",
    "Tech & Subscriptions",
    "Utilities & Bills",
    "Transport",
    "Medical & Health",
    "Shopping & Gear",
    "Personal Care",
    "Travel & Lodging",
    "Taxes & Admin",
];
pub const INTEREST_INCOME_CATEGORY: &str = "Interest & Returns";
pub const DEFAULT_INCOME_CATEGORIES: [&str; 6] = [
    "Salary",
    "Business",
    INTEREST_INCOME_CATEGORY,
    "Gifts",
    "Reimbursements",
    "Other Income",
];
/// Reasons the old local rules wrote; kept for recovery but no longer shown as a category.
const LOCAL_RULE_REASON: &str = "Local provider and merchant rule";
pub const AI_REASON_PREFIX: &str = "AI suggestion: ";
pub const MERCHANT_REASON_PREFIX: &str = "Same merchant: ";
/// An AI label this sure or less waits for the user.
pub const TRUSTED_ABOVE_PERCENT: i32 = 90;

/// One payment's AI state: the evidence it was labeled from, how sure the model was, or why it gave up.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct AiRecord {
    pub fingerprint: Option<String>,
    /// 0 to 100.
    pub confidence: Option<i32>,
    pub failure: Option<String>,
    /// The model said this merchant always means this category.
    pub merchant_consistent: bool,
}

impl AiRecord {
    pub fn to_json(&self) -> Value {
        let mut o = Obj::new();
        if let Some(f) = &self.fingerprint {
            o.insert("f".into(), f.clone().into());
        }
        if let Some(c) = self.confidence {
            o.insert("c".into(), c.into());
        }
        if let Some(e) = &self.failure {
            o.insert("e".into(), e.clone().into());
        }
        if self.merchant_consistent {
            o.insert("m".into(), true.into());
        }
        Value::Object(o)
    }

    pub fn from_json(o: &Obj) -> AiRecord {
        let text = |name: &str| Some(json::opt_string(o, name)).filter(|v| !text::is_blank(v));
        AiRecord {
            fingerprint: text("f"),
            confidence: o
                .contains_key("c")
                .then(|| json::opt_int(o, "c").clamp(0, 100)),
            failure: text("e"),
            merchant_consistent: json::opt_bool(o, "m"),
        }
    }

    fn is_empty(&self) -> bool {
        *self == AiRecord::default()
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Snapshot {
    pub user_notes: BTreeMap<String, String>,
    pub categories: BTreeMap<String, String>,
    pub reasons: BTreeMap<String, String>,
    pub knowledge: String,
    /// Expense categories, in the user's order.
    pub custom_categories: Vec<String>,
    pub income_categories: Vec<String>,
    /// Transaction key to [TransactionType] name.
    pub type_overrides: BTreeMap<String, String>,
    pub category_icons: BTreeMap<String, String>,
    pub updated_at: BTreeMap<String, i64>,
    pub deleted_categories: BTreeMap<String, i64>,
    pub manual_categories: BTreeSet<String>,
    pub ai_records: BTreeMap<String, AiRecord>,
}

impl Default for Snapshot {
    fn default() -> Snapshot {
        Snapshot {
            user_notes: BTreeMap::new(),
            categories: BTreeMap::new(),
            reasons: BTreeMap::new(),
            knowledge: String::new(),
            custom_categories: DEFAULT_EXPENSE_CATEGORIES
                .iter()
                .map(|c| c.to_string())
                .collect(),
            income_categories: DEFAULT_INCOME_CATEGORIES
                .iter()
                .map(|c| c.to_string())
                .collect(),
            type_overrides: BTreeMap::new(),
            category_icons: BTreeMap::new(),
            updated_at: BTreeMap::new(),
            deleted_categories: BTreeMap::new(),
            manual_categories: BTreeSet::new(),
            ai_records: BTreeMap::new(),
        }
    }
}

impl Snapshot {
    pub fn categories_for(&self, kind: TransactionType) -> &Vec<String> {
        if kind == TransactionType::Income {
            &self.income_categories
        } else {
            &self.custom_categories
        }
    }

    fn categories_for_mut(&mut self, kind: TransactionType) -> &mut Vec<String> {
        if kind == TransactionType::Income {
            &mut self.income_categories
        } else {
            &mut self.custom_categories
        }
    }

    /// `TransactionMetadata.category`: old rule output is not presented as a category.
    pub fn category(&self, key: &str) -> Option<&String> {
        let rule = !self.manual_categories.contains(key)
            && self
                .reasons
                .get(key)
                .is_some_and(|r| r.starts_with(LOCAL_RULE_REASON));
        self.categories.get(key).filter(|_| !rule)
    }
}

/// One syncable fact. [id] names it on every device; the newer [ts] wins.
#[derive(Clone, Debug, PartialEq)]
pub struct SyncItem {
    pub id: String,
    pub ts: i64,
    pub body: Obj,
}

impl SyncItem {
    pub fn hash(&self) -> String {
        hex(&Sha256::digest(
            json::canonical(&Value::Object(self.body.clone())).as_bytes(),
        ))
    }
}

const NOTE: &str = "note";
const LABEL: &str = "cat";
const TYPE: &str = "type";
const ICON: &str = "icon";
const KNOWLEDGE: &str = "knowledge";
const EXPENSE: &str = "expense";
const INCOME: &str = "income";
const INCOME_TOMBSTONE: &str = "income:";
/// Not an item id: the edit that puts an earlier label back.
const RESTORE: &str = "restore";

fn object(value: Value) -> Obj {
    match value {
        Value::Object(o) => o,
        _ => unreachable!("built as an object"),
    }
}

/// `id.substringAfter(':', "")`.
fn key_of(id: &str) -> &str {
    id.split_once(':').map_or("", |(_, key)| key)
}

/// One change made on this device, stamped as the phone stamps it so it wins over what this device has
/// seen. Field "note", "type" or "cat" changes the payment [key], and no value clears a note or a chosen
/// type. "expense" or "income" puts the category [key] in that list, or takes it out when there is no
/// value. "icon" sets the icon of the category [key], and no value puts the default back.
/// "knowledge" replaces the text the AI reads; its [key] is unused.
pub fn edit(
    s: &Snapshot,
    field: &str,
    key: &str,
    value: Option<&str>,
    now: i64,
) -> Result<SyncItem, String> {
    let value = value.map(text::trim).filter(|v| !v.is_empty());
    // Undo: a label read here earlier is put back as it was, the AI's suggestion included.
    let (field, body) = match (field, value) {
        (RESTORE, Some(label)) => (
            LABEL,
            serde_json::from_str::<Value>(label)
                .ok()
                .filter(|body| body["manual"].is_boolean())
                .ok_or("This change cannot be saved")?,
        ),
        (NOTE | KNOWLEDGE, v) => (field, json!({ "value": v })),
        (TYPE, v) if v.is_none_or(|v| TransactionType::from_name(v).is_some()) => {
            (field, json!({ "value": v }))
        }
        (LABEL, Some(category)) => (
            field,
            json!({ "category": category, "reason": "", "manual": true, "ai": null }),
        ),
        (ICON, v) if !text::is_blank(key) => (field, json!({ "value": v })),
        (EXPENSE | INCOME, v) if !text::is_blank(key) => (field, json!({ "present": v.is_some() })),
        _ => return Err("This change cannot be saved".into()),
    };
    let id = if field == KNOWLEDGE {
        field.to_string()
    } else {
        format!("{field}:{key}")
    };
    let ts = now.max(find(s, &id).map_or(0, |current| current.ts + 1));
    Ok(SyncItem {
        id,
        ts,
        body: object(body),
    })
}

/// The [edit]s that give a new install's category lists and icons back, as `(field, key, value)`.
/// A device that saw a default removed puts it back at the end of its list: sync carries no order.
pub fn reset_edits(s: &Snapshot) -> Vec<(&'static str, String, Option<String>)> {
    let mut edits = Vec::new();
    for (field, kind, defaults) in [
        (
            EXPENSE,
            TransactionType::Expense,
            &DEFAULT_EXPENSE_CATEGORIES[..],
        ),
        (
            INCOME,
            TransactionType::Income,
            &DEFAULT_INCOME_CATEGORIES[..],
        ),
    ] {
        let names = s.categories_for(kind);
        let added = names.iter().filter(|n| !defaults.contains(&n.as_str()));
        edits.extend(added.map(|n| (field, n.clone(), None)));
        let removed = defaults.iter().filter(|d| !names.iter().any(|n| n == *d));
        edits.extend(removed.map(|d| (field, d.to_string(), Some(d.to_string()))));
    }
    edits.extend(s.category_icons.keys().map(|n| (ICON, n.clone(), None)));
    edits
}

/// `JSONObject.text`: null when missing or JSON null, else the value's string form.
fn body_text(body: &Obj, name: &str) -> Option<String> {
    if json::is_null(body, name) {
        None
    } else {
        json::get_string(body, name)
    }
}

fn value_item(id: &str, value: Option<&String>, ts: Option<i64>) -> Option<SyncItem> {
    if value.is_none() && ts.is_none() {
        return None;
    }
    Some(SyncItem {
        id: id.into(),
        ts: ts.unwrap_or(0),
        body: object(json!({ "value": value })),
    })
}

fn stamp_key(kind: TransactionType, name: &str) -> String {
    if kind == TransactionType::Income {
        format!("incomeCat:{name}")
    } else {
        format!("customCat:{name}")
    }
}

fn tombstone_key(kind: TransactionType, name: &str) -> String {
    if kind == TransactionType::Income {
        format!("{INCOME_TOMBSTONE}{name}")
    } else {
        name.into()
    }
}

/// This device's current value of [id], as it would be synced.
pub fn find(s: &Snapshot, id: &str) -> Option<SyncItem> {
    let key = key_of(id);
    let stamp = s.updated_at.get(id).copied();
    match text::before(id, ":") {
        NOTE => value_item(id, s.user_notes.get(key), stamp),
        TYPE => value_item(id, s.type_overrides.get(key), stamp),
        ICON => value_item(id, s.category_icons.get(key), stamp),
        KNOWLEDGE => value_item(id, Some(&s.knowledge).filter(|k| !k.is_empty()), stamp),
        LABEL => label(s, id, key),
        EXPENSE => listed(s, id, key, TransactionType::Expense),
        INCOME => listed(s, id, key, TransactionType::Income),
        _ => None,
    }
}

/// A payment's category, reason, pick and what the AI knew.
fn label(s: &Snapshot, id: &str, key: &str) -> Option<SyncItem> {
    let category = s.categories.get(key);
    let reason = s.reasons.get(key);
    let manual = s.manual_categories.contains(key);
    let ts = s.updated_at.get(&format!("{LABEL}:{key}")).copied();
    if category.is_none() && reason.is_none() && !manual && ts.is_none() {
        return None;
    }
    // A failed request is this device's own business.
    let ai = s
        .ai_records
        .get(key)
        .map(|r| AiRecord {
            failure: None,
            ..r.clone()
        })
        .filter(|r| !r.is_empty())
        .map_or(Value::Null, |r| r.to_json());
    Some(SyncItem {
        id: id.into(),
        ts: ts.unwrap_or(0),
        body: object(json!({ "category": category, "reason": reason, "manual": manual, "ai": ai })),
    })
}

fn listed(s: &Snapshot, id: &str, name: &str, kind: TransactionType) -> Option<SyncItem> {
    let present = s.categories_for(kind).iter().any(|c| c == name);
    let removed_at = s
        .deleted_categories
        .get(&tombstone_key(kind, name))
        .copied();
    let ts = if present {
        s.updated_at
            .get(&stamp_key(kind, name))
            .copied()
            .unwrap_or(0)
    } else {
        removed_at?
    };
    Some(SyncItem {
        id: id.into(),
        ts,
        body: object(json!({ "present": present })),
    })
}

fn with<V>(map: &mut BTreeMap<String, V>, key: &str, value: Option<V>) {
    match value {
        Some(v) => {
            map.insert(key.into(), v);
        }
        None => {
            map.remove(key);
        }
    }
}

/// Takes [item] unless this device's own copy is newer. Fails on items this version cannot read.
pub fn apply(s: &mut Snapshot, item: &SyncItem) -> Result<(), String> {
    let local = find(s, &item.id);
    let hash = item.hash();
    if let Some(local) = &local {
        if item.ts < local.ts || (item.ts == local.ts && hash == local.hash()) {
            return Ok(());
        }
    }
    let key = key_of(&item.id);
    let value = body_text(&item.body, "value");
    let stamp = (item.ts > 0).then_some(item.ts);
    let unreadable = || "Unknown synced item".to_string();
    match text::before(&item.id, ":") {
        NOTE => with(&mut s.user_notes, key, value),
        TYPE => with(&mut s.type_overrides, key, value),
        ICON => with(&mut s.category_icons, key, value),
        KNOWLEDGE => s.knowledge = value.unwrap_or_default(),
        LABEL => {
            // Only the age differs: keep this device's AI state, including a failure it recorded.
            if local.is_none_or(|l| l.hash() != hash) {
                let manual = json::get_bool(&item.body, "manual").ok_or_else(unreadable)?;
                let ai = json::opt_object(&item.body, "ai").map(AiRecord::from_json);
                with(&mut s.categories, key, body_text(&item.body, "category"));
                with(&mut s.reasons, key, body_text(&item.body, "reason"));
                if manual {
                    s.manual_categories.insert(key.into());
                } else {
                    s.manual_categories.remove(key);
                }
                with(&mut s.ai_records, key, ai);
            }
        }
        EXPENSE => return list(s, key, TransactionType::Expense, item),
        INCOME => return list(s, key, TransactionType::Income, item),
        _ => return Err(unreadable()),
    }
    with(&mut s.updated_at, &item.id, stamp);
    Ok(())
}

fn list(
    s: &mut Snapshot,
    name: &str,
    kind: TransactionType,
    item: &SyncItem,
) -> Result<(), String> {
    let present = json::get_bool(&item.body, "present").ok_or("Unknown synced item")?;
    let names = s.categories_for_mut(kind);
    let at = names.iter().position(|c| c == name);
    match (present, at) {
        (false, Some(i)) => {
            names.remove(i);
        }
        (true, None) => names.push(name.into()),
        _ => {}
    }
    with(
        &mut s.deleted_categories,
        &tombstone_key(kind, name),
        (!present).then_some(item.ts),
    );
    if present {
        with(
            &mut s.updated_at,
            &stamp_key(kind, name),
            (item.ts > 0).then_some(item.ts),
        );
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn item(id: &str, ts: i64, body: Value) -> SyncItem {
        SyncItem {
            id: id.into(),
            ts,
            body: object(body),
        }
    }

    fn make(s: &mut Snapshot, field: &str, key: &str, value: Option<&str>) {
        let item = edit(s, field, key, value, 1).unwrap();
        apply(s, &item).unwrap();
    }

    #[test]
    fn reset_restores_the_default_categories_and_icons() {
        let mut s = Snapshot::default();
        make(&mut s, "expense", "Groceries", None);
        make(&mut s, "income", "Bonus", Some("Bonus"));
        make(&mut s, "icon", "Transport", Some("bus"));
        assert_eq!(s.category_icons["Transport"], "bus");

        for (field, key, value) in reset_edits(&s) {
            make(&mut s, field, &key, value.as_deref());
        }
        let sorted = |names: &[String]| names.iter().cloned().collect::<BTreeSet<_>>();
        let defaults = Snapshot::default();
        assert_eq!(
            sorted(&s.custom_categories),
            sorted(&defaults.custom_categories)
        );
        assert_eq!(
            sorted(&s.income_categories),
            sorted(&defaults.income_categories)
        );
        assert!(s.category_icons.is_empty());
        assert!(reset_edits(&s).is_empty());
    }

    #[test]
    fn newer_edits_win_and_removals_travel() {
        let mut s = Snapshot::default();
        apply(&mut s, &item("note:JAGO:1", 5, json!({"value": "lunch"}))).unwrap();
        apply(&mut s, &item("note:JAGO:1", 4, json!({"value": "older"}))).unwrap();
        assert_eq!(s.user_notes["JAGO:1"], "lunch");
        apply(&mut s, &item("note:JAGO:1", 6, json!({"value": null}))).unwrap();
        assert!(!s.user_notes.contains_key("JAGO:1"));
        assert_eq!(s.updated_at["note:JAGO:1"], 6);

        apply(
            &mut s,
            &item("expense:Groceries", 7, json!({"present": false})),
        )
        .unwrap();
        assert!(!s.custom_categories.iter().any(|c| c == "Groceries"));
        assert_eq!(s.deleted_categories["Groceries"], 7);
        apply(&mut s, &item("income:Bonus", 8, json!({"present": true}))).unwrap();
        assert_eq!(s.income_categories.last().unwrap(), "Bonus");
        assert_eq!(s.updated_at["incomeCat:Bonus"], 8);
    }

    #[test]
    fn edits_made_here_win_over_what_was_seen() {
        let mut s = Snapshot::default();
        // A removal from a device whose clock runs ahead: adding it back still wins.
        apply(
            &mut s,
            &item("expense:Pets", 900, json!({"present": false})),
        )
        .unwrap();
        let add = edit(&s, "expense", "Pets", Some("Pets"), 100).unwrap();
        assert_eq!((add.id.as_str(), add.ts), ("expense:Pets", 901));
        apply(&mut s, &add).unwrap();
        assert!(s.custom_categories.iter().any(|c| c == "Pets"));
        let remove = edit(&s, "expense", "Pets", None, 100).unwrap();
        apply(&mut s, &remove).unwrap();
        assert!(!s.custom_categories.iter().any(|c| c == "Pets"));

        let knowledge = edit(&s, "knowledge", "", Some(" Kopi is Dining Out "), 100).unwrap();
        assert_eq!(knowledge.id, "knowledge");
        apply(&mut s, &knowledge).unwrap();
        assert_eq!(s.knowledge, "Kopi is Dining Out");
        assert!(edit(&s, "income", " ", Some("x"), 100).is_err());
    }

    #[test]
    fn undo_puts_the_ai_label_back() {
        let mut s = Snapshot::default();
        let ai = json!({"category": "Transport", "reason": "AI suggestion: ride", "manual": false, "ai": {"c": 60}});
        apply(&mut s, &item("cat:GOJEK:9", 3, ai)).unwrap();
        let before = json::write_object(&find(&s, "cat:GOJEK:9").unwrap().body);
        let pick = edit(&s, "cat", "GOJEK:9", Some("Travel & Lodging"), 100).unwrap();
        apply(&mut s, &pick).unwrap();
        assert!(s.ai_records.is_empty());
        let undo = edit(&s, "restore", "GOJEK:9", Some(&before), 100).unwrap();
        assert_eq!((undo.id.as_str(), undo.ts), ("cat:GOJEK:9", 101));
        apply(&mut s, &undo).unwrap();
        assert_eq!(
            json::write_object(&find(&s, "cat:GOJEK:9").unwrap().body),
            before
        );
        assert!(s.manual_categories.is_empty());
        assert!(edit(&s, "restore", "GOJEK:9", Some("{}"), 100).is_err());
    }

    #[test]
    fn labels_carry_ai_state_without_failures() {
        let mut s = Snapshot::default();
        let body = json!({"category": "Transport", "reason": "AI suggestion: ride", "manual": false, "ai": {"f": "abc", "c": 140, "m": true}});
        apply(&mut s, &item("cat:GOJEK:9", 3, body)).unwrap();
        assert_eq!(
            s.ai_records["GOJEK:9"],
            AiRecord {
                fingerprint: Some("abc".into()),
                confidence: Some(100),
                failure: None,
                merchant_consistent: true
            }
        );
        s.ai_records.get_mut("GOJEK:9").unwrap().failure = Some("timeout".into());
        let found = find(&s, "cat:GOJEK:9").unwrap();
        assert_eq!(
            json::write_object(&found.body),
            r#"{"category":"Transport","reason":"AI suggestion: ride","manual":false,"ai":{"f":"abc","c":100,"m":true}}"#
        );
        assert!(apply(&mut s, &item("cat:GOJEK:9", 9, json!({"category": "x"}))).is_err());
        assert!(apply(&mut s, &item("mystery:1", 9, json!({}))).is_err());
    }
}
