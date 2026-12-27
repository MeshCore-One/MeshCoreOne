const FLOOD_ROUTE: u8 = 1;

pub const LOGIN_DIRECT_FLOOR_MS: u64 = 5_000;
pub const LOGIN_FLOOD_FLOOR_MS: u64 = 15_000;
pub const REQUEST_DIRECT_FLOOR_MS: u64 = 3_000;
pub const REQUEST_FLOOD_FLOOR_MS: u64 = 10_000;
pub const DEFAULT_CLI_TIMEOUT_MS: u64 = 10_000;
pub const FIRE_AND_FORGET_CLI_MS: u64 = 2_000;
pub const CLI_REPLY_DELAY_MILLIS: u64 = 600;
pub const RECIPROCAL_PATH_SETTLE_DELAY_MS: u64 = 2_000;

pub const ACK_TIMEOUT_HEADROOM_NUM: u64 = 12;
pub const ACK_TIMEOUT_HEADROOM_DEN: u64 = 10;

pub const fn suggested_ack_timeout_ms(suggested_timeout_ms: u32) -> u64 {
    (suggested_timeout_ms as u64).saturating_mul(ACK_TIMEOUT_HEADROOM_NUM)
        / ACK_TIMEOUT_HEADROOM_DEN
}

pub const fn mesh_retransmit_wait_ms(min_ms: u64, suggested_timeout_ms: u32) -> u64 {
    let budgeted = suggested_ack_timeout_ms(suggested_timeout_ms);
    if min_ms > budgeted { min_ms } else { budgeted }
}

pub const fn login_timeout_ms(route: u8, suggested_timeout_ms: u32) -> u64 {
    let floor = if route == FLOOD_ROUTE {
        LOGIN_FLOOD_FLOOR_MS
    } else {
        LOGIN_DIRECT_FLOOR_MS
    };
    mesh_retransmit_wait_ms(floor, suggested_timeout_ms)
}

pub const fn cli_timeout_ms(
    suggested_timeout_ms: u32,
    requested_timeout_ms: u64,
    allow_firmware_expansion: bool,
) -> u64 {
    if !allow_firmware_expansion {
        return requested_timeout_ms;
    }
    let firmware_budget =
        suggested_ack_timeout_ms(suggested_timeout_ms).saturating_add(CLI_REPLY_DELAY_MILLIS);
    if requested_timeout_ms > firmware_budget {
        requested_timeout_ms
    } else {
        firmware_budget
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timeout_helpers_use_consistent_headroom_without_truncating_slow_firmware_estimates() {
        assert_eq!(suggested_ack_timeout_ms(10_000), 12_000);
        assert_eq!(mesh_retransmit_wait_ms(1_000, 10_000), 12_000);
        assert_eq!(mesh_retransmit_wait_ms(5_000, 1_000), 5_000);

        assert_eq!(login_timeout_ms(1, 4_000), 15_000);
        assert_eq!(login_timeout_ms(1, 25_000), 30_000);
        assert_eq!(login_timeout_ms(1, 50_000), 60_000);
        assert_eq!(login_timeout_ms(0, 1_000), 5_000);
        assert_eq!(login_timeout_ms(0, 2_000), 5_000);

        assert_eq!(cli_timeout_ms(8_000, 10_000, true), 10_200);
        assert_eq!(cli_timeout_ms(50_000, 10_000, true), 60_600);
        assert_eq!(cli_timeout_ms(50_000, FIRE_AND_FORGET_CLI_MS, false), 2_000);
    }
}
