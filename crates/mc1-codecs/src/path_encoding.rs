//! Unified path length encoding/decoding, hop chunking, path editing, and trace hash mode helpers.

use meshcore::{decode_hex, encode_hex_lower, encode_hex_upper};
use thiserror::Error;

pub use meshcore::{RoutingHashWidth, TraceHashWidth};

pub const MAX_PATH_HASH_MODE: u8 = meshcore::MAX_PATH_HASH_MODE;
pub const MAX_HOP_COUNT: u8 = meshcore::MAX_HOP_COUNT;
pub const MAX_PATH_BYTES: usize = meshcore::MAX_PATH_BYTES;
pub const RESERVED_HASH_MODE: u8 = 3;
pub const MIN_HASH_SIZE: u8 = 1;
pub const MAX_HASH_SIZE: u8 = 3;
pub const MIN_TRACE_HASH_MODE: u8 = 0;
pub const MAX_TRACE_HASH_MODE: u8 = 3;
pub const VALID_TRACE_HASH_SIZES: [u8; 4] = [1, 2, 4, 8];

const HASH_MODE_SHIFT: u8 = 6;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct PathLenDecoded {
    pub hash_size: u8,
    pub hop_count: u8,
    pub byte_length: u8,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct PathHopChunk {
    pub raw: Vec<u8>,
    pub hex: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EditablePathHop {
    pub hash_bytes: Vec<u8>,
    pub public_key: Option<Vec<u8>>,
    pub resolved_name: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum PathSaveRejection {
    HopResizeRequired,
    TooManyHops { max_hop_count: u32 },
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EncodedEditablePath {
    pub path: Vec<u8>,
    pub path_len: u8,
}

#[derive(Debug, Clone, PartialEq, Eq, Error)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Error))]
pub enum PathEncodingError {
    #[error("hash_size must be 1, 2, or 3 (got {hash_size})")]
    InvalidHashSize { hash_size: u8 },
    #[error("hop_count {hop_count} exceeds max {max_hops} for {hash_size}-byte hashes")]
    TooManyHops {
        hash_size: u8,
        hop_count: u32,
        max_hops: u8,
    },
    #[error("invalid hex hop token: {token}")]
    InvalidHexHop { token: String },
}

/// Returns the maximum hop count that fits within `MAX_PATH_BYTES` (64) and `MAX_HOP_COUNT` (63)
/// for a routing hash size of 1, 2, or 3 bytes (`63`, `32`, `21`).
pub const fn max_hops_for_hash_size(hash_size: u8) -> Option<u8> {
    match hash_size {
        1 => Some(MAX_HOP_COUNT),
        2 => Some((MAX_PATH_BYTES / 2) as u8),
        3 => Some((MAX_PATH_BYTES / 3) as u8),
        _ => None,
    }
}

/// Decodes a wire `path_len` byte into `(hash_size, hop_count, byte_length)`.
/// Returns `None` for reserved mode 3 or lengths exceeding `MAX_PATH_BYTES` (64).
pub fn decode_path_len(encoded: u8) -> Option<PathLenDecoded> {
    let decoded = meshcore::decode_path_len(encoded)?;
    Some(PathLenDecoded {
        hash_size: decoded.hash_size,
        hop_count: decoded.hop_count,
        byte_length: decoded.byte_length as u8,
    })
}

/// Encodes `(hash_size, hop_count)` into a wire `path_len` byte, deterministically clamping
/// `hop_count` to `max_hops_for_hash_size(hash_size)` (e.g. `(3, 30)` clamps to `21` -> `0x95`).
/// Returns `None` if `hash_size` is not 1, 2, or 3.
pub const fn encode_path_len(hash_size: u8, hop_count: u32) -> Option<u8> {
    let Some(max_hops) = max_hops_for_hash_size(hash_size) else {
        return None;
    };
    let clamped_hops = if hop_count > max_hops as u32 {
        max_hops
    } else {
        hop_count as u8
    };
    let mode = hash_size - MIN_HASH_SIZE;
    Some((mode << HASH_MODE_SHIFT) | clamped_hops)
}

/// Strictly validates `(hash_size, hop_count)` without clamping.
pub fn validate_path_len(
    hash_size: u8,
    hop_count: u32,
) -> Result<PathLenDecoded, PathEncodingError> {
    let max_hops = max_hops_for_hash_size(hash_size)
        .ok_or(PathEncodingError::InvalidHashSize { hash_size })?;
    if hop_count > u32::from(max_hops) {
        return Err(PathEncodingError::TooManyHops {
            hash_size,
            hop_count,
            max_hops,
        });
    }
    let hops = hop_count as u8;
    Ok(PathLenDecoded {
        hash_size,
        hop_count: hops,
        byte_length: hash_size * hops,
    })
}

/// Strictly validates and encodes `(hash_size, hop_count)` without clamping.
pub fn try_encode_path_len(hash_size: u8, hop_count: u32) -> Result<u8, PathEncodingError> {
    let decoded = validate_path_len(hash_size, hop_count)?;
    let mode = decoded.hash_size - MIN_HASH_SIZE;
    Ok((mode << HASH_MODE_SHIFT) | decoded.hop_count)
}

/// Extracts the path hash mode bits (`0..=2`), or `RESERVED_HASH_MODE` (`3`).
pub const fn path_hash_mode(encoded: u8) -> u8 {
    let mode = encoded >> HASH_MODE_SHIFT;
    if mode > MAX_PATH_HASH_MODE {
        RESERVED_HASH_MODE
    } else {
        mode
    }
}

/// Splits raw path bytes into `hash_size`-byte chunks (retaining any trailing partial chunk).
/// Returns an empty list if `hash_size == 0`.
pub fn path_hop_chunks(bytes: &[u8], hash_size: u8) -> Vec<Vec<u8>> {
    if hash_size == 0 {
        return Vec::new();
    }
    bytes
        .chunks(usize::from(hash_size))
        .map(|chunk| chunk.to_vec())
        .collect()
}

/// Splits raw path bytes into `PathHopChunk` entries with uppercase hex labels.
pub fn path_hops(bytes: &[u8], hash_size: u8) -> Vec<PathHopChunk> {
    path_hop_chunks(bytes, hash_size)
        .into_iter()
        .map(|raw| {
            let hex = encode_hex_upper(&raw);
            PathHopChunk { raw, hex }
        })
        .collect()
}

// ---------------------------------------------------------------------------
// PathEditLogic
// ---------------------------------------------------------------------------

fn prefix_bytes(bytes: &[u8], len: usize) -> Vec<u8> {
    bytes[..bytes.len().min(len)].to_vec()
}

/// Normalizes a single editable hop to `target_hash_size` (1, 2, or 3).
///
/// - If `public_key` is present, derives `hash_bytes` from its `target_hash_size`-byte prefix.
/// - Otherwise if `hash_bytes` is wider than `target_hash_size`, truncates it to `target_hash_size`.
/// - Otherwise (narrower unresolved hop) preserves `hash_bytes` unchanged so `validate_editable_path_save`
///   can flag `HopResizeRequired`.
pub fn normalize_editable_hop(
    hop: &EditablePathHop,
    target_hash_size: u8,
) -> Result<EditablePathHop, PathEncodingError> {
    let _ = max_hops_for_hash_size(target_hash_size).ok_or(PathEncodingError::InvalidHashSize {
        hash_size: target_hash_size,
    })?;
    let target_len = usize::from(target_hash_size);
    if let Some(pk) = &hop.public_key {
        Ok(EditablePathHop {
            hash_bytes: prefix_bytes(pk, target_len),
            public_key: Some(pk.clone()),
            resolved_name: hop.resolved_name.clone(),
        })
    } else if hop.hash_bytes.len() > target_len {
        Ok(EditablePathHop {
            hash_bytes: prefix_bytes(&hop.hash_bytes, target_len),
            public_key: None,
            resolved_name: hop.resolved_name.clone(),
        })
    } else {
        Ok(hop.clone())
    }
}

pub fn normalize_editable_hops(
    hops: &[EditablePathHop],
    target_hash_size: u8,
) -> Result<Vec<EditablePathHop>, PathEncodingError> {
    let _ = max_hops_for_hash_size(target_hash_size).ok_or(PathEncodingError::InvalidHashSize {
        hash_size: target_hash_size,
    })?;
    hops.iter()
        .map(|hop| normalize_editable_hop(hop, target_hash_size))
        .collect()
}

pub fn validate_editable_path_save(
    hops: &[EditablePathHop],
    target_hash_size: u8,
    max_hop_count: u32,
) -> Result<Option<PathSaveRejection>, PathEncodingError> {
    let _ = max_hops_for_hash_size(target_hash_size).ok_or(PathEncodingError::InvalidHashSize {
        hash_size: target_hash_size,
    })?;
    let target_len = usize::from(target_hash_size);
    let hop_needs_resize = hops
        .iter()
        .any(|hop| hop.public_key.is_none() && hop.hash_bytes.len() < target_len);
    if hop_needs_resize {
        return Ok(Some(PathSaveRejection::HopResizeRequired));
    }
    if hops.len() > max_hop_count as usize {
        return Ok(Some(PathSaveRejection::TooManyHops { max_hop_count }));
    }
    Ok(None)
}

pub fn encode_editable_path(
    hops: &[EditablePathHop],
    target_hash_size: u8,
) -> Result<EncodedEditablePath, PathEncodingError> {
    let path_len = try_encode_path_len(target_hash_size, hops.len() as u32)?;
    let target_len = usize::from(target_hash_size);
    let mut path = Vec::with_capacity(hops.len().saturating_mul(target_len));
    for hop in hops {
        let source = hop.public_key.as_deref().unwrap_or(&hop.hash_bytes);
        path.extend_from_slice(&source[..source.len().min(target_len)]);
    }
    Ok(EncodedEditablePath { path, path_len })
}

/// Parses comma-, whitespace-, or arrow-separated hex hop tokens into `EditablePathHop` entries.
/// Each token must decode to exactly `target_hash_size` bytes.
pub fn parse_editable_hex_hops(
    input: &str,
    target_hash_size: u8,
) -> Result<Vec<EditablePathHop>, PathEncodingError> {
    let _ = max_hops_for_hash_size(target_hash_size).ok_or(PathEncodingError::InvalidHashSize {
        hash_size: target_hash_size,
    })?;
    let expected_bytes = usize::from(target_hash_size);
    let mut hops = Vec::new();
    for raw in split_hex_hop_tokens(input) {
        let bytes = decode_hex(raw).map_err(|_| PathEncodingError::InvalidHexHop {
            token: raw.to_owned(),
        })?;
        if bytes.len() != expected_bytes {
            return Err(PathEncodingError::InvalidHexHop {
                token: raw.to_owned(),
            });
        }
        hops.push(EditablePathHop {
            hash_bytes: bytes,
            public_key: None,
            resolved_name: None,
        });
    }
    Ok(hops)
}

pub fn insert_editable_hop(
    hops: &[EditablePathHop],
    index: u32,
    hop: EditablePathHop,
) -> Option<Vec<EditablePathHop>> {
    let idx = index as usize;
    if idx > hops.len() {
        return None;
    }
    let mut out = hops.to_vec();
    out.insert(idx, hop);
    Some(out)
}

pub fn remove_editable_hop(hops: &[EditablePathHop], index: u32) -> Option<Vec<EditablePathHop>> {
    let idx = index as usize;
    if idx >= hops.len() {
        return None;
    }
    let mut out = Vec::with_capacity(hops.len().saturating_sub(1));
    out.extend_from_slice(&hops[..idx]);
    out.extend_from_slice(&hops[idx + 1..]);
    Some(out)
}

pub fn move_editable_hop(
    hops: &[EditablePathHop],
    from: u32,
    to: u32,
) -> Option<Vec<EditablePathHop>> {
    let from_idx = from as usize;
    let to_idx = to as usize;
    let item = hops.get(from_idx)?.clone();
    if to_idx > hops.len() {
        return None;
    }
    let mut out = Vec::with_capacity(hops.len());
    out.extend_from_slice(&hops[..from_idx]);
    out.extend_from_slice(&hops[from_idx + 1..]);
    let dst = if to_idx > from_idx {
        to_idx - 1
    } else {
        to_idx
    };
    out.insert(dst, item);
    Some(out)
}

pub fn reverse_editable_hops(hops: &[EditablePathHop]) -> Vec<EditablePathHop> {
    let mut out = hops.to_vec();
    out.reverse();
    out
}

fn split_hex_hop_tokens(input: &str) -> Vec<&str> {
    input
        .split(|ch: char| ch == ',' || ch == '→' || ch.is_whitespace())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect()
}

// ---------------------------------------------------------------------------
// TraceHashModes
// ---------------------------------------------------------------------------

/// Maps a routing hash width to its matching trace hash width.
/// Routing 3-byte has no trace equivalent (trace widths are powers of 2: 1/2/4/8B).
pub const fn routing_hash_width_matching_trace(width: RoutingHashWidth) -> Option<TraceHashWidth> {
    match width {
        RoutingHashWidth::OneByte => Some(TraceHashWidth::OneByte),
        RoutingHashWidth::TwoByte => Some(TraceHashWidth::TwoByte),
        RoutingHashWidth::ThreeByte => None,
    }
}

/// Resolves the active trace hash width from an explicit override or the connected device's routing width.
pub const fn effective_trace_hash_width(
    override_width: Option<TraceHashWidth>,
    device_routing_width: Option<RoutingHashWidth>,
) -> TraceHashWidth {
    if let Some(width) = override_width {
        return width;
    }
    match device_routing_width {
        Some(routing) => match routing_hash_width_matching_trace(routing) {
            Some(trace) => trace,
            None => TraceHashWidth::OneByte,
        },
        None => TraceHashWidth::OneByte,
    }
}

/// Power-of-2 trace hop byte width (`1 << mode`) for modes `0..=3`.
pub const fn trace_hash_size(mode: u8) -> Option<u8> {
    match mode {
        0 => Some(1),
        1 => Some(2),
        2 => Some(4),
        3 => Some(8),
        _ => None,
    }
}

/// Inverse of `trace_hash_size`: maps `1/2/4/8` to trace mode `0/1/2/3`.
pub const fn trace_hash_mode_for_size(size: u8) -> Option<u8> {
    match size {
        1 => Some(0),
        2 => Some(1),
        4 => Some(2),
        8 => Some(3),
        _ => None,
    }
}

/// Linear routing hop byte width (`mode + 1`) for routing modes `0..=2`.
pub const fn routing_hash_size(mode: u8) -> Option<u8> {
    match mode {
        0 => Some(1),
        1 => Some(2),
        2 => Some(3),
        _ => None,
    }
}

/// Maximum number of trace hops that fit in `MAX_PATH_BYTES` (64) for a given `TraceHashWidth`.
pub const fn max_hops_for_trace_hash_width(width: TraceHashWidth) -> u8 {
    (MAX_PATH_BYTES as u8) / width.byte_len()
}

/// Resolves the active trace mode (`0..=3`) from an explicit override or device `path_hash_mode`.
pub const fn effective_trace_mode(
    override_mode: Option<u8>,
    device_path_hash_mode: Option<u8>,
) -> u8 {
    if let Some(m) = override_mode {
        return if m > MAX_TRACE_HASH_MODE {
            MAX_TRACE_HASH_MODE
        } else {
            m
        };
    }
    let routing = match device_path_hash_mode {
        Some(m) => RoutingHashWidth::from_wire_mode(m),
        None => None,
    };
    effective_trace_hash_width(None, routing).wire_flags()
}

/// Infers a uniform `TraceHashWidth` from comma-separated hex hop tokens (e.g. `"31A7, 4F09"` -> `TwoByte`).
pub fn inferred_trace_hash_width(input: &str) -> Option<TraceHashWidth> {
    let uniform_bytes = inferred_uniform_hex_width(input)?;
    TraceHashWidth::from_byte_len(uniform_bytes)
}

/// Infers a uniform trace hash mode (`0..=3`) from comma-separated hex hop tokens.
pub fn inferred_trace_hash_mode(input: &str) -> Option<u8> {
    inferred_trace_hash_width(input).map(TraceHashWidth::wire_flags)
}

/// Parses comma-separated hex trace hop tokens matching `hash_width` into concatenated raw path bytes.
/// Returns `None` if any token is invalid hex, has the wrong byte width, or exceeds `MAX_PATH_BYTES`.
pub fn parse_trace_hex_path(input: &str, hash_width: TraceHashWidth) -> Option<Vec<u8>> {
    let expected_bytes = usize::from(hash_width.byte_len());
    let mut out = Vec::new();
    for raw in input.split(',').map(str::trim).filter(|s| !s.is_empty()) {
        let decoded = decode_hex(raw).ok()?;
        if decoded.len() != expected_bytes {
            return None;
        }
        if out.len().saturating_add(decoded.len()) > MAX_PATH_BYTES {
            return None;
        }
        out.extend_from_slice(&decoded);
    }
    Some(out)
}

/// Encodes raw trace path bytes as comma-separated hex hop tokens of width `hash_width`.
pub fn format_trace_hex_path(path: &[u8], hash_width: TraceHashWidth, uppercase: bool) -> String {
    let width = usize::from(hash_width.byte_len());
    path.chunks(width)
        .map(|chunk| {
            if uppercase {
                encode_hex_upper(chunk)
            } else {
                encode_hex_lower(chunk)
            }
        })
        .collect::<Vec<_>>()
        .join(",")
}

fn inferred_uniform_hex_width(input: &str) -> Option<u8> {
    let mut uniform: Option<usize> = None;
    for token in input.split(',').map(str::trim).filter(|s| !s.is_empty()) {
        if !token.len().is_multiple_of(2) || !token.bytes().all(|b| b.is_ascii_hexdigit()) {
            return None;
        }
        let byte_width = token.len() / 2;
        match uniform {
            None => uniform = Some(byte_width),
            Some(prev) if prev != byte_width => return None,
            Some(_) => {}
        }
    }
    u8::try_from(uniform?).ok()
}
