use crate::backup::dto::{ContactDto, NodeStatusSnapshotDto, TelemetrySnapshotEntryDto};
use crate::codec::uuid_v4::UuidBytes;
use crate::db::{SqliteStore, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    NodeStatusMetrics, WatchlistFailureEntry, WatchlistFailureKind, blob_uuid, check_finite,
    contacts::query_contact_opt,
    devices::is_radio_erase_pending_tx,
    diagnostics::{
        SNAPSHOT_BY_ID_SQL, SNAPSHOT_LATEST_BATTERY_SQL, SNAPSHOT_LATEST_TELEMETRY_CANDIDATES_SQL,
        SNAPSHOT_MIN_INTERVAL_SECS, SnapshotInsertParams, TELEMETRY_BATTERY_SCAN_LIMIT,
        insert_or_enrich_snapshot_tx, latest_snapshot_conn, map_snapshot_row,
        telemetry_battery_millivolts,
    },
};
use meshcore::ContactType;
use rusqlite::{Connection, OptionalExtension, params};
use sha2::{Digest, Sha256};
use std::collections::HashMap;

const VCONTACT_DOMAIN_TAG: &[u8] = b"zc-vcontact";

pub fn zc_vcontact_public_key(self_public_key: &[u8]) -> Option<[u8; 32]> {
    if self_public_key.len() != 32 {
        return None;
    }
    let mut h = Sha256::new();
    h.update(VCONTACT_DOMAIN_TAG);
    h.update(self_public_key);
    Some(h.finalize().into())
}

impl SqliteStore {
    pub fn update_watchlist_membership(
        &self,
        contact_id: UuidBytes,
        radio_id: UuidBytes,
        is_member: bool,
    ) -> Result<ContactDto, StorageError> {
        self.with_write_tx(|tx| {
            let contact = query_contact_opt(tx, "id = ?1", &&contact_id[..])?
                .ok_or(StorageError::ContactNotFound)?;
            if contact.radio_id != radio_id {
                return Err(StorageError::ContactNotFound);
            }
            if !matches!(
                ContactType::from_byte(contact.type_raw_value),
                ContactType::Chat | ContactType::Repeater
            ) {
                return Err(StorageError::InvalidData(
                    "contact type does not support watchlist",
                ));
            }
            if is_member && contact.type_raw_value == ContactType::Chat.as_byte() {
                let self_pk: Option<Vec<u8>> = tx
                    .query_row(
                        "SELECT public_key FROM radios WHERE radio_id = ?1;",
                        [&radio_id[..]],
                        |r| r.get(0),
                    )
                    .optional()?;
                let Some(pk) = self_pk else {
                    return Err(StorageError::InvalidData("missing device public key"));
                };
                let Some(vcontact_pk) = zc_vcontact_public_key(&pk) else {
                    return Err(StorageError::InvalidData("invalid device public key"));
                };
                if contact.public_key == vcontact_pk {
                    return Err(StorageError::InvalidData("vcontact cannot join watchlist"));
                }
            }
            tx.execute(
                "UPDATE contacts SET is_my_node = ?2 WHERE id = ?1;",
                params![&contact_id[..], is_member],
            )?;
            query_contact_opt(tx, "id = ?1", &&contact_id[..])?.ok_or(StorageError::ContactNotFound)
        })
    }

    pub fn update_watchlist_firmware(
        &self,
        contact_id: UuidBytes,
        radio_id: UuidBytes,
        version: &str,
    ) -> Result<ContactDto, StorageError> {
        self.with_write_tx(|tx| {
            let contact = query_contact_opt(tx, "id = ?1", &&contact_id[..])?
                .ok_or(StorageError::ContactNotFound)?;
            if contact.radio_id != radio_id {
                return Err(StorageError::ContactNotFound);
            }
            if contact.type_raw_value != ContactType::Repeater.as_byte() {
                return Err(StorageError::InvalidData(
                    "only repeaters support watchlist firmware",
                ));
            }
            tx.execute(
                "UPDATE contacts SET my_node_firmware_version = ?2 WHERE id = ?1;",
                params![&contact_id[..], version],
            )?;
            query_contact_opt(tx, "id = ?1", &&contact_id[..])?.ok_or(StorageError::ContactNotFound)
        })
    }

    pub fn record_watchlist_status(
        &self,
        node_public_key: &[u8],
        status: &NodeStatusMetrics,
        captured_at: f64,
    ) -> Result<NodeStatusSnapshotDto, StorageError> {
        check_finite(captured_at, "captured_at")?;
        self.with_write_tx(|tx| {
            let latest = latest_snapshot_conn(
                tx,
                node_public_key,
                None,
                Some(captured_at - SNAPSHOT_MIN_INTERVAL_SECS),
            )?;
            insert_or_enrich_snapshot_tx(
                tx,
                latest,
                SnapshotInsertParams {
                    captured_at,
                    node_public_key,
                    self_radio_id: None,
                    status: Some(status),
                    telemetry: None,
                    neighbors: None,
                    location: None,
                    replaces_status: true,
                    replaces_telemetry: false,
                },
            )
        })
    }

    pub fn record_watchlist_telemetry(
        &self,
        node_public_key: &[u8],
        telemetry: Option<&[TelemetrySnapshotEntryDto]>,
        location: Option<(f64, f64, Option<f64>)>,
        captured_at: f64,
    ) -> Result<NodeStatusSnapshotDto, StorageError> {
        check_finite(captured_at, "captured_at")?;
        self.with_write_tx(|tx| {
            let latest = latest_snapshot_conn(
                tx,
                node_public_key,
                None,
                Some(captured_at - SNAPSHOT_MIN_INTERVAL_SECS),
            )?;
            insert_or_enrich_snapshot_tx(
                tx,
                latest,
                SnapshotInsertParams {
                    captured_at,
                    node_public_key,
                    self_radio_id: None,
                    status: None,
                    telemetry,
                    neighbors: None,
                    location,
                    replaces_status: false,
                    replaces_telemetry: true,
                },
            )
        })
    }

    pub fn fetch_latest_battery_snapshots(
        &self,
        node_public_keys: &[Vec<u8>],
    ) -> Result<HashMap<Vec<u8>, NodeStatusSnapshotDto>, StorageError> {
        self.with_read_tx(|conn| {
            let mut out = HashMap::new();
            let mut stmt = conn.prepare(SNAPSHOT_LATEST_BATTERY_SQL)?;
            for pk in node_public_keys {
                if out.contains_key(pk) {
                    continue;
                }
                let mut rows = stmt.query([pk.as_slice()])?;
                if let Some(r) = rows.next()? {
                    out.insert(pk.clone(), map_snapshot_row(r)?);
                }
            }
            Ok(out)
        })
    }

    pub fn fetch_latest_telemetry_battery_snapshots(
        &self,
        node_public_keys: &[Vec<u8>],
    ) -> Result<HashMap<Vec<u8>, NodeStatusSnapshotDto>, StorageError> {
        self.with_read_tx(|conn| {
            let mut out = HashMap::new();
            let mut scan = conn.prepare(SNAPSHOT_LATEST_TELEMETRY_CANDIDATES_SQL)?;
            let mut by_id = conn.prepare(SNAPSHOT_BY_ID_SQL)?;
            for pk in node_public_keys {
                if out.contains_key(pk) {
                    continue;
                }
                let mut rows = scan.query(params![pk.as_slice(), TELEMETRY_BATTERY_SCAN_LIMIT])?;
                while let Some(r) = rows.next()? {
                    let tel_json: String = r.get(1)?;
                    let entries: Vec<TelemetrySnapshotEntryDto> = serde_json::from_str(&tel_json)?;
                    if telemetry_battery_millivolts(Some(&entries)).is_some() {
                        let id = blob_uuid(r, 0)?;
                        let mut id_rows = by_id.query([&id[..]])?;
                        if let Some(row) = id_rows.next()? {
                            out.insert(pk.clone(), map_snapshot_row(row)?);
                        }
                        break;
                    }
                }
            }
            Ok(out)
        })
    }

    pub fn fetch_watchlist_failures(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<WatchlistFailureEntry>, StorageError> {
        self.with_read(|conn| {
            let (surviving, _) = fetch_reconciled_watchlist_failures_conn(conn, &radio_id)?;
            Ok(surviving)
        })
    }

    pub fn reconcile_watchlist_failures(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<WatchlistFailureEntry>, StorageError> {
        self.with_write_tx(|tx| {
            let (surviving, stale) = fetch_reconciled_watchlist_failures_conn(tx, &radio_id)?;
            for cid in stale {
                tx.execute(
                    "DELETE FROM watchlist_failures WHERE radio_id = ?1 AND contact_id = ?2;",
                    params![&radio_id[..], &cid[..]],
                )?;
            }
            Ok(surviving)
        })
    }

    pub fn save_watchlist_failure(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        kind: WatchlistFailureKind,
        failed_at_unix: u32,
    ) -> Result<Vec<WatchlistFailureEntry>, StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO watchlist_failures (radio_id, contact_id, kind, failed_at_secs)
                 VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(radio_id, contact_id) DO UPDATE SET
                   kind = excluded.kind,
                   failed_at_secs = excluded.failed_at_secs;",
                params![
                    &radio_id[..],
                    &contact_id[..],
                    kind.as_i64(),
                    i64::from(failed_at_unix),
                ],
            )?;
            let (surviving, _) = fetch_reconciled_watchlist_failures_conn(tx, &radio_id)?;
            Ok(surviving)
        })
    }

    pub fn delete_watchlist_failure(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
    ) -> Result<(bool, Vec<WatchlistFailureEntry>), StorageError> {
        self.with_write_tx(|tx| {
            let removed = tx.execute(
                "DELETE FROM watchlist_failures WHERE radio_id = ?1 AND contact_id = ?2;",
                params![&radio_id[..], &contact_id[..]],
            )? > 0;
            let (surviving, _) = fetch_reconciled_watchlist_failures_conn(tx, &radio_id)?;
            Ok((removed, surviving))
        })
    }

    pub fn delete_watchlist_failures_for_public_key(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
    ) -> Result<(bool, Vec<WatchlistFailureEntry>), StorageError> {
        self.with_write_tx(|tx| {
            let removed = tx.execute(
                "DELETE FROM watchlist_failures
                 WHERE radio_id = ?1
                   AND contact_id IN (SELECT id FROM contacts WHERE radio_id = ?1 AND public_key = ?2);",
                params![&radio_id[..], public_key],
            )? > 0;
            let (surviving, _) = fetch_reconciled_watchlist_failures_conn(tx, &radio_id)?;
            Ok((removed, surviving))
        })
    }
}

fn fetch_raw_watchlist_failures_conn(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<Vec<WatchlistFailureEntry>, StorageError> {
    query_all(
        conn,
        "SELECT contact_id, kind, failed_at_secs FROM watchlist_failures WHERE radio_id = ?1 ORDER BY contact_id ASC;",
        [&radio_id[..]],
        |r| {
            let contact_id = blob_uuid(r, 0)?;
            let kind = WatchlistFailureKind::from_i64(r.get::<_, i64>(1)?);
            let failed_at_secs: i64 = r.get(2)?;
            let failed_at_unix = u32::try_from(failed_at_secs.max(0)).unwrap_or(u32::MAX);
            Ok(WatchlistFailureEntry {
                contact_id,
                kind,
                failed_at_unix,
            })
        },
    )
}

fn is_watchlist_failure_reconciled_conn(
    conn: &Connection,
    radio_id: &UuidBytes,
    entry: WatchlistFailureEntry,
) -> Result<bool, StorageError> {
    let Some((pk, type_raw, is_my_node)) = query_opt(
        conn,
        "SELECT public_key, type_raw_value, is_my_node FROM contacts WHERE id = ?1 AND radio_id = ?2 LIMIT 1;",
        params![&entry.contact_id[..], &radio_id[..]],
        |r| {
            Ok((
                r.get::<_, Vec<u8>>(0)?,
                r.get::<_, u8>(1)?,
                r.get::<_, bool>(2)?,
            ))
        },
    )?
    else {
        return Ok(true);
    };
    if !is_my_node {
        return Ok(true);
    }
    let failed_at = f64::from(entry.failed_at_unix);
    if type_raw == ContactType::Repeater.as_byte() {
        let newer_battery = query_exists(
            conn,
            "SELECT EXISTS(SELECT 1 FROM node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS NULL AND battery_millivolts IS NOT NULL AND timestamp > ?2);",
            params![pk.as_slice(), failed_at],
        )?;
        if newer_battery {
            return Ok(true);
        }
        let newer_login = query_exists(
            conn,
            "SELECT EXISTS(SELECT 1 FROM remote_node_sessions WHERE radio_id = ?1 AND public_key = ?2 AND last_connected_date > ?3);",
            params![&radio_id[..], pk.as_slice(), failed_at],
        )?;
        return Ok(newer_login);
    }
    if type_raw == ContactType::Chat.as_byte() {
        let tel_rows = query_all(
            conn,
            "SELECT telemetry_entries_json FROM node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS NULL AND timestamp > ?2 AND telemetry_entries_json IS NOT NULL ORDER BY timestamp DESC LIMIT ?3;",
            params![pk.as_slice(), failed_at, TELEMETRY_BATTERY_SCAN_LIMIT],
            |r| Ok(r.get::<_, Option<String>>(0)?),
        )?;
        for json in tel_rows.into_iter().flatten() {
            if let Ok(entries) = serde_json::from_str::<Vec<TelemetrySnapshotEntryDto>>(&json)
                && telemetry_battery_millivolts(Some(&entries)).is_some()
            {
                return Ok(true);
            }
        }
    }
    Ok(false)
}

fn fetch_reconciled_watchlist_failures_conn(
    conn: &Connection,
    radio_id: &UuidBytes,
) -> Result<(Vec<WatchlistFailureEntry>, Vec<UuidBytes>), StorageError> {
    if is_radio_erase_pending_tx(conn, radio_id)? {
        return Ok((Vec::new(), Vec::new()));
    }
    let raw = fetch_raw_watchlist_failures_conn(conn, radio_id)?;
    let mut surviving = Vec::with_capacity(raw.len());
    let mut stale = Vec::new();
    for entry in raw {
        if is_watchlist_failure_reconciled_conn(conn, radio_id, entry)? {
            stale.push(entry.contact_id);
        } else {
            surviving.push(entry);
        }
    }
    Ok((surviving, stale))
}
