use std::collections::{BTreeMap, BTreeSet};

use crate::codec::uuid_v4::UuidBytes;
use crate::error::StorageError;
use mc1_codecs::{ChannelId, ChannelSlotIndex};
use meshcore::{ChannelInfo, ChannelSecret, Secret};

pub const PUBLIC_CHANNEL_SECRET: [u8; 16] = [
    0x8b, 0x33, 0x87, 0xe9, 0xc5, 0xcd, 0xea, 0x6a, 0xc9, 0xe5, 0xed, 0xba, 0xa1, 0x15, 0xcd, 0x72,
];

#[derive(
    Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, serde::Serialize, serde::Deserialize,
)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ChannelKind {
    #[serde(rename = "public")]
    Public,
    #[serde(rename = "hashtag")]
    Hashtag,
    #[serde(rename = "private")]
    Private,
}

impl ChannelKind {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Public => "public",
            Self::Hashtag => "hashtag",
            Self::Private => "private",
        }
    }

    pub fn from_sql_str(raw: &str) -> Result<Self, StorageError> {
        match raw {
            "public" => Ok(Self::Public),
            "hashtag" => Ok(Self::Hashtag),
            "private" => Ok(Self::Private),
            _ => Err(StorageError::InvalidData("unknown channel kind")),
        }
    }

    pub fn classify(name: &str, secret: &[u8]) -> Self {
        let canon = canonical_channel_secret(secret);
        if canon == PUBLIC_CHANNEL_SECRET.as_slice() {
            return Self::Public;
        }
        if let Some(body) = name.strip_prefix('#')
            && !body.is_empty()
        {
            if canon == meshcore::hashtag_channel_secret(name).as_slice() {
                return Self::Hashtag;
            }
            let lower = name.to_lowercase();
            if lower != name && canon == meshcore::hashtag_channel_secret(&lower).as_slice() {
                return Self::Hashtag;
            }
        }
        Self::Private
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RadioChannelSlotBinding {
    pub slot_index: u8,
    pub channel_id: UuidBytes,
}

#[derive(
    Debug,
    Clone,
    PartialEq,
    Eq,
    PartialOrd,
    Ord,
    Hash,
    Default,
    serde::Serialize,
    serde::Deserialize,
)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(tag = "mode", content = "name")]
pub enum FloodScope {
    #[default]
    #[serde(rename = "inherit")]
    Inherit,
    #[serde(rename = "unscoped")]
    Unscoped,
    #[serde(rename = "named")]
    Named(String),
}

impl FloodScope {
    pub fn named(raw: &str) -> Self {
        let trimmed = raw.trim();
        if trimmed == "*" {
            Self::Unscoped
        } else if trimmed.is_empty() || trimmed == "<null>" {
            Self::Inherit
        } else {
            Self::Named(trimmed.to_owned())
        }
    }

    pub fn normalize(self) -> Self {
        match self {
            Self::Inherit => Self::Inherit,
            Self::Unscoped => Self::Unscoped,
            Self::Named(name) => Self::named(&name),
        }
    }

    pub fn normalize_default_scope_name(raw: Option<&str>) -> Option<String> {
        let trimmed = raw?.trim();
        if trimmed.is_empty() || trimmed == "*" || trimmed == "<null>" {
            None
        } else {
            Some(trimmed.to_owned())
        }
    }

    pub fn from_default_scope_name(raw: Option<&str>) -> Self {
        match Self::normalize_default_scope_name(raw) {
            Some(name) => Self::Named(name),
            None => Self::Unscoped,
        }
    }

    pub fn from_legacy(mode: Option<&str>, region: Option<&str>) -> Self {
        let normalized_region = region
            .map(str::trim)
            .filter(|s| !s.is_empty() && *s != "<null>");
        match mode.map(str::trim) {
            Some("allRegions" | "unscoped") => Self::Unscoped,
            Some("specific" | "named") => match normalized_region {
                Some("*") => Self::Unscoped,
                Some(name) => Self::Named(name.to_owned()),
                None => Self::Inherit,
            },
            Some("inherit") | None | Some("") => match normalized_region {
                Some("*") => Self::Unscoped,
                Some(name) => Self::Named(name.to_owned()),
                None => Self::Inherit,
            },
            _ => Self::Inherit,
        }
    }

    pub fn to_sql_string(&self) -> String {
        match self.clone().normalize() {
            Self::Inherit => "inherit".to_owned(),
            Self::Unscoped => "unscoped".to_owned(),
            Self::Named(name) => format!("named:{name}"),
        }
    }

    pub fn from_sql_str(raw: &str) -> Result<Self, StorageError> {
        match raw {
            "inherit" => Ok(Self::Inherit),
            "unscoped" => Ok(Self::Unscoped),
            _ => {
                let Some(name) = raw.strip_prefix("named:") else {
                    return Err(StorageError::InvalidData("unknown flood_scope"));
                };
                match Self::named(name) {
                    Self::Named(valid) => Ok(Self::Named(valid)),
                    Self::Unscoped => Ok(Self::Unscoped),
                    Self::Inherit => Err(StorageError::InvalidData("empty named flood_scope")),
                }
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PersistedChannelSlot {
    pub id: ChannelId,
    pub slot: ChannelSlotIndex,
    pub name: String,
    pub secret: ChannelSecret,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ChannelSlotUpsert {
    InsertNew {
        slot: ChannelSlotIndex,
        name: String,
        secret: Secret<[u8; 16]>,
    },
    UpdateSameSecret {
        id: ChannelId,
        slot: ChannelSlotIndex,
        name: String,
    },
    ReassignExisting {
        id: ChannelId,
        slot: ChannelSlotIndex,
        name: String,
        secret: Secret<[u8; 16]>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ChannelSlotDeletion {
    pub channel_id: ChannelId,
    pub slot: ChannelSlotIndex,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ChannelBatchSyncPlan {
    pub upserts: Vec<ChannelSlotUpsert>,
    pub deletions: Vec<ChannelSlotDeletion>,
    pub message_wipes: Vec<ChannelSlotIndex>,
    pub occupant_changed_slots: BTreeSet<ChannelSlotIndex>,
}

pub fn canonical_channel_secret(secret: &[u8]) -> &[u8] {
    if secret.len() == 32 && secret[16..].iter().all(|&b| b == 0) {
        &secret[..16]
    } else {
        secret
    }
}

pub fn is_empty_zero_secret_channel(name: &str, secret: &[u8]) -> bool {
    (name.trim().is_empty() || name.starts_with('\0')) && secret.iter().all(|&b| b == 0)
}

pub fn normalize_legacy_channel_secret(
    name: &str,
    secret: &[u8],
    legacy_slot: Option<u8>,
) -> Vec<u8> {
    let canon = canonical_channel_secret(secret);
    if legacy_slot == Some(0)
        && canon == [0u8; 16].as_slice()
        && name.trim().eq_ignore_ascii_case("Public")
    {
        return PUBLIC_CHANNEL_SECRET.to_vec();
    }
    canon.to_vec()
}

pub fn canonical_channel_secret_key(secret: &[u8]) -> Option<&[u8]> {
    let canon = canonical_channel_secret(secret);
    canon.iter().any(|&b| b != 0).then_some(canon)
}

pub(crate) fn channel_secrets_match(stored_secret: &[u8], radio_secret: &[u8; 16]) -> bool {
    canonical_channel_secret(stored_secret) == radio_secret
}

pub fn diff_channel_slots(
    prior: &[PersistedChannelSlot],
    configured: &[ChannelInfo],
    unconfigured: &[ChannelSlotIndex],
    prune_beyond: Option<ChannelSlotIndex>,
) -> ChannelBatchSyncPlan {
    let prior_by_slot: BTreeMap<ChannelSlotIndex, &PersistedChannelSlot> =
        prior.iter().map(|row| (row.slot, row)).collect();
    let mut surviving_slots: BTreeSet<ChannelSlotIndex> = prior_by_slot.keys().copied().collect();
    let mut configured_slots = BTreeSet::new();

    let mut upserts = Vec::with_capacity(configured.len());
    let mut deletions = Vec::new();
    let mut message_wipes = Vec::new();
    let mut occupant_changed_slots = BTreeSet::new();

    for info in configured {
        let slot = ChannelSlotIndex(info.index);
        if prune_beyond.is_some_and(|limit| slot.0 >= limit.0) || !configured_slots.insert(slot) {
            continue;
        }
        match prior_by_slot.get(&slot).copied() {
            Some(prior_row) if channel_secrets_match(prior_row.secret.as_slice(), &info.secret) => {
                upserts.push(ChannelSlotUpsert::UpdateSameSecret {
                    id: prior_row.id,
                    slot,
                    name: info.name.clone(),
                });
            }
            Some(prior_row) => {
                upserts.push(ChannelSlotUpsert::ReassignExisting {
                    id: prior_row.id,
                    slot,
                    name: info.name.clone(),
                    secret: info.secret.clone(),
                });
                occupant_changed_slots.insert(slot);
                message_wipes.push(slot);
            }
            None => {
                surviving_slots.insert(slot);
                upserts.push(ChannelSlotUpsert::InsertNew {
                    slot,
                    name: info.name.clone(),
                    secret: info.secret.clone(),
                });
            }
        }
    }

    let mut unconfigured_or_pruned: BTreeSet<ChannelSlotIndex> = unconfigured
        .iter()
        .copied()
        .filter(|slot| !configured_slots.contains(slot))
        .collect();
    if let Some(limit) = prune_beyond {
        for &slot in &surviving_slots {
            if slot.0 >= limit.0 {
                unconfigured_or_pruned.insert(slot);
            }
        }
    }

    for slot in unconfigured_or_pruned {
        message_wipes.push(slot);
        if let Some(prior_row) = prior_by_slot.get(&slot).copied() {
            deletions.push(ChannelSlotDeletion {
                channel_id: prior_row.id,
                slot,
            });
            occupant_changed_slots.insert(slot);
        }
    }

    ChannelBatchSyncPlan {
        upserts,
        deletions,
        message_wipes,
        occupant_changed_slots,
    }
}
