use std::collections::{BTreeMap, BTreeSet};

use mc1_codecs::{ChannelId, ChannelSlotIndex};
use meshcore::{ChannelInfo, ChannelSecret, Secret};

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ChannelFloodScope {
    #[default]
    Inherit,
    AllRegions,
    Region(String),
}

impl ChannelFloodScope {
    pub fn decompose(&self) -> (&'static str, Option<&str>) {
        match self {
            Self::Inherit => ("inherit", None),
            Self::AllRegions => ("allRegions", None),
            Self::Region(name) => ("specific", Some(name.as_str())),
        }
    }

    pub fn recompose(mode: &str, region: Option<&str>) -> Self {
        match mode {
            "allRegions" => Self::AllRegions,
            "specific" => match region {
                Some(name) if !name.is_empty() => Self::Region(name.to_owned()),
                _ => Self::Inherit,
            },
            _ => Self::Inherit,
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

pub(crate) fn canonical_channel_secret(secret: &[u8]) -> &[u8] {
    if secret.len() == 32 && secret[16..].iter().all(|&b| b == 0) {
        &secret[..16]
    } else {
        secret
    }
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
