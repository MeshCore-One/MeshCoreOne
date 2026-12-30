use crate::backup::dto::{ContactDto, ContactNodeType, DiscoveredNodeDto};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, blob_prefix_upper_bound, query_all, query_opt, sql_placeholders};
use crate::error::StorageError;
use crate::store::{
    BlockTransition, CHUNK_BIND_LIMIT, ContactNicknameUpdate, ContactPreferenceCommit, blob_uuid,
    check_finite, check_opt_finite,
    discovered_nodes::{
        DISCOVERED_NODE_SELECT_COLS, enforce_discovered_node_cap_tx, insert_discovered_node_tx,
        map_discovered_node_row,
    },
};
use meshcore::{ContactFlags, MeshContact};
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params, types::Value};
use std::collections::{BTreeSet, HashMap, HashSet};

pub(crate) const CONTACT_STAGE_COLS: &str = "id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude, last_modified, last_heard_timestamp, nickname, is_blocked, is_muted, is_pinned, last_message_date, unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node, my_node_firmware_version";

const CONTACT_SELECT_COLS_WITH_RADIO: &str = "c.id, c.radio_id, c.public_key, c.name, c.type_raw_value, c.flags, c.out_path_length, c.out_path, c.last_advert_timestamp, c.latitude, c.longitude, c.last_modified, c.last_heard_timestamp, c.nickname, c.is_blocked, c.is_muted, c.is_pinned, c.last_message_date, c.unread_count, c.unread_mention_count, c.ocv_preset, c.custom_ocv_array_string, c.is_my_node, c.my_node_firmware_version, c.last_read_watermark, c.has_unread_reminder, r.public_key";

const CONTACT_SELECT_COLS_JOIN: &str = "c.id, c.radio_id, c.public_key, c.name, c.type_raw_value, c.flags, c.out_path_length, c.out_path, c.last_advert_timestamp, c.latitude, c.longitude, c.last_modified, c.last_heard_timestamp, c.nickname, c.is_blocked, c.is_muted, c.is_pinned, c.last_message_date, c.unread_count, c.unread_mention_count, c.ocv_preset, c.custom_ocv_array_string, c.is_my_node, c.my_node_firmware_version, c.last_read_watermark, c.has_unread_reminder, r.public_key, (a.public_key IS NOT NULL), a.updated_at";

pub(crate) fn is_virtual_local_cli_pk(contact_pk: &[u8], radio_pk: Option<&[u8]>) -> bool {
    radio_pk
        .and_then(mc1_codecs::zc_vcontact_public_key)
        .is_some_and(|vpk| contact_pk == vpk.as_slice())
}

fn map_contact_with_radio_pk_row(row: &Row<'_>) -> Result<ContactDto, StorageError> {
    let mut contact = map_contact_row(row)?;
    let radio_pk: Option<Vec<u8>> = row.get(26)?;
    contact.is_virtual_local_cli =
        is_virtual_local_cli_pk(&contact.public_key, radio_pk.as_deref());
    Ok(contact)
}

fn map_contact_with_meta_row(row: &Row<'_>) -> Result<ContactDto, StorageError> {
    let mut contact = map_contact_with_radio_pk_row(row)?;
    contact.has_avatar = row.get(27)?;
    contact.avatar_updated_at = row.get(28)?;
    Ok(contact)
}

pub(crate) fn map_contact_row(row: &Row<'_>) -> Result<ContactDto, StorageError> {
    let type_raw: u8 = row.get(4)?;
    let flags: u8 = row.get(5)?;
    let out_len: i64 = row.get(6)?;
    crate::db::row_dto!(row => ContactDto {
        id: u 0, radio_id: u 1, public_key: g 2, name: g 3,
        node_type = ContactNodeType::from_byte(type_raw), flags = flags,
        out_path_length = (out_len as i8) as u8, out_path: g 7, last_advert_timestamp: g 8,
        latitude: g 9, longitude: g 10, last_modified: g 11,
        last_heard_timestamp = Some(row.get(12)?), nickname: g 13, is_blocked: g 14,
        is_muted: g 15, is_favorite = (flags & ContactFlags::FAVORITE.0) != 0,
        is_pinned: g 16, is_virtual_local_cli = false, last_message_date: g 17,
        unread_count: g 18, unread_mention_count: g 19, ocv_preset: g 20,
        custom_ocv_array_string: g 21, is_my_node: g 22, my_node_firmware_version: g 23,
        last_read_watermark: g 24, has_unread_reminder: g 25,
        avatar_image_data = None, has_avatar = false, avatar_updated_at = None,
    })
}

const CONTACT_RADIO_JOIN_FROM: &str = "contacts c LEFT JOIN radios r ON r.radio_id = c.radio_id";
const CONTACT_JOIN_FROM: &str = "contacts c LEFT JOIN radios r ON r.radio_id = c.radio_id LEFT JOIN contact_avatars a ON a.public_key = c.public_key";

pub(crate) fn query_contact_without_avatar_by_id_conn(
    conn: &Connection,
    id: &UuidBytes,
) -> Result<Option<ContactDto>, StorageError> {
    let sql = format!(
        "SELECT {CONTACT_SELECT_COLS_WITH_RADIO} FROM {CONTACT_RADIO_JOIN_FROM} WHERE c.id = ?1 LIMIT 1;"
    );
    query_opt(conn, &sql, [&id[..]], map_contact_with_radio_pk_row)
}

fn query_contacts_list(
    store: &SqliteStore,
    where_clause: &str,
    params: impl rusqlite::Params,
) -> Result<Vec<ContactDto>, StorageError> {
    let sql = format!(
        "SELECT {CONTACT_SELECT_COLS_WITH_RADIO} FROM {CONTACT_RADIO_JOIN_FROM} WHERE {where_clause};"
    );
    store.with_read(|conn| query_all(conn, &sql, params, map_contact_with_radio_pk_row))
}

fn query_contacts_meta_list(
    store: &SqliteStore,
    where_clause: &str,
    order_by: &str,
    params: impl rusqlite::Params,
) -> Result<Vec<ContactDto>, StorageError> {
    let sql = format!(
        "SELECT {CONTACT_SELECT_COLS_JOIN} FROM {CONTACT_JOIN_FROM} WHERE {where_clause} ORDER BY {order_by};"
    );
    store.with_read(|conn| query_all(conn, &sql, params, map_contact_with_meta_row))
}

fn query_contact_meta_opt(
    store: &SqliteStore,
    where_clause: &str,
    params: impl rusqlite::Params,
) -> Result<Option<ContactDto>, StorageError> {
    let sql = format!(
        "SELECT {CONTACT_SELECT_COLS_JOIN} FROM {CONTACT_JOIN_FROM} WHERE {where_clause} LIMIT 1;"
    );
    store.with_read(|conn| query_opt(conn, &sql, params, map_contact_with_meta_row))
}

pub(crate) fn query_contact_by_id_opt(
    conn: &Connection,
    id: &UuidBytes,
) -> Result<Option<ContactDto>, StorageError> {
    let mut found = query_contact_without_avatar_by_id_conn(conn, id)?;
    if let Some(ref mut dto) = found {
        dto.avatar_image_data = fetch_avatar_by_pk_conn(conn, &dto.public_key)?;
    }
    Ok(found)
}

fn upsert_contact_from_frame_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    frame: &MeshContact,
    candidate_heard: u32,
) -> Result<(UuidBytes, bool), StorageError> {
    let new_id = new_uuid_v4()?;
    let fav_bit = ContactFlags::FAVORITE.0;
    let id: UuidBytes = tx.query_row(
        "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude, last_modified, last_heard_timestamp, nickname, is_blocked, is_muted, is_pinned, last_message_date, unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node, my_node_firmware_version)
         VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,NULL,0,0,0,NULL,0,0,NULL,NULL,0,NULL)
         ON CONFLICT(radio_id, public_key) DO UPDATE SET
             name = excluded.name,
             type_raw_value = excluded.type_raw_value,
             flags = (excluded.flags & ?14) | (contacts.flags & ?15),
             out_path_length = excluded.out_path_length,
             out_path = excluded.out_path,
             last_advert_timestamp = excluded.last_advert_timestamp,
             latitude = excluded.latitude,
             longitude = excluded.longitude,
             last_modified = excluded.last_modified,
             last_heard_timestamp = MAX(contacts.last_heard_timestamp, excluded.last_heard_timestamp)
         RETURNING id;",
        params![
            &new_id[..],
            &radio_id[..],
            &frame.public_key[..],
            &frame.advertised_name,
            frame.contact_type.as_byte(),
            frame.flags.0,
            i64::from(frame.out_path.encoded_len()),
            frame.out_path.bytes(),
            frame.last_advertisement_secs,
            frame.latitude(),
            frame.longitude(),
            frame.last_modified_secs,
            candidate_heard,
            !fav_bit,
            fav_bit,
        ],
        |r| blob_uuid(r, 0),
    )?;
    Ok((id, id == new_id))
}

#[allow(clippy::large_enum_variant)]
#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum PrefixMatch {
    None,
    Unique(ContactDto),
    Ambiguous,
}

impl PrefixMatch {
    pub fn into_unique(self) -> Option<ContactDto> {
        match self {
            Self::Unique(contact) => Some(contact),
            Self::None | Self::Ambiguous => None,
        }
    }
}

impl SqliteStore {
    pub fn fetch_contact_without_avatar_by_id(
        &self,
        id: UuidBytes,
    ) -> Result<Option<ContactDto>, StorageError> {
        query_contact_meta_opt(self, "c.id = ?1", [&id[..]])
    }

    pub fn fetch_contact_by_id(
        &self,
        radio_id: UuidBytes,
        id: UuidBytes,
    ) -> Result<Option<ContactDto>, StorageError> {
        query_contact_meta_opt(
            self,
            "c.id = ?1 AND c.radio_id = ?2",
            params![&id[..], &radio_id[..]],
        )
    }

    pub fn fetch_contacts_without_avatars(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<ContactDto>, StorageError> {
        query_contacts_meta_list(self, "c.radio_id = ?1", "c.name ASC", [&radio_id[..]])
    }

    pub fn fetch_conversations(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<ContactDto>, StorageError> {
        query_contacts_meta_list(
            self,
            "c.radio_id = ?1 AND c.last_message_date IS NOT NULL",
            "c.last_message_date DESC",
            [&radio_id[..]],
        )
    }

    pub fn fetch_blocked_contacts(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<ContactDto>, StorageError> {
        query_contacts_meta_list(
            self,
            "c.radio_id = ?1 AND c.is_blocked != 0",
            "c.name ASC",
            [&radio_id[..]],
        )
    }

    pub fn fetch_contact_without_avatar_by_public_key(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
    ) -> Result<Option<ContactDto>, StorageError> {
        query_contact_meta_opt(
            self,
            "c.radio_id = ?1 AND c.public_key = ?2",
            params![&radio_id[..], public_key],
        )
    }

    pub fn fetch_contact_without_avatar_by_prefix(
        &self,
        radio_id: UuidBytes,
        prefix: &[u8],
    ) -> Result<PrefixMatch, StorageError> {
        if prefix.is_empty() {
            return Ok(PrefixMatch::None);
        }
        let sql_hi = format!(
            "SELECT {CONTACT_SELECT_COLS_JOIN} FROM {CONTACT_JOIN_FROM} WHERE c.radio_id = ?1 AND c.public_key >= ?2 AND c.public_key < ?3 ORDER BY c.public_key ASC LIMIT 2;"
        );
        let sql_open = format!(
            "SELECT {CONTACT_SELECT_COLS_JOIN} FROM {CONTACT_JOIN_FROM} WHERE c.radio_id = ?1 AND c.public_key >= ?2 ORDER BY c.public_key ASC LIMIT 2;"
        );
        let matches = self.with_read(|conn| {
            let candidates = match blob_prefix_upper_bound(prefix) {
                Some(ref hi) => query_all(
                    conn,
                    &sql_hi,
                    params![&radio_id[..], prefix, hi.as_slice()],
                    map_contact_with_meta_row,
                )?,
                None => query_all(
                    conn,
                    &sql_open,
                    params![&radio_id[..], prefix],
                    map_contact_with_meta_row,
                )?,
            };
            Ok(candidates
                .into_iter()
                .filter(|c| c.public_key.starts_with(prefix))
                .collect::<Vec<_>>())
        })?;
        let mut iter = matches.into_iter();
        match (iter.next(), iter.next()) {
            (None, _) => Ok(PrefixMatch::None),
            (Some(contact), None) => Ok(PrefixMatch::Unique(contact)),
            (Some(_), Some(_)) => Ok(PrefixMatch::Ambiguous),
        }
    }

    pub fn fetch_contact_ids(&self, radio_id: UuidBytes) -> Result<Vec<UuidBytes>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT id FROM contacts WHERE radio_id = ?1;",
                [&radio_id[..]],
                |r| Ok(blob_uuid(r, 0)?),
            )
        })
    }

    pub fn fetch_watchlist_contacts(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<ContactDto>, StorageError> {
        let mut contacts = query_contacts_list(
            self,
            "c.radio_id = ?1 AND c.is_my_node != 0",
            [&radio_id[..]],
        )?;
        contacts.retain(|c| !c.is_virtual_local_cli);
        Ok(contacts)
    }

    pub fn fetch_repeater_contacts_without_avatars(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<ContactDto>, StorageError> {
        query_contacts_list(
            self,
            "c.radio_id = ?1 AND c.type_raw_value = ?2",
            params![&radio_id[..], ContactNodeType::Repeater.as_byte()],
        )
    }
}

const ADVERT_MIN_PLAUSIBLE_TS: u32 = 1_577_836_800;
const ADVERT_FUTURE_TOLERANCE_SECS: f64 = 300.0;

impl SqliteStore {
    pub fn save_contact_from_frame(
        &self,
        radio_id: UuidBytes,
        frame: &MeshContact,
    ) -> Result<(UuidBytes, bool), StorageError> {
        self.with_write_tx(|tx| upsert_contact_from_frame_tx(tx, &radio_id, frame, 0))
    }

    pub fn batch_save_contacts_from_frames(
        &self,
        radio_id: UuidBytes,
        frames: &[MeshContact],
        reference_unix_secs: f64,
    ) -> Result<usize, StorageError> {
        if frames.is_empty() {
            return Ok(0);
        }
        self.with_write_tx(|tx| {
            let upper = reference_unix_secs + ADVERT_FUTURE_TOLERANCE_SECS;
            for frame in frames {
                let adv = frame.last_advertisement_secs;
                let heard = if adv >= ADVERT_MIN_PLAUSIBLE_TS && f64::from(adv) <= upper {
                    adv
                } else {
                    0
                };
                upsert_contact_from_frame_tx(tx, &radio_id, frame, heard)?;
            }
            Ok(frames.len())
        })
    }

    pub fn fetch_contact_public_keys_by_prefix(
        &self,
        radio_id: UuidBytes,
    ) -> Result<HashMap<u8, Vec<Vec<u8>>>, StorageError> {
        self.with_read(|conn| {
            let pks = query_all(
                conn,
                "SELECT public_key FROM contacts WHERE radio_id = ?1;",
                [&radio_id[..]],
                |r| Ok(r.get::<_, Vec<u8>>(0)?),
            )?;
            let mut out: HashMap<u8, Vec<Vec<u8>>> = HashMap::new();
            for pk in pks {
                if let Some(&first) = pk.first() {
                    out.entry(first).or_default().push(pk);
                }
            }
            Ok(out)
        })
    }
}

const FUTURE_CLOCK_TOLERANCE_SECS: u32 = 300;

macro_rules! contact_or_not_found {
    ($tx:expr, $id:expr) => {
        query_contact_by_id_opt($tx, &$id)?.ok_or(StorageError::ContactNotFound)
    };
}

pub(crate) fn clamp_heard_ts(at_secs: f64, now_secs: f64) -> u32 {
    let raw = at_secs.clamp(0.0, f64::from(u32::MAX)) as u32;
    let now = now_secs.clamp(0.0, f64::from(u32::MAX)) as u32;
    raw.min(now.saturating_add(FUTURE_CLOCK_TOLERANCE_SECS))
}

pub struct ContactLocalFieldsPatch<'a> {
    pub nickname: ContactNicknameUpdate,
    pub is_blocked: Option<bool>,
    pub is_favorite: Option<bool>,
    pub clear_remote_cli: bool,
    pub is_pinned: Option<bool>,
    pub is_muted: Option<bool>,
    pub ocv: Option<(Option<&'a str>, Option<&'a str>)>,
}

impl SqliteStore {
    pub fn update_contact_local_fields(
        &self,
        contact_id: UuidBytes,
        patch: ContactLocalFieldsPatch<'_>,
    ) -> Result<ContactPreferenceCommit, StorageError> {
        let ContactLocalFieldsPatch {
            nickname,
            is_blocked,
            is_favorite,
            clear_remote_cli,
            is_pinned,
            is_muted,
            ocv,
        } = patch;
        self.with_write_tx(|tx| {
            let current = contact_or_not_found!(tx, contact_id)?;
            if is_blocked == Some(true) && current.is_virtual_local_cli {
                return Err(StorageError::VirtualLocalCliNotAllowed);
            }
            let new_nick = match nickname {
                ContactNicknameUpdate::Unchanged => current.nickname,
                ContactNicknameUpdate::Clear => None,
                ContactNicknameUpdate::Set(v) => Some(v),
            };
            let (mut block_transition, mut new_unread, new_blocked) = (
                BlockTransition::None,
                current.unread_count,
                is_blocked.unwrap_or(current.is_blocked),
            );
            if let Some(blocked) = is_blocked
                && blocked != current.is_blocked
            {
                block_transition = if blocked {
                    new_unread = 0;
                    BlockTransition::Blocked
                } else {
                    BlockTransition::Unblocked
                };
            }
            let mut new_flags = if clear_remote_cli {
                current.flags & !ContactFlags::REMOTE_CLI_ALLOWED.0
            } else {
                current.flags
            };
            if let Some(fav) = is_favorite {
                if fav {
                    new_flags |= ContactFlags::FAVORITE.0;
                } else {
                    new_flags &= !ContactFlags::FAVORITE.0;
                }
            }
            let (new_ocv_preset, new_ocv_custom) = match ocv {
                Some((p, c)) => (p.map(ToOwned::to_owned), c.map(ToOwned::to_owned)),
                None => (current.ocv_preset, current.custom_ocv_array_string),
            };
            tx.execute(
                "UPDATE contacts SET nickname = ?2, is_blocked = ?3, unread_count = ?4, flags = ?5, is_pinned = ?6, is_muted = ?7, ocv_preset = ?8, custom_ocv_array_string = ?9 WHERE id = ?1;",
                params![
                    &contact_id[..],
                    new_nick.as_deref(),
                    new_blocked,
                    new_unread,
                    new_flags,
                    is_pinned.unwrap_or(current.is_pinned),
                    is_muted.unwrap_or(current.is_muted),
                    new_ocv_preset.as_deref(),
                    new_ocv_custom.as_deref(),
                ],
            )?;
            if block_transition == BlockTransition::Blocked {
                mark_contact_read_tx(tx, &contact_id)?;
            }
            Ok(ContactPreferenceCommit {
                contact: contact_or_not_found!(tx, contact_id)?,
                block_transition,
            })
        })
    }

    pub fn update_contact_favorite(
        &self,
        contact_id: UuidBytes,
        is_favorite: bool,
    ) -> Result<ContactDto, StorageError> {
        self.update_contact_flag_bits(contact_id, ContactFlags::FAVORITE.0, is_favorite)
    }

    pub fn update_contact_telemetry_permissions(
        &self,
        contact_id: UuidBytes,
        telemetry_bits: ContactFlags,
    ) -> Result<ContactDto, StorageError> {
        self.with_write_tx(|tx| {
            let current = contact_or_not_found!(tx, contact_id)?;
            let mut flags = current.flags;
            for bit in [
                ContactFlags::TELEMETRY_LOCATION.0,
                ContactFlags::TELEMETRY_ENVIRONMENT.0,
                ContactFlags::TELEMETRY_BASE.0,
            ] {
                flags = if (telemetry_bits.0 & bit) != 0 {
                    flags | bit
                } else {
                    flags & !bit
                };
            }
            tx.execute(
                "UPDATE contacts SET flags = ?2 WHERE id = ?1;",
                params![&contact_id[..], flags],
            )?;
            contact_or_not_found!(tx, contact_id)
        })
    }

    pub fn update_contact_remote_cli_permission(
        &self,
        contact_id: UuidBytes,
        granted: bool,
    ) -> Result<ContactDto, StorageError> {
        self.update_contact_flag_bits(contact_id, ContactFlags::REMOTE_CLI_ALLOWED.0, granted)
    }

    fn update_contact_flag_bits(
        &self,
        contact_id: UuidBytes,
        bit: u8,
        enabled: bool,
    ) -> Result<ContactDto, StorageError> {
        self.with_write_tx(|tx| {
            let current = contact_or_not_found!(tx, contact_id)?;
            let flags = if enabled {
                current.flags | bit
            } else {
                current.flags & !bit
            };
            tx.execute(
                "UPDATE contacts SET flags = ?2 WHERE id = ?1;",
                params![&contact_id[..], flags],
            )?;
            contact_or_not_found!(tx, contact_id)
        })
    }

    pub fn update_contact_route(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
        out_path_length: u8,
        out_path: &[u8],
    ) -> Result<Option<ContactDto>, StorageError> {
        self.with_write_tx(|tx| {
            let changed = tx.execute(
                "UPDATE contacts SET out_path_length = ?3, out_path = ?4
                 WHERE radio_id = ?1 AND public_key = ?2;",
                params![
                    &radio_id[..],
                    public_key,
                    i64::from(out_path_length),
                    out_path
                ],
            )?;
            if changed == 0 {
                return Ok(None);
            }
            let id: UuidBytes = tx.query_row(
                "SELECT id FROM contacts WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;",
                params![&radio_id[..], public_key],
                |r| blob_uuid(r, 0),
            )?;
            query_contact_by_id_opt(tx, &id)
        })
    }

    pub fn touch_contact_heard(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
        at_epoch_secs: f64,
        now_secs: f64,
    ) -> Result<bool, StorageError> {
        struct TouchedContact {
            id: UuidBytes,
            prev_heard: u32,
            name: String,
            type_raw: u8,
            last_adv: u32,
            lat: f64,
            lon: f64,
            opl: u8,
            op: Vec<u8>,
        }
        check_finite(at_epoch_secs, "at_epoch_secs")?;
        check_finite(now_secs, "now_secs")?;
        let mut writer = self.lock_writer()?;
        let crate::db::pool::WriterState {
            conn,
            pre_advert_log_rx_hops,
            ..
        } = &mut *writer;
        let mut drained_pk = None;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let Some(c) = query_opt(
            &tx,
            "SELECT id, last_heard_timestamp, name, type_raw_value, last_advert_timestamp, latitude, longitude, out_path_length, out_path FROM contacts WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;",
            params![&radio_id[..], public_key],
            |r| {
                crate::db::row_dto!(r => TouchedContact {
                    id: u 0, prev_heard: g 1, name: g 2, type_raw: g 3, last_adv: g 4,
                    lat: g 5, lon: g 6, opl = r.get::<_, i64>(7)? as u8, op: g 8,
                })
            },
        )?
        else {
            return Ok(false);
        };
        let stamp = clamp_heard_ts(at_epoch_secs, now_secs);
        let now_clamp = now_secs.max(0.0) + f64::from(FUTURE_CLOCK_TOLERANCE_SECS);
        let heard_secs = at_epoch_secs.clamp(0.0, now_clamp);
        tx.execute(
            "UPDATE contacts SET last_heard_timestamp = ?2 WHERE id = ?1;",
            params![&c.id[..], c.prev_heard.max(stamp)],
        )?;
        let node_updated = tx.execute(
            "UPDATE discovered_nodes SET last_heard = MAX(last_heard, MIN(?3, ?4)) WHERE radio_id = ?1 AND public_key = ?2;",
            params![&radio_id[..], public_key, at_epoch_secs.max(0.0), now_clamp],
        )?;
        if node_updated == 0 && public_key.len() == 32 {
            let mut pk_arr = [0u8; 32];
            pk_arr.copy_from_slice(public_key);
            let frame = MeshContact {
                public_key: pk_arr,
                contact_type: ContactNodeType::from_byte(c.type_raw).to_wire(),
                flags: ContactFlags(0),
                out_path: meshcore::MeshPath::from_wire_lossy(c.opl, &c.op),
                advertised_name: c.name,
                last_advertisement_secs: c.last_adv,
                latitude_e6: (c.lat * 1_000_000.0).round() as i32,
                longitude_e6: (c.lon * 1_000_000.0).round() as i32,
                last_modified_secs: 0,
            };
            let pending = pre_advert_log_rx_hops.get(radio_id, public_key);
            if pending.is_some() {
                drained_pk = Some(public_key.to_vec());
            }
            insert_discovered_node_tx(&tx, &radio_id, &frame, heard_secs, pending)?;
            enforce_discovered_node_cap_tx(&tx, &radio_id)?;
        }
        tx.commit()?;
        if let Some(pk) = drained_pk {
            pre_advert_log_rx_hops.remove(&radio_id, &pk);
        }
        Ok(true)
    }
}

fn delete_contact_cascade_tx(
    tx: &Transaction<'_>,
    contact_id: &UuidBytes,
    include_recently_blocked: bool,
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM messages WHERE contact_id = ?1;",
        [&contact_id[..]],
    )?;
    if include_recently_blocked {
        tx.execute(
            "DELETE FROM recently_blocked_messages WHERE contact_id = ?1;",
            [&contact_id[..]],
        )?;
        tx.execute(
            "DELETE FROM watchlist_failures WHERE contact_id = ?1;",
            [&contact_id[..]],
        )?;
    }
    Ok(())
}

pub(crate) fn mark_contact_read_tx(
    tx: &Transaction<'_>,
    contact_id: &UuidBytes,
) -> Result<usize, StorageError> {
    let max_seq: Option<i64> = tx.query_row(
        "SELECT MAX(admitted_seq) FROM messages WHERE contact_id = ?1 AND contact_id IS NOT NULL;",
        [&contact_id[..]],
        |r| r.get(0),
    )?;
    let changed = tx.execute(
        "UPDATE contacts
         SET unread_count = 0,
             unread_mention_count = 0,
             has_unread_reminder = 0,
             last_read_watermark = CASE
                 WHEN ?2 IS NULL THEN last_read_watermark
                 WHEN last_read_watermark IS NULL THEN ?2
                 ELSE MAX(last_read_watermark, ?2)
             END
         WHERE id = ?1;",
        params![&contact_id[..], max_seq],
    )?;
    Ok(changed)
}

impl SqliteStore {
    pub fn update_contact_last_message(
        &self,
        contact_id: UuidBytes,
        date: Option<f64>,
    ) -> Result<(), StorageError> {
        check_opt_finite(date, "last_message_date")?;
        let _ = self.exec_write(
            "UPDATE contacts SET last_message_date = ?2 WHERE id = ?1;",
            params![&contact_id[..], date],
        )?;
        Ok(())
    }

    pub fn clear_unread_mention_count(&self, contact_id: UuidBytes) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE contacts SET unread_mention_count = 0 WHERE id = ?1;",
            [&contact_id[..]],
        )?;
        Ok(())
    }

    pub fn clear_contact_unread(&self, contact_id: UuidBytes) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            mark_contact_read_tx(tx, &contact_id)?;
            Ok(())
        })
    }

    pub fn clear_direct_conversation(&self, contact_id: UuidBytes) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            delete_contact_cascade_tx(tx, &contact_id, false)?;
            tx.execute(
                "UPDATE contacts
                 SET unread_count = 0,
                     unread_mention_count = 0,
                     last_read_watermark = NULL,
                     has_unread_reminder = 0,
                     last_message_date = NULL
                 WHERE id = ?1;",
                [&contact_id[..]],
            )?;
            Ok(())
        })
    }

    pub fn delete_contact(&self, id: UuidBytes) -> Result<(), StorageError> {
        let _ = self.delete_contact_returning_flags(id)?;
        Ok(())
    }

    pub fn delete_contact_returning_flags(
        &self,
        id: UuidBytes,
    ) -> Result<(bool, bool), StorageError> {
        self.with_write_tx(|tx| {
            let meta = query_opt(
                tx,
                "SELECT c.public_key, c.is_my_node, c.is_blocked, r.public_key
                 FROM contacts c
                 LEFT JOIN radios r ON r.radio_id = c.radio_id
                 WHERE c.id = ?1 LIMIT 1;",
                [&id[..]],
                |r| {
                    Ok((
                        r.get::<_, Vec<u8>>(0)?,
                        r.get::<_, bool>(1)?,
                        r.get::<_, bool>(2)?,
                        r.get::<_, Option<Vec<u8>>>(3)?,
                    ))
                },
            )?;
            let Some((pk, was_my_node, was_blocked, radio_pk)) = meta else {
                return Ok((false, false));
            };
            if is_virtual_local_cli_pk(&pk, radio_pk.as_deref()) {
                return Err(StorageError::VirtualLocalCliNotAllowed);
            }
            delete_contact_cascade_tx(tx, &id, true)?;
            tx.execute("DELETE FROM contacts WHERE id = ?1;", [&id[..]])?;
            reap_orphan_avatar_for_contact_tx(tx, &pk, &id)?;
            Ok((was_my_node, was_blocked))
        })
    }

    pub fn delete_contacts(
        &self,
        radio_id: UuidBytes,
        public_keys: &BTreeSet<Vec<u8>>,
    ) -> Result<Vec<UuidBytes>, StorageError> {
        if public_keys.is_empty() {
            return Ok(Vec::new());
        }
        self.with_write_tx(|tx| {
            let radio_pk: Option<Vec<u8>> = tx
                .query_row(
                    "SELECT public_key FROM radios WHERE radio_id = ?1;",
                    [&radio_id[..]],
                    |r| r.get(0),
                )
                .optional()?;
            let vcontact_pk = radio_pk
                .as_deref()
                .and_then(mc1_codecs::zc_vcontact_public_key);
            let mut deleted_ids = Vec::new();
            let mut deleted_keys = BTreeSet::new();
            for pk in public_keys {
                if vcontact_pk.is_some_and(|vpk| pk.as_slice() == vpk.as_slice()) {
                    continue;
                }
                let Some(contact_id) = query_opt(
                    tx,
                    "SELECT id FROM contacts WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;",
                    params![&radio_id[..], pk.as_slice()],
                    |r| Ok(blob_uuid(r, 0)?),
                )?
                else {
                    continue;
                };
                delete_contact_cascade_tx(tx, &contact_id, true)?;
                tx.execute("DELETE FROM contacts WHERE id = ?1;", [&contact_id[..]])?;
                deleted_ids.push(contact_id);
                deleted_keys.insert(pk.clone());
            }
            if !deleted_ids.is_empty() {
                reap_orphan_avatars_for_radio_tx(tx, &deleted_keys, &radio_id)?;
            }
            Ok(deleted_ids)
        })
    }

    pub fn set_contact_pinned(
        &self,
        contact_id: UuidBytes,
        is_pinned: bool,
    ) -> Result<(), StorageError> {
        self.exec_write_checked(
            "UPDATE contacts SET is_pinned = ?2 WHERE id = ?1;",
            params![&contact_id[..], is_pinned],
            StorageError::ContactNotFound,
        )
    }
}

pub(crate) fn normalized_avatar_data(data: Option<&[u8]>) -> Option<&[u8]> {
    data.filter(|bytes| !bytes.is_empty())
}

pub(crate) fn fetch_avatar_by_pk_conn(
    conn: &Connection,
    public_key: &[u8],
) -> Result<Option<Vec<u8>>, StorageError> {
    if public_key.is_empty() {
        return Ok(None);
    }
    let found: Option<Vec<u8>> = conn
        .query_row(
            "SELECT image_data FROM contact_avatars WHERE public_key = ?1 LIMIT 1;",
            [public_key],
            |r| r.get(0),
        )
        .optional()?;
    Ok(found.filter(|v| !v.is_empty()))
}

pub(crate) fn upsert_contact_avatar_tx(
    tx: &Transaction<'_>,
    public_key: &[u8],
    image_data: &[u8],
    updated_at: f64,
) -> Result<(), StorageError> {
    if public_key.is_empty() || image_data.is_empty() {
        return Ok(());
    }
    tx.execute(
        "INSERT OR REPLACE INTO contact_avatars (public_key, image_data, updated_at)
         VALUES (?1, ?2, ?3);",
        params![public_key, image_data, updated_at],
    )?;
    Ok(())
}

fn reap_orphan_avatar_if_none_tx(
    tx: &Transaction<'_>,
    public_key: &[u8],
    exclude_col: &str,
    exclude_id: &UuidBytes,
) -> Result<(), StorageError> {
    if public_key.is_empty() {
        return Ok(());
    }
    let sql = "SELECT COUNT(*) FROM contacts WHERE public_key = ?1 AND ".to_owned()
        + exclude_col
        + " != ?2;";
    let remaining: i64 = tx.query_row(&sql, params![public_key, &exclude_id[..]], |r| r.get(0))?;
    if remaining == 0 {
        tx.execute(
            "DELETE FROM contact_avatars WHERE public_key = ?1;",
            [public_key],
        )?;
    }
    Ok(())
}

pub(crate) fn reap_orphan_avatar_for_contact_tx(
    tx: &Transaction<'_>,
    public_key: &[u8],
    excluding_contact_id: &UuidBytes,
) -> Result<(), StorageError> {
    reap_orphan_avatar_if_none_tx(tx, public_key, "id", excluding_contact_id)
}

pub(crate) fn reap_orphan_avatars_for_radio_tx(
    tx: &Transaction<'_>,
    public_keys: &BTreeSet<Vec<u8>>,
    excluding_radio_id: &UuidBytes,
) -> Result<(), StorageError> {
    for pk in public_keys {
        reap_orphan_avatar_if_none_tx(tx, pk, "radio_id", excluding_radio_id)?;
    }
    Ok(())
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ContactAvatarRow {
    pub public_key: Vec<u8>,
    pub image_data: Vec<u8>,
    pub updated_at: f64,
}

impl SqliteStore {
    pub fn fetch_contact_avatars(
        &self,
        public_keys: &[Vec<u8>],
    ) -> Result<Vec<ContactAvatarRow>, StorageError> {
        let mut seen: HashSet<&[u8]> = HashSet::new();
        let mut unique_pks: Vec<&[u8]> = Vec::new();
        for pk in public_keys {
            if !pk.is_empty() && seen.insert(pk.as_slice()) {
                unique_pks.push(pk.as_slice());
            }
        }
        if unique_pks.is_empty() {
            return Ok(Vec::new());
        }
        self.with_read(|conn| {
            let mut out = Vec::new();
            for chunk in unique_pks.chunks(CHUNK_BIND_LIMIT) {
                let sql = format!(
                    "SELECT public_key, updated_at, image_data FROM contact_avatars WHERE public_key IN ({});",
                    sql_placeholders(chunk.len(), 1)
                );
                let values: Vec<Value> = chunk.iter().map(|pk| Value::Blob(pk.to_vec())).collect();
                for (public_key, updated_at, image_data) in query_all(
                    conn,
                    &sql,
                    rusqlite::params_from_iter(values),
                    |r| Ok((r.get::<_, Vec<u8>>(0)?, r.get::<_, f64>(1)?, r.get::<_, Vec<u8>>(2)?)),
                )? {
                    if !image_data.is_empty() {
                        out.push(ContactAvatarRow { public_key, image_data, updated_at });
                    }
                }
            }
            Ok(out)
        })
    }

    pub fn update_contact_avatar(
        &self,
        contact_id: UuidBytes,
        image_data: Option<&[u8]>,
        updated_at: f64,
    ) -> Result<ContactDto, StorageError> {
        self.with_write_tx(|tx| {
            let mut contact = contact_or_not_found!(tx, contact_id)?;
            if let Some(bytes) = normalized_avatar_data(image_data) {
                upsert_contact_avatar_tx(tx, &contact.public_key, bytes, updated_at)?;
                contact.avatar_image_data = Some(bytes.to_vec());
                contact.has_avatar = true;
                contact.avatar_updated_at = Some(updated_at);
            } else if !contact.public_key.is_empty() {
                tx.execute(
                    "DELETE FROM contact_avatars WHERE public_key = ?1;",
                    [contact.public_key.as_slice()],
                )?;
                contact.avatar_image_data = None;
                contact.has_avatar = false;
                contact.avatar_updated_at = None;
            }
            Ok(contact)
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MeshNodeSource {
    SavedContact,
    DiscoveredOnly,
    Merged,
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshNodeCoordinate {
    pub latitude: f64,
    pub longitude: f64,
}

impl MeshNodeCoordinate {
    pub fn from_lat_lon(latitude: f64, longitude: f64) -> Option<Self> {
        if latitude.is_finite()
            && longitude.is_finite()
            && (-90.0..=90.0).contains(&latitude)
            && (-180.0..=180.0).contains(&longitude)
            && !(latitude == 0.0 && longitude == 0.0)
        {
            Some(Self {
                latitude,
                longitude,
            })
        } else {
            None
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshNodeEntry {
    pub radio_id: UuidBytes,
    pub public_key: Vec<u8>,
    pub source: MeshNodeSource,
    pub contact_id: Option<UuidBytes>,
    pub discovered_node_id: Option<UuidBytes>,
    pub name: String,
    pub nickname: Option<String>,
    pub display_name: String,
    pub node_type: ContactNodeType,
    pub coordinate: Option<MeshNodeCoordinate>,
    pub last_advert_timestamp: u32,
    pub last_heard: Option<f64>,
    pub out_path_length: u8,
    pub out_path: Vec<u8>,
    pub inbound_hop_count: Option<i64>,
    pub inbound_hop_advert_timestamp: Option<u32>,
    pub is_favorite: bool,
    pub is_blocked: bool,
    pub is_my_node: bool,
}

impl MeshNodeEntry {
    pub const fn in_radio_contacts(&self) -> bool {
        matches!(
            self.source,
            MeshNodeSource::SavedContact | MeshNodeSource::Merged
        )
    }
}

#[allow(clippy::large_enum_variant)]
#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MeshNodePrefixMatch {
    None,
    Unique(MeshNodeEntry),
    Ambiguous(Vec<MeshNodeEntry>),
}

impl MeshNodePrefixMatch {
    pub fn into_unique(self) -> Option<MeshNodeEntry> {
        match self {
            Self::Unique(entry) => Some(entry),
            Self::None | Self::Ambiguous(_) => None,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshNodeDirectory {
    pub radio_id: UuidBytes,
    pub entries: Vec<MeshNodeEntry>,
}

fn display_name_for(name: &str, nickname: Option<&str>) -> String {
    match nickname.map(str::trim).filter(|s| !s.is_empty()) {
        Some(nick) => nick.to_owned(),
        None => name.to_owned(),
    }
}

fn contact_last_heard(contact: &ContactDto) -> Option<f64> {
    let ts = contact
        .last_heard_timestamp
        .unwrap_or(0)
        .max(contact.last_advert_timestamp)
        .max(contact.last_modified);
    (ts > 0).then(|| f64::from(ts))
}

fn discovered_last_heard(node: &DiscoveredNodeDto) -> Option<f64> {
    let heard = node.last_heard.max(f64::from(node.last_advert_timestamp));
    (heard > 0.0 && heard.is_finite()).then_some(heard)
}

fn freshest_coordinate(
    contact: &ContactDto,
    discovered: &DiscoveredNodeDto,
) -> Option<MeshNodeCoordinate> {
    let contact_coord = MeshNodeCoordinate::from_lat_lon(contact.latitude, contact.longitude);
    let discovered_coord =
        MeshNodeCoordinate::from_lat_lon(discovered.latitude, discovered.longitude);
    match (contact_coord, discovered_coord) {
        (Some(c), Some(d)) => {
            if discovered.last_advert_timestamp > contact.last_advert_timestamp {
                Some(d)
            } else if contact.last_advert_timestamp > discovered.last_advert_timestamp {
                Some(c)
            } else {
                let contact_heard = f64::from(
                    contact
                        .last_heard_timestamp
                        .unwrap_or(0)
                        .max(contact.last_modified),
                );
                if discovered.last_heard > contact_heard {
                    Some(d)
                } else {
                    Some(c)
                }
            }
        }
        (Some(c), None) => Some(c),
        (None, Some(d)) => Some(d),
        (None, None) => None,
    }
}

fn mesh_node_from_contact(contact: ContactDto) -> MeshNodeEntry {
    let display_name = display_name_for(&contact.name, contact.nickname.as_deref());
    let coordinate = MeshNodeCoordinate::from_lat_lon(contact.latitude, contact.longitude);
    let last_heard = contact_last_heard(&contact);
    MeshNodeEntry {
        radio_id: contact.radio_id,
        public_key: contact.public_key,
        source: MeshNodeSource::SavedContact,
        contact_id: Some(contact.id),
        discovered_node_id: None,
        name: contact.name,
        nickname: contact.nickname,
        display_name,
        node_type: contact.node_type,
        coordinate,
        last_advert_timestamp: contact.last_advert_timestamp,
        last_heard,
        out_path_length: contact.out_path_length,
        out_path: contact.out_path,
        inbound_hop_count: None,
        inbound_hop_advert_timestamp: None,
        is_favorite: contact.is_favorite,
        is_blocked: contact.is_blocked,
        is_my_node: contact.is_my_node,
    }
}

fn mesh_node_from_discovered(node: DiscoveredNodeDto) -> MeshNodeEntry {
    let coordinate = MeshNodeCoordinate::from_lat_lon(node.latitude, node.longitude);
    let last_heard = discovered_last_heard(&node);
    let display_name = node.name.clone();
    MeshNodeEntry {
        radio_id: node.radio_id,
        public_key: node.public_key,
        source: MeshNodeSource::DiscoveredOnly,
        contact_id: None,
        discovered_node_id: Some(node.id),
        name: node.name,
        nickname: None,
        display_name,
        node_type: node.node_type,
        coordinate,
        last_advert_timestamp: node.last_advert_timestamp,
        last_heard,
        out_path_length: node.out_path_length,
        out_path: node.out_path,
        inbound_hop_count: node.inbound_hop_count,
        inbound_hop_advert_timestamp: node.inbound_hop_advert_timestamp,
        is_favorite: false,
        is_blocked: false,
        is_my_node: false,
    }
}

fn merge_mesh_node(contact: ContactDto, discovered: DiscoveredNodeDto) -> MeshNodeEntry {
    let coordinate = freshest_coordinate(&contact, &discovered);
    let last_heard = match (
        contact_last_heard(&contact),
        discovered_last_heard(&discovered),
    ) {
        (Some(a), Some(b)) => Some(a.max(b)),
        (a, b) => a.or(b),
    };
    let name = if contact.name.is_empty() {
        discovered.name
    } else {
        contact.name
    };
    let display_name = display_name_for(&name, contact.nickname.as_deref());
    let node_type = if contact.node_type.is_known() || !discovered.node_type.is_known() {
        contact.node_type
    } else {
        discovered.node_type
    };
    MeshNodeEntry {
        radio_id: contact.radio_id,
        public_key: contact.public_key,
        source: MeshNodeSource::Merged,
        contact_id: Some(contact.id),
        discovered_node_id: Some(discovered.id),
        name,
        nickname: contact.nickname,
        display_name,
        node_type,
        coordinate,
        last_advert_timestamp: contact
            .last_advert_timestamp
            .max(discovered.last_advert_timestamp),
        last_heard,
        out_path_length: contact.out_path_length,
        out_path: contact.out_path,
        inbound_hop_count: discovered.inbound_hop_count,
        inbound_hop_advert_timestamp: discovered.inbound_hop_advert_timestamp,
        is_favorite: contact.is_favorite,
        is_blocked: contact.is_blocked,
        is_my_node: contact.is_my_node,
    }
}

fn match_entries(mut matches: Vec<MeshNodeEntry>) -> MeshNodePrefixMatch {
    match matches.len() {
        0 => MeshNodePrefixMatch::None,
        1 => match matches.pop() {
            Some(entry) => MeshNodePrefixMatch::Unique(entry),
            None => MeshNodePrefixMatch::None,
        },
        _ => MeshNodePrefixMatch::Ambiguous(matches),
    }
}

impl MeshNodeDirectory {
    pub fn from_parts(
        radio_id: UuidBytes,
        contacts: Vec<ContactDto>,
        discovered_nodes: Vec<DiscoveredNodeDto>,
        radio_public_key: Option<&[u8]>,
    ) -> Self {
        let mut discovered_by_pk: HashMap<Vec<u8>, DiscoveredNodeDto> = HashMap::new();
        for node in discovered_nodes {
            if is_virtual_local_cli_pk(&node.public_key, radio_public_key) {
                continue;
            }
            discovered_by_pk.insert(node.public_key.clone(), node);
        }

        let mut entries = Vec::with_capacity(contacts.len() + discovered_by_pk.len());
        for contact in contacts {
            if contact.is_virtual_local_cli
                || is_virtual_local_cli_pk(&contact.public_key, radio_public_key)
            {
                continue;
            }
            if let Some(discovered) = discovered_by_pk.remove(&contact.public_key) {
                entries.push(merge_mesh_node(contact, discovered));
            } else {
                entries.push(mesh_node_from_contact(contact));
            }
        }

        for discovered in discovered_by_pk.into_values() {
            entries.push(mesh_node_from_discovered(discovered));
        }

        entries.sort_by(|a, b| {
            a.display_name
                .to_lowercase()
                .cmp(&b.display_name.to_lowercase())
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
                .then_with(|| a.public_key.cmp(&b.public_key))
        });

        Self { radio_id, entries }
    }

    pub fn get_by_public_key(&self, public_key: &[u8]) -> Option<&MeshNodeEntry> {
        self.entries
            .iter()
            .find(|e| e.public_key.as_slice() == public_key)
    }

    pub fn match_prefix(&self, prefix: &[u8]) -> MeshNodePrefixMatch {
        if prefix.is_empty() {
            return MeshNodePrefixMatch::None;
        }
        let matches: Vec<MeshNodeEntry> = self
            .entries
            .iter()
            .filter(|e| e.public_key.starts_with(prefix))
            .cloned()
            .collect();
        match_entries(matches)
    }

    pub fn match_prefix_of_type(
        &self,
        prefix: &[u8],
        node_type: ContactNodeType,
    ) -> MeshNodePrefixMatch {
        if prefix.is_empty() {
            return MeshNodePrefixMatch::None;
        }
        let matches: Vec<MeshNodeEntry> = self
            .entries
            .iter()
            .filter(|e| e.node_type == node_type && e.public_key.starts_with(prefix))
            .cloned()
            .collect();
        match_entries(matches)
    }
}

impl SqliteStore {
    pub fn fetch_mesh_node_directory(
        &self,
        radio_id: UuidBytes,
    ) -> Result<MeshNodeDirectory, StorageError> {
        self.with_read_tx(|tx| {
            let radio_pk: Option<Vec<u8>> = tx
                .query_row(
                    "SELECT public_key FROM radios WHERE radio_id = ?1 LIMIT 1;",
                    [&radio_id[..]],
                    |r| r.get(0),
                )
                .optional()?;
            let contacts_sql = format!(
                "SELECT {CONTACT_SELECT_COLS_WITH_RADIO} FROM {CONTACT_RADIO_JOIN_FROM} WHERE c.radio_id = ?1;"
            );
            let contacts = query_all(
                tx,
                &contacts_sql,
                [&radio_id[..]],
                map_contact_with_radio_pk_row,
            )?;
            let discovered_sql = format!(
                "SELECT {DISCOVERED_NODE_SELECT_COLS} FROM discovered_nodes WHERE radio_id = ?1;"
            );
            let discovered = query_all(
                tx,
                &discovered_sql,
                [&radio_id[..]],
                map_discovered_node_row,
            )?;
            Ok(MeshNodeDirectory::from_parts(
                radio_id,
                contacts,
                discovered,
                radio_pk.as_deref(),
            ))
        })
    }

    pub fn fetch_mesh_node_by_public_key(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
    ) -> Result<Option<MeshNodeEntry>, StorageError> {
        self.with_read_tx(|tx| {
            let radio_pk: Option<Vec<u8>> = tx
                .query_row(
                    "SELECT public_key FROM radios WHERE radio_id = ?1 LIMIT 1;",
                    [&radio_id[..]],
                    |r| r.get(0),
                )
                .optional()?;
            if is_virtual_local_cli_pk(public_key, radio_pk.as_deref()) {
                return Ok(None);
            }
            let contact_sql = format!(
                "SELECT {CONTACT_SELECT_COLS_WITH_RADIO} FROM {CONTACT_RADIO_JOIN_FROM} WHERE c.radio_id = ?1 AND c.public_key = ?2 LIMIT 1;"
            );
            let contact = query_opt(
                tx,
                &contact_sql,
                params![&radio_id[..], public_key],
                map_contact_with_radio_pk_row,
            )?;
            let discovered_sql = format!(
                "SELECT {DISCOVERED_NODE_SELECT_COLS} FROM discovered_nodes WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;"
            );
            let discovered = query_opt(
                tx,
                &discovered_sql,
                params![&radio_id[..], public_key],
                map_discovered_node_row,
            )?;
            Ok(match (contact, discovered) {
                (Some(c), Some(d)) => Some(merge_mesh_node(c, d)),
                (Some(c), None) => Some(mesh_node_from_contact(c)),
                (None, Some(d)) => Some(mesh_node_from_discovered(d)),
                (None, None) => None,
            })
        })
    }

    pub fn fetch_mesh_node_by_prefix(
        &self,
        radio_id: UuidBytes,
        prefix: &[u8],
    ) -> Result<MeshNodePrefixMatch, StorageError> {
        if prefix.is_empty() {
            return Ok(MeshNodePrefixMatch::None);
        }
        self.with_read_tx(|tx| {
            let radio_pk: Option<Vec<u8>> = tx
                .query_row(
                    "SELECT public_key FROM radios WHERE radio_id = ?1 LIMIT 1;",
                    [&radio_id[..]],
                    |r| r.get(0),
                )
                .optional()?;
            let (contacts, discovered) = if let Some(hi) = blob_prefix_upper_bound(prefix) {
                let c_sql = format!(
                    "SELECT {CONTACT_SELECT_COLS_WITH_RADIO} FROM {CONTACT_RADIO_JOIN_FROM}
                     WHERE c.radio_id = ?1 AND c.public_key >= ?2 AND c.public_key < ?3;"
                );
                let d_sql = format!(
                    "SELECT {DISCOVERED_NODE_SELECT_COLS} FROM discovered_nodes
                     WHERE radio_id = ?1 AND public_key >= ?2 AND public_key < ?3;"
                );
                (
                    query_all(
                        tx,
                        &c_sql,
                        params![&radio_id[..], prefix, hi.as_slice()],
                        map_contact_with_radio_pk_row,
                    )?,
                    query_all(
                        tx,
                        &d_sql,
                        params![&radio_id[..], prefix, hi.as_slice()],
                        map_discovered_node_row,
                    )?,
                )
            } else {
                let c_sql = format!(
                    "SELECT {CONTACT_SELECT_COLS_WITH_RADIO} FROM {CONTACT_RADIO_JOIN_FROM}
                     WHERE c.radio_id = ?1 AND c.public_key >= ?2;"
                );
                let d_sql = format!(
                    "SELECT {DISCOVERED_NODE_SELECT_COLS} FROM discovered_nodes
                     WHERE radio_id = ?1 AND public_key >= ?2;"
                );
                (
                    query_all(
                        tx,
                        &c_sql,
                        params![&radio_id[..], prefix],
                        map_contact_with_radio_pk_row,
                    )?,
                    query_all(
                        tx,
                        &d_sql,
                        params![&radio_id[..], prefix],
                        map_discovered_node_row,
                    )?,
                )
            };
            let dir =
                MeshNodeDirectory::from_parts(radio_id, contacts, discovered, radio_pk.as_deref());
            Ok(match_entries(dir.entries))
        })
    }
}
