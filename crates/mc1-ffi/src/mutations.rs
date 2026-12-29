use crate::custom_types::{PublicKey32, UuidBytes};
use crate::error::FfiError;
use crate::runtime::Mc1Runtime;
use mc1_app::{AppEngine, DirtyScopes, EngineClock, EngineEffect, EngineInput, SendPurgeFilter};
use mc1_codecs::RadioId;
use mc1_store::backup::dto::{
    BlockedChannelSenderDto, ConnectionMethodDto, DeviceDto, TelemetrySnapshotEntryDto,
    TracePathRunDto,
};
use mc1_store::db::SqliteStore;
use mc1_store::store::contacts::ContactLocalFieldsPatch;
use mc1_store::store::message_search::SearchConversationKind;
use mc1_store::store::{
    BlockTransition, ChannelFloodScope, ContactNicknameUpdate, DebugLogEntryDto, LinkPreviewDataDto,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiConversationMutationKey {
    Direct {
        contact_id: UuidBytes,
    },
    Channel {
        radio_id: UuidBytes,
        channel_index: u8,
    },
    Room {
        session_id: UuidBytes,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DirectOrChannelTarget {
    Direct {
        contact_id: UuidBytes,
    },
    Channel {
        radio_id: UuidBytes,
        channel_index: u8,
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
        channel_id: UuidBytes,
        level: u8,
    },
    SetRoomNotificationLevel {
        session_id: UuidBytes,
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
        radio_id: UuidBytes,
    },
    DeleteDiscoveredNode {
        radio_id: UuidBytes,
        public_key: Vec<u8>,
    },

    MarkMentionSeen {
        message_id: UuidBytes,
    },
    MarkMessageAsRead {
        message_id: UuidBytes,
    },

    SetChannelFloodScope {
        channel_id: UuidBytes,
        scope: ChannelFloodScope,
    },
    DeleteChannelMessagesFromSender {
        radio_id: UuidBytes,
        sender_name: String,
    },

    CreateSavedTracePath {
        id: Option<UuidBytes>,
        radio_id: UuidBytes,
        name: String,
        path_bytes: Vec<u8>,
        hash_size: i64,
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
        device_id: UuidBytes,
        preset: String,
        custom_array: Option<String>,
    },
    UpdateDeviceWifiEndpoint {
        device_id: UuidBytes,
        host: String,
        port: u16,
        display_name: Option<String>,
    },
    UpdateDevicePreRepeatParams {
        device_id: UuidBytes,
        frequency: Option<u32>,
        bandwidth: Option<u32>,
        spreading_factor: Option<u8>,
        coding_rate: Option<u8>,
    },

    ClearRxLogEntries {
        radio_id: UuidBytes,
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
        device_id: UuidBytes,
        radio_id: UuidBytes,
        node_public_key: PublicKey32,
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
    DeleteContact {
        contact_id: UuidBytes,
    },
    UpdateContactLocalFields {
        contact_id: UuidBytes,
        update_nickname: bool,
        nickname: Option<String>,
        is_blocked: Option<bool>,
        is_favorite: Option<bool>,
        clear_remote_cli: bool,
        is_pinned: Option<bool>,
        is_muted: Option<bool>,
        update_ocv: bool,
        ocv_preset: Option<String>,
        ocv_custom_array: Option<String>,
    },
    RemoveContactFromWatchlist {
        radio_id: UuidBytes,
        contact_id: UuidBytes,
    },
    SaveBlockedChannelSender {
        id: UuidBytes,
        radio_id: UuidBytes,
        name: String,
        date_blocked: f64,
    },
    DeleteBlockedChannelSender {
        radio_id: UuidBytes,
        name: String,
    },
    AddKnownRegion {
        radio_id: UuidBytes,
        region: String,
    },
    RemoveKnownRegion {
        radio_id: UuidBytes,
        region: String,
    },
    DemoteDeviceToGhost {
        device_id: UuidBytes,
    },
    DeleteDevice {
        device_id: UuidBytes,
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
    radio_id: UuidBytes,
    region: &str,
    add: bool,
    clock: EngineClock,
    effects: &mut Vec<EngineEffect>,
) -> Result<(), FfiError> {
    if add {
        store.add_device_known_region(radio_id, region)?;
    } else {
        store.remove_device_known_region(radio_id, region)?;
    }
    let active_matches = engine
        .active()
        .and_then(|a| a.radio_id())
        .is_some_and(|active_rid| active_rid.0 == radio_id);
    if active_matches && let Some(device) = store.fetch_device_by_radio_id(radio_id)? {
        effects.extend(engine.step(
            EngineInput::UpdateKnownRegions {
                regions: device.known_regions,
            },
            clock,
        )?);
    }
    Ok(())
}

fn ensure_not_active_device(
    engine: &AppEngine,
    id: UuidBytes,
    action: &str,
) -> Result<(), FfiError> {
    let is_active = engine
        .active()
        .and_then(|a| a.device_id())
        .is_some_and(|active_id| active_id.0 == id);
    if is_active {
        return Err(FfiError::InvalidState {
            detail: format!("cannot {action} active device"),
        });
    }
    Ok(())
}

pub(crate) fn ensure_not_active_bluetooth_method(
    engine: &AppEngine,
    peripheral_id: UuidBytes,
) -> Result<(), FfiError> {
    let is_active_ble = engine
        .active()
        .is_some_and(|a| match a.connection_method() {
            Some(ConnectionMethodDto::Bluetooth {
                peripheral_uuid, ..
            }) => *peripheral_uuid == peripheral_id,
            Some(ConnectionMethodDto::Wifi { .. }) => false,
            None => {
                a.transport_id().0 == peripheral_id
                    || a.device_id().is_some_and(|id| id.0 == peripheral_id)
            }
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
            store.set_session_pinned(id, is_pinned)?;
            ROOM
        }
        M::MarkFailedSendsSeen {
            target: C::Direct { contact_id },
        } => {
            store.mark_failed_sends_seen_for_contact(contact_id)?;
            MSG
        }
        M::MarkFailedSendsSeen {
            target:
                C::Channel {
                    radio_id,
                    channel_index,
                },
        } => {
            store.mark_failed_sends_seen_for_channel(radio_id, channel_index)?;
            MSG
        }
        M::MarkFailedSendsSeen {
            target: C::Room { session_id },
        } => {
            store.mark_failed_sends_seen_for_room(session_id)?;
            ROOM
        }
        M::SetChannelNotificationLevel { channel_id, level } => {
            store.set_channel_notification_level(channel_id, level)?;
            CHAN
        }
        M::SetRoomNotificationLevel { session_id, level } => {
            store.set_session_notification_level(session_id, level)?;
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
            store.update_contact_avatar(contact_id, image_data.as_deref(), updated_at)?;
            CONTACT
        }
        M::ClearDiscoveredNodes { radio_id } => {
            store.clear_discovered_nodes(radio_id)?;
            CONTACT
        }
        M::DeleteDiscoveredNode {
            radio_id,
            public_key,
        } => flag(
            store.delete_discovered_node_by_public_key(radio_id, &public_key)?,
            CONTACT,
        ),
        M::MarkMentionSeen { message_id } => {
            store.mark_mention_seen(message_id)?;
            MSG
        }
        M::MarkMessageAsRead { message_id } => {
            store.mark_message_as_read(message_id)?;
            MSG
        }
        M::SetChannelFloodScope { channel_id, scope } => {
            store.set_channel_flood_scope(channel_id, scope)?;
            CHAN
        }
        M::DeleteChannelMessagesFromSender {
            radio_id,
            sender_name,
        } => flag(
            store.delete_channel_messages_from_sender(radio_id, &sender_name)? > 0,
            MSG | CHAN,
        ),
        M::CreateSavedTracePath {
            id,
            radio_id,
            name,
            path_bytes,
            hash_size,
            created_date,
            initial_run,
        } => {
            let r = initial_run.as_ref();
            let _ = match id {
                Some(eid) => store.create_saved_trace_path_with_id(
                    eid,
                    radio_id,
                    &name,
                    &path_bytes,
                    hash_size,
                    created_date,
                    r,
                )?,
                None => store.create_saved_trace_path(
                    radio_id,
                    &name,
                    &path_bytes,
                    hash_size,
                    created_date,
                    r,
                )?,
            };
            SET
        }
        M::AppendTracePathRun { saved_path_id, run } => {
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
            device_id,
            preset,
            custom_array,
        } => {
            store.update_device_ocv_settings(device_id, &preset, custom_array.as_deref())?;
            DEV | SET
        }
        M::UpdateDeviceWifiEndpoint {
            device_id,
            host,
            port,
            display_name,
        } => flag(
            store.update_device_wifi_endpoint(device_id, host, port, display_name)?,
            DEV | SET,
        ),
        M::UpdateDevicePreRepeatParams {
            device_id,
            frequency,
            bandwidth,
            spreading_factor,
            coding_rate,
        } => flag(
            store.update_device_pre_repeat_settings(
                device_id,
                frequency,
                bandwidth,
                spreading_factor,
                coding_rate,
            )?,
            DEV | SET,
        ),
        M::ClearRxLogEntries { radio_id } => {
            store.clear_rx_log_entries(radio_id)?;
            RX
        }
        M::SaveLinkPreview { preview } => {
            store.save_link_preview(&preview)?;
            MSG
        }
        M::PruneLinkPreviews {
            older_than,
            max_rows,
        } => {
            store.prune_link_previews(older_than, max_rows as usize)?;
            0
        }
        M::ClearLinkPreviews => {
            store.clear_link_previews()?;
            0
        }
        M::SaveDebugLogEntries { entries } => {
            store.save_debug_log_entries(&entries)?;
            0
        }
        M::PruneDebugLogEntries {
            older_than,
            max_rows,
        } => {
            store.prune_debug_log_entries(older_than, max_rows as usize)?;
            0
        }
        M::ClearDebugLogEntries => {
            store.clear_debug_log_entries()?;
            0
        }
        M::PruneNodeStatusSnapshots { older_than } => flag(
            store.delete_old_node_status_snapshots(older_than)? > 0,
            WATCH,
        ),
        M::RecordSelfTelemetrySnapshot {
            device_id,
            radio_id,
            node_public_key,
            telemetry,
            latitude,
            longitude,
            altitude,
            captured_at,
        } => {
            let loc = latitude
                .zip(longitude)
                .map(|(lat, lon)| (lat, lon, altitude));
            flag(
                store
                    .record_self_telemetry_snapshot(
                        device_id,
                        radio_id,
                        &node_public_key,
                        telemetry.as_deref(),
                        loc,
                        captured_at,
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
            target:
                T::Channel {
                    radio_id,
                    channel_index,
                },
        } => {
            effects.extend(engine.purge_sends(
                SendPurgeFilter::ChannelConversation {
                    radio_id: RadioId(radio_id),
                    channel_index,
                },
                clock,
            )?);
            store.clear_channel_conversation(radio_id, channel_index)?;
            MSG | CHAN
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
            update_nickname,
            nickname,
            is_blocked,
            is_favorite,
            clear_remote_cli,
            is_pinned,
            is_muted,
            update_ocv,
            ocv_preset,
            ocv_custom_array,
        } => {
            let nickname = match (update_nickname, nickname) {
                (false, _) => ContactNicknameUpdate::Unchanged,
                (true, Some(n)) => ContactNicknameUpdate::Set(n),
                (true, None) => ContactNicknameUpdate::Clear,
            };
            let ocv = update_ocv.then_some((ocv_preset.as_deref(), ocv_custom_array.as_deref()));
            let patch = ContactLocalFieldsPatch {
                nickname,
                is_blocked,
                is_favorite,
                clear_remote_cli,
                is_pinned,
                is_muted,
                ocv,
            };
            let c = store.update_contact_local_fields(contact_id, patch)?;
            maybe_refresh_blocked(engine, c.block_transition, clock, &mut dirty, &mut effects)?;
            0
        }
        M::RemoveContactFromWatchlist {
            radio_id,
            contact_id,
        } => {
            store.update_watchlist_membership(contact_id, radio_id, false)?;
            effects.extend(engine.cancel_watchlist_for_contacts(
                RadioId(radio_id),
                &[contact_id],
                clock,
            )?);
            CONTACT | WATCH
        }
        M::SaveBlockedChannelSender {
            id,
            radio_id,
            name,
            date_blocked,
        } => {
            store.save_blocked_channel_sender(&BlockedChannelSenderDto {
                id,
                radio_id,
                name,
                date_blocked,
            })?;
            refresh(engine, &mut effects)?;
            CONTACT | MSG
        }
        M::DeleteBlockedChannelSender { radio_id, name } => {
            store.delete_blocked_channel_sender(radio_id, &name)?;
            refresh(engine, &mut effects)?;
            CONTACT | MSG
        }
        M::AddKnownRegion { radio_id, region } => {
            apply_known_region(store, engine, radio_id, &region, true, clock, &mut effects)?;
            DEV | RX
        }
        M::RemoveKnownRegion { radio_id, region } => {
            apply_known_region(store, engine, radio_id, &region, false, clock, &mut effects)?;
            DEV | RX
        }
        M::DemoteDeviceToGhost { device_id } => {
            ensure_not_active_device(engine, device_id, "demote")?;
            flag(
                store.demote_device_to_ghost(device_id)?.is_some(),
                DEV | SET,
            )
        }
        M::DeleteDevice { device_id } => {
            ensure_not_active_device(engine, device_id, "delete")?;
            flag(store.delete_device(device_id)?, DEV | SET)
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
                    channel_index,
                } => Ok(s.mark_channel_mentions_seen_returning_ids(radio_id, channel_index)?),
            },
        )
    }

    pub fn touch_contact_heard(
        &self,
        radio_id: UuidBytes,
        public_key: PublicKey32,
        at_epoch_secs: f64,
        unix_secs: u32,
    ) -> Result<bool, FfiError> {
        self.store_write(
            CONTACT,
            |u| *u,
            |s| {
                Ok(s.touch_contact_heard(
                    radio_id,
                    &public_key,
                    at_epoch_secs,
                    f64::from(unix_secs),
                )?)
            },
        )
    }

    pub fn remove_bluetooth_method(
        &self,
        peripheral_id: UuidBytes,
    ) -> Result<Option<DeviceDto>, FfiError> {
        self.remove_bluetooth_method_on_worker(peripheral_id)
    }
}
