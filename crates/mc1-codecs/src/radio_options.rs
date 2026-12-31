//! Standard LoRa radio parameter options and protocol frame-size helpers.

pub const STANDARD_LORA_BANDWIDTHS_HZ: [u32; 10] = [
    7_800, 10_400, 15_600, 20_800, 31_250, 41_700, 62_500, 125_000, 250_000, 500_000,
];

pub const MIN_SPREADING_FACTOR: u8 = 5;
pub const MAX_SPREADING_FACTOR: u8 = 12;
pub const MIN_CODING_RATE: u8 = 5;
pub const MAX_CODING_RATE: u8 = 8;

pub const RX_LOG_HEARD_REPEAT_FRAME_BUDGET: u32 = 172;
pub const RX_LOG_PUSH_OVERHEAD_BYTES: u32 = 3;
pub const PACKET_HEADER_BYTES: u32 = 2;
pub const TRANSPORT_CODE_BYTES: u32 = 4;
pub const GROUP_CHANNEL_HASH_BYTES: u32 = 1;
pub const GROUP_PLAINTEXT_HEADER_BYTES: u32 = 5;

pub fn standard_lora_bandwidths_hz() -> Vec<u32> {
    STANDARD_LORA_BANDWIDTHS_HZ.to_vec()
}

/// Snaps a device-reported LoRa bandwidth in Hz to the nearest standard LoRa bandwidth.
///
/// Handles firmware float precision drift (e.g., 7800 Hz stored as 7.8 kHz returning 7799 or 7801 Hz).
/// Ties prefer the smaller bandwidth, matching `Array.min(by: <)` in Swift.
pub fn nearest_lora_bandwidth_hz(hz: u32) -> u32 {
    if STANDARD_LORA_BANDWIDTHS_HZ.contains(&hz) {
        return hz;
    }
    STANDARD_LORA_BANDWIDTHS_HZ
        .into_iter()
        .min_by_key(|&candidate| candidate.abs_diff(hz))
        .unwrap_or(250_000)
}

/// Formats a LoRa bandwidth in Hz as a deterministic POSIX kHz string (e.g. `7800 -> "7.8"`, `125000 -> "125"`).
pub fn format_lora_bandwidth_khz(hz: u32) -> String {
    match hz {
        7_800 => "7.8".to_owned(),
        10_400 => "10.4".to_owned(),
        15_600 => "15.6".to_owned(),
        20_800 => "20.8".to_owned(),
        31_250 => "31.25".to_owned(),
        41_700 => "41.7".to_owned(),
        62_500 => "62.5".to_owned(),
        125_000 => "125".to_owned(),
        250_000 => "250".to_owned(),
        500_000 => "500".to_owned(),
        other => {
            if other.is_multiple_of(1_000) {
                return (other / 1_000).to_string();
            }
            // Round to 2 decimal places in kHz (i.e. nearest 10 Hz), half-away-from-zero.
            let hundredths = (u64::from(other) + 5) / 10;
            let whole = hundredths / 100;
            let frac = hundredths % 100;
            if frac == 0 {
                whole.to_string()
            } else if frac.is_multiple_of(10) {
                format!("{whole}.{}", frac / 10)
            } else {
                format!("{whole}.{frac:02}")
            }
        }
    }
}

/// Companion `0x88` RX-log frame length after AES padding, path bytes, and optional transport codes.
pub const fn group_text_rx_log_frame_byte_count(
    composed_utf8_count: u32,
    includes_transport_codes: bool,
    path_byte_count: u32,
) -> u32 {
    let plaintext = GROUP_PLAINTEXT_HEADER_BYTES.saturating_add(composed_utf8_count);
    let block = meshcore::AES_BLOCK_LEN as u32;
    let padded = plaintext
        .saturating_add(block - 1)
        .wrapping_div(block)
        .saturating_mul(block);
    let payload = GROUP_CHANNEL_HASH_BYTES
        .saturating_add(meshcore::MAC_LEN as u32)
        .saturating_add(padded);
    let transport = if includes_transport_codes {
        TRANSPORT_CODE_BYTES
    } else {
        0
    };
    let raw = PACKET_HEADER_BYTES
        .saturating_add(transport)
        .saturating_add(path_byte_count)
        .saturating_add(payload);
    RX_LOG_PUSH_OVERHEAD_BYTES.saturating_add(raw)
}
