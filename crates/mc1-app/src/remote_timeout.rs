const FLOOD_ROUTE: u8 = 1;

pub const LOGIN_DIRECT_FLOOR_MS: u64 = 5_000;
pub const LOGIN_FLOOD_FLOOR_MS: u64 = 15_000;
pub const REQUEST_DIRECT_FLOOR_MS: u64 = 3_000;
pub const REQUEST_FLOOD_FLOOR_MS: u64 = 10_000;
pub const DEFAULT_CLI_TIMEOUT_MS: u64 = 10_000;
pub const FIRE_AND_FORGET_CLI_MS: u64 = 2_000;
pub const CLI_REPLY_DELAY_MILLIS: u64 = 600;
pub const RECIPROCAL_PATH_SETTLE_DELAY_MS: u64 = 2_000;

pub const BINARY_REQUEST_OVERALL_TIMEOUT_MS: u64 = 40_000;
pub const DM_ACK_HEADROOM: (u64, u64) = (12, 10);
pub const LOGIN_HEADROOM: (u64, u64) = (125, 100);
pub const BINARY_REQUEST_HEADROOM: (u64, u64) = (20, 10);

pub const ACK_TIMEOUT_HEADROOM_NUM: u64 = DM_ACK_HEADROOM.0;
pub const ACK_TIMEOUT_HEADROOM_DEN: u64 = DM_ACK_HEADROOM.1;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExchangeTimeoutKind {
    DmAck,
    Login,
    BinaryRequest,
}

impl ExchangeTimeoutKind {
    pub const fn headroom_ratio(self) -> (u64, u64) {
        match self {
            Self::DmAck => DM_ACK_HEADROOM,
            Self::Login => LOGIN_HEADROOM,
            Self::BinaryRequest => BINARY_REQUEST_HEADROOM,
        }
    }

    pub const fn apply_headroom_ms(self, suggested_timeout_ms: u32) -> u64 {
        let (num, den) = self.headroom_ratio();
        (suggested_timeout_ms as u64).saturating_mul(num) / den
    }
}

pub const fn suggested_ack_timeout_ms(suggested_timeout_ms: u32) -> u64 {
    ExchangeTimeoutKind::DmAck.apply_headroom_ms(suggested_timeout_ms)
}

pub const fn mesh_retransmit_wait_ms(min_ms: u64, suggested_timeout_ms: u32) -> u64 {
    let budgeted = ExchangeTimeoutKind::BinaryRequest.apply_headroom_ms(suggested_timeout_ms);
    if min_ms > budgeted { min_ms } else { budgeted }
}

pub const fn login_timeout_ms(route: u8, suggested_timeout_ms: u32) -> u64 {
    let floor = if route == FLOOD_ROUTE {
        LOGIN_FLOOD_FLOOR_MS
    } else {
        LOGIN_DIRECT_FLOOR_MS
    };
    let budgeted = ExchangeTimeoutKind::Login.apply_headroom_ms(suggested_timeout_ms);
    let raw = if floor > budgeted { floor } else { budgeted };
    if raw > BINARY_REQUEST_OVERALL_TIMEOUT_MS {
        BINARY_REQUEST_OVERALL_TIMEOUT_MS
    } else {
        raw
    }
}

pub const fn cli_timeout_ms(
    suggested_timeout_ms: u32,
    requested_timeout_ms: u64,
    allow_firmware_expansion: bool,
) -> u64 {
    let raw = if !allow_firmware_expansion {
        requested_timeout_ms
    } else {
        let firmware_budget =
            suggested_ack_timeout_ms(suggested_timeout_ms).saturating_add(CLI_REPLY_DELAY_MILLIS);
        if requested_timeout_ms > firmware_budget {
            requested_timeout_ms
        } else {
            firmware_budget
        }
    };
    if raw > BINARY_REQUEST_OVERALL_TIMEOUT_MS {
        BINARY_REQUEST_OVERALL_TIMEOUT_MS
    } else {
        raw
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timeout_helpers_apply_exchange_kind_headroom_ratios() {
        assert_eq!(suggested_ack_timeout_ms(10_000), 12_000);
        assert_eq!(mesh_retransmit_wait_ms(1_000, 10_000), 20_000);
        assert_eq!(mesh_retransmit_wait_ms(5_000, 1_000), 5_000);

        assert_eq!(login_timeout_ms(1, 4_000), 15_000);
        assert_eq!(login_timeout_ms(1, 25_000), 31_250);
        assert_eq!(
            login_timeout_ms(1, 50_000),
            BINARY_REQUEST_OVERALL_TIMEOUT_MS
        );
        assert_eq!(login_timeout_ms(0, 1_000), 5_000);
        assert_eq!(login_timeout_ms(0, 5_000), 6_250);
        assert_eq!(
            login_timeout_ms(0, 40_000),
            BINARY_REQUEST_OVERALL_TIMEOUT_MS
        );

        assert_eq!(cli_timeout_ms(8_000, 10_000, true), 10_200);
        assert_eq!(
            cli_timeout_ms(50_000, 10_000, true),
            BINARY_REQUEST_OVERALL_TIMEOUT_MS
        );
        assert_eq!(
            cli_timeout_ms(1_000, 90_000, false),
            BINARY_REQUEST_OVERALL_TIMEOUT_MS
        );
        assert_eq!(cli_timeout_ms(50_000, FIRE_AND_FORGET_CLI_MS, false), 2_000);
    }
}
