pub use mc1_store::codec::uuid_v4::UuidBytes;

use mc1_codecs::uniffi_meshcore::{MeshAckCode4, MeshPublicKeyPrefix6};
use meshcore::{
    AutoAddConfig, BatteryInfo, CliResponse, ContactFlags, ContactType, DeviceCapabilities,
    MessageSentInfo, Neighbour, NeighboursResponse, OtherParamsConfig, OutboundRoute,
    OwnerInfoResponse, PacketPath, RadioStats, RoutingHashWidth, SelfInfo, StatusResponse,
    StatusTail, TraceHashWidth, WireError,
};

type MeshStatusTailBytes8 = [u8; 8];
type MeshPublicKey32 = [u8; 32];

fn try_fixed<const N: usize>(bytes: Vec<u8>, label: &str) -> uniffi::Result<[u8; N]> {
    let len = bytes.len();
    bytes
        .try_into()
        .map_err(|_| uniffi::deps::anyhow::anyhow!("{label} must be {N} bytes, got {len}"))
}

uniffi::custom_type!(UuidBytes, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<16>(v, "UuidBytes"),
});

uniffi::custom_type!(MeshStatusTailBytes8, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<8>(v, "MeshStatusTailBytes8"),
});

uniffi::custom_type!(MeshPublicKey32, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<32>(v, "MeshPublicKey32"),
});

uniffi::custom_type!(ContactFlags, u8, {
    remote,
    lower: |v| v.0,
    try_lift: |v| Ok(ContactFlags(v)),
});

uniffi::use_remote_type!(mc1_codecs::MeshAckCode4);
uniffi::use_remote_type!(mc1_codecs::MeshPublicKeyPrefix6);
uniffi::use_remote_type!(mc1_codecs::ContactType);
uniffi::use_remote_type!(mc1_codecs::RoutingHashWidth);
uniffi::use_remote_type!(mc1_codecs::TraceHashWidth);
uniffi::use_remote_type!(mc1_codecs::OutboundRoute);
uniffi::use_remote_type!(mc1_codecs::PacketPath);
uniffi::use_remote_type!(mc1_codecs::BatteryInfo);
uniffi::use_remote_type!(mc1_codecs::Neighbour);

#[uniffi::remote(Enum)]
pub enum CliResponse {
    Ok,
    Error(String),
    UnknownCommand(String),
    Version(String),
    DeviceTime(String),
    Name(String),
    Radio {
        frequency: f64,
        bandwidth: f64,
        spreading_factor: i32,
        coding_rate: i32,
    },
    TxPower(i32),
    RepeatMode(bool),
    AdvertInterval(i32),
    FloodAdvertInterval(i32),
    FloodMax(i32),
    Latitude(f64),
    Longitude(f64),
    OwnerInfo(String),
    Raw(String),
}

#[uniffi::remote(Enum)]
pub enum StatusTail {
    Legacy48,
    Unresolved(MeshStatusTailBytes8),
    Room52 {
        posted_count: u16,
        post_push_count: u16,
    },
    Repeater56 {
        rx_airtime: u32,
        receive_errors: u32,
    },
}

#[uniffi::remote(Record)]
pub struct OtherParamsConfig {
    pub manual_add_contacts: bool,
    pub telemetry_mode_base: u8,
    pub telemetry_mode_location: u8,
    pub telemetry_mode_environment: u8,
    pub advertisement_location_policy: u8,
    pub multi_acks: u8,
}

#[uniffi::remote(Record)]
pub struct DeviceCapabilities {
    pub firmware_version: u8,
    pub max_contacts: u16,
    pub max_channels: u8,
    pub ble_pin: u32,
    pub firmware_build: String,
    pub model: String,
    pub version: String,
    pub client_repeat: bool,
    pub path_hash_mode: u8,
}

#[uniffi::remote(Record)]
pub struct AutoAddConfig {
    pub bitmask: u8,
    pub max_hops: u8,
}

#[uniffi::remote(Record)]
pub struct MessageSentInfo {
    pub route: u8,
    pub expected_ack: MeshAckCode4,
    pub suggested_timeout_ms: u32,
}

#[uniffi::remote(Record)]
pub struct SelfInfo {
    pub advertisement_type: ContactType,
    pub tx_power: i8,
    pub max_tx_power: i8,
    pub public_key: MeshPublicKey32,
    pub latitude_e6: i32,
    pub longitude_e6: i32,
    pub other_params: OtherParamsConfig,
    pub radio_frequency_khz: u32,
    pub radio_bandwidth_hz: u32,
    pub radio_spreading_factor: u8,
    pub radio_coding_rate: u8,
    pub name: String,
}

#[uniffi::remote(Record)]
pub struct StatusResponse {
    pub public_key_prefix: MeshPublicKeyPrefix6,
    pub battery_mv: u16,
    pub tx_queue_length: u16,
    pub noise_floor: i16,
    pub last_rssi: i16,
    pub packets_received: u32,
    pub packets_sent: u32,
    pub airtime: u32,
    pub uptime: u32,
    pub sent_flood: u32,
    pub sent_direct: u32,
    pub received_flood: u32,
    pub received_direct: u32,
    pub full_events: u16,
    pub last_snr_quarter_db: i16,
    pub direct_duplicates: u16,
    pub flood_duplicates: u16,
    pub tail: StatusTail,
}

#[uniffi::remote(Record)]
pub struct OwnerInfoResponse {
    pub firmware_version: String,
    pub node_name: String,
    pub owner_info: String,
}

#[uniffi::remote(Record)]
pub struct NeighboursResponse {
    pub public_key_prefix: MeshPublicKeyPrefix6,
    pub tag: MeshAckCode4,
    pub total_count: i16,
    pub neighbours: Vec<Neighbour>,
}

#[uniffi::remote(Record)]
pub struct RadioStats {
    pub noise_floor: i16,
    pub last_rssi: i8,
    pub last_snr_quarter_db: i8,
    pub tx_airtime_seconds: u32,
    pub rx_airtime_seconds: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Default, uniffi::Record)]
pub struct MeshPath {
    pub hash_size: u8,
    pub bytes: Vec<u8>,
}

impl From<meshcore::MeshPath> for MeshPath {
    fn from(path: meshcore::MeshPath) -> Self {
        Self {
            hash_size: path.hash_size().unwrap_or(0),
            bytes: path.bytes().to_vec(),
        }
    }
}

impl TryFrom<MeshPath> for meshcore::MeshPath {
    type Error = WireError;

    fn try_from(path: MeshPath) -> Result<Self, Self::Error> {
        if path.hash_size == 0 {
            return if path.bytes.is_empty() {
                Ok(Self::flood())
            } else {
                Err(WireError::InvalidPacketLength {
                    context: "flood path",
                    expected: 0,
                    actual: path.bytes.len(),
                })
            };
        }
        Self::direct(path.hash_size, path.bytes)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MeshContact {
    pub public_key: MeshPublicKey32,
    pub contact_type: ContactType,
    pub flags: ContactFlags,
    pub out_path: MeshPath,
    pub advertised_name: String,
    pub last_advertisement_secs: u32,
    pub latitude_e6: i32,
    pub longitude_e6: i32,
    pub last_modified_secs: u32,
}

impl From<meshcore::MeshContact> for MeshContact {
    fn from(c: meshcore::MeshContact) -> Self {
        Self {
            public_key: c.public_key,
            contact_type: c.contact_type,
            flags: c.flags,
            out_path: c.out_path.into(),
            advertised_name: c.advertised_name,
            last_advertisement_secs: c.last_advertisement_secs,
            latitude_e6: c.latitude_e6,
            longitude_e6: c.longitude_e6,
            last_modified_secs: c.last_modified_secs,
        }
    }
}

impl TryFrom<MeshContact> for meshcore::MeshContact {
    type Error = WireError;

    fn try_from(c: MeshContact) -> Result<Self, Self::Error> {
        Ok(Self {
            public_key: c.public_key,
            contact_type: c.contact_type,
            flags: c.flags,
            out_path: c.out_path.try_into()?,
            advertised_name: c.advertised_name,
            last_advertisement_secs: c.last_advertisement_secs,
            latitude_e6: c.latitude_e6,
            longitude_e6: c.longitude_e6,
            last_modified_secs: c.last_modified_secs,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PathInfo {
    pub public_key_prefix: MeshPublicKeyPrefix6,
    pub out_path: MeshPath,
    pub in_path: MeshPath,
}

impl From<meshcore::PathInfo> for PathInfo {
    fn from(info: meshcore::PathInfo) -> Self {
        Self {
            public_key_prefix: info.public_key_prefix,
            out_path: info.out_path.into(),
            in_path: info.in_path.into(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::MeshPath;
    use uniffi::{Lift, RustBuffer};

    fn lift_path(hash_size: u8, bytes: &[u8]) -> MeshPath {
        let mut buf = Vec::with_capacity(5 + bytes.len());
        buf.push(hash_size);
        buf.extend_from_slice(&(bytes.len() as i32).to_be_bytes());
        buf.extend_from_slice(bytes);
        <MeshPath as Lift<crate::UniFfiTag>>::try_lift(RustBuffer::from_vec(buf)).unwrap()
    }

    #[test]
    fn ffi_mesh_path_conversion_rejects_malformed_uniffi_buffers() {
        let bad_cases: &[(u8, &[u8])] = &[
            (0, &[0x11]),
            (4, &[0x11, 0x22, 0x33, 0x44]),
            (2, &[0x11, 0x22, 0x33]),
            (1, &[0xAA; 64]),
            (2, &[0xAA; 66]),
        ];
        for &(hash_size, bytes) in bad_cases {
            let lifted = lift_path(hash_size, bytes);
            assert!(
                meshcore::MeshPath::try_from(lifted).is_err(),
                "hash_size={hash_size}, len={}",
                bytes.len()
            );
        }
        let valid_flood = lift_path(0, &[]);
        assert_eq!(
            meshcore::MeshPath::try_from(valid_flood).unwrap(),
            meshcore::MeshPath::flood()
        );
        let valid_direct = lift_path(2, &[0x11, 0x22, 0x33, 0x44]);
        assert_eq!(
            meshcore::MeshPath::try_from(valid_direct).unwrap(),
            meshcore::MeshPath::direct(2, vec![0x11, 0x22, 0x33, 0x44]).unwrap()
        );
    }
}
