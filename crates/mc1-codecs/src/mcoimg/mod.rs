use thiserror::Error;

use crate::media::{
    CHANNEL_SENDER_PREFIX_SEPARATOR_UTF8_BYTES, channel_app_data_envelope_framed_len,
    decode_base91, encode_base91, encode_channel_app_data_envelope, is_base91_text,
};

pub mod bits;
pub mod draft;
pub mod palette;
pub mod text;
mod text_models;
pub mod v3_decode;
pub mod v3_encode;
pub mod v4;

pub const MCO_IMAGE_APP_DATA_TYPE: u16 = 0x0120;
pub const V3_SUBTYPE: u8 = 0x13;
pub const V4_SUBTYPE: u8 = 0x14;

const V3_VERSION: u8 = 3;
const V4_VERSION: u8 = 4;
const SUBTYPE: u8 = 1;
const SUBTYPE_SHIFT: u8 = 4;
const VERSION_MASK: u8 = 0x0F;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Error)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Error))]
pub enum McoImageError {
    #[error("unsupported MCOimg format")]
    Unsupported,
    #[error("damaged MCOimg payload")]
    Damaged,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct McoImagePalettes {
    pub fixed_rgb24: Vec<Vec<u8>>,
    pub global_512_rgb24: Vec<u8>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum McoRasterTransport {
    Direct,
    ChannelText,
    ChannelData,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EncodedMcoRaster {
    pub text: String,
    pub wire_byte_count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct McoImageRaster {
    pub width: u16,
    pub height: u16,
    pub profile: u8,
    pub pixels_le: Vec<u8>,
    pub transparent_color: Option<u16>,
}

impl McoImageRaster {
    pub fn from_pixels(
        width: u16,
        height: u16,
        profile: u8,
        pixels: &[u16],
        transparent_color: Option<u16>,
    ) -> Self {
        let mut pixels_le = Vec::with_capacity(pixels.len() * 2);
        for &p in pixels {
            pixels_le.extend_from_slice(&p.to_le_bytes());
        }
        Self {
            width,
            height,
            profile,
            pixels_le,
            transparent_color,
        }
    }

    pub fn unpack_pixels(&self) -> Result<Vec<u16>, McoImageError> {
        let (chunks, remainder) = self.pixels_le.as_chunks::<2>();
        if !remainder.is_empty() {
            return Err(McoImageError::Damaged);
        }
        let mut out = Vec::with_capacity(chunks.len());
        for &chunk in chunks {
            out.push(u16::from_le_bytes(chunk));
        }
        Ok(out)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct McoImageV4Point {
    pub x: i16,
    pub y: i16,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct McoImageV4Style {
    pub fill_color: Option<u16>,
    pub stroke_color: Option<u16>,
    pub stroke_width: u16,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum McoDrawOp {
    Dot {
        point: McoImageV4Point,
        style: McoImageV4Style,
    },
    Line {
        start: McoImageV4Point,
        end: McoImageV4Point,
        style: McoImageV4Style,
    },
    Rectangle {
        first: McoImageV4Point,
        second: McoImageV4Point,
        third: McoImageV4Point,
        style: McoImageV4Style,
    },
    Ellipse {
        first: McoImageV4Point,
        second: McoImageV4Point,
        third: McoImageV4Point,
        style: McoImageV4Style,
    },
    Path {
        points_i16_le: Vec<u8>,
        closed: bool,
        style: McoImageV4Style,
    },
    Wave {
        start: McoImageV4Point,
        end: McoImageV4Point,
        depth: i16,
        closed: bool,
        style: McoImageV4Style,
    },
    Text {
        origin: McoImageV4Point,
        width: Option<u16>,
        alignment: u8,
        font_size: u16,
        text: String,
        style: McoImageV4Style,
    },
    Raster {
        origin: McoImageV4Point,
        image: McoImageRaster,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct McoImageV4Document {
    pub width: u16,
    pub height: u16,
    pub profile: u8,
    pub background_color: Option<u16>,
    pub ops: Vec<McoDrawOp>,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum McoImageContent {
    Raster { image: McoImageRaster },
    Document { document: McoImageV4Document },
    Unsupported,
    Damaged,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum McoImageChannelDraft {
    Datagram {
        content: McoImageContent,
        byte_count: u32,
        max_bytes: u32,
    },
    GroupText {
        content: McoImageContent,
        byte_count: u32,
        max_bytes: u32,
    },
    Oversized {
        byte_count: u32,
        max_bytes: u32,
    },
    RequiresChannelDataFirmware {
        content: Option<McoImageContent>,
    },
    Damaged,
    Unsupported,
}

impl McoImageChannelDraft {
    pub fn preview_content(&self) -> Option<&McoImageContent> {
        match self {
            Self::Datagram { content, .. } | Self::GroupText { content, .. } => Some(content),
            Self::RequiresChannelDataFirmware { content } => content.as_ref(),
            Self::Oversized { .. } | Self::Damaged | Self::Unsupported => None,
        }
    }

    pub const fn is_sendable(&self) -> bool {
        match self {
            Self::Datagram {
                byte_count,
                max_bytes,
                ..
            }
            | Self::GroupText {
                byte_count,
                max_bytes,
                ..
            } => *byte_count <= *max_bytes,
            Self::Oversized { .. }
            | Self::RequiresChannelDataFirmware { .. }
            | Self::Damaged
            | Self::Unsupported => false,
        }
    }

    pub const fn is_over_limit(&self) -> bool {
        match self {
            Self::Datagram {
                byte_count,
                max_bytes,
                ..
            }
            | Self::GroupText {
                byte_count,
                max_bytes,
                ..
            } => *byte_count > *max_bytes,
            Self::Oversized { .. } => true,
            Self::RequiresChannelDataFirmware { .. } | Self::Damaged | Self::Unsupported => false,
        }
    }
}

pub use draft::evaluate_channel_draft;
pub use palette::palettes;
pub use v3_decode::{
    decode_body as decode_v3_body, decode_body_without_nonce as decode_v3_body_without_nonce,
};
pub use v3_encode::encode as encode_v3;
pub use v4::{decode_body as decode_v4_body, wrap_v3_body};

pub fn encode_raster(
    image: &McoImageRaster,
    transport: McoRasterTransport,
    sender_name_byte_count: u32,
    nonce: u8,
) -> Result<EncodedMcoRaster, McoImageError> {
    let body = v3_encode::encode(image, nonce)?;
    match transport {
        McoRasterTransport::Direct => {
            let mut payload = Vec::with_capacity(1 + body.len());
            payload.push(V3_SUBTYPE);
            payload.extend_from_slice(&body);
            let text = text_from_app_payload(&payload)?;
            let wire_byte_count = u32::try_from(text.len()).unwrap_or(u32::MAX);
            Ok(EncodedMcoRaster {
                text,
                wire_byte_count,
            })
        }
        McoRasterTransport::ChannelText => {
            let mut payload = Vec::with_capacity(1 + body.len());
            payload.push(V3_SUBTYPE);
            payload.extend_from_slice(&body);
            let text = text_from_app_payload(&payload)?;
            let total = (sender_name_byte_count as usize)
                .saturating_add(CHANNEL_SENDER_PREFIX_SEPARATOR_UTF8_BYTES)
                .saturating_add(text.len());
            let wire_byte_count = u32::try_from(total).unwrap_or(u32::MAX);
            Ok(EncodedMcoRaster {
                text,
                wire_byte_count,
            })
        }
        McoRasterTransport::ChannelData => {
            let wrapped = v4::wrap_v3_body_decoded(&body, image);
            let text = format!("im4:{}", encode_base91(&wrapped));
            let wire_bytes = channel_app_data_envelope_framed_len(
                1 + wrapped.len(),
                sender_name_byte_count as usize,
            );
            let wire_byte_count = u32::try_from(wire_bytes).unwrap_or(u32::MAX);
            Ok(EncodedMcoRaster {
                text,
                wire_byte_count,
            })
        }
    }
}

pub fn parse_prefix(text: &str) -> Option<(&str, u8, &str)> {
    let trimmed = text.trim();
    let (digits, body) = trimmed.strip_prefix("im")?.split_once(':')?;
    if digits.is_empty() || digits.len() > 2 || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let version = digits.parse::<u8>().ok()?;
    (version <= VERSION_MASK && is_base91_text(body)).then_some((trimmed, version, body))
}

pub fn is_mco_image_text(text: &str) -> bool {
    parse_prefix(text).is_some()
}

pub fn is_mco_image_channel_data_text(text: &str) -> bool {
    parse_prefix(text).is_some_and(|(_, v, _)| v == V4_VERSION)
}

pub fn mco_image_app_payload_from_text(text: &str) -> Option<Vec<u8>> {
    let (_, version, body) = parse_prefix(text)?;
    let decoded = decode_base91(body).ok().filter(|d| !d.is_empty())?;
    if version == V4_VERSION {
        let mut out = Vec::with_capacity(1 + decoded.len());
        out.push(V4_SUBTYPE);
        out.extend_from_slice(&decoded);
        return Some(out);
    }
    (decoded[0] == ((SUBTYPE << SUBTYPE_SHIFT) | version)).then_some(decoded)
}

pub fn text_from_app_payload(payload: &[u8]) -> Result<String, McoImageError> {
    let &header = payload.first().ok_or(McoImageError::Damaged)?;
    if (header >> SUBTYPE_SHIFT) != SUBTYPE {
        return Err(McoImageError::Damaged);
    }
    let version = header & VERSION_MASK;
    let bytes = if header == V4_SUBTYPE {
        &payload[1..]
    } else {
        payload
    };
    Ok(format!("im{version}:{}", encode_base91(bytes)))
}

pub fn channel_app_payload(text: &str) -> Result<Vec<u8>, McoImageError> {
    let payload = mco_image_app_payload_from_text(text).ok_or(McoImageError::Damaged)?;
    let body = &payload[1..];
    match payload[0] {
        V3_SUBTYPE => {
            let wrapped = wrap_v3_body(body)?;
            let mut out = Vec::with_capacity(1 + wrapped.len());
            out.push(V4_SUBTYPE);
            out.extend_from_slice(&wrapped);
            Ok(out)
        }
        V4_SUBTYPE => {
            let _ = decode_v4_body(body)?;
            Ok(payload)
        }
        _ => Err(McoImageError::Unsupported),
    }
}

pub fn refresh_nonce(text: &str, candidate_nonce: u8) -> Result<String, McoImageError> {
    let mut payload = mco_image_app_payload_from_text(text).ok_or(McoImageError::Damaged)?;
    if payload.len() <= 1 {
        return Err(McoImageError::Damaged);
    }
    let previous = payload[1];
    // A repeated nonce would rebuild the replaced row's data field and merge into it.
    payload[1] = if candidate_nonce == previous {
        candidate_nonce.wrapping_add(1)
    } else {
        candidate_nonce
    };
    text_from_app_payload(&payload)
}

pub fn mco_image_data_field(text: &str, sender_name: &str) -> Option<Vec<u8>> {
    Some(encode_channel_app_data_envelope(
        &mco_image_app_payload_from_text(text)?,
        sender_name,
    ))
}

pub fn encode_channel_data(text: &str, sender_name: &str) -> Result<Vec<u8>, McoImageError> {
    let payload = channel_app_payload(text)?;
    Ok(encode_channel_app_data_envelope(&payload, sender_name))
}

pub fn decode_app_payload(payload: &[u8]) -> McoImageContent {
    let Some(&header) = payload.first() else {
        return McoImageContent::Damaged;
    };
    if (header >> SUBTYPE_SHIFT) != SUBTYPE {
        return McoImageContent::Damaged;
    }
    let version = header & VERSION_MASK;
    let body = &payload[1..];
    match version {
        V3_VERSION => match decode_v3_body(body) {
            Ok(image) => McoImageContent::Raster { image },
            Err(McoImageError::Unsupported) => McoImageContent::Unsupported,
            Err(McoImageError::Damaged) => McoImageContent::Damaged,
        },
        V4_VERSION => match decode_v4_body(body) {
            Ok(document) => McoImageContent::Document { document },
            Err(McoImageError::Unsupported) => McoImageContent::Unsupported,
            Err(McoImageError::Damaged) => McoImageContent::Damaged,
        },
        _ => McoImageContent::Unsupported,
    }
}

pub fn decode_text(text: &str) -> Option<McoImageContent> {
    let (trimmed, version, _) = parse_prefix(text)?;
    if version != V3_VERSION && version != V4_VERSION {
        return Some(McoImageContent::Unsupported);
    }
    match decode_for_channel(version, trimmed) {
        Ok((content, _)) => Some(content),
        Err(McoImageError::Unsupported) => Some(McoImageContent::Unsupported),
        Err(McoImageError::Damaged) => Some(McoImageContent::Damaged),
    }
}

pub(crate) fn decode_for_channel(
    version: u8,
    trimmed: &str,
) -> Result<(McoImageContent, Vec<u8>), McoImageError> {
    if version != V3_VERSION && version != V4_VERSION {
        return Err(McoImageError::Unsupported);
    }
    let payload = mco_image_app_payload_from_text(trimmed).ok_or(McoImageError::Damaged)?;
    let body = &payload[1..];
    let content = match version {
        V3_VERSION => McoImageContent::Raster {
            image: decode_v3_body(body)?,
        },
        V4_VERSION => McoImageContent::Document {
            document: decode_v4_body(body)?,
        },
        _ => return Err(McoImageError::Unsupported),
    };
    Ok((content, payload))
}
