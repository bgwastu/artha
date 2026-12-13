//! One payment as a source reported it, plus what reconciliation and the user's edits add.

use crate::json::{self, Obj};
use crate::text;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Provider {
    Jago,
    Gojek,
    Shopee,
    Grab,
}

impl Provider {
    pub const ALL: [Provider; 4] = [
        Provider::Jago,
        Provider::Gojek,
        Provider::Shopee,
        Provider::Grab,
    ];

    pub fn name(self) -> &'static str {
        match self {
            Provider::Jago => "JAGO",
            Provider::Gojek => "GOJEK",
            Provider::Shopee => "SHOPEE",
            Provider::Grab => "GRAB",
        }
    }

    pub fn display_name(self) -> &'static str {
        match self {
            Provider::Jago => "Bank Jago",
            Provider::Gojek => "Gojek",
            Provider::Shopee => "Shopee",
            Provider::Grab => "Grab",
        }
    }

    /// `Provider.valueOf`.
    pub fn from_name(name: &str) -> Option<Provider> {
        Provider::ALL.into_iter().find(|p| p.name() == name)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Direction {
    Credit,
    Debit,
}

impl Direction {
    pub fn name(self) -> &'static str {
        match self {
            Direction::Credit => "CREDIT",
            Direction::Debit => "DEBIT",
        }
    }

    pub fn from_name(name: &str) -> Option<Direction> {
        match name {
            "CREDIT" => Some(Direction::Credit),
            "DEBIT" => Some(Direction::Debit),
            _ => None,
        }
    }

    pub fn opposite(self) -> Direction {
        match self {
            Direction::Credit => Direction::Debit,
            Direction::Debit => Direction::Credit,
        }
    }
}

/// What a payment means for the user's money.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransactionType {
    Transfer,
    Expense,
    Income,
}

impl TransactionType {
    pub fn name(self) -> &'static str {
        match self {
            TransactionType::Transfer => "TRANSFER",
            TransactionType::Expense => "EXPENSE",
            TransactionType::Income => "INCOME",
        }
    }

    pub fn from_name(name: &str) -> Option<TransactionType> {
        match name {
            "TRANSFER" => Some(TransactionType::Transfer),
            "EXPENSE" => Some(TransactionType::Expense),
            "INCOME" => Some(TransactionType::Income),
            _ => None,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Pocket {
    pub id: String,
    pub name: String,
}

impl Pocket {
    pub fn new(id: String, name: String) -> Result<Pocket, String> {
        if text::is_blank(&id) || text::is_blank(&name) {
            return Err("A pocket needs an id and a name".into());
        }
        Ok(Pocket { id, name })
    }
}

/// Positive magnitude in ISO minor units; [Transaction::direction] carries the sign.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct Money {
    pub amount_minor: i64,
    pub currency: String,
}

impl Money {
    pub fn new(amount_minor: i64, currency: String) -> Result<Money, String> {
        if amount_minor <= 0 {
            return Err("Amount must be positive".into());
        }
        if currency.len() != 3 || !currency.bytes().all(|b| b.is_ascii_uppercase()) {
            return Err("Unknown currency".into());
        }
        Ok(Money {
            amount_minor,
            currency,
        })
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Transaction {
    pub provider: Provider,
    pub provider_transaction_id: String,
    pub direction: Direction,
    pub money: Money,
    /// Epoch milliseconds.
    pub occurred_at: i64,
    pub description: String,
    pub raw_payload: String,
    pub pocket: Option<Pocket>,
    pub is_qris: bool,
    pub card_last4: Option<String>,
    pub user_note: Option<String>,
    pub category: Option<String>,
    pub ai_reasoning: Option<String>,
    pub is_reversal: bool,
    pub is_confirmed: bool,
    pub canonical_key: Option<String>,
    pub classification_is_manual: bool,
    /// The user's choice of type; None follows [classify].
    pub type_override: Option<TransactionType>,
}

impl Transaction {
    /// A source row with nothing added yet, checked as `UnifiedTransaction` checks it.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        provider: Provider,
        provider_transaction_id: String,
        direction: Direction,
        money: Money,
        occurred_at: i64,
        description: String,
        raw_payload: String,
        pocket: Option<Pocket>,
    ) -> Result<Transaction, String> {
        if text::is_blank(&provider_transaction_id)
            || text::is_blank(&description)
            || text::is_blank(&raw_payload)
        {
            return Err("A payment needs an id, a description and its source data".into());
        }
        Ok(Transaction {
            provider,
            provider_transaction_id,
            direction,
            money,
            occurred_at,
            description,
            raw_payload,
            pocket,
            is_qris: false,
            card_last4: None,
            user_note: None,
            category: None,
            ai_reasoning: None,
            is_reversal: false,
            is_confirmed: true,
            canonical_key: None,
            classification_is_manual: false,
            type_override: None,
        })
    }

    /// The flags the phone reads back from a stored row (`TransactionEntity.toDomain`).
    pub fn with_stored_flags(mut self) -> Transaction {
        let raw = &self.raw_payload;
        self.is_qris = raw.contains("\"isQris\":true")
            || raw.contains("\"f1\":\"QRD01\"")
            || raw.contains("\"code\":\"QRD01\"");
        self.card_last4 = stored_card(raw);
        self
    }

    pub fn source_key(&self) -> String {
        format!("{}:{}", self.provider.name(), self.provider_transaction_id)
    }

    pub fn key(&self) -> String {
        self.canonical_key
            .clone()
            .unwrap_or_else(|| self.source_key())
    }

    pub fn tx_type(&self) -> TransactionType {
        self.type_override.unwrap_or_else(|| classify(self))
    }

    pub fn is_expense(&self) -> bool {
        self.tx_type() == TransactionType::Expense && self.money.currency == "IDR"
    }

    pub fn is_income(&self) -> bool {
        self.tx_type() == TransactionType::Income && self.money.currency == "IDR"
    }

    /// Reconciled reversals carry the flag; older rows only carry the description marker.
    pub fn is_reversed_record(&self) -> bool {
        self.is_reversal || text::contains_ignore_case(&self.description, "(Reversed)")
    }
}

/// The first `"cardLast4":"dddd"` in the stored payload.
fn stored_card(raw: &str) -> Option<String> {
    const NEEDLE: &str = "\"cardLast4\":\"";
    let mut from = 0;
    while let Some(i) = raw[from..].find(NEEDLE) {
        let start = from + i + NEEDLE.len();
        let digits = raw.get(start..start + 4);
        if let Some(d) = digits {
            if d.bytes().all(|b| b.is_ascii_digit()) && raw[start + 4..].starts_with('"') {
                return Some(d.to_string());
            }
        }
        from = from + i + 1;
    }
    None
}

/// Jago codes for moves between the user's own pockets and deposits.
pub const INTERNAL_TRANSFER_CODES: [&str; 9] = [
    "TDD02", "TDC02", "TDC03", "TDC08", "TDC12", "SAD01", "SAD02", "SAC01", "SAC02",
];
/// Jago codes for top-ups into the user's own e-wallets.
pub const WALLET_FUNDING_CODES: [&str; 4] = ["WTD02", "WTD03", "WTD06", "WTD-AJ-EWALLET"];
/// Interest and its tax: Jago marks them internal, but they are real income and expense.
pub const INTEREST_CODES: [&str; 2] = ["ISC99", "TXD99"];

/// Source evidence only; a user override is applied by [Transaction::tx_type].
pub fn classify(tx: &Transaction) -> TransactionType {
    if !tx.is_confirmed || tx.is_reversed_record() {
        return TransactionType::Transfer;
    }
    let payload: Option<Obj> = json::parse_object(&tx.raw_payload);
    let debit = tx.direction == Direction::Debit;
    let flag = |name: &str| payload.as_ref().is_some_and(|p| json::opt_bool(p, name));
    if flag("isOwnTransfer") {
        return TransactionType::Transfer;
    }
    if debit && flag("untrackedWalletTopUp") {
        return TransactionType::Expense;
    }
    if flag("isWalletFunding") {
        return TransactionType::Transfer;
    }
    if flag("isPocketTransfer")
        || text::starts_with_ignore_case(&tx.description, "Pocket Transfer:")
    {
        return TransactionType::Transfer;
    }
    let code = payload
        .as_ref()
        .map(|p| json::opt_string(p, "code"))
        .unwrap_or_default();
    if INTERNAL_TRANSFER_CODES.contains(&code.as_str())
        || WALLET_FUNDING_CODES.contains(&code.as_str())
    {
        return TransactionType::Transfer;
    }
    let spent = if debit {
        TransactionType::Expense
    } else {
        TransactionType::Income
    };
    if INTEREST_CODES.contains(&code.as_str()) {
        return spent;
    }
    let internal = payload
        .as_ref()
        .and_then(|p| json::opt_object(p, "fields"))
        .is_some_and(|f| json::opt_string(f, "f22") == "INTERNAL");
    if internal {
        TransactionType::Transfer
    } else {
        spent
    }
}
