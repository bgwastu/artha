//! The Rust core must show exactly what the Android app shows. Fixtures come from the app's
//! `CoreGoldenExport` test; `ARTHA_PROD_DIR` points at a private export of a real ledger that never
//! enters the repository.

use std::path::PathBuf;

use artha_core::analysis::{self, Snapshot, SyncItem};
use artha_core::mirror::{Mirror, Step};
use artha_core::model::{Transaction, TransactionType};
use artha_core::projection::{self, Projection};
use artha_core::sync::{self, Record, SyncKey};
use artha_core::{review, view};
use serde_json::{json, Map, Value};

fn load(path: PathBuf) -> Value {
    serde_json::from_str(
        &std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("{}: {e}", path.display())),
    )
    .unwrap()
}

fn items(fixture: &Value) -> Vec<SyncItem> {
    fixture["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|i| SyncItem {
            id: i["id"].as_str().unwrap().into(),
            ts: i["ts"].as_i64().unwrap(),
            body: i["body"].as_object().unwrap().clone(),
        })
        .collect()
}

/// What a device that only received [items] shows.
fn show(items: &[SyncItem]) -> Value {
    let mut ledger: Vec<Transaction> = items
        .iter()
        .filter(|i| sync::is_ledger(&i.id))
        .map(|i| sync::ledger_transaction(i).unwrap_or_else(|e| panic!("{}: {e}", i.id)))
        .collect();
    sync::ledger_order(&mut ledger);
    let mut snapshot = Snapshot::default();
    for item in items.iter().filter(|i| !sync::is_ledger(&i.id)) {
        analysis::apply(&mut snapshot, item).unwrap_or_else(|e| panic!("{}: {e}", item.id));
    }
    shown(&projection::project(&ledger, &snapshot).unwrap(), &snapshot)
}

fn shown(shown: &Projection, snapshot: &Snapshot) -> Value {
    let months: std::collections::BTreeSet<String> = shown
        .transactions
        .iter()
        .map(|t| view::record(t, snapshot, 0)["day"].as_str().unwrap()[..7].to_string())
        .collect();
    let queue = |month: &str| {
        let mut queue = review::queue(&shown.transactions, snapshot, month);
        // The label an undo puts back; the app has no such field.
        for item in queue.as_array_mut().unwrap() {
            item.as_object_mut().unwrap().remove("previous");
        }
        queue
    };
    json!({
        "review": months.iter().map(|m| (m.clone(), queue(m))).collect::<Map<_, _>>(),
        "groups": months.iter().flat_map(|m| {
            [TransactionType::Expense, TransactionType::Income].map(|kind| {
                (format!("{m}:{}", kind.name()), review::groups(&shown.transactions, snapshot, m, kind))
            })
        }).collect::<Map<_, _>>(),
        "transactions": shown.transactions.iter().map(transaction).collect::<Vec<_>>(),
        "providerCounts": shown.provider_counts.iter().map(|(p, n)| (p.name().to_string(), json!(n))).collect::<Map<_, _>>(),
        "snapshot": snapshot_json(snapshot),
    })
}

fn transaction(tx: &Transaction) -> Value {
    json!({
        "key": tx.key(), "provider": tx.provider.name(), "providerTransactionId": tx.provider_transaction_id,
        "direction": tx.direction.name(), "amountMinor": tx.money.amount_minor, "currencyCode": tx.money.currency,
        "occurredAt": tx.occurred_at, "description": tx.description, "rawPayload": tx.raw_payload,
        "pocketId": tx.pocket.as_ref().map(|p| &p.id), "pocketName": tx.pocket.as_ref().map(|p| &p.name),
        "isQris": tx.is_qris, "cardLast4": tx.card_last4, "userNote": tx.user_note, "category": tx.category,
        "aiReasoning": tx.ai_reasoning, "isReversal": tx.is_reversal, "isConfirmed": tx.is_confirmed,
        "canonicalKey": tx.canonical_key, "classificationIsManual": tx.classification_is_manual,
        "typeOverride": tx.type_override.map(|t| t.name()), "type": tx.tx_type().name(),
        "title": view::title(tx), "amount": view::amount(tx), "time": view::clock(tx.occurred_at),
        "tags": view::tags(tx).iter().map(|(k, l)| format!("{}:{l}", k.name())).collect::<Vec<_>>(),
    })
}

fn snapshot_json(s: &Snapshot) -> Value {
    json!({
        "userNotes": s.user_notes, "categories": s.categories, "reasons": s.reasons, "knowledge": s.knowledge,
        "customCategories": s.custom_categories, "incomeCategories": s.income_categories,
        "typeOverrides": s.type_overrides, "categoryIcons": s.category_icons, "updatedAt": s.updated_at,
        "deletedCategories": s.deleted_categories, "manualCategories": s.manual_categories,
        "aiRecords": s.ai_records.iter().map(|(k, r)| (k.clone(), r.to_json())).collect::<Map<_, _>>(),
    })
}

/// Paths where [actual] differs from [expected]; key order is ignored, nested JSON text is compared by value.
fn diff(path: &str, expected: &Value, actual: &Value, out: &mut Vec<String>) {
    match (expected, actual) {
        (Value::Object(e), Value::Object(a)) => {
            for key in e.keys().chain(a.keys().filter(|k| !e.contains_key(*k))) {
                diff(
                    &format!("{path}.{key}"),
                    e.get(key).unwrap_or(&Value::Null),
                    a.get(key).unwrap_or(&Value::Null),
                    out,
                );
            }
        }
        (Value::Array(e), Value::Array(a)) if e.len() == a.len() => {
            for (i, (e, a)) in e.iter().zip(a).enumerate() {
                diff(&format!("{path}[{i}]"), e, a, out);
            }
        }
        (Value::String(e), Value::String(a)) if e != a => match (
            serde_json::from_str::<Value>(e),
            serde_json::from_str::<Value>(a),
        ) {
            (Ok(e @ Value::Object(_)), Ok(a @ Value::Object(_))) => {
                diff(&format!("{path}(json)"), &e, &a, out)
            }
            _ => out.push(format!("{path}: expected {e:?}, got {a:?}")),
        },
        (Value::Number(e), Value::Number(a)) if e.as_f64() == a.as_f64() => {}
        _ if expected != actual => out.push(format!("{path}: expected {expected}, got {actual}")),
        _ => {}
    }
}

fn check(fixture: &Value) {
    compare(fixture, &show(&items(fixture)));
}

fn compare(fixture: &Value, actual: &Value) {
    let mut out = Vec::new();
    let expected_rows = fixture["transactions"].as_array().unwrap();
    let actual_rows = actual["transactions"].as_array().unwrap();
    if expected_rows.len() != actual_rows.len() {
        out.push(format!(
            "transactions: expected {} rows, got {}",
            expected_rows.len(),
            actual_rows.len()
        ));
    }
    for (i, (e, a)) in expected_rows.iter().zip(actual_rows).enumerate() {
        diff(
            &format!(
                "transactions[{i}]({})",
                e["key"].as_str().unwrap_or_default()
            ),
            e,
            a,
            &mut out,
        );
    }
    diff(
        "providerCounts",
        &fixture["providerCounts"],
        &actual["providerCounts"],
        &mut out,
    );
    for part in ["snapshot", "review", "groups"] {
        diff(part, &fixture[part], &actual[part], &mut out);
    }
    assert!(
        out.is_empty(),
        "{} differences:\n{}",
        out.len(),
        out.iter().take(40).cloned().collect::<Vec<_>>().join("\n")
    );
}

fn fixture(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("tests/fixtures")
        .join(name)
}

#[test]
fn demo_ledger_matches_the_app() {
    check(&load(fixture("demo.json")));
}

#[test]
fn records_sealed_by_the_app_open() {
    let records = &load(fixture("demo.json"))["records"];
    let key = SyncKey::new(records["secret"].as_str().unwrap()).unwrap();
    assert_eq!(key.token(), records["token"].as_str().unwrap());
    for r in records["records"].as_array().unwrap() {
        let local_id = r["localId"].as_str().unwrap();
        let record = Record {
            id: r["id"].as_str().unwrap().into(),
            ts: r["ts"].as_i64().unwrap(),
            data: r["data"].as_str().unwrap().into(),
        };
        assert_eq!(key.record_id(local_id), record.id);
        let item = sync::open_record(&key, &record).unwrap();
        assert_eq!(
            (item.id.as_str(), item.ts, Value::Object(item.body)),
            (local_id, record.ts, r["body"].clone())
        );
    }
}

#[test]
fn real_ledger_matches_the_app() {
    let Some(dir) = std::env::var_os("ARTHA_PROD_DIR") else {
        return;
    };
    check(&load(PathBuf::from(dir).join("golden.json")));
}

/// The Worker's rules in memory: changes come back in write order, a page at a time.
struct Hub {
    epoch: String,
    records: Vec<Record>,
    page: usize,
}

impl Hub {
    fn post(&self, body: &str) -> String {
        let request: Value = serde_json::from_str(body).unwrap();
        if request["epoch"].as_str().is_some_and(|e| e != self.epoch) {
            return json!({ "epoch": self.epoch, "reset": true }).to_string();
        }
        let since = request["since"].as_i64().unwrap() as usize;
        let page: Vec<Value> = self
            .records
            .iter()
            .skip(since)
            .take(self.page)
            .map(|r| json!({ "id": r.id, "ts": r.ts, "data": r.data }))
            .collect();
        let cursor = since + page.len();
        json!({ "epoch": self.epoch, "cursor": cursor, "more": cursor < self.records.len(), "changes": page, "rejected": [] }).to_string()
    }
}

fn pull(mirror: &mut Mirror, hub: &Hub) -> Vec<Step> {
    let mut steps = Vec::new();
    loop {
        let request = mirror.pull_request();
        let step = mirror.receive(200, &hub.post(&request)).unwrap();
        steps.push(step);
        if step == Step::Done {
            return steps;
        }
    }
}

#[test]
fn pulling_from_a_worker_shows_what_the_app_shows() {
    let fixture = load(fixture("demo.json"));
    let key = SyncKey::new("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8").unwrap();
    let records: Vec<Record> = items(&fixture)
        .iter()
        .enumerate()
        .map(|(n, item)| {
            sync::seal_item(
                &key,
                item,
                (n as u128).to_le_bytes()[..12].try_into().unwrap(),
            )
        })
        .collect();
    let mut hub = Hub {
        epoch: "one".into(),
        records: records[..100].to_vec(),
        page: 37,
    };
    let mut mirror = Mirror::new(key.clone());
    assert_eq!(
        pull(&mut mirror, &hub),
        [Step::More, Step::More, Step::Done]
    );
    // The Worker's storage is replaced by a full copy: this mirror starts over and ends up identical.
    hub = Hub {
        epoch: "two".into(),
        records,
        page: 37,
    };
    let steps = pull(&mut mirror, &hub);
    assert_eq!(
        (steps[0], steps.last().copied()),
        (Step::Reset, Some(Step::Done))
    );
    let projection = mirror.projection().unwrap();
    compare(&fixture, &shown(&projection, mirror.snapshot()));
}

#[test]
fn worker_failures_read_like_the_app() {
    let key = SyncKey::new("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8").unwrap();
    let mut mirror = Mirror::new(key.clone());
    let fail = |m: &mut Mirror, status, body: &str| m.receive(status, body).unwrap_err();
    assert!(fail(&mut mirror, 401, "").contains("isn't linked"));
    assert_eq!(
        fail(&mut mirror, 404, ""),
        "No Artha sync Worker at this address"
    );
    assert_eq!(
        fail(&mut mirror, 502, ""),
        "Your sync Worker answered with error 502"
    );
    assert_eq!(
        fail(&mut mirror, 200, "<html>"),
        "No Artha sync Worker at this address"
    );
    let item = SyncItem {
        id: "note:JAGO:1".into(),
        ts: 9,
        body: serde_json::from_str(r#"{"value":"x"}"#).unwrap(),
    };
    let good = sync::seal_item(&key, &item, [1; 12]);
    let moved = Record {
        ts: 10,
        ..good.clone()
    };
    let reply = |r: &Record| {
        json!({ "epoch": "e", "cursor": 1, "more": false, "rejected": [], "changes": [{ "id": r.id, "ts": r.ts, "data": r.data }] }).to_string()
    };
    assert_eq!(
        fail(&mut mirror, 200, &reply(&moved)),
        "Some synced data cannot be read. Update Artha on this device"
    );
    assert!(mirror.snapshot().user_notes.is_empty());
    assert_eq!(mirror.receive(200, &reply(&good)), Ok(Step::Done));
    assert_eq!(
        mirror
            .snapshot()
            .user_notes
            .get("JAGO:1")
            .map(String::as_str),
        Some("x")
    );
}

/// The web app saves a change and shows it; a newer copy on the Worker wins over an older edit.
#[test]
fn edits_made_here_reach_the_worker() {
    let key = SyncKey::new("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8").unwrap();
    let records: Vec<Record> = items(&load(fixture("demo.json")))
        .iter()
        .enumerate()
        .map(|(n, item)| {
            sync::seal_item(
                &key,
                item,
                (n as u128).to_le_bytes()[..12].try_into().unwrap(),
            )
        })
        .collect();
    let hub = Hub {
        epoch: "one".into(),
        records,
        page: 500,
    };
    let mut mirror = Mirror::new(key.clone());
    pull(&mut mirror, &hub);
    let shown = |mirror: &mut Mirror| {
        let projection = mirror.projection().unwrap();
        view::records(&projection.transactions, mirror.snapshot(), 0)["records"].clone()
    };
    let payment = shown(&mut mirror)
        .as_array()
        .unwrap()
        .iter()
        .find(|r| r["expense"] == true)
        .unwrap()
        .clone();
    let (id, month) = (
        payment["key"].as_str().unwrap(),
        &payment["day"].as_str().unwrap()[..7],
    );
    let reply = |rejected: Value| {
        json!({ "epoch": "one", "cursor": 1, "more": false, "changes": [], "rejected": rejected })
            .to_string()
    };

    let body: Value = serde_json::from_str(
        &mirror
            .edit_request("cat", id, Some("Kopi"), 5, [7; 12])
            .unwrap(),
    )
    .unwrap();
    assert_eq!(
        body["changes"][0]["id"].as_str(),
        Some(key.record_id(&format!("cat:{id}")).as_str())
    );
    assert_eq!(mirror.receive(200, &reply(json!([]))), Ok(Step::Done));
    let edited = shown(&mut mirror)
        .as_array()
        .unwrap()
        .iter()
        .find(|r| r["key"] == id)
        .unwrap()
        .clone();
    assert_eq!(
        (edited["category"].as_str(), edited["caption"].as_str()),
        (Some("Kopi"), Some("Set by you"))
    );
    let analysis = view::month(
        &mirror.projection().unwrap().transactions,
        month,
        TransactionType::Expense,
    )
    .unwrap();
    let percent: i64 = analysis["slices"]
        .as_array()
        .unwrap()
        .iter()
        .map(|s| s["percent"].as_i64().unwrap())
        .sum();
    assert_eq!(percent, 100);

    // The phone changed the note meanwhile: the Worker refuses the older edit and sends its own copy.
    let newer = SyncItem {
        id: format!("note:{id}"),
        ts: 100,
        body: serde_json::from_str(r#"{"value":"from the phone"}"#).unwrap(),
    };
    let theirs = sync::seal_item(&key, &newer, [9; 12]);
    mirror
        .edit_request("note", id, Some("from the web"), 50, [8; 12])
        .unwrap();
    mirror
        .receive(
            200,
            &reply(json!([{ "id": theirs.id, "ts": theirs.ts, "data": theirs.data }])),
        )
        .unwrap();
    assert_eq!(
        mirror.snapshot().user_notes.get(id).map(String::as_str),
        Some("from the phone")
    );
    assert!(mirror
        .edit_request("type", id, Some("GIFT"), 1, [1; 12])
        .is_err());
}
