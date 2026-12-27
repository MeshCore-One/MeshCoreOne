pub mod backup;
pub mod custom_types;
pub mod error;
pub mod events;
pub mod logging;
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
use mc1_codecs::{ContactId, dedup, media, reactions};
use mc1_store::store::{TextRuleMatch, TextRulesPreference};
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

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSplitCliPrefix {
    pub prefix: String,
    pub body: String,
}

#[uniffi::export]
pub fn parse_cli_response(text: String, query: Option<String>) -> CliResponse {
    CliResponse::parse(&text, query.as_deref())
}

#[uniffi::export]
pub fn is_cli_read_only_query(command: String) -> bool {
    meshcore::is_read_only_query(&command)
}

#[uniffi::export]
pub fn is_cli_plausible_response(response: String, query: String) -> bool {
    meshcore::is_plausible_response(&response, &query)
}

#[uniffi::export]
pub fn split_cli_echoed_prefix(text: String) -> Option<FfiSplitCliPrefix> {
    meshcore::split_echoed_prefix(&text).map(|(prefix, body)| FfiSplitCliPrefix {
        prefix: prefix.to_owned(),
        body: body.to_owned(),
    })
}

#[uniffi::export]
pub fn rewrite_remote_cli_command(command: String, unix_secs: i64) -> String {
    mc1_app::rewrite_remote_cli_command(&command, unix_secs)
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
pub fn is_base91_text(text: String) -> bool {
    media::is_base91_text(&text)
}

#[uniffi::export]
pub fn encode_base91(data: Vec<u8>) -> String {
    media::encode_base91(&data)
}

#[uniffi::export]
pub fn is_mco_image_text(text: String) -> bool {
    media::is_mco_image_text(&text)
}

#[uniffi::export]
pub fn is_mco_image_channel_data_text(text: String) -> bool {
    media::is_mco_image_channel_data_text(&text)
}

#[uniffi::export]
pub fn mco_image_app_payload_from_text(text: String) -> Option<Vec<u8>> {
    media::mco_image_app_payload_from_text(&text)
}

#[uniffi::export]
pub fn mco_image_data_field(text: String, sender_name: String) -> Option<Vec<u8>> {
    media::mco_image_data_field(&text, &sender_name)
}

#[uniffi::export]
pub fn encode_channel_app_data_envelope(app_payload: Vec<u8>, sender_name: String) -> Vec<u8> {
    media::encode_channel_app_data_envelope(&app_payload, &sender_name)
}

#[uniffi::export]
pub fn clean_mesh_seq_text(text: String) -> String {
    media::clean_mesh_seq_text(&text)
}

#[uniffi::export]
pub fn clean_mesh_seq_name(name: String) -> String {
    media::clean_mesh_seq_name(&name)
}

#[uniffi::export]
pub fn clean_mesh_seq_message(bytes: Vec<u8>) -> Option<String> {
    media::clean_mesh_seq_message(&bytes)
}

#[uniffi::export]
pub fn mesh_seq_data_field(text: String, sender_name: String, send_time: u32) -> Option<Vec<u8>> {
    media::mesh_seq_data_field(&text, &sender_name, send_time)
}

#[uniffi::export]
pub fn trim_mesh_seq_text_edges(text: String) -> String {
    media::trim_mesh_seq_text_edges(&text)
}

#[uniffi::export]
pub fn parse_mesh_seq_pasted(
    text: String,
    max_body_bytes: Option<u32>,
) -> Option<media::MeshSeqPastedBody> {
    media::parse_pasted_mesh_seq(&text, max_body_bytes.map(|n| n as usize))
}

#[uniffi::export]
pub fn parse_mesh_seq_chat(text: String) -> Option<media::MeshSeqChatParse> {
    media::parse_mesh_seq_chat(&text)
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
pub fn parse_mco_reaction(text: String) -> Option<reactions::ParsedMcoReaction> {
    reactions::parse_mco_reaction(&text)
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
pub fn generate_reaction_untimed_hash(data: Vec<u8>) -> String {
    reactions::generate_untimed_hash(&data)
}

#[uniffi::export]
pub fn compute_mco_reaction_hash(
    timestamp: u32,
    sender_name: Option<String>,
    text: String,
) -> String {
    reactions::compute_mco_reaction_hash(timestamp, sender_name.as_deref(), &text)
}

#[uniffi::export]
pub fn format_reaction_summary(entries: Vec<reactions::ReactionSummaryInput>) -> Option<String> {
    reactions::format_reaction_summary(entries.iter().map(|e| (e.emoji.as_str(), e.received_at)))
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
pub fn match_text_rules(
    preference: TextRulesPreference,
    body: Option<String>,
    sender: Option<String>,
) -> Option<TextRuleMatch> {
    preference
        .normalized()
        .first_match(body.as_deref(), sender.as_deref())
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
