use crate::codec::uuid_v4::UuidBytes;
use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use mc1_codecs::{format_uuid_upper, parse_uuid};
use serde::{
    Deserialize, Deserializer, Serialize, Serializer,
    de::{self, SeqAccess, Visitor},
};
use std::fmt;

struct Base64OrSeqVisitor;

impl<'de> Visitor<'de> for Base64OrSeqVisitor {
    type Value = Vec<u8>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a base64 string or byte sequence")
    }

    fn visit_str<E: de::Error>(self, v: &str) -> Result<Vec<u8>, E> {
        BASE64_STANDARD
            .decode(v)
            .map_err(|err| E::custom(format!("invalid base64: {err}")))
    }

    fn visit_bytes<E: de::Error>(self, v: &[u8]) -> Result<Vec<u8>, E> {
        Ok(v.to_vec())
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Vec<u8>, A::Error> {
        let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(4096));
        while let Some(byte) = seq.next_element::<u8>()? {
            out.push(byte);
        }
        Ok(out)
    }
}

struct UuidStrOrBytesVisitor;

impl<'de> Visitor<'de> for UuidStrOrBytesVisitor {
    type Value = UuidBytes;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a UUID string or 16-byte sequence")
    }

    fn visit_str<E: de::Error>(self, v: &str) -> Result<UuidBytes, E> {
        let s = v.trim();
        if let Some(uuid) = parse_uuid(s) {
            return Ok(uuid);
        }
        if s.len() == 32
            && let Ok(bytes) = meshcore::decode_hex(s)
            && let Ok(uuid) = bytes.try_into()
        {
            return Ok(uuid);
        }
        Err(E::custom("invalid UUID string"))
    }

    fn visit_bytes<E: de::Error>(self, v: &[u8]) -> Result<UuidBytes, E> {
        v.try_into().map_err(|_| E::invalid_length(v.len(), &self))
    }

    fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<UuidBytes, A::Error> {
        let mut out = [0u8; 16];
        for (idx, slot) in out.iter_mut().enumerate() {
            *slot = seq
                .next_element::<u8>()?
                .ok_or_else(|| de::Error::invalid_length(idx, &self))?;
        }
        if seq.next_element::<de::IgnoredAny>()?.is_some() {
            return Err(de::Error::invalid_length(17, &self));
        }
        Ok(out)
    }
}

#[derive(Deserialize)]
#[serde(transparent)]
struct B64(#[serde(with = "base64_or_seq")] Vec<u8>);

#[derive(Deserialize)]
#[serde(transparent)]
struct UuidVal(#[serde(with = "uuid_str_or_bytes")] UuidBytes);

pub mod base64_or_seq {
    use super::*;
    pub fn serialize<S: Serializer>(bytes: &[u8], s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&BASE64_STANDARD.encode(bytes))
    }
    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<u8>, D::Error> {
        d.deserialize_any(Base64OrSeqVisitor)
    }
}

pub mod opt_base64_or_seq {
    use super::*;
    pub fn serialize<S: Serializer>(val: &Option<Vec<u8>>, s: S) -> Result<S::Ok, S::Error> {
        val.as_deref()
            .map(|b| BASE64_STANDARD.encode(b))
            .serialize(s)
    }
    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<Vec<u8>>, D::Error> {
        Ok(Option::<B64>::deserialize(d)?.map(|v| v.0))
    }
}

pub mod opt_vec_base64_or_seq {
    use super::*;
    pub fn serialize<S: Serializer>(val: &Option<Vec<Vec<u8>>>, s: S) -> Result<S::Ok, S::Error> {
        match val {
            Some(list) => s.collect_seq(list.iter().map(|b| BASE64_STANDARD.encode(b))),
            None => s.serialize_none(),
        }
    }
    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<Vec<Vec<u8>>>, D::Error> {
        Ok(Option::<Vec<B64>>::deserialize(d)?.map(|l| l.into_iter().map(|v| v.0).collect()))
    }
}

pub mod uuid_str_or_bytes {
    use super::*;
    pub fn serialize<S: Serializer>(bytes: &UuidBytes, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&format_uuid_upper(bytes))
    }
    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<UuidBytes, D::Error> {
        d.deserialize_any(UuidStrOrBytesVisitor)
    }
}

pub mod opt_uuid_str_or_bytes {
    use super::*;
    pub fn serialize<S: Serializer>(val: &Option<UuidBytes>, s: S) -> Result<S::Ok, S::Error> {
        val.as_ref().map(format_uuid_upper).serialize(s)
    }
    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<UuidBytes>, D::Error> {
        Ok(Option::<UuidVal>::deserialize(d)?.map(|v| v.0))
    }
}
