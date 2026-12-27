//! What the app shows about payments: list rows, the detail page and the month analysis. Port of
//! `transactionHumanLine`, `transactionTags`, `paymentRowAmount`, `TransactionDetailPage` and `BudgetAnalyzer`.

use indexmap::IndexMap;
use serde_json::{json, Value};

use crate::analysis::{Snapshot, AI_REASON_PREFIX, MERCHANT_REASON_PREFIX, TRUSTED_ABOVE_PERCENT};
use crate::json::{self, Obj};
use crate::model::{
    Direction, Money, Provider, Transaction, TransactionType, INTERNAL_TRANSFER_CODES,
    WALLET_FUNDING_CODES,
};
use crate::text;
use crate::time;

const SEP: &str = " - ";

/// `optText`: a missing value or the word "null" reads as nothing.
pub(crate) fn opt_text(o: &Obj, name: &str) -> String {
    if json::is_null(o, name) {
        return String::new();
    }
    let value = json::opt_string(o, name);
    if text::equals_ignore_case(text::trim(&value), "null") {
        String::new()
    } else {
        value
    }
}

/// Java regex `\s`.
pub(crate) fn is_space(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\u{b}' | '\u{c}' | '\r')
}

/// One-line title for lists and detail headers.
pub fn title(tx: &Transaction) -> String {
    let payload = json::parse_object(&tx.raw_payload);
    let built = payload.as_ref().and_then(line_from_payload);
    // An import that stored a missing description as the word "null" is the same as having none.
    let description = Some(text::trim(&tx.description))
        .filter(|d| !text::equals_ignore_case(d, "null"))
        .unwrap_or_default();
    let normalized = normalize(built.as_deref().unwrap_or(description));
    let mut line = if text::is_blank(&normalized) {
        description.to_string()
    } else {
        normalized
    };
    if text::is_blank(&line) && tx.provider == Provider::Gojek {
        line = opaque_title(payload.as_ref());
    }
    if is_opaque_fallback(&line) {
        line = opaque_title(payload.as_ref());
    }
    line
}

/// Jago-only GoPay rows carry no merchant; "004 - Gopay - Generic Jago payment" is Jago's own note.
fn is_opaque_fallback(title: &str) -> bool {
    text::contains_ignore_case(title, "Generic Jago payment")
        || text::equals_ignore_case(title, "Gopay Tabungan Transaction")
}

fn opaque_title(payload: Option<&Obj>) -> String {
    let pocket = payload
        .map(|p| text::trim(&opt_text(p, "pocketName")).to_string())
        .unwrap_or_default();
    if text::is_blank(&pocket) || text::equals_ignore_case(&pocket, "GoPay Tabungan") {
        "GoPay Payment".into()
    } else {
        format!("GoPay Payment{SEP}{pocket}")
    }
}

fn line_from_payload(payload: &Obj) -> Option<String> {
    let merchant = usable_merchant(&opt_text(payload, "merchantName"))
        .or_else(|| qris_merchant_hint(payload))
        .or_else(|| usable_merchant(&opt_text(payload, "counterpart")));
    // The title shows the merchant; the details show the payment method.
    if merchant.is_some() {
        return merchant;
    }
    let order = opt_text(payload, "orderDisplayDescription");
    if !text::is_blank(&order) {
        return Some(text::trim(&order).to_string());
    }
    let shop = text::or_if_blank(opt_text(payload, "shopName"), || {
        opt_text(payload, "restaurantName")
    });
    let items = json::opt_array(payload, "items");
    if !text::is_blank(&shop) || items.is_some_and(|i| !i.is_empty()) {
        let product = primary_item(items);
        let line = [shop.as_str(), product.as_str()]
            .into_iter()
            .filter(|s| !text::is_blank(s))
            .collect::<Vec<_>>()
            .join(SEP);
        if !text::is_blank(&line) {
            return Some(line);
        }
    }
    let pickup = opt_text(payload, "pickupLocation");
    let pickup = text::trim(&pickup);
    let dropoff = opt_text(payload, "dropoffLocation");
    let dropoff = text::trim(&dropoff);
    if !text::is_blank(pickup) {
        let route = if text::is_blank(dropoff) {
            pickup.to_string()
        } else {
            format!("{pickup} to {dropoff}")
        };
        let tier = opt_text(payload, "serviceTier");
        let tier = text::trim(&tier);
        return Some(if text::is_blank(tier) {
            route
        } else {
            format!("{tier}{SEP}{route}")
        });
    }
    None
}

/// `\s*-\s*qr?is\s*$`, case-insensitive.
pub(crate) fn strip_qris_suffix(text: &str) -> &str {
    let t = text.trim_end_matches(is_space);
    let lower = t.to_ascii_lowercase();
    let Some(rest) = lower
        .strip_suffix("is")
        .and_then(|r| r.strip_suffix('r').or(Some(r)))
        .and_then(|r| r.strip_suffix('q'))
    else {
        return text;
    };
    let rest = rest.trim_end_matches(is_space);
    match rest.strip_suffix('-') {
        Some(r) => &t[..r.trim_end_matches(is_space).len()],
        None => text,
    }
}

/// `\s+[a-z]{0,3}\d{3,6}\s*$`, case-insensitive.
pub(crate) fn strip_terminal_number(text: &str) -> &str {
    let t = text.trim_end_matches(is_space);
    let digits = t.len() - t.trim_end_matches(|c: char| c.is_ascii_digit()).len();
    if !(3..=6).contains(&digits) {
        return text;
    }
    let start = t.len() - digits;
    let head = &t[..start];
    let letters = head.len()
        - head
            .trim_end_matches(|c: char| c.is_ascii_alphabetic())
            .len();
    for take in (0..=letters.min(3)).rev() {
        let before = &head[..head.len() - take];
        if before.ends_with(is_space) {
            return before.trim_end_matches(is_space);
        }
    }
    text
}

/// QRIS card rows carry the acquirer in `counterpart`; the seller is in `localized`, e.g. "CIRCLE K - JAK0922 - QRIS".
fn qris_merchant_hint(payload: &Obj) -> Option<String> {
    if !json::opt_bool(payload, "isQris") {
        return None;
    }
    let localized = opt_text(payload, "localized");
    let localized = text::trim(&localized);
    if text::is_blank(localized) {
        return None;
    }
    let cleaned = text::trim(strip_terminal_number(strip_qris_suffix(localized))).to_string();
    if text::is_blank(&cleaned) || usable_merchant(&cleaned).is_none() {
        return None;
    }
    // Uppercase descriptors read better title-cased; mixed-case ones keep their casing.
    let titled = if cleaned == cleaned.to_uppercase() {
        cleaned
            .to_lowercase()
            .split(" - ")
            .map(|part| {
                part.split(' ')
                    .map(title_word)
                    .collect::<Vec<_>>()
                    .join(" ")
            })
            .collect::<Vec<_>>()
            .join(" - ")
    } else {
        cleaned
    };
    // The acquirer's own name, if it is the only remaining term, is not a merchant either.
    let lowered = titled.to_lowercase();
    let acquirers = [
        "bank bca",
        "bank mandiri",
        "bank bni",
        "bank bri",
        "bsi",
        "bank syariah",
        "bank syariah indonesia",
        "bank jago",
    ];
    if acquirers.contains(&lowered.trim_matches([' ', '-'])) {
        return None;
    }
    Some(titled)
}

pub(crate) fn title_word(word: &str) -> String {
    if word.encode_utf16().count() <= 3 && word.chars().all(char::is_numeric) {
        return word.to_string();
    }
    let lower = word.to_lowercase();
    let mut chars = lower.chars();
    match chars.next() {
        Some(first) if first.is_lowercase() => {
            let mut upper = first.to_uppercase();
            let single = (upper.len() == 1)
                .then(|| upper.next())
                .flatten()
                .unwrap_or(first);
            std::iter::once(single).chain(chars).collect()
        }
        _ => lower,
    }
}

/// Values stored as merchant evidence that describe nothing are not titles.
pub(crate) fn usable_merchant(raw: &str) -> Option<String> {
    let trimmed = text::trim(raw);
    let useless = text::is_blank(trimmed)
        || trimmed.contains("••")
        || text::contains_ignore_case(trimmed, "Generic Jago payment")
        || text::contains_ignore_case(trimmed, "Gopay Tabungan Transaction")
        || text::equals_ignore_case(trimmed, "GoPay")
        || text::equals_ignore_case(trimmed, "GOPAY_SAVINGS_TRANSACTION");
    (!useless).then(|| trimmed.to_string())
}

fn primary_item(items: Option<&Vec<Value>>) -> String {
    let Some(items) = items.filter(|i| !i.is_empty()) else {
        return String::new();
    };
    let first = items[0]
        .as_object()
        .map(|o| text::trim(&opt_text(o, "name")).to_string())
        .unwrap_or_default();
    if text::is_blank(&first) {
        return String::new();
    }
    match items.len() - 1 {
        0 => first,
        extra => format!("{first} (+{extra} more)"),
    }
}

/// Removes every `\s*\(Reversed\)\s*`, case-insensitive.
pub(crate) fn strip_reversal_markers(text: &str) -> String {
    const MARKER: &str = "(reversed)";
    let mut out = String::new();
    let mut rest = text;
    while let Some(at) = rest.to_ascii_lowercase().find(MARKER) {
        out.push_str(rest[..at].trim_end_matches(is_space));
        rest = rest[at + MARKER.len()..].trim_start_matches(is_space);
    }
    out.push_str(rest);
    out
}

fn normalize(text: &str) -> String {
    let line = text::trim(text);
    if text::is_blank(line) {
        return String::new();
    }
    let line = strip_reversal_markers(line);
    // Rows saved by older versions joined their parts with a dot.
    let mut line = text::trim(&line).replace(['·', '•'], "-");
    // `^([^:]+):\s+` becomes "$1 - ".
    if let Some(colon) = line.find(':').filter(|&c| c > 0) {
        let after = &line[colon + 1..];
        let rest = after.trim_start_matches(is_space);
        if rest.len() < after.len() {
            line = format!("{}{SEP}{rest}", &line[..colon]);
        }
    }
    let mut parts: Vec<&str> = Vec::new();
    for part in line
        .split('-')
        .map(|p| text::trim(p.trim_matches(is_space)))
        .filter(|p| !text::is_blank(p))
    {
        if !parts
            .last()
            .is_some_and(|last| text::equals_ignore_case(last, part))
        {
            parts.push(part);
        }
    }
    parts.join(SEP)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TagKind {
    Reversed,
    Refund,
    Transfer,
    PartialRefund,
    Grouped,
    Card,
}

impl TagKind {
    pub fn name(self) -> &'static str {
        match self {
            TagKind::Reversed => "REVERSED",
            TagKind::Refund => "REFUND",
            TagKind::Transfer => "TRANSFER",
            TagKind::PartialRefund => "PARTIAL_REFUND",
            TagKind::Grouped => "GROUPED",
            TagKind::Card => "CARD",
        }
    }
}

/// Short facts shown before a payment title.
pub fn tags(tx: &Transaction) -> Vec<(TagKind, String)> {
    let payload = json::parse_object(&tx.raw_payload);
    let credit = tx.direction == Direction::Credit;
    let reversed = tx.is_reversed_record();
    // Follows the accounting type, so source codes and the user's own override both count.
    let transfer = tx.is_confirmed && tx.tx_type() == TransactionType::Transfer;
    // Only the reference-matched refund path records refundedAmountMinor.
    let partial = !reversed
        && !credit
        && payload
            .as_ref()
            .is_some_and(|p| json::opt_long(p, "refundedAmountMinor", 0) > 0);
    let grouped = payload
        .as_ref()
        .and_then(|p| json::opt_array(p, "groupedTransactions"))
        .is_some_and(|g| g.len() > 1);
    let card = tx
        .card_last4
        .clone()
        .or_else(|| payload.as_ref().map(|p| json::opt_string(p, "cardLast4")))
        .map(|c| text::trim(&c).to_string())
        .filter(|c| c.chars().count() == 4 && c.chars().all(char::is_numeric));
    let mut tags: Vec<(TagKind, String)> = Vec::new();
    if reversed {
        tags.push(if credit {
            (TagKind::Refund, "Refund".into())
        } else {
            (TagKind::Reversed, "Reversed".into())
        });
    } else if transfer {
        tags.push((TagKind::Transfer, "Transfer".into()));
    } else if partial {
        tags.push((TagKind::PartialRefund, "Partial refund".into()));
    } else if grouped {
        tags.push((TagKind::Grouped, "Grouped".into()));
    }
    if let Some(card) = card {
        tags.push((TagKind::Card, card));
    }
    tags
}

/// Digits grouped by dots, as Indonesian formats them.
fn grouped(mut n: u64) -> String {
    let mut groups = Vec::new();
    loop {
        if n < 1000 {
            groups.push(n.to_string());
            break;
        }
        groups.push(format!("{:03}", n % 1000));
        n /= 1000;
    }
    groups.reverse();
    groups.join(".")
}

/// Currency symbols the id-ID locale uses and each currency's minor digits.
fn currency(code: &str) -> (&str, u32) {
    match code {
        "USD" => ("US$", 2),
        "EUR" => ("€", 2),
        "GBP" => ("£", 2),
        "JPY" => ("JP¥", 0),
        "AUD" => ("AU$", 2),
        "SGD" => ("SGD", 2),
        "MYR" => ("MYR", 2),
        "KRW" => ("₩", 0),
        "CNY" => ("CN¥", 2),
        "HKD" => ("HK$", 2),
        "INR" => ("Rs", 2),
        _ => (code, 2),
    }
}

/// `formatMoney`: whole rupiah, other currencies in Indonesian style.
pub fn money(m: &Money) -> String {
    let amount = m.amount_minor.unsigned_abs();
    let sign = if m.amount_minor < 0 { "-" } else { "" };
    if m.currency == "IDR" {
        return format!("{sign}Rp{}", grouped(amount / 100));
    }
    let (symbol, digits) = currency(&m.currency);
    let scale = 10u64.pow(digits);
    let (whole, fraction) = (amount / scale, amount % scale);
    if fraction == 0 {
        format!("{sign}{symbol}{}", grouped(whole))
    } else {
        format!(
            "{sign}{symbol}{},{:0width$}",
            grouped(whole),
            fraction,
            width = digits as usize
        )
    }
}

/// `paymentRowAmount`: a reversing credit is still incoming money; only a voided charge nets to zero.
pub fn amount(tx: &Transaction) -> String {
    let credit = tx.direction == Direction::Credit;
    if !credit && tx.is_reversed_record() {
        return "Rp0".into();
    }
    format!("{}{}", if credit { "+" } else { "" }, money(&tx.money))
}

/// "HH:mm" in Jakarta.
pub fn clock(millis: i64) -> String {
    let (_, minute) = time::jakarta(millis);
    format!("{:02}:{:02}", minute / 60, minute % 60)
}

const WEEKDAYS: [&str; 7] = [
    "Monday",
    "Tuesday",
    "Wednesday",
    "Thursday",
    "Friday",
    "Saturday",
    "Sunday",
];
const MONTHS: [&str; 12] = [
    "January",
    "February",
    "March",
    "April",
    "May",
    "June",
    "July",
    "August",
    "September",
    "October",
    "November",
    "December",
];

fn day_number(millis: i64) -> i64 {
    let ((y, m, d), _) = time::jakarta(millis);
    time::days_from_civil(y, m, d)
}

/// "Today", "Yesterday", or "Wednesday, 9 December 2026".
pub fn day_label(day: i64, today: i64) -> String {
    match today - day {
        0 => "Today".into(),
        1 => "Yesterday".into(),
        _ => {
            let (y, m, d) = time::civil_from_days(day);
            // 1970-01-01 was a Thursday.
            let weekday = WEEKDAYS[(day + 3).rem_euclid(7) as usize];
            format!("{weekday}, {d} {} {y}", MONTHS[m as usize - 1])
        }
    }
}

/// Reversed charges and own transfers aren't spending: no category, and a muted amount.
fn moved_money(tx: &Transaction) -> bool {
    tx.is_reversed_record() || tx.tx_type() == TransactionType::Transfer
}

fn tone(tx: &Transaction) -> &'static str {
    if moved_money(tx) {
        "muted"
    } else if tx.direction == Direction::Credit {
        "income"
    } else {
        "expense"
    }
}

const INTERNAL_TAGS: [TagKind; 4] = [
    TagKind::Reversed,
    TagKind::Refund,
    TagKind::Transfer,
    TagKind::PartialRefund,
];
const UNCATEGORIZED: &str = "Uncategorized";

/// `detailText`: a plain value with something in it.
fn detail_text(o: &Obj, name: &str) -> Option<String> {
    let value = match o.get(name)? {
        Value::String(_) | Value::Number(_) | Value::Bool(_) => json::opt_string(o, name),
        _ => return None,
    };
    Some(text::trim(&value).to_string()).filter(|v| !v.is_empty())
}

fn nonblank(value: Option<&String>) -> Option<&str> {
    value.map(String::as_str).filter(|v| !text::is_blank(v))
}

fn rupiah(amount_minor: i64) -> String {
    money(&Money {
        amount_minor,
        currency: "IDR".into(),
    })
}

/// "d MMM yyyy, HH:mm" in Jakarta.
fn date_time(millis: i64) -> String {
    let ((y, m, d), _) = time::jakarta(millis);
    format!(
        "{d} {} {y}, {}",
        &MONTHS[m as usize - 1][..3],
        clock(millis)
    )
}

/// "yyyy-MM-dd" in Jakarta.
pub(crate) fn iso_day(millis: i64) -> String {
    let ((y, m, d), _) = time::jakarta(millis);
    format!("{y:04}-{m:02}-{d:02}")
}

/// Store item prices are whole rupiah, sometimes with an "Rp" prefix.
fn item_price(raw: &str) -> String {
    let digits = text::trim(raw)
        .strip_prefix("Rp")
        .unwrap_or(text::trim(raw));
    match text::trim(digits)
        .parse::<i64>()
        .ok()
        .and_then(|n| n.checked_mul(100))
    {
        Some(minor) if minor >= 0 => rupiah(minor),
        _ => raw.to_string(),
    }
}

/// Parser bookkeeping that would match every row from a source, or put internal codes on screen.
const INTERNAL_PAYLOAD_KEYS: [&str; 20] = [
    "origin",
    "provider",
    "code",
    "pocketId",
    "role",
    "direction",
    "currencyCode",
    "paymentEvidence",
    "paymentStatus",
    "paymentDirection",
    "timestampKind",
    "timePrecision",
    "refundState",
    "orderMatchEvidence",
    "sourceTxType",
    "sourceCoreTxType",
    "sourceListType",
    "sourceChargeSource",
    "f1",
    "f22",
];

fn payload_strings(value: &Value, out: &mut Vec<String>) {
    match value {
        Value::Object(o) => {
            for (key, child) in o {
                if INTERNAL_PAYLOAD_KEYS.contains(&key.as_str()) {
                    continue;
                }
                match child {
                    // Grouped records keep each source's payload as a JSON string.
                    Value::String(raw) if key == "rawPayload" => {
                        if let Ok(nested) = serde_json::from_str::<Value>(raw) {
                            payload_strings(&nested, out);
                        }
                    }
                    _ => payload_strings(child, out),
                }
            }
        }
        Value::Array(a) => a.iter().for_each(|v| payload_strings(v, out)),
        Value::String(s) if !text::is_blank(s) => out.push(s.clone()),
        _ => {}
    }
}

/// The payment method filters, as `PaymentMethod.matches` has them.
fn methods(tx: &Transaction, payload: Option<&Obj>) -> Vec<&'static str> {
    let flag = |name: &str| payload.is_some_and(|p| json::opt_bool(p, name));
    let field = |name: &str| {
        payload
            .map(|p| json::opt_string(p, name))
            .unwrap_or_default()
    };
    let (code, paid_by) = (field("code"), field("paymentMethod"));
    let hive_code = payload
        .and_then(|p| json::opt_object(p, "fields"))
        .map(|f| json::opt_string(f, "f1"))
        .unwrap_or_default();
    let text_field = |name: &str| payload.map(|p| opt_text(p, name)).unwrap_or_default();
    let starts = |prefix: &str| text::starts_with_ignore_case(&tx.description, prefix);
    let is = |value: &str, wanted: &str| text::equals_ignore_case(value, wanted);
    let mut methods = Vec::new();
    if tx.is_qris
        || flag("isQris")
        || is(&hive_code, "QRD01")
        || is(&code, "QRD01")
        || is(&paid_by, "QRIS")
        || starts("QRIS")
    {
        methods.push("QRIS");
    }
    if flag("isPocketTransfer")
        || flag("isWalletFunding")
        || flag("isOwnTransfer")
        || ["Transfer", "Top Up", "Pocket", "Savings"].contains(&paid_by.as_str())
        || INTERNAL_TRANSFER_CODES.contains(&code.as_str())
        || WALLET_FUNDING_CODES.contains(&code.as_str())
        || ["OTD10", "TFD70", "TFC51", "WTD01", "WTC01"].contains(&code.as_str())
        || ["Pocket Transfer:", "Transfer ", "Top up", "Topup"]
            .iter()
            .any(|p| starts(p))
    {
        methods.push("TRANSFER");
    }
    if tx.card_last4.is_some()
        || !text::is_blank(&text_field("cardLast4"))
        || !text::is_blank(&text_field("cardMask"))
        || ["Visa Debit", "Credit Card", "Card"].contains(&paid_by.as_str())
        || ["PSD02", "PSD02-R"].contains(&code.as_str())
    {
        methods.push("CARD");
    }
    methods
}

/// Why money that is not an expense stays out of spending.
fn accounting_label(tx: &Transaction, payload: Option<&Obj>) -> Option<&'static str> {
    if tx.is_expense() {
        return None;
    }
    let flag = |name: &str| payload.is_some_and(|p| json::opt_bool(p, name));
    let code = payload
        .map(|p| json::opt_string(p, "code"))
        .unwrap_or_default();
    let code = code.as_str();
    let internal = payload
        .and_then(|p| json::opt_object(p, "fields"))
        .is_some_and(|f| json::opt_string(f, "f22") == "INTERNAL");
    let credit = tx.direction == Direction::Credit;
    Some(if tx.is_reversed_record() {
        if credit {
            "Incoming reversal"
        } else {
            "Reversed"
        }
    } else if credit {
        "Incoming"
    } else if tx.money.currency != "IDR" {
        "Outside IDR spending"
    } else if flag("isWalletFunding") || WALLET_FUNDING_CODES.contains(&code) {
        "Wallet funding"
    } else if flag("isPocketTransfer")
        || text::starts_with_ignore_case(&tx.description, "Pocket Transfer:")
    {
        "Pocket transfer"
    } else if INTERNAL_TRANSFER_CODES.contains(&code) || internal {
        "Transfer"
    } else {
        "Not included in spending"
    })
}

/// Where a shown category came from, and the model's sentence about it.
fn category_origin(tx: &Transaction, s: &Snapshot) -> (Option<String>, Option<String>) {
    let key = tx.key();
    if tx.classification_is_manual || s.manual_categories.contains(&key) {
        return (Some("Set by you".into()), None);
    }
    let own = s.reasons.get(&key);
    let reason = own.or_else(|| {
        tx.ai_reasoning
            .as_ref()
            .filter(|_| !s.categories.contains_key(&key))
    });
    let from_ai = reason.and_then(|r| r.strip_prefix(AI_REASON_PREFIX));
    let from_merchant = reason.and_then(|r| r.strip_prefix(MERCHANT_REASON_PREFIX));
    let sentence = own
        .and_then(|r| {
            r.strip_prefix(AI_REASON_PREFIX)
                .or_else(|| r.strip_prefix(MERCHANT_REASON_PREFIX))
        })
        .map(|r| text::trim(r).to_string());
    if !tx.is_expense() && !tx.is_income() {
        return (None, sentence);
    }
    let sure = |label: &str, percent: Option<i32>| {
        percent.map_or(label.to_string(), |p| format!("{label}, {p}% sure"))
    };
    let confidence = s.ai_records.get(&key).and_then(|r| r.confidence);
    let caption = match confidence {
        Some(c) if c <= TRUSTED_ABOVE_PERCENT => Some(sure("Needs review", confidence)),
        _ if from_merchant.is_some() => Some("Same merchant".into()),
        _ if from_ai.is_some() => Some(sure("Suggested by AI", confidence)),
        _ => None,
    };
    (caption, sentence)
}

fn linked_role(entry: &Obj) -> String {
    let role = json::opt_string(entry, "role");
    match role.as_str() {
        "Payment" | "Order details" | "Receipt" | "Refund" => role.clone(),
        "Original Charge" => "Original charge".into(),
        "Partial Refund" => "Partial refund".into(),
        "Card Payment" => "Card payment".into(),
        "Wallet Payment" => "Wallet payment".into(),
        "Merchant Payment" => "Merchant payment".into(),
        "Digital Purchase" => "Digital purchase".into(),
        "Bank Payment" if json::opt_string(entry, "provider") == Provider::Jago.name() => {
            "Bank payment".into()
        }
        "Marketplace Order" => "Order details".into(),
        _ if role.starts_with("From ") || role.starts_with("To ") => role.clone(),
        _ => "Source record".into(),
    }
}

fn group_record(entry: &Obj) -> Option<(String, Transaction)> {
    let present = |name: &str| detail_text(entry, name);
    let mut tx = Transaction::new(
        Provider::from_name(&json::get_string(entry, "provider")?)?,
        json::get_string(entry, "providerTransactionId")?,
        Direction::from_name(&json::get_string(entry, "direction")?)?,
        Money::new(
            json::get_long(entry, "amountMinor")?,
            present("currencyCode").unwrap_or_else(|| "IDR".into()),
        )
        .ok()?,
        json::get_long(entry, "occurredAtEpochMillis")?,
        json::get_string(entry, "description")?,
        present("rawPayload").unwrap_or_else(|| "{}".into()),
        None,
    )
    .ok()?;
    tx.is_qris = json::opt_bool(entry, "isQris");
    tx.card_last4 = present("cardLast4");
    Some((linked_role(entry), tx))
}

/// The source records behind one merged row, and the net when money moved both ways.
fn group(tx: &Transaction, payload: Option<&Obj>) -> (Vec<Value>, Option<Value>) {
    let entries = payload
        .and_then(|p| json::opt_array(p, "groupedTransactions"))
        .filter(|g| g.len() > 1);
    let records: Vec<_> = entries
        .into_iter()
        .flatten()
        .filter_map(Value::as_object)
        .filter_map(group_record)
        .collect();
    if records.len() < 2 {
        return (Vec::new(), None);
    }
    let mixed = records
        .iter()
        .any(|(_, r)| r.direction != records[0].1.direction);
    let one_currency = records
        .iter()
        .all(|(_, r)| r.money.currency == records[0].1.money.currency);
    let net = (mixed && one_currency).then(|| {
        let net: i64 = records
            .iter()
            .map(|(_, r)| {
                if r.direction == Direction::Debit {
                    r.money.amount_minor
                } else {
                    -r.money.amount_minor
                }
            })
            .sum();
        let shown = money(&Money {
            amount_minor: net.abs(),
            currency: records[0].1.money.currency.clone(),
        });
        json!({ "amount": if net < 0 { format!("+{shown}") } else { shown }, "credit": net < 0 })
    });
    let day = iso_day(tx.occurred_at);
    let rows = records
        .iter()
        .map(|(role, r)| {
            let credit = r.direction == Direction::Credit;
            json!({
                "role": role,
                "provider": r.provider.name(),
                "providerName": r.provider.display_name(),
                "title": title(r),
                "when": if iso_day(r.occurred_at) == day { clock(r.occurred_at) } else { date_time(r.occurred_at) },
                "amount": format!("{}{}", if credit { "+" } else { "" }, money(&r.money)),
                "credit": credit,
            })
        })
        .collect();
    (rows, net)
}

/// Everything the list and the detail page show about one payment.
pub fn record(tx: &Transaction, s: &Snapshot, today: i64) -> Value {
    let payload = json::parse_object(&tx.raw_payload);
    let payload = payload.as_ref();
    let title = title(tx);
    let tags = tags(tx);
    let field = |name: &str| payload.and_then(|p| detail_text(p, name));
    let array = |name: &str| {
        payload
            .and_then(|p| json::opt_array(p, name))
            .filter(|a| !a.is_empty())
    };
    let (pickup, dropoff) = (field("pickupLocation"), field("dropoffLocation"));
    let trip = pickup.zip(dropoff).map(|(pickup, dropoff)| json!({ "tier": field("serviceTier"), "pickup": pickup, "dropoff": dropoff }));
    let items = array("items");
    let shop = field("shopName")
        .or_else(|| field("restaurantName"))
        .filter(|shop| items.is_some() && !text::starts_with_ignore_case(&title, shop));
    let item_rows: Vec<Value> = items
        .into_iter()
        .flatten()
        .filter_map(Value::as_object)
        .filter_map(|i| {
            let name = detail_text(i, "name")?;
            Some(json!({ "name": name, "qty": detail_text(i, "qty"), "price": detail_text(i, "price").map(|p| item_price(&p)) }))
        })
        .collect();
    // Detail rows are the fallback for payments with no route and no items.
    let details: Vec<Value> = array("detailViewItems")
        .filter(|_| trip.is_none() && items.is_none())
        .into_iter()
        .flatten()
        .filter_map(Value::as_object)
        .filter_map(|row| {
            let value = detail_text(row, "value")?;
            Some(json!({ "label": detail_text(row, "title").or_else(|| detail_text(row, "label")), "value": value }))
        })
        .collect();
    let mut facts: Vec<(&str, String)> = Vec::new();
    if let Some(method) = field("sourcePaymentMethod").or_else(|| field("paymentMethod")) {
        facts.push(("Payment method", method));
    }
    if let Some(other) = field("counterpart").filter(|c| !text::contains_ignore_case(&title, c)) {
        facts.push(("Counterpart", other));
    }
    if let Some(pocket) = &tx.pocket {
        facts.push(("Pocket", pocket.name.clone()));
    }
    if let Some(note) = field("notes").filter(|_| items.is_none()) {
        facts.push(("Source note", note));
    }
    let (records, net) = group(tx, payload);
    let explanation = (!records.is_empty() && tx.canonical_key.is_some() && tx.is_expense())
        .then_some("Counted once in spending.");
    let status_tag = tags.iter().any(|(k, _)| INTERNAL_TAGS.contains(k));
    let original = (tx.direction == Direction::Debit
        && tx.is_reversed_record()
        && records.is_empty())
    .then(|| {
        let gross = payload.map_or(0, |p| json::opt_long(p, "grossPaidAmountMinor", 0));
        money(&Money {
            amount_minor: if gross > 0 {
                gross
            } else {
                tx.money.amount_minor
            },
            currency: tx.money.currency.clone(),
        })
    });
    let category = nonblank(tx.category.as_ref());
    let (caption, reason) = category_origin(tx, s);
    let note = nonblank(tx.user_note.as_ref());
    let mut search = vec![
        title.clone(),
        tx.description.clone(),
        tx.provider.display_name().into(),
        money(&tx.money),
    ];
    search.extend(
        [
            tx.card_last4.as_deref(),
            note,
            category,
            tx.is_qris.then_some("QRIS"),
        ]
        .into_iter()
        .flatten()
        .map(str::to_string),
    );
    match serde_json::from_str::<Value>(&tx.raw_payload) {
        Ok(value) => payload_strings(&value, &mut search),
        Err(_) => search.push(tx.raw_payload.clone()),
    }
    json!({
        "key": tx.key(),
        "provider": tx.provider.name(),
        "providerName": tx.provider.display_name(),
        "title": title,
        "tags": tags.iter().map(|(k, l)| json!({ "kind": k.name(), "label": l })).collect::<Vec<_>>(),
        "amount": amount(tx),
        "tone": tone(tx),
        "time": clock(tx.occurred_at),
        "date": date_time(tx.occurred_at),
        "day": iso_day(tx.occurred_at),
        "dayLabel": day_label(day_number(tx.occurred_at), today),
        "minor": tx.money.amount_minor,
        "currency": tx.money.currency,
        "direction": tx.direction.name(),
        "type": tx.tx_type().name(),
        "typeOverridden": s.type_overrides.contains_key(&tx.key()),
        "expense": tx.is_expense(),
        "income": tx.is_income(),
        "category": category,
        "moved": moved_money(tx),
        "manual": tx.classification_is_manual,
        "caption": caption,
        "reason": reason,
        "note": note,
        "methods": methods(tx, payload),
        "search": search.join("\n"),
        "accounting": if status_tag { None } else { accounting_label(tx, payload) },
        "originalCharge": original,
        "trip": trip,
        "items": item_rows,
        "shop": shop,
        "orderNote": field("notes").filter(|_| items.is_some()),
        "details": details,
        "facts": facts,
        "reference": tx.provider_transaction_id,
        "card": tx.card_last4,
        "records": records,
        "net": net,
        "explanation": explanation,
    })
}

/// Confirmed payments, newest first, with the categories the pickers offer.
pub fn records(transactions: &[Transaction], s: &Snapshot, now: i64) -> Value {
    let today = day_number(now);
    json!({
        "categories": { "expense": s.custom_categories, "income": s.income_categories, "icons": s.category_icons },
        "knowledge": s.knowledge,
        "records": transactions.iter().filter(|t| t.is_confirmed).map(|t| record(t, s, today)).collect::<Vec<_>>(),
    })
}

/// Largest remainder, so whole percentages add up to 100.
fn percentages(amounts: &[i64]) -> Vec<i64> {
    let total: i64 = amounts.iter().sum();
    if total <= 0 {
        return vec![0; amounts.len()];
    }
    let exact: Vec<f64> = amounts
        .iter()
        .map(|&a| a as f64 * 100.0 / total as f64)
        .collect();
    let mut floors: Vec<i64> = exact.iter().map(|&e| e as i64).collect();
    let spare = (100 - floors.iter().sum::<i64>()).clamp(0, amounts.len() as i64) as usize;
    let mut order: Vec<usize> = (0..amounts.len()).collect();
    order.sort_by(|&a, &b| {
        let rest = |i: usize| exact[i] - exact[i].floor();
        rest(b)
            .total_cmp(&rest(a))
            .then(amounts[b].cmp(&amounts[a]))
    });
    for &i in order.iter().take(spare) {
        floors[i] += 1;
    }
    floors
}

fn category_totals<'a>(
    transactions: &'a [Transaction],
    month: &str,
    kind: TransactionType,
) -> IndexMap<&'a str, i64> {
    let mut totals = IndexMap::new();
    for tx in transactions
        .iter()
        .filter(|t| t.is_confirmed && t.tx_type() == kind && t.money.currency == "IDR")
    {
        if iso_day(tx.occurred_at).starts_with(month) {
            *totals
                .entry(tx.category.as_deref().unwrap_or(UNCATEGORIZED))
                .or_insert(0) += tx.money.amount_minor;
        }
    }
    totals
}

/// One month ("yyyy-MM") of expenses or income by category, as the Analysis screen shows it:
/// the seven largest, then "Others". Port of `BudgetAnalyzer` and `SpendingChartLogic`.
pub fn month(
    transactions: &[Transaction],
    month: &str,
    kind: TransactionType,
) -> Result<Value, String> {
    let (year, number) = month
        .split_once('-')
        .filter(|(y, m)| y.len() == 4 && m.len() == 2)
        .and_then(|(y, m)| Some((y.parse::<i32>().ok()?, m.parse::<u32>().ok()?)))
        .filter(|(_, m)| (1..=12).contains(m))
        .ok_or("A month looks like 2026-12")?;
    let previous = if number == 1 {
        format!("{:04}-12", year - 1)
    } else {
        format!("{year:04}-{:02}", number - 1)
    };
    let mut sorted: Vec<(&str, i64)> = category_totals(transactions, month, kind)
        .into_iter()
        .collect();
    sorted.sort_by_key(|&(_, amount)| std::cmp::Reverse(amount));
    let total: i64 = sorted.iter().map(|c| c.1).sum();
    let before: i64 = category_totals(transactions, &previous, kind)
        .values()
        .sum();
    // Name, amount, the categories it stands for, and whether it is the merged rest.
    let mut slices: Vec<(&str, i64, Vec<&str>, bool)> = sorted
        .iter()
        .take(7)
        .map(|&(name, amount)| (name, amount, vec![name], false))
        .collect();
    if sorted.len() > 7 {
        let rest = &sorted[7..];
        slices.push((
            "Others",
            rest.iter().map(|c| c.1).sum(),
            rest.iter().map(|c| c.0).collect(),
            true,
        ));
    }
    let shares = percentages(&slices.iter().map(|s| s.1).collect::<Vec<_>>());
    Ok(json!({
        "month": month,
        "title": format!("{} {year}", MONTHS[number as usize - 1]),
        "total": rupiah(total),
        "totalMinor": total,
        "all": sorted.iter().map(|(name, minor)| json!({ "name": name, "minor": minor })).collect::<Vec<_>>(),
        "delta": (before > 0).then(|| (total - before) as f64 / before as f64 * 100.0),
        "slices": slices.iter().zip(shares).map(|((name, minor, categories, other), percent)| json!({
            "name": name,
            "minor": minor,
            "amount": rupiah(*minor),
            "percent": percent,
            "other": other,
            "categories": categories,
        })).collect::<Vec<_>>(),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tx(description: &str, payload: &str) -> Transaction {
        Transaction::new(
            Provider::Jago,
            "1".into(),
            Direction::Debit,
            Money::new(1_234_500, "IDR".into()).unwrap(),
            0,
            description.into(),
            payload.into(),
            None,
        )
        .unwrap()
    }

    #[test]
    fn titles_read_like_the_app() {
        assert_eq!(
            title(&tx(
                "QRIS: CIRCLE K",
                r#"{"isQris":true,"localized":"CIRCLE K - JAK0922 - QRIS","counterpart":"Bank BCA"}"#
            )),
            "Circle K"
        );
        assert_eq!(
            title(&tx(
                "x",
                r#"{"isQris":true,"localized":"WEI QIANG jak0922 - QRIS"}"#
            )),
            "Wei Qiang"
        );
        assert_eq!(
            title(&tx(
                "x",
                r#"{"shopName":"Toko","items":[{"name":"Kabel"},{"name":"Lampu"}]}"#
            )),
            "Toko - Kabel (+1 more)"
        );
        assert_eq!(
            title(&tx("Payment: Kopi · Kopi (Reversed)", "{}")),
            "Payment - Kopi"
        );
        assert_eq!(
            title(&tx(
                "004 - Gopay - Generic Jago payment",
                r#"{"pocketName":"Jajan"}"#
            )),
            "GoPay Payment - Jajan"
        );
        assert_eq!(
            title(&tx(
                "x",
                r#"{"pickupLocation":"Home","dropoffLocation":"Office","serviceTier":"GoRide"}"#
            )),
            "GoRide - Home to Office"
        );
    }

    #[test]
    fn amounts_and_days_read_like_the_app() {
        assert_eq!(amount(&tx("Kopi", "{}")), "Rp12.345");
        assert_eq!(money(&Money::new(1_250, "USD".into()).unwrap()), "US$12,50");
        assert_eq!(clock(0), "07:00");
        let day = time::days_from_civil(2026, 12, 9);
        assert_eq!(day_label(day, day + 2), "Wednesday, 9 December 2026");
        assert_eq!(day_label(day, day + 1), "Yesterday");
    }
}
