pub const LOCAL_TABLES: &[&str] = &[
    "local_radio_state",
    "local_radio_ble_endpoints",
    "local_admitted_seq_counter",
    "local_pending_sends",
    "local_pending_radio_erases",
    "local_pending_identity_import",
    "local_pending_route_restores",
    "local_pending_secret_ops",
    "local_unassigned_channel_messages",
    "local_room_sync_cursors",
    "local_watchlist_failures",
    "local_discovered_nodes",
    "local_node_status_snapshots",
    "local_rx_log_entries",
    "local_debug_log_entries",
    "local_recently_blocked_messages",
    "local_link_preview_data",
    "local_pending_reactions",
];

macro_rules! node_status_snapshots_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n",
            node_status_snapshots_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n",
            node_status_snapshots_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        "    timestamp_ms INTEGER NOT NULL,\n    node_public_key BLOB NOT NULL,\n    self_radio_id BLOB,\n    sample_kind TEXT NOT NULL DEFAULT 'status' CHECK (sample_kind IN ('status', 'telemetry', 'neighbors', 'location_fix')),\n    battery_millivolts INTEGER,\n    last_snr REAL,\n    last_rssi INTEGER,\n    noise_floor INTEGER,\n    uptime_seconds INTEGER,\n    rx_airtime_seconds INTEGER,\n    packets_sent INTEGER,\n    packets_received INTEGER,\n    receive_errors INTEGER,\n    sent_direct INTEGER,\n    sent_flood INTEGER,\n    received_direct INTEGER,\n    received_flood INTEGER,\n    direct_duplicates INTEGER,\n    flood_duplicates INTEGER,\n    posted_count INTEGER,\n    post_push_count INTEGER,\n    neighbor_snapshots_json TEXT,\n    telemetry_entries_json TEXT,\n    latitude REAL,\n    longitude REAL,\n    altitude REAL"
    };
}
pub(crate) use node_status_snapshots_cols_ddl;

macro_rules! discovered_nodes_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),\n    public_key BLOB NOT NULL CHECK (LENGTH(public_key) = 32),\n",
            discovered_nodes_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    radio_id BLOB NOT NULL,\n    public_key BLOB NOT NULL,\n",
            discovered_nodes_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        "    name TEXT NOT NULL,\n    type_raw_value INTEGER NOT NULL,\n    last_heard_ms INTEGER NOT NULL,\n    last_advert_timestamp INTEGER NOT NULL,\n    latitude REAL NOT NULL,\n    longitude REAL NOT NULL,\n    out_path_length INTEGER NOT NULL,\n    out_path BLOB NOT NULL,\n    inbound_hop_count INTEGER,\n    inbound_hop_advert_timestamp INTEGER"
    };
}
pub(crate) use discovered_nodes_cols_ddl;

pub const LOCAL_TABLES_DDL: &str = concat!(
    r#"
CREATE TABLE IF NOT EXISTS local_radio_state (
    radio_id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    pairing_state TEXT NOT NULL DEFAULT 'paired' CHECK (pairing_state IN ('paired', 'ghost', 'imported_unpaired')),
    ble_pin INTEGER NOT NULL DEFAULT 0,
    last_connected_ms INTEGER NOT NULL DEFAULT 0,
    last_contact_sync_secs INTEGER NOT NULL DEFAULT 0
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS local_radio_ble_endpoints (
    radio_id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    transport_kind TEXT NOT NULL CHECK (transport_kind IN ('bluetooth_uuid', 'bluetooth_mac')),
    ble_address BLOB NOT NULL,
    display_name TEXT,
    sort_order INTEGER NOT NULL DEFAULT 0,
    CHECK (
        (transport_kind = 'bluetooth_uuid' AND LENGTH(ble_address) = 16)
        OR (transport_kind = 'bluetooth_mac' AND LENGTH(ble_address) = 6)
    )
) WITHOUT ROWID;
CREATE UNIQUE INDEX IF NOT EXISTS idx_local_radio_ble_endpoints_address
    ON local_radio_ble_endpoints(transport_kind, ble_address);

CREATE TABLE IF NOT EXISTS local_node_status_snapshots (
"#,
    node_status_snapshots_cols_ddl!(),
    r#",
    FOREIGN KEY (self_radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_local_node_status_snapshots_self_radio_id
    ON local_node_status_snapshots(self_radio_id) WHERE self_radio_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS local_discovered_nodes (
"#,
    discovered_nodes_cols_ddl!(),
    r#",
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, public_key)
);

CREATE TABLE IF NOT EXISTS local_rx_log_entries (
    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    received_at_ms INTEGER NOT NULL,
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
CREATE INDEX IF NOT EXISTS idx_local_rx_log_ch_radio_sts
    ON local_rx_log_entries(channel_id, radio_id, sender_timestamp, received_at_ms);
CREATE INDEX IF NOT EXISTS idx_local_rx_log_radio_recv
    ON local_rx_log_entries(radio_id, received_at_ms);

CREATE TABLE IF NOT EXISTS local_debug_log_entries (
    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),
    timestamp_ms INTEGER NOT NULL,
    level INTEGER NOT NULL,
    subsystem TEXT NOT NULL,
    category TEXT NOT NULL,
    message TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_local_debug_log_timestamp ON local_debug_log_entries(timestamp_ms);

CREATE TABLE IF NOT EXISTS local_link_preview_data (
    url TEXT PRIMARY KEY NOT NULL,
    title TEXT,
    image_data BLOB,
    icon_data BLOB,
    image_width INTEGER,
    image_height INTEGER,
    fetched_at_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS local_pending_radio_erases (
    radio_id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(radio_id) = 16),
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

CREATE TABLE IF NOT EXISTS local_admitted_seq_counter (
    singleton INTEGER PRIMARY KEY NOT NULL CHECK (singleton = 1),
    high_water INTEGER NOT NULL
);
INSERT OR IGNORE INTO local_admitted_seq_counter (singleton, high_water) VALUES (1, 0);

CREATE TABLE IF NOT EXISTS local_pending_identity_import (
    radio_id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    target_public_key BLOB NOT NULL CHECK (LENGTH(target_public_key) = 32)
);

CREATE TABLE IF NOT EXISTS local_pending_route_restores (
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    public_key BLOB NOT NULL CHECK (LENGTH(public_key) = 32),
    out_path_length INTEGER NOT NULL,
    out_path BLOB NOT NULL,
    created_at_ms INTEGER NOT NULL,
    PRIMARY KEY (radio_id, public_key)
);

CREATE TABLE IF NOT EXISTS local_pending_secret_ops (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    op_kind TEXT NOT NULL CHECK (op_kind IN ('save', 'delete')),
    scope TEXT NOT NULL CHECK (scope IN ('room_member', 'remote_admin')),
    public_key BLOB NOT NULL CHECK (LENGTH(public_key) = 32),
    secret_utf8 BLOB,
    created_at_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS local_pending_sends (
    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('text_send', 'datagram_send', 'reaction_send', 'room_post_send')),
    message_id BLOB REFERENCES messages(id) ON DELETE CASCADE,
    reaction_id BLOB REFERENCES reactions(id) ON DELETE CASCADE,
    room_message_id BLOB REFERENCES room_messages(id) ON DELETE CASCADE,
    contact_id BLOB REFERENCES contacts(id) ON DELETE CASCADE,
    channel_id BLOB REFERENCES channels(id) ON DELETE CASCADE,
    is_resend INTEGER NOT NULL,
    is_single_attempt INTEGER NOT NULL DEFAULT 0,
    is_transmitted INTEGER NOT NULL DEFAULT 0 CHECK (is_transmitted IN (0, 1)),
    message_text TEXT NOT NULL,
    message_timestamp INTEGER NOT NULL,
    local_node_name TEXT,
    sequence INTEGER NOT NULL,
    enqueued_at_ms INTEGER NOT NULL,
    attempt_count INTEGER,
    next_wire_attempt INTEGER NOT NULL DEFAULT 0,
    ack_codes BLOB,
    ack_sent_at_ms INTEGER,
    ack_deadline_ms INTEGER,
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

CREATE TABLE IF NOT EXISTS local_recently_blocked_messages (
    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    conversation_id BLOB,
    sender_prefix BLOB,
    sender_timestamp INTEGER NOT NULL,
    text_type_raw_value INTEGER,
    wire_text BLOB NOT NULL,
    arrived_at_ms INTEGER NOT NULL,
    body TEXT NOT NULL,
    sender TEXT,
    conversation_name TEXT,
    radio_name TEXT,
    match_data BLOB NOT NULL,
    contact_id BLOB
);
CREATE INDEX IF NOT EXISTS idx_local_recently_blocked_radio_sts
    ON local_recently_blocked_messages(radio_id, sender_timestamp);

CREATE TABLE IF NOT EXISTS local_watchlist_failures (
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    contact_id BLOB NOT NULL CHECK (LENGTH(contact_id) = 16) REFERENCES contacts(id) ON DELETE CASCADE,
    kind INTEGER NOT NULL CHECK (kind IN (0, 1, 2)),
    failed_at_secs INTEGER NOT NULL,
    PRIMARY KEY (radio_id, contact_id)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS local_room_sync_cursors (
    room_membership_id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(room_membership_id) = 16) REFERENCES room_memberships(id) ON DELETE CASCADE,
    last_sync_timestamp_secs INTEGER NOT NULL DEFAULT 0
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS local_unassigned_channel_messages (
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    slot_index INTEGER NOT NULL CHECK (slot_index BETWEEN 0 AND 255),
    arrival_seq INTEGER NOT NULL,
    frame_kind TEXT NOT NULL CHECK (frame_kind IN ('text', 'group_data')),
    txt_type INTEGER,
    data_type INTEGER,
    text TEXT,
    payload_bytes BLOB,
    path_len INTEGER NOT NULL,
    snr_quarter_db INTEGER,
    sender_timestamp INTEGER,
    received_at_ms INTEGER NOT NULL,
    PRIMARY KEY (radio_id, slot_index, arrival_seq),
    CHECK (
        (frame_kind = 'text' AND txt_type IS NOT NULL AND text IS NOT NULL AND sender_timestamp IS NOT NULL AND data_type IS NULL AND payload_bytes IS NULL)
        OR (frame_kind = 'group_data' AND data_type IS NOT NULL AND payload_bytes IS NOT NULL AND snr_quarter_db IS NOT NULL AND txt_type IS NULL AND text IS NULL AND sender_timestamp IS NULL)
    )
);

CREATE TABLE IF NOT EXISTS local_pending_reactions (
    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    message_id BLOB,
    contact_id BLOB REFERENCES contacts(id) ON DELETE CASCADE,
    channel_id BLOB REFERENCES channels(id) ON DELETE CASCADE,
    emoji TEXT NOT NULL,
    sender_name TEXT NOT NULL,
    message_hash TEXT NOT NULL,
    raw_text TEXT NOT NULL,
    received_at_ms INTEGER NOT NULL,
    status_raw_value INTEGER NOT NULL DEFAULT 0 CHECK (status_raw_value IN (0, 1, 2, 3, 4)),
    failure_seen INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_local_pending_reactions_msg_id
    ON local_pending_reactions(radio_id, message_id) WHERE message_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_local_pending_reactions_hash
    ON local_pending_reactions(radio_id, message_hash);
"#
);
