use crate::error::OpError;
use crate::settings::{
    AUTO_ADD_MAX_HOPS_LIMIT, LATITUDE_MAX_DEG, LATITUDE_MIN_DEG, LONGITUDE_MAX_DEG,
    LONGITUDE_MIN_DEG, PATH_HASH_MODE_MIN_FW, scaled_latitude_e6, scaled_longitude_e6,
    truncate_default_flood_scope_name, truncate_node_name,
};
use crate::types::{
    AUTO_ADD_MIN_FIRMWARE_VERSION, OtherParamsIntent, PrivateKeyBytes, SecretString,
};
use mc1_store::store::watchlist::zc_vcontact_public_key;
pub(crate) use meshcore::encode_hex_lower;
use meshcore::{
    AutoAddConfig, ChannelInfo, Command, ContactFlags, ContactType, MAX_PATH_HASH_MODE,
    MeshContact, OtherParamsConfig, RoutingHashWidth, Secret, SelfInfo, TuningParams, decode_hex,
    protocol_limits, utf8_prefix,
};
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use std::collections::{BTreeMap, VecDeque};

mod secret_string_opt {
    use super::{Deserialize, Deserializer, SecretString, Serializer};

    pub fn serialize<S>(value: &Option<SecretString>, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        match value {
            Some(secret) => serializer.serialize_some(secret.as_str()),
            None => serializer.serialize_none(),
        }
    }

    pub fn deserialize<'de, D>(deserializer: D) -> Result<Option<SecretString>, D::Error>
    where
        D: Deserializer<'de>,
    {
        Option::<String>::deserialize(deserializer).map(|opt| opt.map(SecretString::new))
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeConfigAutoAddSettings {
    pub auto_add_config: u8,
    pub auto_add_max_hops: u8,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeConfigTuningParams {
    pub rx_delay_base_milli: u32,
    pub airtime_factor_milli: u32,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeConfig {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub public_key: Option<String>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        with = "secret_string_opt"
    )]
    pub private_key: Option<SecretString>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub radio_settings: Option<NodeConfigRadioSettings>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub position_settings: Option<NodeConfigPositionSettings>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub other_settings: Option<NodeConfigOtherSettings>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub path_hash_mode: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub client_repeat: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auto_add: Option<NodeConfigAutoAddSettings>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub default_flood_scope: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tuning_params: Option<NodeConfigTuningParams>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub channels: Option<Vec<NodeConfigChannel>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub contacts: Option<Vec<NodeConfigContact>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeConfigRadioSettings {
    pub frequency: u32,
    pub bandwidth: u32,
    pub spreading_factor: u8,
    pub coding_rate: u8,
    pub tx_power: i8,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeConfigPositionSettings {
    pub latitude: String,
    pub longitude: String,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeConfigOtherSettings {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub manual_add_contacts: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub advert_location_policy: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub telemetry_mode_base: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub telemetry_mode_location: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub telemetry_mode_environment: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub multi_acks: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub advertisement_type: Option<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeConfigChannel {
    pub name: String,
    pub secret: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeConfigContact {
    #[serde(rename = "type")]
    pub contact_type: u8,
    pub name: String,
    #[serde(default)]
    pub custom_name: Option<String>,
    pub public_key: String,
    pub flags: u8,
    pub latitude: String,
    pub longitude: String,
    pub last_advert: u32,
    pub last_modified: u32,
    #[serde(default)]
    pub out_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub path_hash_mode: Option<u8>,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ConfigSections {
    pub node_identity: bool,
    pub radio_settings: bool,
    pub position_settings: bool,
    pub other_settings: bool,
    pub channels: bool,
    pub contacts: bool,
}

impl ConfigSections {
    pub const fn all() -> Self {
        Self {
            node_identity: true,
            radio_settings: true,
            position_settings: true,
            other_settings: true,
            channels: true,
            contacts: true,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RadioField {
    Frequency,
    Bandwidth,
    SpreadingFactor,
    CodingRate,
    TxPower,
}

impl std::fmt::Display for RadioField {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Frequency => f.write_str("frequency"),
            Self::Bandwidth => f.write_str("bandwidth"),
            Self::SpreadingFactor => f.write_str("spreading factor"),
            Self::CodingRate => f.write_str("coding rate"),
            Self::TxPower => f.write_str("tx power"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum CoordinateField {
    PositionLatitude,
    PositionLongitude,
    ContactLatitude { name: String },
    ContactLongitude { name: String },
}

impl std::fmt::Display for CoordinateField {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::PositionLatitude => f.write_str("position latitude"),
            Self::PositionLongitude => f.write_str("position longitude"),
            Self::ContactLatitude { name } => write!(f, "contact latitude for {name}"),
            Self::ContactLongitude { name } => write!(f, "contact longitude for {name}"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ConfigImportStep {
    PrivateKey,
    NodeName,
    Position,
    OtherParameters,
    Channel { name: String },
    Contact { name: String },
    RadioParameters,
    TxPower,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ConfigImportPreview {
    pub channels_overwrite_existing: bool,
}

#[derive(Debug, Clone)]
pub enum ImportAction {
    IdentitySwitchover(PrivateKeyBytes),
    NodeName(String),
    Coordinates {
        latitude_e6: i32,
        longitude_e6: i32,
    },
    OtherParams {
        intent: OtherParamsIntent,
        config: OtherParamsConfig,
    },
    PathHashMode(RoutingHashWidth),
    AutoAdd(AutoAddConfig),
    DefaultFloodScope {
        name: String,
        scope_key: Option<Secret<[u8; 16]>>,
    },
    TuningParams(NodeConfigTuningParams),
    Radio {
        settings: NodeConfigRadioSettings,
        client_repeat: Option<bool>,
    },
    TxPower(i8),
    Channel(ChannelInfo),
    Contact(MeshContact),
}

impl ImportAction {
    pub(crate) fn wire_command(&self) -> Option<Command> {
        match self {
            Self::NodeName(name) => Some(Command::SetName { name: name.clone() }),
            Self::Coordinates {
                latitude_e6,
                longitude_e6,
            } => Some(Command::SetCoordinates {
                latitude_e6: *latitude_e6,
                longitude_e6: *longitude_e6,
            }),
            Self::OtherParams { config, .. } => Some(Command::SetOtherParams { config: *config }),
            Self::PathHashMode(width) => Some(Command::SetPathHashMode { width: *width }),
            Self::AutoAdd(cfg) => Some(Command::SetAutoAddConfig(*cfg)),
            Self::DefaultFloodScope { name, scope_key } => Some(Command::SetDefaultFloodScope {
                name: name.clone(),
                scope_key: scope_key.clone(),
            }),
            Self::TuningParams(tp) => Some(Command::SetTuningParams(TuningParams {
                rx_delay_base_milli: tp.rx_delay_base_milli,
                airtime_factor_milli: tp.airtime_factor_milli,
            })),
            Self::Radio {
                settings,
                client_repeat,
            } => Some(Command::SetRadio {
                frequency_khz: settings.frequency,
                bandwidth_hz: settings.bandwidth,
                spreading_factor: settings.spreading_factor,
                coding_rate: settings.coding_rate,
                client_repeat: *client_repeat,
            }),
            Self::TxPower(power) => Some(Command::SetTxPower { power: *power }),
            Self::Channel(info) => Some(Command::SetChannel {
                index: info.index,
                name: truncate_node_name(&info.name),
                secret: info.secret.clone(),
            }),
            Self::Contact(c) => Some(Command::UpdateContact(c.clone())),
            Self::IdentitySwitchover(_) => None,
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct ConfigImportPlanOptions<'a> {
    pub firmware_version: Option<u8>,
    pub current_path_hash_mode: Option<u8>,
    pub allowed_repeat_freq_ranges: Option<&'a [(u32, u32)]>,
    pub existing_contact_custom_names: Option<&'a BTreeMap<[u8; 32], String>>,
    pub force_write_channels_and_contacts: bool,
    pub include_identity_switchover: bool,
}

impl Default for ConfigImportPlanOptions<'_> {
    fn default() -> Self {
        Self {
            firmware_version: None,
            current_path_hash_mode: None,
            allowed_repeat_freq_ranges: None,
            existing_contact_custom_names: None,
            force_write_channels_and_contacts: false,
            include_identity_switchover: true,
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub fn plan_config_import(
    config: &NodeConfig,
    sections: ConfigSections,
    max_channels: u8,
    max_contacts: usize,
    max_tx_power: i8,
    existing_channels: &[ChannelInfo],
    existing_contacts: &BTreeMap<[u8; 32], MeshContact>,
    live_self_public_key: Option<[u8; 32]>,
    current_self_info: Option<&SelfInfo>,
    base_other_params: Option<OtherParamsConfig>,
    live_client_repeat: Option<bool>,
) -> Result<VecDeque<ImportAction>, OpError> {
    plan_config_import_with_options(
        config,
        sections,
        max_channels,
        max_contacts,
        max_tx_power,
        existing_channels,
        existing_contacts,
        live_self_public_key,
        current_self_info,
        base_other_params,
        live_client_repeat,
        ConfigImportPlanOptions::default(),
    )
}

#[allow(clippy::too_many_arguments)]
pub fn plan_config_import_with_options(
    config: &NodeConfig,
    sections: ConfigSections,
    max_channels: u8,
    max_contacts: usize,
    max_tx_power: i8,
    existing_channels: &[ChannelInfo],
    existing_contacts: &BTreeMap<[u8; 32], MeshContact>,
    live_self_public_key: Option<[u8; 32]>,
    current_self_info: Option<&SelfInfo>,
    base_other_params: Option<OtherParamsConfig>,
    live_client_repeat: Option<bool>,
    options: ConfigImportPlanOptions<'_>,
) -> Result<VecDeque<ImportAction>, OpError> {
    let mut actions = VecDeque::new();

    if sections.node_identity {
        actions.extend(plan_identity_actions(
            config,
            options.include_identity_switchover,
            current_self_info,
        )?);
    }
    if sections.position_settings {
        actions.extend(plan_position_actions(config, current_self_info)?);
    }
    if sections.other_settings {
        actions.extend(plan_other_settings_actions(
            config,
            base_other_params,
            &options,
        )?);
    }

    let validated_radio = if sections.radio_settings
        && let Some(radio) = config.radio_settings
    {
        Some(plan_radio_settings(radio, max_tx_power)?)
    } else {
        None
    };

    if sections.channels
        && let Some(channels) = &config.channels
    {
        let (writes, _) = plan_channel_writes_inner(
            channels,
            max_channels,
            existing_channels,
            options.force_write_channels_and_contacts,
        )?;
        actions.extend(writes.into_iter().map(ImportAction::Channel));
    }

    if sections.contacts
        && let Some(contacts) = &config.contacts
    {
        let mut self_keys = Vec::new();
        self_keys.extend(live_self_public_key);
        self_keys.extend(
            config
                .public_key
                .as_deref()
                .and_then(decode_hex_array::<32>),
        );
        let records = plan_contact_records(
            contacts,
            max_contacts,
            existing_contacts,
            options.existing_contact_custom_names,
            &self_keys,
            options.force_write_channels_and_contacts,
        )?;
        actions.extend(records.into_iter().map(ImportAction::Contact));
    }

    if let Some(r) = validated_radio {
        actions.extend(plan_radio_actions(
            config.client_repeat,
            r,
            current_self_info,
            live_client_repeat,
            options.allowed_repeat_freq_ranges,
        ));
    }

    Ok(actions)
}

fn plan_identity_actions(
    config: &NodeConfig,
    include_identity_switchover: bool,
    current_self_info: Option<&SelfInfo>,
) -> Result<Vec<ImportAction>, OpError> {
    let mut actions = Vec::new();
    if include_identity_switchover && let Some(key) = plan_private_key(config)? {
        actions.push(ImportAction::IdentitySwitchover(key));
    }
    if let Some(name) = &config.name {
        let truncated = utf8_prefix(name, protocol_limits::MAX_USABLE_NAME_BYTES);
        if current_self_info.is_none_or(|c| truncated != c.name) {
            actions.push(ImportAction::NodeName(truncated.to_owned()));
        }
    }
    Ok(actions)
}

fn plan_position_actions(
    config: &NodeConfig,
    current_self_info: Option<&SelfInfo>,
) -> Result<Vec<ImportAction>, OpError> {
    let Some(pos) = &config.position_settings else {
        return Ok(Vec::new());
    };
    let lat = validated_coordinate(
        &pos.latitude,
        CoordinateField::PositionLatitude,
        LATITUDE_MIN_DEG..=LATITUDE_MAX_DEG,
    )?;
    let lon = validated_coordinate(
        &pos.longitude,
        CoordinateField::PositionLongitude,
        LONGITUDE_MIN_DEG..=LONGITUDE_MAX_DEG,
    )?;
    let (Some(latitude_e6), Some(longitude_e6)) =
        (scaled_latitude_e6(lat), scaled_longitude_e6(lon))
    else {
        return Ok(Vec::new());
    };
    let changed = current_self_info
        .is_none_or(|c| latitude_e6 != c.latitude_e6 || longitude_e6 != c.longitude_e6);
    Ok(changed
        .then_some(ImportAction::Coordinates {
            latitude_e6,
            longitude_e6,
        })
        .into_iter()
        .collect())
}

fn plan_other_params_action(
    o: NodeConfigOtherSettings,
    base_other_params: Option<OtherParamsConfig>,
) -> Option<ImportAction> {
    let intent = OtherParamsIntent {
        manual_add_contacts: o.manual_add_contacts.map(|v| v != 0),
        telemetry_mode_base: o.telemetry_mode_base,
        telemetry_mode_location: o.telemetry_mode_location,
        telemetry_mode_environment: o.telemetry_mode_environment,
        advertisement_location_policy: o.advert_location_policy,
        multi_acks: o.multi_acks,
    };
    if intent.is_empty() {
        return None;
    }
    let config = match base_other_params {
        Some(cur) => {
            let cfg = intent.apply_to(cur);
            (cfg != cur).then_some(cfg)?
        }
        None => intent.apply_to(OtherParamsConfig::default()),
    };
    Some(ImportAction::OtherParams { intent, config })
}

fn plan_other_settings_actions(
    config: &NodeConfig,
    base_other_params: Option<OtherParamsConfig>,
    options: &ConfigImportPlanOptions<'_>,
) -> Result<Vec<ImportAction>, OpError> {
    let mut actions = Vec::new();
    let fw_at_least = |min| options.firmware_version.is_none_or(|fw| fw >= min);
    if let Some(o) = config.other_settings
        && let Some(action) = plan_other_params_action(o, base_other_params)
    {
        actions.push(action);
    }
    if let Some(mode) = config.path_hash_mode
        && fw_at_least(PATH_HASH_MODE_MIN_FW)
    {
        let width = RoutingHashWidth::from_wire_mode(mode).ok_or(OpError::InvalidInput)?;
        if options.current_path_hash_mode.is_none_or(|cur| cur != mode) {
            actions.push(ImportAction::PathHashMode(width));
        }
    }
    if let Some(aa) = config.auto_add
        && fw_at_least(AUTO_ADD_MIN_FIRMWARE_VERSION)
    {
        actions.push(ImportAction::AutoAdd(AutoAddConfig {
            bitmask: aa.auto_add_config,
            max_hops: aa.auto_add_max_hops.min(AUTO_ADD_MAX_HOPS_LIMIT),
        }));
    }
    if let Some(raw_scope) = config.default_flood_scope.as_deref()
        && fw_at_least(PATH_HASH_MODE_MIN_FW)
    {
        let (name, scope_key) = match truncate_default_flood_scope_name(Some(raw_scope)) {
            Some(name) => {
                let key = meshcore::derive_scope_key(&name).ok_or(OpError::InvalidInput)?;
                (name, Some(Secret::new(key)))
            }
            None => (String::new(), None),
        };
        actions.push(ImportAction::DefaultFloodScope { name, scope_key });
    }
    if let Some(tp) = config.tuning_params {
        actions.push(ImportAction::TuningParams(tp));
    }
    Ok(actions)
}

fn plan_radio_actions(
    requested_repeat: Option<bool>,
    r: NodeConfigRadioSettings,
    current_self_info: Option<&SelfInfo>,
    live_client_repeat: Option<bool>,
    allowed_repeat_freq_ranges: Option<&[(u32, u32)]>,
) -> Vec<ImportAction> {
    let mut actions = Vec::new();
    let resolved_repeat = requested_repeat.or(live_client_repeat).map(|rep| {
        rep && crate::radio_presets::is_valid_repeat_frequency_with_ranges(
            r.frequency,
            allowed_repeat_freq_ranges,
        )
    });
    let repeat_changed = requested_repeat.is_some() && resolved_repeat != live_client_repeat;
    let params_changed = current_self_info.is_none_or(|c| {
        let mut expected = build_radio_settings(c);
        expected.tx_power = r.tx_power;
        r != expected
    });
    if repeat_changed || params_changed {
        actions.push(ImportAction::Radio {
            settings: r,
            client_repeat: resolved_repeat,
        });
    }
    if current_self_info.is_none_or(|c| r.tx_power != c.tx_power) {
        actions.push(ImportAction::TxPower(r.tx_power));
    }
    actions
}

fn plan_private_key(config: &NodeConfig) -> Result<Option<PrivateKeyBytes>, OpError> {
    let Some(secret) = &config.private_key else {
        return Ok(None);
    };
    let hex = secret.as_str();
    let Some(bytes) = decode_hex_array::<64>(hex) else {
        return Err(OpError::InvalidPrivateKey {
            hex_length: u32::try_from(hex.len()).unwrap_or(u32::MAX),
        });
    };
    Ok(Some(PrivateKeyBytes(bytes)))
}

fn validated_coordinate(
    raw: &str,
    field: CoordinateField,
    range: std::ops::RangeInclusive<f64>,
) -> Result<f64, OpError> {
    let value = raw
        .parse::<f64>()
        .ok()
        .filter(|v| v.is_finite() && range.contains(v))
        .ok_or(OpError::InvalidCoordinate { field })?;
    Ok(value)
}

fn plan_radio_settings(
    r: NodeConfigRadioSettings,
    max_tx_power: i8,
) -> Result<NodeConfigRadioSettings, OpError> {
    crate::radio_presets::validate_radio_params(
        r.frequency,
        r.bandwidth,
        r.spreading_factor,
        r.coding_rate,
        Some(r.tx_power),
        max_tx_power,
    )?;
    Ok(r)
}

pub fn plan_channel_writes(
    channels: &[NodeConfigChannel],
    max_channels: u8,
    existing_channels: &[ChannelInfo],
) -> Result<(Vec<ChannelInfo>, bool), OpError> {
    plan_channel_writes_inner(channels, max_channels, existing_channels, false)
}

fn plan_channel_writes_inner(
    channels: &[NodeConfigChannel],
    max_channels: u8,
    existing_channels: &[ChannelInfo],
    force_write_matched: bool,
) -> Result<(Vec<ChannelInfo>, bool), OpError> {
    let mut hashtag_name_to_index: BTreeMap<String, u8> = BTreeMap::new();
    let mut secret_to_index: BTreeMap<[u8; 16], u8> = BTreeMap::new();
    let mut existing_by_index: BTreeMap<u8, (String, [u8; 16])> = BTreeMap::new();

    for slot in existing_channels {
        if slot.index >= max_channels || slot.name.is_empty() {
            continue;
        }
        let secret = *slot.secret;
        let truncated = utf8_prefix(&slot.name, protocol_limits::MAX_USABLE_NAME_BYTES);
        existing_by_index.insert(slot.index, (slot.name.clone(), secret));
        secret_to_index.insert(secret, slot.index);
        if slot.name.starts_with('#') {
            hashtag_name_to_index.insert(truncated.to_owned(), slot.index);
        }
    }
    let mut empty_indices: VecDeque<u8> = (0..max_channels)
        .filter(|index| !existing_by_index.contains_key(index))
        .collect();

    let mut writes = Vec::new();
    let mut overwrite = false;
    let mut planned_by_index = existing_by_index.clone();

    for (i, channel) in channels.iter().enumerate() {
        let Some(secret) = decode_hex_array::<16>(&channel.secret) else {
            return Err(OpError::InvalidChannelSecret {
                index: u32::try_from(i).unwrap_or(u32::MAX),
                hex_length: u32::try_from(channel.secret.len()).unwrap_or(u32::MAX),
            });
        };
        let lookup_name = utf8_prefix(&channel.name, protocol_limits::MAX_USABLE_NAME_BYTES);

        let target_index = if let Some(&slot_idx) = secret_to_index.get(&secret) {
            slot_idx
        } else if channel.name.starts_with('#')
            && let Some(&slot_idx) = hashtag_name_to_index.get(lookup_name)
        {
            slot_idx
        } else if let Some(empty) = empty_indices.pop_front() {
            empty
        } else {
            return Err(OpError::NoAvailableChannelSlot {
                name: channel.name.clone(),
            });
        };

        let mut record_slot = |idx: u8| {
            if channel.name.starts_with('#') {
                hashtag_name_to_index.insert(lookup_name.to_owned(), idx);
            }
            secret_to_index.insert(secret, idx);
        };
        if !force_write_matched
            && let Some((planned_name, planned_secret)) = planned_by_index.get(&target_index)
            && planned_name == lookup_name
            && *planned_secret == secret
        {
            record_slot(target_index);
            continue;
        }
        if let Some((orig_name, orig_secret)) = existing_by_index.get(&target_index)
            && (orig_name != lookup_name || *orig_secret != secret)
        {
            overwrite = true;
        }
        record_slot(target_index);
        planned_by_index.insert(target_index, (lookup_name.to_owned(), secret));

        writes.push(ChannelInfo {
            index: target_index,
            name: channel.name.clone(),
            secret: meshcore::Secret::new(secret),
        });
    }

    Ok((writes, overwrite))
}

fn normalized_custom_name(raw: Option<&str>) -> Option<&str> {
    raw.map(str::trim).filter(|s| !s.is_empty())
}

pub(crate) fn extract_contact_custom_names(
    contacts: &[NodeConfigContact],
) -> BTreeMap<[u8; 32], String> {
    let mut latest: BTreeMap<[u8; 32], (u32, Option<String>)> = BTreeMap::new();
    for contact in contacts {
        let Some(pk) = decode_hex_array::<32>(&contact.public_key) else {
            continue;
        };
        let nick = normalized_custom_name(contact.custom_name.as_deref()).map(ToOwned::to_owned);
        match latest.get_mut(&pk) {
            Some((prev_mod, prev_nick)) if contact.last_modified >= *prev_mod => {
                *prev_mod = contact.last_modified;
                *prev_nick = nick;
            }
            Some(_) => {}
            None => {
                latest.insert(pk, (contact.last_modified, nick));
            }
        }
    }
    latest
        .into_iter()
        .filter_map(|(pk, (_, nick))| Some((pk, nick?)))
        .collect()
}

fn plan_contact_records(
    contacts: &[NodeConfigContact],
    max_contacts: usize,
    existing_contacts: &BTreeMap<[u8; 32], MeshContact>,
    existing_custom_names: Option<&BTreeMap<[u8; 32], String>>,
    self_keys: &[[u8; 32]],
    force_write_matched: bool,
) -> Result<Vec<MeshContact>, OpError> {
    let v_keys: Vec<[u8; 32]> = self_keys
        .iter()
        .filter_map(|pk| zc_vcontact_public_key(pk.as_slice()))
        .collect();
    let is_v_contact = |pk: &[u8; 32]| v_keys.contains(pk);

    let filtered_existing: BTreeMap<[u8; 32], &MeshContact> = existing_contacts
        .iter()
        .filter(|(pk, _)| !is_v_contact(pk))
        .map(|(pk, c)| (*pk, c))
        .collect();

    let mut by_key: BTreeMap<[u8; 32], &NodeConfigContact> = BTreeMap::new();
    let mut order: Vec<[u8; 32]> = Vec::new();

    for contact in contacts {
        let Some(public_key) = decode_hex_array::<32>(&contact.public_key) else {
            return Err(OpError::InvalidContactPublicKey {
                name: contact.name.clone(),
            });
        };
        if is_v_contact(&public_key) {
            continue;
        }
        if let Some(existing) = by_key.get_mut(&public_key) {
            if contact.last_modified >= existing.last_modified {
                *existing = contact;
            }
        } else {
            by_key.insert(public_key, contact);
            order.push(public_key);
        }
    }

    let new_key_count = order
        .iter()
        .filter(|pk| !filtered_existing.contains_key(*pk))
        .count();
    let available_slots = max_contacts.saturating_sub(filtered_existing.len());
    if new_key_count > available_slots {
        return Err(OpError::ContactCapacityExceeded {
            needed: u32::try_from(new_key_count).unwrap_or(u32::MAX),
            available: u32::try_from(available_slots).unwrap_or(u32::MAX),
        });
    }

    let mut records = Vec::new();
    for pk in order {
        let cfg = by_key[&pk];
        let record = build_contact_record(cfg, pk)?;
        let custom_name_changed =
            normalized_custom_name(cfg.custom_name.as_deref()).is_some_and(|want| {
                existing_custom_names
                    .and_then(|m| m.get(&pk))
                    .map(String::as_str)
                    != Some(want)
            });
        if !force_write_matched
            && !custom_name_changed
            && let Some(existing) = filtered_existing.get(&pk)
            && persisted_contact_fields_match(existing, &record)
        {
            continue;
        }
        records.push(record);
    }
    Ok(records)
}

fn persisted_contact_fields_match(existing: &MeshContact, record: &MeshContact) -> bool {
    existing.contact_type == record.contact_type
        && existing.flags == record.flags
        && existing.out_path == record.out_path
        && utf8_prefix(
            &existing.advertised_name,
            protocol_limits::MAX_USABLE_NAME_BYTES,
        ) == utf8_prefix(
            &record.advertised_name,
            protocol_limits::MAX_USABLE_NAME_BYTES,
        )
        && existing.last_advertisement_secs == record.last_advertisement_secs
        && existing.latitude_e6 == record.latitude_e6
        && existing.longitude_e6 == record.longitude_e6
}

fn parse_scaled_coord(
    raw: &str,
    scale: fn(f64) -> Option<i32>,
    field: impl FnOnce() -> CoordinateField,
) -> Result<i32, OpError> {
    raw.parse::<f64>()
        .ok()
        .and_then(scale)
        .ok_or_else(|| OpError::InvalidCoordinate { field: field() })
}

fn build_contact_record(
    contact: &NodeConfigContact,
    public_key: [u8; 32],
) -> Result<MeshContact, OpError> {
    let out_path = resolve_out_path(contact)?;
    let latitude_e6 = parse_scaled_coord(&contact.latitude, scaled_latitude_e6, || {
        CoordinateField::ContactLatitude {
            name: contact.name.clone(),
        }
    })?;
    let longitude_e6 = parse_scaled_coord(&contact.longitude, scaled_longitude_e6, || {
        CoordinateField::ContactLongitude {
            name: contact.name.clone(),
        }
    })?;
    Ok(MeshContact {
        public_key,
        contact_type: ContactType::from_byte(contact.contact_type),
        flags: ContactFlags(contact.flags),
        out_path,
        advertised_name: contact.name.clone(),
        last_advertisement_secs: contact.last_advert,
        latitude_e6,
        longitude_e6,
        last_modified_secs: contact.last_modified,
    })
}

fn resolve_out_path(contact: &NodeConfigContact) -> Result<meshcore::MeshPath, OpError> {
    let Some(path_hex) = &contact.out_path else {
        return Ok(meshcore::MeshPath::flood());
    };
    if path_hex.is_empty() {
        return meshcore::MeshPath::direct(1, Vec::new()).map_err(|_| OpError::InvalidOutPath {
            name: contact.name.clone(),
        });
    }
    let Some(path_data) = decode_hex_vec(path_hex) else {
        return Err(OpError::InvalidOutPath {
            name: contact.name.clone(),
        });
    };
    let mode = contact.path_hash_mode.unwrap_or(0);
    if mode > MAX_PATH_HASH_MODE {
        return Err(OpError::InvalidPathHashMode {
            name: contact.name.clone(),
            mode,
        });
    }
    meshcore::MeshPath::direct(mode + 1, path_data).map_err(|_| OpError::InvalidOutPath {
        name: contact.name.clone(),
    })
}

pub fn build_radio_settings(info: &SelfInfo) -> NodeConfigRadioSettings {
    NodeConfigRadioSettings {
        frequency: info.radio_frequency_khz,
        bandwidth: info.radio_bandwidth_hz,
        spreading_factor: info.radio_spreading_factor,
        coding_rate: info.radio_coding_rate,
        tx_power: info.tx_power,
    }
}

pub fn build_other_settings(info: &SelfInfo) -> NodeConfigOtherSettings {
    NodeConfigOtherSettings {
        manual_add_contacts: Some(u8::from(info.other_params.manual_add_contacts)),
        advert_location_policy: Some(info.other_params.advertisement_location_policy),
        telemetry_mode_base: Some(info.other_params.telemetry_mode_base),
        telemetry_mode_location: Some(info.other_params.telemetry_mode_location),
        telemetry_mode_environment: Some(info.other_params.telemetry_mode_environment),
        multi_acks: Some(info.other_params.multi_acks),
        advertisement_type: Some(info.advertisement_type.as_byte()),
    }
}

pub fn build_contact_config(contact: &MeshContact) -> NodeConfigContact {
    build_contact_config_with_nickname(contact, None)
}

pub fn build_contact_config_with_nickname(
    contact: &MeshContact,
    nickname: Option<&str>,
) -> NodeConfigContact {
    let is_flood = contact.out_path.is_flood();
    let out_path = (!is_flood).then(|| encode_hex_lower(contact.out_path.bytes()));
    let path_hash_mode = contact.out_path.hash_size().map(|hs| hs - 1);

    NodeConfigContact {
        contact_type: contact.contact_type.as_byte(),
        name: contact.advertised_name.clone(),
        custom_name: normalized_custom_name(nickname).map(ToOwned::to_owned),
        public_key: encode_hex_lower(&contact.public_key),
        flags: contact.flags.0,
        latitude: format!("{}", contact.latitude()),
        longitude: format!("{}", contact.longitude()),
        last_advert: contact.last_advertisement_secs,
        last_modified: contact.last_modified_secs,
        out_path,
        path_hash_mode,
    }
}

pub fn build_contacts_for_export(
    contacts: &[MeshContact],
    self_public_key: &[u8; 32],
) -> Vec<NodeConfigContact> {
    build_contacts_for_export_with_nicknames(contacts, self_public_key, &BTreeMap::new())
}

pub fn build_contacts_for_export_with_nicknames(
    contacts: &[MeshContact],
    self_public_key: &[u8; 32],
    nicknames: &BTreeMap<[u8; 32], String>,
) -> Vec<NodeConfigContact> {
    let v_key = zc_vcontact_public_key(self_public_key.as_slice());
    contacts
        .iter()
        .filter(|c| v_key.is_none_or(|vk| c.public_key != vk))
        .map(|c| {
            let nick = nicknames.get(&c.public_key).map(String::as_str);
            build_contact_config_with_nickname(c, nick)
        })
        .collect()
}

pub(crate) fn decode_hex_vec(hex: &str) -> Option<Vec<u8>> {
    decode_hex(hex).ok()
}

pub(crate) fn decode_hex_array<const N: usize>(hex: &str) -> Option<[u8; N]> {
    decode_hex_vec(hex)?.try_into().ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use meshcore::{MeshPath, Secret};
    use serde_json::{Value, json};

    #[test]
    fn official_node_config_json_wire_format_roundtrip_parity() {
        let priv_hex = "42".repeat(64);
        let pub_hex = "11".repeat(32);
        let peer_direct_pk = "aa".repeat(32);
        let peer_flood_pk = "bb".repeat(32);
        let peer_multihash_pk = "cc".repeat(32);

        let official_json = json!({
            "name": "OpsCompanion",
            "public_key": pub_hex,
            "private_key": priv_hex,
            "radio_settings": {
                "frequency": 910525,
                "bandwidth": 62500,
                "spreading_factor": 7,
                "coding_rate": 5,
                "tx_power": 22
            },
            "position_settings": {
                "latitude": "37.7749",
                "longitude": "-122.4194"
            },
            "other_settings": {
                "manual_add_contacts": 1,
                "advert_location_policy": 2,
                "telemetry_mode_base": 2,
                "telemetry_mode_location": 1,
                "telemetry_mode_environment": 0,
                "multi_acks": 1,
                "advertisement_type": 1
            },
            "channels": [
                {
                    "name": "Public",
                    "secret": "8b3387e9c5cdea6ac9e5edbaa115cd72"
                },
                {
                    "name": "#ops",
                    "secret": "101112131415161718191a1b1c1d1e1f"
                }
            ],
            "contacts": [
                {
                    "type": 1,
                    "name": "DirectPeer",
                    "custom_name": "OpsLead",
                    "public_key": peer_direct_pk,
                    "flags": 1,
                    "latitude": "37.77",
                    "longitude": "-122.42",
                    "last_advert": 1_700_000_100u32,
                    "last_modified": 1_700_000_200u32,
                    "out_path": "0a1b",
                    "path_hash_mode": 0
                },
                {
                    "type": 2,
                    "name": "FloodRepeater",
                    "custom_name": null,
                    "public_key": peer_flood_pk,
                    "flags": 0,
                    "latitude": "0",
                    "longitude": "0",
                    "last_advert": 1_700_000_110u32,
                    "last_modified": 1_700_000_120u32,
                    "out_path": null
                },
                {
                    "type": 3,
                    "name": "MultiHashRoom",
                    "custom_name": null,
                    "public_key": peer_multihash_pk,
                    "flags": 0,
                    "latitude": "40.7128",
                    "longitude": "-74.006",
                    "last_advert": 1_700_000_130u32,
                    "last_modified": 1_700_000_140u32,
                    "out_path": "a1b2c3d4",
                    "path_hash_mode": 1
                }
            ]
        });

        let parsed: NodeConfig = serde_json::from_value(official_json.clone()).unwrap();
        let dbg = format!("{parsed:?}");
        assert!(dbg.contains("[REDACTED]"));
        assert!(!dbg.contains(&priv_hex));

        let reserialized: Value = serde_json::to_value(&parsed).unwrap();
        assert_eq!(reserialized, official_json);

        let reparsed: NodeConfig =
            serde_json::from_str(&serde_json::to_string(&parsed).unwrap()).unwrap();
        assert_eq!(reparsed, parsed);

        let actions = plan_config_import(
            &parsed,
            ConfigSections::all(),
            8,
            100,
            22,
            &[],
            &BTreeMap::new(),
            None,
            None,
            None,
            None,
        )
        .unwrap();

        let planned_contacts: Vec<&MeshContact> = actions
            .iter()
            .filter_map(|a| match a {
                ImportAction::Contact(c) => Some(c),
                _ => None,
            })
            .collect();
        assert_eq!(planned_contacts.len(), 3);
        assert_eq!(
            planned_contacts[0].out_path,
            MeshPath::direct(1, vec![0x0a, 0x1b]).unwrap()
        );
        assert!(planned_contacts[1].out_path.is_flood());
        assert_eq!(
            planned_contacts[2].out_path,
            MeshPath::direct(2, vec![0xa1, 0xb2, 0xc3, 0xd4]).unwrap()
        );

        let exported_contacts: Vec<NodeConfigContact> = planned_contacts
            .iter()
            .map(|c| build_contact_config(c))
            .collect();
        assert_eq!(exported_contacts[0].out_path.as_deref(), Some("0a1b"));
        assert_eq!(exported_contacts[0].path_hash_mode, Some(0));
        assert_eq!(exported_contacts[1].out_path, None);
        assert_eq!(exported_contacts[1].path_hash_mode, None);
        assert_eq!(exported_contacts[2].out_path.as_deref(), Some("a1b2c3d4"));
        assert_eq!(exported_contacts[2].path_hash_mode, Some(1));

        let exported_flood_json = serde_json::to_value(&exported_contacts[1]).unwrap();
        assert!(exported_flood_json.get("path_hash_mode").is_none());
        assert_eq!(exported_flood_json.get("out_path"), Some(&Value::Null));
        assert_eq!(exported_flood_json.get("type"), Some(&json!(2)));
    }

    #[test]
    fn official_node_config_sparse_and_builders_roundtrip() {
        let minimal: NodeConfig = serde_json::from_str("{}").unwrap();
        assert_eq!(serde_json::to_value(&minimal).unwrap(), json!({}));

        let info = SelfInfo {
            advertisement_type: ContactType::Chat,
            tx_power: 20,
            max_tx_power: 22,
            public_key: [0x22; 32],
            latitude_e6: 37_774_900,
            longitude_e6: -122_419_400,
            other_params: OtherParamsConfig {
                manual_add_contacts: true,
                telemetry_mode_base: 2,
                telemetry_mode_location: 1,
                telemetry_mode_environment: 0,
                advertisement_location_policy: 1,
                multi_acks: 2,
            },
            radio_frequency_khz: 906_875,
            radio_bandwidth_hz: 250_000,
            radio_spreading_factor: 11,
            radio_coding_rate: 5,
            name: "BuilderNode".to_owned(),
        };

        let built = NodeConfig {
            name: Some(info.name.clone()),
            public_key: Some(encode_hex_lower(&info.public_key)),
            private_key: None,
            radio_settings: Some(build_radio_settings(&info)),
            position_settings: Some(NodeConfigPositionSettings {
                latitude: format!("{}", info.latitude()),
                longitude: format!("{}", info.longitude()),
            }),
            other_settings: Some(build_other_settings(&info)),
            channels: Some(vec![NodeConfigChannel {
                name: "Public".to_owned(),
                secret: encode_hex_lower(&[0x8b; 16]),
            }]),
            contacts: Some(vec![build_contact_config(&MeshContact {
                public_key: [0x33; 32],
                contact_type: ContactType::Chat,
                flags: ContactFlags(0),
                out_path: MeshPath::direct(1, Vec::new()).unwrap(),
                advertised_name: "ZeroHop".to_owned(),
                last_advertisement_secs: 100,
                latitude_e6: 0,
                longitude_e6: 0,
                last_modified_secs: 200,
            })]),
            ..NodeConfig::default()
        };

        let encoded = serde_json::to_string(&built).unwrap();
        let raw_val: Value = serde_json::from_str(&encoded).unwrap();
        assert!(raw_val.get("private_key").is_none());
        assert_eq!(raw_val["contacts"][0]["out_path"], json!(""));
        assert_eq!(raw_val["contacts"][0]["path_hash_mode"], json!(0));

        let decoded: NodeConfig = serde_json::from_str(&encoded).unwrap();
        assert_eq!(decoded, built);

        let existing_public = [ChannelInfo {
            index: 0,
            name: "Public".to_owned(),
            secret: Secret::new([0x8b; 16]),
        }];
        let (writes, overwrite) =
            plan_channel_writes(decoded.channels.as_deref().unwrap(), 8, &existing_public).unwrap();
        assert!(writes.is_empty());
        assert!(!overwrite);
    }

    #[test]
    fn build_contacts_for_export_excludes_virtual_local_cli_and_preserves_peer() {
        let self_pk = [0x44u8; 32];
        let v_pk = zc_vcontact_public_key(&self_pk).expect("valid 32-byte key");
        let peer_pk = [0x99u8; 32];
        let v_contact = MeshContact {
            public_key: v_pk,
            contact_type: ContactType::Chat,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: "Radio CLI".to_owned(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };
        let peer = MeshContact {
            public_key: peer_pk,
            contact_type: ContactType::Chat,
            flags: ContactFlags(1),
            out_path: MeshPath::direct(1, vec![0x0A, 0x0B]).unwrap(),
            advertised_name: "NormalPeer".to_owned(),
            last_advertisement_secs: 200,
            latitude_e6: 37_770_000,
            longitude_e6: -122_420_000,
            last_modified_secs: 250,
        };

        let exported = build_contacts_for_export(&[v_contact, peer], &self_pk);
        assert_eq!(exported.len(), 1);
        assert_eq!(exported[0].name, "NormalPeer");
        assert_eq!(exported[0].public_key, encode_hex_lower(&peer_pk));
        assert_eq!(exported[0].out_path.as_deref(), Some("0a0b"));
        assert_eq!(exported[0].path_hash_mode, Some(0));

        let json_val = serde_json::to_value(&exported[0]).unwrap();
        assert!(json_val.get("is_virtual_local_cli").is_none());
    }
}
