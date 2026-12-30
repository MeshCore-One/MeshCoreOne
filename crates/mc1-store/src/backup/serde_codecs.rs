use crate::codec::uuid_v4::{BleMacBytes, RoomAuthorPrefixBytes, UuidBytes};
use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use mc1_codecs::{format_uuid_upper, parse_uuid};
use serde::{
    Deserialize, Deserializer, Serializer,
    de::{self, Visitor},
    ser::Error as _,
};
use std::fmt;

fn decode_uuid<E: de::Error>(raw: &str) -> Result<UuidBytes, E> {
    parse_uuid(raw).ok_or_else(|| E::custom("invalid UUID string"))
}

fn decode_base64<E: de::Error>(raw: &str) -> Result<Vec<u8>, E> {
    BASE64_STANDARD
        .decode(raw)
        .map_err(|err| E::custom(format!("invalid base64: {err}")))
}

pub mod uuid_str {
    use super::*;

    pub fn serialize<S: Serializer>(bytes: &UuidBytes, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&format_uuid_upper(bytes))
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<UuidBytes, D::Error> {
        decode_uuid(&String::deserialize(d)?)
    }
}

pub mod opt_uuid_str {
    use super::*;

    pub fn serialize<S: Serializer>(val: &Option<UuidBytes>, s: S) -> Result<S::Ok, S::Error> {
        match val {
            Some(bytes) => s.serialize_str(&format_uuid_upper(bytes)),
            None => s.serialize_none(),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<UuidBytes>, D::Error> {
        Option::<String>::deserialize(d)?
            .as_deref()
            .map(decode_uuid)
            .transpose()
    }
}

pub mod mac_str {
    use super::*;

    pub fn serialize<S: Serializer>(bytes: &BleMacBytes, s: S) -> Result<S::Ok, S::Error> {
        let formatted = format!(
            "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
            bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5]
        );
        s.serialize_str(&formatted)
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<BleMacBytes, D::Error> {
        let raw = String::deserialize(d)?;
        let mut out = [0u8; 6];
        let mut parts = raw.split(':');
        for slot in &mut out {
            let Some(part) = parts.next() else {
                return Err(de::Error::custom("invalid BLE MAC address"));
            };
            if part.len() != 2 {
                return Err(de::Error::custom("invalid BLE MAC address"));
            }
            *slot = u8::from_str_radix(part, 16)
                .map_err(|_| de::Error::custom("invalid BLE MAC address"))?;
        }
        if parts.next().is_some() {
            return Err(de::Error::custom("invalid BLE MAC address"));
        }
        Ok(out)
    }
}

pub mod base64_bytes {
    use super::*;

    pub fn serialize<S: Serializer>(bytes: &[u8], s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&BASE64_STANDARD.encode(bytes))
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<u8>, D::Error> {
        decode_base64(&String::deserialize(d)?)
    }
}

pub mod opt_base64_bytes {
    use super::*;

    pub fn serialize<S: Serializer>(val: &Option<Vec<u8>>, s: S) -> Result<S::Ok, S::Error> {
        match val {
            Some(bytes) => s.serialize_str(&BASE64_STANDARD.encode(bytes)),
            None => s.serialize_none(),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<Vec<u8>>, D::Error> {
        Option::<String>::deserialize(d)?
            .as_deref()
            .map(decode_base64)
            .transpose()
    }
}

pub mod opt_base64_bytes_4 {
    use super::*;

    pub fn serialize<S: Serializer>(
        val: &Option<RoomAuthorPrefixBytes>,
        s: S,
    ) -> Result<S::Ok, S::Error> {
        match val {
            Some(bytes) => s.serialize_str(&BASE64_STANDARD.encode(bytes)),
            None => s.serialize_none(),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(
        d: D,
    ) -> Result<Option<RoomAuthorPrefixBytes>, D::Error> {
        Option::<String>::deserialize(d)?
            .as_deref()
            .map(|raw| {
                let bytes = decode_base64(raw)?;
                bytes
                    .try_into()
                    .map_err(|_| de::Error::custom("RoomAuthorPrefixBytes must be 4 bytes"))
            })
            .transpose()
    }
}

pub mod base64_bytes_32 {
    use super::*;

    pub fn serialize<S: Serializer>(bytes: &[u8; 32], s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&BASE64_STANDARD.encode(bytes))
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<[u8; 32], D::Error> {
        let bytes = decode_base64(&String::deserialize(d)?)?;
        bytes
            .try_into()
            .map_err(|_| de::Error::custom("expected 32 base64 bytes"))
    }
}

pub mod opt_base64_bytes_32 {
    use super::*;

    pub fn serialize<S: Serializer>(val: &Option<[u8; 32]>, s: S) -> Result<S::Ok, S::Error> {
        match val {
            Some(bytes) => s.serialize_str(&BASE64_STANDARD.encode(bytes)),
            None => s.serialize_none(),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<[u8; 32]>, D::Error> {
        Option::<String>::deserialize(d)?
            .as_deref()
            .map(|raw| {
                let bytes = decode_base64(raw)?;
                bytes
                    .try_into()
                    .map_err(|_| de::Error::custom("expected 32 base64 bytes"))
            })
            .transpose()
    }
}

pub mod finite_f64_vec {
    use super::*;
    use serde::ser::SerializeSeq;

    struct FiniteF64(f64);

    impl<'de> Deserialize<'de> for FiniteF64 {
        fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
            deserialize_finite_number(d).map(Self)
        }
    }

    pub fn serialize<S: Serializer>(vals: &[f64], s: S) -> Result<S::Ok, S::Error> {
        let mut seq = s.serialize_seq(Some(vals.len()))?;
        for &v in vals {
            if !v.is_finite() {
                return Err(S::Error::custom("cannot serialize non-finite float"));
            }
            if v == 0.0 {
                seq.serialize_element(&0i64)?;
            } else if v.fract() == 0.0 && v >= (i64::MIN as f64) && v <= (i64::MAX as f64) {
                seq.serialize_element(&(v as i64))?;
            } else {
                seq.serialize_element(&v)?;
            }
        }
        seq.end()
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<f64>, D::Error> {
        let raw = Vec::<FiniteF64>::deserialize(d)?;
        Ok(raw.into_iter().map(|v| v.0).collect())
    }
}

struct FiniteNumberVisitor;

impl Visitor<'_> for FiniteNumberVisitor {
    type Value = f64;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a finite JSON number")
    }

    fn visit_i64<E: de::Error>(self, v: i64) -> Result<f64, E> {
        Ok(v as f64)
    }

    fn visit_u64<E: de::Error>(self, v: u64) -> Result<f64, E> {
        Ok(v as f64)
    }

    fn visit_f64<E: de::Error>(self, v: f64) -> Result<f64, E> {
        v.is_finite()
            .then_some(v)
            .ok_or_else(|| E::custom("non-finite JSON number"))
    }
}

pub fn serialize_finite_number<S: Serializer>(val: f64, s: S) -> Result<S::Ok, S::Error> {
    if !val.is_finite() {
        return Err(S::Error::custom("cannot serialize non-finite float"));
    }
    if val == 0.0 {
        return s.serialize_i64(0);
    }
    if val.fract() == 0.0 && val >= (i64::MIN as f64) && val <= (i64::MAX as f64) {
        return s.serialize_i64(val as i64);
    }
    s.serialize_f64(val)
}

pub fn deserialize_finite_number<'de, D: Deserializer<'de>>(d: D) -> Result<f64, D::Error> {
    d.deserialize_any(FiniteNumberVisitor)
}

pub mod finite_ts {
    use super::*;

    pub fn serialize<S: Serializer>(val: &f64, s: S) -> Result<S::Ok, S::Error> {
        serialize_finite_number(*val, s)
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<f64, D::Error> {
        deserialize_finite_number(d)
    }
}

pub mod opt_finite_ts {
    use super::*;

    struct FiniteF64(f64);

    impl<'de> Deserialize<'de> for FiniteF64 {
        fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
            deserialize_finite_number(d).map(Self)
        }
    }

    pub fn serialize<S: Serializer>(val: &Option<f64>, s: S) -> Result<S::Ok, S::Error> {
        match val {
            Some(v) => serialize_finite_number(*v, s),
            None => s.serialize_none(),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<f64>, D::Error> {
        Ok(Option::<FiniteF64>::deserialize(d)?.map(|v| v.0))
    }
}

pub fn secs_f64_to_ms_clamped(val: f64) -> i64 {
    if !val.is_finite() {
        return 0;
    }
    let scaled = (val * 1000.0).round();
    if scaled <= i64::MIN as f64 {
        i64::MIN
    } else if scaled >= i64::MAX as f64 {
        i64::MAX
    } else {
        scaled as i64
    }
}

pub mod ms_as_finite_sec {
    use super::*;

    pub fn serialize<S: Serializer>(ms: &i64, s: S) -> Result<S::Ok, S::Error> {
        serialize_finite_number((*ms as f64) / 1000.0, s)
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<i64, D::Error> {
        let secs = deserialize_finite_number(d)?;
        Ok(secs_f64_to_ms_clamped(secs))
    }
}

pub mod opt_ms_as_finite_sec {
    use super::*;

    pub fn serialize<S: Serializer>(val: &Option<i64>, s: S) -> Result<S::Ok, S::Error> {
        match val {
            Some(ms) => serialize_finite_number((*ms as f64) / 1000.0, s),
            None => s.serialize_none(),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<i64>, D::Error> {
        Ok(opt_finite_ts::deserialize(d)?.map(secs_f64_to_ms_clamped))
    }
}

pub const fn node_status_snapshot_key_ms(timestamp_ms: i64) -> i64 {
    timestamp_ms
}
