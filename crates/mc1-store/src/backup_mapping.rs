use std::collections::{BTreeMap, BTreeSet};

use mc1_codecs::{PublicKey, RadioId};

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct BackupDeviceCandidate {
    pub radio_id: RadioId,
    pub public_key: PublicKey,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, thiserror::Error)]
pub enum RadioIdMappingError {
    #[error("corrupt backup manifest: distinct public keys share one radio ID")]
    CollidingRadioId {
        radio_id: RadioId,
        first_public_key: PublicKey,
        colliding_public_key: PublicKey,
    },
    #[error("failed to mint fresh radio ID")]
    UuidGenerationFailed,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Hash)]
pub struct RadioIdMappingPlan {
    pub mapping: BTreeMap<RadioId, RadioId>,
    pub unmatched_indices: Vec<usize>,
    pub duplicate_device_count: usize,
}

pub fn build_radio_id_mapping(
    backup_devices: &[BackupDeviceCandidate],
    local_device_radio_ids_by_public_key: &BTreeMap<PublicKey, RadioId>,
    local_radio_ids: &BTreeSet<RadioId>,
) -> Result<RadioIdMappingPlan, RadioIdMappingError> {
    build_radio_id_mapping_with_minter(
        backup_devices,
        local_device_radio_ids_by_public_key,
        local_radio_ids,
        || {
            crate::codec::uuid_v4::new_uuid_v4()
                .map(RadioId)
                .map_err(|_| RadioIdMappingError::UuidGenerationFailed)
        },
    )
}

pub fn build_radio_id_mapping_with_minter<F>(
    backup_devices: &[BackupDeviceCandidate],
    local_device_radio_ids_by_public_key: &BTreeMap<PublicKey, RadioId>,
    local_radio_ids: &BTreeSet<RadioId>,
    mut mint_radio_id: F,
) -> Result<RadioIdMappingPlan, RadioIdMappingError>
where
    F: FnMut() -> Result<RadioId, RadioIdMappingError>,
{
    let mut owner_pk_by_radio_id: BTreeMap<RadioId, PublicKey> = BTreeMap::new();
    for dev in backup_devices {
        match owner_pk_by_radio_id.get(&dev.radio_id) {
            Some(&first_public_key) if first_public_key != dev.public_key => {
                return Err(RadioIdMappingError::CollidingRadioId {
                    radio_id: dev.radio_id,
                    first_public_key,
                    colliding_public_key: dev.public_key,
                });
            }
            None => {
                owner_pk_by_radio_id.insert(dev.radio_id, dev.public_key);
            }
            Some(_) => {}
        }
    }

    let mut mapping = BTreeMap::new();
    let mut unmatched_indices = Vec::new();
    let mut unmatched_candidates = Vec::new();
    let mut first_radio_id_by_public_key: BTreeMap<PublicKey, RadioId> = BTreeMap::new();
    let mut duplicate_device_count = 0usize;
    let mut occupied_local_rids: BTreeSet<RadioId> = local_radio_ids.clone();
    occupied_local_rids.extend(local_device_radio_ids_by_public_key.values().copied());
    let mut used_radio_ids = occupied_local_rids.clone();
    used_radio_ids.extend(backup_devices.iter().map(|d| d.radio_id));

    fn record_dup(
        first_by_pk: &BTreeMap<PublicKey, RadioId>,
        mapping: &mut BTreeMap<RadioId, RadioId>,
        dup_count: &mut usize,
        pk: &PublicKey,
        rid: RadioId,
    ) -> bool {
        let Some(&first) = first_by_pk.get(pk) else {
            return false;
        };
        *dup_count = dup_count.saturating_add(1);
        if let Some(&winner) = mapping.get(&first) {
            mapping.entry(rid).or_insert(winner);
        }
        true
    }

    for (idx, dev) in backup_devices.iter().enumerate() {
        let Some(&local_rid) = local_device_radio_ids_by_public_key.get(&dev.public_key) else {
            unmatched_candidates.push((idx, *dev));
            continue;
        };
        if !record_dup(
            &first_radio_id_by_public_key,
            &mut mapping,
            &mut duplicate_device_count,
            &dev.public_key,
            dev.radio_id,
        ) {
            first_radio_id_by_public_key.insert(dev.public_key, dev.radio_id);
            mapping.entry(dev.radio_id).or_insert(local_rid);
        }
    }

    for (idx, dev) in unmatched_candidates {
        if record_dup(
            &first_radio_id_by_public_key,
            &mut mapping,
            &mut duplicate_device_count,
            &dev.public_key,
            dev.radio_id,
        ) {
            continue;
        }
        first_radio_id_by_public_key.insert(dev.public_key, dev.radio_id);
        let target_rid = if occupied_local_rids.contains(&dev.radio_id) {
            let mut fresh = mint_radio_id()?;
            while !used_radio_ids.insert(fresh) {
                fresh = mint_radio_id()?;
            }
            fresh
        } else {
            used_radio_ids.insert(dev.radio_id);
            dev.radio_id
        };
        mapping.insert(dev.radio_id, target_rid);
        unmatched_indices.push(idx);
    }

    Ok(RadioIdMappingPlan {
        mapping,
        unmatched_indices,
        duplicate_device_count,
    })
}

pub fn remap_radio_id(mapping: &BTreeMap<RadioId, RadioId>, current: RadioId) -> RadioId {
    mapping.get(&current).copied().unwrap_or(current)
}
