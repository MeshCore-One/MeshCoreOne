pub const OPERATIONAL_INDEXES_DDL: &str = r#"
CREATE INDEX IF NOT EXISTS idx_contacts_radio_id ON contacts(radio_id);
CREATE INDEX IF NOT EXISTS idx_contacts_public_key ON contacts(public_key);
CREATE INDEX IF NOT EXISTS idx_contacts_radio_last_msg
    ON contacts(radio_id, last_message_date) WHERE last_message_date IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_channels_radio_id ON channels(radio_id);

CREATE INDEX IF NOT EXISTS idx_messages_radio_ch_sort ON messages(radio_id, channel_index, sort_date, timestamp, created_at, id);
CREATE INDEX IF NOT EXISTS idx_messages_radio_sort ON messages(radio_id, sort_date);
CREATE INDEX IF NOT EXISTS idx_messages_radio_ch_ts ON messages(radio_id, channel_index, timestamp);
CREATE INDEX IF NOT EXISTS idx_messages_radio_ch_sender_ts ON messages(radio_id, channel_index, sender_timestamp);
CREATE INDEX IF NOT EXISTS idx_messages_contact_sort ON messages(contact_id, sort_date, timestamp, created_at, id);
CREATE INDEX IF NOT EXISTS idx_messages_contact_mention
    ON messages(contact_id) WHERE contains_self_mention = 1 AND mention_seen = 0;
CREATE INDEX IF NOT EXISTS idx_messages_radio_ch_mention
    ON messages(radio_id, channel_index, timestamp) WHERE contains_self_mention = 1 AND mention_seen = 0;
CREATE INDEX IF NOT EXISTS idx_messages_radio_sender_sts
    ON messages(radio_id, sender_key_prefix, sender_timestamp) WHERE sender_key_prefix IS NOT NULL AND sender_timestamp IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_messages_radio_sender_ts
    ON messages(radio_id, sender_key_prefix, timestamp) WHERE sender_key_prefix IS NOT NULL AND sender_timestamp IS NULL;
CREATE INDEX IF NOT EXISTS idx_messages_reaction_target
    ON messages(reaction_target_message_id) WHERE reaction_target_message_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_messages_dedup_key
    ON messages(deduplication_key) WHERE deduplication_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_messages_radio_status
    ON messages(radio_id, status_raw_value) WHERE status_raw_value = 4;

CREATE INDEX IF NOT EXISTS idx_message_repeats_msg_recv ON message_repeats(message_id, received_at);
CREATE INDEX IF NOT EXISTS idx_message_repeats_msg_path ON message_repeats(message_id, path_nodes);
CREATE UNIQUE INDEX IF NOT EXISTS idx_message_repeats_rx_log
    ON message_repeats(rx_log_entry_id) WHERE rx_log_entry_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_reactions_msg_recv ON reactions(message_id, received_at);
CREATE INDEX IF NOT EXISTS idx_reactions_radio_contact_msg ON reactions(radio_id, contact_id, message_id);

CREATE INDEX IF NOT EXISTS idx_remote_sessions_radio_id ON remote_node_sessions(radio_id);

CREATE INDEX IF NOT EXISTS idx_room_messages_session_page
    ON room_messages(session_id, timestamp DESC, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_room_messages_session_dedup
    ON room_messages(session_id, deduplication_key);

CREATE INDEX IF NOT EXISTS idx_saved_trace_paths_key ON saved_trace_paths(radio_id, path_bytes, hash_size);
CREATE INDEX IF NOT EXISTS idx_saved_trace_paths_radio_created
    ON saved_trace_paths(radio_id, created_date);
CREATE INDEX IF NOT EXISTS idx_trace_path_runs_saved_path_date
    ON trace_path_runs(saved_path_id, date DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_recently_blocked_arrived_id
    ON recently_blocked_messages(arrived_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_node_status_timestamp
    ON node_status_snapshots(timestamp);
CREATE INDEX IF NOT EXISTS idx_discovered_nodes_radio_heard
    ON discovered_nodes(radio_id, last_heard);
CREATE INDEX IF NOT EXISTS idx_link_preview_data_fetched_at
    ON link_preview_data(fetched_at DESC);
CREATE INDEX IF NOT EXISTS idx_pending_sends_radio_seq
    ON pending_sends(radio_id, sequence);
CREATE INDEX IF NOT EXISTS idx_pending_sends_msg_id
    ON pending_sends(message_id);
"#;

pub const FTS_INDEXES_DDL: &str = r#"
CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(
    text,
    sender_node_name,
    content='messages',
    content_rowid='rowid',
    tokenize='trigram'
);
CREATE TRIGGER IF NOT EXISTS trg_messages_fts_ai AFTER INSERT ON messages BEGIN
    INSERT INTO messages_fts(rowid, text, sender_node_name)
    VALUES (NEW.rowid, NEW.text, NEW.sender_node_name);
END;
CREATE TRIGGER IF NOT EXISTS trg_messages_fts_ad AFTER DELETE ON messages BEGIN
    INSERT INTO messages_fts(messages_fts, rowid, text, sender_node_name)
    VALUES ('delete', OLD.rowid, OLD.text, OLD.sender_node_name);
END;
CREATE TRIGGER IF NOT EXISTS trg_messages_fts_au AFTER UPDATE OF text, sender_node_name ON messages BEGIN
    INSERT INTO messages_fts(messages_fts, rowid, text, sender_node_name)
    VALUES ('delete', OLD.rowid, OLD.text, OLD.sender_node_name);
    INSERT INTO messages_fts(rowid, text, sender_node_name)
    VALUES (NEW.rowid, NEW.text, NEW.sender_node_name);
END;

CREATE VIRTUAL TABLE IF NOT EXISTS room_messages_fts USING fts5(
    text,
    author_name,
    author_hex,
    content='room_messages',
    content_rowid='rowid',
    tokenize='trigram'
);
CREATE TRIGGER IF NOT EXISTS trg_room_messages_fts_ai AFTER INSERT ON room_messages BEGIN
    INSERT INTO room_messages_fts(rowid, text, author_name, author_hex)
    VALUES (NEW.rowid, NEW.text, NEW.author_name, NEW.author_hex);
END;
CREATE TRIGGER IF NOT EXISTS trg_room_messages_fts_ad AFTER DELETE ON room_messages BEGIN
    INSERT INTO room_messages_fts(room_messages_fts, rowid, text, author_name, author_hex)
    VALUES ('delete', OLD.rowid, OLD.text, OLD.author_name, OLD.author_hex);
END;
CREATE TRIGGER IF NOT EXISTS trg_room_messages_fts_au AFTER UPDATE OF text, author_name, author_key_prefix ON room_messages BEGIN
    INSERT INTO room_messages_fts(room_messages_fts, rowid, text, author_name, author_hex)
    VALUES ('delete', OLD.rowid, OLD.text, OLD.author_name, OLD.author_hex);
    INSERT INTO room_messages_fts(rowid, text, author_name, author_hex)
    VALUES (NEW.rowid, NEW.text, NEW.author_name, NEW.author_hex);
END;
"#;
