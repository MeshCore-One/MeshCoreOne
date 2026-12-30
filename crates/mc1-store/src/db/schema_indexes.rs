pub const OPERATIONAL_INDEXES_DDL: &str = r#"
CREATE INDEX IF NOT EXISTS idx_contacts_radio_id ON contacts(radio_id);
CREATE INDEX IF NOT EXISTS idx_contacts_public_key ON contacts(public_key);
CREATE INDEX IF NOT EXISTS idx_contacts_radio_last_msg
    ON contacts(radio_id, last_message_date_ms) WHERE last_message_date_ms IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_channels_radio_id ON channels(radio_id);

CREATE INDEX IF NOT EXISTS idx_messages_channel_sort ON messages(channel_id, sort_date_ms, timestamp, created_at_ms, id);
CREATE INDEX IF NOT EXISTS idx_messages_radio_sort ON messages(radio_id, sort_date_ms, timestamp, created_at_ms, id);
CREATE INDEX IF NOT EXISTS idx_messages_ch_radio_ts ON messages(channel_id, radio_id, timestamp);
CREATE INDEX IF NOT EXISTS idx_messages_ch_radio_sender_ts ON messages(channel_id, radio_id, sender_timestamp);
CREATE INDEX IF NOT EXISTS idx_messages_contact_sort ON messages(contact_id, sort_date_ms, timestamp, created_at_ms, id);
CREATE INDEX IF NOT EXISTS idx_messages_contact_mention
    ON messages(contact_id, timestamp) WHERE contains_self_mention = 1 AND mention_seen = 0;
CREATE INDEX IF NOT EXISTS idx_messages_channel_mention
    ON messages(channel_id, timestamp) WHERE contains_self_mention = 1 AND mention_seen = 0;
CREATE INDEX IF NOT EXISTS idx_messages_radio_sender_sts
    ON messages(radio_id, sender_key_prefix, sender_timestamp) WHERE sender_key_prefix IS NOT NULL AND sender_timestamp IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_messages_radio_sender_ts
    ON messages(radio_id, sender_key_prefix, timestamp) WHERE sender_key_prefix IS NOT NULL AND sender_timestamp IS NULL;
CREATE INDEX IF NOT EXISTS idx_messages_contact_admitted_seq
    ON messages(contact_id, admitted_seq) WHERE contact_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_messages_channel_admitted_seq
    ON messages(channel_id, admitted_seq) WHERE channel_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_messages_radio_status
    ON messages(radio_id, status) WHERE status = 'failed';
CREATE INDEX IF NOT EXISTS idx_messages_orphan_dms
    ON messages(radio_id, direction_raw_value) WHERE contact_id IS NULL AND channel_id IS NULL;
CREATE INDEX IF NOT EXISTS idx_messages_active_outgoing_dm
    ON messages(radio_id, created_at_ms DESC)
    WHERE channel_id IS NULL AND contact_id IS NOT NULL AND direction_raw_value = 1 AND status IN ('pending', 'sent');
CREATE INDEX IF NOT EXISTS idx_messages_media_sha256
    ON messages(media_sha256) WHERE media_sha256 IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_message_repeats_msg_recv ON message_repeats(message_id, received_at_ms);
CREATE INDEX IF NOT EXISTS idx_message_repeats_msg_path ON message_repeats(message_id, path_nodes);
CREATE UNIQUE INDEX IF NOT EXISTS idx_message_repeats_rx_log
    ON message_repeats(rx_log_entry_id) WHERE rx_log_entry_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_reactions_msg_recv ON reactions(message_id, received_at_ms);
CREATE INDEX IF NOT EXISTS idx_reactions_contact_id ON reactions(contact_id);
CREATE INDEX IF NOT EXISTS idx_reactions_radio_contact_msg ON reactions(radio_id, contact_id, message_id);
CREATE INDEX IF NOT EXISTS idx_reactions_radio_outgoing_active
    ON reactions(radio_id, status_raw_value, message_id)
    WHERE status_raw_value = 1 OR status_raw_value = 4;
CREATE INDEX IF NOT EXISTS idx_reactions_failed_unseen
    ON reactions(contact_id, radio_id, message_id)
    WHERE status_raw_value = 4 AND failure_seen = 0;

CREATE INDEX IF NOT EXISTS idx_room_memberships_radio_id ON room_memberships(radio_id);
CREATE INDEX IF NOT EXISTS idx_remote_admin_targets_radio_id ON remote_admin_targets(radio_id);

CREATE INDEX IF NOT EXISTS idx_room_messages_membership_page
    ON room_messages(room_membership_id, timestamp DESC, created_at_ms DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_room_messages_membership_admitted_seq
    ON room_messages(room_membership_id, admitted_seq);
CREATE INDEX IF NOT EXISTS idx_room_messages_failed_unseen
    ON room_messages(room_membership_id)
    WHERE status = 'failed' AND author_kind = 'self_local' AND failure_seen = 0;

CREATE INDEX IF NOT EXISTS idx_saved_trace_paths_key ON saved_trace_paths(radio_id, path_bytes, hash_width);
CREATE INDEX IF NOT EXISTS idx_saved_trace_paths_radio_created
    ON saved_trace_paths(radio_id, created_at_ms);
CREATE INDEX IF NOT EXISTS idx_trace_path_runs_saved_path_date
    ON trace_path_runs(saved_path_id, run_at_ms DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_local_recently_blocked_arrived_id
    ON local_recently_blocked_messages(arrived_at_ms DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_local_node_status_pk_kind_ts
    ON local_node_status_snapshots(node_public_key, sample_kind, timestamp_ms);
CREATE INDEX IF NOT EXISTS idx_local_node_status_pk_ts
    ON local_node_status_snapshots(node_public_key, timestamp_ms);
CREATE INDEX IF NOT EXISTS idx_local_node_status_timestamp
    ON local_node_status_snapshots(timestamp_ms);
CREATE INDEX IF NOT EXISTS idx_local_node_status_latest_battery
    ON local_node_status_snapshots(node_public_key, timestamp_ms DESC, battery_millivolts)
    WHERE self_radio_id IS NULL AND battery_millivolts IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_local_discovered_nodes_radio_heard
    ON local_discovered_nodes(radio_id, last_heard_ms);
CREATE INDEX IF NOT EXISTS idx_local_link_preview_data_fetched_at
    ON local_link_preview_data(fetched_at_ms DESC);
CREATE INDEX IF NOT EXISTS idx_local_pending_sends_radio_seq
    ON local_pending_sends(radio_id, sequence);
CREATE INDEX IF NOT EXISTS idx_local_pending_sends_msg_id
    ON local_pending_sends(message_id);
CREATE INDEX IF NOT EXISTS idx_local_pending_sends_reaction_id
    ON local_pending_sends(reaction_id);
CREATE INDEX IF NOT EXISTS idx_local_pending_sends_room_msg_id
    ON local_pending_sends(room_message_id);
CREATE INDEX IF NOT EXISTS idx_local_pending_sends_channel_id
    ON local_pending_sends(channel_id);
CREATE INDEX IF NOT EXISTS idx_local_pending_sends_contact_id
    ON local_pending_sends(contact_id);
CREATE INDEX IF NOT EXISTS idx_local_pending_reactions_channel_id
    ON local_pending_reactions(channel_id);
CREATE INDEX IF NOT EXISTS idx_local_pending_reactions_contact_id
    ON local_pending_reactions(contact_id);
CREATE INDEX IF NOT EXISTS idx_local_watchlist_failures_contact_id
    ON local_watchlist_failures(contact_id);
"#;

macro_rules! messages_fts_triggers_sql {
    () => {
        r#"
CREATE TRIGGER IF NOT EXISTS trg_messages_fts_ai AFTER INSERT ON messages BEGIN
    INSERT INTO messages_fts(rowid, searchable_text, sender_node_name)
    VALUES (NEW.rowid, NEW.searchable_text, NEW.sender_node_name);
END;
CREATE TRIGGER IF NOT EXISTS trg_messages_fts_ad AFTER DELETE ON messages BEGIN
    INSERT INTO messages_fts(messages_fts, rowid, searchable_text, sender_node_name)
    VALUES ('delete', OLD.rowid, OLD.searchable_text, OLD.sender_node_name);
END;
CREATE TRIGGER IF NOT EXISTS trg_messages_fts_au AFTER UPDATE OF text, searchable_text_override, sender_node_name ON messages BEGIN
    INSERT INTO messages_fts(messages_fts, rowid, searchable_text, sender_node_name)
    VALUES ('delete', OLD.rowid, OLD.searchable_text, OLD.sender_node_name);
    INSERT INTO messages_fts(rowid, searchable_text, sender_node_name)
    VALUES (NEW.rowid, NEW.searchable_text, NEW.sender_node_name);
END;
"#
    };
}

macro_rules! room_messages_fts_triggers_sql {
    () => {
        r#"
CREATE TRIGGER IF NOT EXISTS trg_room_messages_fts_ai AFTER INSERT ON room_messages BEGIN
    INSERT INTO room_messages_fts(rowid, searchable_text, author_name, author_hex)
    VALUES (NEW.rowid, NEW.searchable_text, NEW.author_name, NEW.author_hex);
END;
CREATE TRIGGER IF NOT EXISTS trg_room_messages_fts_ad AFTER DELETE ON room_messages BEGIN
    INSERT INTO room_messages_fts(room_messages_fts, rowid, searchable_text, author_name, author_hex)
    VALUES ('delete', OLD.rowid, OLD.searchable_text, OLD.author_name, OLD.author_hex);
END;
CREATE TRIGGER IF NOT EXISTS trg_room_messages_fts_au AFTER UPDATE OF text, searchable_text_override, author_kind, author_name, author_key_prefix ON room_messages BEGIN
    INSERT INTO room_messages_fts(room_messages_fts, rowid, searchable_text, author_name, author_hex)
    VALUES ('delete', OLD.rowid, OLD.searchable_text, OLD.author_name, OLD.author_hex);
    INSERT INTO room_messages_fts(rowid, searchable_text, author_name, author_hex)
    VALUES (NEW.rowid, NEW.searchable_text, NEW.author_name, NEW.author_hex);
END;
"#
    };
}

pub(crate) const MESSAGES_FTS_TRIGGERS_DDL: &str = messages_fts_triggers_sql!();
pub(crate) const ROOM_MESSAGES_FTS_TRIGGERS_DDL: &str = room_messages_fts_triggers_sql!();

pub const FTS_INDEXES_DDL: &str = concat!(
    r#"
CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(
    searchable_text,
    sender_node_name,
    content='messages',
    content_rowid='rowid',
    tokenize='trigram'
);
"#,
    messages_fts_triggers_sql!(),
    r#"
CREATE VIRTUAL TABLE IF NOT EXISTS room_messages_fts USING fts5(
    searchable_text,
    author_name,
    author_hex,
    content='room_messages',
    content_rowid='rowid',
    tokenize='trigram'
);
"#,
    room_messages_fts_triggers_sql!()
);
