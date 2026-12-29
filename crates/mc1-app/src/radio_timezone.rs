use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppRes, CmdOut, Cx, OpError};
use crate::link_types::SessionError;
use crate::radio_cli::{RadioCliKey, parse_radio_cli_get_reply, validate_radio_cli_write};
use crate::radio_link::CommandOutput;
use crate::region_discovery::firmware_version_at_least;
use crate::settings::{LaneState, LaneTask, parse_cmd_out};
use crate::types::RADIO_CLI_MIN_FIRMWARE_VERSION;
use mc1_store::mc1_log;
use meshcore::{Command, ErrorCode};
use tracing::Level;

const FRACTIONAL_TZ_MIN_FW: u8 = 15;

pub const RADIO_TIMEZONE_MIN_HOURS: i32 = -12;
pub const RADIO_TIMEZONE_MAX_HOURS: i32 = 14;
pub const RADIO_TIMEZONE_QUARTERS_PER_HOUR: i32 = 4;
pub const RADIO_TIMEZONE_SECONDS_PER_QUARTER_HOUR: i32 = 900;
pub const RADIO_TIMEZONE_MIN_QUARTER_HOURS: i32 =
    RADIO_TIMEZONE_MIN_HOURS * RADIO_TIMEZONE_QUARTERS_PER_HOUR;
pub const RADIO_TIMEZONE_MAX_QUARTER_HOURS: i32 =
    RADIO_TIMEZONE_MAX_HOURS * RADIO_TIMEZONE_QUARTERS_PER_HOUR;

pub const fn valid_timezone_offset_quarter_hours(
    utc_offset_secs: i32,
    allow_fractional: bool,
) -> Option<i32> {
    if utc_offset_secs % RADIO_TIMEZONE_SECONDS_PER_QUARTER_HOUR != 0 {
        return None;
    }
    let quarter_hours = utc_offset_secs / RADIO_TIMEZONE_SECONDS_PER_QUARTER_HOUR;
    if !allow_fractional && quarter_hours % RADIO_TIMEZONE_QUARTERS_PER_HOUR != 0 {
        return None;
    }
    if quarter_hours < RADIO_TIMEZONE_MIN_QUARTER_HOURS
        || quarter_hours > RADIO_TIMEZONE_MAX_QUARTER_HOURS
    {
        return None;
    }
    Some(quarter_hours)
}

pub fn timezone_cli_value(quarter_hours: i32) -> String {
    const SUFFIXES: [&str; 4] = ["", ".25", ".5", ".75"];
    let sign = if quarter_hours < 0 { "-" } else { "" };
    let abs_quarters = quarter_hours.unsigned_abs();
    let whole_hours = abs_quarters / 4;
    let suffix = SUFFIXES[(abs_quarters % 4) as usize];
    format!("{sign}{whole_hours}{suffix}")
}

pub(crate) fn tz_cmd(quarter_hours: Option<i32>) -> Command {
    let body = match quarter_hours {
        None => format!("get {}", RadioCliKey::TIMEZONE_OFFSET),
        Some(qh) => format!(
            "set {} {}",
            RadioCliKey::TIMEZONE_OFFSET,
            timezone_cli_value(qh)
        ),
    };
    Command::RunCli {
        command: meshcore::Secret::new(body),
    }
}

fn tz_matches(current: &str, quarter_hours: i32) -> bool {
    let expected = f64::from(quarter_hours) / 4.0;
    current
        .trim()
        .parse::<f64>()
        .is_ok_and(|p| p.is_finite() && p == expected)
}

fn expect_reply(out: CmdOut) -> Result<String, OpError> {
    parse_cmd_out(out, |o| match o {
        CommandOutput::CliReply(r) => Some(r),
        _ => None,
    })
}

impl AppEngine {
    fn allow_fractional_timezone(&self) -> bool {
        self.active.as_ref().is_some_and(|a| {
            a.firmware_version >= FRACTIONAL_TZ_MIN_FW
                || firmware_version_at_least(&a.firmware_version_string, 1, 19)
        })
    }

    pub(crate) fn maybe_start_auto_timezone_sync(&mut self, cx: &mut Cx) -> AppRes {
        let Some(offset) = self.active.as_ref().and_then(|a| {
            if !matches!(a.lifecycle, ConnectionLifecycle::Ready)
                || a.firmware_version < RADIO_CLI_MIN_FIRMWARE_VERSION
            {
                return None;
            }
            let already_pending = matches!(
                a.settings.active.as_ref().map(|o| &o.state),
                Some(LaneState::Timezone { .. })
            ) || a
                .settings
                .queue
                .iter()
                .any(|(_, t)| matches!(t, LaneTask::Timezone { .. }));
            if already_pending {
                return None;
            }
            let off = a.utc_offset_secs?;
            (a.settings.auto_synced_offset_secs != Some(off)).then_some(off)
        }) else {
            return Ok(());
        };
        let Some(qh) =
            valid_timezone_offset_quarter_hours(offset, self.allow_fractional_timezone())
        else {
            if let Some(a) = self.active.as_mut() {
                a.settings.auto_synced_offset_secs = Some(offset);
            }
            return Ok(());
        };
        if let Some(a) = self.active.as_mut() {
            a.settings.queue.push_back((
                None,
                LaneTask::Timezone {
                    offset_secs: offset,
                    quarter_hours: qh,
                },
            ));
        }
        self.pump_radio_lane(cx)
    }

    pub(crate) fn advance_timezone_op(
        &mut self,
        offset_secs: i32,
        quarter_hours: i32,
        writing: bool,
        out: CmdOut,
    ) -> Option<(LaneState, Command)> {
        let stamp_synced = |this: &mut Self| {
            if let Some(a) = this.active.as_mut() {
                a.settings.auto_synced_offset_secs = Some(offset_secs);
            }
        };
        if matches!(out, Err(SessionError::FeatureDisabled))
            || matches!(out, Err(SessionError::DeviceError { code }) if code == ErrorCode::UnsupportedCommand.as_byte())
        {
            stamp_synced(self);
            return None;
        }
        if !writing {
            let current = match expect_reply(out).and_then(|r| parse_radio_cli_get_reply(&r)) {
                Ok(Some(v)) => v,
                Ok(None) => {
                    stamp_synced(self);
                    return None;
                }
                Err(_) => {
                    mc1_log!(Level::WARN, "auto radio timezone sync read failed");
                    return None;
                }
            };
            if tz_matches(&current, quarter_hours) {
                stamp_synced(self);
                return None;
            }
            return Some((
                LaneState::Timezone {
                    offset_secs,
                    quarter_hours,
                    writing: true,
                },
                tz_cmd(Some(quarter_hours)),
            ));
        }
        if expect_reply(out)
            .and_then(|r| validate_radio_cli_write(&r))
            .is_ok()
        {
            stamp_synced(self);
        } else {
            mc1_log!(Level::WARN, "auto radio timezone sync write failed");
        }
        None
    }
}
