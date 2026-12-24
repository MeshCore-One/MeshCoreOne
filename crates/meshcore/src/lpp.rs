use alloc::vec::Vec;

enum Kind {
    Digital,
    UInt,
    Scaled(bool, f64),
    Vec3(f64),
    Time,
    Rgb,
    Gps,
    Polyline,
}

macro_rules! lpp_types {
    ($( $variant:ident = ($code:tt, $size:expr, $name:expr, $kind:expr), )+) => {
        #[derive(Debug, Clone, Copy, PartialEq, Eq)]
        #[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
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
    AnalogInput = (2, 2, "Analog Input", Kind::Scaled(true, 100.0)),
    AnalogOutput = (3, 2, "Analog Output", Kind::Scaled(true, 100.0)),
    GenericSensor = (100, 4, "Sensor", Kind::UInt),
    Illuminance = (101, 2, "Illuminance", Kind::UInt),
    Presence = (102, 1, "Presence", Kind::Digital),
    Temperature = (103, 2, "Temperature", Kind::Scaled(true, 10.0)),
    Humidity = (104, 1, "Humidity", Kind::Scaled(false, 2.0)),
    Accelerometer = (113, 6, "Accelerometer", Kind::Vec3(1000.0)),
    Barometer = (115, 2, "Pressure", Kind::Scaled(false, 10.0)),
    Voltage = (116, 2, "Voltage", Kind::Scaled(false, 100.0)),
    // Signed to match LPPReader::readCurrent (bidirectional charge/discharge current).
    Current = (117, 2, "Current", Kind::Scaled(true, 1000.0)),
    Frequency = (118, 4, "Frequency", Kind::UInt),
    Percentage = (120, 1, "Percentage", Kind::UInt),
    Altitude = (121, 2, "Altitude", Kind::Scaled(true, 1.0)),
    Load = (122, 3, "Load", Kind::Scaled(true, 1000.0)),
    Concentration = (125, 2, "Concentration", Kind::UInt),
    Power = (128, 2, "Power", Kind::UInt),
    Distance = (130, 4, "Distance", Kind::Scaled(false, 1000.0)),
    Energy = (131, 4, "Energy", Kind::Scaled(false, 1000.0)),
    Direction = (132, 2, "Direction", Kind::UInt),
    UnixTime = (133, 4, "Time", Kind::Time),
    Gyrometer = (134, 6, "Gyrometer", Kind::Vec3(100.0)),
    Colour = (135, 3, "Colour", Kind::Rgb),
    Gps = (136, 9, "GPS", Kind::Gps),
    SwitchValue = (142, 1, "Switch", Kind::Digital),
    Polyline = (240, 8, "Polyline", Kind::Polyline),
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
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
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct LppDataPoint {
    pub channel: u8,
    pub sensor_type: LppSensorType,
    pub value: LppValue,
}

pub fn decode_lpp(mut cursor: &[u8]) -> Vec<LppDataPoint> {
    let mut points = Vec::new();
    while let Some((&[channel, type_code], payload)) = cursor.split_first_chunk::<2>() {
        // Channel 0 marks end-of-data (prevents AES zero-padding from decoding as DigitalInput).
        if channel == 0 {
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
            Kind::Scaled(signed, div) => LppValue::Float(scaled(d, signed, div)),
            Kind::Vec3(div) => LppValue::Vector3 {
                x: scaled(&d[0..2], true, div),
                y: scaled(&d[2..4], true, div),
                z: scaled(&d[4..6], true, div),
            },
            Kind::Time => LppValue::Timestamp(u32::from_be_bytes([d[0], d[1], d[2], d[3]])),
            Kind::Rgb => LppValue::Rgb {
                red: d[0],
                green: d[1],
                blue: d[2],
            },
            Kind::Gps => LppValue::Gps {
                latitude: scaled(&d[0..3], true, 10_000.0),
                longitude: scaled(&d[3..6], true, 10_000.0),
                altitude: scaled(&d[6..9], true, 100.0),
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

fn scaled(bytes: &[u8], signed: bool, div: f64) -> f64 {
    let init = if signed && (bytes[0] & 0x80) != 0 {
        u64::MAX
    } else {
        0
    };
    let raw = bytes.iter().fold(init, |acc, &b| (acc << 8) | u64::from(b));
    (if signed {
        raw as i64 as f64
    } else {
        raw as f64
    }) / div
}
