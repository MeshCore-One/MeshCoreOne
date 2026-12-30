use alloc::{collections::BTreeMap, string::String, vec::Vec};
use core::fmt;

use zeroize::Zeroize;

use crate::{crypto::Secret, wire::decode_path_len};

pub const FLOOD_PATH_LEN_SENTINEL: u8 = 0xFF;
pub const INBOUND_DIRECT_PATH_LEN_SENTINEL: u8 = 0xFF;
pub const MAX_HOP_COUNT: u8 = 63;
pub const MAX_PATH_BYTES: usize = 64;
pub const MAX_PATH_HASH_MODE: u8 = 2;

pub const PERM_ACL_ROLE_MASK: u8 = 0x03;
pub const PERM_ACL_GUEST: u8 = 0;
pub const PERM_ACL_READ_ONLY: u8 = 1;
pub const PERM_ACL_READ_WRITE: u8 = 2;
pub const PERM_ACL_ADMIN: u8 = 3;

pub mod protocol_limits {
    pub const MAX_DIRECT_MESSAGE_LENGTH: usize = 160;
    pub const MAX_DM_TEXT_BYTES: usize = MAX_DIRECT_MESSAGE_LENGTH - 2;
    pub const MAX_REMOTE_PASSWORD_BYTES: usize = 15;
    pub const MAX_USABLE_NAME_BYTES: usize = 31;
    pub const MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES: usize = 30;
    pub const MAXIMUM_CHANNEL_DATA_BYTES: usize = 165;
    pub const MAX_CHANNEL_TEXT_BYTES_FALLBACK: usize =
        MAX_DIRECT_MESSAGE_LENGTH - (MAX_USABLE_NAME_BYTES + 2);

    pub fn max_channel_text_bytes(self_node_name: &str) -> usize {
        let wire_name_len = crate::utf8_prefix(self_node_name, MAX_USABLE_NAME_BYTES).len();
        MAX_DIRECT_MESSAGE_LENGTH.saturating_sub(wire_name_len.saturating_add(2))
    }
}

pub use protocol_limits::MAX_DM_TEXT_BYTES;

macro_rules! define_error {
    ($($name:ident { $($var:ident $( ( $($t:ty),+ ) )? $( { $($f:ident: $ft:ty),+ } )? $(=> |$($bp:ident),+| $tfmt:literal)? $(=> $msg:literal)?),+ $(,)? })+) => {$(
        #[derive(Debug, Clone, Copy, PartialEq, Eq)]
        pub enum $name {
            $($var $( ( $($t),+ ) )? $( { $($f: $ft),+ } )?,)+
        }
        impl core::fmt::Display for $name {
            fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
                match self {
                    $(Self::$var $( ( $($bp),+ ) )? $( { $($f),+ } )? => write!(f $(, $tfmt)? $(, $msg)?),)+
                }
            }
        }
        impl core::error::Error for $name {}
    )+};
}
pub(crate) use define_error;

define_error! {
    WireError {
        Truncated => "wire buffer truncated",
        UnknownResponseCode(u8) => |c| "unknown response code: {c:#04x}",
        EmptyFrame => "frame payload must not be empty",
        FrameLengthExceeded { len: usize, max: usize } => "frame payload length {len} exceeds maximum {max}",
        PayloadTooLarge { len: usize, max: usize } => "command payload length {len} exceeds maximum {max}",
        InvalidPacketLength { context: &'static str, expected: usize, actual: usize } => "{context} length {actual} invalid (expected {expected})",
        InvalidDataType(u16) => |t| "invalid data type: {t}",
        InvalidHex(u8) => |b| "invalid hex byte: {b:#04x}",
        InvalidPathHashSize(u8) => |s| "invalid path hash size: {s}",
        UnknownStatsType(u8) => |t| "unknown stats type: {t}",
        InvalidArgument(&'static str) => |msg| "invalid argument: {msg}",
    }
}

macro_rules! wire_u8_enum {
    ($($name:ident { $($variant:ident = $val:expr),+ $(,)? })+) => {$(
        #[repr(u8)]
        #[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
        pub enum $name { $($variant = $val),+ }
        impl $name {
            pub const fn from_byte(byte: u8) -> Option<Self> {
                match byte { $($val => Some(Self::$variant),)+ _ => None }
            }
            pub const fn as_byte(self) -> u8 { self as u8 }
        }
    )+};
}

wire_u8_enum! {
    CommandCode {
        AppStart = 0x01, SendMessage = 0x02, SendChannelMessage = 0x03, GetContacts = 0x04,
        GetTime = 0x05, SetTime = 0x06, SendAdvertisement = 0x07, SetName = 0x08,
        UpdateContact = 0x09, GetMessage = 0x0A, SetRadio = 0x0B, SetTxPower = 0x0C,
        ResetPath = 0x0D, SetCoordinates = 0x0E, RemoveContact = 0x0F, ShareContact = 0x10,
        Reboot = 0x13, GetBattery = 0x14, DeviceQuery = 0x16, ExportPrivateKey = 0x17,
        ImportPrivateKey = 0x18, SendLogin = 0x1A, SendStatusRequest = 0x1B, SendLogout = 0x1D,
        GetContactByKey = 0x1E, GetChannel = 0x1F, SetChannel = 0x20, SendTrace = 0x24,
        SetDevicePin = 0x25, SetOtherParams = 0x26, SendTelemetryReq = 0x27, GetCustomVars = 0x28,
        SetCustomVar = 0x29, BinaryRequest = 0x32, FactoryReset = 0x33, PathDiscovery = 0x34,
        SetFloodScope = 0x36, SendControlData = 0x37, GetStats = 0x38, SendAnonReq = 0x39,
        SetAutoAddConfig = 0x3A, GetAutoAddConfig = 0x3B,
        SetPathHashMode = 0x3D, SendChannelData = 0x3E, SetDefaultFloodScope = 0x3F,
        GetDefaultFloodScope = 0x40, RunCliCommand = 0x42,
    }
    ResponseCode {
        Ok = 0x00, Error = 0x01, ContactStart = 0x02, Contact = 0x03, ContactEnd = 0x04,
        SelfInfo = 0x05, MessageSent = 0x06, ContactMessageReceived = 0x07,
        ChannelMessageReceived = 0x08, CurrentTime = 0x09, NoMoreMessages = 0x0A,
        Battery = 0x0C, DeviceInfo = 0x0D, PrivateKey = 0x0E, Disabled = 0x0F,
        ContactMessageReceivedV3 = 0x10, ChannelMessageReceivedV3 = 0x11, ChannelInfo = 0x12,
        CustomVars = 0x15, Stats = 0x18, AutoAddConfig = 0x19,
        ChannelDataReceived = 0x1B, DefaultFloodScope = 0x1C, CliReply = 0x1D,
        Advertisement = 0x80, PathUpdate = 0x81, Ack = 0x82, MessagesWaiting = 0x83,
        RawData = 0x84, LoginSuccess = 0x85, LoginFailed = 0x86, StatusResponse = 0x87,
        LogData = 0x88, TraceData = 0x89, NewAdvertisement = 0x8A, TelemetryResponse = 0x8B,
        BinaryResponse = 0x8C, PathDiscoveryResponse = 0x8D, ControlData = 0x8E,
        ContactDeleted = 0x8F, ContactsFull = 0x90,
    }
    BinaryRequestType {
        GetAvgMinMax = 0x04, GetAccessList = 0x05, Neighbours = 0x06, OwnerInfo = 0x07,
    }
    AnonRequestType { Regions = 0x01 }
    StatsType { Core = 0x00, Radio = 0x01, Packets = 0x02 }
    TextType { PlainText = 0x00, CliData = 0x01, Signed = 0x02, CliCommand = 0x03 }
    RouteType { TcFlood = 0, Flood = 1, Direct = 2, TcDirect = 3 }
}

macro_rules! wire_open_u8_enum {
    ($($(#[$meta:meta])* $name:ident ($mask:expr) { $($variant:ident = $val:expr),+ $(,)? })+) => {$(
        #[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
        $(#[$meta])*
        pub enum $name { $($variant,)+ Unknown(u8) }
        impl $name {
            pub const fn from_byte(byte: u8) -> Self {
                match byte & $mask { $($val => Self::$variant,)+ other => Self::Unknown(other) }
            }
            pub const fn as_byte(self) -> u8 {
                match self { $(Self::$variant => $val,)+ Self::Unknown(b) => b & $mask }
            }
        }
    )+};
}

wire_open_u8_enum! {
    #[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
    ContactType (0xFF) {
        None = 0x00, Chat = 0x01, Repeater = 0x02, Room = 0x03, Sensor = 0x04,
    }
    ErrorCode (0xFF) {
        UnsupportedCommand = 1, NotFound = 2, TableFull = 3,
        BadState = 4, FileIoError = 5, IllegalArgument = 6,
    }
    PayloadType (0x0F) {
        Request = 0, Response = 1, TextMessage = 2, Ack = 3, Advert = 4, GroupText = 5,
        GroupData = 6, AnonRequest = 7, Path = 8, Trace = 9, Multipart = 10, Control = 11,
        RawCustom = 15,
    }
}

impl PayloadType {
    pub const fn from_bits(bits: u8) -> Self {
        Self::from_byte(bits)
    }
}

impl ContactType {
    pub const fn from_known_byte(byte: u8) -> Option<Self> {
        match Self::from_byte(byte) {
            c @ (Self::Chat | Self::Repeater | Self::Room | Self::Sensor) => Some(c),
            Self::None | Self::Unknown(_) => Option::None,
        }
    }
}

impl RouteType {
    pub const fn is_flood(self) -> bool {
        matches!(self, Self::Flood | Self::TcFlood)
    }
}

macro_rules! scale_getters {
    ($($ty:ident { $($m:ident => $f:ident / $d:expr;)* $(? $om:ident => $of:ident;)* })+) => {$(
        impl $ty {
            $(pub fn $m(&self) -> f64 { f64::from(self.$f) / $d })*
            $(pub fn $om(&self) -> Option<f64> { self.$of.map(|v| f64::from(v) / 4.0) })*
        }
    )+};
}

scale_getters! {
    MeshContact { latitude => latitude_e6 / 1_000_000.0; longitude => longitude_e6 / 1_000_000.0; }
    SelfInfo {
        latitude => latitude_e6 / 1_000_000.0; longitude => longitude_e6 / 1_000_000.0;
    }
    ContactMessage { ? snr => snr_quarter_db; }
    ChannelMessage { ? snr => snr_quarter_db; }
    ChannelDatagram { snr => snr_quarter_db / 4.0; }
    ParsedRxLogData { ? snr => snr_quarter_db; }
    StatusResponse { last_snr => last_snr_quarter_db / 4.0; }
    Neighbour { snr => snr_quarter_db / 4.0; }
    DiscoverResponse { snr_in => snr_in_quarter_db / 4.0; snr => snr_quarter_db / 4.0; }
    ControlDataPacket { snr => snr_quarter_db / 4.0; }
    RawDataPacket { snr => snr_quarter_db / 4.0; }
}

#[derive(Clone, Copy, PartialEq, Eq, Zeroize)]
pub enum FloodScopeKey {
    Unscoped,
    Key([u8; 16]),
}

impl fmt::Debug for FloodScopeKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Unscoped => f.write_str("FloodScopeKey::Unscoped"),
            Self::Key(_) => f.write_str("FloodScopeKey::Key([REDACTED])"),
        }
    }
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RoutingHashWidth {
    #[default]
    OneByte = 1,
    TwoByte = 2,
    ThreeByte = 3,
}

impl RoutingHashWidth {
    pub const fn byte_len(self) -> u8 {
        self as u8
    }

    pub const fn from_byte_len(raw: u8) -> Option<Self> {
        match raw {
            1 => Some(Self::OneByte),
            2 => Some(Self::TwoByte),
            3 => Some(Self::ThreeByte),
            _ => None,
        }
    }

    pub const fn wire_mode(self) -> u8 {
        match self {
            Self::OneByte => 0,
            Self::TwoByte => 1,
            Self::ThreeByte => 2,
        }
    }

    pub const fn from_wire_mode(mode: u8) -> Option<Self> {
        match mode {
            0 => Some(Self::OneByte),
            1 => Some(Self::TwoByte),
            2 => Some(Self::ThreeByte),
            _ => None,
        }
    }

    pub const fn max_hops(self) -> u8 {
        match self {
            Self::OneByte => MAX_HOP_COUNT,
            Self::TwoByte => (MAX_PATH_BYTES / 2) as u8,
            Self::ThreeByte => (MAX_PATH_BYTES / 3) as u8,
        }
    }
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TraceHashWidth {
    #[default]
    OneByte = 1,
    TwoByte = 2,
    FourByte = 4,
    EightByte = 8,
}

impl TraceHashWidth {
    pub const fn byte_len(self) -> u8 {
        self as u8
    }

    pub const fn as_i64(self) -> i64 {
        self as i64
    }

    pub const fn from_byte_len(raw: u8) -> Option<Self> {
        match raw {
            1 => Some(Self::OneByte),
            2 => Some(Self::TwoByte),
            4 => Some(Self::FourByte),
            8 => Some(Self::EightByte),
            _ => None,
        }
    }

    pub const fn from_i64(raw: i64) -> Option<Self> {
        match raw {
            1 => Some(Self::OneByte),
            2 => Some(Self::TwoByte),
            4 => Some(Self::FourByte),
            8 => Some(Self::EightByte),
            _ => None,
        }
    }

    pub const fn wire_flags(self) -> u8 {
        match self {
            Self::OneByte => 0,
            Self::TwoByte => 1,
            Self::FourByte => 2,
            Self::EightByte => 3,
        }
    }

    pub const fn from_wire_flags(flags: u8) -> Option<Self> {
        match flags {
            0 => Some(Self::OneByte),
            1 => Some(Self::TwoByte),
            2 => Some(Self::FourByte),
            3 => Some(Self::EightByte),
            _ => None,
        }
    }

    pub const fn from_flags_byte(flags: u8) -> Option<Self> {
        Self::from_wire_flags(flags & 0x03)
    }

    pub const fn as_wire_str(self) -> &'static str {
        match self {
            Self::OneByte => "oneByte",
            Self::TwoByte => "twoByte",
            Self::FourByte => "fourByte",
            Self::EightByte => "eightByte",
        }
    }
}

fn split_hops_lossy(width: RoutingHashWidth, max_byte_len: usize, bytes: &[u8]) -> Vec<Vec<u8>> {
    let hs = usize::from(width.byte_len());
    let n = max_byte_len.min(bytes.len());
    let aligned = n - (n % hs);
    bytes[..aligned]
        .chunks_exact(hs)
        .map(|chunk| chunk.to_vec())
        .collect()
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum OutboundRoute {
    Flood,
    Direct {
        hash_width: RoutingHashWidth,
        hops: Vec<Vec<u8>>,
    },
}

impl OutboundRoute {
    pub fn from_wire_lossy(out_path_length: u8, out_path: &[u8]) -> Self {
        if out_path_length == FLOOD_PATH_LEN_SENTINEL {
            return Self::Flood;
        }
        let Some(d) = decode_path_len(out_path_length) else {
            return Self::Flood;
        };
        let Some(hash_width) = RoutingHashWidth::from_byte_len(d.hash_size) else {
            return Self::Flood;
        };
        Self::Direct {
            hash_width,
            hops: split_hops_lossy(hash_width, d.byte_length, out_path),
        }
    }

    pub fn from_mesh_path(path: &MeshPath) -> Self {
        match path.hash_width() {
            Some(hash_width) => Self::Direct {
                hash_width,
                hops: path.hops().map(|h| h.to_vec()).collect(),
            },
            None => Self::Flood,
        }
    }

    pub fn to_mesh_path(&self) -> Result<MeshPath, WireError> {
        match self {
            Self::Flood => Ok(MeshPath::flood()),
            Self::Direct { hash_width, hops } => {
                let hs = usize::from(hash_width.byte_len());
                let mut flat = Vec::with_capacity(hops.len().saturating_mul(hs));
                for hop in hops {
                    if hop.len() != hs {
                        return Err(bad_len("path hop", hs, hop.len()));
                    }
                    flat.extend_from_slice(hop);
                }
                MeshPath::direct_with_width(*hash_width, flat)
            }
        }
    }

    pub const fn is_flood(&self) -> bool {
        matches!(self, Self::Flood)
    }

    pub const fn hash_width(&self) -> Option<RoutingHashWidth> {
        match self {
            Self::Flood => None,
            Self::Direct { hash_width, .. } => Some(*hash_width),
        }
    }

    pub fn hop_count(&self) -> Option<u8> {
        match self {
            Self::Flood => None,
            Self::Direct { hops, .. } => u8::try_from(hops.len()).ok(),
        }
    }

    pub fn hops(&self) -> &[Vec<u8>] {
        match self {
            Self::Flood => &[],
            Self::Direct { hops, .. } => hops,
        }
    }

    pub fn encoded_len(&self) -> u8 {
        match self {
            Self::Flood => FLOOD_PATH_LEN_SENTINEL,
            Self::Direct { hash_width, hops } => {
                let count = (hops.len().min(usize::from(MAX_HOP_COUNT))) as u8;
                (hash_width.wire_mode() << 6) | count
            }
        }
    }

    pub fn raw_path_bytes(&self) -> Vec<u8> {
        match self {
            Self::Flood => Vec::new(),
            Self::Direct { hops, .. } => {
                let total: usize = hops.iter().map(Vec::len).sum();
                let mut out = Vec::with_capacity(total);
                for hop in hops {
                    out.extend_from_slice(hop);
                }
                out
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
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

impl PacketPath {
    pub fn from_outbound_wire(out_path_length: u8, out_path: &[u8]) -> Self {
        Self::OutboundRoute {
            route: OutboundRoute::from_wire_lossy(out_path_length, out_path),
        }
    }

    pub fn from_mesh_path(path: &MeshPath) -> Self {
        Self::OutboundRoute {
            route: OutboundRoute::from_mesh_path(path),
        }
    }

    // Inbound message wire byte 0xFF means direct arrival (hops stripped), opposite of outbound contacts.
    pub fn from_inbound_message_wire(path_length: u8, path_nodes: &[u8]) -> Option<Self> {
        if path_length == INBOUND_DIRECT_PATH_LEN_SENTINEL {
            return Some(Self::RemainingDirectHops {
                hash_width: RoutingHashWidth::OneByte,
                hop_count: 0,
                hops: Vec::new(),
            });
        }
        let d = decode_path_len(path_length)?;
        let hash_width = RoutingHashWidth::from_byte_len(d.hash_size)?;
        Some(Self::TraversedFloodHops {
            hash_width,
            hop_count: d.hop_count,
            hops: split_hops_lossy(hash_width, d.byte_length, path_nodes),
        })
    }

    pub fn from_message_wire(
        path_length: u8,
        path_nodes: &[u8],
        route_type: Option<RouteType>,
    ) -> Option<Self> {
        if let Some(rt) = route_type {
            if rt.is_flood() {
                let d = decode_path_len(path_length)?;
                let hash_width = RoutingHashWidth::from_byte_len(d.hash_size)?;
                return Some(Self::TraversedFloodHops {
                    hash_width,
                    hop_count: d.hop_count,
                    hops: split_hops_lossy(hash_width, d.byte_length, path_nodes),
                });
            }
            if path_length == INBOUND_DIRECT_PATH_LEN_SENTINEL {
                return Some(Self::RemainingDirectHops {
                    hash_width: RoutingHashWidth::OneByte,
                    hop_count: 0,
                    hops: Vec::new(),
                });
            }
            let d = decode_path_len(path_length)?;
            let hash_width = RoutingHashWidth::from_byte_len(d.hash_size)?;
            return Some(Self::RemainingDirectHops {
                hash_width,
                hop_count: d.hop_count,
                hops: split_hops_lossy(hash_width, d.byte_length, path_nodes),
            });
        }
        Self::from_inbound_message_wire(path_length, path_nodes)
    }

    pub fn from_rx_log_wire(
        route_type: RouteType,
        payload_type: PayloadType,
        path_length: u8,
        path_nodes: &[u8],
    ) -> Option<Self> {
        if payload_type == PayloadType::Trace {
            return None;
        }
        if route_type.is_flood() {
            let d = decode_path_len(path_length)?;
            let hash_width = RoutingHashWidth::from_byte_len(d.hash_size)?;
            return Some(Self::TraversedFloodHops {
                hash_width,
                hop_count: d.hop_count,
                hops: split_hops_lossy(hash_width, d.byte_length, path_nodes),
            });
        }
        if path_length == INBOUND_DIRECT_PATH_LEN_SENTINEL {
            return Some(Self::RemainingDirectHops {
                hash_width: RoutingHashWidth::OneByte,
                hop_count: 0,
                hops: Vec::new(),
            });
        }
        let d = decode_path_len(path_length)?;
        let hash_width = RoutingHashWidth::from_byte_len(d.hash_size)?;
        Some(Self::RemainingDirectHops {
            hash_width,
            hop_count: d.hop_count,
            hops: split_hops_lossy(hash_width, d.byte_length, path_nodes),
        })
    }

    pub const fn hash_width(&self) -> Option<RoutingHashWidth> {
        match self {
            Self::TraversedFloodHops { hash_width, .. }
            | Self::RemainingDirectHops { hash_width, .. } => Some(*hash_width),
            Self::OutboundRoute { route } => route.hash_width(),
        }
    }

    pub fn hop_count(&self) -> Option<u8> {
        match self {
            Self::TraversedFloodHops { hop_count, .. }
            | Self::RemainingDirectHops { hop_count, .. } => Some(*hop_count),
            Self::OutboundRoute { route } => route.hop_count(),
        }
    }

    pub fn hops(&self) -> &[Vec<u8>] {
        match self {
            Self::TraversedFloodHops { hops, .. } | Self::RemainingDirectHops { hops, .. } => hops,
            Self::OutboundRoute { route } => route.hops(),
        }
    }

    pub const fn is_flood_outbound(&self) -> bool {
        matches!(
            self,
            Self::OutboundRoute {
                route: OutboundRoute::Flood
            }
        )
    }

    pub const fn is_direct_arrival(&self) -> bool {
        matches!(self, Self::RemainingDirectHops { .. })
    }

    pub const fn is_flood_arrival(&self) -> bool {
        matches!(self, Self::TraversedFloodHops { .. })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TraceHopEntry {
    Intermediate {
        hop_hash: Option<Vec<u8>>,
        snr_quarter_db: i8,
    },
    LocalReceiverSnr {
        snr_quarter_db: i8,
    },
}

impl TraceHopEntry {
    pub const fn snr_quarter_db(&self) -> i8 {
        match self {
            Self::Intermediate { snr_quarter_db, .. }
            | Self::LocalReceiverSnr { snr_quarter_db } => *snr_quarter_db,
        }
    }

    pub fn snr(&self) -> f64 {
        f64::from(self.snr_quarter_db()) / 4.0
    }

    pub fn hop_hash(&self) -> Option<&[u8]> {
        match self {
            Self::Intermediate { hop_hash, .. } => hop_hash.as_deref(),
            Self::LocalReceiverSnr { .. } => None,
        }
    }

    pub const fn is_local_receiver(&self) -> bool {
        matches!(self, Self::LocalReceiverSnr { .. })
    }
}

// hash_size == 0 encodes Flood (bytes always empty); 1..=3 encodes Direct.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshPath {
    hash_size: u8,
    bytes: Vec<u8>,
}

fn validate_direct_path(hash_size: u8, bytes: &[u8]) -> Result<(), WireError> {
    if !(1..=3).contains(&hash_size) {
        return Err(WireError::InvalidPathHashSize(hash_size));
    }
    let hs = usize::from(hash_size);
    if !bytes.len().is_multiple_of(hs)
        || bytes.len() > MAX_PATH_BYTES
        || bytes.len() / hs > usize::from(MAX_HOP_COUNT)
    {
        return Err(bad_len("path", MAX_PATH_BYTES, bytes.len()));
    }
    Ok(())
}

impl MeshPath {
    pub const fn flood() -> Self {
        Self {
            hash_size: 0,
            bytes: Vec::new(),
        }
    }
    pub fn direct(hash_size: u8, bytes: Vec<u8>) -> Result<Self, WireError> {
        validate_direct_path(hash_size, &bytes)?;
        Ok(Self { hash_size, bytes })
    }
    pub fn direct_with_width(width: RoutingHashWidth, bytes: Vec<u8>) -> Result<Self, WireError> {
        Self::direct(width.byte_len(), bytes)
    }
    pub fn from_wire_lossy(path_length: u8, bytes: &[u8]) -> Self {
        match decode_path_len(path_length) {
            Some(d) => {
                let n = d.byte_length.min(bytes.len());
                let aligned = n - (n % usize::from(d.hash_size));
                Self {
                    hash_size: d.hash_size,
                    bytes: bytes[..aligned].to_vec(),
                }
            }
            None => Self::flood(),
        }
    }
    pub const fn is_flood(&self) -> bool {
        self.hash_size == 0
    }
    pub fn encoded_len(&self) -> u8 {
        if self.hash_size == 0 {
            FLOOD_PATH_LEN_SENTINEL
        } else {
            ((self.hash_size - 1) << 6) | ((self.bytes.len() / usize::from(self.hash_size)) as u8)
        }
    }
    pub const fn hash_size(&self) -> Option<u8> {
        if self.hash_size != 0 {
            Some(self.hash_size)
        } else {
            None
        }
    }
    pub const fn hash_width(&self) -> Option<RoutingHashWidth> {
        RoutingHashWidth::from_byte_len(self.hash_size)
    }
    pub fn outbound_route(&self) -> OutboundRoute {
        OutboundRoute::from_mesh_path(self)
    }
    pub fn packet_path(&self) -> PacketPath {
        PacketPath::from_mesh_path(self)
    }
    pub fn hop_count(&self) -> Option<u8> {
        (self.hash_size != 0).then(|| (self.bytes.len() / usize::from(self.hash_size)) as u8)
    }
    pub fn bytes(&self) -> &[u8] {
        &self.bytes
    }
    pub fn validate(&self) -> Result<(), WireError> {
        if self.hash_size == 0 {
            return if self.bytes.is_empty() {
                Ok(())
            } else {
                Err(bad_len("flood path", 0, self.bytes.len()))
            };
        }
        validate_direct_path(self.hash_size, &self.bytes)
    }
    pub fn hops(&self) -> impl DoubleEndedIterator<Item = &[u8]> {
        self.bytes.chunks_exact(usize::from(self.hash_size.max(1)))
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub struct ContactFlags(pub u8);

impl ContactFlags {
    pub const FAVORITE: Self = Self(0x01);
    pub const TELEMETRY_BASE: Self = Self(0x02);
    pub const TELEMETRY_LOCATION: Self = Self(0x04);
    pub const TELEMETRY_ENVIRONMENT: Self = Self(0x08);
    pub const REMOTE_CLI_ALLOWED: Self = Self(0x10);

    pub const fn contains(self, other: Self) -> bool {
        (self.0 & other.0) == other.0
    }
}

macro_rules! wire_structs {
    ($($(#[$meta:meta])* $name:ident { $($f:ident: $t:ty),+ $(,)? })+) => {$(
        #[derive(Debug, Clone, PartialEq, Eq)]
        $(#[$meta])*
        pub struct $name { $(pub $f: $t,)+ }
    )+};
}

pub(crate) const fn bad_len(context: &'static str, expected: usize, actual: usize) -> WireError {
    WireError::InvalidPacketLength {
        context,
        expected,
        actual,
    }
}

wire_structs! {
    #[derive(Copy, Hash)]
    PathLenDecoded { hash_size: u8, hop_count: u8, byte_length: usize }

    #[derive(Copy, Default)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    OtherParamsConfig {
        manual_add_contacts: bool, telemetry_mode_base: u8, telemetry_mode_location: u8,
        telemetry_mode_environment: u8, advertisement_location_policy: u8, multi_acks: u8,
    }

    #[derive(Default)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    DeviceCapabilities {
        firmware_version: u8, max_contacts: u16, max_channels: u8, ble_pin: u32,
        firmware_build: String, model: String, version: String, client_repeat: bool,
        path_hash_mode: u8,
    }

    #[derive(Copy)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    BatteryStorage { used_kb: u32, total_kb: u32 }

    #[derive(Copy)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    BatteryInfo { level_mv: u16, storage: Option<BatteryStorage> }

    #[derive(Copy, Default)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    AutoAddConfig { bitmask: u8, max_hops: u8 }

    DefaultFloodScope { name: String, scope_key: Secret<[u8; 16]> }

    ChannelInfo { index: u8, name: String, secret: Secret<[u8; 16]> }

    #[derive(Copy)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    MessageSentInfo { route: u8, expected_ack: [u8; 4], suggested_timeout_ms: u32 }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    MeshContact {
        public_key: [u8; 32], contact_type: ContactType, flags: ContactFlags, out_path: MeshPath,
        advertised_name: String, last_advertisement_secs: u32, latitude_e6: i32, longitude_e6: i32,
        last_modified_secs: u32,
    }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    SelfInfo {
        advertisement_type: ContactType, tx_power: i8, max_tx_power: i8, public_key: [u8; 32],
        latitude_e6: i32, longitude_e6: i32, other_params: OtherParamsConfig,
        radio_frequency_khz: u32, radio_bandwidth_hz: u32, radio_spreading_factor: u8,
        radio_coding_rate: u8, name: String,
    }

    ContactMessage {
        sender_public_key_prefix: [u8; 6], path_length: u8, text_type: TextType,
        sender_timestamp_secs: u32, signature: Option<[u8; 4]>, text: String,
        snr_quarter_db: Option<i8>,
    }

    ChannelMessage {
        channel_index: u8, path_length: u8, text_type: TextType, sender_timestamp_secs: u32,
        text: String, snr_quarter_db: Option<i8>,
    }

    ChannelDatagram {
        channel_index: u8, path_length: u8, data_type: u16, data: Vec<u8>, snr_quarter_db: i8,
    }

    ParsedRxLogData {
        snr_quarter_db: Option<i8>, rssi: Option<i8>, raw_payload: Vec<u8>, route_type: RouteType,
        payload_type: PayloadType, payload_version: u8, transport_code: Option<[u8; 4]>,
        path: RxLogPath, packet_payload: Vec<u8>,
    }

    #[derive(Copy)]
    LoginInfo {
        permissions: u8, public_key_prefix: [u8; 6], server_time_secs: Option<u32>,
        firmware_level: Option<u8>,
    }

    #[derive(Copy)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    StatusResponse {
        public_key_prefix: [u8; 6], battery_mv: u16, tx_queue_length: u16, noise_floor: i16,
        last_rssi: i16, packets_received: u32, packets_sent: u32, airtime: u32, uptime: u32,
        sent_flood: u32, sent_direct: u32, received_flood: u32, received_direct: u32,
        full_events: u16, last_snr_quarter_db: i16, direct_duplicates: u16, flood_duplicates: u16,
        tail: StatusTail,
    }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    TelemetryResponse { public_key_prefix: [u8; 6], tag: Option<[u8; 4]>, raw_data: Vec<u8> }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    OwnerInfoResponse { firmware_version: String, node_name: String, owner_info: String }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    Neighbour { public_key_prefix: Vec<u8>, seconds_ago: u32, snr_quarter_db: i8 }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    NeighboursResponse {
        public_key_prefix: [u8; 6], tag: [u8; 4], total_count: i16, neighbours: Vec<Neighbour>,
    }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    TraceInfo { tag: u32, auth_code: u32, flags: u8, path_length: u8, path: Vec<TraceHopEntry> }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    PathInfo { public_key_prefix: [u8; 6], out_path: MeshPath, in_path: MeshPath }

    #[derive(Copy)]
    CoreStats { battery_mv: u16, uptime_seconds: u32, errors: u16, queue_length: u8 }

    #[derive(Copy)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    RadioStats {
        noise_floor: i16, last_rssi: i8, last_snr_quarter_db: i8, tx_airtime_seconds: u32,
        rx_airtime_seconds: u32,
    }

    #[derive(Copy)]
    PacketStats {
        received: u32, sent: u32, flood_tx: u32, direct_tx: u32, flood_rx: u32, direct_rx: u32,
        receive_errors: u32,
    }

    ControlDataPacket {
        snr_quarter_db: i8, rssi: i8, path_length: u8, payload_type: u8, payload: Vec<u8>,
    }

    RawDataPacket { snr_quarter_db: i8, rssi: i8, payload: Vec<u8> }

    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    DiscoverResponse {
        node_type: ContactType, snr_in_quarter_db: i8, snr_quarter_db: i8, rssi: i8,
        path_length: u8, tag: [u8; 4], public_key: Vec<u8>,
    }

    #[derive(Default)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
    RxLogPacketSummary {
        path_hash_size: u8,
        hop_count: u8,
        sender_prefix: Option<Vec<u8>>,
        recipient_prefix: Option<Vec<u8>>,
        advert_public_key: Option<Vec<u8>>,
        trace_target_hashes: Option<Vec<Vec<u8>>>,
        trace_hash_width: Option<TraceHashWidth>,
        packet_path: Option<PacketPath>,
    }
}

impl DeviceCapabilities {
    pub const fn routing_hash_width(&self) -> Option<RoutingHashWidth> {
        RoutingHashWidth::from_wire_mode(self.path_hash_mode)
    }
}

impl MeshContact {
    pub fn outbound_route(&self) -> OutboundRoute {
        self.out_path.outbound_route()
    }

    pub fn packet_path(&self) -> PacketPath {
        self.out_path.packet_path()
    }
}

impl ContactMessage {
    pub fn packet_path(&self) -> Option<PacketPath> {
        PacketPath::from_inbound_message_wire(self.path_length, &[])
    }
}

impl ChannelMessage {
    pub fn packet_path(&self) -> Option<PacketPath> {
        PacketPath::from_inbound_message_wire(self.path_length, &[])
    }
}

impl ChannelDatagram {
    pub fn packet_path(&self) -> Option<PacketPath> {
        PacketPath::from_inbound_message_wire(self.path_length, &[])
    }
}

impl TraceInfo {
    pub const fn hash_width(&self) -> Option<TraceHashWidth> {
        TraceHashWidth::from_flags_byte(self.flags)
    }

    pub fn intermediate_hops(&self) -> impl Iterator<Item = (Option<&[u8]>, i8)> {
        self.path.iter().filter_map(|entry| match entry {
            TraceHopEntry::Intermediate {
                hop_hash,
                snr_quarter_db,
            } => Some((hop_hash.as_deref(), *snr_quarter_db)),
            TraceHopEntry::LocalReceiverSnr { .. } => None,
        })
    }

    pub fn local_receiver_snr_quarter_db(&self) -> Option<i8> {
        self.path.iter().rev().find_map(|entry| match entry {
            TraceHopEntry::LocalReceiverSnr { snr_quarter_db } => Some(*snr_quarter_db),
            TraceHopEntry::Intermediate { .. } => None,
        })
    }

    pub fn local_receiver_snr(&self) -> Option<f64> {
        self.local_receiver_snr_quarter_db()
            .map(|v| f64::from(v) / 4.0)
    }
}

pub fn parse_rx_log_packet_summary(
    payload_type: u8,
    path_length: u8,
    packet_payload: &[u8],
) -> RxLogPacketSummary {
    parse_rx_log_packet_summary_for_entry(None, payload_type, path_length, &[], packet_payload)
}

pub fn parse_rx_log_packet_summary_for_entry(
    route_type: Option<RouteType>,
    payload_type: u8,
    path_length: u8,
    path_nodes: &[u8],
    packet_payload: &[u8],
) -> RxLogPacketSummary {
    let pt = PayloadType::from_byte(payload_type);
    let trace_hash_width = if pt == PayloadType::Trace {
        packet_payload
            .get(8)
            .and_then(|&flags| TraceHashWidth::from_flags_byte(flags))
    } else {
        None
    };
    let (path_hash_size, hop_count) = if pt == PayloadType::Trace {
        (
            packet_payload
                .get(8)
                .map_or(1, |&flags| 1u8 << (flags & 0x03)),
            if path_length <= MAX_HOP_COUNT {
                path_length
            } else {
                0
            },
        )
    } else {
        match decode_path_len(path_length) {
            Some(d) => (d.hash_size, d.hop_count),
            None => (1, 0),
        }
    };
    let (sender_prefix, recipient_prefix) =
        if pt == PayloadType::TextMessage && packet_payload.len() >= 2 {
            (
                Some(alloc::vec![packet_payload[1]]),
                Some(alloc::vec![packet_payload[0]]),
            )
        } else {
            (None, None)
        };
    let advert_public_key = if pt == PayloadType::Advert && packet_payload.len() >= 32 {
        Some(packet_payload[..32].to_vec())
    } else {
        None
    };
    let trace_target_hashes = if pt == PayloadType::Trace
        && let Some(hash_bytes) = packet_payload.get(9..)
    {
        let hash_size = usize::from(path_hash_size);
        if !hash_bytes.is_empty() && hash_bytes.len().is_multiple_of(hash_size) {
            Some(
                hash_bytes
                    .chunks_exact(hash_size)
                    .map(|c| c.to_vec())
                    .collect(),
            )
        } else {
            None
        }
    } else {
        None
    };
    let packet_path =
        route_type.and_then(|rt| PacketPath::from_rx_log_wire(rt, pt, path_length, path_nodes));
    RxLogPacketSummary {
        path_hash_size,
        hop_count,
        sender_prefix,
        recipient_prefix,
        advert_public_key,
        trace_target_hashes,
        trace_hash_width,
        packet_path,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RxLogPath {
    Hops(MeshPath),
    TraceSnrs(Vec<i8>),
}

impl ParsedRxLogData {
    pub fn path_length_byte(&self) -> u8 {
        match &self.path {
            RxLogPath::Hops(p) => p.encoded_len(),
            RxLogPath::TraceSnrs(snrs) => snrs.len() as u8,
        }
    }
    pub fn path_nodes(&self) -> &[u8] {
        match &self.path {
            RxLogPath::Hops(p) => p.bytes(),
            RxLogPath::TraceSnrs(_) => &[],
        }
    }
    pub fn trace_snrs_quarter_db(&self) -> Option<&[i8]> {
        match &self.path {
            RxLogPath::TraceSnrs(snrs) => Some(snrs),
            RxLogPath::Hops(_) => None,
        }
    }
    pub fn raw_path_bytes(&self) -> Vec<u8> {
        match &self.path {
            RxLogPath::Hops(p) => p.bytes().to_vec(),
            RxLogPath::TraceSnrs(snrs) => snrs.iter().map(|&s| s as u8).collect(),
        }
    }
    pub fn packet_hash(&self) -> [u8; 8] {
        crate::crypto::calculate_packet_hash(
            self.payload_type.as_byte(),
            self.path_length_byte(),
            &self.packet_payload,
        )
    }
    pub fn packet_path(&self) -> Option<PacketPath> {
        match &self.path {
            RxLogPath::Hops(mesh_path) => {
                let hash_width = mesh_path.hash_width()?;
                let hop_count = mesh_path.hop_count()?;
                let hops = mesh_path.hops().map(|h| h.to_vec()).collect();
                if self.route_type.is_flood() {
                    Some(PacketPath::TraversedFloodHops {
                        hash_width,
                        hop_count,
                        hops,
                    })
                } else {
                    Some(PacketPath::RemainingDirectHops {
                        hash_width,
                        hop_count,
                        hops,
                    })
                }
            }
            RxLogPath::TraceSnrs(_) => None,
        }
    }
    pub fn trace_hash_width(&self) -> Option<TraceHashWidth> {
        if self.payload_type != PayloadType::Trace {
            return None;
        }
        self.packet_payload
            .get(8)
            .and_then(|&flags| TraceHashWidth::from_flags_byte(flags))
    }
}

impl LoginInfo {
    pub const fn is_admin(&self) -> bool {
        (self.permissions & PERM_ACL_ROLE_MASK) == PERM_ACL_ADMIN
    }
}

wire_enum! {
    #[derive(Copy)]
    #[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
    pub enum StatusTail {
        Legacy48,
        Unresolved([u8; 8]),
        Room52 { posted_count: u16, post_push_count: u16 },
        Repeater56 { rx_airtime: u32, receive_errors: u32 },
    }
}

impl StatusTail {
    pub const fn resolve(self, contact_type: Option<ContactType>) -> Self {
        match self {
            Self::Unresolved(t) => match contact_type {
                Some(ContactType::Room) => Self::Room52 {
                    posted_count: u16::from_le_bytes([t[0], t[1]]),
                    post_push_count: u16::from_le_bytes([t[2], t[3]]),
                },
                Some(_) => Self::Repeater56 {
                    rx_airtime: u32::from_le_bytes([t[0], t[1], t[2], t[3]]),
                    receive_errors: u32::from_le_bytes([t[4], t[5], t[6], t[7]]),
                },
                None => Self::Unresolved(t),
            },
            other => other,
        }
    }
}

impl StatusResponse {
    pub const fn resolve_tail(mut self, contact_type: Option<ContactType>) -> Self {
        self.tail = self.tail.resolve(contact_type);
        self
    }
    pub const fn rx_airtime(&self) -> u32 {
        match self.tail {
            StatusTail::Repeater56 { rx_airtime, .. } => rx_airtime,
            _ => 0,
        }
    }
    pub const fn receive_errors(&self) -> u32 {
        match self.tail {
            StatusTail::Repeater56 { receive_errors, .. } => receive_errors,
            _ => 0,
        }
    }
    pub const fn room_server_posted_count(&self) -> Option<u16> {
        match self.tail {
            StatusTail::Room52 { posted_count, .. } => Some(posted_count),
            _ => None,
        }
    }
    pub const fn room_server_post_push_count(&self) -> Option<u16> {
        match self.tail {
            StatusTail::Room52 {
                post_push_count, ..
            } => Some(post_push_count),
            _ => None,
        }
    }
}

impl AutoAddConfig {
    pub const OVERWRITE_OLDEST_BIT: u8 = 0x01;
    pub const CONTACTS_BIT: u8 = 0x02;
    pub const REPEATERS_BIT: u8 = 0x04;
    pub const ROOM_SERVERS_BIT: u8 = 0x08;
    pub const SENSORS_BIT: u8 = 0x10;
}

impl MessageSentInfo {
    pub const fn is_flood_route(&self) -> bool {
        self.route == 1
    }
}

impl PathInfo {
    pub fn out_hop_count(&self) -> Option<u8> {
        self.out_path.hop_count()
    }
}

macro_rules! wire_enum {
    ($(#[$meta:meta])* pub enum $name:ident { $($body:tt)* }) => {
        #[derive(Debug, Clone, PartialEq, Eq)]
        $(#[$meta])*
        pub enum $name { $($body)* }
    };
}
pub(crate) use wire_enum;

wire_enum! {
    pub enum InboundPacket {
        Ok, Error(Option<ErrorCode>), Battery(BatteryInfo), CurrentTime(u32), Disabled,
        SelfInfo(SelfInfo), DeviceInfo(DeviceCapabilities), PrivateKey(Secret<[u8; 64]>),
        AutoAddConfig(AutoAddConfig), DefaultFloodScope(Option<DefaultFloodScope>),
        CliReply(String), ContactsStart { count: u32 }, Contact(MeshContact),
        ContactsEnd { last_modified_secs: Option<u32> }, MessageSent(MessageSentInfo),
        NoMoreMessages, ContactMessageReceived(ContactMessage),
        ChannelMessageReceived(ChannelMessage), ChannelDataReceived(ChannelDatagram),
        Acknowledgement { code: [u8; 4], trip_time_ms: Option<u32> }, MessagesWaiting,
        Advertisement([u8; 32]), NewContact(MeshContact), PathUpdate([u8; 32]),
        StatusResponse(StatusResponse), TelemetryResponse(TelemetryResponse),
        BinaryResponse { tag: [u8; 4], data: Vec<u8> }, PathResponse(PathInfo),
        DiscoverResponse(DiscoverResponse), ControlData(ControlDataPacket),
        RawData(RawDataPacket), ContactDeleted([u8; 32]), ContactsFull, LoginSuccess(LoginInfo),
        LoginFailed { public_key_prefix: Option<[u8; 6]> }, StatsCore(CoreStats),
        StatsRadio(RadioStats), StatsPackets(PacketStats), ChannelInfo(ChannelInfo),
        CustomVars(BTreeMap<String, String>), RxLogData(ParsedRxLogData), TraceData(TraceInfo),
    }
}
