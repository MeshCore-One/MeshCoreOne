macro_rules! blocked_channel_senders_cols_ddl {
    () => {
        "    id BLOB PRIMARY KEY NOT NULL,\n    name TEXT NOT NULL,\n    radio_id BLOB NOT NULL,\n    date_blocked REAL NOT NULL"
    };
}
pub(crate) use blocked_channel_senders_cols_ddl;

macro_rules! node_status_snapshots_cols_ddl {
    () => {
        "    id BLOB PRIMARY KEY NOT NULL,\n    timestamp REAL NOT NULL,\n    node_public_key BLOB NOT NULL,\n    self_radio_id BLOB,\n    battery_millivolts INTEGER,\n    last_snr REAL,\n    last_rssi INTEGER,\n    noise_floor INTEGER,\n    uptime_seconds INTEGER,\n    rx_airtime_seconds INTEGER,\n    packets_sent INTEGER,\n    packets_received INTEGER,\n    receive_errors INTEGER,\n    sent_direct INTEGER,\n    sent_flood INTEGER,\n    received_direct INTEGER,\n    received_flood INTEGER,\n    direct_duplicates INTEGER,\n    flood_duplicates INTEGER,\n    posted_count INTEGER,\n    post_push_count INTEGER,\n    neighbor_snapshots_json TEXT,\n    telemetry_entries_json TEXT,\n    latitude REAL,\n    longitude REAL,\n    altitude REAL"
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
CREATE INDEX IF NOT EXISTS idx_node_status_pk_ts ON node_status_snapshots(node_public_key, timestamp);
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
    channel_index INTEGER,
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
CREATE INDEX IF NOT EXISTS idx_rx_log_radio_ch_sts ON rx_log_entries(radio_id, channel_index, sender_timestamp, received_at);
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
    device_id BLOB NOT NULL,
    pairing_id BLOB NOT NULL,
    radio_name TEXT NOT NULL,
    is_factory_reset INTEGER
);

CREATE TABLE IF NOT EXISTS pending_sends (
    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    message_id BLOB NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    kind_raw_value INTEGER NOT NULL,
    contact_id BLOB,
    channel_index INTEGER,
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
    ack_deadline REAL
);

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
"#
);

#[cfg(feature = "apple-swiftdata-migration")]
pub const LEGACY_PREVIEW_BLOBS_DDL: &str = r#"
CREATE TABLE IF NOT EXISTS legacy_message_preview_blobs (
    message_id BLOB PRIMARY KEY NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    image_data BLOB,
    icon_data BLOB
);
"#;
