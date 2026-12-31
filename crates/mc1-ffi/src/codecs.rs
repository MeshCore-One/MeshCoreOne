//! Single-source domain codec exports exposed over UniFFI.

pub use mc1_codecs::channel_sender::{ChannelMessageOriginalFields, ChannelMessageParts};
pub use mc1_codecs::maidenhead::{
    MaidenheadBounds, MaidenheadGrid, MaidenheadGridLabel, MaidenheadGridLine,
    MaidenheadLabelStride, MaidenheadLongitudeRange, MaidenheadPrecision,
};
pub use mc1_codecs::mecp::{MecpMessage, MecpSeverity};
pub use mc1_codecs::mecp_catalog::{
    MecpCategoryInfo, MecpCodeEntry, MecpLocaleMetadata, MecpPresentedReading, MecpSeverityInfo,
};
pub use mc1_codecs::ocv::{
    BatteryTier, LowBatteryAlertPolicy, LowBatteryHysteresisEvaluation, OcvCurveValidationError,
    OcvEditorState, OcvPreset, OcvPresetCategory, OcvPresetInfo,
};
pub use mc1_codecs::path_encoding::{
    EditablePathHop, EncodedEditablePath, PathEncodingError, PathHopChunk, PathLenDecoded,
    PathSaveRejection,
};
pub use mc1_codecs::quick_reply::{
    MeasurementSystem, QuickRepliesPreferences, QuickReplyCodecPathSeparator,
    QuickReplyCodecTemplateKind, QuickReplyCodecToken, QuickReplyCodecZeroHopStyle,
    QuickReplyContext, QuickReplyEnvironmentInput, QuickReplyPathFormat, QuickReplyResolution,
    QuickReplyRoutingInput, QuickReplySegment, QuickReplyTemplate, QuickReplyTokenMetadata,
};

use mc1_codecs::{
    DeviceId, PublicKey, channel_sender, maidenhead, mecp, mecp_catalog, ocv, path_encoding,
    quick_reply, radio_options,
};
use meshcore::{RoutingHashWidth, TraceHashWidth};
use zeroize::Zeroize;

// ---------------------------------------------------------------------------
// QuickReply
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn measurement_system_for_locale(locale_tag: String) -> MeasurementSystem {
    quick_reply::measurement_system_for_locale(&locale_tag)
}

#[uniffi::export]
pub fn quick_reply_token_metadata(token: QuickReplyCodecToken) -> QuickReplyTokenMetadata {
    quick_reply::quick_reply_token_metadata(token)
}

#[uniffi::export]
pub fn all_quick_reply_tokens() -> Vec<QuickReplyCodecToken> {
    quick_reply::all_quick_reply_tokens()
}

#[uniffi::export]
pub fn available_quick_reply_tokens(
    kind: QuickReplyCodecTemplateKind,
) -> Vec<QuickReplyCodecToken> {
    quick_reply::available_quick_reply_tokens(kind)
}

#[uniffi::export]
pub fn default_quick_replies_preferences() -> QuickRepliesPreferences {
    quick_reply::default_quick_replies_preferences()
}

#[uniffi::export]
pub fn format_quick_reply_for_editor(segments: Vec<QuickReplySegment>) -> String {
    quick_reply::format_quick_reply_for_editor(&segments)
}

#[uniffi::export(default(allowed_tokens = None))]
pub fn parse_quick_reply_text(
    text: String,
    allowed_tokens: Option<Vec<QuickReplyCodecToken>>,
) -> Vec<QuickReplySegment> {
    quick_reply::parse_quick_reply_text(&text, allowed_tokens.as_deref())
}

#[uniffi::export]
pub fn encode_quick_reply_template_json(template: QuickReplyTemplate) -> String {
    quick_reply::encode_quick_reply_template_json(&template)
}

#[uniffi::export]
pub fn decode_quick_reply_template_json(raw: String) -> Option<QuickReplyTemplate> {
    quick_reply::decode_quick_reply_template_json(&raw)
}

#[uniffi::export]
pub fn encode_quick_replies_preferences_json(prefs: QuickRepliesPreferences) -> String {
    quick_reply::encode_quick_replies_preferences_json(&prefs)
}

#[uniffi::export]
pub fn decode_quick_replies_preferences_json(raw: String) -> Option<QuickRepliesPreferences> {
    quick_reply::decode_quick_replies_preferences_json(&raw)
}

#[uniffi::export]
pub fn make_quick_reply_context_from_routing(
    routing: QuickReplyRoutingInput,
    environment: QuickReplyEnvironmentInput,
) -> QuickReplyContext {
    quick_reply::make_quick_reply_context_from_routing(routing, environment)
}

#[uniffi::export]
pub fn make_standalone_quick_reply_context(
    environment: QuickReplyEnvironmentInput,
) -> QuickReplyContext {
    quick_reply::make_standalone_quick_reply_context(environment)
}

#[uniffi::export]
pub fn sample_quick_reply_context(
    kind: QuickReplyCodecTemplateKind,
    utc_offset_seconds: i32,
    measurement_system: MeasurementSystem,
) -> QuickReplyContext {
    quick_reply::sample_quick_reply_context(kind, utc_offset_seconds, measurement_system)
}

#[uniffi::export]
pub fn resolve_quick_reply(
    template: QuickReplyTemplate,
    context: QuickReplyContext,
    format: QuickReplyPathFormat,
) -> Option<String> {
    quick_reply::resolve_quick_reply(&template, &context, format)
}

#[uniffi::export]
pub fn resolve_quick_reply_detailed(
    template: QuickReplyTemplate,
    context: QuickReplyContext,
    format: QuickReplyPathFormat,
) -> QuickReplyResolution {
    quick_reply::resolve_quick_reply_detailed(&template, &context, format)
}

#[uniffi::export]
pub fn resolve_quick_reply_segments_detailed(
    segments: Vec<QuickReplySegment>,
    context: QuickReplyContext,
    format: QuickReplyPathFormat,
) -> QuickReplyResolution {
    quick_reply::resolve_quick_reply_segments_detailed(&segments, &context, format)
}

// ---------------------------------------------------------------------------
// PathEncoding / PathEditLogic / TraceHashModes
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn max_hops_for_hash_size(hash_size: u8) -> Option<u8> {
    path_encoding::max_hops_for_hash_size(hash_size)
}

#[uniffi::export]
pub fn decode_path_len(encoded: u32) -> Option<PathLenDecoded> {
    u8::try_from(encoded)
        .ok()
        .and_then(path_encoding::decode_path_len)
}

#[uniffi::export]
pub fn encode_path_len(hash_size: u8, hop_count: u32) -> Option<u8> {
    path_encoding::encode_path_len(hash_size, hop_count)
}

#[uniffi::export]
pub fn validate_path_len(
    hash_size: u8,
    hop_count: u32,
) -> Result<PathLenDecoded, PathEncodingError> {
    path_encoding::validate_path_len(hash_size, hop_count)
}

#[uniffi::export]
pub fn try_encode_path_len(hash_size: u8, hop_count: u32) -> Result<u8, PathEncodingError> {
    path_encoding::try_encode_path_len(hash_size, hop_count)
}

#[uniffi::export]
pub fn path_hash_mode(encoded: u32) -> u8 {
    path_encoding::path_hash_mode((encoded & 0xFF) as u8)
}

#[uniffi::export]
pub fn path_hop_chunks(bytes: Vec<u8>, hash_size: u8) -> Vec<Vec<u8>> {
    path_encoding::path_hop_chunks(&bytes, hash_size)
}

#[uniffi::export]
pub fn path_hops(bytes: Vec<u8>, hash_size: u8) -> Vec<PathHopChunk> {
    path_encoding::path_hops(&bytes, hash_size)
}

#[uniffi::export]
pub fn normalize_editable_hop(
    hop: EditablePathHop,
    target_hash_size: u8,
) -> Result<EditablePathHop, PathEncodingError> {
    path_encoding::normalize_editable_hop(&hop, target_hash_size)
}

#[uniffi::export]
pub fn normalize_editable_hops(
    hops: Vec<EditablePathHop>,
    target_hash_size: u8,
) -> Result<Vec<EditablePathHop>, PathEncodingError> {
    path_encoding::normalize_editable_hops(&hops, target_hash_size)
}

#[uniffi::export]
pub fn validate_editable_path_save(
    hops: Vec<EditablePathHop>,
    target_hash_size: u8,
    max_hop_count: u32,
) -> Result<Option<PathSaveRejection>, PathEncodingError> {
    path_encoding::validate_editable_path_save(&hops, target_hash_size, max_hop_count)
}

#[uniffi::export]
pub fn encode_editable_path(
    hops: Vec<EditablePathHop>,
    target_hash_size: u8,
) -> Result<EncodedEditablePath, PathEncodingError> {
    path_encoding::encode_editable_path(&hops, target_hash_size)
}

#[uniffi::export]
pub fn parse_editable_hex_hops(
    input: String,
    target_hash_size: u8,
) -> Result<Vec<EditablePathHop>, PathEncodingError> {
    path_encoding::parse_editable_hex_hops(&input, target_hash_size)
}

#[uniffi::export]
pub fn insert_editable_hop(
    hops: Vec<EditablePathHop>,
    index: u32,
    hop: EditablePathHop,
) -> Option<Vec<EditablePathHop>> {
    path_encoding::insert_editable_hop(&hops, index, hop)
}

#[uniffi::export]
pub fn remove_editable_hop(hops: Vec<EditablePathHop>, index: u32) -> Option<Vec<EditablePathHop>> {
    path_encoding::remove_editable_hop(&hops, index)
}

#[uniffi::export]
pub fn move_editable_hop(
    hops: Vec<EditablePathHop>,
    from: u32,
    to: u32,
) -> Option<Vec<EditablePathHop>> {
    path_encoding::move_editable_hop(&hops, from, to)
}

#[uniffi::export]
pub fn reverse_editable_hops(hops: Vec<EditablePathHop>) -> Vec<EditablePathHop> {
    path_encoding::reverse_editable_hops(&hops)
}

#[uniffi::export]
pub fn routing_hash_width_matching_trace(width: RoutingHashWidth) -> Option<TraceHashWidth> {
    path_encoding::routing_hash_width_matching_trace(width)
}

#[uniffi::export]
pub fn effective_trace_hash_width(
    override_width: Option<TraceHashWidth>,
    device_routing_width: Option<RoutingHashWidth>,
) -> TraceHashWidth {
    path_encoding::effective_trace_hash_width(override_width, device_routing_width)
}

#[uniffi::export]
pub fn trace_hash_size(mode: u8) -> Option<u8> {
    path_encoding::trace_hash_size(mode)
}

#[uniffi::export]
pub fn trace_hash_mode_for_size(size: u8) -> Option<u8> {
    path_encoding::trace_hash_mode_for_size(size)
}

#[uniffi::export]
pub fn routing_hash_size(mode: u8) -> Option<u8> {
    path_encoding::routing_hash_size(mode)
}

#[uniffi::export]
pub fn max_hops_for_trace_hash_width(width: TraceHashWidth) -> u8 {
    path_encoding::max_hops_for_trace_hash_width(width)
}

#[uniffi::export]
pub fn effective_trace_mode(override_mode: Option<u8>, device_path_hash_mode: Option<u8>) -> u8 {
    path_encoding::effective_trace_mode(override_mode, device_path_hash_mode)
}

#[uniffi::export]
pub fn inferred_trace_hash_width(input: String) -> Option<TraceHashWidth> {
    path_encoding::inferred_trace_hash_width(&input)
}

#[uniffi::export]
pub fn inferred_trace_hash_mode(input: String) -> Option<u8> {
    path_encoding::inferred_trace_hash_mode(&input)
}

#[uniffi::export]
pub fn parse_trace_hex_path(input: String, hash_width: TraceHashWidth) -> Option<Vec<u8>> {
    path_encoding::parse_trace_hex_path(&input, hash_width)
}

#[uniffi::export]
pub fn format_trace_hex_path(path: Vec<u8>, hash_width: TraceHashWidth, uppercase: bool) -> String {
    path_encoding::format_trace_hex_path(&path, hash_width, uppercase)
}

// ---------------------------------------------------------------------------
// ChannelMessageFormat
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn parse_channel_message(text: String) -> Option<ChannelMessageParts> {
    channel_sender::parse_channel_message(&text)
}

#[uniffi::export]
pub fn extract_channel_message_original_fields(text: String) -> ChannelMessageOriginalFields {
    channel_sender::extract_channel_message_original_fields(&text)
}

// ---------------------------------------------------------------------------
// OCV / Battery / LowBatteryAlert
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn all_ocv_preset_infos() -> Vec<OcvPresetInfo> {
    ocv::all_ocv_preset_infos()
}

#[uniffi::export]
pub fn ocv_preset_info(preset: OcvPreset) -> OcvPresetInfo {
    ocv::ocv_preset_info(preset)
}

#[uniffi::export]
pub fn ocv_preset_for_manufacturer(name: String) -> Option<OcvPreset> {
    ocv::ocv_preset_for_manufacturer(&name)
}

#[uniffi::export]
pub fn linear_battery_percent(millivolts: u32) -> u8 {
    ocv::linear_battery_percent(millivolts)
}

#[uniffi::export]
pub fn ocv_voltage_to_percent(millivolts: u32, ocv_millivolts: Vec<u32>) -> u8 {
    ocv::ocv_voltage_to_percent(millivolts, &ocv_millivolts)
}

#[uniffi::export]
pub fn estimate_battery_percent(millivolts: u32, ocv_millivolts: Vec<u32>) -> u8 {
    ocv::estimate_battery_percent(millivolts, &ocv_millivolts)
}

#[uniffi::export]
pub fn battery_tier(percent: u8) -> BatteryTier {
    ocv::battery_tier(percent)
}

#[uniffi::export]
pub fn parse_custom_ocv_array(raw: String) -> Option<Vec<u32>> {
    ocv::parse_custom_ocv_array(&raw)
}

#[uniffi::export]
pub fn encode_custom_ocv_array(values: Vec<u32>) -> String {
    ocv::encode_custom_ocv_array(&values)
}

#[uniffi::export]
pub fn validate_ocv_curve(values: Vec<u32>) -> Option<OcvCurveValidationError> {
    ocv::validate_ocv_curve(&values)
}

#[uniffi::export]
pub fn ocv_field_has_error(index: u32, values: Vec<u32>) -> bool {
    ocv::ocv_field_has_error(index, &values)
}

#[uniffi::export]
pub fn ocv_percent_at_index(index: u32) -> Option<u8> {
    ocv::ocv_percent_at_index(index)
}

#[uniffi::export]
pub fn active_ocv_array(preset_raw: Option<String>, custom_array: Option<String>) -> Vec<u32> {
    ocv::active_ocv_array(preset_raw.as_deref(), custom_array.as_deref())
}

#[uniffi::export]
pub fn load_ocv_editor_state(
    preset_raw: Option<String>,
    custom_array: Option<String>,
) -> OcvEditorState {
    ocv::load_ocv_editor_state(preset_raw.as_deref(), custom_array.as_deref())
}

#[uniffi::export]
pub fn normalize_low_battery_threshold(value: i32) -> u8 {
    ocv::normalize_low_battery_threshold(value)
}

#[uniffi::export]
pub fn low_battery_policy_thresholds(policy: LowBatteryAlertPolicy) -> Vec<u8> {
    ocv::low_battery_policy_thresholds(policy)
}

#[uniffi::export]
pub fn evaluate_low_battery_alerts(
    percentage: u8,
    already_notified: Vec<u8>,
    policy: LowBatteryAlertPolicy,
) -> LowBatteryHysteresisEvaluation {
    ocv::evaluate_low_battery_alerts(percentage, &already_notified, policy)
}

// ---------------------------------------------------------------------------
// MaidenheadLocator
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn encode_maidenhead(
    latitude: f64,
    longitude: f64,
    precision: MaidenheadPrecision,
) -> Option<String> {
    maidenhead::encode_maidenhead(latitude, longitude, precision)
}

#[uniffi::export]
pub fn decode_maidenhead(locator: String) -> Option<MaidenheadBounds> {
    maidenhead::decode_maidenhead(&locator)
}

#[uniffi::export]
pub fn maidenhead_spelled_out(square: String) -> String {
    maidenhead::maidenhead_spelled_out(&square)
}

#[uniffi::export]
pub fn maidenhead_longitude_ranges(west: f64, east: f64) -> Option<Vec<MaidenheadLongitudeRange>> {
    maidenhead::maidenhead_longitude_ranges(west, east)
}

#[uniffi::export]
pub fn build_maidenhead_grid(
    south: f64,
    north: f64,
    west: f64,
    east: f64,
    points_per_longitude_degree: f64,
    points_per_latitude_degree: f64,
) -> Option<MaidenheadGrid> {
    maidenhead::build_maidenhead_grid(
        south,
        north,
        west,
        east,
        points_per_longitude_degree,
        points_per_latitude_degree,
    )
}

// ---------------------------------------------------------------------------
// 12-Locale MECPCatalog
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn mecp_supported_locales() -> Vec<MecpLocaleMetadata> {
    mecp_catalog::mecp_supported_locales()
}

#[uniffi::export]
pub fn mecp_license_text() -> String {
    mecp_catalog::mecp_license_text().to_owned()
}

#[uniffi::export]
pub fn mecp_can_read(text: String) -> bool {
    mecp_catalog::mecp_can_read(&text)
}

#[uniffi::export]
pub fn mecp_normalize_locale(preferred_localization: String) -> String {
    mecp_catalog::mecp_normalize_locale(&preferred_localization).to_owned()
}

#[uniffi::export]
pub fn mecp_preferred_localization(language: String, region: String) -> String {
    mecp_catalog::mecp_preferred_localization(&language, &region)
}

#[uniffi::export]
pub fn mecp_first_preferred_localization(preferred: Vec<String>) -> String {
    mecp_catalog::mecp_first_preferred_localization(&preferred)
}

#[uniffi::export]
pub fn mecp_localization_tag(preferred_localization: String) -> String {
    mecp_catalog::mecp_localization_tag(&preferred_localization)
}

#[uniffi::export]
pub fn mecp_severity_info(severity: MecpSeverity, locale: String) -> MecpSeverityInfo {
    mecp_catalog::mecp_severity_info(severity, &locale)
}

#[uniffi::export]
pub fn mecp_category_info(category_id: String, locale: String) -> Option<MecpCategoryInfo> {
    mecp_catalog::mecp_category_info(&category_id, &locale)
}

#[uniffi::export]
pub fn mecp_all_categories(locale: String) -> Vec<MecpCategoryInfo> {
    mecp_catalog::mecp_all_categories(&locale)
}

#[uniffi::export]
pub fn mecp_code_text(code: String, locale: String) -> Option<String> {
    mecp_catalog::mecp_code_text(&code, &locale)
}

#[uniffi::export]
pub fn mecp_all_codes(locale: String) -> Vec<MecpCodeEntry> {
    mecp_catalog::mecp_all_codes(&locale)
}

#[uniffi::export]
pub fn mecp_ui_string(key: String, locale: String) -> Option<String> {
    mecp_catalog::mecp_ui_string(&key, &locale)
}

#[uniffi::export]
pub fn mecp_quantity_line(count: i64, locale: String) -> String {
    mecp_catalog::mecp_quantity_line(count, &locale)
}

#[uniffi::export]
pub fn mecp_eta_text(minutes: i64, locale: String) -> String {
    mecp_catalog::mecp_eta_text(minutes, &locale)
}

#[uniffi::export]
pub fn mecp_render_lines(input: String, locale: String) -> Option<Vec<String>> {
    mecp_catalog::mecp_render_lines(&input, &locale)
}

#[uniffi::export]
pub fn mecp_render_message_lines(message: MecpMessage, locale: String) -> Option<Vec<String>> {
    mecp_catalog::mecp_render_message_lines(&message, &locale)
}

#[uniffi::export]
pub fn mecp_reading(input: String, locale: String) -> Option<String> {
    mecp_catalog::mecp_reading(&input, &locale)
}

#[uniffi::export]
pub fn mecp_display_text(input: String, locale: String) -> String {
    mecp_catalog::mecp_display_text(&input, &locale)
}

#[uniffi::export]
pub fn mecp_presented_reading(input: String, locale: String) -> MecpPresentedReading {
    mecp_catalog::mecp_presented_reading(&input, &locale)
}

#[uniffi::export]
pub fn mecp_searchable_text(input: String) -> Option<String> {
    mecp::searchable_text(&input)
}

#[uniffi::export]
pub fn mecp_searchable_text_localized(input: String, locale: String) -> Option<String> {
    mecp_catalog::searchable_text_localized(&input, &locale)
}

#[uniffi::export]
pub fn mecp_searchable_text_all_locales(input: String) -> Option<String> {
    mecp_catalog::searchable_text_all_locales(&input)
}

#[uniffi::export]
pub fn mecp_contains_matching_phrase(tokens: Vec<String>, locale: String) -> bool {
    mecp_catalog::mecp_contains_matching_phrase(&tokens, &locale)
}

// ---------------------------------------------------------------------------
// Identity / Key Validation / Channel Secret / Radio Options
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn derive_device_uuid(public_key: PublicKey) -> DeviceId {
    mc1_codecs::derive_device_id(&public_key)
}

#[uniffi::export]
pub fn validate_expanded_private_key(mut private_key: Vec<u8>) -> bool {
    let valid = meshcore::ExpandedPrivateKey::from_slice(&private_key).is_ok();
    private_key.zeroize();
    valid
}

#[uniffi::export]
pub fn hashtag_channel_secret(channel_name: String) -> Vec<u8> {
    meshcore::hashtag_channel_secret(&channel_name).to_vec()
}

#[uniffi::export]
pub fn standard_lora_bandwidths_hz() -> Vec<u32> {
    radio_options::standard_lora_bandwidths_hz()
}

#[uniffi::export]
pub fn nearest_lora_bandwidth_hz(hz: u32) -> u32 {
    radio_options::nearest_lora_bandwidth_hz(hz)
}

#[uniffi::export]
pub fn format_lora_bandwidth_khz(hz: u32) -> String {
    radio_options::format_lora_bandwidth_khz(hz)
}

#[uniffi::export]
pub fn group_text_rx_log_frame_byte_count(
    composed_utf8_count: u32,
    includes_transport_codes: bool,
    path_byte_count: u32,
) -> u32 {
    radio_options::group_text_rx_log_frame_byte_count(
        composed_utf8_count,
        includes_transport_codes,
        path_byte_count,
    )
}
