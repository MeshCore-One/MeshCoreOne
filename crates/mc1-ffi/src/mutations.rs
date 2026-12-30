use crate::custom_types::UuidBytes;
use crate::error::FfiError;
use crate::runtime::Mc1Runtime;
use mc1_app::{
    AppEngine, ContactLocalFieldsUpdate, ContactOcvConfig, DirtyScopes, EngineClock, EngineEffect,
    EngineInput, FieldPatch, SecretStore, SendPurgeFilter, mc1_log,
};
use mc1_codecs::{ChannelId, PublicKey, RadioId};
use mc1_store::backup::dto::{
    BlockedChannelSenderDto, BluetoothAddress, RadioEndpoint, TelemetrySnapshotEntryDto,
    TracePathRunDto as StoreTracePathRunDto,
};
use mc1_store::codec::uuid_v5::secs_f64_to_ms;
use mc1_store::db::SqliteStore;
use mc1_store::store::message_search::SearchConversationKind;
use mc1_store::store::{
    BlockTransition, DebugLogEntryDto as StoreDebugLogEntryDto, FloodScope,
    LinkPreviewDataDto as StoreLinkPreviewDataDto, TextRule, TextRulesKey, TextRulesKind,
    TextRulesPreference, TextRulesSelection, TraceHashWidth,
};
use mc1_store::uniffi_legacy::{DebugLogEntryDto, DeviceDto, LinkPreviewDataDto, TracePathRunDto};
use tracing::Level;

#[derive(Debug, Clone, PartialEq, Eq, Default, uniffi::Enum)]
pub enum FfiStringPatch {
    #[default]
    Unchanged,
    Clear,
    Set {
        value: String,
    },
}

impl From<FfiStringPatch> for FieldPatch<String> {
    fn from(patch: FfiStringPatch) -> Self {
        match patch {
            FfiStringPatch::Unchanged => Self::Unchanged,
            FfiStringPatch::Clear => Self::Clear,
            FfiStringPatch::Set { value } => Self::Set(value),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default, uniffi::Enum)]
pub enum FfiOcvPatch {
    #[default]
    Unchanged,
    Clear,
    Set {
        preset: Option<String>,
        custom_array: Option<String>,
    },
}

impl From<FfiOcvPatch> for FieldPatch<ContactOcvConfig> {
    fn from(patch: FfiOcvPatch) -> Self {
        match patch {
            FfiOcvPatch::Unchanged => Self::Unchanged,
            FfiOcvPatch::Clear => Self::Clear,
            FfiOcvPatch::Set {
                preset,
                custom_array,
            } => Self::Set(ContactOcvConfig {
                preset,
                custom_array,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiConversationMutationKey {
    Direct {
        contact_id: UuidBytes,
    },
    Channel {
        radio_id: RadioId,
        channel_id: ChannelId,
    },
    Room {
        room_membership_id: UuidBytes,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DirectOrChannelTarget {
    Direct {
        contact_id: UuidBytes,
    },
    Channel {
        radio_id: RadioId,
        channel_id: ChannelId,
    },
}

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum PureStoreMutation {
    SetConversationReadState {
        kind: SearchConversationKind,
        id: UuidBytes,
        is_read: bool,
    },
    ClearConversationUnread {
        kind: SearchConversationKind,
        id: UuidBytes,
    },
    SetConversationPinned {
        kind: SearchConversationKind,
        id: UuidBytes,
        is_pinned: bool,
    },
    MarkFailedSendsSeen {
        target: FfiConversationMutationKey,
    },

    SetChannelNotificationLevel {
        channel_id: ChannelId,
        level: u8,
    },
    SetRoomNotificationLevel {
        room_membership_id: UuidBytes,
        level: u8,
    },

    ClearContactUnreadMentions {
        contact_id: UuidBytes,
    },
    UpdateContactAvatar {
        contact_id: UuidBytes,
        image_data: Option<Vec<u8>>,
        updated_at: f64,
    },
    ClearDiscoveredNodes {
        radio_id: RadioId,
    },
    DeleteDiscoveredNode {
        radio_id: RadioId,
        public_key: Vec<u8>,
    },

    MarkMentionSeen {
        message_id: UuidBytes,
    },

    SetChannelFloodScope {
        channel_id: ChannelId,
        scope: FloodScope,
    },
    DeleteChannelMessagesFromSender {
        radio_id: RadioId,
        sender_name: String,
    },

    CreateSavedTracePath {
        id: Option<UuidBytes>,
        radio_id: RadioId,
        name: String,
        path_bytes: Vec<u8>,
        hash_width: TraceHashWidth,
        is_auto_return: bool,
        created_date: f64,
        initial_run: Option<TracePathRunDto>,
    },
    AppendTracePathRun {
        saved_path_id: UuidBytes,
        run: TracePathRunDto,
    },
    RenameSavedTracePath {
        saved_path_id: UuidBytes,
        name: String,
    },
    DeleteSavedTracePath {
        saved_path_id: UuidBytes,
    },

    UpdateDeviceOcv {
        radio_id: RadioId,
        preset: String,
        custom_array: Option<String>,
    },
    UpdateDeviceWifiEndpoint {
        radio_id: RadioId,
        host: String,
        port: u16,
        display_name: Option<String>,
    },
    UpdateDevicePreRepeatParams {
        radio_id: RadioId,
        frequency: Option<u32>,
        bandwidth: Option<u32>,
        spreading_factor: Option<u8>,
        coding_rate: Option<u8>,
    },

    ClearRxLogEntries {
        radio_id: RadioId,
    },
    SaveLinkPreview {
        preview: LinkPreviewDataDto,
    },
    PruneLinkPreviews {
        older_than: f64,
        max_rows: u32,
    },
    ClearLinkPreviews,
    SaveDebugLogEntries {
        entries: Vec<DebugLogEntryDto>,
    },
    PruneDebugLogEntries {
        older_than: f64,
        max_rows: u32,
    },
    ClearDebugLogEntries,
    PruneNodeStatusSnapshots {
        older_than: f64,
    },
    RecordSelfTelemetrySnapshot {
        radio_id: RadioId,
        node_public_key: PublicKey,
        telemetry: Option<Vec<TelemetrySnapshotEntryDto>>,
        latitude: Option<f64>,
        longitude: Option<f64>,
        altitude: Option<f64>,
        captured_at: f64,
    },
}

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum EngineStoreMutation {
    DeleteMessage {
        message_id: UuidBytes,
    },
    DeleteConversationMessages {
        target: DirectOrChannelTarget,
    },
    ClearRoomConversation {
        room_membership_id: UuidBytes,
    },
    DeleteContact {
        contact_id: UuidBytes,
    },
    UpdateContactLocalFields {
        contact_id: UuidBytes,
        nickname: FfiStringPatch,
        is_blocked: Option<bool>,
        is_favorite: Option<bool>,
        clear_remote_cli: bool,
        is_pinned: Option<bool>,
        is_muted: Option<bool>,
        ocv: FfiOcvPatch,
    },
    RemoveContactFromWatchlist {
        radio_id: RadioId,
        contact_id: UuidBytes,
    },
    SaveBlockedChannelSender {
        id: UuidBytes,
        radio_id: RadioId,
        name: String,
        date_blocked: f64,
    },
    DeleteBlockedChannelSender {
        radio_id: RadioId,
        name: String,
    },
    AddKnownRegion {
        radio_id: RadioId,
        region: String,
    },
    RemoveKnownRegion {
        radio_id: RadioId,
        region: String,
    },
    DemoteDeviceToGhost {
        radio_id: RadioId,
    },
    DeleteDevice {
        radio_id: RadioId,
    },
}

const MSG: u8 = DirtyScopes::MESSAGES.bits();
const CONTACT: u8 = DirtyScopes::CONTACTS.bits();
const CHAN: u8 = DirtyScopes::CHANNELS.bits();
const ROOM: u8 = DirtyScopes::ROOMS.bits();
const WATCH: u8 = DirtyScopes::WATCHLIST.bits();
const DEV: u8 = DirtyScopes::DEVICES.bits();
const RX: u8 = DirtyScopes::RX_LOG.bits();
const SET: u8 = DirtyScopes::SETTINGS.bits();

fn apply_known_region(
    store: &SqliteStore,
    engine: &mut AppEngine,
    radio_id: RadioId,
    region: &str,
    add: bool,
    clock: EngineClock,
    effects: &mut Vec<EngineEffect>,
) -> Result<(), FfiError> {
    if add {
        store.add_device_known_region(radio_id.0, region)?;
    } else {
        store.remove_device_known_region(radio_id.0, region)?;
    }
    let active_matches = engine
        .active()
        .and_then(|a| a.radio_id())
        .is_some_and(|active_rid| active_rid == radio_id);
    if active_matches && let Some(device) = store.fetch_device_by_radio_id(radio_id.0)? {
        effects.extend(engine.step(
            EngineInput::UpdateKnownRegions {
                regions: device.known_regions,
            },
            clock,
        )?);
    }
    Ok(())
}

fn ensure_not_active_radio(
    engine: &AppEngine,
    radio_id: RadioId,
    action: &str,
) -> Result<(), FfiError> {
    let is_active = engine
        .active()
        .and_then(|a| a.radio_id())
        .is_some_and(|active_rid| active_rid == radio_id);
    if is_active {
        return Err(FfiError::InvalidState {
            detail: format!("cannot {action} active radio"),
        });
    }
    Ok(())
}

pub(crate) fn ensure_not_active_bluetooth_method(
    engine: &AppEngine,
    address: BluetoothAddress,
) -> Result<(), FfiError> {
    let is_active_ble = engine.active().is_some_and(|a| match a.endpoint() {
        Some(RadioEndpoint::Bluetooth {
            address: active, ..
        }) => *active == address,
        Some(RadioEndpoint::Wifi(_)) | None => false,
    });
    if is_active_ble {
        return Err(FfiError::InvalidState {
            detail: "cannot remove active bluetooth method".into(),
        });
    }
    Ok(())
}

fn maybe_refresh_blocked(
    engine: &mut AppEngine,
    transition: BlockTransition,
    clock: EngineClock,
    dirty: &mut DirtyScopes,
    effects: &mut Vec<EngineEffect>,
) -> Result<(), FfiError> {
    *dirty |= DirtyScopes::CONTACTS;
    if transition != BlockTransition::None {
        *dirty |= DirtyScopes::MESSAGES;
        effects.extend(engine.step(EngineInput::RefreshBlockedNames, clock)?);
    }
    Ok(())
}

fn flag(b: bool, bits: u8) -> u8 {
    if b { bits } else { 0 }
}

pub(crate) fn execute_pure_store_mutation(
    store: &SqliteStore,
    mutation: PureStoreMutation,
) -> Result<DirtyScopes, FfiError> {
    use {FfiConversationMutationKey as C, PureStoreMutation as M, SearchConversationKind as K};
    let bits = match mutation {
        M::SetConversationReadState {
            kind: K::Direct,
            id,
            is_read,
        } => {
            store.set_contact_read_state(id, is_read)?;
            CONTACT | MSG
        }
        M::SetConversationReadState {
            kind: K::Channel,
            id,
            is_read,
        } => {
            store.set_channel_read_state(id, is_read)?;
            CHAN | MSG
        }
        M::SetConversationReadState {
            kind: K::Room,
            id,
            is_read,
        } => {
            store.set_room_read_state(id, is_read)?;
            ROOM
        }
        M::ClearConversationUnread {
            kind: K::Direct,
            id,
        } => {
            store.clear_contact_unread(id)?;
            CONTACT
        }
        M::ClearConversationUnread {
            kind: K::Channel,
            id,
        } => {
            store.clear_channel_unread(id)?;
            CHAN
        }
        M::ClearConversationUnread { kind: K::Room, id } => {
            store.reset_room_unread_count(id)?;
            ROOM
        }
        M::SetConversationPinned {
            kind: K::Direct,
            id,
            is_pinned,
        } => {
            store.set_contact_pinned(id, is_pinned)?;
            CONTACT
        }
        M::SetConversationPinned {
            kind: K::Channel,
            id,
            is_pinned,
        } => {
            store.set_channel_pinned(id, is_pinned)?;
            CHAN
        }
        M::SetConversationPinned {
            kind: K::Room,
            id,
            is_pinned,
        } => {
            store.set_room_pinned(id, is_pinned)?;
            ROOM
        }
        M::MarkFailedSendsSeen {
            target: C::Direct { contact_id },
        } => {
            store.mark_failed_sends_seen_for_contact(contact_id)?;
            MSG
        }
        M::MarkFailedSendsSeen {
            target: C::Channel {
                radio_id,
                channel_id,
            },
        } => {
            store.mark_failed_sends_seen_for_channel(radio_id.0, channel_id.0)?;
            MSG
        }
        M::MarkFailedSendsSeen {
            target: C::Room { room_membership_id },
        } => {
            store.mark_failed_sends_seen_for_room(room_membership_id)?;
            ROOM
        }
        M::SetChannelNotificationLevel { channel_id, level } => {
            store.set_channel_notification_level(channel_id.0, level)?;
            CHAN
        }
        M::SetRoomNotificationLevel {
            room_membership_id,
            level,
        } => {
            store.set_room_notification_level(room_membership_id, level)?;
            ROOM
        }
        M::ClearContactUnreadMentions { contact_id } => {
            store.clear_unread_mention_count(contact_id)?;
            CONTACT
        }
        M::UpdateContactAvatar {
            contact_id,
            image_data,
            updated_at,
        } => {
            let updated_at_ms = secs_f64_to_ms(updated_at, "updated_at")?;
            store.update_contact_avatar(contact_id, image_data.as_deref(), updated_at_ms)?;
            CONTACT
        }
        M::ClearDiscoveredNodes { radio_id } => {
            store.clear_discovered_nodes(radio_id.0)?;
            CONTACT
        }
        M::DeleteDiscoveredNode {
            radio_id,
            public_key,
        } => flag(
            store.delete_discovered_node_by_public_key(radio_id.0, &public_key)?,
            CONTACT,
        ),
        M::MarkMentionSeen { message_id } => {
            store.mark_mention_seen(message_id)?;
            MSG
        }
        M::SetChannelFloodScope { channel_id, scope } => {
            store.set_channel_flood_scope(channel_id.0, scope)?;
            CHAN
        }
        M::DeleteChannelMessagesFromSender {
            radio_id,
            sender_name,
        } => flag(
            store.delete_channel_messages_from_sender(radio_id.0, &sender_name)? > 0,
            MSG | CHAN,
        ),
        M::CreateSavedTracePath {
            id,
            radio_id,
            name,
            path_bytes,
            hash_width,
            is_auto_return,
            created_date,
            initial_run,
        } => {
            let created_at_ms = secs_f64_to_ms(created_date, "created_date")?;
            let run = initial_run
                .map(StoreTracePathRunDto::try_from)
                .transpose()?;
            let r = run.as_ref();
            let _ = match id {
                Some(eid) => store.create_saved_trace_path_with_id(
                    eid,
                    radio_id.0,
                    &name,
                    &path_bytes,
                    hash_width,
                    is_auto_return,
                    created_at_ms,
                    r,
                )?,
                None => store.create_saved_trace_path(
                    radio_id.0,
                    &name,
                    &path_bytes,
                    hash_width,
                    is_auto_return,
                    created_at_ms,
                    r,
                )?,
            };
            SET
        }
        M::AppendTracePathRun { saved_path_id, run } => {
            let run = StoreTracePathRunDto::try_from(run)?;
            store.append_trace_path_run(saved_path_id, &run)?;
            SET
        }
        M::RenameSavedTracePath {
            saved_path_id,
            name,
        } => {
            store.update_saved_trace_path_name(saved_path_id, &name)?;
            SET
        }
        M::DeleteSavedTracePath { saved_path_id } => {
            store.delete_saved_trace_path(saved_path_id)?;
            SET
        }
        M::UpdateDeviceOcv {
            radio_id,
            preset,
            custom_array,
        } => {
            store.update_device_ocv_settings(radio_id.0, &preset, custom_array.as_deref())?;
            DEV | SET
        }
        M::UpdateDeviceWifiEndpoint {
            radio_id,
            host,
            port,
            display_name,
        } => flag(
            store.update_device_wifi_endpoint(radio_id.0, host, port, display_name)?,
            DEV | SET,
        ),
        M::UpdateDevicePreRepeatParams {
            radio_id,
            frequency,
            bandwidth,
            spreading_factor,
            coding_rate,
        } => flag(
            store.update_device_pre_repeat_settings(
                radio_id.0,
                frequency,
                bandwidth,
                spreading_factor,
                coding_rate,
            )?,
            DEV | SET,
        ),
        M::ClearRxLogEntries { radio_id } => {
            store.clear_rx_log_entries(radio_id.0)?;
            RX
        }
        M::SaveLinkPreview { preview } => {
            let preview = StoreLinkPreviewDataDto::try_from(preview)?;
            store.save_link_preview(&preview)?;
            MSG
        }
        M::PruneLinkPreviews {
            older_than,
            max_rows,
        } => {
            let older_than_ms = secs_f64_to_ms(older_than, "older_than")?;
            store.prune_link_previews(older_than_ms, max_rows as usize)?;
            0
        }
        M::ClearLinkPreviews => {
            store.clear_link_previews()?;
            0
        }
        M::SaveDebugLogEntries { entries } => {
            let entries = entries
                .into_iter()
                .map(StoreDebugLogEntryDto::try_from)
                .collect::<Result<Vec<_>, _>>()?;
            store.save_debug_log_entries(&entries)?;
            0
        }
        M::PruneDebugLogEntries {
            older_than,
            max_rows,
        } => {
            let older_than_ms = secs_f64_to_ms(older_than, "older_than")?;
            store.prune_debug_log_entries_older_than(older_than_ms, max_rows as usize)?;
            0
        }
        M::ClearDebugLogEntries => {
            store.clear_debug_log_entries()?;
            0
        }
        M::PruneNodeStatusSnapshots { older_than } => {
            let older_than_ms = secs_f64_to_ms(older_than, "older_than")?;
            flag(
                store.delete_old_node_status_snapshots(older_than_ms)? > 0,
                WATCH,
            )
        }
        M::RecordSelfTelemetrySnapshot {
            radio_id,
            node_public_key,
            telemetry,
            latitude,
            longitude,
            altitude,
            captured_at,
        } => {
            let captured_at_ms = secs_f64_to_ms(captured_at, "captured_at")?;
            let loc = latitude
                .zip(longitude)
                .map(|(lat, lon)| (lat, lon, altitude));
            flag(
                store
                    .record_self_telemetry_snapshot(
                        radio_id.0,
                        &node_public_key.0,
                        telemetry.as_deref(),
                        loc,
                        captured_at_ms,
                    )?
                    .is_some(),
                DEV | WATCH,
            )
        }
    };
    Ok(DirtyScopes::from_bits(bits))
}

pub(crate) fn execute_engine_store_mutation(
    store: &SqliteStore,
    engine: &mut AppEngine,
    secret_store: &dyn SecretStore,
    mutation: EngineStoreMutation,
    clock: EngineClock,
) -> Result<(DirtyScopes, Vec<EngineEffect>), FfiError> {
    use {DirectOrChannelTarget as T, EngineStoreMutation as M};
    let (mut dirty, mut effects) = (DirtyScopes::NONE, Vec::new());
    let refresh = |e: &mut AppEngine, fx: &mut Vec<EngineEffect>| -> Result<(), FfiError> {
        fx.extend(e.step(EngineInput::RefreshBlockedNames, clock)?);
        Ok(())
    };
    let bits = match mutation {
        M::DeleteMessage { message_id } => {
            let (deleted_ids, tc, tch) = store.delete_message_with_parent_recompute(message_id)?;
            effects.extend(engine.purge_sends(SendPurgeFilter::Message { message_id }, clock)?);
            for deleted_id in deleted_ids {
                if deleted_id != message_id {
                    effects.extend(engine.purge_sends(
                        SendPurgeFilter::Message {
                            message_id: deleted_id,
                        },
                        clock,
                    )?);
                }
            }
            MSG | flag(tc, CONTACT) | flag(tch, CHAN)
        }
        M::DeleteConversationMessages {
            target: T::Direct { contact_id },
        } => {
            effects.extend(
                engine.purge_sends(SendPurgeFilter::DirectConversation { contact_id }, clock)?,
            );
            store.clear_direct_conversation(contact_id)?;
            MSG | CONTACT
        }
        M::DeleteConversationMessages {
            target: T::Channel {
                radio_id,
                channel_id,
            },
        } => {
            effects.extend(engine.purge_sends(
                SendPurgeFilter::ChannelConversation {
                    radio_id,
                    channel_id: channel_id.0,
                },
                clock,
            )?);
            store.clear_channel_conversation(radio_id.0, channel_id.0)?;
            MSG | CHAN
        }
        M::ClearRoomConversation { room_membership_id } => {
            effects.extend(engine.purge_sends(
                SendPurgeFilter::RoomConversation { room_membership_id },
                clock,
            )?);
            store.clear_room_conversation(room_membership_id)?;
            ROOM
        }
        M::DeleteContact { contact_id } => {
            if let Some(c) = store.fetch_contact_without_avatar_by_id(contact_id)? {
                effects.extend(engine.cancel_watchlist_for_contacts(
                    RadioId(c.radio_id),
                    &[contact_id],
                    clock,
                )?);
            }
            effects.extend(
                engine.purge_sends(SendPurgeFilter::DirectConversation { contact_id }, clock)?,
            );
            let (was_my_node, was_blocked) = store.delete_contact_returning_flags(contact_id)?;
            if was_blocked {
                refresh(engine, &mut effects)?;
            }
            CONTACT | MSG | SET | flag(was_my_node, WATCH)
        }
        M::UpdateContactLocalFields {
            contact_id,
            nickname,
            is_blocked,
            is_favorite,
            clear_remote_cli,
            is_pinned,
            is_muted,
            ocv,
        } => {
            let update = ContactLocalFieldsUpdate {
                nickname: nickname.into(),
                is_blocked,
                is_favorite,
                clear_remote_cli,
                is_pinned,
                is_muted,
                ocv: ocv.into(),
            };
            let c = store.update_contact_local_fields(contact_id, update.as_store_patch())?;
            maybe_refresh_blocked(engine, c.block_transition, clock, &mut dirty, &mut effects)?;
            0
        }
        M::RemoveContactFromWatchlist {
            radio_id,
            contact_id,
        } => {
            store.update_watchlist_membership(contact_id, radio_id.0, false)?;
            effects.extend(engine.cancel_watchlist_for_contacts(radio_id, &[contact_id], clock)?);
            CONTACT | WATCH
        }
        M::SaveBlockedChannelSender {
            id,
            radio_id,
            name,
            date_blocked,
        } => {
            let blocked_at_ms = secs_f64_to_ms(date_blocked, "date_blocked")?;
            store.save_blocked_channel_sender(&BlockedChannelSenderDto {
                id,
                radio_id: radio_id.0,
                name,
                blocked_at_ms,
            })?;
            refresh(engine, &mut effects)?;
            CONTACT | MSG
        }
        M::DeleteBlockedChannelSender { radio_id, name } => {
            store.delete_blocked_channel_sender(radio_id.0, &name)?;
            refresh(engine, &mut effects)?;
            CONTACT | MSG
        }
        M::AddKnownRegion { radio_id, region } => {
            apply_known_region(store, engine, radio_id, &region, true, clock, &mut effects)?;
            DEV | RX
        }
        M::RemoveKnownRegion { radio_id, region } => {
            apply_known_region(store, engine, radio_id, &region, false, clock, &mut effects)?;
            DEV | RX | CHAN
        }
        M::DemoteDeviceToGhost { radio_id } => {
            ensure_not_active_radio(engine, radio_id, "demote")?;
            flag(store.demote_device_to_ghost(radio_id.0)?, DEV | SET)
        }
        M::DeleteDevice { radio_id } => {
            ensure_not_active_radio(engine, radio_id, "delete")?;
            let outcome = store.delete_device(radio_id.0)?;
            for orphan in &outcome.orphaned_secrets {
                if let Ok(pk_bytes) = <[u8; 32]>::try_from(orphan.public_key.as_slice())
                    && let Err(err) = secret_store.delete_secret(orphan.scope, PublicKey(pk_bytes))
                {
                    mc1_log!(
                        Level::WARN,
                        "failed to delete orphaned remote secret on device deletion",
                        pub error = ?err
                    );
                }
            }
            flag(outcome.deleted, DEV | SET)
        }
    };
    dirty |= DirtyScopes::from_bits(bits);
    Ok((dirty, effects))
}

#[uniffi::export]
impl Mc1Runtime {
    pub fn mark_mentions_seen(
        &self,
        target: DirectOrChannelTarget,
    ) -> Result<Vec<UuidBytes>, FfiError> {
        self.store_write(
            MSG,
            |ids: &Vec<UuidBytes>| !ids.is_empty(),
            |s| match target {
                DirectOrChannelTarget::Direct { contact_id } => {
                    Ok(s.mark_direct_mentions_seen_returning_ids(contact_id)?)
                }
                DirectOrChannelTarget::Channel {
                    radio_id,
                    channel_id,
                } => Ok(s.mark_channel_mentions_seen_returning_ids(radio_id.0, channel_id.0)?),
            },
        )
    }

    pub fn touch_contact_heard(
        &self,
        radio_id: RadioId,
        public_key: PublicKey,
        at_epoch_secs: f64,
        unix_secs: u32,
    ) -> Result<bool, FfiError> {
        self.store_write(
            CONTACT,
            |u| *u,
            |s| {
                Ok(s.touch_contact_heard(
                    radio_id.0,
                    &public_key.0,
                    at_epoch_secs,
                    f64::from(unix_secs),
                )?)
            },
        )
    }

    pub fn remove_bluetooth_method(
        &self,
        address: BluetoothAddress,
    ) -> Result<Option<DeviceDto>, FfiError> {
        Ok(self
            .remove_bluetooth_method_on_worker(address)?
            .map(Into::into))
    }

    pub fn upsert_text_rule(&self, rule: TextRule) -> Result<bool, FfiError> {
        self.mutate_text_rules_on_worker(move |s| {
            let changed = s.upsert_text_rule(&rule)?;
            Ok((changed, changed))
        })
    }

    pub fn delete_text_rule(&self, id: UuidBytes) -> Result<bool, FfiError> {
        self.mutate_text_rules_on_worker(move |s| {
            let changed = s.delete_text_rule(id)?;
            Ok((changed, changed))
        })
    }

    pub fn replace_text_rules(&self, rules: Vec<TextRule>) -> Result<(), FfiError> {
        self.mutate_text_rules_on_worker(move |s| {
            s.replace_text_rules(&rules)?;
            Ok(((), true))
        })
    }

    pub fn set_text_rules_selection(
        &self,
        kind: TextRulesKind,
        selection: TextRulesSelection,
    ) -> Result<(), FfiError> {
        self.mutate_text_rules_on_worker(move |s| {
            s.set_text_rules_selection(kind, &selection)?;
            Ok(((), true))
        })
    }

    pub fn set_conversation_text_rules_override(
        &self,
        kind: TextRulesKind,
        key: TextRulesKey,
        enabled: Option<bool>,
    ) -> Result<bool, FfiError> {
        self.mutate_text_rules_on_worker(move |s| {
            let changed = s.set_conversation_text_rules_override(kind, key, enabled)?;
            Ok((changed, changed))
        })
    }

    pub fn save_text_rules_preference(
        &self,
        preference: TextRulesPreference,
    ) -> Result<(), FfiError> {
        self.mutate_text_rules_on_worker(move |s| {
            s.save_text_rules_preference(&preference)?;
            Ok(((), true))
        })
    }
}
