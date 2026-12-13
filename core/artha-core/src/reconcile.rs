//! Merges records of the same payment seen by several sources (bank, wallet, marketplace) into one row,
//! pairs pocket transfers, and folds refunds into their charges. Port of `LedgerReconciler`; only
//! unambiguous matches are fused and source rows are never changed.

use std::collections::{HashMap, HashSet};

use indexmap::IndexMap;
use serde_json::Value;

use crate::json::{self, Decimal, Obj};
use crate::model::{
    Direction, Provider, Transaction, INTEREST_CODES, INTERNAL_TRANSFER_CODES, WALLET_FUNDING_CODES,
};
use crate::text;
use crate::time;

const DAY: i64 = 86_400;
/// GoPay moves into its own savings pocket (GoPay Tabungan); always the user's own money.
const GOPAY_SAVINGS_SWEEP: &str = "AUTO_SWEEP_WITHDRAWAL";
/// GoPay withdrawals to a bank account; own money only when that bank shows the matching deposit.
const GOPAY_BANK_TRANSFERS: [&str; 2] = [
    "DIRECT_DEBIT_BANK_TRANSFER",
    "PP_DIRECT_DEBIT_BANK_TRANSFER",
];
const OWN_TRANSFER_WINDOW_SECONDS: i64 = 15 * 60;
const WALLET_ORIGINS: [&str; 2] = ["gopay-order-history", "grab-wallet-api"];

/// What a row's source data says about it, read once.
struct Evidence {
    tx: Transaction,
    key: String,
    payload: Obj,
    code: String,
    reference: String,
    order: String,
    origin: String,
    merchant: String,
    internal: bool,
    refund: bool,
    confirmed: bool,
    funding: bool,
}

fn payload(tx: &Transaction) -> Obj {
    json::parse_object(&tx.raw_payload).unwrap_or_default()
}

fn fields(payload: &Obj) -> Option<&Obj> {
    json::opt_object(payload, "fields")
}

impl Evidence {
    fn new(tx: &Transaction) -> Evidence {
        let p = payload(tx);
        let s = |name: &str| json::opt_string(&p, name);
        let field = |name: &str| fields(&p).map(|f| json::opt_string(f, name));
        let code = text::or_if_blank(s("code"), || field("f1").unwrap_or_default());
        let reference = text::or_if_blank(s("originalChargeId"), || s("paymentReference"));
        let order = text::or_if_blank(text::or_if_blank(s("orderNumber"), || s("orderId")), || {
            s("order_id")
        });
        let origin = s("origin");
        let merchant = text::lower(text::trim(&text::or_if_blank(s("counterpart"), || {
            tx.description.clone()
        })));
        let internal = !INTEREST_CODES.contains(&code.as_str())
            && (INTERNAL_TRANSFER_CODES.contains(&code.as_str())
                || field("f22").as_deref() == Some("INTERNAL"));
        let refund = tx.is_reversal
            || json::opt_bool(&p, "verifiedRefund")
            || s("serviceTier").ends_with("REFUND")
            || text::ends_with_ignore_case(&code, "-R")
            || code == "GPC02"
            || text::contains_ignore_case(&tx.description, "refund")
            || text::contains_ignore_case(&tx.description, "reversal");

        let confirmed = tx.provider == Provider::Jago
            || saved_shopee_payment(tx, &p, &origin)
            || (tx.provider == Provider::Shopee
                && tx.direction == Direction::Credit
                && origin == "shopee-refund-api"
                && settled(tx, &p)
                && s("paymentEvidence") == "settled-provider-refund"
                && json::opt_long(&p, "sourceRefundStatus", 0) == 5
                && json::opt_bool(&p, "verifiedRefund"))
            || (tx.provider == Provider::Gojek
                && origin == "gopay-order-history"
                && ((settled(tx, &p)
                    && ["settled-wallet-history", "gopay-screen"]
                        .contains(&s("paymentEvidence").as_str()))
                    || legacy_gopay(tx, &p)))
            || (tx.provider == Provider::Grab
                && origin == "grab-wallet-api"
                && ((settled(tx, &p) && s("paymentEvidence") == "settled-charge-history")
                    || (legacy_grab_charge(tx, &p) && tx.direction == Direction::Debit)));

        let description = text::lower(&tx.description);
        let funding = json::opt_bool(&p, "isWalletFunding")
            || json::opt_bool(&p, "isPocketTransfer")
            || internal
            || (tx.provider == Provider::Jago
                && (WALLET_FUNDING_CODES.contains(&code.as_str())
                    || field("f16").is_some_and(|f16| f16.contains("C058"))
                    || fields(&p)
                        .and_then(|f| json::opt_object(f, "f16"))
                        .is_some_and(|f16| json::opt_string(f16, "code") == "C058")
                    || ((["OTD10", "TFD70"].contains(&code.as_str()) || code.starts_with("WTD"))
                        && [
                            "gopay",
                            "ovo",
                            "shopeepay",
                            "dana",
                            "linkaja",
                            "dnid",
                            "top up",
                            "topup",
                        ]
                        .iter()
                        .any(|w| merchant.contains(w) || description.contains(w)))))
            || (origin == "grab-wallet-api"
                && ["top up", "topup"].iter().any(|w| description.contains(w)));

        Evidence {
            key: tx.key(),
            tx: tx.clone(),
            payload: p,
            code,
            reference,
            order,
            origin,
            merchant,
            internal,
            refund,
            confirmed,
            funding,
        }
    }
}

/// Older Grab imports guessed DEBIT; only a completed charge with matching amount and time counts.
fn legacy_grab_charge(tx: &Transaction, p: &Obj) -> bool {
    let Some(item) = json::opt_object(p, "item") else {
        return false;
    };
    let s = |name: &str| json::opt_string(item, name);
    s("status") == "COMPLETED"
        && s("currency") == "IDR"
        && ((s("txType") == "BOOKING_CHARGE" && s("coreTxType") == "BookingCharge")
            || (s("txType") == "TIPPING_CHARGE" && s("coreTxType") == "TippingCharge"))
        && (|| {
            let minor = json::get_long(item, "amount")?.checked_mul(100)?;
            if minor != tx.money.amount_minor {
                return Some(false);
            }
            Some(time::seconds_equal(
                json::get_long(item, "timestamp")?,
                tx.occurred_at,
            ))
        })()
        .unwrap_or(false)
}

fn settled(tx: &Transaction, p: &Obj) -> bool {
    let s = |name: &str| json::opt_string(p, name);
    s("paymentStatus") == "COMPLETED"
        && s("paymentDirection") == tx.direction.name()
        && s("paymentCurrency") == tx.money.currency
        && json::opt_long(p, "paymentAmountMinor", -1) == tx.money.amount_minor
        && json::get_string(p, "paymentTimestamp")
            .is_some_and(|t| time::instant_equals(&t, tx.occurred_at))
}

fn legacy_gopay(tx: &Transaction, p: &Obj) -> bool {
    let Some(item) = json::opt_object(p, "item") else {
        return false;
    };
    let amount = json::opt_object(item, "amount");
    json::opt_string(item, "status") == "COMPLETED"
        && json::opt_string(item, "payment_type") == tx.direction.name()
        && amount.is_some_and(|a| json::opt_string(a, "currency") == tx.money.currency)
        && (|| {
            let minor = Decimal::of(amount?.get("value")?)?.shift(2).long_exact()?;
            if minor != tx.money.amount_minor {
                return Some(false);
            }
            Some(time::offset_date_time_equals(
                &json::get_string(item, "order_timestamp")?,
                tx.occurred_at,
            ))
        })()
        .unwrap_or(false)
}

fn saved_shopee_payment(tx: &Transaction, p: &Obj, origin: &str) -> bool {
    tx.provider == Provider::Shopee
        && tx.direction == Direction::Debit
        && [
            "shopee-order-api",
            "shopeefood-order-api",
            "shopee-digital-api",
        ]
        .contains(&origin)
        && json::opt_bool(p, "paymentDetailVerified")
        && tx.money.currency == "IDR"
        && (|| {
            let paid = Decimal::of(p.get("sourceAmountPaid")?)?
                .shift(-3)
                .long_exact()?;
            if paid != tx.money.amount_minor {
                return Some(false);
            }
            let number = |name: &str| Decimal::of(p.get(name)?)?.long_exact();
            Some(match origin {
                "shopee-order-api" => {
                    time::seconds_equal(number("sourcePaymentTime")?, tx.occurred_at)
                }
                "shopee-digital-api" => {
                    time::seconds_equal(number("sourcePaidTime")?, tx.occurred_at)
                }
                _ => number("sourcePaymentTime")? == tx.occurred_at,
            })
        })()
        .unwrap_or(false)
}

fn close(a: &Transaction, b: &Transaction, seconds: i64) -> bool {
    (a.occurred_at as i128 - b.occurred_at as i128).abs() <= seconds as i128 * 1000
}

fn compatible_account(a: &Transaction, b: &Transaction) -> bool {
    let pocket = match (&a.pocket, &b.pocket) {
        (Some(x), Some(y)) => x.id == y.id,
        _ => true,
    };
    let card = match (&a.card_last4, &b.card_last4) {
        (Some(x), Some(y)) => x == y,
        _ => true,
    };
    pocket && card
}

/// Rows of [sorted] (by time) within [seconds] of [time], both ends included.
fn within<T>(sorted: &[T], time: i64, seconds: i64, at: impl Fn(&T) -> i64) -> &[T] {
    let window = seconds as i128 * 1000;
    let low = sorted.partition_point(|e| (at(e) as i128) < time as i128 - window);
    let high = sorted.partition_point(|e| (at(e) as i128) <= time as i128 + window);
    &sorted[low..high.max(low)]
}

/// The only candidate, when nobody else claims it too.
fn sole(candidates: Option<&Vec<usize>>, claims: &HashMap<usize, usize>) -> Option<usize> {
    match candidates.map(Vec::as_slice) {
        Some([only]) if claims.get(only) == Some(&1) => Some(*only),
        _ => None,
    }
}

fn claims<'a>(choices: impl Iterator<Item = &'a Vec<usize>>) -> HashMap<usize, usize> {
    let mut counts = HashMap::new();
    for chosen in choices.flatten() {
        *counts.entry(*chosen).or_insert(0) += 1;
    }
    counts
}

/// Only unambiguous reciprocal candidates are fused.
fn pair(
    primary: &[&Evidence],
    secondary: &[&Evidence],
    window_seconds: i64,
    candidate: impl Fn(&Evidence, &Evidence) -> bool,
    merge: impl Fn(&Transaction, &Transaction) -> Transaction,
) -> Vec<Transaction> {
    let mut index: HashMap<(&str, i64, Provider, Direction), Vec<usize>> = HashMap::new();
    for (i, s) in secondary.iter().enumerate() {
        index
            .entry((
                &s.tx.money.currency,
                s.tx.money.amount_minor,
                s.tx.provider,
                s.tx.direction,
            ))
            .or_default()
            .push(i);
    }
    for rows in index.values_mut() {
        rows.sort_by_key(|i| secondary[*i].tx.occurred_at);
    }
    let mut choices: IndexMap<&str, Vec<usize>> = IndexMap::new();
    for p in primary {
        let rows = index
            .get(&(
                p.tx.money.currency.as_str(),
                p.tx.money.amount_minor,
                p.tx.provider,
                p.tx.direction.opposite(),
            ))
            .map(Vec::as_slice)
            .unwrap_or_default();
        let near = within(rows, p.tx.occurred_at, window_seconds, |i| {
            secondary[*i].tx.occurred_at
        });
        choices.insert(
            &p.key,
            near.iter()
                .copied()
                .filter(|i| candidate(p, secondary[*i]))
                .collect(),
        );
    }
    let counts = claims(choices.values());
    let mut used = HashSet::new();
    let mut result: Vec<Transaction> = primary
        .iter()
        .map(|p| match sole(choices.get(p.key.as_str()), &counts) {
            Some(i) => {
                used.insert(secondary[i].key.as_str());
                merge(&p.tx, &secondary[i].tx)
            }
            None => p.tx.clone(),
        })
        .collect();
    result.extend(
        secondary
            .iter()
            .filter(|s| !used.contains(s.key.as_str()))
            .map(|s| s.tx.clone()),
    );
    result
}

/// The e-wallet a Jago top-up funds, and whether it is a top-up at all; None when Artha can't read that wallet.
fn topped_up_wallet(e: &Evidence) -> (bool, Option<Provider>) {
    let text = text::lower(&format!("{} {}", e.merchant, e.tx.description));
    if text.contains("shopeepay") {
        (true, Some(Provider::Shopee))
    } else if text.contains("gopay") {
        (true, Some(Provider::Gojek))
    } else if text.contains("ovo") {
        (true, Some(Provider::Grab))
    } else if ["dana", "dnid", "linkaja"].iter().any(|w| text.contains(w)) {
        (true, None)
    } else {
        (false, None)
    }
}

fn with_flag(p: &Obj, name: &str) -> String {
    let mut p = p.clone();
    p.insert(name.into(), Value::Bool(true));
    json::write_object(&p)
}

/// One row per payment, newest first.
pub fn reconcile_ledger(transactions: &[Transaction]) -> Vec<Transaction> {
    let mut seen = HashSet::new();
    let unique: Vec<&Transaction> = transactions
        .iter()
        .filter(|t| seen.insert(t.key()))
        .collect();
    // Structural evidence only; never the account holder's name. Sources with saved data count as connected.
    let connected: HashSet<Provider> = unique.iter().map(|t| t.provider).collect();
    let mut credits: HashMap<(&str, i64), Vec<&Transaction>> = HashMap::new();
    for t in unique.iter().filter(|t| t.direction == Direction::Credit) {
        credits
            .entry((&t.money.currency, t.money.amount_minor))
            .or_default()
            .push(t);
    }
    let deposited_elsewhere = |t: &Transaction| {
        credits
            .get(&(t.money.currency.as_str(), t.money.amount_minor))
            .is_some_and(|rows| {
                rows.iter()
                    .any(|c| c.provider != t.provider && close(c, t, OWN_TRANSFER_WINDOW_SECONDS))
            })
    };
    let initial: Vec<Transaction> = unique
        .iter()
        .map(|t| {
            let e = Evidence::new(t);
            let tier = json::opt_string(&e.payload, "serviceTier");
            let own_transfer = t.provider == Provider::Gojek
                && t.direction == Direction::Debit
                && (tier == GOPAY_SAVINGS_SWEEP
                    || (GOPAY_BANK_TRANSFERS.contains(&tier.as_str()) && deposited_elsewhere(t)));
            let (top_up, wallet) = if t.provider == Provider::Jago
                && e.funding
                && !e.internal
                && !json::opt_bool(&e.payload, "isPocketTransfer")
            {
                topped_up_wallet(&e)
            } else {
                (false, None)
            };
            // A top-up into a wallet Artha can't read is where the spending ends for Artha, so it counts.
            let untracked_top_up = top_up && wallet.is_none_or(|w| !connected.contains(&w));
            let raw_payload = if own_transfer {
                with_flag(&e.payload, "isOwnTransfer")
            } else if untracked_top_up {
                with_flag(&e.payload, "untrackedWalletTopUp")
            } else if e.funding {
                with_flag(&e.payload, "isWalletFunding")
            } else {
                t.raw_payload.clone()
            };
            Transaction {
                is_confirmed: e.confirmed,
                raw_payload,
                ..(*t).clone()
            }
        })
        .collect();

    let deduped = reconcile_wallet_receipts(reconcile_order_payments(reconcile_pocket_transfers(
        initial,
    )));
    let (bank, others): (Vec<Transaction>, Vec<Transaction>) = deduped
        .into_iter()
        .partition(|t| t.provider == Provider::Jago);
    let bank_identities: HashSet<(&str, &crate::model::Money)> = bank
        .iter()
        .map(|b| (text::after(&b.provider_transaction_id, ":"), &b.money))
        .collect();
    let orders: Vec<Evidence> = others
        .iter()
        .map(Evidence::new)
        .filter(|o| {
            !(o.origin == "jago-linked-local-hive"
                && bank_identities
                    .contains(&(text::after(&o.tx.provider_transaction_id, ":"), &o.tx.money)))
        })
        .collect();
    let bank: Vec<Evidence> = bank.iter().map(Evidence::new).collect();
    let mut bank_index: HashMap<(&str, i64), Vec<usize>> = HashMap::new();
    for (i, b) in bank.iter().enumerate() {
        bank_index
            .entry((&b.tx.money.currency, b.tx.money.amount_minor))
            .or_default()
            .push(i);
    }

    let mut choices: IndexMap<&str, Vec<usize>> = IndexMap::new();
    for o in &orders {
        let order_id = text::or_if_blank(o.order.clone(), || {
            o.tx.provider_transaction_id
                .strip_prefix("gopay:")
                .unwrap_or(&o.tx.provider_transaction_id)
                .to_string()
        });
        let provider = payment_provider(&o.tx);
        let candidates: Vec<usize> = bank_index
            .get(&(o.tx.money.currency.as_str(), o.tx.money.amount_minor))
            .map(Vec::as_slice)
            .unwrap_or_default()
            .iter()
            .copied()
            .filter(|i| {
                let e = &bank[*i];
                o.tx.direction == e.tx.direction
                    && close(&o.tx, &e.tx, 7 * DAY)
                    && is_matching_provider(&e.tx, provider)
                    && compatible_account(&o.tx, &e.tx)
                    && !e.funding
            })
            .collect();
        let exact: Vec<usize> = if text::is_blank(&order_id) {
            Vec::new()
        } else {
            candidates
                .iter()
                .copied()
                .filter(|i| {
                    let e = &bank[*i];
                    let field = |name: &str| {
                        fields(&e.payload)
                            .map(|f| json::opt_string(f, name))
                            .unwrap_or_default()
                    };
                    let refs: Vec<String> = [e.reference.clone(), field("f6"), field("f18")]
                        .iter()
                        .map(|r| text::trim(r.strip_suffix("-1").unwrap_or(r)).to_string())
                        .filter(|r| !text::is_blank(r))
                        .collect();
                    refs.contains(&order_id) || refs.contains(&o.tx.provider_transaction_id)
                })
                .collect()
        };
        choices.insert(&o.key, if exact.is_empty() { candidates } else { exact });
    }
    let counts = claims(choices.values());
    let mut assigned: IndexMap<&str, usize> = IndexMap::new();
    for o in &orders {
        if let Some(b) = sole(choices.get(o.key.as_str()), &counts) {
            assigned.insert(&o.key, b);
        }
    }
    // Contested candidates (repeated amounts) resolve one-to-one by nearest time, within a day.
    let mut taken: HashSet<&str> = assigned.values().map(|b| bank[*b].key.as_str()).collect();
    let order_by_key: HashMap<&str, &Evidence> =
        orders.iter().map(|o| (o.key.as_str(), o)).collect();
    let mut contested: Vec<(&Evidence, usize, i128)> = Vec::new();
    for (k, v) in choices
        .iter()
        .filter(|(k, v)| !assigned.contains_key(*k) && !v.is_empty())
    {
        let o = order_by_key[k];
        for b in v
            .iter()
            .copied()
            .filter(|b| !taken.contains(bank[*b].key.as_str()))
        {
            let gap = (o.tx.occurred_at as i128 - bank[b].tx.occurred_at as i128).abs();
            if gap <= DAY as i128 * 1000 {
                contested.push((o, b, gap));
            }
        }
    }
    contested.sort_by(|a, b| {
        a.2.cmp(&b.2)
            .then_with(|| json::compare_utf16(&a.0.key, &b.0.key))
            .then_with(|| json::compare_utf16(&bank[a.1].key, &bank[b.1].key))
    });
    for (o, b, _) in contested {
        if assigned.contains_key(o.key.as_str()) || taken.contains(bank[b].key.as_str()) {
            continue;
        }
        assigned.insert(&o.key, b);
        taken.insert(&bank[b].key);
    }

    let mut matched = HashSet::new();
    let mut enriched: Vec<Transaction> = orders
        .iter()
        .map(|o| match assigned.get(o.key.as_str()) {
            None => {
                // Plausible partners that remain unassigned could double count this payment.
                if choices.get(o.key.as_str()).is_some_and(|c| !c.is_empty()) && o.tx.is_confirmed {
                    Transaction {
                        is_confirmed: false,
                        ..o.tx.clone()
                    }
                } else {
                    o.tx.clone()
                }
            }
            Some(b) => {
                matched.insert(bank[*b].key.as_str());
                merge_grouped_transaction(&o.tx, &bank[*b].tx, Provider::Jago)
            }
        })
        .collect();
    enriched.extend(
        bank.iter()
            .filter(|b| !matched.contains(b.key.as_str()))
            .map(|b| b.tx.clone()),
    );
    let mut result = reconcile_reversals(reconcile_partial_refunds(enriched));
    let mut keyed: Vec<(String, Transaction)> = result.drain(..).map(|t| (t.key(), t)).collect();
    keyed.sort_by(|(ka, a), (kb, b)| {
        b.occurred_at
            .cmp(&a.occurred_at)
            .then_with(|| json::compare_utf16(ka, kb))
    });
    keyed.into_iter().map(|(_, t)| t).collect()
}

fn reconcile_order_payments(transactions: Vec<Transaction>) -> Vec<Transaction> {
    let facts: Vec<Evidence> = transactions.iter().map(Evidence::new).collect();
    let mut by_order: IndexMap<(Provider, String, &str), Vec<&Evidence>> = IndexMap::new();
    for f in facts.iter().filter(|f| !text::is_blank(&f.order)) {
        let booking = text::or_if_blank(json::opt_string(&f.payload, "bookingNumber"), || {
            f.order.clone()
        });
        by_order
            .entry((f.tx.provider, booking, &f.tx.money.currency))
            .or_default()
            .push(f);
    }
    let mut consumed = HashSet::new();
    let mut combined = Vec::new();
    for group in by_order.values() {
        let [payment] = group.iter().filter(|f| f.confirmed).collect::<Vec<_>>()[..] else {
            continue;
        };
        let [order] = group
            .iter()
            .filter(|f| !f.confirmed && f.tx.direction == payment.tx.direction)
            .collect::<Vec<_>>()[..]
        else {
            continue;
        };
        if !close(&payment.tx, &order.tx, 7 * DAY) {
            continue;
        }
        consumed.insert(payment.key.as_str());
        consumed.insert(order.key.as_str());
        combined.push(merge_grouped_transaction(
            &order.tx,
            &payment.tx,
            payment.tx.provider,
        ));
    }
    combined.extend(
        facts
            .iter()
            .filter(|f| !consumed.contains(f.key.as_str()))
            .map(|f| f.tx.clone()),
    );
    combined
}

/// A provider-paid receipt and a wallet statement can describe the same charge.
fn reconcile_wallet_receipts(transactions: Vec<Transaction>) -> Vec<Transaction> {
    let facts: Vec<Evidence> = transactions.iter().map(Evidence::new).collect();
    let wallets: Vec<&Evidence> = facts
        .iter()
        .filter(|f| f.confirmed && WALLET_ORIGINS.contains(&f.origin.as_str()))
        .collect();
    let receipts: Vec<&Evidence> = facts
        .iter()
        .filter(|f| {
            f.tx.provider == Provider::Shopee && f.tx.direction == Direction::Debit && f.confirmed
        })
        .collect();
    let mut index: HashMap<(&str, i64, Direction), Vec<usize>> = HashMap::new();
    for (i, w) in wallets.iter().enumerate() {
        index
            .entry((
                &w.tx.money.currency,
                w.tx.money.amount_minor,
                w.tx.direction,
            ))
            .or_default()
            .push(i);
    }
    for rows in index.values_mut() {
        rows.sort_by_key(|i| wallets[*i].tx.occurred_at);
    }
    let mut choices: IndexMap<&str, Vec<usize>> = IndexMap::new();
    for r in &receipts {
        let rows = index
            .get(&(
                r.tx.money.currency.as_str(),
                r.tx.money.amount_minor,
                r.tx.direction,
            ))
            .map(Vec::as_slice)
            .unwrap_or_default();
        let method = json::opt_string(&r.payload, "sourcePaymentMethod");
        let candidates = within(rows, r.tx.occurred_at, DAY, |i| wallets[*i].tx.occurred_at)
            .iter()
            .copied()
            .filter(|i| {
                let w = wallets[*i];
                let alias = if w.tx.provider == Provider::Gojek {
                    "GoPay"
                } else {
                    "OVO"
                };
                compatible_account(&r.tx, &w.tx)
                    && (r.tx.card_last4.is_none() || w.tx.card_last4.is_some())
                    && (is_matching_provider(&w.tx, r.tx.provider)
                        || ([w.tx.provider.display_name(), alias]
                            .iter()
                            .any(|n| text::contains_ignore_case(&method, n))
                            && !text::is_blank(&r.merchant)
                            && r.merchant == w.merchant))
            })
            .collect();
        choices.insert(&r.key, candidates);
    }
    let counts = claims(choices.values());
    let mut consumed = HashSet::new();
    let mut updated: Vec<Transaction> = receipts
        .iter()
        .map(|r| match sole(choices.get(r.key.as_str()), &counts) {
            Some(i) => {
                let w = wallets[i];
                consumed.insert(w.key.as_str());
                merge_grouped_transaction(&r.tx, &w.tx, w.tx.provider)
            }
            None if choices.get(r.key.as_str()).is_some_and(|c| !c.is_empty()) => Transaction {
                is_confirmed: false,
                ..r.tx.clone()
            },
            None => r.tx.clone(),
        })
        .collect();
    let replaced: HashSet<&str> = receipts.iter().map(|r| r.key.as_str()).collect();
    updated.extend(
        facts
            .iter()
            .filter(|f| !consumed.contains(f.key.as_str()) && !replaced.contains(f.key.as_str()))
            .map(|f| f.tx.clone()),
    );
    updated
}

fn pocket_name(tx: &Transaction) -> &str {
    tx.pocket.as_ref().map_or("Pocket", |p| p.name.as_str())
}

pub fn reconcile_pocket_transfers(transactions: Vec<Transaction>) -> Vec<Transaction> {
    let facts: Vec<Evidence> = transactions.iter().map(Evidence::new).collect();
    let internal: Vec<&Evidence> = facts
        .iter()
        .filter(|f| f.tx.provider == Provider::Jago && f.internal)
        .collect();
    let debits: Vec<&Evidence> = internal
        .iter()
        .copied()
        .filter(|f| f.tx.direction == Direction::Debit)
        .collect();
    let credits: Vec<&Evidence> = internal
        .iter()
        .copied()
        .filter(|f| f.tx.direction == Direction::Credit)
        .collect();
    let mut paired = pair(
        &debits,
        &credits,
        60,
        |d, c| {
            close(&d.tx, &c.tx, 60)
                && match (&d.tx.pocket, &c.tx.pocket) {
                    (Some(from), Some(to)) => from.id != to.id,
                    _ => false,
                }
                && ((d.code.starts_with("SAD") && c.code.starts_with("SAC"))
                    || (!text::is_blank(&d.reference) && d.reference == c.reference))
        },
        |d, c| {
            let (from, to) = (pocket_name(d), pocket_name(c));
            let mut p = payload(d);
            p.insert("isPocketTransfer".into(), Value::Bool(true));
            p.insert(
                "groupedTransactions".into(),
                Value::Array(vec![
                    group_entry(d, &format!("From {from}"), None),
                    group_entry(c, &format!("To {to}"), None),
                ]),
            );
            Transaction {
                description: format!("Pocket Transfer: {from} to {to}"),
                category: None,
                raw_payload: json::write_object(&p),
                ..d.clone()
            }
        },
    );
    let keys: HashSet<&str> = internal.iter().map(|f| f.key.as_str()).collect();
    paired.extend(
        facts
            .iter()
            .filter(|f| !keys.contains(f.key.as_str()))
            .map(|f| f.tx.clone()),
    );
    paired
}

pub fn reconcile_reversals(transactions: Vec<Transaction>) -> Vec<Transaction> {
    let facts: Vec<Evidence> = transactions.iter().map(Evidence::new).collect();
    let refunds: Vec<&Evidence> = facts
        .iter()
        .filter(|f| f.tx.direction == Direction::Credit && f.refund)
        .collect();
    let debits: Vec<&Evidence> = facts
        .iter()
        .filter(|f| f.tx.direction == Direction::Debit && !f.internal)
        .collect();
    // A receipt enriched with a bank charge keeps the original bank evidence.
    // Match reversals against that evidence rather than the receipt's merchant/code.
    let debit_evidence: HashMap<&str, Option<Evidence>> = debits
        .iter()
        .map(|d| (d.key.as_str(), bank_payment_evidence(&d.tx)))
        .collect();
    let mut index: HashMap<(&str, i64), Vec<usize>> = HashMap::new();
    for (i, d) in debits.iter().enumerate() {
        index
            .entry((&d.tx.money.currency, d.tx.money.amount_minor))
            .or_default()
            .push(i);
    }
    let mut choices: IndexMap<&str, Vec<usize>> = IndexMap::new();
    for c in &refunds {
        let rows = index
            .get(&(c.tx.money.currency.as_str(), c.tx.money.amount_minor))
            .map(Vec::as_slice)
            .unwrap_or_default();
        let chosen = rows
            .iter()
            .copied()
            .filter(|i| {
                let d = debits[*i];
                let payment = debit_evidence
                    .get(d.key.as_str())
                    .and_then(Option::as_ref)
                    .unwrap_or(d);
                let age = c.tx.occurred_at as i128 - payment.tx.occurred_at as i128;
                c.tx.is_confirmed
                    && text::is_blank(&c.reference)
                    && !d.tx.is_reversal
                    && c.tx.provider == payment.tx.provider
                    && (0..=14 * DAY as i128 * 1000).contains(&age)
                    && compatible_account(&c.tx, &payment.tx)
                    && text::ends_with_ignore_case(&c.code, "-R")
                    && text::equals_ignore_case(&text::drop_last(&c.code, 2), &payment.code)
                    && reversal_identity_matches(c, payment)
            })
            .collect();
        choices.insert(&c.key, chosen);
    }
    let counts = claims(choices.values());
    let mut used = HashSet::new();
    let mut replacements: HashMap<&str, Transaction> = HashMap::new();
    for c in &refunds {
        let Some(i) = sole(choices.get(c.key.as_str()), &counts) else {
            continue;
        };
        let d = debits[i];
        used.insert(c.key.as_str());
        let mut p = d.payload.clone();
        p.insert("isReversal".into(), Value::Bool(true));
        p.insert(
            "originalChargeId".into(),
            Value::String(d.tx.provider_transaction_id.clone()),
        );
        let mut groups = json::opt_array(&p, "groupedTransactions")
            .cloned()
            .unwrap_or_else(|| vec![group_entry(&d.tx, "Original Charge", None)]);
        groups.push(group_entry(&c.tx, "Refund", None));
        p.insert("groupedTransactions".into(), Value::Array(groups));
        replacements.insert(
            &d.key,
            Transaction {
                description: format!("{} (Reversed)", d.tx.description),
                is_reversal: true,
                raw_payload: json::write_object(&p),
                ..d.tx.clone()
            },
        );
    }
    facts
        .iter()
        .filter(|f| !used.contains(f.key.as_str()))
        .map(|f| {
            replacements
                .get(f.key.as_str())
                .cloned()
                .unwrap_or_else(|| f.tx.clone())
        })
        .collect()
}

fn reversal_identity_matches(credit: &Evidence, debit: &Evidence) -> bool {
    if credit.tx.provider == Provider::Jago
        && debit.tx.provider == Provider::Jago
        && credit.origin == "jago-local-hive"
        && debit.origin == "jago-local-hive"
        && (debit.code == "PSD02" || debit.code.starts_with("VISA-ECOM-EDC-"))
    {
        // Native card reversals share f6 with their charge; counterpart text can
        // instead contain a card mask on one side and merchant text on the other.
        let reference = |row: &Evidence| match fields(&row.payload).and_then(|f| f.get("f6")) {
            Some(Value::String(s)) => Some(text::trim(s).to_string())
                .filter(|r| !text::is_blank(r) && !r.chars().all(|c| c == '0')),
            _ => None,
        };
        let (credit_reference, debit_reference) = (reference(credit), reference(debit));
        if credit_reference.is_some() || debit_reference.is_some() {
            return credit_reference.is_some() && credit_reference == debit_reference;
        }
    }
    credit.merchant == debit.merchant
}

fn payment_provider(tx: &Transaction) -> Provider {
    tx.canonical_key
        .as_deref()
        .and_then(|k| Provider::from_name(text::before(k, ":")))
        .unwrap_or(tx.provider)
}

fn bank_payment_evidence(tx: &Transaction) -> Option<Evidence> {
    if tx.provider == Provider::Jago {
        return Some(Evidence::new(tx));
    }
    if payment_provider(tx) != Provider::Jago {
        return None;
    }
    let p = payload(tx);
    let key = tx.key();
    let groups = json::opt_array(&p, "groupedTransactions")?;
    let matching: Vec<&Obj> = groups
        .iter()
        .filter_map(Value::as_object)
        .filter(|g| {
            json::opt_string(g, "provider") == Provider::Jago.name()
                && format!("JAGO:{}", json::opt_string(g, "providerTransactionId")) == key
        })
        .collect();
    let [group] = matching[..] else { return None };
    let id = json::get_string(group, "providerTransactionId")?;
    let description = json::get_string(group, "description")?;
    let raw_payload = json::get_string(group, "rawPayload")?;
    let occurred_at = json::get_long(group, "occurredAtEpochMillis")?;
    if text::is_blank(&id) || text::is_blank(&description) || text::is_blank(&raw_payload) {
        return None;
    }
    Some(Evidence::new(&Transaction {
        provider: Provider::Jago,
        provider_transaction_id: id,
        description,
        raw_payload,
        occurred_at,
        ..tx.clone()
    }))
}

fn reconcile_partial_refunds(transactions: Vec<Transaction>) -> Vec<Transaction> {
    let facts: Vec<Evidence> = transactions.iter().map(Evidence::new).collect();
    let mut debits: IndexMap<&str, &Evidence> = IndexMap::new();
    for f in facts
        .iter()
        .filter(|f| f.tx.direction == Direction::Debit && !f.tx.is_reversal)
    {
        debits.insert(&f.key, f);
    }
    let refunds = facts.iter().filter(|f| {
        f.tx.direction == Direction::Credit && f.refund && !text::is_blank(&f.reference)
    });
    // Group aliases retain original provider identities after bank/order enrichment.
    let mut references: HashMap<(Provider, String, String), Vec<&Evidence>> = HashMap::new();
    fn register<'a>(
        references: &mut HashMap<(Provider, String, String), Vec<&'a Evidence>>,
        provider: Provider,
        id: &str,
        debit: &'a Evidence,
    ) {
        let short = text::after(id, ":");
        let aliases = if short == id {
            vec![id]
        } else {
            vec![id, short]
        };
        for alias in aliases {
            references
                .entry((provider, alias.to_string(), debit.tx.money.currency.clone()))
                .or_default()
                .push(debit);
        }
    }
    for debit in debits.values() {
        register(
            &mut references,
            debit.tx.provider,
            &debit.tx.provider_transaction_id,
            debit,
        );
        for group in json::opt_array(&debit.payload, "groupedTransactions")
            .into_iter()
            .flatten()
            .filter_map(Value::as_object)
        {
            let Some(provider) =
                json::get_string(group, "provider").and_then(|p| Provider::from_name(&p))
            else {
                continue;
            };
            let id = json::opt_string(group, "providerTransactionId");
            if !text::is_blank(&id) {
                register(&mut references, provider, &id, debit);
            }
        }
    }
    let mut grouped: IndexMap<&str, Vec<&Transaction>> = IndexMap::new();
    for credit in refunds {
        if !credit.tx.is_confirmed && !json::opt_bool(&credit.payload, "verifiedRefund") {
            continue;
        }
        let mut seen = HashSet::new();
        let found: Vec<&&Evidence> = references
            .get(&(
                credit.tx.provider,
                credit.reference.clone(),
                credit.tx.money.currency.clone(),
            ))
            .into_iter()
            .flatten()
            .filter(|d| seen.insert(d.key.as_str()))
            .filter(|d| {
                compatible_account(&d.tx, &credit.tx) && credit.tx.occurred_at >= d.tx.occurred_at
            })
            .collect();
        let [debit] = found[..] else { continue };
        grouped.entry(&debit.key).or_default().push(&credit.tx);
    }
    let mut used = HashSet::new();
    let adjusted: Vec<Transaction> = facts
        .iter()
        .map(|f| {
            let debit = &f.tx;
            let credits = grouped
                .get(f.key.as_str())
                .map(Vec::as_slice)
                .unwrap_or_default();
            let refunded: i128 = credits.iter().map(|c| c.money.amount_minor as i128).sum();
            if credits.is_empty() || refunded > debit.money.amount_minor as i128 {
                return debit.clone();
            }
            used.extend(credits.iter().map(|c| c.key()));
            let refunded = refunded as i64;
            let mut p = f.payload.clone();
            p.insert(
                "grossPaidAmountMinor".into(),
                debit.money.amount_minor.into(),
            );
            p.insert("refundedAmountMinor".into(), refunded.into());
            let mut groups = json::opt_array(&p, "groupedTransactions")
                .cloned()
                .unwrap_or_else(|| vec![group_entry(debit, "Original Charge", None)]);
            groups.extend(
                credits
                    .iter()
                    .map(|c| group_entry(c, "Partial Refund", None)),
            );
            p.insert("groupedTransactions".into(), Value::Array(groups));
            let remaining = debit.money.amount_minor - refunded;
            let mut money = debit.money.clone();
            if remaining > 0 {
                money.amount_minor = remaining;
            }
            Transaction {
                money,
                is_reversal: remaining == 0,
                description: if remaining == 0 {
                    format!("{} (Reversed)", debit.description)
                } else {
                    debit.description.clone()
                },
                raw_payload: json::write_object(&p),
                ..debit.clone()
            }
        })
        .collect();
    adjusted
        .into_iter()
        .filter(|t| !used.contains(&t.key()))
        .collect()
}

pub fn merge_grouped_transaction(
    primary: &Transaction,
    secondary: &Transaction,
    secondary_provider: Provider,
) -> Transaction {
    let p = payload(primary);
    let mut grouped: Vec<Value> = match json::opt_array(&p, "groupedTransactions") {
        Some(existing) if !existing.is_empty() => {
            existing.iter().filter(|g| g.is_object()).cloned().collect()
        }
        _ => {
            let role = match primary.provider {
                Provider::Shopee if json::opt_string(&p, "origin") == "shopee-digital-api" => {
                    "Digital Purchase"
                }
                Provider::Shopee => "Marketplace Order",
                Provider::Gojek | Provider::Grab => "Trip / Ride",
                Provider::Jago => "Transaction",
            };
            vec![group_entry(primary, role, None)]
        }
    };
    let present = grouped.iter().filter_map(Value::as_object).any(|g| {
        json::opt_string(g, "provider") == secondary_provider.name()
            && json::opt_string(g, "providerTransactionId") == secondary.provider_transaction_id
    });
    if !present {
        let role = if secondary_provider == Provider::Jago {
            if secondary.card_last4.is_some() {
                "Card Payment"
            } else {
                "Bank Payment"
            }
        } else if WALLET_ORIGINS.contains(&json::opt_string(&payload(secondary), "origin").as_str())
        {
            "Wallet Payment"
        } else {
            "Linked Record"
        };
        grouped.push(group_entry(secondary, role, Some(secondary_provider)));
    }
    let mut merged = p;
    merged.insert("groupedTransactions".into(), Value::Array(grouped));
    if let Some(pocket) = &secondary.pocket {
        if text::is_blank(&json::opt_string(&merged, "pocketName")) {
            merged.insert("pocketName".into(), Value::String(pocket.name.clone()));
        }
    }
    if let Some(card) = &secondary.card_last4 {
        if text::is_blank(&json::opt_string(&merged, "cardLast4")) {
            merged.insert("cardLast4".into(), Value::String(card.clone()));
        }
    }
    Transaction {
        money: secondary.money.clone(),
        occurred_at: secondary.occurred_at,
        canonical_key: Some(secondary.key()),
        is_reversal: secondary.is_reversal,
        is_confirmed: secondary.is_confirmed,
        user_note: secondary
            .user_note
            .clone()
            .or_else(|| primary.user_note.clone()),
        classification_is_manual: secondary.classification_is_manual
            || primary.classification_is_manual,
        category: if secondary.classification_is_manual {
            secondary.category.clone()
        } else if primary.classification_is_manual {
            primary.category.clone()
        } else {
            secondary
                .category
                .clone()
                .or_else(|| primary.category.clone())
        },
        ai_reasoning: secondary
            .ai_reasoning
            .clone()
            .or_else(|| primary.ai_reasoning.clone()),
        card_last4: primary
            .card_last4
            .clone()
            .or_else(|| secondary.card_last4.clone()),
        pocket: primary.pocket.clone().or_else(|| secondary.pocket.clone()),
        is_qris: primary.is_qris || secondary.is_qris,
        raw_payload: json::write_object(&merged),
        ..primary.clone()
    }
}

/// One source record inside a merged row's `groupedTransactions`.
pub fn group_entry(tx: &Transaction, role: &str, provider: Option<Provider>) -> Value {
    let provider = provider.unwrap_or(tx.provider);
    let p = json::parse_object(&tx.raw_payload);
    let s = |name: &str| p.as_ref().map(|p| json::opt_string(p, name));
    let present = |value: Option<String>| value.filter(|v| v != "null" && !text::is_blank(v));
    let subtitle = match (provider, s("shopName"), s("pickupLocation")) {
        (Provider::Shopee, Some(shop), _) if !text::is_blank(&shop) => {
            let items = p
                .as_ref()
                .and_then(|p| json::opt_array(p, "items"))
                .map_or(0, Vec::len);
            if items > 1 {
                format!("{shop} ({items} items)")
            } else {
                shop
            }
        }
        (Provider::Gojek, _, Some(pickup)) if !text::is_blank(&pickup) => {
            format!("{pickup} to {}", s("dropoffLocation").unwrap_or_default())
        }
        _ => {
            let card = present(tx.card_last4.clone().or_else(|| s("cardLast4")))
                .map(|c| format!("Card {c}"));
            let pocket = tx
                .pocket
                .as_ref()
                .map(|p| p.name.clone())
                .or_else(|| present(s("pocketName")));
            let joined = [card, pocket]
                .into_iter()
                .flatten()
                .collect::<Vec<_>>()
                .join(" - ");
            text::or_if_blank(joined, || tx.description.clone())
        }
    };
    let mut entry = Obj::new();
    let mut put = |name: &str, value: Value| {
        entry.insert(name.into(), value);
    };
    put("provider", provider.name().into());
    put("role", role.into());
    put(
        "providerTransactionId",
        tx.provider_transaction_id.clone().into(),
    );
    put("description", tx.description.clone().into());
    put("subtitle", subtitle.into());
    put("direction", tx.direction.name().into());
    put("amountMinor", tx.money.amount_minor.into());
    put("currencyCode", tx.money.currency.clone().into());
    put("occurredAtEpochMillis", tx.occurred_at.into());
    if let Some(pocket) = &tx.pocket {
        put("pocketName", pocket.name.clone().into());
    }
    if let Some(card) = &tx.card_last4 {
        put("cardLast4", card.clone().into());
    }
    put("isQris", tx.is_qris.into());
    put("rawPayload", tx.raw_payload.clone().into());
    Value::Object(entry)
}

fn is_matching_provider(bank: &Transaction, target: Provider) -> bool {
    let text = text::lower(&format!("{} {}", bank.description, bank.raw_payload));
    match target {
        Provider::Shopee => text.contains("shopee"),
        Provider::Gojek => ["gojek", "goride", "gocar", "gofood", "gopay", "gobills"]
            .iter()
            .any(|w| text.contains(w)),
        Provider::Grab => ["grab", "ovo"].iter().any(|w| text.contains(w)),
        Provider::Jago => false,
    }
}
