use meshcore::{
    BatteryInfo, BatteryStorage, ContactType, DiscoverResponse, Neighbour, OutboundRoute,
    PacketPath, RoutingHashWidth, RxLogPacketSummary, TelemetryResponse, TraceHashWidth,
    TraceHopEntry, TraceInfo,
    lpp::{LppDataPoint, LppSensorType, LppValue},
};

pub type MeshAckCode4 = [u8; 4];
pub type MeshPublicKeyPrefix6 = [u8; 6];

fn try_fixed<const N: usize>(bytes: Vec<u8>, label: &str) -> uniffi::Result<[u8; N]> {
    let len = bytes.len();
    bytes
        .try_into()
        .map_err(|_| uniffi::deps::anyhow::anyhow!("{label} must be {N} bytes, got {len}"))
}

uniffi::custom_type!(MeshAckCode4, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<4>(v, "MeshAckCode4"),
});

uniffi::custom_type!(MeshPublicKeyPrefix6, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<6>(v, "MeshPublicKeyPrefix6"),
});

#[uniffi::remote(Enum)]
pub enum ContactType {
    None,
    Chat,
    Repeater,
    Room,
    Sensor,
    Unknown(u8),
}

#[uniffi::remote(Enum)]
#[repr(u8)]
pub enum RoutingHashWidth {
    OneByte = 1,
    TwoByte = 2,
    ThreeByte = 3,
}

#[uniffi::remote(Enum)]
#[repr(u8)]
pub enum TraceHashWidth {
    OneByte = 1,
    TwoByte = 2,
    FourByte = 4,
    EightByte = 8,
}

#[uniffi::remote(Enum)]
pub enum OutboundRoute {
    Flood,
    Direct {
        hash_width: RoutingHashWidth,
        hops: Vec<Vec<u8>>,
    },
}

#[uniffi::remote(Enum)]
pub enum PacketPath {
    TraversedFloodHops {
        hash_width: RoutingHashWidth,
        hop_count: u8,
        hops: Vec<Vec<u8>>,
    },
    RemainingDirectHops {
        hash_width: RoutingHashWidth,
        hop_count: u8,
        hops: Vec<Vec<u8>>,
    },
    OutboundRoute {
        route: OutboundRoute,
    },
}

#[uniffi::remote(Enum)]
pub enum TraceHopEntry {
    Intermediate {
        hop_hash: Option<Vec<u8>>,
        snr_quarter_db: i8,
    },
    LocalReceiverSnr {
        snr_quarter_db: i8,
    },
}

#[uniffi::remote(Enum)]
#[repr(u8)]
pub enum LppSensorType {
    DigitalInput = 0,
    DigitalOutput = 1,
    AnalogInput = 2,
    AnalogOutput = 3,
    GenericSensor = 100,
    Illuminance = 101,
    Presence = 102,
    Temperature = 103,
    Humidity = 104,
    Accelerometer = 113,
    Barometer = 115,
    Voltage = 116,
    Current = 117,
    Frequency = 118,
    Percentage = 120,
    Altitude = 121,
    Load = 122,
    Concentration = 125,
    Power = 128,
    Distance = 130,
    Energy = 131,
    Direction = 132,
    UnixTime = 133,
    Gyrometer = 134,
    Colour = 135,
    Gps = 136,
    SwitchValue = 142,
    Polyline = 240,
}

#[uniffi::remote(Enum)]
pub enum LppValue {
    Digital(bool),
    Integer(i64),
    Float(f64),
    Vector3 {
        x: f64,
        y: f64,
        z: f64,
    },
    Gps {
        latitude: f64,
        longitude: f64,
        altitude: f64,
    },
    Rgb {
        red: u8,
        green: u8,
        blue: u8,
    },
    Timestamp(u32),
    Polyline(Vec<u8>),
}

#[uniffi::remote(Record)]
pub struct LppDataPoint {
    pub channel: u8,
    pub sensor_type: LppSensorType,
    pub value: LppValue,
}

#[uniffi::remote(Record)]
pub struct BatteryStorage {
    pub used_kb: u32,
    pub total_kb: u32,
}

#[uniffi::remote(Record)]
pub struct BatteryInfo {
    pub level_mv: u16,
    pub storage: Option<BatteryStorage>,
}

#[uniffi::remote(Record)]
pub struct TelemetryResponse {
    pub public_key_prefix: MeshPublicKeyPrefix6,
    pub tag: Option<MeshAckCode4>,
    pub raw_data: Vec<u8>,
}

#[uniffi::remote(Record)]
pub struct Neighbour {
    pub public_key_prefix: Vec<u8>,
    pub seconds_ago: u32,
    pub snr_quarter_db: i8,
}

#[uniffi::remote(Record)]
pub struct TraceInfo {
    pub tag: u32,
    pub auth_code: u32,
    pub flags: u8,
    pub path_length: u8,
    pub path: Vec<TraceHopEntry>,
}

#[uniffi::remote(Record)]
pub struct DiscoverResponse {
    pub node_type: ContactType,
    pub snr_in_quarter_db: i8,
    pub snr_quarter_db: i8,
    pub rssi: i8,
    pub path_length: u8,
    pub tag: MeshAckCode4,
    pub public_key: Vec<u8>,
}

#[uniffi::remote(Record)]
pub struct RxLogPacketSummary {
    pub path_hash_size: u8,
    pub hop_count: u8,
    pub sender_prefix: Option<Vec<u8>>,
    pub recipient_prefix: Option<Vec<u8>>,
    pub advert_public_key: Option<Vec<u8>>,
    pub trace_target_hashes: Option<Vec<Vec<u8>>>,
    pub trace_hash_width: Option<TraceHashWidth>,
    pub packet_path: Option<PacketPath>,
}
