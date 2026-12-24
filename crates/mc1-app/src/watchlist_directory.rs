use mc1_store::backup::dto::ContactDto;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::watchlist::zc_vcontact_public_key;
pub use mc1_store::store::{WatchlistFailureEntry, WatchlistFailureKind};
use meshcore::ContactType;
use std::cmp::Ordering;
use std::collections::BTreeMap;

pub const OWNER_INFO_MIN_FIRMWARE_LEVEL: u8 = 2;
pub const WATCHLIST_SELF_TELEMETRY_CHANNEL: i64 = 1;
pub const WATCHLIST_OWNER_INFO_TTL_SECS: u32 = 7 * 24 * 60 * 60;

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistRefreshScope {
    All,
    SkippingFailed,
    FailedOnly,
    Contacts(Vec<UuidBytes>),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WatchlistFailureRecord {
    pub kind: WatchlistFailureKind,
    pub failed_at_unix: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistPartialMissing {
    Battery,
    Firmware,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistTargetOutcome {
    Succeeded,
    Partial(WatchlistPartialMissing),
    Failed(WatchlistFailureKind),
    Cancelled,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistPhase {
    CheckingStatus,
    LoggingInDirect,
    FetchingStatus,
    FetchingFirmware,
    FetchingTelemetry,
}

pub fn is_watchlist_eligible(contact: &ContactDto, self_public_key: Option<&[u8]>) -> bool {
    match ContactType::from_byte(contact.type_raw_value) {
        ContactType::Repeater => true,
        ContactType::Chat => self_public_key
            .and_then(zc_vcontact_public_key)
            .is_none_or(|vpk| contact.public_key.as_slice() != vpk.as_slice()),
        _ => false,
    }
}

pub fn watchlist_display_name(contact: &ContactDto) -> &str {
    contact
        .nickname
        .as_deref()
        .filter(|n| !n.is_empty())
        .unwrap_or(&contact.name)
}

pub fn cmp_watchlist_refresh_order(lhs: &ContactDto, rhs: &ContactDto) -> Ordering {
    let lr = lhs.type_raw_value == ContactType::Repeater.as_byte();
    let rr = rhs.type_raw_value == ContactType::Repeater.as_byte();
    rr.cmp(&lr)
        .then_with(|| {
            watchlist_display_name(lhs)
                .to_lowercase()
                .cmp(&watchlist_display_name(rhs).to_lowercase())
        })
        .then_with(|| lhs.id.cmp(&rhs.id))
}

pub fn select_watchlist_targets(
    contacts: Vec<ContactDto>,
    radio_id: UuidBytes,
    self_public_key: Option<&[u8]>,
    scope: WatchlistRefreshScope,
    failures: &BTreeMap<UuidBytes, WatchlistFailureRecord>,
) -> Vec<ContactDto> {
    let mut targets: Vec<_> = contacts
        .into_iter()
        .filter(|c| {
            c.radio_id == radio_id
                && c.is_my_node
                && is_watchlist_eligible(c, self_public_key)
                && match &scope {
                    WatchlistRefreshScope::All => true,
                    WatchlistRefreshScope::SkippingFailed => !failures.contains_key(&c.id),
                    WatchlistRefreshScope::FailedOnly => failures.contains_key(&c.id),
                    WatchlistRefreshScope::Contacts(ids) => ids.contains(&c.id),
                }
        })
        .collect();
    targets.sort_by(cmp_watchlist_refresh_order);
    targets
}
