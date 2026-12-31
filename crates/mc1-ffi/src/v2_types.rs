//! Wave 5 2.0 FFI domain records with integer `_ms` timestamps, atomic snapshots,
//! batch mutation results, and structured cursor-paged search/window types.

use crate::custom_types::UuidBytes;
use crate::queries::{
    FfiConversationKey, FfiFailedSendConversationKeys, FfiGlobalSearchScope, FfiMessageContent,
    FfiReactionSummary,
};
use mc1_codecs::media::{
    decode_channel_app_data_envelope, mco_image_app_payload_from_text, parse_channel_mesh_seq,
};
use mc1_codecs::meshseq::FORMAT_BYTE as MESH_SEQ_FORMAT_BYTE;
use mc1_codecs::reactions::parse_reaction_summary;
use mc1_codecs::{ChannelId, ContactId, RadioId};
use mc1_store::backup::dto as dto2;
use mc1_store::store::message_search::{
    ConversationSearchHitV2 as StoreConvSearchHitV2, ConversationSearchPage,
    GlobalMessageSearchHitV2 as StoreGlobalSearchHitV2, GlobalMessageSearchPage,
    MessageSearchCursor as StoreSearchCursor, MessageSearchFilter as StoreSearchFilter,
    SearchConversationKind, SearchConversationTarget,
};
use mc1_store::store::message_window::{MessagePageCursor as StoreMsgCursor, MessageWindowPage};
use mc1_store::store::rooms::{RoomMessagePageCursor as StoreRoomCursor, RoomMessageWindowPage};
use mc1_store::store::{ConversationListSnapshot as StoreSnapshot, UnreadCounts};
use mc1_store::{ChannelKind, ContactNodeType, FloodScope};
use std::collections::BTreeSet;

fn message_content_from_store_dto(msg: &dto2::MessageDto) -> FfiMessageContent {
    match msg.payload_kind {
        dto2::MessagePayloadKind::McoImage => {
            if let Some(bytes) = msg
                .media_blob
                .as_deref()
                .and_then(decode_channel_app_data_envelope)
                .map(|(_, app_payload)| app_payload.to_vec())
                .or_else(|| mco_image_app_payload_from_text(&msg.text))
            {
                return FfiMessageContent::McoImageBytes(bytes);
            }
        }
        dto2::MessagePayloadKind::MeshSeq => {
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
                return FfiMessageContent::MeshSeqBytes(bytes);
            }
        }
        dto2::MessagePayloadKind::Text => {}
    }
    FfiMessageContent::Text {
        text: msg.text.clone(),
        has_inline_media: msg.has_inline_media,
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiContactRecordV2 {
    pub id: ContactId,
    pub radio_id: RadioId,
    pub public_key: Vec<u8>,
    pub name: String,
    pub nickname: Option<String>,
    pub node_type: ContactNodeType,
    pub flags: u8,
    pub out_path_length: u8,
    pub out_path: Vec<u8>,
    pub latitude: f64,
    pub longitude: f64,
    pub last_advert_timestamp: u32,
    pub last_heard_timestamp: Option<u32>,
    pub rf_last_modified_secs: u32,
    pub user_updated_at_ms: i64,
    pub last_message_date_ms: Option<i64>,
    pub last_read_sort_date_ms: Option<i64>,
    pub last_read_message_id: Option<UuidBytes>,
    pub unread_count: i64,
    pub unread_mention_count: i64,
    pub has_unread_reminder: bool,
    pub is_favorite: bool,
    pub is_pinned: bool,
    pub is_muted: bool,
    pub is_blocked: bool,
    pub is_my_node: bool,
    pub is_virtual_local_cli: bool,
    pub my_node_firmware_version: Option<String>,
    pub ocv_preset: Option<String>,
    pub custom_ocv_array_string: Option<String>,
    pub has_avatar: bool,
    pub avatar_sha256: Option<Vec<u8>>,
    pub avatar_updated_at_ms: Option<i64>,
}

impl From<dto2::ContactDto> for FfiContactRecordV2 {
    fn from(c: dto2::ContactDto) -> Self {
        Self {
            id: ContactId(c.id),
            radio_id: RadioId(c.radio_id),
            public_key: c.public_key,
            name: c.name,
            nickname: c.nickname,
            node_type: c.node_type,
            flags: c.flags,
            out_path_length: c.out_path_length,
            out_path: c.out_path,
            latitude: c.latitude,
            longitude: c.longitude,
            last_advert_timestamp: c.last_advert_timestamp,
            last_heard_timestamp: c.last_heard_timestamp,
            rf_last_modified_secs: c.rf_last_modified_secs,
            user_updated_at_ms: c.user_updated_at_ms,
            last_message_date_ms: c.last_message_date_ms,
            last_read_sort_date_ms: c.last_read_sort_date_ms,
            last_read_message_id: c.last_read_message_id,
            unread_count: c.unread_count,
            unread_mention_count: c.unread_mention_count,
            has_unread_reminder: c.has_unread_reminder,
            is_favorite: c.is_favorite,
            is_pinned: c.is_pinned,
            is_muted: c.is_muted,
            is_blocked: c.is_blocked,
            is_my_node: c.is_my_node,
            is_virtual_local_cli: c.is_virtual_local_cli,
            my_node_firmware_version: c.my_node_firmware_version,
            ocv_preset: c.ocv_preset,
            custom_ocv_array_string: c.custom_ocv_array_string,
            has_avatar: c.has_avatar,
            avatar_sha256: c.avatar_sha256.map(|h| h.to_vec()),
            avatar_updated_at_ms: c.avatar_updated_at_ms,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiChannelRecordV2 {
    pub id: ChannelId,
    pub radio_id: RadioId,
    pub name: String,
    pub secret: Vec<u8>,
    pub kind: ChannelKind,
    pub flood_scope: FloodScope,
    pub slot_index: Option<u8>,
    pub slot_indices: Vec<u8>,
    pub is_pinned: bool,
    pub notification_level: u8,
    pub unread_count: i64,
    pub unread_mention_count: i64,
    pub has_unread_reminder: bool,
    pub last_message_date_ms: Option<i64>,
    pub last_read_sort_date_ms: Option<i64>,
    pub last_read_message_id: Option<UuidBytes>,
    pub user_updated_at_ms: i64,
}

impl FfiChannelRecordV2 {
    pub fn from_store(ch: dto2::ChannelDto, slot_indices: Vec<u8>) -> Self {
        let slot_index = ch.slot_index.or_else(|| slot_indices.first().copied());
        Self {
            id: ChannelId(ch.id),
            radio_id: RadioId(ch.radio_id),
            name: ch.name,
            secret: ch.secret,
            kind: ch.kind,
            flood_scope: ch.flood_scope,
            slot_index,
            slot_indices,
            is_pinned: ch.is_pinned,
            notification_level: ch.notification_level,
            unread_count: ch.unread_count,
            unread_mention_count: ch.unread_mention_count,
            has_unread_reminder: ch.has_unread_reminder,
            last_message_date_ms: ch.last_message_date_ms,
            last_read_sort_date_ms: ch.last_read_sort_date_ms,
            last_read_message_id: ch.last_read_message_id,
            user_updated_at_ms: ch.user_updated_at_ms,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiRoomMembershipRecordV2 {
    pub id: UuidBytes,
    pub radio_id: RadioId,
    pub public_key: Vec<u8>,
    pub name: String,
    pub latitude: f64,
    pub longitude: f64,
    pub permission_level: u8,
    pub notification_level: u8,
    pub is_pinned: bool,
    pub is_connected: bool,
    pub unread_count: i64,
    pub has_unread_reminder: bool,
    pub last_sync_timestamp: u32,
    pub last_connected_ms: Option<i64>,
    pub last_message_date_ms: Option<i64>,
    pub last_read_sort_date_ms: Option<i64>,
    pub last_read_message_id: Option<UuidBytes>,
    pub user_updated_at_ms: i64,
}

impl FfiRoomMembershipRecordV2 {
    pub fn from_store(rm: dto2::RoomMembershipDto, is_connected: bool) -> Self {
        Self {
            id: rm.id,
            radio_id: RadioId(rm.radio_id),
            public_key: rm.public_key,
            name: rm.name,
            latitude: rm.latitude,
            longitude: rm.longitude,
            permission_level: rm.permission_level,
            notification_level: rm.notification_level,
            is_pinned: rm.is_pinned,
            is_connected,
            unread_count: rm.unread_count,
            has_unread_reminder: rm.has_unread_reminder,
            last_sync_timestamp: rm.last_sync_timestamp,
            last_connected_ms: rm.last_connected_ms,
            last_message_date_ms: rm.last_message_date_ms,
            last_read_sort_date_ms: rm.last_read_sort_date_ms,
            last_read_message_id: rm.last_read_message_id,
            user_updated_at_ms: rm.user_updated_at_ms,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiMessageRecordV2 {
    pub id: UuidBytes,
    pub radio_id: RadioId,
    pub contact_id: Option<ContactId>,
    pub channel_id: Option<ChannelId>,
    pub admitted_seq: i64,
    pub direction: i64,
    pub status: dto2::MessageStatus,
    pub text: String,
    pub text_type: u8,
    pub payload_kind: dto2::MessagePayloadKind,
    pub media_sha256: Option<Vec<u8>>,
    pub has_inline_media: bool,
    pub content: FfiMessageContent,
    pub reaction_summary: Vec<FfiReactionSummary>,
    pub reaction_summary_raw: Option<String>,
    pub timestamp: u32,
    pub sender_timestamp: Option<u32>,
    pub timestamp_corrected: bool,
    pub has_wire_send_time: bool,
    pub created_at_ms: i64,
    pub sort_date_ms: i64,
    pub updated_at_ms: i64,
    pub ack_code: Option<u32>,
    pub round_trip_time: Option<u32>,
    pub path_length: u8,
    pub path_nodes: Option<Vec<u8>>,
    pub route_type: Option<u8>,
    pub snr: Option<f64>,
    pub rssi: Option<i64>,
    pub sender_key_prefix: Option<Vec<u8>>,
    pub sender_node_name: Option<String>,
    pub reply_to_id: Option<UuidBytes>,
    pub retry_attempt: i64,
    pub max_retry_attempts: i64,
    pub send_count: i64,
    pub heard_repeats: i64,
    pub contains_self_mention: bool,
    pub mention_seen: bool,
    pub failure_seen: bool,
    pub transport_raw_value: Option<u8>,
    pub region_scope: Option<String>,
    pub region_scope_matches: Vec<String>,
    pub link_preview_url: Option<String>,
    pub link_preview_title: Option<String>,
    pub link_preview_image_data: Option<Vec<u8>>,
    pub link_preview_icon_data: Option<Vec<u8>>,
    pub link_preview_fetched: bool,
}

impl From<dto2::MessageDto> for FfiMessageRecordV2 {
    fn from(m: dto2::MessageDto) -> Self {
        let content = message_content_from_store_dto(&m);
        let reaction_summary = m
            .reaction_summary
            .as_deref()
            .map(parse_reaction_summary)
            .unwrap_or_default()
            .into_iter()
            .map(Into::into)
            .collect();
        Self {
            id: m.id,
            radio_id: RadioId(m.radio_id),
            contact_id: m.contact_id.map(ContactId),
            channel_id: m.channel_id.map(ChannelId),
            admitted_seq: m.admitted_seq,
            direction: m.direction,
            status: m.status,
            text: m.text,
            text_type: m.text_type,
            payload_kind: m.payload_kind,
            media_sha256: m.media_sha256.map(|h| h.to_vec()),
            has_inline_media: m.has_inline_media,
            content,
            reaction_summary,
            reaction_summary_raw: m.reaction_summary,
            timestamp: m.timestamp,
            sender_timestamp: m.sender_timestamp,
            timestamp_corrected: m.timestamp_corrected,
            has_wire_send_time: m.has_wire_send_time,
            created_at_ms: m.created_at_ms,
            sort_date_ms: m.sort_date_ms,
            updated_at_ms: m.updated_at_ms,
            ack_code: m.ack_code,
            round_trip_time: m.round_trip_time,
            path_length: m.path_length,
            path_nodes: m.path_nodes,
            route_type: m.route_type,
            snr: m.snr,
            rssi: m.rssi,
            sender_key_prefix: m.sender_key_prefix,
            sender_node_name: m.sender_node_name,
            reply_to_id: m.reply_to_id,
            retry_attempt: m.retry_attempt,
            max_retry_attempts: m.max_retry_attempts,
            send_count: m.send_count,
            heard_repeats: m.heard_repeats,
            contains_self_mention: m.contains_self_mention,
            mention_seen: m.mention_seen,
            failure_seen: m.failure_seen,
            transport_raw_value: m.transport_raw_value,
            region_scope: m.region_scope,
            region_scope_matches: m.region_scope_matches,
            link_preview_url: m.link_preview_url,
            link_preview_title: m.link_preview_title,
            link_preview_image_data: m.link_preview_image_data,
            link_preview_icon_data: m.link_preview_icon_data,
            link_preview_fetched: m.link_preview_fetched,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiRoomMessageRecordV2 {
    pub id: UuidBytes,
    pub room_membership_id: UuidBytes,
    pub admitted_seq: i64,
    pub author: dto2::RoomPostAuthor,
    pub author_name: Option<String>,
    pub text: String,
    pub has_inline_media: bool,
    pub timestamp: u32,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
    pub status: dto2::RoomMessageStatus,
    pub ack_code: Option<u32>,
    pub round_trip_time: Option<u32>,
    pub retry_attempt: i64,
    pub max_retry_attempts: i64,
    pub failure_seen: bool,
}

impl From<dto2::RoomMessageDto> for FfiRoomMessageRecordV2 {
    fn from(rm: dto2::RoomMessageDto) -> Self {
        Self {
            id: rm.id,
            room_membership_id: rm.room_membership_id,
            admitted_seq: rm.admitted_seq,
            author: rm.author,
            author_name: rm.author_name,
            text: rm.text,
            has_inline_media: rm.has_inline_media,
            timestamp: rm.timestamp,
            created_at_ms: rm.created_at_ms,
            updated_at_ms: rm.updated_at_ms,
            status: rm.status,
            ack_code: rm.ack_code,
            round_trip_time: rm.round_trip_time,
            retry_attempt: rm.retry_attempt,
            max_retry_attempts: rm.max_retry_attempts,
            failure_seen: rm.failure_seen,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiConversationPreviewV2 {
    pub conversation: FfiConversationKey,
    pub message: Option<FfiMessageRecordV2>,
    pub room_message: Option<FfiRoomMessageRecordV2>,
    pub unread_count: i64,
    pub unread_mention_count: i64,
    pub has_unread_reminder: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiConversationListSnapshot {
    pub radio_id: RadioId,
    pub contacts: Vec<FfiContactRecordV2>,
    pub channels: Vec<FfiChannelRecordV2>,
    pub rooms: Vec<FfiRoomMembershipRecordV2>,
    pub previews: Vec<FfiConversationPreviewV2>,
    pub failed_send_keys: FfiFailedSendConversationKeys,
    pub total_unread_counts: UnreadCounts,
}

impl FfiConversationListSnapshot {
    pub fn from_store(mut snap: StoreSnapshot, connected_rooms: &BTreeSet<UuidBytes>) -> Self {
        let radio_id = RadioId(snap.radio_id);
        let mut previews =
            Vec::with_capacity(snap.contacts.len() + snap.channels.len() + snap.rooms.len());

        let contacts: Vec<FfiContactRecordV2> = snap
            .contacts
            .into_iter()
            .map(|c| {
                let msg = snap.dm_last_messages.remove(&c.id).map(Into::into);
                previews.push(FfiConversationPreviewV2 {
                    conversation: FfiConversationKey::Direct {
                        radio_id,
                        contact_id: c.id,
                    },
                    message: msg,
                    room_message: None,
                    unread_count: c.unread_count,
                    unread_mention_count: c.unread_mention_count,
                    has_unread_reminder: c.has_unread_reminder,
                });
                FfiContactRecordV2::from(c)
            })
            .collect();

        let channels: Vec<FfiChannelRecordV2> = snap
            .channels
            .into_iter()
            .map(|ch| {
                let slots = snap.channel_slots.remove(&ch.id).unwrap_or_default();
                let msg = snap.channel_last_messages.remove(&ch.id).map(Into::into);
                previews.push(FfiConversationPreviewV2 {
                    conversation: FfiConversationKey::Channel {
                        radio_id,
                        channel_id: ChannelId(ch.id),
                    },
                    message: msg,
                    room_message: None,
                    unread_count: ch.unread_count,
                    unread_mention_count: ch.unread_mention_count,
                    has_unread_reminder: ch.has_unread_reminder,
                });
                FfiChannelRecordV2::from_store(ch, slots)
            })
            .collect();

        let rooms: Vec<FfiRoomMembershipRecordV2> = snap
            .rooms
            .into_iter()
            .map(|rm| {
                let is_connected = connected_rooms.contains(&rm.id);
                let room_msg = snap.room_last_messages.remove(&rm.id).map(Into::into);
                previews.push(FfiConversationPreviewV2 {
                    conversation: FfiConversationKey::Room {
                        radio_id,
                        room_membership_id: rm.id,
                    },
                    message: None,
                    room_message: room_msg,
                    unread_count: rm.unread_count,
                    unread_mention_count: 0,
                    has_unread_reminder: rm.has_unread_reminder,
                });
                FfiRoomMembershipRecordV2::from_store(rm, is_connected)
            })
            .collect();

        Self {
            radio_id,
            contacts,
            channels,
            rooms,
            previews,
            failed_send_keys: FfiFailedSendConversationKeys::from(snap.failed_send_keys),
            total_unread_counts: snap.total_unread_counts,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiConversationTarget {
    Direct { contact_id: ContactId },
    Channel { channel_id: ChannelId },
    Room { room_membership_id: UuidBytes },
}

impl FfiConversationTarget {
    pub fn into_search_target(self) -> SearchConversationTarget {
        match self {
            Self::Direct { contact_id } => SearchConversationTarget::Direct {
                contact_id: contact_id.0,
            },
            Self::Channel { channel_id } => SearchConversationTarget::Channel {
                channel_id: channel_id.0,
            },
            Self::Room { room_membership_id } => {
                SearchConversationTarget::Room { room_membership_id }
            }
        }
    }

    pub fn into_conversation_key(self, radio_id: RadioId) -> FfiConversationKey {
        match self {
            Self::Direct { contact_id } => FfiConversationKey::Direct {
                radio_id,
                contact_id: contact_id.0,
            },
            Self::Channel { channel_id } => FfiConversationKey::Channel {
                radio_id,
                channel_id,
            },
            Self::Room { room_membership_id } => FfiConversationKey::Room {
                radio_id,
                room_membership_id,
            },
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiRemoveContactsResult {
    pub removed_ids: Vec<ContactId>,
    pub skipped_ids: Vec<ContactId>,
    pub radio_removals_queued: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiMessagePageDirection {
    Before,
    After,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiMessagePageCursorV2 {
    pub sort_date_ms: i64,
    pub timestamp: u32,
    pub created_at_ms: i64,
    pub id: UuidBytes,
}

impl From<StoreMsgCursor> for FfiMessagePageCursorV2 {
    fn from(c: StoreMsgCursor) -> Self {
        Self {
            sort_date_ms: c.sort_date_ms,
            timestamp: c.timestamp,
            created_at_ms: c.created_at_ms,
            id: c.id,
        }
    }
}

impl From<FfiMessagePageCursorV2> for StoreMsgCursor {
    fn from(c: FfiMessagePageCursorV2) -> Self {
        Self {
            sort_date_ms: c.sort_date_ms,
            timestamp: c.timestamp,
            created_at_ms: c.created_at_ms,
            id: c.id,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiMessageWindowPageV2 {
    pub messages: Vec<FfiMessageRecordV2>,
    pub has_more: bool,
    pub oldest_cursor: Option<FfiMessagePageCursorV2>,
    pub newest_cursor: Option<FfiMessagePageCursorV2>,
}

impl From<MessageWindowPage> for FfiMessageWindowPageV2 {
    fn from(p: MessageWindowPage) -> Self {
        Self {
            messages: p.messages.into_iter().map(Into::into).collect(),
            has_more: p.has_more,
            oldest_cursor: p.oldest_cursor.map(Into::into),
            newest_cursor: p.newest_cursor.map(Into::into),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiRoomMessageCursorV2 {
    pub timestamp: u32,
    pub created_at_ms: i64,
    pub id: UuidBytes,
}

impl From<StoreRoomCursor> for FfiRoomMessageCursorV2 {
    fn from(c: StoreRoomCursor) -> Self {
        Self {
            timestamp: c.timestamp,
            created_at_ms: c.created_at_ms,
            id: c.id,
        }
    }
}

impl From<FfiRoomMessageCursorV2> for StoreRoomCursor {
    fn from(c: FfiRoomMessageCursorV2) -> Self {
        Self {
            timestamp: c.timestamp,
            created_at_ms: c.created_at_ms,
            id: c.id,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiRoomMessageWindowPageV2 {
    pub messages: Vec<FfiRoomMessageRecordV2>,
    pub has_more: bool,
    pub oldest_cursor: Option<FfiRoomMessageCursorV2>,
    pub newest_cursor: Option<FfiRoomMessageCursorV2>,
}

impl From<RoomMessageWindowPage> for FfiRoomMessageWindowPageV2 {
    fn from(p: RoomMessageWindowPage) -> Self {
        Self {
            messages: p.messages.into_iter().map(Into::into).collect(),
            has_more: p.has_more,
            oldest_cursor: p.oldest_cursor.map(Into::into),
            newest_cursor: p.newest_cursor.map(Into::into),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiMessageSearchCursor {
    pub sort_date_ms: i64,
    pub admitted_seq: i64,
    pub message_id: UuidBytes,
}

impl From<StoreSearchCursor> for FfiMessageSearchCursor {
    fn from(c: StoreSearchCursor) -> Self {
        Self {
            sort_date_ms: c.sort_date_ms,
            admitted_seq: c.admitted_seq,
            message_id: c.message_id,
        }
    }
}

impl From<FfiMessageSearchCursor> for StoreSearchCursor {
    fn from(c: FfiMessageSearchCursor) -> Self {
        Self {
            sort_date_ms: c.sort_date_ms,
            admitted_seq: c.admitted_seq,
            message_id: c.message_id,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, uniffi::Record)]
pub struct FfiMessageSearchFilter {
    #[uniffi(default = "")]
    pub raw_query: String,
    #[uniffi(default = None)]
    pub locale: Option<String>,
    #[uniffi(default = None)]
    pub sender_filter: Option<String>,
    #[uniffi(default = None)]
    pub outgoing_only: Option<bool>,
    #[uniffi(default = false)]
    pub has_image: bool,
    #[uniffi(default = false)]
    pub has_music: bool,
    #[uniffi(default = false)]
    pub has_media: bool,
    #[uniffi(default = false)]
    pub has_link: bool,
    #[uniffi(default = false)]
    pub has_reaction: bool,
    #[uniffi(default = false)]
    pub has_mecp: bool,
    #[uniffi(default = None)]
    pub min_sort_date_ms: Option<i64>,
    #[uniffi(default = None)]
    pub max_sort_date_ms: Option<i64>,
    #[uniffi(default = None)]
    pub scope: Option<FfiGlobalSearchScope>,
    #[uniffi(default = None)]
    pub contact_id: Option<ContactId>,
    #[uniffi(default = None)]
    pub channel_id: Option<ChannelId>,
    #[uniffi(default = None)]
    pub room_membership_id: Option<UuidBytes>,
}

impl FfiMessageSearchFilter {
    pub fn into_store_filter(self) -> StoreSearchFilter {
        let scope = self.scope.unwrap_or(FfiGlobalSearchScope {
            include_direct: true,
            include_channels: true,
            include_rooms: true,
        });
        StoreSearchFilter {
            raw_query: self.raw_query,
            locale: self.locale,
            sender_filter: self.sender_filter,
            outgoing_only: self.outgoing_only,
            has_image: self.has_image,
            has_music: self.has_music,
            has_media: self.has_media,
            has_link: self.has_link,
            has_reaction: self.has_reaction,
            has_mecp: self.has_mecp,
            min_sort_date_ms: self.min_sort_date_ms,
            max_sort_date_ms: self.max_sort_date_ms,
            include_direct: scope.include_direct,
            include_channels: scope.include_channels,
            include_rooms: scope.include_rooms,
            contact_id: self.contact_id.map(|c| c.0),
            channel_id: self.channel_id.map(|c| c.0),
            room_membership_id: self.room_membership_id,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiConversationSearchHitV2 {
    pub id: UuidBytes,
    pub admitted_seq: i64,
    pub sort_date_ms: i64,
    pub timestamp: u32,
    pub text: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
}

impl From<StoreConvSearchHitV2> for FfiConversationSearchHitV2 {
    fn from(h: StoreConvSearchHitV2) -> Self {
        Self {
            id: h.id,
            admitted_seq: h.admitted_seq,
            sort_date_ms: h.sort_date_ms,
            timestamp: h.timestamp,
            text: h.text,
            sender_name: h.sender_name,
            author_key_prefix: h.author_key_prefix,
            is_outgoing: h.is_outgoing,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiMessageSearchPage {
    pub hits: Vec<FfiConversationSearchHitV2>,
    pub next_cursor: Option<FfiMessageSearchCursor>,
    pub has_more: bool,
}

impl From<ConversationSearchPage> for FfiMessageSearchPage {
    fn from(p: ConversationSearchPage) -> Self {
        Self {
            hits: p.hits.into_iter().map(Into::into).collect(),
            next_cursor: p.next_cursor.map(Into::into),
            has_more: p.has_more,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiGlobalMessageSearchHitV2 {
    pub radio_id: RadioId,
    pub id: UuidBytes,
    pub admitted_seq: i64,
    pub conversation_id: UuidBytes,
    pub conversation_kind: SearchConversationKind,
    pub conversation_title: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
    pub text: String,
    pub sort_date_ms: i64,
    pub timestamp: u32,
}

impl From<StoreGlobalSearchHitV2> for FfiGlobalMessageSearchHitV2 {
    fn from(h: StoreGlobalSearchHitV2) -> Self {
        Self {
            radio_id: RadioId(h.radio_id),
            id: h.id,
            admitted_seq: h.admitted_seq,
            conversation_id: h.conversation_id,
            conversation_kind: h.conversation_kind,
            conversation_title: h.conversation_title,
            sender_name: h.sender_name,
            author_key_prefix: h.author_key_prefix,
            is_outgoing: h.is_outgoing,
            text: h.text,
            sort_date_ms: h.sort_date_ms,
            timestamp: h.timestamp,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiGlobalMessageSearchPage {
    pub hits: Vec<FfiGlobalMessageSearchHitV2>,
    pub next_cursor: Option<FfiMessageSearchCursor>,
    pub has_more: bool,
}

impl From<GlobalMessageSearchPage> for FfiGlobalMessageSearchPage {
    fn from(p: GlobalMessageSearchPage) -> Self {
        Self {
            hits: p.hits.into_iter().map(Into::into).collect(),
            next_cursor: p.next_cursor.map(Into::into),
            has_more: p.has_more,
        }
    }
}
