#![cfg_attr(not(feature = "uniffi"), forbid(unsafe_code))]

#[cfg(feature = "uniffi")]
uniffi::setup_scaffolding!();

#[cfg(feature = "uniffi")]
pub mod uniffi_meshcore;

pub mod channel_sender;
pub mod dedup;
pub mod grapheme;
pub mod identity;
pub mod log_redaction;
pub mod maidenhead;
pub mod mcoimg;
pub mod mecp;
pub mod mecp_catalog;
pub mod media;
pub mod meshcore_url;
pub mod meshseq;
pub mod ocv;
pub mod path_encoding;
pub mod quick_reply;
pub mod radio_options;
pub mod reactions;
pub mod rf;
pub mod url_safety;

pub use {channel_sender::*, dedup::*, identity::*};
