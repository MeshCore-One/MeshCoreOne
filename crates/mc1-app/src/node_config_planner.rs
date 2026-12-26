use crate::error::OpError;
use crate::settings::{
    LATITUDE_MAX_DEG, LATITUDE_MIN_DEG, LONGITUDE_MAX_DEG, LONGITUDE_MIN_DEG, scaled_latitude_e6,
    scaled_longitude_e6, truncate_node_name,
};
use crate::types::{OtherParamsIntent, PrivateKeyBytes, SecretString};
use mc1_store::store::watchlist::zc_vcontact_public_key;
pub(crate) use meshcore::encode_hex_lower;
use meshcore::{
    Command, ContactFlags, ContactType, MAX_PATH_HASH_MODE, MeshContact, OtherParamsConfig,
    SelfInfo, decode_hex, protocol_limits, utf8_prefix,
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

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeviceChannelSlot {
    pub index: u8,
    pub name: String,
    pub secret: [u8; 16],
    pub is_configured: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelWrite {
    pub index: u8,
    pub name: String,
    pub secret: [u8; 16],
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
    Radio {
        settings: NodeConfigRadioSettings,
        client_repeat: Option<bool>,
    },
    TxPower(i8),
    Channel(ChannelWrite),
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
            Self::Channel(w) => Some(Command::SetChannel {
                index: w.index,
                name: truncate_node_name(&w.name),
                secret: meshcore::Secret::new(w.secret),
            }),
            Self::Contact(c) => Some(Command::UpdateContact(c.clone())),
            Self::IdentitySwitchover(_) => None,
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
    existing_channels: &[DeviceChannelSlot],
    existing_contacts: &BTreeMap<[u8; 32], MeshContact>,
    live_self_public_key: Option<[u8; 32]>,
    current_self_info: Option<&SelfInfo>,
    base_other_params: Option<OtherParamsConfig>,
    live_client_repeat: Option<bool>,
) -> Result<VecDeque<ImportAction>, OpError> {
    let mut actions = VecDeque::new();

    if sections.node_identity {
        if let Some(key) = plan_private_key(config)? {
            actions.push_back(ImportAction::IdentitySwitchover(key));
        }
        if let Some(name) = &config.name {
            let truncated = utf8_prefix(name, protocol_limits::MAX_USABLE_NAME_BYTES);
            if current_self_info.is_none_or(|c| truncated != c.name) {
                actions.push_back(ImportAction::NodeName(truncated.to_owned()));
            }
        }
    }

    if sections.position_settings
        && let Some(pos) = &config.position_settings
    {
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
        if let (Some(latitude_e6), Some(longitude_e6)) =
            (scaled_latitude_e6(lat), scaled_longitude_e6(lon))
            && current_self_info
                .is_none_or(|c| latitude_e6 != c.latitude_e6 || longitude_e6 != c.longitude_e6)
        {
            actions.push_back(ImportAction::Coordinates {
                latitude_e6,
                longitude_e6,
            });
        }
    }

    if sections.other_settings
        && let Some(o) = config.other_settings
    {
        let intent = OtherParamsIntent {
            manual_add_contacts: o.manual_add_contacts.map(|v| v != 0),
            telemetry_mode_base: o.telemetry_mode_base,
            telemetry_mode_location: o.telemetry_mode_location,
            telemetry_mode_environment: o.telemetry_mode_environment,
            advertisement_location_policy: o.advert_location_policy,
            multi_acks: o.multi_acks,
        };
        if !intent.is_empty() {
            let has_private_key = actions
                .iter()
                .any(|a| matches!(a, ImportAction::IdentitySwitchover(_)));
            let effective_base = if has_private_key {
                None
            } else {
                base_other_params
            };
            let next = match effective_base {
                Some(cur) => {
                    let cfg = intent.apply_to(cur);
                    (cfg != cur).then_some(cfg)
                }
                None => Some(intent.apply_to(OtherParamsConfig::default())),
            };
            if let Some(config) = next {
                actions.push_back(ImportAction::OtherParams { intent, config });
            }
        }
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
        let (writes, _) = plan_channel_writes(channels, max_channels, existing_channels)?;
        actions.extend(writes.into_iter().map(ImportAction::Channel));
    }

    if sections.contacts
        && let Some(contacts) = &config.contacts
    {
        let mut self_keys = Vec::new();
        if let Some(live_pk) = live_self_public_key {
            self_keys.push(live_pk);
        }
        if let Some(file_pk) = config
            .public_key
            .as_deref()
            .and_then(decode_hex_array::<32>)
        {
            self_keys.push(file_pk);
        }
        let records = plan_contact_records(contacts, max_contacts, existing_contacts, &self_keys)?;
        actions.extend(records.into_iter().map(ImportAction::Contact));
    }

    if let Some(r) = validated_radio {
        if current_self_info.is_none_or(|c| {
            let mut expected = build_radio_settings(c);
            expected.tx_power = r.tx_power;
            r != expected
        }) {
            actions.push_back(ImportAction::Radio {
                settings: r,
                client_repeat: live_client_repeat.map(|live| {
                    live && crate::radio_presets::is_valid_repeat_frequency(r.frequency)
                }),
            });
        }
        if current_self_info.is_none_or(|c| r.tx_power != c.tx_power) {
            actions.push_back(ImportAction::TxPower(r.tx_power));
        }
    }

    Ok(actions)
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
    existing_channels: &[DeviceChannelSlot],
) -> Result<(Vec<ChannelWrite>, bool), OpError> {
    let mut hashtag_name_to_index: BTreeMap<String, u8> = BTreeMap::new();
    let mut secret_to_index: BTreeMap<[u8; 16], u8> = BTreeMap::new();
    let mut empty_indices: VecDeque<u8> = VecDeque::new();
    let mut existing_by_index: BTreeMap<u8, (String, [u8; 16])> = BTreeMap::new();

    for slot in existing_channels {
        if slot.index >= max_channels {
            continue;
        }
        if slot.is_configured {
            let truncated = utf8_prefix(&slot.name, protocol_limits::MAX_USABLE_NAME_BYTES);
            existing_by_index.insert(slot.index, (slot.name.clone(), slot.secret));
            secret_to_index.insert(slot.secret, slot.index);
            if slot.name.starts_with('#') {
                hashtag_name_to_index.insert(truncated.to_owned(), slot.index);
            }
        } else {
            empty_indices.push_back(slot.index);
        }
    }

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
        if let Some((planned_name, planned_secret)) = planned_by_index.get(&target_index)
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

        writes.push(ChannelWrite {
            index: target_index,
            name: channel.name.clone(),
            secret,
        });
    }

    Ok((writes, overwrite))
}

fn plan_contact_records(
    contacts: &[NodeConfigContact],
    max_contacts: usize,
    existing_contacts: &BTreeMap<[u8; 32], MeshContact>,
    self_keys: &[[u8; 32]],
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
        if let Some(existing) = filtered_existing.get(&pk)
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
    let is_flood = contact.out_path.is_flood();
    let out_path = (!is_flood).then(|| encode_hex_lower(contact.out_path.bytes()));
    let path_hash_mode = contact.out_path.hash_size().map(|hs| hs - 1);

    NodeConfigContact {
        contact_type: contact.contact_type.as_byte(),
        name: contact.advertised_name.clone(),
        custom_name: None,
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

pub(crate) fn decode_hex_vec(hex: &str) -> Option<Vec<u8>> {
    decode_hex(hex).ok()
}

pub(crate) fn decode_hex_array<const N: usize>(hex: &str) -> Option<[u8; N]> {
    decode_hex_vec(hex)?.try_into().ok()
}
