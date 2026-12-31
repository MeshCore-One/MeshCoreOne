use crate::custom_types::UuidBytes;
use crate::error::FfiError;
use crate::runtime::{FfiCancelToken, Mc1Runtime};
use crate::v2_types::{
    FfiConversationListSnapshot, FfiConversationTarget, FfiGlobalMessageSearchPage,
    FfiMessagePageCursorV2, FfiMessagePageDirection, FfiMessageSearchCursor,
    FfiMessageSearchFilter, FfiMessageSearchPage, FfiMessageWindowPageV2, FfiRoomMessageCursorV2,
    FfiRoomMessageWindowPageV2,
};
use mc1_codecs::media::{
    PreparedChannelMessage, decode_channel_app_data_envelope, mco_image_app_payload_from_text,
    parse_channel_mesh_seq, prepare_channel_message_for_device,
};
use mc1_codecs::meshseq::FORMAT_BYTE as MESH_SEQ_FORMAT_BYTE;
use mc1_codecs::reactions::{ReactionSummaryEntry, parse_reaction_summary};
use mc1_codecs::{ChannelId, ChannelSecret16, RadioId};
use mc1_store::RadioChannelSlotBinding;
use mc1_store::backup::dto::{
    self as dto2, BluetoothAddress, MessagePayloadKind, SnapshotSampleKind,
};
use mc1_store::codec::uuid_v5::{opt_secs_f64_to_ms, secs_f64_to_ms};
use mc1_store::db::SqliteStore;
use mc1_store::store::contacts::{
    MeshNodeDirectory, MeshNodeEntry, MeshNodePrefixMatch, PrefixMatch as StorePrefixMatch,
};
use mc1_store::store::message_window::MessagePageCursor as StoreMessagePageCursor;
use mc1_store::store::messages::FailedSendConversationKeys;
use mc1_store::store::{
    PendingRadioEraseDto, TextRule, TextRulesConversation, TextRulesKind, TextRulesPreference,
    UnreadCounts, WatchlistFailureEntry,
};
use mc1_store::uniffi_legacy::{
    BlockedChannelSenderDto, CenteredMessageWindow, ChannelDto, ContactAvatarRow, ContactDto,
    ConversationSearchHit, DebugLogEntryDto, DeviceDto, DiscoveredNodeDto, GlobalMessageSearchHit,
    LinkPreviewDataDto, MessageCursorPage, MessageDto, MessagePageCursor, MessageRepeatDto,
    MessageWindow, NodeStatusSnapshotDto, NodeStatusSnapshotHistory, PrefixMatch, ReactionDto,
    RecentlyBlockedMessageDto, RemoteAdminTargetDto, RoomMembershipDto, RoomMessageDto,
    RxLogEntryDto, SavedTracePathDto,
};
use std::collections::{BTreeMap, HashMap};
use std::sync::Arc;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiConversationKey {
    Direct {
        radio_id: RadioId,
        contact_id: UuidBytes,
    },
    Channel {
        radio_id: RadioId,
        channel_id: ChannelId,
    },
    Room {
        radio_id: RadioId,
        room_membership_id: UuidBytes,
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
    ByRadioId { radio_id: RadioId },
    ByBluetoothAddress { address: BluetoothAddress },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiContactQuery {
    ById {
        radio_id: Option<RadioId>,
        contact_id: UuidBytes,
    },
    ByPublicKey {
        radio_id: RadioId,
        public_key: Vec<u8>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiChannelQuery {
    ById {
        channel_id: ChannelId,
    },
    ByIndex {
        radio_id: RadioId,
        index: u8,
    },
    BySecret {
        radio_id: RadioId,
        secret: ChannelSecret16,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiRoomMembershipQuery {
    ById {
        room_membership_id: UuidBytes,
    },
    ByRadio {
        radio_id: RadioId,
        connected_only: bool,
    },
    ByPublicKey {
        radio_id: RadioId,
        public_key: Vec<u8>,
    },
    ByPublicKeyPrefix {
        radio_id: RadioId,
        public_key_prefix: Vec<u8>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiRemoteAdminTargetQuery {
    ById {
        target_id: UuidBytes,
    },
    ByRadio {
        radio_id: RadioId,
        connected_only: bool,
    },
    ByPublicKey {
        radio_id: RadioId,
        public_key: Vec<u8>,
    },
    ByPublicKeyPrefix {
        radio_id: RadioId,
        public_key_prefix: Vec<u8>,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSavedTracePathQuery {
    ById { id: UuidBytes },
    ByRadio { radio_id: RadioId },
}

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum FfiNodeSnapshotQuery {
    SelfTelemetry {
        radio_id: RadioId,
        public_key: Vec<u8>,
    },
    StatusBaseline {
        public_key: Vec<u8>,
        now_secs: f64,
    },
    Latest {
        public_key: Vec<u8>,
    },
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RoomMembershipView {
    pub membership: RoomMembershipDto,
    pub is_connected: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RemoteAdminTargetView {
    pub target: RemoteAdminTargetDto,
    pub is_connected: bool,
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

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiMessageContent {
    Text {
        text: String,
        has_inline_media: bool,
    },
    McoImageBytes(Vec<u8>),
    MeshSeqBytes(Vec<u8>),
}

impl FfiMessageContent {
    pub fn from_message_dto(msg: &MessageDto) -> Self {
        match msg.payload_kind {
            MessagePayloadKind::McoImage => {
                if let Some(bytes) = msg
                    .media_blob
                    .as_deref()
                    .and_then(decode_channel_app_data_envelope)
                    .map(|(_, app_payload)| app_payload.to_vec())
                    .or_else(|| mco_image_app_payload_from_text(&msg.text))
                {
                    return Self::McoImageBytes(bytes);
                }
            }
            MessagePayloadKind::MeshSeq => {
                if let Some(bytes) = msg
                    .media_blob
                    .as_deref()
                    .and_then(decode_channel_app_data_envelope)
                    .and_then(|(_, app_payload)| {
                        (app_payload.len() > 5 && app_payload[0] == MESH_SEQ_FORMAT_BYTE)
                            .then(|| app_payload[5..].to_vec())
                    })
                    .or_else(|| parse_channel_mesh_seq(&msg.text).map(|(_, raw)| raw))
                {
                    return Self::MeshSeqBytes(bytes);
                }
            }
            MessagePayloadKind::Text => {}
        }
        Self::Text {
            text: msg.text.clone(),
            has_inline_media: msg.has_inline_media,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, uniffi::Record)]
pub struct FfiReactionSummary {
    pub emoji: String,
    pub count: u32,
}

impl From<ReactionSummaryEntry> for FfiReactionSummary {
    fn from(entry: ReactionSummaryEntry) -> Self {
        Self {
            emoji: entry.emoji,
            count: entry.count,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiMessageView {
    pub message: MessageDto,
    pub content: FfiMessageContent,
    pub reaction_summary: Vec<FfiReactionSummary>,
}

impl From<MessageDto> for FfiMessageView {
    fn from(message: MessageDto) -> Self {
        let content = FfiMessageContent::from_message_dto(&message);
        let reaction_summary = message
            .reaction_summary
            .as_deref()
            .map(parse_reaction_summary)
            .unwrap_or_default()
            .into_iter()
            .map(Into::into)
            .collect();
        Self {
            message,
            content,
            reaction_summary,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiMessageWindow {
    pub messages: Vec<FfiMessageView>,
    pub has_more: bool,
}

impl From<MessageWindow> for FfiMessageWindow {
    fn from(window: MessageWindow) -> Self {
        Self {
            messages: window.messages.into_iter().map(Into::into).collect(),
            has_more: window.has_more,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiMessageCursorPage {
    pub messages: Vec<FfiMessageView>,
    pub has_more: bool,
    pub boundary_cursor: Option<MessagePageCursor>,
}

impl From<MessageCursorPage> for FfiMessageCursorPage {
    fn from(page: MessageCursorPage) -> Self {
        Self {
            messages: page.messages.into_iter().map(Into::into).collect(),
            has_more: page.has_more,
            boundary_cursor: page.boundary_cursor,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiCenteredMessageWindow {
    pub messages: Vec<FfiMessageView>,
    pub has_more_older: bool,
    pub has_more_newer: bool,
    pub oldest_cursor: Option<MessagePageCursor>,
    pub newest_cursor: Option<MessagePageCursor>,
}

impl From<CenteredMessageWindow> for FfiCenteredMessageWindow {
    fn from(window: CenteredMessageWindow) -> Self {
        Self {
            messages: window.messages.into_iter().map(Into::into).collect(),
            has_more_older: window.has_more_older,
            has_more_newer: window.has_more_newer,
            oldest_cursor: window.oldest_cursor,
            newest_cursor: window.newest_cursor,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiLastMessagesEntry {
    pub conversation_id: UuidBytes,
    pub messages: Vec<FfiMessageView>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiFailedSendConversationKeys {
    pub contact_ids: Vec<UuidBytes>,
    pub channel_ids: Vec<ChannelId>,
    pub room_membership_ids: Vec<UuidBytes>,
    pub unseen_failed_dm_count: i64,
    pub newest_failed_dm_repeats_heard: i64,
    pub newest_failed_dm_contact_id: Option<UuidBytes>,
}

impl From<FailedSendConversationKeys> for FfiFailedSendConversationKeys {
    fn from(k: FailedSendConversationKeys) -> Self {
        Self {
            contact_ids: k.contact_ids.into_iter().collect(),
            channel_ids: k.channel_ids.into_iter().map(ChannelId).collect(),
            room_membership_ids: k.room_membership_ids.into_iter().collect(),
            unseen_failed_dm_count: k.unseen_failed_dm_count,
            newest_failed_dm_repeats_heard: k.newest_failed_dm_repeats_heard,
            newest_failed_dm_contact_id: k.newest_failed_dm_contact_id,
        }
    }
}

fn map_vals<T, U: From<T>>(
    rows: Result<HashMap<Vec<u8>, T>, mc1_store::StorageError>,
) -> Result<Vec<U>, FfiError> {
    Ok(rows?.into_values().map(Into::into).collect())
}
fn map_last_messages(map: BTreeMap<UuidBytes, Vec<dto2::MessageDto>>) -> Vec<FfiLastMessagesEntry> {
    map.into_iter()
        .map(|(conversation_id, messages)| FfiLastMessagesEntry {
            conversation_id,
            messages: messages
                .into_iter()
                .map(|m| FfiMessageView::from(MessageDto::from(m)))
                .collect(),
        })
        .collect()
}

fn legacy_contact(
    s: &SqliteStore,
    c: dto2::ContactDto,
) -> Result<ContactDto, mc1_store::StorageError> {
    let wm = s.resolve_legacy_contact_read_watermark(&c)?;
    Ok(ContactDto::from_store_with_watermark(c, wm))
}

fn legacy_channel(
    s: &SqliteStore,
    ch: dto2::ChannelDto,
) -> Result<ChannelDto, mc1_store::StorageError> {
    let wm = s.resolve_legacy_channel_read_watermark(&ch)?;
    Ok(ChannelDto::from_store_with_watermark(ch, wm))
}

fn legacy_room(
    s: &SqliteStore,
    rm: dto2::RoomMembershipDto,
) -> Result<RoomMembershipDto, mc1_store::StorageError> {
    let wm = s.resolve_legacy_room_read_watermark(&rm)?;
    Ok(RoomMembershipDto::from_store_with_watermark(rm, wm))
}

#[uniffi::export]
impl Mc1Runtime {
    pub fn fetch_devices(&self) -> Result<Vec<DeviceDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_devices()?.into_iter().map(Into::into).collect()))
    }
    pub fn fetch_device(&self, query: FfiDeviceQuery) -> Result<Option<DeviceDto>, FfiError> {
        self.with_store(|s| {
            let dev = match query {
                FfiDeviceQuery::ByRadioId { radio_id } => s.fetch_device_by_radio_id(radio_id.0)?,
                FfiDeviceQuery::ByBluetoothAddress { address } => {
                    s.fetch_device_by_bluetooth_address(address)?
                }
            };
            Ok(dev.map(Into::into))
        })
    }
    pub fn fetch_pending_radio_erases(&self) -> Result<Vec<PendingRadioEraseDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_pending_radio_erases()?))
    }
    pub fn get_total_unread_counts(&self, radio_id: RadioId) -> Result<UnreadCounts, FfiError> {
        self.with_store(|s| Ok(s.get_total_unread_counts(radio_id.0)?))
    }
    pub fn fetch_failed_send_conversation_keys(
        &self,
        radio_id: RadioId,
    ) -> Result<FfiFailedSendConversationKeys, FfiError> {
        self.with_store(|s| Ok(s.fetch_failed_send_conversation_keys(radio_id.0)?.into()))
    }
    pub fn fetch_contacts(
        &self,
        radio_id: RadioId,
        filter: FfiContactListFilter,
    ) -> Result<Vec<ContactDto>, FfiError> {
        self.with_store(|s| {
            let rows = match filter {
                FfiContactListFilter::All => s.fetch_contacts_without_avatars(radio_id.0)?,
                FfiContactListFilter::Conversations => s.fetch_conversations(radio_id.0)?,
                FfiContactListFilter::Blocked => s.fetch_blocked_contacts(radio_id.0)?,
            };
            Ok(rows
                .into_iter()
                .map(|c| legacy_contact(s, c))
                .collect::<Result<Vec<_>, _>>()?)
        })
    }
    pub fn fetch_contact(&self, query: FfiContactQuery) -> Result<Option<ContactDto>, FfiError> {
        self.with_store(|s| {
            let row = match query {
                FfiContactQuery::ById {
                    radio_id: Some(r),
                    contact_id,
                } => s.fetch_contact_by_id(r.0, contact_id)?,
                FfiContactQuery::ById {
                    radio_id: None,
                    contact_id,
                } => s.fetch_contact_without_avatar_by_id(contact_id)?,
                FfiContactQuery::ByPublicKey {
                    radio_id,
                    public_key,
                } => s.fetch_contact_without_avatar_by_public_key(radio_id.0, &public_key)?,
            };
            Ok(row.map(|c| legacy_contact(s, c)).transpose()?)
        })
    }
    pub fn fetch_contact_by_prefix(
        &self,
        radio_id: RadioId,
        public_key_prefix: Vec<u8>,
    ) -> Result<PrefixMatch, FfiError> {
        self.with_store(|s| {
            Ok(
                match s.fetch_contact_without_avatar_by_prefix(radio_id.0, &public_key_prefix)? {
                    StorePrefixMatch::None => PrefixMatch::None,
                    StorePrefixMatch::Unique(c) => PrefixMatch::Unique(legacy_contact(s, c)?),
                    StorePrefixMatch::Ambiguous => PrefixMatch::Ambiguous,
                },
            )
        })
    }
    pub fn fetch_mesh_node_directory(
        &self,
        radio_id: RadioId,
    ) -> Result<MeshNodeDirectory, FfiError> {
        self.with_store(|s| Ok(s.fetch_mesh_node_directory(radio_id.0)?))
    }
    pub fn fetch_mesh_node_by_public_key(
        &self,
        radio_id: RadioId,
        public_key: Vec<u8>,
    ) -> Result<Option<MeshNodeEntry>, FfiError> {
        self.with_store(|s| Ok(s.fetch_mesh_node_by_public_key(radio_id.0, &public_key)?))
    }
    pub fn fetch_mesh_node_by_prefix(
        &self,
        radio_id: RadioId,
        public_key_prefix: Vec<u8>,
    ) -> Result<MeshNodePrefixMatch, FfiError> {
        self.with_store(|s| Ok(s.fetch_mesh_node_by_prefix(radio_id.0, &public_key_prefix)?))
    }
    pub fn fetch_contact_ids(&self, radio_id: RadioId) -> Result<Vec<UuidBytes>, FfiError> {
        self.with_store(|s| Ok(s.fetch_contact_ids(radio_id.0)?))
    }
    pub fn fetch_contact_avatars(
        &self,
        public_keys: Vec<Vec<u8>>,
    ) -> Result<Vec<ContactAvatarRow>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_contact_avatars(&public_keys)?
                .into_iter()
                .map(Into::into)
                .collect())
        })
    }
    pub fn fetch_channels(&self, radio_id: RadioId) -> Result<Vec<ChannelDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_channels(radio_id.0)?
                .into_iter()
                .map(|ch| legacy_channel(s, ch))
                .collect::<Result<Vec<_>, _>>()?)
        })
    }
    pub fn fetch_radio_channel_slots(
        &self,
        radio_id: RadioId,
    ) -> Result<Vec<RadioChannelSlotBinding>, FfiError> {
        self.with_store(|s| Ok(s.fetch_radio_channel_slots(radio_id.0)?))
    }
    pub fn fetch_channel(&self, query: FfiChannelQuery) -> Result<Option<ChannelDto>, FfiError> {
        self.with_store(|s| {
            let row = match query {
                FfiChannelQuery::ById { channel_id } => s.fetch_channel_by_id(channel_id.0)?,
                FfiChannelQuery::ByIndex { radio_id, index } => {
                    s.fetch_channel_by_index(radio_id.0, index)?
                }
                FfiChannelQuery::BySecret { radio_id, secret } => {
                    s.fetch_channel_by_secret(radio_id.0, secret.as_bytes())?
                }
            };
            Ok(row.map(|ch| legacy_channel(s, ch)).transpose()?)
        })
    }
    pub fn fetch_message_window(
        &self,
        target: FfiConversationKey,
        anchor_sort_date: Option<f64>,
        limit: u32,
    ) -> Result<FfiMessageWindow, FfiError> {
        let lim = limit as usize;
        let anchor_ms = opt_secs_f64_to_ms(anchor_sort_date, "anchor_sort_date")?;
        self.with_store(|s| match target {
            FfiConversationKey::Direct {
                radio_id,
                contact_id,
            } => Ok(MessageWindow::from(
                s.fetch_dm_message_window(radio_id.0, contact_id, anchor_ms, lim)?,
            )
            .into()),
            FfiConversationKey::Channel {
                radio_id,
                channel_id,
            } => Ok(MessageWindow::from(s.fetch_channel_message_window(
                radio_id.0,
                channel_id.0,
                anchor_ms,
                lim,
            )?)
            .into()),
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
    ) -> Result<FfiMessageCursorPage, FfiError> {
        let lim = limit as usize;
        let cursor = StoreMessagePageCursor::try_from(cursor)?;
        self.with_store(|s| match target {
            FfiConversationKey::Direct {
                radio_id,
                contact_id,
            } => Ok(MessageCursorPage::from(if newer {
                s.fetch_dm_messages_newer_than(cursor, radio_id.0, contact_id, lim)?
            } else {
                s.fetch_dm_messages_older_than(cursor, radio_id.0, contact_id, lim)?
            })
            .into()),
            FfiConversationKey::Channel {
                radio_id,
                channel_id,
            } => Ok(MessageCursorPage::from(if newer {
                s.fetch_channel_messages_newer_than(cursor, radio_id.0, channel_id.0, lim)?
            } else {
                s.fetch_channel_messages_older_than(cursor, radio_id.0, channel_id.0, lim)?
            })
            .into()),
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
    ) -> Result<Option<FfiCenteredMessageWindow>, FfiError> {
        let (older, newer) = (older_limit as usize, newer_count as usize);
        self.with_store(|s| match target {
            FfiConversationKey::Direct {
                radio_id,
                contact_id,
            } => Ok(s
                .fetch_centered_dm_message_window(
                    center_message_id,
                    radio_id.0,
                    contact_id,
                    older,
                    newer,
                )?
                .map(|w| FfiCenteredMessageWindow::from(CenteredMessageWindow::from(w)))),
            FfiConversationKey::Channel {
                radio_id,
                channel_id,
            } => Ok(s
                .fetch_centered_channel_message_window(
                    center_message_id,
                    radio_id.0,
                    channel_id.0,
                    older,
                    newer,
                )?
                .map(|w| FfiCenteredMessageWindow::from(CenteredMessageWindow::from(w)))),
            FfiConversationKey::Room { .. } => Err(FfiError::InvalidArgument {
                detail: "centered window is not supported for Room targets".to_owned(),
            }),
        })
    }
    pub fn fetch_last_messages(
        &self,
        radio_id: RadioId,
        contact_ids: Vec<UuidBytes>,
        channel_ids: Vec<ChannelId>,
        limit: u32,
    ) -> Result<Vec<FfiLastMessagesEntry>, FfiError> {
        self.with_store(|s| {
            let mut out = Vec::new();
            if !contact_ids.is_empty() {
                out.extend(map_last_messages(s.fetch_last_messages(
                    radio_id.0,
                    &contact_ids,
                    limit as usize,
                )?));
            }
            if !channel_ids.is_empty() {
                let ids: Vec<UuidBytes> = channel_ids.into_iter().map(|c| c.0).collect();
                out.extend(map_last_messages(s.fetch_last_channel_messages(
                    radio_id.0,
                    &ids,
                    limit as usize,
                )?));
            }
            Ok(out)
        })
    }
    pub fn fetch_message_by_id(&self, id: UuidBytes) -> Result<Option<FfiMessageView>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_message(id)?
                .map(|m| FfiMessageView::from(MessageDto::from(m))))
        })
    }
    pub fn has_pending_send(&self, message_id: UuidBytes) -> Result<bool, FfiError> {
        self.with_store(|s| Ok(s.has_pending_send(message_id)?))
    }
    pub fn fetch_message_repeats(
        &self,
        message_id: UuidBytes,
    ) -> Result<Vec<MessageRepeatDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_message_repeats(message_id)?
                .into_iter()
                .map(Into::into)
                .collect())
        })
    }
    pub fn fetch_reactions(
        &self,
        message_id: UuidBytes,
        limit: u32,
    ) -> Result<Vec<ReactionDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_reactions(message_id, limit as usize)?
                .into_iter()
                .map(Into::into)
                .collect())
        })
    }
    pub fn fetch_reaction_summary(
        &self,
        message_id: UuidBytes,
    ) -> Result<Vec<FfiReactionSummary>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_reaction_summary(message_id)?
                .into_iter()
                .map(Into::into)
                .collect())
        })
    }
    pub fn fetch_active_outgoing_reactions(
        &self,
        radio_id: RadioId,
    ) -> Result<Vec<ReactionDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_active_outgoing_reactions(radio_id.0)?
                .into_iter()
                .map(Into::into)
                .collect())
        })
    }
    pub fn reaction_exists(
        &self,
        message_id: UuidBytes,
        sender_name: String,
        emoji: String,
    ) -> Result<bool, FfiError> {
        self.with_store(|s| Ok(s.reaction_exists(message_id, &sender_name, &emoji)?))
    }
    pub fn fetch_room_memberships(
        &self,
        query: FfiRoomMembershipQuery,
    ) -> Result<Vec<RoomMembershipView>, FfiError> {
        let conn = self.connected_room_memberships_snapshot();
        let rows: Vec<RoomMembershipDto> = self.with_store(|s| {
            let rows = match query {
                FfiRoomMembershipQuery::ById { room_membership_id } => s
                    .fetch_room_membership_by_id(room_membership_id)?
                    .into_iter()
                    .collect(),
                FfiRoomMembershipQuery::ByPublicKey {
                    radio_id,
                    public_key,
                } => s
                    .fetch_room_membership_by_public_key(radio_id.0, &public_key)?
                    .into_iter()
                    .collect(),
                FfiRoomMembershipQuery::ByPublicKeyPrefix {
                    radio_id,
                    public_key_prefix,
                } => s
                    .fetch_room_membership_by_prefix(radio_id.0, &public_key_prefix)?
                    .into_iter()
                    .collect(),
                FfiRoomMembershipQuery::ByRadio {
                    radio_id,
                    connected_only: true,
                } => {
                    let ids: Vec<UuidBytes> = conn
                        .get(&radio_id)
                        .map(|set| set.iter().copied().collect())
                        .unwrap_or_default();
                    s.fetch_room_memberships_by_ids(radio_id.0, &ids)?
                }
                FfiRoomMembershipQuery::ByRadio {
                    radio_id,
                    connected_only: false,
                } => s.fetch_room_memberships(radio_id.0)?,
            };
            Ok(rows
                .into_iter()
                .map(|rm| legacy_room(s, rm))
                .collect::<Result<Vec<_>, _>>()?)
        })?;
        Ok(rows
            .into_iter()
            .map(|membership| {
                let is_connected = conn
                    .get(&RadioId(membership.radio_id))
                    .is_some_and(|set| set.contains(&membership.id));
                RoomMembershipView {
                    membership,
                    is_connected,
                }
            })
            .collect())
    }
    pub fn fetch_remote_admin_targets(
        &self,
        query: FfiRemoteAdminTargetQuery,
    ) -> Result<Vec<RemoteAdminTargetView>, FfiError> {
        let conn = self.connected_remote_admin_targets_snapshot();
        let rows: Vec<RemoteAdminTargetDto> = self.with_store(|s| {
            let rows = match query {
                FfiRemoteAdminTargetQuery::ById { target_id } => s
                    .fetch_remote_admin_target_by_id(target_id)?
                    .into_iter()
                    .collect(),
                FfiRemoteAdminTargetQuery::ByPublicKey {
                    radio_id,
                    public_key,
                } => s
                    .fetch_remote_admin_target_by_public_key(radio_id.0, &public_key)?
                    .into_iter()
                    .collect(),
                FfiRemoteAdminTargetQuery::ByPublicKeyPrefix {
                    radio_id,
                    public_key_prefix,
                } => s
                    .fetch_remote_admin_target_by_prefix(radio_id.0, &public_key_prefix)?
                    .into_iter()
                    .collect(),
                FfiRemoteAdminTargetQuery::ByRadio {
                    radio_id,
                    connected_only: true,
                } => {
                    let ids: Vec<UuidBytes> = conn
                        .get(&radio_id)
                        .map(|set| set.iter().copied().collect())
                        .unwrap_or_default();
                    s.fetch_remote_admin_targets_by_ids(radio_id.0, &ids)?
                }
                FfiRemoteAdminTargetQuery::ByRadio {
                    radio_id,
                    connected_only: false,
                } => s.fetch_remote_admin_targets(radio_id.0)?,
            };
            Ok(rows.into_iter().map(Into::into).collect())
        })?;
        Ok(rows
            .into_iter()
            .map(|target| {
                let is_connected = conn
                    .get(&RadioId(target.radio_id))
                    .is_some_and(|set| set.contains(&target.id));
                RemoteAdminTargetView {
                    target,
                    is_connected,
                }
            })
            .collect())
    }
    pub fn fetch_room_message_by_id(
        &self,
        message_id: UuidBytes,
    ) -> Result<Option<RoomMessageDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_room_message(message_id)?.map(Into::into)))
    }
    pub fn fetch_room_messages(
        &self,
        radio_id: RadioId,
        room_membership_id: UuidBytes,
        limit: Option<u32>,
        offset: Option<u32>,
    ) -> Result<Vec<RoomMessageDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_room_messages_for_radio(
                radio_id.0,
                room_membership_id,
                limit.map(|l| l as usize),
                offset.map(|o| o as usize),
            )?
            .into_iter()
            .map(Into::into)
            .collect())
        })
    }
    pub fn fetch_room_messages_newest(
        &self,
        radio_id: RadioId,
        room_membership_id: UuidBytes,
        limit: u32,
    ) -> Result<Vec<RoomMessageDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_room_messages_newest_first_for_radio(
                radio_id.0,
                room_membership_id,
                limit as usize,
            )?
            .into_iter()
            .map(Into::into)
            .collect())
        })
    }
    pub fn fetch_room_messages_before(
        &self,
        radio_id: RadioId,
        room_membership_id: UuidBytes,
        before: MessagePageCursor,
        limit: u32,
    ) -> Result<Vec<RoomMessageDto>, FfiError> {
        let before_created_at_ms = secs_f64_to_ms(before.created_at, "before.created_at")?;
        self.with_store(|s| {
            Ok(s.fetch_room_messages_before_for_radio(
                radio_id.0,
                room_membership_id,
                before.timestamp,
                before_created_at_ms,
                before.id,
                limit as usize,
            )?
            .into_iter()
            .map(Into::into)
            .collect())
        })
    }
    pub fn search_conversation_messages(
        &self,
        target: FfiConversationKey,
        query: String,
        limit: u32,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<Vec<ConversationSearchHit>, FfiError> {
        let lim = limit as usize;
        self.with_registered_cancel_token(&cancel, |s, flag| {
            let hits = match target {
                FfiConversationKey::Direct {
                    radio_id,
                    contact_id,
                } => s.search_direct_messages(radio_id.0, contact_id, &query, false, lim, flag)?,
                FfiConversationKey::Channel {
                    radio_id,
                    channel_id,
                } => {
                    s.search_channel_messages(radio_id.0, channel_id.0, &query, false, lim, flag)?
                }
                FfiConversationKey::Room {
                    radio_id,
                    room_membership_id,
                } => s.search_room_messages(
                    radio_id.0,
                    room_membership_id,
                    &query,
                    false,
                    lim,
                    flag,
                )?,
            };
            Ok(hits.into_iter().map(Into::into).collect())
        })
    }
    pub fn search_global_messages(
        &self,
        radio_id: RadioId,
        query: String,
        scope: FfiGlobalSearchScope,
        limit: u32,
        cancel: Arc<FfiCancelToken>,
    ) -> Result<Vec<GlobalMessageSearchHit>, FfiError> {
        let lim = limit as usize;
        self.with_registered_cancel_token(&cancel, |s, flag| {
            Ok(s.search_global_messages(
                radio_id.0,
                &query,
                scope.include_direct,
                scope.include_channels,
                scope.include_rooms,
                false,
                lim,
                flag,
            )?
            .into_iter()
            .map(Into::into)
            .collect())
        })
    }
    pub fn fetch_rx_log_entries(
        &self,
        radio_id: RadioId,
        limit: u32,
        offset: u32,
    ) -> Result<Vec<RxLogEntryDto>, FfiError> {
        self.with_store(|s| {
            Ok(
                s.fetch_rx_log_entries_page(radio_id.0, limit as usize, offset as usize)?
                    .into_iter()
                    .map(Into::into)
                    .collect(),
            )
        })
    }
    pub fn fetch_saved_trace_paths(
        &self,
        query: FfiSavedTracePathQuery,
    ) -> Result<Vec<SavedTracePathDto>, FfiError> {
        self.with_store(|s| {
            let rows = match query {
                FfiSavedTracePathQuery::ById { id } => {
                    s.fetch_saved_trace_path(id)?.into_iter().collect()
                }
                FfiSavedTracePathQuery::ByRadio { radio_id } => {
                    s.fetch_saved_trace_paths(radio_id.0)?
                }
            };
            Ok(rows.into_iter().map(Into::into).collect())
        })
    }
    pub fn fetch_discovered_nodes(
        &self,
        radio_id: RadioId,
    ) -> Result<Vec<DiscoveredNodeDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_discovered_nodes(radio_id.0)?
                .into_iter()
                .map(Into::into)
                .collect())
        })
    }
    pub fn fetch_blocked_channel_senders(
        &self,
        radio_id: RadioId,
    ) -> Result<Vec<BlockedChannelSenderDto>, FfiError> {
        self.with_store(|s| {
            Ok(s.fetch_blocked_channel_senders(radio_id.0)?
                .into_iter()
                .map(Into::into)
                .collect())
        })
    }
    pub fn fetch_node_status_snapshots(
        &self,
        query: FfiNodeSnapshotQuery,
    ) -> Result<Vec<NodeStatusSnapshotDto>, FfiError> {
        self.with_store(|s| {
            let rows = match query {
                FfiNodeSnapshotQuery::SelfTelemetry {
                    radio_id,
                    public_key,
                } => s.fetch_self_telemetry_snapshots(radio_id.0, &public_key)?,
                FfiNodeSnapshotQuery::StatusBaseline {
                    public_key,
                    now_secs,
                } => {
                    let now_ms = secs_f64_to_ms(now_secs, "now_secs")?;
                    s.fetch_status_baseline(&public_key, now_ms)?
                        .into_iter()
                        .collect()
                }
                FfiNodeSnapshotQuery::Latest { public_key } => s
                    .fetch_latest_node_status_snapshot(&public_key)?
                    .into_iter()
                    .collect(),
            };
            Ok(rows.into_iter().map(Into::into).collect())
        })
    }
    pub fn fetch_node_status_snapshot_history(
        &self,
        node_public_key: Vec<u8>,
        since_secs: Option<f64>,
    ) -> Result<NodeStatusSnapshotHistory, FfiError> {
        let since_ms = opt_secs_f64_to_ms(since_secs, "since_secs")?;
        self.with_store(|s| {
            Ok(
                s.fetch_node_status_snapshot_history(&node_public_key, since_ms)?
                    .into(),
            )
        })
    }
    pub fn fetch_latest_node_status_snapshot_by_kind(
        &self,
        node_public_key: Vec<u8>,
        sample_kind: SnapshotSampleKind,
    ) -> Result<Option<NodeStatusSnapshotDto>, FfiError> {
        self.with_store(|s| {
            Ok(
                s.fetch_latest_node_status_snapshot_by_kind(&node_public_key, sample_kind)?
                    .map(Into::into),
            )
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
        let now_ms = secs_f64_to_ms(now_secs, "now_secs")?;
        let (previous_snapshot, seen) =
            self.with_store(|s| Ok(s.fetch_neighbor_baseline(&public_key, now_ms)?))?;
        Ok(FfiNeighborBaseline {
            previous_snapshot: previous_snapshot.map(Into::into),
            seen_prefixes: seen.into_iter().collect(),
        })
    }
    pub fn fetch_link_preview(&self, url: String) -> Result<Option<LinkPreviewDataDto>, FfiError> {
        self.with_store(|s| Ok(s.fetch_link_preview(&url)?.map(Into::into)))
    }
    pub fn fetch_debug_log_entries(
        &self,
        since_secs: f64,
        limit: u32,
    ) -> Result<Vec<DebugLogEntryDto>, FfiError> {
        let since_ms = secs_f64_to_ms(since_secs, "since_secs")?;
        self.with_store(|s| {
            Ok(s.fetch_debug_log_entries(since_ms, limit as usize)?
                .into_iter()
                .map(Into::into)
                .collect())
        })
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
        self.with_store(|s| {
            Ok(s.recently_blocked_messages()?
                .into_iter()
                .map(Into::into)
                .collect())
        })
    }
    pub fn count_recently_blocked_messages(&self) -> Result<u32, FfiError> {
        let count = self.with_store(|s| Ok(s.count_recently_blocked_messages()?))?;
        u32::try_from(count).map_err(|_| FfiError::Storage {
            detail: format!("invalid recently blocked count: {count}"),
        })
    }
    pub fn fetch_text_rules(&self) -> Result<Vec<TextRule>, FfiError> {
        self.with_store(|s| Ok(s.fetch_text_rules()?))
    }
    pub fn fetch_text_rules_preference(&self) -> Result<TextRulesPreference, FfiError> {
        self.with_store(|s| Ok(s.fetch_text_rules_preference()?))
    }
    pub fn fetch_text_rules_conversations(
        &self,
        kind: Option<TextRulesKind>,
    ) -> Result<Vec<TextRulesConversation>, FfiError> {
        self.with_store(|s| Ok(s.text_rules_conversations(kind)?))
    }
    pub fn fetch_watchlist_failures(
        &self,
        radio_id: RadioId,
    ) -> Result<Vec<WatchlistFailureEntry>, FfiError> {
        self.with_store(|s| Ok(s.fetch_watchlist_failures(radio_id.0)?))
    }
    #[uniffi::method(default(sender_name_override = None))]
    pub fn prepare_channel_message(
        &self,
        radio_id: RadioId,
        text: String,
        force_group_text: bool,
        sender_name_override: Option<String>,
    ) -> Result<PreparedChannelMessage, FfiError> {
        let device = self.with_store(|s| Ok(s.fetch_device_by_radio_id(radio_id.0)?))?;
        let device_info = device.as_ref().map(|d| {
            let name = sender_name_override
                .as_deref()
                .unwrap_or(d.node_name.as_str());
            (name, d.firmware_version)
        });
        Ok(prepare_channel_message_for_device(
            &text,
            device_info,
            force_group_text,
        )?)
    }

    // -----------------------------------------------------------------------
    // Wave 5: Coarse Atomic 2.0 Snapshots, Structured Search & Window Paging
    // -----------------------------------------------------------------------

    #[uniffi::method(default(cancel = None))]
    pub fn fetch_conversation_list_snapshot(
        &self,
        radio_id: RadioId,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<FfiConversationListSnapshot, FfiError> {
        let connected = self
            .connected_room_memberships_snapshot()
            .remove(&radio_id)
            .unwrap_or_default();
        let snap = match cancel {
            Some(ref tok) => self.with_registered_cancel_token(tok, |s, flag| {
                Ok(s.fetch_conversation_list_snapshot(radio_id.0, Some(flag.as_ref()))?)
            })?,
            None => {
                self.with_store(|s| Ok(s.fetch_conversation_list_snapshot(radio_id.0, None)?))?
            }
        };
        Ok(FfiConversationListSnapshot::from_store(snap, &connected))
    }

    #[uniffi::method(default(cursor = None, cancel = None))]
    pub fn search_conversation_page(
        &self,
        radio_id: RadioId,
        target: FfiConversationTarget,
        query: FfiMessageSearchFilter,
        cursor: Option<FfiMessageSearchCursor>,
        limit: u32,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<FfiMessageSearchPage, FfiError> {
        let store_filter = query.into_store_filter();
        let store_cursor = cursor.map(Into::into);
        let store_target = target.into_search_target();
        let page = match cancel {
            Some(ref tok) => self.with_registered_cancel_token(tok, |s, flag| {
                Ok(s.search_conversation_page(
                    radio_id.0,
                    store_target,
                    &store_filter,
                    store_cursor,
                    limit as usize,
                    flag.as_ref(),
                )?)
            })?,
            None => {
                let no_cancel = std::sync::atomic::AtomicBool::new(false);
                self.with_store(|s| {
                    Ok(s.search_conversation_page(
                        radio_id.0,
                        store_target,
                        &store_filter,
                        store_cursor,
                        limit as usize,
                        &no_cancel,
                    )?)
                })?
            }
        };
        Ok(page.into())
    }

    #[uniffi::method(default(radio_id = None, cursor = None, cancel = None))]
    pub fn search_global_messages_page(
        &self,
        radio_id: Option<RadioId>,
        query: FfiMessageSearchFilter,
        cursor: Option<FfiMessageSearchCursor>,
        limit: u32,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<FfiGlobalMessageSearchPage, FfiError> {
        let store_filter = query.into_store_filter();
        let store_cursor = cursor.map(Into::into);
        let rid = radio_id.map(|r| r.0);
        let page = match cancel {
            Some(ref tok) => self.with_registered_cancel_token(tok, |s, flag| {
                Ok(s.search_global_messages_page(
                    rid,
                    &store_filter,
                    store_cursor,
                    limit as usize,
                    flag.as_ref(),
                )?)
            })?,
            None => {
                let no_cancel = std::sync::atomic::AtomicBool::new(false);
                self.with_store(|s| {
                    Ok(s.search_global_messages_page(
                        rid,
                        &store_filter,
                        store_cursor,
                        limit as usize,
                        &no_cancel,
                    )?)
                })?
            }
        };
        Ok(page.into())
    }

    #[uniffi::method(default(cursor = None, offset = 0, cancel = None))]
    pub fn fetch_message_window_page(
        &self,
        target: FfiConversationKey,
        direction: FfiMessagePageDirection,
        cursor: Option<FfiMessagePageCursorV2>,
        offset: u32,
        limit: u32,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<FfiMessageWindowPageV2, FfiError> {
        let newer = matches!(direction, FfiMessagePageDirection::After);
        let store_cursor = cursor.map(Into::into);
        let run = |s: &SqliteStore, flag: Option<&std::sync::atomic::AtomicBool>| match target {
            FfiConversationKey::Direct {
                radio_id,
                contact_id,
            } => Ok(s.fetch_dm_message_window_page(
                radio_id.0,
                contact_id,
                store_cursor,
                newer,
                offset as usize,
                limit as usize,
                flag,
            )?),
            FfiConversationKey::Channel {
                radio_id,
                channel_id,
            } => Ok(s.fetch_channel_message_window_page(
                radio_id.0,
                channel_id.0,
                store_cursor,
                newer,
                offset as usize,
                limit as usize,
                flag,
            )?),
            FfiConversationKey::Room { .. } => Err(FfiError::InvalidArgument {
                detail: "use fetch_room_message_window_page for room conversations".into(),
            }),
        };
        let page = match cancel {
            Some(ref tok) => {
                self.with_registered_cancel_token(tok, |s, flag| run(s, Some(flag.as_ref())))?
            }
            None => self.with_store(|s| run(s, None))?,
        };
        Ok(page.into())
    }

    #[allow(clippy::too_many_arguments)]
    #[uniffi::method(default(cursor = None, offset = 0, cancel = None))]
    pub fn fetch_room_message_window_page(
        &self,
        radio_id: RadioId,
        room_membership_id: UuidBytes,
        direction: FfiMessagePageDirection,
        cursor: Option<FfiRoomMessageCursorV2>,
        offset: u32,
        limit: u32,
        cancel: Option<Arc<FfiCancelToken>>,
    ) -> Result<FfiRoomMessageWindowPageV2, FfiError> {
        let newer = matches!(direction, FfiMessagePageDirection::After);
        let store_cursor = cursor.map(Into::into);
        let page = match cancel {
            Some(ref tok) => self.with_registered_cancel_token(tok, |s, flag| {
                Ok(s.fetch_room_message_window_page(
                    radio_id.0,
                    room_membership_id,
                    store_cursor,
                    newer,
                    offset as usize,
                    limit as usize,
                    Some(flag.as_ref()),
                )?)
            })?,
            None => self.with_store(|s| {
                Ok(s.fetch_room_message_window_page(
                    radio_id.0,
                    room_membership_id,
                    store_cursor,
                    newer,
                    offset as usize,
                    limit as usize,
                    None,
                )?)
            })?,
        };
        Ok(page.into())
    }
}
