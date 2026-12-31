//! Atomic single-transaction conversation list snapshot queries.

use crate::backup::dto::{ChannelDto, ContactDto, MessageDto, RoomMembershipDto, RoomMessageDto};
use crate::codec::uuid_v4::UuidBytes;
use crate::db::SqliteStore;
use crate::error::StorageError;
use crate::store::UnreadCounts;
use crate::store::channels::{fetch_channels_conn, fetch_radio_channel_slots_conn};
use crate::store::contacts::fetch_conversations_conn;
use crate::store::devices::get_total_unread_counts_conn;
use crate::store::messages::{
    FailedSendConversationKeys, fetch_failed_send_conversation_keys_conn,
    fetch_last_single_messages_conn,
};
use crate::store::rooms::fetch_room_memberships_conn;
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};

#[derive(Debug, Clone, PartialEq)]
pub struct ConversationListSnapshot {
    pub radio_id: UuidBytes,
    pub contacts: Vec<ContactDto>,
    pub channels: Vec<ChannelDto>,
    pub channel_slots: BTreeMap<UuidBytes, Vec<u8>>,
    pub rooms: Vec<RoomMembershipDto>,
    pub dm_last_messages: BTreeMap<UuidBytes, MessageDto>,
    pub channel_last_messages: BTreeMap<UuidBytes, MessageDto>,
    pub room_last_messages: BTreeMap<UuidBytes, RoomMessageDto>,
    pub failed_send_keys: FailedSendConversationKeys,
    pub total_unread_counts: UnreadCounts,
}

fn check_cancel(cancel: Option<&AtomicBool>) -> Result<(), StorageError> {
    if cancel.is_some_and(|c| c.load(Ordering::Acquire)) {
        Err(StorageError::Cancelled)
    } else {
        Ok(())
    }
}

impl SqliteStore {
    /// Atomically loads the full conversation list snapshot for `radio_id` inside a single SQLite read transaction.
    pub fn fetch_conversation_list_snapshot(
        &self,
        radio_id: UuidBytes,
        cancel: Option<&AtomicBool>,
    ) -> Result<ConversationListSnapshot, StorageError> {
        check_cancel(cancel)?;
        self.with_read_tx(|tx| {
            check_cancel(cancel)?;
            let contacts = fetch_conversations_conn(tx, radio_id)?;
            check_cancel(cancel)?;
            let channels = fetch_channels_conn(tx, radio_id)?;
            let slot_bindings = fetch_radio_channel_slots_conn(tx, radio_id)?;
            let mut channel_slots: BTreeMap<UuidBytes, Vec<u8>> = BTreeMap::new();
            for binding in slot_bindings {
                channel_slots
                    .entry(binding.channel_id)
                    .or_default()
                    .push(binding.slot_index);
            }
            check_cancel(cancel)?;
            let rooms = fetch_room_memberships_conn(tx, radio_id)?;
            check_cancel(cancel)?;

            let contact_ids: Vec<UuidBytes> = contacts.iter().map(|c| c.id).collect();
            let channel_ids: Vec<UuidBytes> = channels.iter().map(|c| c.id).collect();
            let room_ids: Vec<UuidBytes> = rooms.iter().map(|r| r.id).collect();

            let (dm_last_messages, channel_last_messages) =
                fetch_last_single_messages_conn(tx, radio_id, &contact_ids, &channel_ids)?;
            check_cancel(cancel)?;
            let room_last_messages =
                SqliteStore::fetch_last_room_messages_conn_helper(tx, &room_ids)?;
            check_cancel(cancel)?;
            let failed_send_keys = fetch_failed_send_conversation_keys_conn(tx, radio_id)?;
            let total_unread_counts = get_total_unread_counts_conn(tx, radio_id)?;

            Ok(ConversationListSnapshot {
                radio_id,
                contacts,
                channels,
                channel_slots,
                rooms,
                dm_last_messages,
                channel_last_messages,
                room_last_messages,
                failed_send_keys,
                total_unread_counts,
            })
        })
    }
}
