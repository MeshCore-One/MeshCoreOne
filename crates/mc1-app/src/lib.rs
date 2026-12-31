#![cfg_attr(not(feature = "uniffi"), forbid(unsafe_code))]

#[cfg(feature = "uniffi")]
uniffi::setup_scaffolding!();

#[cfg(feature = "uniffi")]
mod uniffi_types {
    use crate::link_types::WriteId;
    use crate::types::{DirtyScopes, SecretString};
    use mc1_codecs::ChannelSlotIndex;
    use mc1_codecs::uniffi_meshcore::MeshAckCode4;
    use mc1_store::uniffi_legacy::RxLogEntryDto;
    use meshcore::{
        BatteryInfo, BatteryStorage, ContactType, DiscoverResponse, Neighbour, RoutingHashWidth,
        TelemetryResponse, TraceHopEntry, TraceInfo,
        lpp::{LppDataPoint, LppSensorType, LppValue},
    };
    use std::collections::BTreeSet;
    use zeroize::{Zeroize, Zeroizing};

    uniffi::use_remote_type!(mc1_codecs::MeshAckCode4);
    uniffi::use_remote_type!(mc1_codecs::ContactType);
    uniffi::use_remote_type!(mc1_codecs::RoutingHashWidth);
    uniffi::use_remote_type!(mc1_codecs::TraceHopEntry);
    uniffi::use_remote_type!(mc1_codecs::TraceInfo);
    uniffi::use_remote_type!(mc1_codecs::LppSensorType);
    uniffi::use_remote_type!(mc1_codecs::LppValue);
    uniffi::use_remote_type!(mc1_codecs::LppDataPoint);
    uniffi::use_remote_type!(mc1_codecs::BatteryStorage);
    uniffi::use_remote_type!(mc1_codecs::BatteryInfo);
    uniffi::use_remote_type!(mc1_codecs::TelemetryResponse);
    uniffi::use_remote_type!(mc1_codecs::Neighbour);
    uniffi::use_remote_type!(mc1_codecs::DiscoverResponse);

    type AppUuidBytes = [u8; 16];
    type AppPublicKeyPrefix6 = [u8; 6];
    type ZeroizingBytes = Zeroizing<Vec<u8>>;
    type AppCount = usize;
    type ChannelSlotSet = BTreeSet<ChannelSlotIndex>;
    type BoxedRxLogEntry = Box<mc1_store::store::RxLogEntryDto>;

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
    uniffi::custom_type!(BoxedRxLogEntry, RxLogEntryDto, {
        remote,
        lower: |b| RxLogEntryDto::from(*b),
        try_lift: |e| {
            let received_at_ms =
                mc1_store::codec::uuid_v5::secs_f64_to_ms(e.received_at, "received_at")?;
            Ok(Box::new(mc1_store::store::RxLogEntryDto {
                id: e.id,
                radio_id: e.radio_id,
                received_at_ms,
                snr: e.snr,
                rssi: e.rssi,
                route_type: e.route_type,
                payload_type: e.payload_type,
                payload_version: e.payload_version,
                transport_code: e.transport_code,
                path_length: e.path_length,
                path_nodes: e.path_nodes,
                packet_payload: e.packet_payload,
                raw_payload: e.raw_payload,
                packet_hash: e.packet_hash,
                channel_id: e.channel_id,
                channel_name: e.channel_name,
                decrypt_status: e.decrypt_status,
                from_contact_name: e.from_contact_name,
                to_contact_name: e.to_contact_name,
                sender_timestamp: e.sender_timestamp,
                region_scope: e.region_scope,
                region_scope_matches: e.region_scope_matches,
                payload_type_bits: e.payload_type_bits,
                decoded_text: e.decoded_text,
                datagram_data_type: e.datagram_data_type,
                datagram_data: e.datagram_data,
                summary: e.summary,
            }))
        },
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

pub use cli::{
    CliCompletionTarget, CliLocalCommand, CliLocalKey, CliLocalParseError, CliLocalParseResult,
    CliLocalUsage, RADIO_CLI_GET_ONLY_KEYS, RADIO_CLI_GET_SET_KEYS, RADIO_CLI_SET_ONLY_KEYS,
    cli_apply_completion, cli_completions, cli_should_send_radio_cli, parse_cli_local_command,
};
pub use contact_mutations::{ContactLocalFieldsUpdate, ContactMutationAction, ContactOcvConfig};
pub use engine::{ActiveConnection, AppEngine, EstablishedRadioSession, TransportLink};
pub use error::{AppEngineError, OpError, StepError};
pub use link_types::{MeshRequestPriority, SessionError, WriteError, WriteId};
pub use mc1_codecs::{
    ChannelSenderDisplayName, MAX_CHANNEL_SENDER_DISPLAY_NAME_GRAPHEMES,
    channel_sender_display_names_match, normalize_channel_sender_display_name,
};
pub use mc1_store::{log_redaction, mc1_log};
pub use meshcore::{OutboundRoute, PacketPath, RoutingHashWidth, TraceHashWidth, TraceHopEntry};
pub use node_config_planner::{
    ConfigImportPlanOptions, ConfigImportPreview, ConfigImportStep, ConfigSections,
    CoordinateField, ImportAction, NodeConfig, NodeConfigAutoAddSettings, NodeConfigChannel,
    NodeConfigContact, NodeConfigOtherSettings, NodeConfigPositionSettings,
    NodeConfigRadioSettings, NodeConfigTuningParams, RadioField, build_contact_config,
    build_contact_config_with_nickname, build_contacts_for_export,
    build_contacts_for_export_with_nicknames, build_other_settings, build_radio_settings,
    plan_channel_writes, plan_config_import, plan_config_import_with_options,
};
pub use radio_cli::{
    RadioCliKey, is_secret_cli_command, parse_radio_cli_get_reply, strip_trailing_line_endings,
    validate_radio_cli_write,
};
pub use radio_link::{
    CommandHandle, CommandOutput, ContactFetchResult, RadioLinkConfig, RouteRepairPolicy,
    next_monotonic_room_wire_timestamp,
};
pub use radio_presets::{
    AU_SUBDIVISIONS, CA_SUBDIVISIONS, COUNTRY_CONTINENTS, CountryCatalogEntry,
    CountrySubdivisionEntry, DEFAULT_RECOMMENDATION_PRIORITY, FAVORITE_RECOMMENDATION_PRIORITY,
    PresetAvailability, RADIO_BANDWIDTH_MAX_HZ, RADIO_BANDWIDTH_MIN_HZ, RADIO_CODING_RATE_MAX,
    RADIO_CODING_RATE_MIN, RADIO_FREQUENCY_MAX_KHZ, RADIO_FREQUENCY_MIN_KHZ, RADIO_PRESETS,
    RADIO_SPREADING_FACTOR_MAX, RADIO_SPREADING_FACTOR_MIN, RADIO_TX_POWER_FLOOR,
    REPEAT_RADIO_PRESETS, RadioParamLimits, RadioPresetCatalog, RadioPresetEntry, RadioPresetSpec,
    RadioRegion, STANDARD_BANDWIDTHS_HZ, SubdivisionSpec, US_COUNTIES, US_SUBDIVISIONS,
    is_valid_repeat_frequency, is_valid_repeat_frequency_with_ranges, match_county,
    match_subdivision, radio_preset_catalog, reconcile_catalog_preset_id, validate_radio_params,
};
pub use radio_timezone::{
    RADIO_TIMEZONE_MAX_HOURS, RADIO_TIMEZONE_MAX_QUARTER_HOURS, RADIO_TIMEZONE_MIN_HOURS,
    RADIO_TIMEZONE_MIN_QUARTER_HOURS, RADIO_TIMEZONE_QUARTERS_PER_HOUR,
    RADIO_TIMEZONE_SECONDS_PER_QUARTER_HOUR, timezone_cli_value,
    valid_timezone_offset_quarter_hours,
};
pub use radio_wifi::{
    RadioWiFiCredentials, RadioWiFiStatus, WIFI_CONNECTED_STATUS, WIFI_DISABLED_VALUE,
    WIFI_ENABLED_VALUE, WIFI_MAX_PASSWORD_BYTES, WIFI_MAX_SSID_BYTES, WIFI_MIN_SSID_BYTES,
    WiFiCredentialsError, is_representable_wifi_text, validate_wifi_credentials,
    validate_wifi_credentials_detail,
};
pub use region_discovery::{
    AD_HOC_REGION_MIN_FIRMWARE_VERSION, ANON_RATE_LIMIT_MAX, ANON_RATE_LIMIT_WINDOW_MS,
    DISCOVER_RATE_LIMIT_MAX, DISCOVER_RATE_LIMIT_WINDOW_MS, DISCOVER_REPEATERS_FILTER,
    REGION_DISCOVERY_LISTEN_MS, RegionDiscoveryOutcome, firmware_version_at_least,
    supports_ad_hoc_repeater_request,
};
pub use remote_admin::{
    BinaryQueryRequest, MAX_NEIGHBOUR_PAGES, NEIGHBOUR_PAGE_SIZE, REPEATER_NEIGHBOUR_BUFFER_BYTES,
    max_neighbours_per_page,
};
pub use remote_login::LoginPasswordPersistence;
pub use remote_parsers::{
    ADVERT_INTERVAL_MAX_MINUTES, ADVERT_INTERVAL_MIN_MINUTES, ClockSyncOutcome,
    FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES, FIRMWARE_REGION_NULL_TOKEN, FLOOD_INTERVAL_MAX_HOURS,
    FLOOD_INTERVAL_MIN_HOURS, FLOOD_MAX_HOPS_MAX, FLOOD_MAX_HOPS_MIN, MAX_REGION_NAME_BYTES,
    MAX_SENSOR_SETTINGS_PAGES, NoReplyCommandKind, OWNER_INFO_MAX_LENGTH, ParsedDefaultScope,
    REGION_FETCH_CLI_TIMEOUT_MS, RegionMutationOutcome, RegionRemoveOutcome, RemoteAdvertOutcome,
    RemoteBehaviorValidation, RemoteClockReading, RemoteIdentityValidation,
    RemoteNodeSettingsLimits, RepeaterRegionEntry, SENSOR_MAX_COMMAND_BYTES,
    SENSOR_TRUNCATED_BODY_PREFIX_BYTES, SensorSetting, SensorSettingsPage,
    TELEMETRY_AUDIENCE_CONTACTS, UNSCOPED_REGION_NAME, classify_clock_sync_response,
    classify_no_reply_command, classify_remote_advert_response, contact_needs_telemetry_base_grant,
    display_owner_info, format_sensor_set_command, is_admin_password_change_command,
    is_default_scope_set_reply, is_password_change_successful, parse_default_scope_reply,
    parse_region_tree, parse_remote_clock_reading, parse_room_allow_read_only_reply,
    parse_room_guest_password_reply, parse_sensor_get_value, parse_sensor_settings_page,
    remote_node_settings_limits, resolve_permission_level, rewrite_remote_cli_command,
    strip_cli_error_prefix, strip_cli_prompt, strip_leading_cli_spaces, validate_region_token,
    validate_remote_behavior_fields, validate_remote_identity_fields,
    validate_remote_password_length, validate_sensor_command, validate_sensor_setting_reply,
    wire_owner_info,
};
pub use remote_timeout::{
    ACK_TIMEOUT_HEADROOM_DEN, ACK_TIMEOUT_HEADROOM_NUM, BINARY_REQUEST_HEADROOM,
    BINARY_REQUEST_OVERALL_TIMEOUT_MS, CLI_REPLY_DELAY_MILLIS, DEFAULT_CLI_TIMEOUT_MS,
    DM_ACK_HEADROOM, ExchangeTimeoutKind, FIRE_AND_FORGET_CLI_MS, LOGIN_DIRECT_FLOOR_MS,
    LOGIN_FLOOD_FLOOR_MS, LOGIN_HEADROOM, RECIPROCAL_PATH_SETTLE_DELAY_MS, REQUEST_DIRECT_FLOOR_MS,
    REQUEST_FLOOD_FLOOR_MS, cli_timeout_ms, login_timeout_ms, mesh_retransmit_wait_ms,
    suggested_ack_timeout_ms,
};
pub use room_server::{
    ROOM_FALLBACK_SEND_ATTEMPTS, ROOM_INITIAL_SEND_ATTEMPTS, ROOM_KEEP_ALIVE_INTERVAL_MS,
    ROOM_MAX_POST_TEXT_LEN, ROOM_TOTAL_SEND_ATTEMPTS, ROOM_VIEW_ENTRY_POKE_COOLDOWN_MS,
    prepare_room_post_text,
};
pub use secret_store::{
    LoginPasswordSource, NoopSecretStore, RemoteOpId, SecretScope, SecretStore, SecretStoreError,
};
pub use send_dm::dm_ack_timeout_ms;
pub use send_queue::SendPurgeFilter;
pub use settings::{
    COORDINATE_SCALE_E6, DeviceGpsState, LATITUDE_MAX_DEG, LATITUDE_MIN_DEG, LONGITUDE_MAX_DEG,
    LONGITUDE_MIN_DEG, RadioCommandOutput, SettingsCommand, SettingsOutput, SimpleRadioOp,
    scaled_coordinate_e6, scaled_latitude_e6, scaled_longitude_e6, trace_response_timeout_ms,
    truncate_default_flood_scope_name, truncate_node_name,
};
pub use sync_channels::is_channel_configured;
pub use sync_contacts::{classify_contact_watermark, incremental_since};
pub use sync_inbound::{
    adjust_inbound_timestamp, contains_self_mention, parse_channel_sender_and_body,
};
pub use sync_messages::extract_trace_snr;
pub use types::{
    AccessListEntry, AdoptedContactMessages, CLOCK_SYNC_COOLDOWN_MS, ConnectionPhase,
    ContactWatermarkKind, DecodedTelemetry, DirtyScopes, DmSendBudget, EngineClock,
    EngineConnectionState, EngineEffect, EngineInput, FieldPatch, IdentityReceiptFailure,
    LinkDropReason, OpCompletion, OtherParamsIntent, PairingOutcome, PrivateKeyBytes, PushEvent,
    RADIO_ERASE_REBOOT_GRACE_MS, RESYNC_MAX_RETRY_ATTEMPTS, RESYNC_RETRY_INTERVAL_MS,
    RadioCapabilities, RemoteAdminOutput, RemoteCliOperation, RemoteCliOutput, RemoteLoginOutcome,
    RemoteNeighboursResult, SecretString, SyncPhaseStatus, SyncResult, TraceExecutionMode,
    TraceExecutionOutput, TransportDirective, WriteOutcome,
};
pub use watchlist::{
    OWNER_INFO_MIN_FIRMWARE_LEVEL, RepeaterAclPersistence, WATCHLIST_OWNER_INFO_TTL_SECS,
    WATCHLIST_SELF_TELEMETRY_CHANNEL, WatchlistFailureEntry, WatchlistFailureKind,
    WatchlistPartialMissing, WatchlistPhase, WatchlistRefreshScope, WatchlistTargetOutcome,
    cmp_watchlist_refresh_order, is_watchlist_eligible, select_watchlist_targets,
    watchlist_display_name,
};
