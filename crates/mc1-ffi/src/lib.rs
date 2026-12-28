pub mod backup;
pub mod custom_types;
pub mod error;
pub mod events;
pub mod logging;
pub mod meshseq;
#[cfg(feature = "apple-swiftdata-migration")]
pub mod migration;
pub mod mutations;
pub mod observer;
pub mod ops;
pub mod queries;
pub mod runtime;

use crate::custom_types::PublicKey32;
use crate::error::FfiError;
use crate::runtime::FfiCancelToken;
use mc1_app::radio_presets::{self as presets, RadioRegionFilter};
use mc1_app::{NoReplyCommandKind, RadioPresetCatalog, RadioRegion, SensorSettingsPage};
use mc1_codecs::{
    ContactId, dedup, log_redaction, mcoimg, mecp, media, meshcore_url, reactions, rf, url_safety,
};
use meshcore::{CliResponse, generate_identity_seeded};
use std::sync::Arc;
use zeroize::Zeroizing;

uniffi::setup_scaffolding!();

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiGeneratedIdentity {
    pub expanded_private_key: Vec<u8>,
    pub public_key: PublicKey32,
}

#[uniffi::export]
pub fn init_logging() {
    logging::init_logging_once();
}

#[uniffi::export]
pub fn diagnostics_log_snapshot() -> Vec<String> {
    logging::diagnostics_log_snapshot_lines()
}

#[uniffi::export]
pub fn generate_vanity_keypair(
    seed_32: PublicKey32,
    prefix_hex: Option<String>,
    cancel: Arc<FfiCancelToken>,
) -> Result<FfiGeneratedIdentity, FfiError> {
    let seed = Zeroizing::new(seed_32);
    let generated = generate_identity_seeded(&seed, prefix_hex.as_deref(), Some(cancel.flag()))?;
    Ok(FfiGeneratedIdentity {
        expanded_private_key: generated.expanded_private_key.as_bytes().to_vec(),
        public_key: generated.public_key,
    })
}

#[uniffi::export]
pub fn encode_outbound_frame(payload: Vec<u8>) -> Result<Vec<u8>, FfiError> {
    meshcore::encode_outbound_frame(&payload).map_err(|e| FfiError::InvalidArgument {
        detail: e.to_string(),
    })
}

#[derive(uniffi::Object)]
pub struct FfiStreamFramer(std::sync::Mutex<meshcore::StreamFramer>);

impl Default for FfiStreamFramer {
    fn default() -> Self {
        Self(std::sync::Mutex::new(meshcore::StreamFramer::new()))
    }
}

#[uniffi::export]
impl FfiStreamFramer {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    pub fn decode_chunk(&self, chunk: Vec<u8>) -> Vec<Vec<u8>> {
        self.0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .decode_chunk(&chunk)
    }
}

#[uniffi::export]
pub fn parse_cli_response(text: String, query: Option<String>) -> CliResponse {
    CliResponse::parse(&text, query.as_deref())
}

#[uniffi::export]
pub fn parse_cli_local_command(line: String) -> mc1_app::CliLocalParseResult {
    mc1_app::parse_cli_local_command(&line)
}

#[uniffi::export]
pub fn cli_should_send_radio_cli(line: String, allow_unmapped_verbs: bool) -> bool {
    mc1_app::cli_should_send_radio_cli(&line, allow_unmapped_verbs)
}

#[allow(clippy::too_many_arguments)]
#[uniffi::export]
pub fn cli_completions(
    input: String,
    target: mc1_app::CliCompletionTarget,
    include_session_commands: bool,
    radio_cli_enabled: bool,
    node_names: Vec<String>,
    custom_var_keys: Vec<String>,
) -> Vec<String> {
    mc1_app::cli_completions(
        &input,
        target,
        include_session_commands,
        radio_cli_enabled,
        &node_names,
        &custom_var_keys,
    )
}

#[uniffi::export]
pub fn cli_apply_completion(
    suggestion: String,
    input: String,
    target: mc1_app::CliCompletionTarget,
    radio_cli_enabled: bool,
) -> String {
    mc1_app::cli_apply_completion(&suggestion, &input, target, radio_cli_enabled)
}

#[uniffi::export]
pub fn radio_preset_catalog() -> RadioPresetCatalog {
    mc1_app::radio_preset_catalog()
}

#[uniffi::export]
pub fn validate_radio_params(
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
    tx_power: Option<i8>,
    max_tx_power: i8,
) -> Result<(), FfiError> {
    mc1_app::validate_radio_params(
        frequency_khz,
        bandwidth_hz,
        spreading_factor,
        coding_rate,
        tx_power,
        max_tx_power,
    )
    .map_err(FfiError::from)
}

#[uniffi::export]
pub fn classify_remote_cli_no_reply(command: String) -> Option<NoReplyCommandKind> {
    mc1_app::classify_no_reply_command(&command)
}

#[uniffi::export]
pub fn matching_radio_preset_ids(
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
) -> Vec<String> {
    presets::matching_radio_preset_ids(frequency_khz, bandwidth_hz, spreading_factor, coding_rate)
}

#[uniffi::export]
pub fn resolve_radio_preset_id(
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
    preferred_id: Option<String>,
    region: Option<RadioRegionFilter>,
) -> Option<String> {
    presets::resolve_radio_preset_id(
        frequency_khz,
        bandwidth_hz,
        spreading_factor,
        coding_rate,
        preferred_id.as_deref(),
        region.as_ref(),
    )
}

#[uniffi::export]
pub fn reconcile_radio_preset_id(
    current_id: Option<String>,
    client_repeat: bool,
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
) -> Option<String> {
    presets::reconcile_catalog_preset_id(
        current_id.as_deref(),
        client_repeat,
        frequency_khz,
        bandwidth_hz,
        spreading_factor,
        coding_rate,
    )
}

#[uniffi::export]
pub fn recommended_radio_preset_id(region: RadioRegionFilter) -> Option<String> {
    presets::recommended_radio_preset_id(&region)
}

#[uniffi::export]
pub fn radio_preset_ids_for_locale(country_code: Option<String>) -> Vec<String> {
    presets::radio_preset_ids_for_locale(country_code.as_deref())
}

#[uniffi::export]
pub fn radio_preset_ids_for_region(region: RadioRegionFilter) -> Vec<String> {
    presets::radio_preset_ids_for_region(&region)
}

#[uniffi::export]
pub fn visible_radio_preset_ids(
    region: Option<RadioRegionFilter>,
    active_preset_id: Option<String>,
) -> Vec<String> {
    presets::visible_radio_preset_ids(region.as_ref(), active_preset_id.as_deref())
}

#[uniffi::export]
pub fn is_radio_preset_selectable(preset_id: String, region: Option<RadioRegionFilter>) -> bool {
    presets::is_radio_preset_selectable(&preset_id, region.as_ref())
}

#[uniffi::export]
pub fn regions_for_country(country_code: Option<String>) -> Vec<RadioRegion> {
    presets::regions_for_country(country_code.as_deref())
}

#[uniffi::export]
pub fn nearest_repeat_preset_id(frequency_khz: u32) -> Option<String> {
    presets::nearest_repeat_preset_id(frequency_khz)
}

#[uniffi::export]
pub fn match_subdivision(country_code: String, normalized: String) -> Option<String> {
    presets::match_subdivision(&country_code, &normalized)
}

#[uniffi::export]
pub fn match_county(
    country_code: String,
    state_code: String,
    normalized: String,
) -> Option<String> {
    presets::match_county(&country_code, &state_code, &normalized)
}

#[uniffi::export]
pub fn encode_base91(data: Vec<u8>) -> String {
    media::encode_base91(&data)
}

#[uniffi::export]
pub fn is_mco_image_text(text: String) -> bool {
    mcoimg::is_mco_image_text(&text)
}

#[uniffi::export]
pub fn is_mco_image_channel_data_text(text: String) -> bool {
    mcoimg::is_mco_image_channel_data_text(&text)
}

#[uniffi::export]
pub fn mco_image_app_payload_from_text(text: String) -> Option<Vec<u8>> {
    mcoimg::mco_image_app_payload_from_text(&text)
}

#[uniffi::export]
pub fn mco_image_data_field(text: String, sender_name: String) -> Option<Vec<u8>> {
    mcoimg::mco_image_data_field(&text, &sender_name)
}

#[uniffi::export]
pub fn mco_image_decode_text(text: String) -> Option<mcoimg::McoImageContent> {
    mcoimg::decode_text(&text)
}

#[uniffi::export]
pub fn mco_image_text_from_app_payload(payload: Vec<u8>) -> Result<String, mcoimg::McoImageError> {
    mcoimg::text_from_app_payload(&payload)
}

#[uniffi::export]
pub fn mco_image_channel_app_payload(text: String) -> Result<Vec<u8>, mcoimg::McoImageError> {
    mcoimg::channel_app_payload(&text)
}

#[uniffi::export]
pub fn mco_image_refresh_nonce(
    text: String,
    candidate_nonce: u8,
) -> Result<String, mcoimg::McoImageError> {
    mcoimg::refresh_nonce(&text, candidate_nonce)
}

#[uniffi::export]
pub fn mco_image_decode_v3_body(
    body: Vec<u8>,
) -> Result<mcoimg::McoImageRaster, mcoimg::McoImageError> {
    mcoimg::decode_v3_body(&body)
}

#[uniffi::export]
pub fn mco_image_encode_v3(
    image: mcoimg::McoImageRaster,
    nonce: u8,
) -> Result<Vec<u8>, mcoimg::McoImageError> {
    mcoimg::encode_v3(&image, nonce)
}

#[uniffi::export]
pub fn mco_image_decode_v4_body(
    body: Vec<u8>,
) -> Result<mcoimg::McoImageV4Document, mcoimg::McoImageError> {
    mcoimg::decode_v4_body(&body)
}

#[uniffi::export]
pub fn mco_image_wrap_v3_body(body: Vec<u8>) -> Result<Vec<u8>, mcoimg::McoImageError> {
    mcoimg::wrap_v3_body(&body)
}

#[uniffi::export]
pub fn mco_image_palette_table(profile: u8) -> Option<mcoimg::McoImagePaletteTable> {
    mcoimg::palette_table(profile)
}

#[uniffi::export]
pub fn mco_image_evaluate_channel_draft(
    text: String,
    sender_name_byte_count: u32,
    supports_channel_data: Option<bool>,
    max_channel_data_bytes: u32,
    max_channel_text_bytes: u32,
) -> Option<mcoimg::McoImageChannelDraft> {
    mcoimg::evaluate_channel_draft(
        &text,
        sender_name_byte_count,
        supports_channel_data,
        max_channel_data_bytes,
        max_channel_text_bytes,
    )
}

#[uniffi::export]
pub fn encode_channel_app_data_envelope(app_payload: Vec<u8>, sender_name: String) -> Vec<u8> {
    media::encode_channel_app_data_envelope(&app_payload, &sender_name)
}

#[uniffi::export]
pub fn parse_channel_reaction(text: String) -> Option<reactions::ParsedReaction> {
    reactions::parse_channel_reaction(&text)
}

#[uniffi::export]
pub fn parse_dm_reaction(text: String) -> Option<reactions::ParsedDmReaction> {
    reactions::parse_dm_reaction(&text)
}

#[uniffi::export]
pub fn is_reaction_text(text: String, is_dm: bool) -> bool {
    reactions::is_reaction_text(&text, is_dm)
}

#[uniffi::export]
pub fn generate_reaction_message_hash(text: String, timestamp: u32) -> String {
    reactions::generate_message_hash(&text, timestamp)
}

#[uniffi::export]
pub fn zc_vcontact_public_key(self_public_key: Vec<u8>) -> Option<PublicKey32> {
    mc1_store::store::watchlist::zc_vcontact_public_key(&self_public_key)
}

#[uniffi::export]
pub fn room_message_dedup_key(timestamp: u32, author_key_prefix: Vec<u8>, text: String) -> String {
    dedup::room_message_dedup_key(timestamp, &author_key_prefix, &text)
}

#[uniffi::export]
pub fn content_based_dedup_key(
    contact_id: Option<Vec<u8>>,
    channel_index: Option<u8>,
    sender_node_name: Option<String>,
    timestamp: u32,
    content: String,
) -> Result<String, FfiError> {
    let cid = contact_id
        .map(|bytes| {
            let len = bytes.len();
            <[u8; 16]>::try_from(bytes)
                .map(ContactId)
                .map_err(|_| FfiError::InvalidArgument {
                    detail: format!("contact_id must be 16 bytes, got {len}"),
                })
        })
        .transpose()?;
    Ok(dedup::content_based_dedup_key(
        cid.as_ref(),
        channel_index,
        sender_node_name.as_deref(),
        timestamp,
        &content,
    ))
}

#[uniffi::export]
pub fn decode_channel_app_data_envelope(raw: Vec<u8>) -> Option<media::ChannelAppDataEnvelope> {
    media::decode_channel_app_data_envelope(&raw).map(|(sender_name, app_payload)| {
        media::ChannelAppDataEnvelope {
            sender_name,
            app_payload: app_payload.to_vec(),
        }
    })
}

#[uniffi::export]
pub fn channel_app_data_envelope_framed_len(app_payload_len: u32, sender_name_len: u32) -> u32 {
    let len = media::channel_app_data_envelope_framed_len(
        app_payload_len as usize,
        sender_name_len as usize,
    );
    u32::try_from(len).unwrap_or(u32::MAX)
}

#[uniffi::export]
pub fn infer_message_transport(
    channel_index: Option<u8>,
    is_outgoing: bool,
    text: String,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<String>,
    deduplication_key: Option<String>,
) -> media::MessageTransport {
    media::MessageTransport::infer(
        channel_index,
        is_outgoing,
        &text,
        sender_timestamp,
        sender_node_name.as_deref(),
        deduplication_key.as_deref(),
    )
}

#[allow(clippy::too_many_arguments)]
#[uniffi::export]
pub fn channel_reaction_target_for_transport(
    transport: media::MessageTransport,
    channel_index: Option<u8>,
    is_outgoing: bool,
    text: String,
    timestamp: u32,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<String>,
    local_node_name: Option<String>,
) -> Option<reactions::ChannelReactionTarget> {
    reactions::channel_reaction_target_for_transport(
        transport,
        channel_index,
        is_outgoing,
        &text,
        timestamp,
        sender_timestamp,
        sender_node_name.as_deref(),
        local_node_name.as_deref(),
    )
}

#[uniffi::export]
pub fn parse_sensor_settings_page(
    response: String,
    offset: u32,
) -> Result<SensorSettingsPage, FfiError> {
    Ok(mc1_app::parse_sensor_settings_page(&response, offset)?)
}

#[uniffi::export]
pub fn validate_sensor_setting_reply(response: String) -> Result<(), FfiError> {
    Ok(mc1_app::validate_sensor_setting_reply(&response)?)
}

#[uniffi::export]
pub fn redact_log_text(text: String) -> String {
    log_redaction::redact_text(&text)
}

#[uniffi::export]
pub fn redact_cli_command(command: String) -> String {
    log_redaction::cli_command(&command)
}

#[uniffi::export]
pub fn redact_cli_response(
    response: String,
    command: Option<String>,
    max_graphemes: u32,
) -> String {
    log_redaction::cli_response(
        &response,
        command.as_deref(),
        usize::try_from(max_graphemes).unwrap_or(usize::MAX),
    )
}

#[uniffi::export]
pub fn redact_node_name(name: String) -> String {
    log_redaction::node_name(&name)
}

#[uniffi::export]
pub fn evaluate_url_safety(url: String) -> url_safety::UrlSafetyEvaluation {
    url_safety::evaluate_url_safety(&url)
}

#[uniffi::export]
pub fn classify_ip_literal(address: String) -> url_safety::IpLiteralClassification {
    url_safety::classify_ip_literal(&address)
}

#[uniffi::export]
pub fn is_private_or_reserved_ip_bytes(bytes: Vec<u8>) -> bool {
    url_safety::is_private_or_reserved_ip_bytes(&bytes)
}

#[uniffi::export]
pub fn normalize_url_host(host: String) -> String {
    url_safety::normalize_url_host(&host)
}

#[uniffi::export]
pub fn parse_urlhaus_hosts(text: String) -> Vec<String> {
    url_safety::parse_urlhaus_hosts(&text)
}

#[uniffi::export]
pub fn decode_mecp_message(text: String) -> Option<mecp::MecpMessage> {
    mecp::decode(&text)
}

#[uniffi::export]
pub fn matches_mecp_envelope(text: String) -> bool {
    mecp::matches_envelope(&text)
}

#[uniffi::export]
pub fn parse_meshcore_channel_url(input: String) -> Option<meshcore_url::ParsedChannelUrl> {
    meshcore_url::parse_channel_url(&input)
}

#[uniffi::export]
pub fn parse_meshcore_contact_url(input: String) -> Option<meshcore_url::ParsedContactUrl> {
    meshcore_url::parse_contact_url(&input)
}

#[uniffi::export]
pub fn parse_meshcore_map_url(input: String) -> Option<meshcore_url::ParsedMapUrl> {
    meshcore_url::parse_map_url(&input)
}

#[uniffi::export]
pub fn has_hashtag_secret_mismatch(name: String, secret: Vec<u8>) -> bool {
    meshcore_url::has_hashtag_secret_mismatch(&name, &secret)
}

#[uniffi::export]
pub fn normalize_meshcore_region_scope(value: Option<String>) -> Option<String> {
    meshcore_url::normalize_region_scope(value.as_deref())
}

#[uniffi::export]
pub fn export_meshcore_contact_uri(name: String, public_key: Vec<u8>, contact_type: u8) -> String {
    meshcore_url::export_contact_uri(&name, &public_key, contact_type)
}

#[uniffi::export]
pub fn export_meshcore_channel_uri(
    name: String,
    secret: Vec<u8>,
    region_scope: Option<String>,
) -> String {
    meshcore_url::export_channel_uri(&name, &secret, region_scope.as_deref())
}

#[uniffi::export]
pub fn rf_analyze_profile_le(
    samples_f64_le: Vec<u8>,
    start_height_m: f64,
    end_height_m: f64,
    frequency_mhz: f64,
    refraction_k: f64,
    use_first_sample_as_origin: bool,
) -> Option<rf::RfPathAnalysisResult> {
    rf::analyze_profile_le(
        &samples_f64_le,
        start_height_m,
        end_height_m,
        frequency_mhz,
        refraction_k,
        use_first_sample_as_origin,
    )
}

#[uniffi::export]
pub fn rf_build_profile_samples_le(
    samples_f64_le: Vec<u8>,
    start_height_m: f64,
    end_height_m: f64,
    frequency_mhz: f64,
    refraction_k: f64,
) -> Option<Vec<u8>> {
    rf::build_profile_samples_le(
        &samples_f64_le,
        start_height_m,
        end_height_m,
        frequency_mhz,
        refraction_k,
    )
}

#[uniffi::export]
pub fn rf_distance_meters(lat1: f64, lon1: f64, lat2: f64, lon2: f64) -> f64 {
    rf::distance_meters(lat1, lon1, lat2, lon2)
}

#[uniffi::export]
pub fn rf_interpolate_coordinate(
    lat1: f64,
    lon1: f64,
    lat2: f64,
    lon2: f64,
    fraction: f64,
) -> Option<rf::RfGeoCoordinate> {
    rf::interpolate_coordinate(lat1, lon1, lat2, lon2, fraction)
}

#[uniffi::export]
pub fn rf_wavelength(frequency_mhz: f64) -> f64 {
    rf::wavelength(frequency_mhz)
}

#[uniffi::export]
pub fn rf_fresnel_radius(frequency_mhz: f64, d1_meters: f64, d2_meters: f64) -> f64 {
    rf::fresnel_radius(frequency_mhz, d1_meters, d2_meters)
}

#[uniffi::export]
pub fn rf_earth_bulge(d1_meters: f64, d2_meters: f64, refraction_k: f64) -> f64 {
    rf::earth_bulge(d1_meters, d2_meters, refraction_k)
}

#[uniffi::export]
pub fn rf_path_loss(distance_meters: f64, frequency_mhz: f64) -> f64 {
    rf::path_loss(distance_meters, frequency_mhz)
}

#[uniffi::export]
pub fn rf_diffraction_loss(
    obstruction_height_meters: f64,
    d1_meters: f64,
    d2_meters: f64,
    frequency_mhz: f64,
) -> f64 {
    rf::diffraction_loss(
        obstruction_height_meters,
        d1_meters,
        d2_meters,
        frequency_mhz,
    )
}
