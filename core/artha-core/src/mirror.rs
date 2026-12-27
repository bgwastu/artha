//! Everything on a sync Worker, read the way a phone joining it would read it. The caller does the
//! HTTP: send [Mirror::pull_request] to `POST {url}/sync` with [Mirror::token], hand the reply to
//! [Mirror::receive], and repeat until it says [Step::Done]. Port of `SyncEngine.pull`. A change made
//! here goes the same way with [Mirror::edit_request].

use indexmap::IndexMap;
use serde_json::{json, Value};

use crate::analysis::{self, Snapshot, SyncItem};
use crate::json;
use crate::model::Transaction;
use crate::projection::{self, Projection};
use crate::sync::{self, Record, SyncKey, IV_BYTES};

pub const UNREACHABLE: &str =
    "Could not reach your sync Worker. Check the address and your connection";
const NOT_A_WORKER: &str = "No Artha sync Worker at this address";
const UNREADABLE: &str = "Some synced data cannot be read. Update Artha on this device";
pub const NOT_LINKED: &str =
    "This device isn't linked to your sync Worker. Link it again from a phone that's syncing";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Step {
    /// The Worker has more changes; ask again.
    More,
    /// Everything on the Worker has been read.
    Done,
    /// The Worker's storage was replaced, so this copy started over; ask again.
    Reset,
}

struct Reply {
    epoch: String,
    reset: bool,
    cursor: i64,
    more: bool,
    changes: Vec<Record>,
    /// The Worker's newer copies of what was pushed.
    rejected: Vec<Record>,
}

pub struct Mirror {
    key: SyncKey,
    token: String,
    epoch: Option<String>,
    cursor: i64,
    /// Ledger rows by item id; like the phone's ledger, the first copy of a row is kept.
    rows: IndexMap<String, Transaction>,
    snapshot: Snapshot,
    /// Merging depends only on the rows, so it is kept until they change.
    merged: Option<Vec<Transaction>>,
    /// The edit being saved, kept here once the Worker has answered it.
    pending: Option<SyncItem>,
}

impl Mirror {
    /// A device on the key's own token, as the first phone is.
    pub fn new(key: SyncKey) -> Mirror {
        let token = key.token().to_string();
        Mirror::linked(key, token)
    }

    /// A device the Worker knows by its own [token], given when it was linked.
    pub fn linked(key: SyncKey, token: String) -> Mirror {
        Mirror {
            key,
            token,
            epoch: None,
            cursor: 0,
            rows: IndexMap::new(),
            snapshot: Snapshot::default(),
            merged: None,
            pending: None,
        }
    }

    pub fn token(&self) -> &str {
        &self.token
    }

    pub fn snapshot(&self) -> &Snapshot {
        &self.snapshot
    }

    pub fn pull_request(&mut self) -> String {
        self.pending = None;
        json::write(&json!({ "epoch": self.epoch, "since": self.cursor, "changes": [] }))
    }

    /// The body that saves one change (see [analysis::edit]); hand the reply to [Mirror::receive].
    /// After [Step::Reset] it was not saved and has to be made again. [iv] must be fresh random bytes.
    pub fn edit_request(
        &mut self,
        field: &str,
        key: &str,
        value: Option<&str>,
        now: i64,
        iv: [u8; IV_BYTES],
    ) -> Result<String, String> {
        let item = analysis::edit(&self.snapshot, field, key, value, now)?;
        let record = sync::seal_item(&self.key, &item, iv);
        let changes = json!([{ "id": record.id, "ts": record.ts, "data": record.data }]);
        self.pending = Some(item);
        Ok(json::write(
            &json!({ "epoch": self.epoch, "since": self.cursor, "changes": changes }),
        ))
    }

    pub fn receive(&mut self, status: u16, body: &str) -> Result<Step, String> {
        match status {
            200 => {}
            401 => return Err(NOT_LINKED.into()),
            404 => return Err(NOT_A_WORKER.into()),
            _ => return Err(format!("Your sync Worker answered with error {status}")),
        }
        let reply = parse(body).ok_or(NOT_A_WORKER)?;
        self.epoch = Some(reply.epoch);
        if reply.reset {
            *self = Mirror {
                epoch: self.epoch.take(),
                ..Mirror::linked(self.key.clone(), self.token.clone())
            };
            return Ok(Step::Reset);
        }
        self.apply(&[reply.changes, reply.rejected].concat())
            .map_err(|_| UNREADABLE)?;
        if let Some(item) = self.pending.take() {
            // A newer copy from the Worker, applied above, wins over this one.
            analysis::apply(&mut self.snapshot, &item)?;
        }
        self.cursor = reply.cursor;
        Ok(if reply.more { Step::More } else { Step::Done })
    }

    /// Everything is read before anything is kept: a record this version cannot read stops the sync.
    fn apply(&mut self, records: &[Record]) -> Result<(), String> {
        let items = records
            .iter()
            .map(|r| sync::open_record(&self.key, r))
            .collect::<Result<Vec<SyncItem>, _>>()?;
        let (rows, edits): (Vec<&SyncItem>, Vec<&SyncItem>) =
            items.iter().partition(|i| sync::is_ledger(&i.id));
        let transactions = rows
            .iter()
            .map(|i| sync::ledger_transaction(i).map(|t| (i.id.clone(), t)))
            .collect::<Result<Vec<_>, _>>()?;
        let mut snapshot = self.snapshot.clone();
        for item in edits {
            analysis::apply(&mut snapshot, item)?;
        }
        self.snapshot = snapshot;
        for (id, tx) in transactions {
            if !self.rows.contains_key(&id) {
                self.rows.insert(id, tx);
                self.merged = None;
            }
        }
        Ok(())
    }

    /// The ledger as the phone shows it.
    pub fn projection(&mut self) -> Result<Projection, String> {
        if self.merged.is_none() {
            let mut raw: Vec<Transaction> = self.rows.values().cloned().collect();
            sync::ledger_order(&mut raw);
            self.merged = Some(projection::merge(&raw)?);
        }
        let transactions =
            projection::edit(self.merged.as_deref().unwrap_or_default(), &self.snapshot);
        Ok(Projection {
            transactions,
            provider_counts: projection::provider_counts(self.rows.values()),
        })
    }
}

fn parse(body: &str) -> Option<Reply> {
    let reply = json::parse_object(body)?;
    let epoch = json::get_string(&reply, "epoch")?;
    if json::opt_bool(&reply, "reset") {
        return Some(Reply {
            epoch,
            reset: true,
            cursor: 0,
            more: false,
            changes: Vec::new(),
            rejected: Vec::new(),
        });
    }
    let records = |name: &str| -> Option<Vec<Record>> {
        let Some(Value::Array(array)) = reply.get(name) else {
            return None;
        };
        array
            .iter()
            .map(|r| {
                let r = r.as_object()?;
                Some(Record {
                    id: json::get_string(r, "id")?,
                    ts: json::get_long(r, "ts")?,
                    data: json::get_string(r, "data")?,
                })
            })
            .collect()
    };
    let (changes, rejected) = (records("changes")?, records("rejected")?);
    Some(Reply {
        epoch,
        reset: false,
        cursor: json::get_long(&reply, "cursor")?,
        more: json::get_bool(&reply, "more")?,
        changes,
        rejected,
    })
}
