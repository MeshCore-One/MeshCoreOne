use crate::custom_types::UuidBytes;
use crate::error::FfiError;
use crate::runtime::{FfiCancelToken, Mc1Runtime};
use mc1_codecs::media::{PreparedChannelMessage, prepare_channel_message_for_device};
use mc1_store::backup::dto::{
    BlockedChannelSenderDto, DeviceDto, DiscoveredNodeDto, MessageRepeatDto, NodeStatusSnapshotDto,
    ReactionDto, RoomMessageDto, SavedTracePathDto,
};
use mc1_store::store::channels::ChannelWithLocalMeta;
use mc1_store::store::contacts::{ContactAvatarRow, ContactWithAvatarMeta};
use mc1_store::store::message_search::{ConversationSearchHit, GlobalMessageSearchHit};
use mc1_store::store::message_window::{
    CenteredMessageSummaryWindow, MessagePageCursor, MessageSummaryCursorPage, MessageSummaryWindow,
};
use mc1_store::store::messages::{FailedSendConversationKeys, MessageSummaryRow};
use mc1_store::store::rooms::RemoteNodeSessionWithLocalMeta;
use mc1_store::store::{
    DebugLogEntryDto, LinkPreviewDataDto, PendingRadioEraseDto, RecentlyBlockedMessageDto,
    RxLogEntryDto, TextRulesConversation, TextRulesKind, UnreadCounts, WatchlistFailureEntry,
};
use std::collections::{BTreeMap, HashMap};
use std::sync::Arc;
use std::sync::atomic::AtomicBool;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiConversationKey {
    Direct {
        radio_id: UuidBytes,
        contact_id: UuidBytes,
    },
    Channel {
        radio_id: UuidBytes,
        channel_index: u8,
    },
    Room {
        radio_id: UuidBytes,
        session_id: UuidBytes,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiContactListFilter {
    All,
    Conversations,
    Blocked,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiDeviceQuery {
    Active,
    ById { id: UuidBytes },
    ByRadioId { radio_id: UuidBytes },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiContactQuery {
    ById {
        radio_id: Option<UuidBytes>,
        contact_id: UuidBytes,
    },
    ByPublicKey {
        radio_id: UuidBytes,
        public_key: Vec<u8>,
    },
    ByPublicKeyPrefix {
        radio_id: UuidBytes,
        public_key_prefix: Vec<u8>,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiChannelQuery {
    ById { id: UuidBytes },
    ByIndex { radio_id: UuidBytes, index: u8 },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiRemoteSessionQuery {
    ById {
        session_id: UuidBytes,
    },
    ByRadio {
        radio_id: UuidBytes,
        connected_only: bool,
    },
    ByPublicKey {
        radio_id: UuidBytes,
        public_key: Vec<u8>,
    },
    ByPublicKeyPrefix {
        radio_id: UuidBytes,
        public_key_prefix: Vec<u8>,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSavedTracePathQuery {
    ById { id: UuidBytes },
    ByRadio { radio_id: UuidBytes },
}

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum FfiNodeSnapshotQuery {
    SelfTelemetry {
        radio_id: UuidBytes,
        public_key: Vec<u8>,
    },
    StatusBaseline {
        public_key: Vec<u8>,
        now_secs: f64,
    },
    Latest {
        public_key: Vec<u8>,
    },
    History {
        public_key: Vec<u8>,
        since_secs: Option<f64>,
    },
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiNeighborBaseline {
    pub previous_snapshot: Option<NodeStatusSnapshotDto>,
    pub seen_prefixes: Vec<Vec<u8>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiGlobalSearchScope {
    pub include_direct: bool,
    pub include_channels: bool,
    pub include_rooms: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiLastMessagesEntry {
    pub conversation_id: UuidBytes,
    pub messages: Vec<MessageSummaryRow>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiRemoteSessionRow {
    pub meta: RemoteNodeSessionWithLocalMeta,
    pub is_connected: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiFailedSendConversationKeys {
    pub contact_ids: Vec<UuidBytes>,
    pub channel_ids: Vec<UuidBytes>,
    pub room_session_ids: Vec<UuidBytes>,
}

impl From<FailedSendConversationKeys> for FfiFailedSendConversationKeys {
    fn from(k: FailedSendConversationKeys) -> Self {
        Self {
            contact_ids: k.contact_ids.into_iter().collect(),
            channel_ids: k.channel_ids.into_iter().collect(),
            room_session_ids: k.room_session_ids.into_iter().collect(),
        }
    }
}

fn map_vals<T>(
    rows: Result<HashMap<Vec<u8>, T>, mc1_store::StorageError>,
) -> Result<Vec<T>, FfiError> {
    Ok(rows?.into_values().collect())
}
fn map_last_messages(
    map: BTreeMap<UuidBytes, Vec<MessageSummaryRow>>,
) -> Vec<FfiLastMessagesEntry> {
    map.into_iter()
        .map(|(conversation_id, messages)| FfiLastMessagesEntry {
            conversation_id,
            messages,
        })
        .collect()
}

impl Mc1Runtime {
    fn search_with_cancel<T>(
        &self,
        cancel: &Arc<FfiCancelToken>,
        f: impl FnOnce(&mc1_store::db::SqliteStore, &Arc<AtomicBool>) -> Result<Vec<T>, FfiError>,
    ) -> Result<Vec<T>, FfiError> {
        self.with_store(|store| {
            if cancel.is_cancelled() {
                return Err(FfiError::Cancelled);
            }
            let _cancel_guard = store.register_cancel_token(cancel.flag())?;
            self.ensure_open()?;
            f(store, cancel.flag())
        })
    }
}

#[uniffi::export]
impl Mc1Runtime {
    pub fn fetch_devices(&self) -> Result<Vec<DeviceDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_devices()?))
    }
    pub fn fetch_device(&self, query: FfiDeviceQuery) -> Result<Option<DeviceDto>, FfiError> {
        self.with_store(|s| {
            Ok(match query {
                FfiDeviceQuery::Active => s.fetch_active_device()?,
                FfiDeviceQuery::ById { id } => s.fetch_device_by_id(id)?,
                FfiDeviceQuery::ByRadioId { radio_id } => s.fetch_device_by_radio_id(radio_id)?,
            })
        })
    }
    pub fn fetch_pending_radio_erases(&self) -> Result<Vec<PendingRadioEraseDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_pending_radio_erases()?))
    }
    pub fn get_total_unread_counts(&self, radio_id: UuidBytes) -> Result<UnreadCounts, FfiError> {
        self.with_store(|s| Ok(s.get_total_unread_counts(radio_id)?))
    }
    pub fn fetch_failed_send_conversation_keys(
        &self,
        radio_id: UuidBytes,
    ) -> Result<FfiFailedSendConversationKeys, FfiError> {
        self.with_store(|s| Ok(s.fetch_failed_send_conversation_keys(radio_id)?.into()))
    }
    pub fn fetch_contacts(
        &self,
        radio_id: UuidBytes,
        filter: FfiContactListFilter,
    ) -> Result<Vec<ContactWithAvatarMeta>, FfiError> {
        self.with_store(|s| {
            Ok(match filter {
                FfiContactListFilter::All => s.fetch_contacts_with_avatar_meta(radio_id)?,
                FfiContactListFilter::Conversations => {
                    s.fetch_conversations_with_avatar_meta(radio_id)?
                }
                FfiContactListFilter::Blocked => {
                    s.fetch_blocked_contacts_with_avatar_meta(radio_id)?
                }
            })
        })
    }
    pub fn fetch_contact(
        &self,
        query: FfiContactQuery,
    ) -> Result<Option<ContactWithAvatarMeta>, FfiError> {
        self.with_store(|s| {
            Ok(match query {
                FfiContactQuery::ById {
                    radio_id: Some(r),
                    contact_id,
                } => s.fetch_contact_with_avatar_meta_by_id(r, contact_id)?,
                FfiContactQuery::ById {
                    radio_id: None,
                    contact_id,
                } => s.fetch_contact_with_avatar_meta_by_id_any_radio(contact_id)?,
                FfiContactQuery::ByPublicKey {
                    radio_id,
                    public_key,
                } => s.fetch_contact_with_avatar_meta_by_public_key(radio_id, &public_key)?,
                FfiContactQuery::ByPublicKeyPrefix {
                    radio_id,
                    public_key_prefix,
                } => s.fetch_contact_with_avatar_meta_by_prefix(radio_id, &public_key_prefix)?,
            })
        })
    }
    pub fn fetch_contact_ids(&self, radio_id: UuidBytes) -> Result<Vec<UuidBytes>, FfiError> {
        self.with_store(|s| Ok(s.fetch_contact_ids(radio_id)?))
    }
    pub fn fetch_contact_avatars(
        &self,
        public_keys: Vec<Vec<u8>>,
    ) -> Result<Vec<ContactAvatarRow>, FfiError> {
        self.with_store(|s| Ok(s.fetch_contact_avatars(&public_keys)?))
    }
    pub fn fetch_channels(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<ChannelWithLocalMeta>, FfiError> {
        self.with_store(|s| Ok(s.fetch_channels_with_local_meta(radio_id)?))
    }
    pub fn fetch_channel(
        &self,
        query: FfiChannelQuery,
    ) -> Result<Option<ChannelWithLocalMeta>, FfiError> {
        self.with_store(|s| {
            Ok(match query {
                FfiChannelQuery::ById { id } => s.fetch_channel_with_local_meta_by_id(id)?,
                FfiChannelQuery::ByIndex { radio_id, index } => {
                    s.fetch_channel_with_local_meta_by_index(radio_id, index)?
                }
            })
        })
    }
    pub fn fetch_message_window(
        &self,
        target: FfiConversationKey,
        anchor_sort_date: Option<f64>,
        limit: u32,
    ) -> Result<MessageSummaryWindow, FfiError> {
        let lim = limit as usize;
        self.with_store(|s| match target {
            FfiConversationKey::Direct {
                radio_id,
                contact_id,
            } => Ok(s.fetch_dm_message_window_no_preview(
                radio_id,
                contact_id,
                anchor_sort_date,
                lim,
            )?),
            FfiConversationKey::Channel {
                radio_id,
                channel_index,
            } => Ok(s.fetch_channel_message_window_no_preview(
                radio_id,
                channel_index,
                anchor_sort_date,
                lim,
            )?),
            FfiConversationKey::Room { .. } => Err(FfiError::InvalidArgument {
                detail: "use fetch_room_messages for Room targets".to_owned(),
            }),
        })
    }
    pub fn fetch_message_page(
        &self,
        target: FfiConversationKey,
        limit: u32,
        offset: u32,
    ) -> Result<MessageSummaryWindow, FfiError> {
        let (lim, off) = (limit as usize, offset as usize);
        self.with_store(|s| match target {
            FfiConversationKey::Direct {
                radio_id,
                contact_id,
            } => Ok(s.fetch_dm_messages_page_no_preview(radio_id, contact_id, lim, off)?),
            FfiConversationKey::Channel {
                radio_id,
                channel_index,
            } => Ok(s.fetch_channel_messages_page_no_preview(radio_id, channel_index, lim, off)?),
            FfiConversationKey::Room { .. } => Err(FfiError::InvalidArgument {
                detail: "use fetch_room_messages for Room targets".to_owned(),
            }),
        })
    }
    pub fn fetch_message_cursor_page(
        &self,
        target: FfiConversationKey,
        cursor: MessagePageCursor,
        newer: bool,
        limit: u32,
    ) -> Result<MessageSummaryCursorPage, FfiError> {
        let lim = limit as usize;
        self.with_store(|s| match target {
            FfiConversationKey::Direct {
                radio_id,
                contact_id,
            } => Ok(if newer {
                s.fetch_dm_messages_newer_than_no_preview(cursor, radio_id, contact_id, lim)?
            } else {
                s.fetch_dm_messages_older_than_no_preview(cursor, radio_id, contact_id, lim)?
            }),
            FfiConversationKey::Channel {
                radio_id,
                channel_index,
            } => Ok(if newer {
                s.fetch_channel_messages_newer_than_no_preview(
                    cursor,
                    radio_id,
                    channel_index,
                    lim,
                )?
            } else {
                s.fetch_channel_messages_older_than_no_preview(
                    cursor,
                    radio_id,
                    channel_index,
                    lim,
                )?
            }),
            FfiConversationKey::Room { .. } => Err(FfiError::InvalidArgument {
                detail: "use fetch_room_messages_before for Room targets".to_owned(),
            }),
        })
    }
    pub fn fetch_centered_message_window(
        &self,
        target: FfiConversationKey,
        center_message_id: UuidBytes,
        older_limit: u32,
        newer_count: u32,
    ) -> Result<Option<CenteredMessageSummaryWindow>, FfiError> {
        let (older, newer) = (older_limit as usize, newer_count as usize);
        self.with_store(|s| match target {
            FfiConversationKey::Direct {
                radio_id,
                contact_id,
            } => Ok(s.fetch_centered_dm_message_window_no_preview(
                center_message_id,
                radio_id,
                contact_id,
                older,
                newer,
            )?),
            FfiConversationKey::Channel {
                radio_id,
                channel_index,
            } => Ok(s.fetch_centered_channel_message_window_no_preview(
                center_message_id,
                radio_id,
                channel_index,
                older,
                newer,
            )?),
            FfiConversationKey::Room { .. } => Err(FfiError::InvalidArgument {
                detail: "centered window is not supported for Room targets".to_owned(),
            }),
        })
    }
    pub fn fetch_last_messages(
        &self,
        radio_id: UuidBytes,
        contact_ids: Vec<UuidBytes>,
        channel_indices: Vec<u8>,
        channel_ids: Vec<UuidBytes>,
        limit: u32,
    ) -> Result<Vec<FfiLastMessagesEntry>, FfiError> {
        self.with_store(|s| {
            if channel_indices.len() != channel_ids.len() {
                return Err(FfiError::InvalidArgument {
                    detail: "channel_indices and channel_ids must have equal length".to_owned(),
                });
            }
            let mut out = Vec::new();
            if !contact_ids.is_empty() {
                out.extend(map_last_messages(
                    s.fetch_last_messages_for_radio_no_preview(
                        radio_id,
                        &contact_ids,
                        limit as usize,
                    )?,
                ));
            }
            if !channel_indices.is_empty() {
                let specs: Vec<(UuidBytes, u8, UuidBytes)> = channel_indices
                    .into_iter()
                    .zip(channel_ids)
                    .map(|(idx, cid)| (radio_id, idx, cid))
                    .collect();
                out.extend(map_last_messages(
                    s.fetch_last_channel_messages_no_preview(&specs, limit as usize)?,
                ));
            }
            Ok(out)
        })
    }
    pub fn fetch_message_by_id(
        &self,
        id: UuidBytes,
    ) -> Result<Option<MessageSummaryRow>, FfiError> {
        self.with_store(|s| Ok(s.fetch_message_summary_by_id(id)?))
    }
    pub fn has_pending_send(&self, message_id: UuidBytes) -> Result<bool, FfiError> {
        self.with_store(|s| Ok(s.has_pending_send_for_message(message_id)?))
    }
    pub fn fetch_message_repeats(
        &self,
        message_id: UuidBytes,
    ) -> Result<Vec<MessageRepeatDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_message_repeats(message_id)?))
    }
    pub fn fetch_reactions(
        &self,
        message_id: UuidBytes,
        limit: u32,
    ) -> Result<Vec<ReactionDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_reactions(message_id, limit as usize)?))
    }
    pub fn reaction_exists(
        &self,
        message_id: UuidBytes,
        sender_name: String,
        emoji: String,
    ) -> Result<bool, FfiError> {
        self.with_store(|s| Ok(s.reaction_exists(message_id, &sender_name, &emoji)?))
    }
    pub fn fetch_remote_node_sessions(
        &self,
        query: FfiRemoteSessionQuery,
    ) -> Result<Vec<FfiRemoteSessionRow>, FfiError> {
        let conn = self.connected_sessions_snapshot();
        let rows = self.with_store(|s| {
            Ok(match query {
                FfiRemoteSessionQuery::ById { session_id } => s
                    .fetch_remote_node_session_with_local_meta_by_id_visible(session_id)?
                    .into_iter()
                    .collect(),
                FfiRemoteSessionQuery::ByPublicKey {
                    radio_id,
                    public_key,
                } => s
                    .fetch_remote_node_session_with_local_meta_by_public_key(radio_id, &public_key)?
                    .into_iter()
                    .collect(),
                FfiRemoteSessionQuery::ByPublicKeyPrefix {
                    radio_id,
                    public_key_prefix,
                } => s
                    .fetch_remote_node_session_with_local_meta_by_prefix(
                        radio_id,
                        &public_key_prefix,
                    )?
                    .into_iter()
                    .collect(),
                FfiRemoteSessionQuery::ByRadio {
                    radio_id,
                    connected_only: true,
                } => s.fetch_remote_node_sessions_with_local_meta_by_ids(
                    radio_id,
                    &conn.iter().copied().collect::<Vec<_>>(),
                )?,
                FfiRemoteSessionQuery::ByRadio {
                    radio_id,
                    connected_only: false,
                } => s.fetch_remote_node_sessions_with_local_meta(radio_id)?,
            })
        })?;
        Ok(rows
            .into_iter()
            .map(|meta| {
                let is_connected = conn.contains(&meta.session.id);
                FfiRemoteSessionRow { meta, is_connected }
            })
            .collect())
    }
    pub fn fetch_room_message_by_id(
        &self,
        message_id: UuidBytes,
    ) -> Result<Option<RoomMessageDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_room_message_visible(message_id)?))
    }
    pub fn fetch_room_messages(
        &self,
        radio_id: UuidBytes,
        session_id: UuidBytes,
        limit: Option<u32>,
        offset: Option<u32>,
    ) -> Result<Vec<RoomMessageDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_room_messages_for_radio(
                radio_id,
                session_id,
                limit.map(|l| l as usize),
                offset.map(|o| o as usize),
            )?)
        })
    }
    pub fn fetch_room_messages_newest(
        &self,
        radio_id: UuidBytes,
        session_id: UuidBytes,
        limit: u32,
    ) -> Result<Vec<RoomMessageDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_room_messages_newest_first_for_radio(radio_id, session_id, limit as usize)?)
        })
    }
    pub fn fetch_room_messages_before(
        &self,
        radio_id: UuidBytes,
        session_id: UuidBytes,
        before: MessagePageCursor,
        limit: u32,
    ) -> Result<Vec<RoomMessageDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_room_messages_before_for_radio(
                radio_id,
                session_id,
                before.timestamp,
                before.created_at,
                before.id,
                limit as usize,
            )?)
        })
    }
    pub fn search_conversation_messages(
        &self,
        target: FfiConversationKey,
        query: String,
        include_mecp_candidates: bool,
        limit: u32,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<Vec<ConversationSearchHit>, FfiError> {
        let (lim, mecp) = (limit as usize, include_mecp_candidates);
        self.search_with_cancel(&cancel, |s, flag| {
            Ok(match target {
                FfiConversationKey::Direct {
                    radio_id,
                    contact_id,
                } => s.search_direct_messages(radio_id, contact_id, &query, mecp, lim, flag)?,
                FfiConversationKey::Channel {
                    radio_id,
                    channel_index,
                } => s.search_channel_messages(radio_id, channel_index, &query, mecp, lim, flag)?,
                FfiConversationKey::Room {
                    radio_id,
                    session_id,
                } => s.search_room_messages(radio_id, session_id, &query, mecp, lim, flag)?,
            })
        })
    }
    pub fn search_global_messages(
        &self,
        radio_id: UuidBytes,
        query: String,
        scope: FfiGlobalSearchScope,
        include_mecp_candidates: bool,
        limit: u32,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<Vec<GlobalMessageSearchHit>, FfiError> {
        let (lim, mecp) = (limit as usize, include_mecp_candidates);
        self.search_with_cancel(&cancel, |s, flag| {
            Ok(s.search_global_messages(
                radio_id,
                &query,
                scope.include_direct,
                scope.include_channels,
                scope.include_rooms,
                mecp,
                lim,
                flag,
            )?)
        })
    }
    pub fn fetch_rx_log_entries(
        &self,
        radio_id: UuidBytes,
        limit: u32,
        offset: u32,
    ) -> Result<Vec<RxLogEntryDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_rx_log_entries_page(radio_id, limit as usize, offset as usize)?)
        })
    }
    pub fn fetch_saved_trace_paths(
        &self,
        query: FfiSavedTracePathQuery,
    ) -> Result<Vec<SavedTracePathDto>, FfiError> {
        self.with_store(|s| match query {
            FfiSavedTracePathQuery::ById { id } => {
                Ok(s.fetch_saved_trace_path(id)?.into_iter().collect())
            }
            FfiSavedTracePathQuery::ByRadio { radio_id } => {
                Ok(s.fetch_saved_trace_paths(radio_id)?)
            }
        })
    }
    pub fn fetch_discovered_nodes(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<DiscoveredNodeDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_discovered_nodes(radio_id)?))
    }
    pub fn fetch_blocked_channel_senders(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<BlockedChannelSenderDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_blocked_channel_senders(radio_id)?))
    }
    pub fn fetch_node_status_snapshots(
        &self,
        query: FfiNodeSnapshotQuery,
    ) -> Result<Vec<NodeStatusSnapshotDto>, FfiError> {
        self.with_store(|s| {
            Ok(match query {
                FfiNodeSnapshotQuery::SelfTelemetry {
                    radio_id,
                    public_key,
                } => s.fetch_self_telemetry_snapshots(radio_id, &public_key)?,
                FfiNodeSnapshotQuery::StatusBaseline {
                    public_key,
                    now_secs,
                } => s
                    .fetch_status_baseline(&public_key, now_secs)?
                    .into_iter()
                    .collect(),
                FfiNodeSnapshotQuery::Latest { public_key } => s
                    .fetch_latest_node_status_snapshot(&public_key)?
                    .into_iter()
                    .collect(),
                FfiNodeSnapshotQuery::History {
                    public_key,
                    since_secs,
                } => s.fetch_node_status_snapshots(&public_key, since_secs)?,
            })
        })
    }
    pub fn fetch_latest_battery_snapshots(
        &self,
        public_keys: Vec<Vec<u8>>,
        telemetry_only: bool,
    ) -> Result<Vec<NodeStatusSnapshotDto>, FfiError> {
        self.with_store(|s| {
            if telemetry_only {
                map_vals(s.fetch_latest_telemetry_battery_snapshots(&public_keys))
            } else {
                map_vals(s.fetch_latest_battery_snapshots(&public_keys))
            }
        })
    }
    pub fn fetch_neighbor_baseline(
        &self,
        public_key: Vec<u8>,
        now_secs: f64,
    ) -> Result<FfiNeighborBaseline, FfiError> {
        let (previous_snapshot, seen) =
            self.with_store(|s| Ok(s.fetch_neighbor_baseline(&public_key, now_secs)?))?;
        Ok(FfiNeighborBaseline {
            previous_snapshot,
            seen_prefixes: seen.into_iter().collect(),
        })
    }
    pub fn fetch_link_preview(&self, url: String) -> Result<Option<LinkPreviewDataDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_link_preview(&url)?))
    }
    pub fn fetch_debug_log_entries(
        &self,
        since_secs: f64,
        limit: u32,
    ) -> Result<Vec<DebugLogEntryDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_debug_log_entries(since_secs, limit as usize)?))
    }
    pub fn count_debug_log_entries(&self) -> Result<u32, FfiError> {
        let count = self.with_store(|s| Ok(s.count_debug_log_entries()?))?;
        u32::try_from(count).map_err(|_| FfiError::Storage {
            detail: format!("invalid debug log count: {count}"),
        })
    }
    pub fn fetch_recently_blocked_messages(
        &self,
    ) -> Result<Vec<RecentlyBlockedMessageDto>, FfiError> {
        self.with_store(|s| Ok(s.recently_blocked_messages()?))
    }
    pub fn has_recently_blocked_messages(
        &self,
        radio_id: UuidBytes,
        conversation_id: UuidBytes,
    ) -> Result<bool, FfiError> {
        self.with_store(|s| Ok(s.has_recently_blocked_messages(radio_id, conversation_id)?))
    }
    pub fn has_recently_blocked_identity(
        &self,
        radio_id: UuidBytes,
        conversation_id: Option<UuidBytes>,
        sender_prefix: Option<Vec<u8>>,
        sender_timestamp: u32,
        text_type_raw_value: Option<u8>,
        wire_text: Vec<u8>,
    ) -> Result<bool, FfiError> {
        self.with_store(|s| {
            Ok(s.has_recently_blocked_identity(
                radio_id,
                conversation_id,
                sender_prefix.as_deref(),
                sender_timestamp,
                text_type_raw_value,
                &wire_text,
            )?)
        })
    }
    pub fn fetch_text_rules_conversations(
        &self,
        kind: Option<TextRulesKind>,
    ) -> Result<Vec<TextRulesConversation>, FfiError> {
        self.with_store(|s| Ok(s.text_rules_conversations(kind)?))
    }
    pub fn fetch_watchlist_failures(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<WatchlistFailureEntry>, FfiError> {
        self.with_store(|s| Ok(s.fetch_watchlist_failures(radio_id)?))
    }
    pub fn prepare_channel_message(
        &self,
        radio_id: UuidBytes,
        text: String,
        force_group_text: bool,
    ) -> Result<PreparedChannelMessage, FfiError> {
        let device = self.with_store(|s| Ok(s.fetch_device_by_radio_id(radio_id)?))?;
        let device_info = device
            .as_ref()
            .map(|d| (d.node_name.as_str(), d.firmware_version));
        Ok(prepare_channel_message_for_device(
            &text,
            device_info,
            force_group_text,
        )?)
    }
}
