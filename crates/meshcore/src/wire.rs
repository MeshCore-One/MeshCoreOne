use alloc::{borrow::ToOwned, string::String, vec::Vec};

use crate::{
    crypto::Secret,
    lpp::{AvgMinMaxResponse, parse_avg_min_max as decode_avg_min_max},
    types::*,
};

pub use crate::lpp::{
    AvgMinMaxEntry as SensorAvgMinMaxEntry, AvgMinMaxResponse as SensorAvgMinMaxResponse,
};

pub fn parse_avg_min_max(data: &[u8]) -> Result<AvgMinMaxResponse, WireError> {
    decode_avg_min_max(data)
}

pub fn decode_path_len(encoded: u8) -> Option<PathLenDecoded> {
    let (m, hop_count) = (encoded >> 6, encoded & 0x3F);
    let byte_length = usize::from(m + 1) * usize::from(hop_count);
    (m <= MAX_PATH_HASH_MODE && byte_length <= MAX_PATH_BYTES).then_some(PathLenDecoded {
        hash_size: m + 1,
        hop_count,
        byte_length,
    })
}

pub fn read_u16_le_at(bytes: &[u8], offset: usize) -> Option<u16> {
    Some(u16::from_le_bytes(*bytes.get(offset..)?.first_chunk()?))
}

pub fn read_u32_le_at(bytes: &[u8], offset: usize) -> Option<u32> {
    Some(u32::from_le_bytes(*bytes.get(offset..)?.first_chunk()?))
}

pub fn pad_array<const N: usize>(bytes: &[u8]) -> [u8; N] {
    let n = bytes.len().min(N);
    let mut out = [0u8; N];
    out[..n].copy_from_slice(&bytes[..n]);
    out
}

pub const fn decode_hex_nibble(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

fn encode_hex(bytes: &[u8], digits: &[u8; 16]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(digits[(b >> 4) as usize] as char);
        out.push(digits[(b & 0x0F) as usize] as char);
    }
    out
}

pub fn encode_hex_lower(bytes: &[u8]) -> String {
    encode_hex(bytes, b"0123456789abcdef")
}

pub fn encode_hex_upper(bytes: &[u8]) -> String {
    encode_hex(bytes, b"0123456789ABCDEF")
}

pub fn decode_hex(hex: &str) -> Result<Vec<u8>, WireError> {
    let (pairs, rem) = hex.as_bytes().as_chunks::<2>();
    if !rem.is_empty() {
        return Err(bad_len("hex", hex.len() + 1, hex.len()));
    }
    pairs
        .iter()
        .map(|&[h, l]| {
            let hi = decode_hex_nibble(h).ok_or(WireError::InvalidHex(h))?;
            let lo = decode_hex_nibble(l).ok_or(WireError::InvalidHex(l))?;
            Ok((hi << 4) | lo)
        })
        .collect()
}

pub(crate) fn slice_to_nul(b: &[u8]) -> &[u8] {
    b.split(|&x| x == 0).next().unwrap_or(b)
}

fn cstr_lossy(b: &[u8]) -> String {
    String::from_utf8_lossy(slice_to_nul(b)).into_owned()
}

fn cstr_trimmed(b: &[u8]) -> String {
    cstr_lossy(b).trim_matches(char::is_control).to_owned()
}

pub fn utf8_prefix(s: &str, max_bytes: usize) -> &str {
    let mut end = max_bytes.min(s.len());
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

pub(crate) fn pad32_name(s: &str) -> [u8; 32] {
    pad_array(utf8_prefix(s, protocol_limits::MAX_USABLE_NAME_BYTES).as_bytes())
}

pub(crate) trait AsWire {
    fn put(self, b: &mut Vec<u8>);
}

macro_rules! impl_wire {
    ($($t:ty => |$v:ident, $b:ident| $body:expr;)+) => {
        $(impl AsWire for $t { fn put(self, $b: &mut Vec<u8>) { let $v = self; $body } })+
    };
}

impl_wire! {
    u8 => |v, b| b.push(v);
    u16 => |v, b| b.extend_from_slice(&v.to_le_bytes());
    u32 => |v, b| b.extend_from_slice(&v.to_le_bytes());
    i32 => |v, b| b.extend_from_slice(&v.to_le_bytes());
    &[u8] => |v, b| b.extend_from_slice(v);
    &str => |v, b| b.extend_from_slice(v.as_bytes());
}
impl<const N: usize> AsWire for &[u8; N] {
    fn put(self, b: &mut Vec<u8>) {
        b.extend_from_slice(self);
    }
}
impl<T: AsWire> AsWire for Option<T> {
    fn put(self, b: &mut Vec<u8>) {
        if let Some(v) = self {
            v.put(b);
        }
    }
}

macro_rules! pkt {
    ($code:ident) => {
        alloc::vec![CommandCode::$code.as_byte()]
    };
    ($code:ident: $($part:expr),+ $(,)?) => {{
        let mut b = alloc::vec![CommandCode::$code.as_byte()];
        $($crate::wire::AsWire::put($part, &mut b);)+
        b
    }};
}
pub(crate) use pkt;

pub fn response_code(pkt: &InboundPacket) -> Option<ResponseCode> {
    use {InboundPacket as P, ResponseCode as C};
    Some(match pkt {
        P::SelfInfo(_) => C::SelfInfo,
        P::DeviceInfo(_) => C::DeviceInfo,
        P::Battery(_) => C::Battery,
        P::CurrentTime(_) => C::CurrentTime,
        P::AutoAddConfig(_) => C::AutoAddConfig,
        P::AllowedRepeatFreq(_) => C::AllowedRepeatFreq,
        P::TuningParams(_) => C::TuningParams,
        P::CustomVars(_) => C::CustomVars,
        P::DefaultFloodScope(_) => C::DefaultFloodScope,
        P::MessageSent(_) => C::MessageSent,
        P::PrivateKey(_) => C::PrivateKey,
        _ => return None,
    })
}

pub fn parse_owner_info(data: &[u8]) -> OwnerInfoResponse {
    let raw = String::from_utf8_lossy(slice_to_nul(data));
    let mut it = raw.splitn(3, '\n').map(|s| {
        s.trim_matches(|c: char| c.is_control() || c.is_whitespace())
            .to_owned()
    });
    let mut next = || it.next().unwrap_or_default();
    OwnerInfoResponse {
        firmware_version: next(),
        node_name: next(),
        owner_info: next(),
    }
}

pub fn encode_update_contact(c: &MeshContact) -> Vec<u8> {
    let path = pad_array::<MAX_PATH_BYTES>(c.out_path.bytes());
    pkt!(
        UpdateContact:
        &c.public_key, c.contact_type.as_byte(), c.flags.0, c.out_path.encoded_len(),
        &path,
        &pad32_name(&c.advertised_name),
        c.last_advertisement_secs, c.latitude_e6, c.longitude_e6,
        (c.last_modified_secs != 0).then_some(c.last_modified_secs)
    )
}

struct WireReader<'a>(&'a [u8]);

macro_rules! reader_int {
    ($($fn:ident -> $ty:ident),+) => {$(
        fn $fn(&mut self) -> Result<$ty, WireError> {
            Ok($ty::from_le_bytes(self.arr()?))
        }
    )+};
}

impl<'a> WireReader<'a> {
    fn u8(&mut self) -> Result<u8, WireError> {
        Ok(self.bytes(1)?[0])
    }
    fn i8(&mut self) -> Result<i8, WireError> {
        Ok(self.u8()? as i8)
    }
    fn bytes(&mut self, n: usize) -> Result<&'a [u8], WireError> {
        let (h, r) = self.0.split_at_checked(n).ok_or(WireError::Truncated)?;
        self.0 = r;
        Ok(h)
    }
    fn arr<const N: usize>(&mut self) -> Result<[u8; N], WireError> {
        self.bytes(N)?.try_into().map_err(|_| WireError::Truncated)
    }
    reader_int!(u16 -> u16, i16 -> i16, u32 -> u32, i32 -> i32);
    fn cstr(&mut self, n: usize) -> Result<String, WireError> {
        Ok(cstr_lossy(self.bytes(n)?))
    }
    fn cstr_trim(&mut self, n: usize) -> Result<String, WireError> {
        Ok(cstr_trimmed(self.bytes(n)?))
    }
    fn text_type(&mut self) -> Result<TextType, WireError> {
        let b = self.u8()?;
        TextType::from_byte(b).ok_or(WireError::InvalidDataType(u16::from(b)))
    }
    fn take_rest(&mut self) -> &'a [u8] {
        core::mem::take(&mut self.0)
    }
}

pub fn parse_packet(bytes: &[u8]) -> Result<InboundPacket, WireError> {
    use {InboundPacket as P, ResponseCode as C};
    let (&first, payload) = bytes.split_first().ok_or(WireError::Truncated)?;
    let code = C::from_byte(first).ok_or(WireError::UnknownResponseCode(first))?;
    let mut r = WireReader(payload);
    let v3_snr =
        |r: &mut WireReader<'_>, v3: bool| v3.then(|| r.bytes(3).map(|b| b[0] as i8)).transpose();
    Ok(match code {
        C::Ok => P::Ok,
        C::Error => P::Error(payload.first().copied().map(ErrorCode::from_byte)),
        C::Battery => P::Battery(BatteryInfo {
            level_mv: r.u16()?,
            storage: (r.0.len() >= 8)
                .then(|| {
                    Ok::<_, WireError>(BatteryStorage {
                        used_kb: r.u32()?,
                        total_kb: r.u32()?,
                    })
                })
                .transpose()?,
        }),
        C::CurrentTime => P::CurrentTime(r.u32()?),
        C::Disabled => P::Disabled,
        C::SelfInfo => P::SelfInfo(SelfInfo {
            advertisement_type: ContactType::from_byte(r.u8()?),
            tx_power: r.i8()?,
            max_tx_power: r.i8()?,
            public_key: r.arr()?,
            latitude_e6: r.i32()?,
            longitude_e6: r.i32()?,
            other_params: {
                let (ma, alp, tm, manual) = (r.u8()?, r.u8()?, r.u8()?, r.u8()? > 0);
                OtherParamsConfig {
                    manual_add_contacts: manual,
                    telemetry_mode_base: tm & 3,
                    telemetry_mode_location: (tm >> 2) & 3,
                    telemetry_mode_environment: (tm >> 4) & 3,
                    advertisement_location_policy: alp,
                    multi_acks: ma,
                }
            },
            radio_frequency_khz: r.u32()?,
            radio_bandwidth_hz: r.u32()?,
            radio_spreading_factor: r.u8()?,
            radio_coding_rate: r.u8()?,
            name: cstr_trimmed(r.take_rest()),
        }),
        C::DeviceInfo => {
            let fw = r.u8()?;
            P::DeviceInfo(if fw < 3 {
                DeviceCapabilities {
                    firmware_version: fw,
                    ..Default::default()
                }
            } else {
                DeviceCapabilities {
                    firmware_version: fw,
                    max_contacts: u16::from(r.u8()?) * 2,
                    max_channels: r.u8()?,
                    ble_pin: r.u32()?,
                    firmware_build: r.cstr_trim(12)?,
                    model: r.cstr_trim(40)?,
                    version: r.cstr_trim(20)?,
                    client_repeat: fw >= 9 && !r.0.is_empty() && r.u8()? != 0,
                    path_hash_mode: if fw >= 10 && !r.0.is_empty() {
                        r.u8()?
                    } else {
                        0
                    },
                }
            })
        }
        C::PrivateKey => P::PrivateKey(Secret::new(r.arr()?)),
        C::AutoAddConfig => P::AutoAddConfig(AutoAddConfig {
            bitmask: r.u8()?,
            max_hops: if r.0.is_empty() { 0 } else { r.u8()? },
        }),
        C::TuningParams => P::TuningParams(TuningParams {
            rx_delay_base_milli: r.u32()?,
            airtime_factor_milli: r.u32()?,
        }),
        C::AllowedRepeatFreq => {
            if !payload.len().is_multiple_of(8) {
                return Err(bad_len(
                    "allowed_repeat_freq",
                    (payload.len() / 8) * 8,
                    payload.len(),
                ));
            }
            let mut ranges = Vec::with_capacity(payload.len() / 8);
            while !r.0.is_empty() {
                ranges.push(AllowedRepeatFreqRange {
                    lower_freq_khz: r.u32()?,
                    upper_freq_khz: r.u32()?,
                });
            }
            P::AllowedRepeatFreq(ranges)
        }
        C::DefaultFloodScope => P::DefaultFloodScope(
            (!payload.is_empty())
                .then(|| {
                    Ok::<_, WireError>(DefaultFloodScope {
                        name: r.cstr(31)?,
                        scope_key: Secret::new(r.arr()?),
                    })
                })
                .transpose()?,
        ),
        C::CliReply => P::CliReply(String::from_utf8_lossy(payload).into_owned()),
        C::ContactStart => P::ContactsStart { count: r.u32()? },
        C::Contact => P::Contact(parse_contact(&mut r)?),
        C::ContactEnd => P::ContactsEnd {
            last_modified_secs: read_u32_le_at(payload, 0),
        },
        C::MessageSent => P::MessageSent(MessageSentInfo {
            route: r.u8()?,
            expected_ack: r.arr()?,
            suggested_timeout_ms: r.u32()?,
        }),
        C::NoMoreMessages => P::NoMoreMessages,
        C::ContactMessageReceived | C::ContactMessageReceivedV3 => {
            let snr_quarter_db = v3_snr(&mut r, code == C::ContactMessageReceivedV3)?;
            let (sender_public_key_prefix, path_length, text_type, sender_timestamp_secs) =
                (r.arr()?, r.u8()?, r.text_type()?, r.u32()?);
            P::ContactMessageReceived(ContactMessage {
                sender_public_key_prefix,
                path_length,
                text_type,
                sender_timestamp_secs,
                signature: (text_type == TextType::Signed)
                    .then(|| r.arr())
                    .transpose()?,
                text: String::from_utf8_lossy(r.take_rest()).into_owned(),
                snr_quarter_db,
            })
        }
        C::ChannelMessageReceived | C::ChannelMessageReceivedV3 => {
            let snr_quarter_db = v3_snr(&mut r, code == C::ChannelMessageReceivedV3)?;
            P::ChannelMessageReceived(ChannelMessage {
                channel_index: r.u8()?,
                path_length: r.u8()?,
                text_type: r.text_type()?,
                sender_timestamp_secs: r.u32()?,
                text: String::from_utf8_lossy(r.take_rest()).into_owned(),
                snr_quarter_db,
            })
        }
        C::ChannelDataReceived => {
            let snr_quarter_db = r.i8()?;
            r.bytes(2)?;
            let (channel_index, path_length, data_type, n) =
                (r.u8()?, r.u8()?, r.u16()?, usize::from(r.u8()?));
            P::ChannelDataReceived(ChannelDatagram {
                channel_index,
                path_length,
                data_type,
                data: r.bytes(n)?.to_vec(),
                snr_quarter_db,
            })
        }
        C::Ack => P::Acknowledgement {
            code: r.arr()?,
            trip_time_ms: (r.0.len() >= 4).then(|| r.u32()).transpose()?,
        },
        C::MessagesWaiting => P::MessagesWaiting,
        C::RawData => P::RawData(RawDataPacket {
            snr_quarter_db: r.i8()?,
            rssi: r.i8()?,
            payload: {
                r.u8()?;
                r.take_rest().to_vec()
            },
        }),
        C::Advertisement => P::Advertisement(r.arr()?),
        C::NewAdvertisement => P::NewContact(parse_contact(&mut r)?),
        C::PathUpdate => P::PathUpdate(r.arr()?),
        C::StatusResponse => {
            r.u8()?;
            let prefix = r.arr()?;
            P::StatusResponse(parse_status_body(r.take_rest(), prefix, None)?)
        }
        C::TelemetryResponse => {
            r.u8()?;
            P::TelemetryResponse(TelemetryResponse {
                public_key_prefix: r.arr()?,
                tag: None,
                raw_data: r.take_rest().to_vec(),
            })
        }
        C::BinaryResponse => {
            r.u8()?;
            P::BinaryResponse {
                tag: r.arr()?,
                data: r.take_rest().to_vec(),
            }
        }
        C::PathDiscoveryResponse => {
            r.u8()?;
            P::PathResponse(PathInfo {
                public_key_prefix: r.arr()?,
                out_path: read_path(&mut r)?,
                in_path: read_path(&mut r)?,
            })
        }
        C::ControlData => {
            let (snr, rssi, path_length, pt) = (r.i8()?, r.i8()?, r.u8()?, r.u8()?);
            if (pt & 0xF0) == 0x90 {
                let (snr_in_quarter_db, tag) = (r.i8()?, r.arr()?);
                let key_len = match r.0.len() {
                    8 | 32 => r.0.len(),
                    actual => return Err(bad_len("discover response public key", 32, actual)),
                };
                P::DiscoverResponse(DiscoverResponse {
                    node_type: ContactType::from_byte(pt & 0x0F),
                    snr_in_quarter_db,
                    snr_quarter_db: snr,
                    rssi,
                    path_length,
                    tag,
                    public_key: r.bytes(key_len)?.to_vec(),
                })
            } else if (pt & 0x80) != 0 {
                P::ControlData(ControlDataPacket {
                    snr_quarter_db: snr,
                    rssi,
                    path_length,
                    payload_type: pt,
                    payload: r.take_rest().to_vec(),
                })
            } else {
                return Err(WireError::InvalidDataType(u16::from(pt)));
            }
        }
        C::ContactDeleted => P::ContactDeleted(r.arr()?),
        C::ContactsFull => P::ContactsFull,
        C::LoginSuccess => {
            let (ind, public_key_prefix) = (r.u8()?, r.arr()?);
            let mut permissions = match ind {
                1 => PERM_ACL_ADMIN,
                0 => PERM_ACL_READ_WRITE,
                _ => PERM_ACL_GUEST,
            };
            let server_time_secs = if payload.len() >= 11 {
                let epoch = r.u32()?;
                (epoch != 0).then_some(epoch)
            } else {
                None
            };
            let firmware_level = if payload.len() >= 13 {
                let (fw, lvl) = (r.u8()?, r.u8()?);
                if lvl >= 1 {
                    permissions = if ind == 1 { fw | PERM_ACL_ADMIN } else { fw };
                }
                Some(lvl)
            } else {
                None
            };
            P::LoginSuccess(LoginInfo {
                permissions,
                public_key_prefix,
                server_time_secs,
                firmware_level,
            })
        }
        C::LoginFailed => P::LoginFailed {
            public_key_prefix: payload.get(1..7).and_then(|s| s.try_into().ok()),
        },
        C::Stats => match r.u8()? {
            0 => P::StatsCore(CoreStats {
                battery_mv: r.u16()?,
                uptime_seconds: r.u32()?,
                errors: r.u16()?,
                queue_length: r.u8()?,
            }),
            1 => P::StatsRadio(RadioStats {
                noise_floor: r.i16()?,
                last_rssi: r.i8()?,
                last_snr_quarter_db: r.i8()?,
                tx_airtime_seconds: r.u32()?,
                rx_airtime_seconds: r.u32()?,
            }),
            2 => P::StatsPackets(PacketStats {
                received: r.u32()?,
                sent: r.u32()?,
                flood_tx: r.u32()?,
                direct_tx: r.u32()?,
                flood_rx: r.u32()?,
                direct_rx: r.u32()?,
                receive_errors: r.u32()?,
            }),
            x => return Err(WireError::UnknownStatsType(x)),
        },
        C::ChannelInfo => P::ChannelInfo(ChannelInfo {
            index: r.u8()?,
            name: r.cstr(32)?,
            secret: Secret::new(r.arr()?),
        }),
        C::CustomVars => P::CustomVars(
            String::from_utf8_lossy(payload)
                .split(',')
                .filter_map(|p| p.split_once(':'))
                .filter(|(k, _)| !k.is_empty())
                .map(|(k, v)| (k.to_owned(), v.to_owned()))
                .collect(),
        ),
        C::LogData => {
            let (snr, rssi) = (r.i8()?, r.i8()?);
            P::RxLogData(
                parse_rx_log(Some(snr), Some(rssi), r.take_rest()).ok_or(WireError::Truncated)?,
            )
        }
        C::TraceData => {
            r.u8()?;
            let (path_length, flags, tag, auth_code) = (r.u8()?, r.u8()?, r.u32()?, r.u32()?);
            let hs = 1usize << usize::from(flags & 3);
            if !usize::from(path_length).is_multiple_of(hs) {
                return Err(WireError::InvalidArgument(
                    "trace path_length must be a multiple of 1 << (flags & 3)",
                ));
            }
            let (hashes, snrs, final_snr) = (
                r.bytes(usize::from(path_length))?,
                r.bytes(usize::from(path_length) / hs)?,
                r.i8()?,
            );
            let path = hashes
                .chunks_exact(hs)
                .zip(snrs)
                .map(|(h, &s)| TraceHopEntry::Intermediate {
                    hop_hash: h.iter().any(|&b| b != 0xFF).then(|| h.to_vec()),
                    snr_quarter_db: s as i8,
                })
                .chain(core::iter::once(TraceHopEntry::LocalReceiverSnr {
                    snr_quarter_db: final_snr,
                }))
                .collect();
            P::TraceData(TraceInfo {
                tag,
                auth_code,
                flags,
                path_length,
                path,
            })
        }
        C::UnknownPush(code) => P::UnknownPush {
            code,
            payload: r.take_rest().to_vec(),
        },
    })
}

fn parse_contact(r: &mut WireReader<'_>) -> Result<MeshContact, WireError> {
    Ok(MeshContact {
        public_key: r.arr()?,
        contact_type: ContactType::from_byte(r.u8()?),
        flags: ContactFlags(r.u8()?),
        out_path: {
            let l = r.u8()?;
            MeshPath::from_wire_lossy(l, r.bytes(MAX_PATH_BYTES)?)
        },
        advertised_name: r.cstr_trim(32)?,
        last_advertisement_secs: r.u32()?,
        latitude_e6: r.i32()?,
        longitude_e6: r.i32()?,
        last_modified_secs: r.u32()?,
    })
}

fn decode_path_len_checked(
    encoded: u8,
    context: &'static str,
) -> Result<PathLenDecoded, WireError> {
    decode_path_len(encoded).ok_or_else(|| {
        let hash_size = (encoded >> 6) + 1;
        if hash_size > 3 {
            WireError::InvalidPathHashSize(hash_size)
        } else {
            bad_len(
                context,
                MAX_PATH_BYTES,
                usize::from(hash_size) * usize::from(encoded & 0x3F),
            )
        }
    })
}

fn read_path(r: &mut WireReader<'_>) -> Result<MeshPath, WireError> {
    let l = r.u8()?;
    let d = decode_path_len_checked(l, "path")?;
    MeshPath::direct(d.hash_size, r.bytes(d.byte_length)?.to_vec())
}

pub fn parse_status_body(
    data: &[u8],
    public_key_prefix: [u8; 6],
    contact_type: Option<ContactType>,
) -> Result<StatusResponse, WireError> {
    if data.len() < 48 {
        return Err(WireError::Truncated);
    }
    let mut r = WireReader(data);
    Ok(StatusResponse {
        public_key_prefix,
        battery_mv: r.u16()?,
        tx_queue_length: r.u16()?,
        noise_floor: r.i16()?,
        last_rssi: r.i16()?,
        packets_received: r.u32()?,
        packets_sent: r.u32()?,
        airtime: r.u32()?,
        uptime: r.u32()?,
        sent_flood: r.u32()?,
        sent_direct: r.u32()?,
        received_flood: r.u32()?,
        received_direct: r.u32()?,
        full_events: r.u16()?,
        last_snr_quarter_db: r.i16()?,
        direct_duplicates: r.u16()?,
        flood_duplicates: r.u16()?,
        tail: if data.len() >= 52 {
            StatusTail::Unresolved(pad_array::<8>(r.take_rest())).resolve(contact_type)
        } else {
            StatusTail::Legacy48
        },
    })
}

pub fn parse_neighbours(
    data: &[u8],
    public_key_prefix: [u8; 6],
    tag: [u8; 4],
    prefix_len: usize,
) -> Result<NeighboursResponse, WireError> {
    if !(1..=32).contains(&prefix_len) {
        return Err(WireError::InvalidArgument(
            "neighbour prefix_len must be 1..=32",
        ));
    }
    let mut r = WireReader(data);
    let (total_count, results_count) = (r.i16()?, r.i16()?);
    if total_count < 0 || results_count < 0 {
        return Err(WireError::InvalidArgument("negative neighbour count"));
    }
    let count = results_count as usize;
    let mut neighbours = Vec::with_capacity(count.min(r.0.len() / (prefix_len + 5)));
    for _ in 0..count {
        neighbours.push(Neighbour {
            public_key_prefix: r.bytes(prefix_len)?.to_vec(),
            seconds_ago: r.u32()?,
            snr_quarter_db: r.i8()?,
        });
    }
    Ok(NeighboursResponse {
        public_key_prefix,
        tag,
        total_count,
        neighbours,
    })
}

pub fn parse_regions(response_data: &[u8]) -> Result<Vec<String>, WireError> {
    let mut r = WireReader(response_data);
    r.u32()?;
    Ok(cstr_trimmed(r.take_rest())
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty() && *s != "*")
        .map(str::to_owned)
        .collect())
}

pub fn parse_rx_log(snr: Option<i8>, rssi: Option<i8>, payload: &[u8]) -> Option<ParsedRxLogData> {
    let mut r = WireReader(payload);
    let h = r.u8().ok()?;
    let route_type = RouteType::from_byte(h & 0x03)?;
    let (payload_type, payload_version) =
        (PayloadType::from_bits((h >> 2) & 0x0F), (h >> 6) & 0x03);
    let transport_code = if matches!(route_type, RouteType::TcFlood | RouteType::TcDirect) {
        Some(r.arr().ok()?)
    } else {
        None
    };
    let path_length = r.u8().ok()?;
    let path = if payload_type == PayloadType::Trace {
        if path_length > MAX_HOP_COUNT {
            return None;
        }
        RxLogPath::TraceSnrs(
            r.bytes(usize::from(path_length))
                .ok()?
                .iter()
                .map(|&b| b as i8)
                .collect(),
        )
    } else {
        let d = decode_path_len(path_length)?;
        let nodes = r.bytes(d.byte_length).ok()?.to_vec();
        RxLogPath::Hops(MeshPath::direct(d.hash_size, nodes).ok()?)
    };
    Some(ParsedRxLogData {
        snr_quarter_db: snr,
        rssi,
        raw_payload: payload.to_vec(),
        route_type,
        payload_type,
        payload_version,
        transport_code,
        path,
        packet_payload: r.take_rest().to_vec(),
    })
}
