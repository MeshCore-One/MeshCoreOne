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
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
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
    is_active INTEGER NOT NULL,
    ocv_preset TEXT,
    applied_radio_preset_id TEXT,
    custom_ocv_array_string TEXT,
    connection_methods_json TEXT NOT NULL DEFAULT '[]',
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
    channel_index INTEGER NOT NULL,
    name TEXT NOT NULL,
    secret BLOB NOT NULL,
    is_enabled INTEGER NOT NULL,
    last_message_date REAL,
    unread_count INTEGER NOT NULL,
    unread_mention_count INTEGER NOT NULL DEFAULT 0,
    notification_level INTEGER NOT NULL DEFAULT 2,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    region_scope TEXT,
    flood_scope_mode_raw_value TEXT NOT NULL DEFAULT 'inherit',
    text_rules_override TEXT"#
    };
}

macro_rules! messages_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    contact_id BLOB,
    channel_index INTEGER,
    text TEXT NOT NULL,
    timestamp INTEGER NOT NULL,
    created_at REAL NOT NULL,
    sort_date REAL NOT NULL,
    direction_raw_value INTEGER NOT NULL,
    status_raw_value INTEGER NOT NULL,
    text_type_raw_value INTEGER NOT NULL,
    ack_code INTEGER,
    path_length INTEGER NOT NULL,
    snr REAL,
    rssi INTEGER,
    path_nodes BLOB,
    sender_key_prefix BLOB,
    sender_node_name TEXT,
    is_read INTEGER NOT NULL,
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
    reaction_target_message_id BLOB,
    reaction_sender_name TEXT,
    route_type_raw_value INTEGER,
    region_scope TEXT,
    region_scope_matches_json TEXT NOT NULL DEFAULT '[]',
    transport_raw_value INTEGER NOT NULL DEFAULT 0"#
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
    channel_index INTEGER,
    contact_id BLOB,
    radio_id BLOB NOT NULL"#
    };
}

macro_rules! remote_node_sessions_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    public_key BLOB NOT NULL,
    name TEXT NOT NULL,
    role_raw_value INTEGER NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    permission_level_raw_value INTEGER NOT NULL,
    last_connected_date REAL,
    last_battery_millivolts INTEGER,
    last_uptime_seconds INTEGER,
    last_noise_floor INTEGER,
    unread_count INTEGER NOT NULL,
    notification_level INTEGER NOT NULL DEFAULT 2,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    last_rx_airtime_seconds INTEGER,
    neighbor_count INTEGER NOT NULL,
    last_sync_timestamp INTEGER NOT NULL,
    last_message_date REAL,
    text_rules_override TEXT"#
    };
}

macro_rules! room_messages_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    session_id BLOB NOT NULL,
    author_key_prefix BLOB NOT NULL,
    author_name TEXT,
    text TEXT NOT NULL,
    timestamp INTEGER NOT NULL,
    created_at REAL NOT NULL,
    is_from_self INTEGER NOT NULL,
    deduplication_key TEXT NOT NULL,
    status_raw_value INTEGER NOT NULL DEFAULT 3,
    ack_code INTEGER,
    round_trip_time INTEGER,
    retry_attempt INTEGER NOT NULL DEFAULT 0,
    max_retry_attempts INTEGER NOT NULL DEFAULT 0,
    failure_seen INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! saved_trace_paths_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL,
    radio_id BLOB NOT NULL,
    name TEXT NOT NULL,
    path_bytes BLOB NOT NULL,
    hash_size INTEGER NOT NULL DEFAULT 1,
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
    device_id BLOB UNIQUE NOT NULL,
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
    is_active INTEGER NOT NULL,
    ocv_preset TEXT,
    applied_radio_preset_id TEXT,
    custom_ocv_array_string TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_radios_single_active
    ON radios(is_active) WHERE is_active != 0;

CREATE TABLE IF NOT EXISTS radio_endpoints (
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    transport_kind TEXT NOT NULL CHECK (transport_kind IN ('bluetooth', 'wifi')),
    peripheral_uuid BLOB,
    host TEXT,
    port INTEGER,
    display_name TEXT,
    CHECK (
        (transport_kind = 'bluetooth' AND peripheral_uuid IS NOT NULL AND host IS NULL AND port IS NULL)
        OR (transport_kind = 'wifi' AND peripheral_uuid IS NULL AND host IS NOT NULL AND port IS NOT NULL)
    )
);
CREATE INDEX IF NOT EXISTS idx_radio_endpoints_radio_id ON radio_endpoints(radio_id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_radio_endpoints_single_ble
    ON radio_endpoints(radio_id) WHERE transport_kind = 'bluetooth';
CREATE UNIQUE INDEX IF NOT EXISTS idx_radio_endpoints_wifi_unique
    ON radio_endpoints(radio_id, LOWER(host), port) WHERE transport_kind = 'wifi';
CREATE INDEX IF NOT EXISTS idx_radio_endpoints_ble_peripheral
    ON radio_endpoints(peripheral_uuid) WHERE peripheral_uuid IS NOT NULL;

CREATE TABLE IF NOT EXISTS radio_regions (
    radio_id BLOB NOT NULL REFERENCES radios(radio_id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    PRIMARY KEY (radio_id, name)
);

CREATE TABLE IF NOT EXISTS contacts (
"#,
    contacts_cols_ddl!(),
    r#",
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
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, channel_index)
);

CREATE TABLE IF NOT EXISTS messages (
"#,
    messages_cols_ddl!(),
    r#",
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE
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

CREATE TABLE IF NOT EXISTS remote_node_sessions (
"#,
    remote_node_sessions_cols_ddl!(),
    r#",
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, public_key)
);

CREATE TABLE IF NOT EXISTS room_messages (
"#,
    room_messages_cols_ddl!(),
    r#",
    author_hex TEXT GENERATED ALWAYS AS (
        CASE WHEN author_name IS NULL THEN UPPER(HEX(author_key_prefix)) ELSE '' END
    ) VIRTUAL,
    FOREIGN KEY (session_id) REFERENCES remote_node_sessions(id) ON DELETE CASCADE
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
    ",\n    UNIQUE (radio_id, channel_index)\n);\nCREATE TABLE messages (\n",
    messages_cols_ddl!(),
    "\n);\nCREATE TABLE message_repeats (\n",
    message_repeats_cols_ddl!(),
    "\n);\nCREATE TABLE reactions (\n",
    reactions_cols_ddl!(),
    "\n);\nCREATE TABLE remote_node_sessions (\n",
    remote_node_sessions_cols_ddl!(),
    "\n);\nCREATE TABLE room_messages (\n",
    room_messages_cols_ddl!(),
    "\n);\nCREATE TABLE saved_trace_paths (\n",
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
    #[cfg(feature = "apple-swiftdata-migration")]
    conn.execute_batch(crate::db::schema_local::LEGACY_PREVIEW_BLOBS_DDL)?;
    conn.execute_batch(OPERATIONAL_INDEXES_DDL)?;
    conn.execute_batch(FTS_INDEXES_DDL)?;
    Ok(())
}

#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) fn create_migration_base_tables(conn: &Connection) -> Result<(), StorageError> {
    conn.execute_batch(BACKUP_TABLES_DDL)?;
    conn.execute_batch(LOCAL_TABLES_DDL)?;
    conn.execute_batch(crate::db::schema_local::LEGACY_PREVIEW_BLOBS_DDL)?;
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
        SCHEMA_VERSION => {
            #[cfg(feature = "apple-swiftdata-migration")]
            {
                let exists: bool = conn.query_row(
                    "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'legacy_message_preview_blobs');",
                    [],
                    |row| row.get(0),
                )?;
                if !exists {
                    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
                    tx.execute_batch(crate::db::schema_local::LEGACY_PREVIEW_BLOBS_DDL)?;
                    tx.commit()?;
                }
            }
            Ok(())
        }
        other => Err(StorageError::UnsupportedSchemaVersion {
            found: other,
            max_supported: SCHEMA_VERSION,
        }),
    }
}
