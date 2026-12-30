use crate::backup::dto::{ContactNodeType, DiscoveredNodeDto};
use crate::codec::uuid_v4::UuidBytes;
use crate::codec::uuid_v5::derive_discovered_node_id;
use crate::db::{SqliteStore, pool::WriterState, query_all, sql_placeholders};
use crate::error::StorageError;
use crate::store::{CHUNK_BIND_LIMIT, blob_uuid};
use meshcore::MeshContact;
use rusqlite::{OptionalExtension, Row, Transaction, params, types::Value};
use std::collections::{BTreeSet, HashMap, VecDeque};

pub const MAX_PRE_ADVERT_LOG_RX_HOPS: usize = 1_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct PreAdvertLogRxHop {
    pub(crate) hop_count: i64,
    pub(crate) advert_timestamp: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct PreAdvertLogRxEntry {
    seq: u64,
    radio_id: UuidBytes,
    public_key: Vec<u8>,
    hop: PreAdvertLogRxHop,
}

#[derive(Debug, Default)]
pub(crate) struct PreAdvertLogRxHops {
    entries: VecDeque<PreAdvertLogRxEntry>,
    next_seq: u64,
}

pub(crate) fn adopt_inbound_hop(
    stored_hops: Option<i64>,
    stored_ts: Option<u32>,
    incoming_hops: i64,
    incoming_ts: Option<u32>,
) -> Option<(i64, Option<u32>)> {
    let Some(st_ts) = stored_ts else {
        return Some((incoming_hops, incoming_ts));
    };
    let in_ts = incoming_ts?;
    if in_ts > st_ts {
        return Some((incoming_hops, Some(in_ts)));
    }
    if in_ts == st_ts && incoming_hops < stored_hops.unwrap_or(i64::MAX) {
        return Some((incoming_hops, Some(in_ts)));
    }
    None
}

impl PreAdvertLogRxHops {
    pub(crate) fn get(&self, radio_id: UuidBytes, public_key: &[u8]) -> Option<PreAdvertLogRxHop> {
        self.entries
            .iter()
            .find(|e| e.radio_id == radio_id && e.public_key.as_slice() == public_key)
            .map(|e| e.hop)
    }

    pub(crate) fn buffer(
        &mut self,
        radio_id: UuidBytes,
        public_key: Vec<u8>,
        hop_count: i64,
        advert_timestamp: Option<u32>,
    ) {
        if let Some(existing) = self
            .entries
            .iter_mut()
            .find(|e| e.radio_id == radio_id && e.public_key == public_key)
        {
            if let Some((adopted_hops, adopted_ts)) = adopt_inbound_hop(
                Some(existing.hop.hop_count),
                existing.hop.advert_timestamp,
                hop_count,
                advert_timestamp,
            ) {
                existing.hop = PreAdvertLogRxHop {
                    hop_count: adopted_hops,
                    advert_timestamp: adopted_ts,
                };
            }
            return;
        }
        while self.entries.len() >= MAX_PRE_ADVERT_LOG_RX_HOPS {
            self.entries.pop_front();
        }
        let seq = self.next_seq;
        self.next_seq = self.next_seq.wrapping_add(1);
        self.entries.push_back(PreAdvertLogRxEntry {
            seq,
            radio_id,
            public_key,
            hop: PreAdvertLogRxHop {
                hop_count,
                advert_timestamp,
            },
        });
    }

    pub(crate) fn remove(&mut self, radio_id: &UuidBytes, public_key: &[u8]) {
        self.entries
            .retain(|e| !(e.radio_id == *radio_id && e.public_key.as_slice() == public_key));
    }

    pub(crate) fn clear_for_radio(&mut self, radio_id: &UuidBytes) {
        self.entries.retain(|e| e.radio_id != *radio_id);
    }
}

pub const MAX_DISCOVERED_NODES: usize = 1_000;
pub(crate) const DISCOVERED_NODE_SELECT_COLS: &str = "id, radio_id, public_key, name, type_raw_value, last_heard_ms, last_advert_timestamp, latitude, longitude, out_path_length, out_path, inbound_hop_count, inbound_hop_advert_timestamp";

macro_rules! discovered_node_params {
    ($n:expr) => {
        params![
            &$n.id[..],
            &$n.radio_id[..],
            &$n.public_key,
            &$n.name,
            $n.node_type.as_byte(),
            $n.last_heard_ms,
            $n.last_advert_timestamp,
            $n.latitude,
            $n.longitude,
            $n.out_path_length,
            &$n.out_path,
            $n.inbound_hop_count,
            $n.inbound_hop_advert_timestamp
        ]
    };
}
pub(crate) use discovered_node_params;

pub(crate) fn map_discovered_node_row(row: &Row<'_>) -> Result<DiscoveredNodeDto, StorageError> {
    let type_raw: u8 = row.get(4)?;
    let out_len: i64 = row.get(9)?;
    crate::db::row_dto!(row => DiscoveredNodeDto {
        id: u 0, radio_id: u 1, public_key: g 2, name: g 3,
        node_type = ContactNodeType::from_byte(type_raw),
        last_heard_ms: g 5, last_advert_timestamp: g 6, latitude: g 7, longitude: g 8,
        out_path_length = (out_len as i8) as u8, out_path: g 10,
        inbound_hop_count: g 11, inbound_hop_advert_timestamp: g 12,
    })
}

pub(crate) fn insert_discovered_node_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    frame: &MeshContact,
    received_at_ms: i64,
    pending_hop: Option<PreAdvertLogRxHop>,
) -> Result<DiscoveredNodeDto, StorageError> {
    let dto = DiscoveredNodeDto {
        id: derive_discovered_node_id(radio_id, &frame.public_key),
        radio_id: *radio_id,
        public_key: frame.public_key.to_vec(),
        name: frame.advertised_name.clone(),
        node_type: ContactNodeType::from_wire(frame.contact_type),
        last_heard_ms: received_at_ms,
        last_advert_timestamp: frame.last_advertisement_secs,
        latitude: frame.latitude(),
        longitude: frame.longitude(),
        out_path_length: frame.out_path.encoded_len(),
        out_path: frame.out_path.bytes().to_vec(),
        inbound_hop_count: pending_hop.map(|h| h.hop_count),
        inbound_hop_advert_timestamp: pending_hop.and_then(|h| h.advert_timestamp),
    };
    tx.execute(
        "INSERT INTO local_discovered_nodes (id, radio_id, public_key, name, type_raw_value, last_heard_ms, last_advert_timestamp, latitude, longitude, out_path_length, out_path, inbound_hop_count, inbound_hop_advert_timestamp) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13);",
        discovered_node_params!(dto),
    )?;
    Ok(dto)
}

pub(crate) fn enforce_discovered_node_cap_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM local_discovered_nodes WHERE id IN (SELECT id FROM local_discovered_nodes WHERE radio_id = ?1 ORDER BY last_heard_ms ASC, rowid ASC LIMIT MAX(0, (SELECT COUNT(*) FROM local_discovered_nodes WHERE radio_id = ?1) - ?2));",
        params![&radio_id[..], MAX_DISCOVERED_NODES as i64],
    )?;
    Ok(())
}

impl SqliteStore {
    pub fn batch_upsert_discovered_nodes(
        &self,
        radio_id: UuidBytes,
        entries: &[(&MeshContact, i64)],
    ) -> Result<Vec<(DiscoveredNodeDto, bool)>, StorageError> {
        if entries.is_empty() {
            return Ok(Vec::new());
        }
        let mut writer = self.lock_writer()?;
        let WriterState {
            conn,
            pre_advert_log_rx_hops,
            ..
        } = &mut *writer;

        let mut drained_pks: Vec<Vec<u8>> = Vec::new();
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let unique_keys: BTreeSet<Vec<u8>> =
            entries.iter().map(|(f, _)| f.public_key.to_vec()).collect();
        let key_list: Vec<Vec<u8>> = unique_keys.into_iter().collect();
        let mut existing_by_pk: HashMap<Vec<u8>, DiscoveredNodeDto> = HashMap::new();
        for chunk in key_list.chunks(CHUNK_BIND_LIMIT) {
            let sql = format!(
                "SELECT {DISCOVERED_NODE_SELECT_COLS} FROM local_discovered_nodes WHERE radio_id = ?1 AND public_key IN ({});",
                sql_placeholders(chunk.len(), 2)
            );
            let mut values = Vec::with_capacity(chunk.len() + 1);
            values.push(Value::Blob(radio_id.to_vec()));
            values.extend(chunk.iter().cloned().map(Value::Blob));
            for dto in query_all(
                &tx,
                &sql,
                rusqlite::params_from_iter(values),
                map_discovered_node_row,
            )? {
                existing_by_pk.insert(dto.public_key.clone(), dto);
            }
        }

        let mut results = Vec::with_capacity(entries.len());
        let mut inserted_any = false;
        for &(frame, received_at_ms) in entries {
            let pk_vec = frame.public_key.to_vec();
            let pending = pre_advert_log_rx_hops.get(radio_id, &pk_vec);
            if pending.is_some() {
                drained_pks.push(pk_vec.clone());
            }
            let (dto, is_new) = if let Some(mut cur) = existing_by_pk.remove(&pk_vec) {
                if received_at_ms >= cur.last_heard_ms {
                    cur.name = frame.advertised_name.clone();
                    cur.node_type = ContactNodeType::from_wire(frame.contact_type);
                    cur.last_heard_ms = received_at_ms;
                    cur.last_advert_timestamp = frame.last_advertisement_secs;
                    cur.latitude = frame.latitude();
                    cur.longitude = frame.longitude();
                    cur.out_path_length = frame.out_path.encoded_len();
                    cur.out_path = frame.out_path.bytes().to_vec();
                }
                if let Some(hop) = pending
                    && let Some((ah, ats)) = adopt_inbound_hop(
                        cur.inbound_hop_count,
                        cur.inbound_hop_advert_timestamp,
                        hop.hop_count,
                        hop.advert_timestamp,
                    )
                {
                    cur.inbound_hop_count = Some(ah);
                    cur.inbound_hop_advert_timestamp = ats;
                }
                tx.execute(
                    "UPDATE local_discovered_nodes SET name=?2, type_raw_value=?3, last_heard_ms=?4, last_advert_timestamp=?5, latitude=?6, longitude=?7, out_path_length=?8, out_path=?9, inbound_hop_count=?10, inbound_hop_advert_timestamp=?11 WHERE id = ?1;",
                    params![&cur.id[..], &cur.name, cur.node_type.as_byte(), cur.last_heard_ms, cur.last_advert_timestamp, cur.latitude, cur.longitude, i64::from(cur.out_path_length), &cur.out_path, cur.inbound_hop_count, cur.inbound_hop_advert_timestamp],
                )?;
                (cur, false)
            } else {
                let cur =
                    insert_discovered_node_tx(&tx, &radio_id, frame, received_at_ms, pending)?;
                inserted_any = true;
                (cur, true)
            };
            existing_by_pk.insert(pk_vec, dto.clone());
            results.push((dto, is_new));
        }
        if inserted_any {
            enforce_discovered_node_cap_tx(&tx, &radio_id)?;
        }
        tx.commit()?;
        for pk in drained_pks {
            pre_advert_log_rx_hops.remove(&radio_id, &pk);
        }
        Ok(results)
    }

    pub fn set_inbound_hop_count(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
        hop_count: i64,
        advert_timestamp: Option<u32>,
    ) -> Result<(), StorageError> {
        let mut writer = self.lock_writer()?;
        let WriterState {
            conn,
            pre_advert_log_rx_hops,
            ..
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let row: Option<(UuidBytes, Option<i64>, Option<u32>)> = tx
            .query_row(
                "SELECT id, inbound_hop_count, inbound_hop_advert_timestamp
                 FROM local_discovered_nodes WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;",
                params![&radio_id[..], public_key],
                |r| Ok((blob_uuid(r, 0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        if let Some((node_id, stored_hops, stored_ts)) = row {
            if let Some((ah, ats)) =
                adopt_inbound_hop(stored_hops, stored_ts, hop_count, advert_timestamp)
            {
                tx.execute(
                    "UPDATE local_discovered_nodes SET inbound_hop_count = ?2, inbound_hop_advert_timestamp = ?3 WHERE id = ?1;",
                    params![&node_id[..], ah, ats],
                )?;
                tx.commit()?;
            }
            return Ok(());
        }
        drop(tx);
        pre_advert_log_rx_hops.buffer(radio_id, public_key.to_vec(), hop_count, advert_timestamp);
        Ok(())
    }

    pub fn fetch_discovered_nodes(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<DiscoveredNodeDto>, StorageError> {
        let sql = format!(
            "SELECT {DISCOVERED_NODE_SELECT_COLS} FROM local_discovered_nodes WHERE radio_id = ?1;"
        );
        self.with_read(|conn| query_all(conn, &sql, [&radio_id[..]], map_discovered_node_row))
    }

    pub fn delete_discovered_node_by_public_key(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
    ) -> Result<bool, StorageError> {
        let mut writer = self.lock_writer()?;
        let WriterState {
            conn,
            pre_advert_log_rx_hops,
            ..
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let changed = tx.execute(
            "DELETE FROM local_discovered_nodes WHERE radio_id = ?1 AND public_key = ?2;",
            params![&radio_id[..], public_key],
        )?;
        tx.commit()?;
        if changed > 0 {
            pre_advert_log_rx_hops.remove(&radio_id, public_key);
        }
        Ok(changed > 0)
    }

    pub fn clear_discovered_nodes(&self, radio_id: UuidBytes) -> Result<(), StorageError> {
        let mut writer = self.lock_writer()?;
        let WriterState {
            conn,
            pre_advert_log_rx_hops,
            ..
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        tx.execute(
            "DELETE FROM local_discovered_nodes WHERE radio_id = ?1;",
            [&radio_id[..]],
        )?;
        tx.commit()?;
        pre_advert_log_rx_hops.clear_for_radio(&radio_id);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pre_advert_log_rx_hops_evicts_oldest_insertion_order_and_removes_conditionally() {
        let mut buf = PreAdvertLogRxHops::default();
        let rid = [0x11; 16];

        let oldest_high_pk = vec![0xFF; 32];
        let newer_low_pk = vec![0x00; 32];
        buf.buffer(rid, oldest_high_pk.clone(), 4, Some(10));
        buf.buffer(rid, newer_low_pk.clone(), 3, Some(11));

        for i in 2..MAX_PRE_ADVERT_LOG_RX_HOPS {
            let mut pk = vec![0x50; 32];
            pk[0..4].copy_from_slice(&(i as u32).to_be_bytes());
            buf.buffer(rid, pk, 2, Some(20 + i as u32));
        }
        assert_eq!(buf.entries.len(), MAX_PRE_ADVERT_LOG_RX_HOPS);
        assert!(buf.get(rid, &oldest_high_pk).is_some());

        let overflow_pk = vec![0x77; 32];
        buf.buffer(rid, overflow_pk.clone(), 1, Some(9_999));

        assert_eq!(buf.entries.len(), MAX_PRE_ADVERT_LOG_RX_HOPS);
        assert!(
            buf.get(rid, &oldest_high_pk).is_none(),
            "oldest entry must be evicted even when its public key is lexicographically largest"
        );
        assert!(
            buf.get(rid, &newer_low_pk).is_some(),
            "newer entry with smaller public key must not be evicted"
        );
        assert!(buf.get(rid, &overflow_pk).is_some());

        buf.buffer(rid, newer_low_pk.clone(), 1, Some(50));
        assert_eq!(
            buf.get(rid, &newer_low_pk),
            Some(PreAdvertLogRxHop {
                hop_count: 1,
                advert_timestamp: Some(50),
            })
        );
        buf.remove(&rid, &newer_low_pk);
        assert!(buf.get(rid, &newer_low_pk).is_none());
        assert_eq!(buf.entries.len(), MAX_PRE_ADVERT_LOG_RX_HOPS - 1);

        buf.buffer(rid, newer_low_pk.clone(), 2, Some(60));
        assert_eq!(buf.entries.len(), MAX_PRE_ADVERT_LOG_RX_HOPS);
        assert!(buf.entries.back().unwrap().seq > buf.entries.front().unwrap().seq);
        let extra_pk = vec![0x88; 32];
        buf.buffer(rid, extra_pk.clone(), 1, Some(10_000));
        assert!(
            buf.get(rid, &newer_low_pk).is_some(),
            "re-buffered key must not be evicted by stale order entry"
        );
        assert!(buf.get(rid, &extra_pk).is_some());
    }
}
