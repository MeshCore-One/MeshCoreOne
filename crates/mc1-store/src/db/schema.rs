use crate::db::schema_indexes::{FTS_INDEXES_DDL, OPERATIONAL_INDEXES_DDL};
use crate::db::schema_local::{
    LOCAL_TABLES_DDL, discovered_nodes_cols_ddl, node_status_snapshots_cols_ddl,
};
use crate::error::StorageError;
use rusqlite::Connection;
use rusqlite::TransactionBehavior;

pub const SCHEMA_VERSION: i32 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum SyncEntityKind {
    Radios,
    RadioKeyAliases,
    RadioRegions,
    RadioWifiEndpoints,
    RadioChannelSlots,
    Contacts,
    ContactAvatars,
    Channels,
    MediaBlobs,
    Messages,
    MessageRepeats,
    Reactions,
    RoomMemberships,
    RoomMessages,
    RemoteAdminTargets,
    SavedTracePaths,
    TracePathRuns,
    TextRules,
    BlockedChannelSenders,
    UserPreferences,
}

impl SyncEntityKind {
    pub const ALL: [Self; 20] = [
        Self::Radios,
        Self::RadioKeyAliases,
        Self::RadioRegions,
        Self::RadioWifiEndpoints,
        Self::RadioChannelSlots,
        Self::Contacts,
        Self::ContactAvatars,
        Self::Channels,
        Self::MediaBlobs,
        Self::Messages,
        Self::MessageRepeats,
        Self::Reactions,
        Self::RoomMemberships,
        Self::RoomMessages,
        Self::RemoteAdminTargets,
        Self::SavedTracePaths,
        Self::TracePathRuns,
        Self::TextRules,
        Self::BlockedChannelSenders,
        Self::UserPreferences,
    ];

    pub const ALL_TABLES: [&'static str; 20] = [
        "radios",
        "radio_key_aliases",
        "radio_regions",
        "radio_wifi_endpoints",
        "radio_channel_slots",
        "contacts",
        "contact_avatars",
        "channels",
        "media_blobs",
        "messages",
        "message_repeats",
        "reactions",
        "room_memberships",
        "room_messages",
        "remote_admin_targets",
        "saved_trace_paths",
        "trace_path_runs",
        "text_rules",
        "blocked_channel_senders",
        "user_preferences",
    ];

    pub const fn table_name(self) -> &'static str {
        match self {
            Self::Radios => "radios",
            Self::RadioKeyAliases => "radio_key_aliases",
            Self::RadioRegions => "radio_regions",
            Self::RadioWifiEndpoints => "radio_wifi_endpoints",
            Self::RadioChannelSlots => "radio_channel_slots",
            Self::Contacts => "contacts",
            Self::ContactAvatars => "contact_avatars",
            Self::Channels => "channels",
            Self::MediaBlobs => "media_blobs",
            Self::Messages => "messages",
            Self::MessageRepeats => "message_repeats",
            Self::Reactions => "reactions",
            Self::RoomMemberships => "room_memberships",
            Self::RoomMessages => "room_messages",
            Self::RemoteAdminTargets => "remote_admin_targets",
            Self::SavedTracePaths => "saved_trace_paths",
            Self::TracePathRuns => "trace_path_runs",
            Self::TextRules => "text_rules",
            Self::BlockedChannelSenders => "blocked_channel_senders",
            Self::UserPreferences => "user_preferences",
        }
    }

    pub fn from_table_name(raw: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|k| k.table_name() == raw)
    }
}

pub const SYNC_INFRA_TABLES: &[&str] = &["store_meta", "entity_tombstones", "sync_record_meta"];

pub const WITHOUT_ROWID_TABLES: &[&str] = &[
    "store_meta",
    "radio_regions",
    "radio_key_aliases",
    "radio_channel_slots",
    "radio_wifi_endpoints",
    "entity_tombstones",
    "sync_record_meta",
    "local_radio_state",
    "local_radio_ble_endpoints",
    "local_watchlist_failures",
    "local_room_sync_cursors",
];

macro_rules! staging_devices_cols_ddl {
    () => {
        r#"    radio_id BLOB NOT NULL,
    raw_radio_id BLOB NOT NULL,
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
    last_connected_ms INTEGER NOT NULL,
    last_contact_sync_secs INTEGER NOT NULL,
    pairing_state TEXT NOT NULL DEFAULT 'imported_unpaired',
    ocv_preset TEXT,
    applied_radio_preset_id TEXT,
    custom_ocv_array_string TEXT,
    endpoints_json TEXT NOT NULL DEFAULT '[]',
    known_regions_json TEXT NOT NULL DEFAULT '[]',
    config_updated_at_ms INTEGER NOT NULL DEFAULT 0,
    user_updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! contacts_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),
    public_key BLOB NOT NULL CHECK (LENGTH(public_key) = 32),
    name TEXT NOT NULL,
    type_raw_value INTEGER NOT NULL,
    flags INTEGER NOT NULL,
    out_path_length INTEGER NOT NULL,
    out_path BLOB NOT NULL,
    last_advert_timestamp INTEGER NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    rf_last_modified_secs INTEGER NOT NULL DEFAULT 0,
    last_heard_timestamp INTEGER NOT NULL DEFAULT 0,
    nickname TEXT,
    is_blocked INTEGER NOT NULL,
    is_muted INTEGER NOT NULL DEFAULT 0,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    last_message_date_ms INTEGER,
    unread_count INTEGER NOT NULL DEFAULT 0,
    unread_mention_count INTEGER NOT NULL DEFAULT 0,
    ocv_preset TEXT,
    custom_ocv_array_string TEXT,
    is_my_node INTEGER NOT NULL DEFAULT 0,
    my_node_firmware_version TEXT,
    text_rules_override TEXT CHECK (text_rules_override IS NULL OR text_rules_override IN ('on', 'off')),
    user_updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! staging_contacts_cols_ddl {
    () => {
        r#"    id BLOB NOT NULL,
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
    rf_last_modified_secs INTEGER NOT NULL DEFAULT 0,
    last_heard_timestamp INTEGER NOT NULL DEFAULT 0,
    nickname TEXT,
    is_blocked INTEGER NOT NULL,
    is_muted INTEGER NOT NULL DEFAULT 0,
    is_favorite INTEGER NOT NULL,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    last_message_date_ms INTEGER,
    unread_count INTEGER NOT NULL,
    unread_mention_count INTEGER NOT NULL DEFAULT 0,
    ocv_preset TEXT,
    custom_ocv_array_string TEXT,
    is_my_node INTEGER NOT NULL DEFAULT 0,
    my_node_firmware_version TEXT,
    text_rules_override TEXT CHECK (text_rules_override IS NULL OR text_rules_override IN ('on', 'off')),
    user_updated_at_ms INTEGER NOT NULL DEFAULT 0,
    last_read_sort_date_ms INTEGER,
    last_read_message_id BLOB,
    has_unread_reminder INTEGER NOT NULL DEFAULT 0,
    avatar_image_data BLOB,
    avatar_updated_at_ms INTEGER"#
    };
}

macro_rules! channels_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),\n",
            channels_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    radio_id BLOB NOT NULL,\n",
            channels_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        r#"    name TEXT NOT NULL,
    secret BLOB NOT NULL,
    canonical_secret BLOB NOT NULL,
    kind TEXT NOT NULL DEFAULT 'private' CHECK (kind IN ('public', 'hashtag', 'private')),
    last_message_date_ms INTEGER,
    unread_count INTEGER NOT NULL DEFAULT 0,
    unread_mention_count INTEGER NOT NULL DEFAULT 0,
    notification_level INTEGER NOT NULL DEFAULT 2,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    flood_scope TEXT NOT NULL DEFAULT 'inherit' CHECK (
        flood_scope IN ('inherit', 'unscoped')
        OR (flood_scope LIKE 'named:%' AND LENGTH(flood_scope) > 6)
    ),
    text_rules_override TEXT CHECK (text_rules_override IS NULL OR text_rules_override IN ('on', 'off')),
    user_updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! messages_cols_ddl {
    () => {
        r#"    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),
    contact_id BLOB,
    channel_id BLOB,
    text TEXT NOT NULL,
    timestamp INTEGER NOT NULL,
    created_at_ms INTEGER NOT NULL,
    sort_date_ms INTEGER NOT NULL,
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
    deduplication_key TEXT NOT NULL,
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
    media_sha256 BLOB,
    has_wire_send_time INTEGER NOT NULL DEFAULT 0,
    has_inline_media INTEGER NOT NULL DEFAULT 0,
    searchable_text_override TEXT,
    updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! staging_messages_cols_ddl {
    () => {
        r#"    id BLOB NOT NULL,
    radio_id BLOB NOT NULL,
    contact_id BLOB,
    channel_id BLOB,
    text TEXT NOT NULL,
    timestamp INTEGER NOT NULL,
    created_at_ms INTEGER NOT NULL,
    sort_date_ms INTEGER NOT NULL,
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
    media_sha256 BLOB,
    has_wire_send_time INTEGER NOT NULL DEFAULT 0,
    has_inline_media INTEGER NOT NULL DEFAULT 0,
    searchable_text_override TEXT,
    updated_at_ms INTEGER NOT NULL DEFAULT 0,
    reaction_target_message_id BLOB,
    reaction_sender_name TEXT"#
    };
}

macro_rules! message_repeats_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    message_id BLOB NOT NULL CHECK (LENGTH(message_id) = 16),\n",
            message_repeats_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    message_id BLOB NOT NULL,\n",
            message_repeats_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        r#"    received_at_ms INTEGER NOT NULL,
    path_nodes BLOB NOT NULL,
    path_length INTEGER NOT NULL DEFAULT 0,
    snr REAL,
    rssi INTEGER,
    rx_log_entry_id BLOB"#
    };
}

macro_rules! reactions_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    message_id BLOB NOT NULL CHECK (LENGTH(message_id) = 16),\n",
            reactions_cols_ddl!(@mid),
            "    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),\n",
            reactions_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    message_id BLOB NOT NULL,\n",
            reactions_cols_ddl!(@mid),
            "    radio_id BLOB NOT NULL,\n",
            reactions_cols_ddl!(@tail)
        )
    };
    (@mid) => {
        "    emoji TEXT NOT NULL,\n    sender_name TEXT NOT NULL,\n    message_hash TEXT NOT NULL,\n    raw_text TEXT NOT NULL,\n    received_at_ms INTEGER NOT NULL,\n    contact_id BLOB,\n"
    };
    (@tail) => {
        r#"    status_raw_value INTEGER NOT NULL DEFAULT 0 CHECK (status_raw_value IN (0, 1, 2, 3, 4)),
    failure_seen INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! room_memberships_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),\n    public_key BLOB NOT NULL CHECK (LENGTH(public_key) = 32),\n",
            room_memberships_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    radio_id BLOB NOT NULL,\n    public_key BLOB NOT NULL,\n",
            room_memberships_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        r#"    name TEXT NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    permission_level_raw_value INTEGER NOT NULL CHECK (permission_level_raw_value IN (0, 1, 2)),
    last_connected_ms INTEGER,
    unread_count INTEGER NOT NULL DEFAULT 0,
    notification_level INTEGER NOT NULL DEFAULT 2,
    is_pinned INTEGER NOT NULL DEFAULT 0,
    last_message_date_ms INTEGER,
    text_rules_override TEXT CHECK (text_rules_override IS NULL OR text_rules_override IN ('on', 'off')),
    user_updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! remote_admin_targets_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),\n    public_key BLOB NOT NULL CHECK (LENGTH(public_key) = 32),\n",
            remote_admin_targets_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    radio_id BLOB NOT NULL,\n    public_key BLOB NOT NULL,\n",
            remote_admin_targets_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        r#"    name TEXT NOT NULL,
    role_raw_value INTEGER NOT NULL CHECK (role_raw_value IN (2, 3, 4)),
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    permission_level_raw_value INTEGER NOT NULL CHECK (permission_level_raw_value IN (0, 1, 2)),
    last_connected_ms INTEGER,
    updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! room_messages_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    room_membership_id BLOB NOT NULL CHECK (LENGTH(room_membership_id) = 16),\n",
            room_messages_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    room_membership_id BLOB NOT NULL,\n",
            room_messages_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        r#"    author_kind TEXT NOT NULL CHECK (author_kind IN ('self_local', 'remote')),
    author_key_prefix BLOB,
    author_name TEXT,
    text TEXT NOT NULL,
    timestamp INTEGER NOT NULL,
    created_at_ms INTEGER NOT NULL,
    deduplication_key TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'received',
    ack_code INTEGER,
    round_trip_time INTEGER,
    retry_attempt INTEGER NOT NULL DEFAULT 0,
    max_retry_attempts INTEGER NOT NULL DEFAULT 0,
    failure_seen INTEGER NOT NULL DEFAULT 0,
    has_inline_media INTEGER NOT NULL DEFAULT 0,
    searchable_text_override TEXT,
    updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! saved_trace_paths_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),\n",
            saved_trace_paths_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    radio_id BLOB NOT NULL,\n",
            saved_trace_paths_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        r#"    name TEXT NOT NULL,
    path_bytes BLOB NOT NULL,
    hash_width INTEGER NOT NULL DEFAULT 1 CHECK (hash_width IN (1, 2, 4, 8)),
    is_auto_return INTEGER NOT NULL DEFAULT 0 CHECK (is_auto_return IN (0, 1)),
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL DEFAULT 0"#
    };
}

macro_rules! trace_path_runs_cols_ddl {
    () => {
        concat!(
            "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    saved_path_id BLOB NOT NULL CHECK (LENGTH(saved_path_id) = 16),\n",
            trace_path_runs_cols_ddl!(@tail)
        )
    };
    (staging) => {
        concat!(
            "    id BLOB NOT NULL,\n    saved_path_id BLOB NOT NULL,\n",
            trace_path_runs_cols_ddl!(@tail)
        )
    };
    (@tail) => {
        r#"    run_at_ms INTEGER NOT NULL,
    success INTEGER NOT NULL CHECK (success IN (0, 1)),
    round_trip_ms INTEGER NOT NULL,
    hops_data BLOB NOT NULL,
    end_snr REAL"#
    };
}

macro_rules! blocked_channel_senders_cols_ddl {
    () => {
        "    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),\n    name TEXT NOT NULL,\n    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16),\n    blocked_at_ms INTEGER NOT NULL"
    };
    (staging) => {
        "    id BLOB NOT NULL,\n    name TEXT NOT NULL,\n    radio_id BLOB NOT NULL,\n    blocked_at_ms INTEGER NOT NULL"
    };
}

pub const BACKUP_TABLES_DDL: &str = concat!(
    r#"
CREATE TABLE IF NOT EXISTS store_meta (
    key TEXT PRIMARY KEY NOT NULL,
    value TEXT NOT NULL
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS user_preferences (
    key TEXT PRIMARY KEY NOT NULL,
    value_json TEXT NOT NULL,
    updated_at_ms INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS entity_tombstones (
    entity_kind TEXT NOT NULL,
    entity_id BLOB NOT NULL,
    radio_id BLOB,
    deleted_at_ms INTEGER NOT NULL,
    PRIMARY KEY (entity_kind, entity_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_entity_tombstones_deleted_at ON entity_tombstones(deleted_at_ms);
CREATE INDEX IF NOT EXISTS idx_entity_tombstones_radio_id
    ON entity_tombstones(radio_id) WHERE radio_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS sync_record_meta (
    entity_kind TEXT NOT NULL,
    entity_id BLOB NOT NULL,
    remote_record_name TEXT UNIQUE,
    dirty INTEGER NOT NULL DEFAULT 1 CHECK (dirty IN (0, 1)),
    local_change_seq INTEGER NOT NULL DEFAULT 0,
    remote_change_tag TEXT,
    system_fields BLOB,
    PRIMARY KEY (entity_kind, entity_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_sync_record_meta_dirty
    ON sync_record_meta(entity_kind, local_change_seq) WHERE dirty = 1;

CREATE TABLE IF NOT EXISTS radios (
    radio_id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(radio_id) = 16),
    public_key BLOB UNIQUE NOT NULL CHECK (LENGTH(public_key) = 32),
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
    ocv_preset TEXT,
    applied_radio_preset_id TEXT,
    custom_ocv_array_string TEXT,
    config_updated_at_ms INTEGER NOT NULL DEFAULT 0,
    user_updated_at_ms INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS radio_key_aliases (
    public_key BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(public_key) = 32),
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    recorded_at_ms INTEGER NOT NULL DEFAULT 0
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_radio_key_aliases_radio_id ON radio_key_aliases(radio_id);

CREATE TABLE IF NOT EXISTS radio_wifi_endpoints (
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    host TEXT NOT NULL,
    host_norm TEXT NOT NULL,
    port INTEGER NOT NULL CHECK (port BETWEEN 0 AND 65535),
    display_name TEXT,
    sort_order INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (radio_id, host_norm, port)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS radio_regions (
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (radio_id, name)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS contacts (
"#,
    contacts_cols_ddl!(),
    r#",
    last_read_sort_date_ms INTEGER,
    last_read_message_id BLOB,
    has_unread_reminder INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, public_key)
);

CREATE TABLE IF NOT EXISTS contact_avatars (
    public_key BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(public_key) = 32),
    image_sha256 BLOB NOT NULL CHECK (LENGTH(image_sha256) = 32),
    updated_at_ms INTEGER NOT NULL,
    image_data BLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS channels (
"#,
    channels_cols_ddl!(),
    r#",
    last_read_sort_date_ms INTEGER,
    last_read_message_id BLOB,
    has_unread_reminder INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, canonical_secret)
);

CREATE TABLE IF NOT EXISTS radio_channel_slots (
    radio_id BLOB NOT NULL CHECK (LENGTH(radio_id) = 16) REFERENCES radios(radio_id) ON DELETE CASCADE,
    slot_index INTEGER NOT NULL CHECK (slot_index BETWEEN 0 AND 255),
    channel_id BLOB NOT NULL CHECK (LENGTH(channel_id) = 16) REFERENCES channels(id) ON DELETE CASCADE,
    updated_at_ms INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (radio_id, slot_index)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_radio_channel_slots_channel_id
    ON radio_channel_slots(channel_id);

CREATE TABLE IF NOT EXISTS media_blobs (
    sha256 BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(sha256) = 32),
    media_kind TEXT NOT NULL CHECK (media_kind IN ('mco_image', 'mesh_seq')),
    byte_len INTEGER NOT NULL CHECK (byte_len >= 0),
    created_at_ms INTEGER NOT NULL,
    data BLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS messages (
    admitted_seq INTEGER NOT NULL,
"#,
    messages_cols_ddl!(),
    r#",
    searchable_text TEXT GENERATED ALWAYS AS (COALESCE(searchable_text_override, text, '')) VIRTUAL,
    CHECK (NOT (contact_id IS NOT NULL AND channel_id IS NOT NULL)),
    CHECK (
        (direction_raw_value = 0 AND status = 'received')
        OR (direction_raw_value = 1 AND channel_id IS NULL AND contact_id IS NOT NULL AND status IN ('pending', 'sent', 'delivered', 'failed'))
        OR (direction_raw_value = 1 AND channel_id IS NOT NULL AND contact_id IS NULL AND status IN ('pending', 'sent', 'failed'))
    ),
    UNIQUE (radio_id, deduplication_key),
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    FOREIGN KEY (contact_id) REFERENCES contacts(id) ON DELETE CASCADE,
    FOREIGN KEY (channel_id) REFERENCES channels(id) ON DELETE CASCADE,
    FOREIGN KEY (media_sha256) REFERENCES media_blobs(sha256)
);

CREATE TABLE IF NOT EXISTS message_repeats (
"#,
    message_repeats_cols_ddl!(),
    r#",
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    FOREIGN KEY (rx_log_entry_id) REFERENCES local_rx_log_entries(id) ON DELETE SET NULL
);

CREATE TABLE IF NOT EXISTS reactions (
"#,
    reactions_cols_ddl!(),
    r#",
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    FOREIGN KEY (contact_id) REFERENCES contacts(id) ON DELETE CASCADE,
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (message_id, sender_name, emoji)
);

CREATE TABLE IF NOT EXISTS room_memberships (
"#,
    room_memberships_cols_ddl!(),
    r#",
    last_read_sort_date_ms INTEGER,
    last_read_message_id BLOB,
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
    UNIQUE (room_membership_id, deduplication_key),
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

CREATE TABLE IF NOT EXISTS text_rules (
    id BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(id) = 16),
    phrase TEXT NOT NULL,
    look_in TEXT NOT NULL CHECK (look_in IN ('message', 'sender', 'message_or_sender')),
    match_kind TEXT NOT NULL CHECK (match_kind IN ('contains', 'whole_field')),
    sort_order INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_text_rules_sort_order ON text_rules(sort_order, id);

CREATE TABLE IF NOT EXISTS blocked_channel_senders (
"#,
    blocked_channel_senders_cols_ddl!(),
    r#",
    FOREIGN KEY (radio_id) REFERENCES radios(radio_id) ON DELETE CASCADE,
    UNIQUE (radio_id, name)
);
"#
);

pub(crate) const STAGING_TABLES_DDL: &str = concat!(
    "PRAGMA journal_mode = OFF; PRAGMA synchronous = OFF; PRAGMA foreign_keys = OFF;\n",
    "CREATE TABLE devices (\n",
    staging_devices_cols_ddl!(),
    "\n);\nCREATE TABLE radio_key_aliases (\n",
    "    public_key BLOB NOT NULL,\n    radio_id BLOB NOT NULL,\n    recorded_at_ms INTEGER NOT NULL DEFAULT 0\n",
    ");\nCREATE TABLE radio_wifi_endpoints (\n",
    "    radio_id BLOB NOT NULL,\n    host TEXT NOT NULL,\n    host_norm TEXT NOT NULL,\n    port INTEGER NOT NULL,\n    display_name TEXT,\n    sort_order INTEGER NOT NULL DEFAULT 0,\n    updated_at_ms INTEGER NOT NULL DEFAULT 0\n",
    ");\nCREATE TABLE radio_channel_slots (\n",
    "    radio_id BLOB NOT NULL,\n    slot_index INTEGER NOT NULL,\n    channel_id BLOB NOT NULL,\n    updated_at_ms INTEGER NOT NULL DEFAULT 0\n",
    ");\nCREATE TABLE media_blobs (\n",
    "    sha256 BLOB PRIMARY KEY NOT NULL CHECK (LENGTH(sha256) = 32),\n    media_kind TEXT NOT NULL CHECK (media_kind IN ('mco_image', 'mesh_seq')),\n    byte_len INTEGER NOT NULL CHECK (byte_len >= 0),\n    created_at_ms INTEGER NOT NULL,\n    data BLOB NOT NULL\n",
    ");\nCREATE TABLE text_rules (\n",
    "    id BLOB NOT NULL,\n    phrase TEXT NOT NULL,\n    look_in TEXT NOT NULL,\n    match_kind TEXT NOT NULL,\n    sort_order INTEGER NOT NULL,\n    updated_at_ms INTEGER NOT NULL DEFAULT 0\n",
    ");\nCREATE TABLE user_preferences (\n",
    "    key TEXT NOT NULL,\n    value_json TEXT NOT NULL,\n    updated_at_ms INTEGER NOT NULL DEFAULT 0\n",
    ");\nCREATE TABLE contacts (\n",
    staging_contacts_cols_ddl!(),
    "\n);\nCREATE TABLE channels (\n",
    channels_cols_ddl!(staging),
    ",\n    last_read_sort_date_ms INTEGER,\n    last_read_message_id BLOB,\n    has_unread_reminder INTEGER NOT NULL DEFAULT 0,\n    raw_radio_id BLOB NOT NULL,\n    is_enabled INTEGER NOT NULL DEFAULT 1,\n    legacy_channel_index INTEGER,\n    UNIQUE (raw_radio_id, legacy_channel_index)\n);\nCREATE TABLE messages (\n",
    staging_messages_cols_ddl!(),
    ",\n    is_read INTEGER,\n    legacy_channel_index INTEGER,\n    raw_radio_id BLOB NOT NULL,\n    CHECK (\n        (direction_raw_value = 0 AND status = 'received')\n        OR (direction_raw_value = 1 AND channel_id IS NULL AND legacy_channel_index IS NULL AND status IN ('pending', 'sent', 'delivered', 'failed'))\n        OR (direction_raw_value = 1 AND (channel_id IS NOT NULL OR legacy_channel_index IS NOT NULL) AND status IN ('pending', 'sent', 'failed'))\n    )\n);\nCREATE TABLE message_repeats (\n",
    message_repeats_cols_ddl!(staging),
    "\n);\nCREATE TABLE reactions (\n",
    reactions_cols_ddl!(staging),
    ",\n    legacy_channel_index INTEGER\n);\nCREATE TABLE room_memberships (\n",
    room_memberships_cols_ddl!(staging),
    ",\n    last_read_sort_date_ms INTEGER,\n    last_read_message_id BLOB,\n    has_unread_reminder INTEGER NOT NULL DEFAULT 0,\n    last_sync_timestamp_secs INTEGER NOT NULL DEFAULT 0\n);\nCREATE TABLE remote_admin_targets (\n",
    remote_admin_targets_cols_ddl!(staging),
    "\n);\nCREATE TABLE room_messages (\n",
    room_messages_cols_ddl!(staging),
    ",\n    CHECK (\n        (author_kind = 'self_local' AND author_key_prefix IS NULL AND author_name IS NULL AND status IN ('pending', 'sent', 'failed'))\n        OR (author_kind = 'remote' AND (author_key_prefix IS NULL OR (LENGTH(author_key_prefix) = 4 AND author_key_prefix != X'00000000')) AND status = 'received')\n    )\n);\nCREATE TABLE saved_trace_paths (\n",
    saved_trace_paths_cols_ddl!(staging),
    "\n);\nCREATE TABLE trace_path_runs (\n",
    trace_path_runs_cols_ddl!(staging),
    "\n);\nCREATE TABLE blocked_channel_senders (\n",
    blocked_channel_senders_cols_ddl!(staging),
    "\n);\nCREATE TABLE node_status_snapshots (\n",
    node_status_snapshots_cols_ddl!(staging),
    "\n);\nCREATE TABLE discovered_nodes (\n",
    discovered_nodes_cols_ddl!(staging),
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::db::schema_local::LOCAL_TABLES;
    use std::collections::BTreeSet;

    #[test]
    fn sqlite_master_enforces_closed_sync_boundary_without_rowid_allowlist_and_integer_ms_timestamps()
     {
        let mut conn = Connection::open_in_memory().unwrap();
        conn.execute_batch("PRAGMA foreign_keys = ON;").unwrap();
        migrate_schema(&mut conn).unwrap();

        assert!(
            LOCAL_TABLES.iter().all(|t| t.starts_with("local_")),
            "every installation-local table must start with local_"
        );

        let sync_set: BTreeSet<&str> = SyncEntityKind::ALL_TABLES.into_iter().collect();
        let local_set: BTreeSet<&str> = LOCAL_TABLES.iter().copied().collect();
        let infra_set: BTreeSet<&str> = SYNC_INFRA_TABLES.iter().copied().collect();
        let allow_without_rowid: BTreeSet<&str> = WITHOUT_ROWID_TABLES.iter().copied().collect();

        assert_eq!(sync_set.len(), SyncEntityKind::ALL_TABLES.len());
        assert_eq!(local_set.len(), LOCAL_TABLES.len());
        assert_eq!(infra_set.len(), SYNC_INFRA_TABLES.len());
        assert_eq!(allow_without_rowid.len(), 11);
        assert!(sync_set.is_disjoint(&local_set));
        assert!(sync_set.is_disjoint(&infra_set));
        assert!(local_set.is_disjoint(&infra_set));

        let mut stmt = conn
            .prepare(
                "SELECT name, COALESCE(sql, '') FROM sqlite_master
                 WHERE type = 'table' AND name NOT LIKE 'sqlite_%'
                 ORDER BY name ASC;",
            )
            .unwrap();
        let rows: Vec<(String, String)> = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))
            .unwrap()
            .collect::<Result<Vec<_>, _>>()
            .unwrap();

        let mut seen_non_fts = BTreeSet::new();
        let mut actual_without_rowid = BTreeSet::new();
        let allowed_real_cols: BTreeSet<&str> = [
            "latitude",
            "longitude",
            "altitude",
            "snr",
            "last_snr",
            "end_snr",
        ]
        .into_iter()
        .collect();

        for (name, sql) in &rows {
            let is_fts = name.starts_with("messages_fts") || name.starts_with("room_messages_fts");
            let in_sync = sync_set.contains(name.as_str());
            let in_local = local_set.contains(name.as_str());
            let in_infra = infra_set.contains(name.as_str());
            let membership_count = usize::from(is_fts)
                + usize::from(in_sync)
                + usize::from(in_local)
                + usize::from(in_infra);
            assert_eq!(
                membership_count, 1,
                "table {name} must belong to exactly one closed boundary set"
            );
            if !is_fts {
                seen_non_fts.insert(name.clone());
                if sql.to_ascii_uppercase().contains("WITHOUT ROWID") {
                    actual_without_rowid.insert(name.as_str());
                }
            }

            if !is_fts {
                let mut col_stmt = conn
                    .prepare(&format!("PRAGMA table_info(\"{name}\");"))
                    .unwrap();
                let cols: Vec<(String, String)> = col_stmt
                    .query_map([], |r| Ok((r.get(1)?, r.get(2)?)))
                    .unwrap()
                    .collect::<Result<Vec<_>, _>>()
                    .unwrap();
                for (col_name, col_type) in cols {
                    if col_type.eq_ignore_ascii_case("REAL") {
                        assert!(
                            allowed_real_cols.contains(col_name.as_str()),
                            "unexpected REAL column {name}.{col_name} (all host timestamps must be INTEGER *_ms)"
                        );
                    }
                    assert!(
                        !(name == "channels" && col_name == "is_enabled"),
                        "vestigial channels.is_enabled must be dropped"
                    );
                }
            }
        }

        let expected_non_fts: BTreeSet<String> = sync_set
            .iter()
            .chain(local_set.iter())
            .chain(infra_set.iter())
            .map(|s| (*s).to_owned())
            .collect();
        assert_eq!(seen_non_fts, expected_non_fts);
        assert_eq!(
            actual_without_rowid, allow_without_rowid,
            "WITHOUT ROWID must apply only to the exact 11 allowlisted tables"
        );
        assert!(!actual_without_rowid.contains("messages"));
        assert!(!actual_without_rowid.contains("room_messages"));
    }
}
