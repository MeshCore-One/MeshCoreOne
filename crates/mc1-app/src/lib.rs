#![cfg_attr(not(feature = "uniffi"), forbid(unsafe_code))]

#[cfg(feature = "uniffi")]
uniffi::setup_scaffolding!();

#[cfg(feature = "uniffi")]
mod uniffi_types {
    use crate::link_types::WriteId;
    use crate::types::{DirtyScopes, SecretString};
    use crate::watchlist_directory::WatchlistFailureRecord;
    use mc1_codecs::ChannelSlotIndex;
    use mc1_store::codec::uuid_v4::UuidBytes;
    use mc1_store::store::{RxLogEntryDto, WatchlistFailureEntry};
    use std::collections::{BTreeMap, BTreeSet};
    use zeroize::{Zeroize, Zeroizing};

    type AppUuidBytes = [u8; 16];
    type AppPublicKeyPrefix6 = [u8; 6];
    type ZeroizingBytes = Zeroizing<Vec<u8>>;
    type AppCount = usize;
    type ChannelSlotSet = BTreeSet<ChannelSlotIndex>;
    type WatchlistFailureMap = BTreeMap<UuidBytes, WatchlistFailureRecord>;
    type BoxedRxLogEntry = Box<RxLogEntryDto>;

    fn try_fixed<const N: usize>(bytes: Vec<u8>, label: &str) -> uniffi::Result<[u8; N]> {
        let len = bytes.len();
        bytes
            .try_into()
            .map_err(|_| uniffi::deps::anyhow::anyhow!("{label} must be {N} bytes, got {len}"))
    }

    uniffi::custom_type!(AppUuidBytes, Vec<u8>, {
        remote,
        lower: |v| v.to_vec(),
        try_lift: |v| try_fixed::<16>(v, "AppUuidBytes"),
    });
    uniffi::custom_type!(AppPublicKeyPrefix6, Vec<u8>, {
        remote,
        lower: |v| v.to_vec(),
        try_lift: |v| try_fixed::<6>(v, "AppPublicKeyPrefix6"),
    });
    uniffi::custom_type!(SecretString, Vec<u8>, {
        lower: |s| s.as_str().as_bytes().to_vec(),
        try_lift: |bytes| {
            String::from_utf8(bytes)
                .map(SecretString::new)
                .map_err(|err| {
                    err.into_bytes().zeroize();
                    uniffi::deps::anyhow::anyhow!("SecretString must be valid UTF-8")
                })
        },
    });
    uniffi::custom_type!(ZeroizingBytes, Vec<u8>, {
        remote,
        lower: |v| {
            let mut v = v;
            std::mem::take(&mut *v)
        },
        try_lift: |v| Ok(Zeroizing::new(v)),
    });
    uniffi::custom_type!(DirtyScopes, u8, {
        lower: |d| d.bits(),
        try_lift: |b| Ok(DirtyScopes::from_bits(b)),
    });
    uniffi::custom_type!(WriteId, u64, {
        lower: |w| w.0,
        try_lift: |w| Ok(WriteId(w)),
    });
    uniffi::custom_type!(AppCount, u32, {
        remote,
        lower: |n| u32::try_from(n).unwrap_or(u32::MAX),
        try_lift: |n| Ok(n as usize),
    });
    uniffi::custom_type!(ChannelSlotSet, Vec<u8>, {
        remote,
        lower: |s| s.into_iter().map(|c| c.0).collect(),
        try_lift: |v| Ok(v.into_iter().map(ChannelSlotIndex).collect()),
    });
    uniffi::custom_type!(WatchlistFailureMap, Vec<WatchlistFailureEntry>, {
        remote,
        lower: |m| {
            m.into_iter()
                .map(|(contact_id, rec)| WatchlistFailureEntry {
                    contact_id,
                    kind: rec.kind,
                    failed_at_unix: rec.failed_at_unix,
                })
                .collect()
        },
        try_lift: |v| {
            Ok(v.into_iter()
                .map(|e| {
                    (
                        e.contact_id,
                        WatchlistFailureRecord {
                            kind: e.kind,
                            failed_at_unix: e.failed_at_unix,
                        },
                    )
                })
                .collect())
        },
    });
    uniffi::custom_type!(BoxedRxLogEntry, RxLogEntryDto, {
        remote,
        lower: |b| *b,
        try_lift: |e| Ok(Box::new(e)),
    });
}

pub mod cli;
pub mod connection;
pub mod contact_mutations;
pub mod engine;
pub mod error;
pub mod identity;
mod link_dispatch;
pub mod link_types;
pub mod live_discovery;
pub mod node_config;
pub mod node_config_planner;
pub mod radio_cli;
pub mod radio_erase;
pub mod radio_link;
pub mod radio_presets;
pub mod radio_timezone;
pub mod radio_wifi;
pub mod region_discovery;
pub mod remote_admin;
pub mod remote_cli;
pub mod remote_login;
pub mod remote_ops;
pub mod remote_parsers;
pub mod remote_timeout;
pub mod room_server;
pub mod rx_log;
pub mod secret_store;
pub mod send_channel;
pub mod send_dm;
pub mod send_queue;
pub mod settings;
pub mod sync;
pub mod sync_channels;
pub mod sync_contacts;
pub mod sync_inbound;
pub mod sync_inbound_extras;
pub mod sync_messages;
pub mod types;
pub mod watchlist;
pub mod watchlist_directory;

pub use cli::{
    CliCompletionTarget, CliLocalCommand, CliLocalKey, CliLocalParseError, CliLocalParseResult,
    CliLocalUsage, RADIO_CLI_GET_ONLY_KEYS, RADIO_CLI_GET_SET_KEYS, RADIO_CLI_SET_ONLY_KEYS,
    cli_apply_completion, cli_completions, cli_should_send_radio_cli, parse_cli_local_command,
};
pub use contact_mutations::ContactMutationAction;
pub use engine::{ActiveConnection, AppEngine};
pub use error::{AppEngineError, OpError, StepError};
pub use link_types::{MeshRequestPriority, SessionError, WriteError, WriteId};
pub use mc1_store::{LogRedaction, mc1_log};
pub use node_config_planner::{
    ChannelWrite, ConfigImportPreview, ConfigImportStep, ConfigSections, CoordinateField,
    DeviceChannelSlot, ImportAction, NodeConfig, NodeConfigChannel, NodeConfigContact,
    NodeConfigOtherSettings, NodeConfigPositionSettings, NodeConfigRadioSettings, RadioField,
    build_contact_config, build_other_settings, build_radio_settings, plan_channel_writes,
    plan_config_import,
};
pub use radio_cli::{
    RADIO_TIMEZONE_MAX_HOURS, RADIO_TIMEZONE_MAX_QUARTER_HOURS, RADIO_TIMEZONE_MIN_HOURS,
    RADIO_TIMEZONE_MIN_QUARTER_HOURS, RADIO_TIMEZONE_QUARTERS_PER_HOUR,
    RADIO_TIMEZONE_SECONDS_PER_HOUR, RADIO_TIMEZONE_SECONDS_PER_QUARTER_HOUR, RadioCliKey,
    WIFI_MAX_PASSWORD_BYTES, WIFI_MAX_SSID_BYTES, WIFI_MIN_SSID_BYTES, is_representable_wifi_text,
    is_secret_cli_command, parse_radio_cli_get_reply, strip_cli_prefix_validated,
    strip_trailing_line_endings, timezone_cli_value, valid_timezone_offset_quarter_hours,
    validate_radio_cli_write, validate_wifi_credentials,
};
pub use radio_link::{
    CommandHandle, CommandOutput, ContactFetchResult, RadioLinkConfig, RouteRepairPolicy,
};
pub use radio_presets::{
    AU_SUBDIVISIONS, CA_SUBDIVISIONS, COUNTRY_CONTINENTS, CountryCatalogEntry, CountryContinent,
    CountrySubdivisionEntry, DEFAULT_RECOMMENDATION_PRIORITY, FAVORITE_RECOMMENDATION_PRIORITY,
    PresetAvailability, RADIO_BANDWIDTH_MAX_HZ, RADIO_BANDWIDTH_MIN_HZ, RADIO_CODING_RATE_MAX,
    RADIO_CODING_RATE_MIN, RADIO_FREQUENCY_MAX_KHZ, RADIO_FREQUENCY_MIN_KHZ, RADIO_PRESETS,
    RADIO_SPREADING_FACTOR_MAX, RADIO_SPREADING_FACTOR_MIN, RADIO_TX_POWER_FLOOR,
    REPEAT_RADIO_PRESETS, RadioParamLimits, RadioPresetAvailability, RadioPresetCatalog,
    RadioPresetEntry, RadioPresetSpec, RadioRegion, STANDARD_BANDWIDTHS_HZ, SubdivisionSpec,
    US_COUNTIES, US_SUBDIVISIONS, is_valid_repeat_frequency, match_county, match_subdivision,
    radio_preset_catalog, reconcile_catalog_preset_id, validate_radio_params,
};
pub use radio_wifi::{
    RadioWiFiCredentials, RadioWiFiStatus, WIFI_CONNECTED_STATUS, WIFI_DISABLED_VALUE,
    WIFI_ENABLED_VALUE,
};
pub use region_discovery::{
    AD_HOC_REGION_MIN_FIRMWARE_VERSION, ANON_RATE_LIMIT_MAX, ANON_RATE_LIMIT_WINDOW_MS,
    DISCOVER_RATE_LIMIT_MAX, DISCOVER_RATE_LIMIT_WINDOW_MS, DISCOVER_REPEATERS_FILTER,
    REGION_DISCOVERY_LISTEN_MS, RegionDiscoveryOutcome, firmware_version_at_least,
    supports_ad_hoc_repeater_request,
};
pub use remote_admin::{BinaryQueryRequest, MAX_NEIGHBOUR_PAGES, NEIGHBOUR_PAGE_SIZE};
pub use remote_login::LoginPasswordPersistence;
pub use remote_parsers::{
    NoReplyCommandKind, SensorSetting, SensorSettingsPage, classify_no_reply_command,
    is_admin_password_change_command, is_password_change_successful, parse_sensor_settings_page,
    resolve_permission_level, rewrite_remote_cli_command, strip_leading_cli_spaces,
    validate_remote_password_length, validate_sensor_command, validate_sensor_setting_reply,
};
pub use remote_timeout::{
    ACK_TIMEOUT_HEADROOM_DEN, ACK_TIMEOUT_HEADROOM_NUM, CLI_REPLY_DELAY_MILLIS,
    DEFAULT_CLI_TIMEOUT_MS, FIRE_AND_FORGET_CLI_MS, LOGIN_DIRECT_FLOOR_MS, LOGIN_FLOOD_FLOOR_MS,
    RECIPROCAL_PATH_SETTLE_DELAY_MS, REQUEST_DIRECT_FLOOR_MS, REQUEST_FLOOD_FLOOR_MS,
    cli_timeout_ms, login_timeout_ms, mesh_retransmit_wait_ms, suggested_ack_timeout_ms,
};
pub use room_server::{
    ROOM_FALLBACK_SEND_ATTEMPTS, ROOM_INITIAL_SEND_ATTEMPTS, ROOM_KEEP_ALIVE_INTERVAL_MS,
    ROOM_MAX_POST_TEXT_LEN, ROOM_TOTAL_SEND_ATTEMPTS, ROOM_VIEW_ENTRY_POKE_COOLDOWN_MS,
    next_monotonic_room_wire_timestamp, prepare_room_post_text,
};
pub use secret_store::{
    LoginPasswordSource, NoopSecretStore, RemoteOpId, SecretStore, SecretStoreError,
};
pub use send_dm::dm_ack_timeout_ms;
pub use settings::{
    COORDINATE_SCALE_E6, DeviceGpsState, LATITUDE_MAX_DEG, LATITUDE_MIN_DEG, LONGITUDE_MAX_DEG,
    LONGITUDE_MIN_DEG, RadioCommandOutput, SettingsCommand, SettingsOutput, SimpleRadioOp,
    scaled_coordinate_e6, scaled_latitude_e6, scaled_longitude_e6,
    truncate_default_flood_scope_name, truncate_node_name,
};
pub use sync_channels::is_channel_configured;
pub use sync_contacts::{classify_contact_watermark, incremental_since};
pub use sync_inbound::{
    adjust_inbound_timestamp, contains_self_mention, parse_channel_sender_and_body,
};
pub use sync_messages::extract_trace_snr;
pub use types::{
    AccessListEntry, AdoptedContactMessages, AdvertContactSyncOutcome, CLOCK_SYNC_COOLDOWN_MS,
    ConnectionPhase, ContactWatermarkKind, DecodedTelemetry, DirtyScopes, DmSendBudget,
    EngineClock, EngineConnectionState, EngineEffect, EngineInput, IdentityReceiptFailure,
    OpCompletion, OtherParamsIntent, PairingOutcome, PrivateKeyBytes, PushEvent,
    RADIO_ERASE_REBOOT_GRACE_MS, RESYNC_MAX_RETRY_ATTEMPTS, RESYNC_RETRY_INTERVAL_MS,
    RemoteAdminOutput, RemoteLoginOutcome, RemoteNeighboursResult, SecretString, SyncPhaseStatus,
    SyncResult, TransportDirective, WriteOutcome,
};
pub use watchlist_directory::{
    OWNER_INFO_MIN_FIRMWARE_LEVEL, WATCHLIST_OWNER_INFO_TTL_SECS, WATCHLIST_SELF_TELEMETRY_CHANNEL,
    WatchlistFailureEntry, WatchlistFailureKind, WatchlistFailureRecord, WatchlistPartialMissing,
    WatchlistPhase, WatchlistRefreshScope, WatchlistTargetOutcome, cmp_watchlist_refresh_order,
    is_watchlist_eligible, select_watchlist_targets, watchlist_display_name,
};
