//! Artha's shared rules: merging bank and wallet records, applying edits, and sync.
//! Kotlin in the Android app is the reference; this crate must give the same results.

pub mod analysis;
pub mod json;
pub mod link;
pub mod mirror;
pub mod model;
pub mod observations;
pub mod projection;
pub mod reconcile;
pub mod review;
pub mod sync;
pub mod text;
pub mod time;
pub mod view;
