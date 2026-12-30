use crate::db::schema_indexes::{FTS_INDEXES_DDL, OPERATIONAL_INDEXES_DDL};
use crate::db::schema_local::{
    LOCAL_TABLES_DDL, blocked_channel_senders_cols_ddl, discovered_nodes_cols_ddl,
    node_status_snapshots_cols_ddl,
};
use crate::error::StorageError;
use rusqlite::Connection;
use rusqlite::TransactionBehavior;

pub const SCHEMA_VERSION: i32 = 1;

macro_rules! staging_devices_cols_ddl {
    () => {
        r#"    radio_id BLOB NOT NULL,
    public_key BLOB NOT NULL,
    node_name TEXT NOT NULL,
    firmware_version INTEGER NOT NULL,
    firmware_version_string TEXT NOT NULL,
    manufacturer_name TEXT NOT NULL,
    build_date TEXT NOT NULL,
    max_contacts INTEGER NOT NULL,
    max_channels INTEGER NOT NULL,
    frequency INTEGER NOT NULL,
    bandwidth INTEGER NOT NULL,
    spreading_factor INTEGER NOT NULL,
    coding_rate INTEGER NOT NULL,
    tx_power INTEGER NOT NULL,
    max_tx_power INTEGER NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    ble_pin INTEGER NOT NULL,
    client_repeat INTEGER NOT NULL DEFAULT 0,
    path_hash_mode INTEGER NOT NULL DEFAULT 0,
    default_flood_scope_name TEXT,
    pre_repeat_frequency INTEGER,
    pre_repeat_bandwidth INTEGER,
    pre_repeat_spreading_factor INTEGER,
    pre_repeat_coding_rate INTEGER,
    manual_add_contacts INTEGER NOT NULL,
    auto_add_config INTEGER NOT NULL DEFAULT 0,
    auto_add_max_hops INTEGER NOT NULL DEFAULT 0,
    multi_acks INTEGER NOT NULL,
    telemetry_mode_base INTEGER NOT NULL,
    telemetry_mode_loc INTEGER NOT NULL,
    telemetry_mode_env INTEGER NOT NULL,
    advert_location_policy INTEGER NOT NULL,
    last_connected REAL NOT NULL,
    last_contact_sync INTEGER NOT NULL,
    pairing_state TEXT NOT NULL DEFAULT 'imported_unpaired',
    ocv_preset TEXT,
    applied_radio_preset_id TEXT,
    custom_ocv_array_string TEXT,
    endpoints_json TEXT NOT NULL DEFAULT '[]',
    known_regions_json TEXT NOT NULL DEFAULT '[]'"#
    };
}

macro_rules! contacts_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    public_key BLOB NOT NULL,
    name TEXT NOT NULL,
    type_raw_value INTEGER NOT NULL,
    flags INTEGER NOT NULL,
    out_path_length INTEGER NOT NULL,
    out_path BLOB NOT NULL,
    last_advert_timestamp INTEGER NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    last_modified INTEGER NOT NULL,
    last_heard_timestamp INTEGER NOT NULL DEFAULT 0,
    nickname TEXT,
    is_blocked INTEGER NOT NULL,
    is_muted INTEGER NOT NULL DEFAULT 0,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    last_message_date REAL,
    unread_count INTEGER NOT NULL,
    unread_mention_count INTEGER NOT NULL DEFAULT 0,
    ocv_preset TEXT,
    custom_ocv_array_string TEXT,
    is_my_node INTEGER NOT NULL DEFAULT 0,
    my_node_firmware_version TEXT,
    text_rules_override TEXT"#
    };
}

macro_rules! staging_contacts_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    public_key BLOB NOT NULL,
    name TEXT NOT NULL,
    type_raw_value INTEGER NOT NULL,
    flags INTEGER NOT NULL,
    out_path_length INTEGER NOT NULL,
    out_path BLOB NOT NULL,
    last_advert_timestamp INTEGER NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    last_modified INTEGER NOT NULL,
    last_heard_timestamp INTEGER NOT NULL DEFAULT 0,
    nickname TEXT,
    is_blocked INTEGER NOT NULL,
    is_muted INTEGER NOT NULL DEFAULT 0,
    is_favorite INTEGER NOT NULL,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    last_message_date REAL,
    unread_count INTEGER NOT NULL,
    unread_mention_count INTEGER NOT NULL DEFAULT 0,
    ocv_preset TEXT,
    custom_ocv_array_string TEXT,
    is_my_node INTEGER NOT NULL DEFAULT 0,
    my_node_firmware_version TEXT,
    avatar_image_data BLOB"#
    };
}

macro_rules! channels_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    name TEXT NOT NULL,
    secret BLOB NOT NULL,
    canonical_secret BLOB NOT NULL,
    kind TEXT NOT NULL DEFAULT 'private' CHECK (kind IN ('public', 'hashtag', 'private')),
    is_enabled INTEGER NOT NULL,
    last_message_date REAL,
    unread_count INTEGER NOT NULL,
    unread_mention_count INTEGER NOT NULL DEFAULT 0,
    notification_level INTEGER NOT NULL DEFAULT 2,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    flood_scope TEXT NOT NULL DEFAULT 'inherit' CHECK (
        flood_scope IN ('inherit', 'unscoped')
        OR (flood_scope LIKE 'named:%' AND LENGTH(flood_scope) > 6)
    ),
    text_rules_override TEXT"#
    };
}

macro_rules! messages_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    contact_id BLOB,
    channel_id BLOB,
    text TEXT NOT NULL,
    timestamp INTEGER NOT NULL,
    created_at REAL NOT NULL,
    sort_date REAL NOT NULL,
    direction_raw_value INTEGER NOT NULL CHECK (direction_raw_value IN (0, 1)),
    status TEXT NOT NULL,
    text_type_raw_value INTEGER NOT NULL,
    ack_code INTEGER,
    path_length INTEGER NOT NULL,
    snr REAL,
    rssi INTEGER,
    path_nodes BLOB,
    sender_key_prefix BLOB,
    sender_node_name TEXT,
    reply_to_id BLOB,
    round_trip_time INTEGER,
    heard_repeats INTEGER NOT NULL DEFAULT 0,
    send_count INTEGER NOT NULL DEFAULT 1,
    retry_attempt INTEGER NOT NULL DEFAULT 0,
    max_retry_attempts INTEGER NOT NULL DEFAULT 0,
    deduplication_key TEXT,
    link_preview_url TEXT,
    link_preview_title TEXT,
    contains_self_mention INTEGER NOT NULL DEFAULT 0,
    mention_seen INTEGER NOT NULL DEFAULT 0,
    failure_seen INTEGER NOT NULL DEFAULT 0,
    timestamp_corrected INTEGER NOT NULL DEFAULT 0,
    sender_timestamp INTEGER,
    reaction_summary TEXT,
    route_type_raw_value INTEGER,
    region_scope TEXT,
    region_scope_matches_json TEXT NOT NULL DEFAULT '[]',
    transport_raw_value INTEGER NOT NULL DEFAULT 0,
    payload_kind TEXT NOT NULL DEFAULT 'text' CHECK (payload_kind IN ('text', 'mco_image', 'mesh_seq')),
    media_blob BLOB,
    has_wire_send_time INTEGER NOT NULL DEFAULT 0,
    has_inline_media INTEGER NOT NULL DEFAULT 0,
    searchable_text_override TEXT"#
    };
}

macro_rules! staging_messages_cols_ddl {
    () => {
        concat!(
            messages_cols_ddl!(),
            ",\n    reaction_target_message_id BLOB,\n    reaction_sender_name TEXT"
        )
    };
}

macro_rules! message_repeats_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    message_id BLOB NOT NULL,
    received_at REAL NOT NULL,
    path_nodes BLOB NOT NULL,
    path_length INTEGER NOT NULL DEFAULT 0,
    snr REAL,
    rssi INTEGER,
    rx_log_entry_id BLOB"#
    };
}

macro_rules! reactions_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    message_id BLOB NOT NULL,
    emoji TEXT NOT NULL,
    sender_name TEXT NOT NULL,
    message_hash TEXT NOT NULL,
    raw_text TEXT NOT NULL,
    received_at REAL NOT NULL,
    contact_id BLOB,
    radio_id BLOB NOT NULL,
    status_raw_value INTEGER NOT NULL DEFAULT 0 CHECK (status_raw_value IN (0, 1, 2, 3, 4)),
    failure_seen INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! room_memberships_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    public_key BLOB NOT NULL,
    name TEXT NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    permission_level_raw_value INTEGER NOT NULL CHECK (permission_level_raw_value IN (0, 1, 2)),
    last_connected_date REAL,
    unread_count INTEGER NOT NULL,
    notification_level INTEGER NOT NULL DEFAULT 2,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    last_message_date REAL,
    text_rules_override TEXT"#
    };
}

macro_rules! remote_admin_targets_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    public_key BLOB NOT NULL,
    name TEXT NOT NULL,
    role_raw_value INTEGER NOT NULL CHECK (role_raw_value IN (2, 3, 4)),
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    permission_level_raw_value INTEGER NOT NULL CHECK (permission_level_raw_value IN (0, 1, 2)),
    last_connected_date REAL"#
    };
}

macro_rules! room_messages_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    room_membership_id BLOB NOT NULL,
    author_kind TEXT NOT NULL CHECK (author_kind IN ('self_local', 'remote')),
    author_key_prefix BLOB,
    author_name TEXT,
    text TEXT NOT NULL,
    timestamp INTEGER NOT NULL,
    created_at REAL NOT NULL,
    deduplication_key TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'received',
    ack_code INTEGER,
    round_trip_time INTEGER,
    retry_attempt INTEGER NOT NULL DEFAULT 0,
    max_retry_attempts INTEGER NOT NULL DEFAULT 0,
    failure_seen INTEGER NOT NULL DEFAULT 0,
    has_inline_media INTEGER NOT NULL DEFAULT 0,
    searchable_text_override TEXT"#
    };
}

macro_rules! saved_trace_paths_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    name TEXT NOT NULL,
    path_bytes BLOB NOT NULL,
    hash_width INTEGER NOT NULL DEFAULT 1 CHECK (hash_width IN (1, 2, 4, 8)),
    is_auto_return INTEGER NOT NULL DEFAULT 0 CHECK (is_auto_return IN (0, 1)),
    created_date REAL NOT NULL"#
    };
}

macro_rules! trace_path_runs_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    saved_path_id BLOB NOT NULL,
    date REAL NOT NULL,
    success INTEGER NOT NULL,
    round_trip_ms INTEGER NOT NULL,
    hops_data BLOB NOT NULL,
    end_snr REAL"#
    };
}

pub const BACKUP_TABLES_DDL: &str = concat!(
    r#"
CREATE TABLE IF NOT EXISTS store_meta (
    key TEXT PRIMARY KEY NOT NULL,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS radios (
    radio_id BLOB PRIMARY KEY NOT NULL,
    public_key BLOB UNIQUE NOT NULL,
    node_name TEXT NOT NULL,
    firmware_version INTEGER NOT NULL,
    firmware_version_string TEXT NOT NULL,
    manufacturer_name TEXT NOT NULL,
    build_date TEXT NOT NULL,
    max_contacts INTEGER NOT NULL,
    max_channels INTEGER NOT NULL,
    frequency INTEGER NOT NULL,
    bandwidth INTEGER NOT NULL,
    spreading_factor INTEGER NOT NULL,
    coding_rate INTEGER NOT NULL,
    tx_power INTEGER NOT NULL,
    max_tx_power INTEGER NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    ble_pin INTEGER NOT NULL,
    client_repeat INTEGER NOT NULL DEFAULT 0,
    path_hash_mode INTEGER NOT NULL DEFAULT 0,
    default_flood_scope_name TEXT,
    pre_repeat_frequency INTEGER,
    pre_repeat_bandwidth INTEGER,
    pre_repeat_spreading_factor INTEGER,
    pre_repeat_coding_rate INTEGER,
    manual_add_contacts INTEGER NOT NULL,
    auto_add_config INTEGER NOT NULL DEFAULT 0,
    auto_add_max_hops INTEGER NOT NULL DEFAULT 0,
    multi_acks INTEGER NOT NULL,
    telemetry_mode_base INTEGER NOT NULL,
    telemetry_mode_loc INTEGER NOT NULL,
    telemetry_mode_env INTEGER NOT NULL,
    advert_location_policy INTEGER NOT NULL,
    last_connected REAL NOT NULL,
    last_contact_sync INTEGER NOT NULL,
    pairing_state TEXT NOT NULL DEFAULT 'paired' CHECK (pairing_state IN ('paired', 'ghost', 'imported_unpaired')),
    ocv_preset TEXT,
    applied_radio_preset_id TEXT,
    custom_ocv_array_string TEXT
);

CREATE TABLE IF NOT EXISTS radio_endpoints (
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    transport_kind TEXT NOT NULL CHECK (transport_kind IN ('bluetooth_uuid', 'bluetooth_mac', 'wifi')),
    ble_address BLOB,
    host TEXT,
    port INTEGER,
    display_name TEXT,
    CHECK (
        (transport_kind = 'bluetooth_uuid' AND LENGTH(ble_address) = 16 AND host IS NULL AND port IS NULL)
        OR (transport_kind = 'bluetooth_mac' AND LENGTH(ble_address) = 6 AND host IS NULL AND port IS NULL)
        OR (transport_kind = 'wifi' AND ble_address IS NULL AND host IS NOT NULL AND port IS NOT NULL)
    )
);
CREATE INDEX IF NOT EXISTS idx_radio_endpoints_radio_id ON radio_endpoints(radio_id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_radio_endpoints_single_ble
    ON radio_endpoints(radio_id) WHERE transport_kind IN ('bluetooth_uuid', 'bluetooth_mac');
CREATE UNIQUE INDEX IF NOT EXISTS idx_radio_endpoints_wifi_unique
    ON radio_endpoints(radio_id, LOWER(host), port) WHERE transport_kind = 'wifi';
CREATE INDEX IF NOT EXISTS idx_radio_endpoints_ble_address
    ON radio_endpoints(transport_kind, ble_address) WHERE ble_address IS NOT NULL;

CREATE TABLE IF NOT EXISTS radio_regions (
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    PRIMARY KEY (radio_id, name)
);

CREATE TABLE IF NOT EXISTS contacts (
"#,
    contacts_cols_ddl!(),
    r#",
    last_read_watermark INTEGER,
    has_unread_reminder INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, public_key)
);

CREATE TABLE IF NOT EXISTS contact_avatars (
    public_key BLOB PRIMARY KEY NOT NULL,
    updated_at REAL NOT NULL,
    image_data BLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS channels (
"#,
    channels_cols_ddl!(),
    r#",
    last_read_watermark INTEGER,
    has_unread_reminder INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, canonical_secret)
);

CREATE TABLE IF NOT EXISTS messages (
    admitted_seq INTEGER NOT NULL,
"#,
    messages_cols_ddl!(),
    r#",
    searchable_text TEXT GENERATED ALWAYS AS (COALESCE(searchable_text_override, text, '')) VIRTUAL,
    CHECK (
        (direction_raw_value = 0 AND status = 'received')
        OR (direction_raw_value = 1 AND channel_id IS NULL AND status IN ('pending', 'sent', 'delivered', 'failed'))
        OR (direction_raw_value = 1 AND channel_id IS NOT NULL AND status IN ('pending', 'sent', 'failed'))
    ),
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    FOREIGN KEY (channel_id) REFERENCES channels(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS message_repeats (
"#,
    message_repeats_cols_ddl!(),
    r#",
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS reactions (
"#,
    reactions_cols_ddl!(),
    r#",
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (message_id, sender_name, emoji)
);

CREATE TABLE IF NOT EXISTS room_memberships (
"#,
    room_memberships_cols_ddl!(),
    r#",
    last_read_watermark INTEGER,
    has_unread_reminder INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, public_key)
);

CREATE TABLE IF NOT EXISTS remote_admin_targets (
"#,
    remote_admin_targets_cols_ddl!(),
    r#",
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, public_key)
);

CREATE TABLE IF NOT EXISTS room_messages (
    admitted_seq INTEGER NOT NULL,
"#,
    room_messages_cols_ddl!(),
    r#",
    author_hex TEXT GENERATED ALWAYS AS (
        CASE WHEN author_kind = 'remote' AND author_name IS NULL AND author_key_prefix IS NOT NULL
             THEN UPPER(HEX(author_key_prefix))
             ELSE ''
        END
    ) VIRTUAL,
    searchable_text TEXT GENERATED ALWAYS AS (COALESCE(searchable_text_override, text, '')) VIRTUAL,
    CHECK (
        (author_kind = 'self_local' AND author_key_prefix IS NULL AND author_name IS NULL AND status IN ('pending', 'sent', 'failed'))
        OR (author_kind = 'remote' AND (author_key_prefix IS NULL OR (LENGTH(author_key_prefix) = 4 AND author_key_prefix != X'00000000')) AND status = 'received')
    ),
    FOREIGN KEY (room_membership_id) REFERENCES room_memberships(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS saved_trace_paths (
"#,
    saved_trace_paths_cols_ddl!(),
    r#",
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS trace_path_runs (
"#,
    trace_path_runs_cols_ddl!(),
    r#",
    FOREIGN KEY (saved_path_id) REFERENCES saved_trace_paths(id) ON DELETE CASCADE
);
"#
);

pub(crate) const STAGING_TABLES_DDL: &str = concat!(
    "PRAGMA journal_mode = OFF; PRAGMA synchronous = OFF; PRAGMA foreign_keys = OFF;\n",
    "CREATE TABLE devices (\n",
    staging_devices_cols_ddl!(),
    "\n);\nCREATE TABLE contacts (\n",
    staging_contacts_cols_ddl!(),
    "\n);\nCREATE TABLE channels (\n",
    channels_cols_ddl!(),
    ",\n    legacy_channel_index INTEGER,\n    UNIQUE (radio_id, legacy_channel_index)\n);\nCREATE TABLE messages (\n",
    staging_messages_cols_ddl!(),
    ",\n    is_read INTEGER,\n    legacy_channel_index INTEGER,\n    CHECK (\n        (direction_raw_value = 0 AND status = 'received')\n        OR (direction_raw_value = 1 AND channel_id IS NULL AND legacy_channel_index IS NULL AND status IN ('pending', 'sent', 'delivered', 'failed'))\n        OR (direction_raw_value = 1 AND (channel_id IS NOT NULL OR legacy_channel_index IS NOT NULL) AND status IN ('pending', 'sent', 'failed'))\n    )\n);\nCREATE TABLE message_repeats (\n",
    message_repeats_cols_ddl!(),
    "\n);\nCREATE TABLE reactions (\n",
    reactions_cols_ddl!(),
    ",\n    legacy_channel_index INTEGER\n);\nCREATE TABLE room_memberships (\n",
    room_memberships_cols_ddl!(),
    "\n);\nCREATE TABLE remote_admin_targets (\n",
    remote_admin_targets_cols_ddl!(),
    "\n);\nCREATE TABLE room_messages (\n",
    room_messages_cols_ddl!(),
    ",\n    CHECK (\n        (author_kind = 'self_local' AND author_key_prefix IS NULL AND author_name IS NULL AND status IN ('pending', 'sent', 'failed'))\n        OR (author_kind = 'remote' AND (author_key_prefix IS NULL OR (LENGTH(author_key_prefix) = 4 AND author_key_prefix != X'00000000')) AND status = 'received')\n    )\n);\nCREATE TABLE saved_trace_paths (\n",
    saved_trace_paths_cols_ddl!(),
    "\n);\nCREATE TABLE trace_path_runs (\n",
    trace_path_runs_cols_ddl!(),
    "\n);\nCREATE TABLE blocked_channel_senders (\n",
    blocked_channel_senders_cols_ddl!(),
    "\n);\nCREATE TABLE node_status_snapshots (\n",
    node_status_snapshots_cols_ddl!(),
    "\n);\nCREATE TABLE discovered_nodes (\n",
    discovered_nodes_cols_ddl!(),
    "\n);\n"
);

pub fn create_all_tables(conn: &Connection) -> Result<(), StorageError> {
    conn.execute_batch(BACKUP_TABLES_DDL)?;
    conn.execute_batch(LOCAL_TABLES_DDL)?;
    conn.execute_batch(OPERATIONAL_INDEXES_DDL)?;
    conn.execute_batch(FTS_INDEXES_DDL)?;
    Ok(())
}

#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) fn create_migration_base_tables(conn: &Connection) -> Result<(), StorageError> {
    conn.execute_batch(BACKUP_TABLES_DDL)?;
    conn.execute_batch(LOCAL_TABLES_DDL)?;
    conn.execute_batch(
        "CREATE INDEX IF NOT EXISTS idx_message_repeats_msg_path ON message_repeats(message_id, path_nodes);
         CREATE UNIQUE INDEX IF NOT EXISTS idx_message_repeats_rx_log
             ON message_repeats(rx_log_entry_id) WHERE rx_log_entry_id IS NOT NULL;",
    )?;
    Ok(())
}

pub fn migrate_schema(conn: &mut Connection) -> Result<(), StorageError> {
    let found: i32 = conn.query_row("PRAGMA user_version;", [], |row| row.get(0))?;
    match found {
        0 => {
            let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
            create_all_tables(&tx)?;
            tx.pragma_update(None, "user_version", SCHEMA_VERSION)?;
            tx.commit()?;
            Ok(())
        }
        SCHEMA_VERSION => Ok(()),
        other => Err(StorageError::UnsupportedSchemaVersion {
            found: other,
            max_supported: SCHEMA_VERSION,
        }),
    }
}
