macro_rules! blocked_channel_senders_cols_ddl {
    () => {
        "    id BLOB PRIMARY KEY NOT NULL,\n    name TEXT NOT NULL,\n    radio_id BLOB NOT NULL,\n    date_blocked REAL NOT NULL"
    };
}
pub(crate) use blocked_channel_senders_cols_ddl;

macro_rules! node_status_snapshots_cols_ddl {
    () => {
        "    id BLOB PRIMARY KEY NOT NULL,\n    timestamp REAL NOT NULL,\n    node_public_key BLOB NOT NULL,\n    self_radio_id BLOB,\n    sample_kind TEXT NOT NULL DEFAULT 'status' CHECK (sample_kind IN ('status', 'telemetry', 'neighbors', 'location_fix')),\n    battery_millivolts INTEGER,\n    last_snr REAL,\n    last_rssi INTEGER,\n    noise_floor INTEGER,\n    uptime_seconds INTEGER,\n    rx_airtime_seconds INTEGER,\n    packets_sent INTEGER,\n    packets_received INTEGER,\n    receive_errors INTEGER,\n    sent_direct INTEGER,\n    sent_flood INTEGER,\n    received_direct INTEGER,\n    received_flood INTEGER,\n    direct_duplicates INTEGER,\n    flood_duplicates INTEGER,\n    posted_count INTEGER,\n    post_push_count INTEGER,\n    neighbor_snapshots_json TEXT,\n    telemetry_entries_json TEXT,\n    latitude REAL,\n    longitude REAL,\n    altitude REAL"
    };
}
pub(crate) use node_status_snapshots_cols_ddl;

macro_rules! discovered_nodes_cols_ddl {
    () => {
        "    id BLOB PRIMARY KEY NOT NULL,\n    radio_id BLOB NOT NULL,\n    public_key BLOB NOT NULL,\n    name TEXT NOT NULL,\n    type_raw_value INTEGER NOT NULL,\n    last_heard REAL NOT NULL,\n    last_advert_timestamp INTEGER NOT NULL,\n    latitude REAL NOT NULL,\n    longitude REAL NOT NULL,\n    out_path_length INTEGER NOT NULL,\n    out_path BLOB NOT NULL,\n    inbound_hop_count INTEGER,\n    inbound_hop_advert_timestamp INTEGER"
    };
}
pub(crate) use discovered_nodes_cols_ddl;

pub const LOCAL_TABLES_DDL: &str = concat!(
    r#"
CREATE TABLE IF NOT EXISTS blocked_channel_senders (
"#,
    blocked_channel_senders_cols_ddl!(),
    r#",
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, name)
);

CREATE TABLE IF NOT EXISTS node_status_snapshots (
"#,
    node_status_snapshots_cols_ddl!(),
    r#",
    FOREIGN KEY (self_radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_node_status_snapshots_self_radio_id
    ON node_status_snapshots(self_radio_id) WHERE self_radio_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS discovered_nodes (
"#,
    discovered_nodes_cols_ddl!(),
    r#",
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, public_key)
);

CREATE TABLE IF NOT EXISTS rx_log_entries (
    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    received_at REAL NOT NULL,
    snr REAL,
    rssi INTEGER,
    route_type INTEGER NOT NULL,
    payload_type INTEGER NOT NULL,
    payload_version INTEGER NOT NULL,
    transport_code BLOB,
    path_length INTEGER NOT NULL,
    path_nodes BLOB NOT NULL,
    packet_payload BLOB NOT NULL,
    raw_payload BLOB NOT NULL,
    packet_hash TEXT NOT NULL,
    channel_id BLOB REFERENCES channels(id) ON DELETE SET NULL,
    channel_name TEXT,
    decrypt_status INTEGER NOT NULL,
    from_contact_name TEXT,
    to_contact_name TEXT,
    sender_timestamp INTEGER,
    region_scope TEXT,
    region_scope_matches_json TEXT NOT NULL DEFAULT '[]',
    payload_type_bits INTEGER NOT NULL DEFAULT 0,
    decoded_text TEXT,
    datagram_data_type INTEGER,
    datagram_data BLOB
);
CREATE INDEX IF NOT EXISTS idx_rx_log_ch_radio_sts ON rx_log_entries(channel_id, radio_id, sender_timestamp, received_at);
CREATE INDEX IF NOT EXISTS idx_rx_log_radio_recv ON rx_log_entries(radio_id, received_at);

CREATE TABLE IF NOT EXISTS debug_log_entries (
    id BLOB PRIMARY KEY NOT NULL,
    timestamp REAL NOT NULL,
    level INTEGER NOT NULL,
    subsystem TEXT NOT NULL,
    category TEXT NOT NULL,
    message TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_debug_log_timestamp ON debug_log_entries(timestamp);

CREATE TABLE IF NOT EXISTS link_preview_data (
    url TEXT PRIMARY KEY NOT NULL,
    title TEXT,
    image_data BLOB,
    icon_data BLOB,
    image_width INTEGER,
    image_height INTEGER,
    fetched_at REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS pending_radio_erases (
    radio_id BLOB PRIMARY KEY NOT NULL,
    bluetooth_address_kind TEXT CHECK (bluetooth_address_kind IN ('bluetooth_uuid', 'bluetooth_mac')),
    bluetooth_address BLOB,
    radio_name TEXT NOT NULL,
    is_factory_reset INTEGER,
    CHECK (
        (bluetooth_address_kind IS NULL AND bluetooth_address IS NULL)
        OR (bluetooth_address_kind = 'bluetooth_uuid' AND LENGTH(bluetooth_address) = 16)
        OR (bluetooth_address_kind = 'bluetooth_mac' AND LENGTH(bluetooth_address) = 6)
    )
);

CREATE TABLE IF NOT EXISTS admitted_seq_counter (
    singleton INTEGER PRIMARY KEY NOT NULL CHECK (singleton = 1),
    high_water INTEGER NOT NULL
);
INSERT OR IGNORE INTO admitted_seq_counter (singleton, high_water) VALUES (1, 0);

CREATE TABLE IF NOT EXISTS pending_identity_import (
    singleton INTEGER PRIMARY KEY NOT NULL CHECK (singleton = 1),
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    target_public_key BLOB NOT NULL CHECK (LENGTH(target_public_key) = 32)
);

CREATE TABLE IF NOT EXISTS pending_sends (
    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('text_send', 'datagram_send', 'reaction_send', 'room_post_send')),
    message_id BLOB REFERENCES messages(id) ON DELETE CASCADE,
    reaction_id BLOB REFERENCES reactions(id) ON DELETE CASCADE,
    room_message_id BLOB REFERENCES room_messages(id) ON DELETE CASCADE,
    contact_id BLOB,
    channel_id BLOB REFERENCES channels(id) ON DELETE CASCADE,
    is_resend INTEGER NOT NULL,
    is_single_attempt INTEGER NOT NULL DEFAULT 0,
    message_text TEXT NOT NULL,
    message_timestamp INTEGER NOT NULL,
    local_node_name TEXT,
    sequence INTEGER NOT NULL,
    enqueued_at REAL NOT NULL,
    attempt_count INTEGER,
    next_wire_attempt INTEGER NOT NULL DEFAULT 0,
    ack_codes BLOB,
    ack_sent_at REAL,
    ack_deadline REAL,
    CHECK (
        (kind = 'text_send'
            AND message_id IS NOT NULL
            AND reaction_id IS NULL
            AND room_message_id IS NULL
            AND ((contact_id IS NOT NULL AND channel_id IS NULL) OR (contact_id IS NULL AND channel_id IS NOT NULL)))
        OR (kind = 'datagram_send'
            AND message_id IS NOT NULL
            AND reaction_id IS NULL
            AND room_message_id IS NULL
            AND contact_id IS NULL
            AND channel_id IS NOT NULL)
        OR (kind = 'reaction_send'
            AND message_id IS NULL
            AND reaction_id IS NOT NULL
            AND room_message_id IS NULL
            AND ((contact_id IS NOT NULL AND channel_id IS NULL) OR (contact_id IS NULL AND channel_id IS NOT NULL)))
        OR (kind = 'room_post_send'
            AND message_id IS NULL
            AND reaction_id IS NULL
            AND room_message_id IS NOT NULL
            AND contact_id IS NULL
            AND channel_id IS NULL)
    )
);

CREATE TABLE IF NOT EXISTS text_rules (
    id BLOB PRIMARY KEY NOT NULL,
    phrase TEXT NOT NULL,
    look_in TEXT NOT NULL CHECK (look_in IN ('message', 'sender', 'message_or_sender')),
    match_kind TEXT NOT NULL CHECK (match_kind IN ('contains', 'whole_field')),
    sort_order INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_text_rules_sort_order ON text_rules(sort_order, id);

CREATE TABLE IF NOT EXISTS recently_blocked_messages (
    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    conversation_id BLOB,
    sender_prefix BLOB,
    sender_timestamp INTEGER NOT NULL,
    text_type_raw_value INTEGER,
    wire_text BLOB NOT NULL,
    arrived_at REAL NOT NULL,
    body TEXT NOT NULL,
    sender TEXT,
    conversation_name TEXT,
    radio_name TEXT,
    match_data BLOB NOT NULL,
    contact_id BLOB
);
CREATE INDEX IF NOT EXISTS idx_recently_blocked_radio_sts ON recently_blocked_messages(radio_id, sender_timestamp);

CREATE TABLE IF NOT EXISTS watchlist_failures (
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    contact_id BLOB NOT NULL,
    kind INTEGER NOT NULL,
    failed_at_secs INTEGER NOT NULL,
    PRIMARY KEY (radio_id, contact_id)
);

CREATE TABLE IF NOT EXISTS room_sync_cursors (
    room_membership_id BLOB PRIMARY KEY NOT NULL REFERENCES room_memberships(id) ON DELETE CASCADE,
    last_sync_timestamp INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS radio_channel_slots (
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    slot_index INTEGER NOT NULL,
    channel_id BLOB NOT NULL REFERENCES channels(id) ON DELETE CASCADE,
    PRIMARY KEY (radio_id, slot_index)
);
CREATE INDEX IF NOT EXISTS idx_radio_channel_slots_channel_id
    ON radio_channel_slots(channel_id);

CREATE TABLE IF NOT EXISTS unassigned_channel_messages (
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    slot_index INTEGER NOT NULL,
    arrival_seq INTEGER NOT NULL,
    frame_kind TEXT NOT NULL CHECK (frame_kind IN ('text', 'group_data')),
    txt_type INTEGER,
    data_type INTEGER,
    text TEXT,
    payload_bytes BLOB,
    path_len INTEGER NOT NULL,
    snr_quarter_db INTEGER,
    sender_timestamp INTEGER,
    received_at REAL NOT NULL,
    PRIMARY KEY (radio_id, slot_index, arrival_seq),
    CHECK (
        (frame_kind = 'text' AND txt_type IS NOT NULL AND text IS NOT NULL AND sender_timestamp IS NOT NULL AND data_type IS NULL AND payload_bytes IS NULL)
        OR (frame_kind = 'group_data' AND data_type IS NOT NULL AND payload_bytes IS NOT NULL AND snr_quarter_db IS NOT NULL AND txt_type IS NULL AND text IS NULL AND sender_timestamp IS NULL)
    )
);
"#
);
