use alloc::vec::Vec;

use crate::WireError;

const LPP_AES_ZERO_PAD_END_CHANNEL: u8 = 0;

enum Kind {
    Digital,
    UInt,
    SignedScaled(f64),
    UnsignedScaled(f64),
    Vec3(f64),
    Time,
    Rgb,
    Gps,
    Polyline,
}

macro_rules! lpp_types {
    ($( $variant:ident = ($code:tt, $size:expr, $name:expr, $kind:expr), )+) => {
        #[derive(Debug, Clone, Copy, PartialEq, Eq)]
        #[repr(u8)]
        pub enum LppSensorType {
            $($variant = $code,)+
        }

        impl LppSensorType {
            const fn from_byte(byte: u8) -> Option<Self> {
                match byte { $($code => Some(Self::$variant),)+ _ => None }
            }

            const fn spec(self) -> (usize, &'static str, Kind) {
                match self { $(Self::$variant => ($size, $name, $kind),)+ }
            }

            pub const fn name(self) -> &'static str {
                self.spec().1
            }
        }
    };
}

lpp_types! {
    DigitalInput = (0, 1, "Digital Input", Kind::Digital),
    DigitalOutput = (1, 1, "Digital Output", Kind::Digital),
    AnalogInput = (2, 2, "Analog Input", Kind::SignedScaled(100.0)),
    AnalogOutput = (3, 2, "Analog Output", Kind::SignedScaled(100.0)),
    GenericSensor = (100, 4, "Sensor", Kind::UInt),
    Illuminance = (101, 2, "Illuminance", Kind::UInt),
    Presence = (102, 1, "Presence", Kind::Digital),
    Temperature = (103, 2, "Temperature", Kind::SignedScaled(10.0)),
    Humidity = (104, 1, "Humidity", Kind::UnsignedScaled(2.0)),
    Accelerometer = (113, 6, "Accelerometer", Kind::Vec3(1000.0)),
    Barometer = (115, 2, "Pressure", Kind::UnsignedScaled(10.0)),
    Voltage = (116, 2, "Voltage", Kind::UnsignedScaled(100.0)),
    Current = (117, 2, "Current", Kind::SignedScaled(1000.0)),
    Frequency = (118, 4, "Frequency", Kind::UInt),
    Percentage = (120, 1, "Percentage", Kind::UInt),
    Altitude = (121, 2, "Altitude", Kind::SignedScaled(1.0)),
    Load = (122, 3, "Load", Kind::SignedScaled(1000.0)),
    Concentration = (125, 2, "Concentration", Kind::UInt),
    Power = (128, 2, "Power", Kind::UInt),
    Distance = (130, 4, "Distance", Kind::UnsignedScaled(1000.0)),
    Energy = (131, 4, "Energy", Kind::UnsignedScaled(1000.0)),
    Direction = (132, 2, "Direction", Kind::UInt),
    UnixTime = (133, 4, "Time", Kind::Time),
    Gyrometer = (134, 6, "Gyrometer", Kind::Vec3(100.0)),
    Colour = (135, 3, "Colour", Kind::Rgb),
    Gps = (136, 9, "GPS", Kind::Gps),
    SwitchValue = (142, 1, "Switch", Kind::Digital),
    Polyline = (240, 8, "Polyline", Kind::Polyline),
}

#[derive(Debug, Clone, PartialEq)]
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

#[derive(Debug, Clone, PartialEq)]
pub struct LppDataPoint {
    pub channel: u8,
    pub sensor_type: LppSensorType,
    pub value: LppValue,
}

pub fn decode_lpp(mut cursor: &[u8]) -> Vec<LppDataPoint> {
    let mut points = Vec::new();
    while let Some((&[channel, type_code], payload)) = cursor.split_first_chunk::<2>() {
        if channel == LPP_AES_ZERO_PAD_END_CHANNEL {
            break;
        }
        let Some(sensor_type) = LppSensorType::from_byte(type_code) else {
            break;
        };
        let (min_size, _, kind) = sensor_type.spec();
        let size = match kind {
            Kind::Polyline => match payload.first().copied().map(usize::from) {
                Some(n) if n >= min_size => n,
                _ => break,
            },
            _ => min_size,
        };
        let Some((d, next)) = payload.split_at_checked(size) else {
            break;
        };
        let value = match kind {
            Kind::Digital => LppValue::Digital(d[0] != 0),
            Kind::UInt => LppValue::Integer(d.iter().fold(0i64, |a, &b| (a << 8) | i64::from(b))),
            Kind::SignedScaled(div) => LppValue::Float(signed_scaled(d, div)),
            Kind::UnsignedScaled(div) => LppValue::Float(unsigned_scaled(d, div)),
            Kind::Vec3(div) => LppValue::Vector3 {
                x: signed_scaled(&d[0..2], div),
                y: signed_scaled(&d[2..4], div),
                z: signed_scaled(&d[4..6], div),
            },
            Kind::Time => LppValue::Timestamp(u32::from_be_bytes([d[0], d[1], d[2], d[3]])),
            Kind::Rgb => LppValue::Rgb {
                red: d[0],
                green: d[1],
                blue: d[2],
            },
            Kind::Gps => LppValue::Gps {
                latitude: signed_scaled(&d[0..3], 10_000.0),
                longitude: signed_scaled(&d[3..6], 10_000.0),
                altitude: signed_scaled(&d[6..9], 100.0),
            },
            Kind::Polyline => LppValue::Polyline(d.to_vec()),
        };
        cursor = next;
        points.push(LppDataPoint {
            channel,
            sensor_type,
            value,
        });
    }
    points
}

fn signed_scaled(bytes: &[u8], div: f64) -> f64 {
    let init = if (bytes[0] & 0x80) != 0 { u64::MAX } else { 0 };
    let raw = bytes.iter().fold(init, |acc, &b| (acc << 8) | u64::from(b));
    (raw as i64 as f64) / div
}

fn unsigned_scaled(bytes: &[u8], div: f64) -> f64 {
    let raw = bytes.iter().fold(0u64, |acc, &b| (acc << 8) | u64::from(b));
    (raw as f64) / div
}

#[derive(Debug, Clone, PartialEq)]
pub struct AvgMinMaxEntry {
    pub channel: u8,
    pub lpp_type: u8,
    pub sensor_type: Option<LppSensorType>,
    pub min: f64,
    pub max: f64,
    pub avg: f64,
}

#[derive(Debug, Clone, PartialEq)]
pub struct AvgMinMaxResponse {
    pub server_time_secs: u32,
    pub entries: Vec<AvgMinMaxEntry>,
}

pub const fn lpp_data_size(lpp_type: u8) -> usize {
    match lpp_type {
        136 => 9,
        240 => 8,
        113 | 134 => 6,
        100 | 118 | 130 | 131 | 133 => 4,
        135 => 3,
        2 | 3 | 101 | 103 | 104 | 115 | 116 | 117 | 121 | 125 | 128 | 132 => 2,
        _ => 1,
    }
}

pub const fn lpp_data_multiplier(lpp_type: u8) -> u32 {
    match lpp_type {
        117 | 130 | 131 => 1000,
        2 | 3 | 116 => 100,
        103 | 104 | 115 => 10,
        _ => 1,
    }
}

pub const fn lpp_data_is_signed(lpp_type: u8) -> bool {
    matches!(lpp_type, 2 | 3 | 103 | 113 | 121 | 134 | 136)
}

fn lpp_data_get_float(bytes: &[u8], multiplier: u32, is_signed: bool) -> f64 {
    let raw = bytes.iter().fold(0u64, |acc, &b| (acc << 8) | u64::from(b));
    let div = f64::from(multiplier);
    if is_signed && !bytes.is_empty() && bytes.len() <= 4 {
        let bits = bytes.len() * 8;
        let sign_bit = 1u64 << (bits - 1);
        if (raw & sign_bit) != 0 {
            let mag = (1u64 << bits) - raw;
            return -(mag as f64) / div;
        }
    }
    (raw as f64) / div
}

pub fn encode_lpp_data_float(value: f64, lpp_type: u8, out: &mut Vec<u8>) {
    let size = lpp_data_size(lpp_type);
    let mult = f64::from(lpp_data_multiplier(lpp_type));
    let is_signed = lpp_data_is_signed(lpp_type);
    let sign = value < 0.0;
    let abs_val = if sign { -value } else { value };
    let mut v = (abs_val * mult) as u32;
    if is_signed && sign && size < 4 {
        let mask = (1u32 << (size * 8)) - 1;
        v &= mask;
        v = mask.wrapping_sub(v).wrapping_add(1);
    } else if is_signed && sign && size == 4 {
        v = (!v).wrapping_add(1);
    }
    for shift_idx in (0..size).rev() {
        let byte = if shift_idx < 4 {
            ((v >> (shift_idx * 8)) & 0xFF) as u8
        } else {
            0
        };
        out.push(byte);
    }
}

pub fn parse_avg_min_max(data: &[u8]) -> Result<AvgMinMaxResponse, WireError> {
    let (&rtc_bytes, mut cursor) = data.split_first_chunk::<4>().ok_or(WireError::Truncated)?;
    let server_time_secs = u32::from_le_bytes(rtc_bytes);
    let mut entries = Vec::new();
    while !cursor.is_empty() {
        if cursor[0] == LPP_AES_ZERO_PAD_END_CHANNEL {
            break;
        }
        let (&[channel, lpp_type], rest) = cursor
            .split_first_chunk::<2>()
            .ok_or(WireError::Truncated)?;
        let sz = lpp_data_size(lpp_type);
        let mult = lpp_data_multiplier(lpp_type);
        let is_signed = lpp_data_is_signed(lpp_type);
        let (triple_bytes, next) = rest
            .split_at_checked(sz.saturating_mul(3))
            .ok_or(WireError::Truncated)?;
        let min = lpp_data_get_float(&triple_bytes[..sz], mult, is_signed);
        let max = lpp_data_get_float(&triple_bytes[sz..2 * sz], mult, is_signed);
        let avg = lpp_data_get_float(&triple_bytes[2 * sz..3 * sz], mult, is_signed);
        entries.push(AvgMinMaxEntry {
            channel,
            lpp_type,
            sensor_type: LppSensorType::from_byte(lpp_type),
            min,
            max,
            avg,
        });
        cursor = next;
    }
    Ok(AvgMinMaxResponse {
        server_time_secs,
        entries,
    })
}
