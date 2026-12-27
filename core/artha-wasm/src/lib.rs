//! The Rust core for the browser and the Worker. JavaScript does the HTTP and drawing; everything else happens here.

use artha_core::link::{self, Offer};
use artha_core::mirror::{self, Mirror, Step};
use artha_core::model::TransactionType;
use artha_core::sync::{SyncKey, IV_BYTES};
use artha_core::{analysis, review, view};
use wasm_bindgen::prelude::*;

#[wasm_bindgen(js_name = unreachableMessage)]
pub fn unreachable_message() -> String {
    mirror::UNREACHABLE.into()
}

fn error(message: String) -> JsError {
    JsError::new(&message)
}

/// One person's data on this Worker, read with their sync key.
#[wasm_bindgen]
pub struct Client {
    mirror: Mirror,
}

#[wasm_bindgen]
impl Client {
    /// Opens the data with the sync key, and talks to the Worker with this device's own token.
    #[wasm_bindgen(constructor)]
    pub fn new(secret: &str, token: &str) -> Result<Client, JsError> {
        Ok(Client {
            mirror: Mirror::linked(SyncKey::new(secret).map_err(error)?, token.into()),
        })
    }

    pub fn token(&self) -> String {
        self.mirror.token().into()
    }

    /// The body to POST to `/sync`.
    #[wasm_bindgen(js_name = pullRequest)]
    pub fn pull_request(&mut self) -> String {
        self.mirror.pull_request()
    }

    /// The body to POST to `/sync` to save a change (see `analysis::edit` for the fields).
    /// `iv` must be 12 fresh bytes from `crypto.getRandomValues`.
    #[wasm_bindgen(js_name = editRequest)]
    pub fn edit_request(
        &mut self,
        field: &str,
        key: &str,
        value: Option<String>,
        now: f64,
        iv: &[u8],
    ) -> Result<String, JsError> {
        let iv: [u8; IV_BYTES] = iv
            .try_into()
            .map_err(|_| JsError::new("An edit needs 12 random bytes"))?;
        self.mirror
            .edit_request(field, key, value.as_deref(), now as i64, iv)
            .map_err(error)
    }

    /// The changes that reset the categories, as a JSON array of `[field, key, value]` for `editRequest`.
    #[wasm_bindgen(js_name = resetEdits)]
    pub fn reset_edits(&self) -> String {
        serde_json::json!(analysis::reset_edits(self.mirror.snapshot())).to_string()
    }

    /// Takes the Worker's reply: "more" and "reset" mean ask again, "done" means everything is here.
    pub fn receive(&mut self, status: u16, body: &str) -> Result<String, JsError> {
        Ok(match self.mirror.receive(status, body).map_err(error)? {
            Step::More => "more",
            Step::Reset => "reset",
            Step::Done => "done",
        }
        .into())
    }

    /// Every payment and the categories, as JSON.
    pub fn records(&mut self, now: f64) -> Result<String, JsError> {
        let projection = self.mirror.projection().map_err(error)?;
        Ok(view::records(&projection.transactions, self.mirror.snapshot(), now as i64).to_string())
    }

    /// One month ("yyyy-MM") by category, for "EXPENSE" or "INCOME", as JSON.
    pub fn month(&mut self, month: &str, kind: &str) -> Result<String, JsError> {
        let kind = kind_named(kind)?;
        let projection = self.mirror.projection().map_err(error)?;
        Ok(view::month(&projection.transactions, month, kind)
            .map_err(error)?
            .to_string())
    }

    /// The payments of one month the AI was unsure about, as JSON.
    pub fn review(&mut self, month: &str) -> Result<String, JsError> {
        let projection = self.mirror.projection().map_err(error)?;
        Ok(review::queue(&projection.transactions, self.mirror.snapshot(), month).to_string())
    }

    /// One month by merchant, for "EXPENSE" or "INCOME", as JSON.
    pub fn merchants(&mut self, month: &str, kind: &str) -> Result<String, JsError> {
        let kind = kind_named(kind)?;
        let projection = self.mirror.projection().map_err(error)?;
        Ok(review::groups(
            &projection.transactions,
            self.mirror.snapshot(),
            month,
            kind,
        )
        .to_string())
    }
}

fn kind_named(name: &str) -> Result<TransactionType, JsError> {
    TransactionType::from_name(name)
        .filter(|kind| *kind != TransactionType::Transfer)
        .ok_or_else(|| JsError::new("Choose EXPENSE or INCOME"))
}

/// The QR code this browser shows until a phone that already syncs scans it.
#[wasm_bindgen]
pub struct Pairing {
    offer: Offer,
}

#[wasm_bindgen]
impl Pairing {
    /// `random` must be [link::OFFER_RANDOM] bytes from `crypto.getRandomValues`.
    #[wasm_bindgen(constructor)]
    pub fn new(host: &str, name: &str, random: &[u8]) -> Result<Pairing, JsError> {
        Ok(Pairing {
            offer: Offer::new(host, name, random).map_err(error)?,
        })
    }

    #[wasm_bindgen(getter)]
    pub fn id(&self) -> String {
        self.offer.id.clone()
    }

    #[wasm_bindgen(js_name = qrSvg)]
    pub fn qr_svg(&self) -> String {
        link::qr_svg(&self.offer.code())
    }

    /// Opens the phone's answer and returns `{"secret", "token"}` as JSON to keep.
    pub fn finish(&self, reply: &str) -> Result<String, JsError> {
        let linked = self.offer.open(reply).map_err(error)?;
        Ok(serde_json::json!({ "secret": linked.secret, "token": linked.token }).to_string())
    }
}

#[wasm_bindgen(js_name = offerRandomBytes)]
pub fn offer_random_bytes() -> usize {
    link::OFFER_RANDOM
}
