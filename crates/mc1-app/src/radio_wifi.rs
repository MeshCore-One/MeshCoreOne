use crate::engine::AppEngine;
use crate::error::{CmdOut, Fx, OpError};
use crate::link_types::SessionError;
use crate::radio_cli::{RadioCliKey, parse_radio_cli_get_reply, validate_radio_cli_write};
use crate::radio_link::CommandOutput;
use crate::secret_store::RemoteOpId;
use crate::settings::{SettingsOutput, emit_settings_done, parse_cmd_out};
use crate::types::{EngineEffect, SecretString};
use mc1_codecs::RadioId;
use meshcore::{Command, ErrorCode, Secret};
use std::collections::VecDeque;

pub const WIFI_MIN_SSID_BYTES: usize = 1;
pub const WIFI_MAX_SSID_BYTES: usize = 32;
pub const WIFI_MAX_PASSWORD_BYTES: usize = 63;

pub const WIFI_ENABLED_VALUE: &str = "1";
pub const WIFI_DISABLED_VALUE: &str = "0";
pub const WIFI_CONNECTED_STATUS: &str = "connected";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WiFiCredentialsError {
    EmptySsid,
    SsidTooLong,
    PasswordTooLong,
    UnsupportedCharacter,
}

pub fn is_representable_wifi_text(text: &str) -> bool {
    !text
        .as_bytes()
        .iter()
        .any(|&b| matches!(b, 0 | b'\r' | b'\n'))
}

pub fn validate_wifi_credentials_detail(
    ssid: &str,
    password: &str,
) -> Option<WiFiCredentialsError> {
    if ssid.len() < WIFI_MIN_SSID_BYTES {
        return Some(WiFiCredentialsError::EmptySsid);
    }
    if ssid.len() > WIFI_MAX_SSID_BYTES {
        return Some(WiFiCredentialsError::SsidTooLong);
    }
    if password.len() > WIFI_MAX_PASSWORD_BYTES {
        return Some(WiFiCredentialsError::PasswordTooLong);
    }
    if !is_representable_wifi_text(ssid) || !is_representable_wifi_text(password) {
        return Some(WiFiCredentialsError::UnsupportedCharacter);
    }
    None
}

pub fn validate_wifi_credentials(ssid: &str, password: &str) -> bool {
    validate_wifi_credentials_detail(ssid, password).is_none()
}

const WIFI_NOT_SET: &str = "(not set)";
const WIFI_NOT_CONNECTED: &str = "(not connected)";

const STATUS_KEYS: &[&str] = &[
    RadioCliKey::WIFI_ENABLED,
    RadioCliKey::WIFI_SSID,
    RadioCliKey::WIFI_STATUS,
    RadioCliKey::WIFI_IP,
];
const CRED_KEYS: &[&str] = &[RadioCliKey::WIFI_SSID, RadioCliKey::WIFI_PASSWORD];

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RadioWiFiStatus {
    Unavailable,
    Supported {
        enabled: bool,
        network_name: Option<String>,
        associated: bool,
        ip_address: Option<String>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RadioWiFiCredentials {
    pub ssid: String,
    pub password: SecretString,
}

pub(crate) enum WifiOp {
    ReadKeys {
        keys: &'static [&'static str],
        replies: Vec<String>,
        is_creds: bool,
    },
    SaveCredentials {
        ssid: Option<String>,
        password: Option<SecretString>,
    },
    WriteSeq {
        cmds: VecDeque<(Secret<String>, bool)>,
        in_flight_secret: bool,
    },
}

impl WifiOp {
    pub(crate) fn read(is_creds: bool) -> Self {
        Self::ReadKeys {
            keys: if is_creds { CRED_KEYS } else { STATUS_KEYS },
            replies: Vec::new(),
            is_creds,
        }
    }

    pub(crate) fn single_write(body: String) -> Self {
        Self::WriteSeq {
            cmds: VecDeque::from([(Secret::new(body), false)]),
            in_flight_secret: false,
        }
    }

    pub(crate) fn is_secret(&self) -> bool {
        match self {
            Self::ReadKeys { is_creds, .. } => *is_creds,
            Self::SaveCredentials { password, .. } => password.is_some(),
            Self::WriteSeq {
                cmds,
                in_flight_secret,
            } => *in_flight_secret || cmds.iter().any(|(_, s)| *s),
        }
    }

    pub(crate) fn start_or_next(&mut self) -> Result<Option<Command>, OpError> {
        if let Self::SaveCredentials { ssid, password } = self {
            if !validate_wifi_credentials(
                ssid.as_deref().unwrap_or("a"),
                password.as_ref().map_or("", SecretString::as_str),
            ) {
                return Err(OpError::InvalidInput);
            }
            let mut cmds = VecDeque::new();
            if let Some(s) = ssid.take() {
                cmds.push_back((
                    Secret::new(format!("set {} {s}", RadioCliKey::WIFI_SSID)),
                    false,
                ));
            }
            if let Some(p) = password.take() {
                cmds.push_back((
                    Secret::new(format!("set {} {}", RadioCliKey::WIFI_PASSWORD, p.as_str())),
                    true,
                ));
            }
            if cmds.is_empty() {
                return Ok(None);
            }
            *self = Self::WriteSeq {
                cmds,
                in_flight_secret: false,
            };
        }
        Ok(match self {
            Self::ReadKeys { keys, replies, .. } => {
                keys.get(replies.len()).map(|k| Command::RunCli {
                    command: Secret::new(format!("get {k}")),
                })
            }
            Self::WriteSeq {
                cmds,
                in_flight_secret,
            } => cmds.pop_front().map(|(command, secret)| {
                *in_flight_secret = secret;
                Command::RunCli { command }
            }),
            Self::SaveCredentials { .. } => None,
        })
    }
}

fn non_sentinel(value: &str, sentinel: &str) -> Option<String> {
    (!value.is_empty() && value != sentinel).then(|| value.to_owned())
}

fn expect_cli_reply(out: CmdOut) -> Result<String, OpError> {
    parse_cmd_out(out, |o| match o {
        CommandOutput::CliReply(reply) => Some(reply),
        _ => None,
    })
}

fn parse_get(out: CmdOut) -> Result<String, OpError> {
    expect_cli_reply(out)
        .and_then(|r| parse_radio_cli_get_reply(&r))?
        .ok_or(OpError::InvalidResponse)
}

impl AppEngine {
    fn mark_wifi_reboot_pending(&mut self, fx: &mut Fx) {
        let Some(a) = self.active.as_mut() else {
            return;
        };
        if !a.wifi_reboot_pending {
            a.wifi_reboot_pending = true;
            if let Some(radio_id) = a.radio_id {
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::RadioWiFiChanged {
                        radio_id,
                        reboot_pending: true,
                    },
                ));
            }
        }
    }

    pub(crate) fn emit_wifi_state_for_ready(&self, radio_id: RadioId, fx: &mut Fx) {
        let reboot_pending = self.active.as_ref().is_some_and(|a| a.wifi_reboot_pending);
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::RadioWiFiChanged {
                radio_id,
                reboot_pending,
            },
        ));
    }

    pub(crate) fn advance_wifi_op(
        &mut self,
        op_id: RemoteOpId,
        mut op: WifiOp,
        out: CmdOut,
        fx: &mut Fx,
    ) -> Option<(WifiOp, Command)> {
        let res: Result<Option<Command>, OpError> = (|| match &mut op {
            WifiOp::ReadKeys {
                replies,
                is_creds: false,
                ..
            } => {
                let next = if replies.is_empty() {
                    match out {
                        Err(SessionError::DeviceError { code })
                            if code == ErrorCode::UnsupportedCommand.as_byte() =>
                        {
                            None
                        }
                        other => match parse_radio_cli_get_reply(&expect_cli_reply(other)?)?
                            .as_deref()
                            .map(str::trim)
                        {
                            None => None,
                            Some(s @ (WIFI_ENABLED_VALUE | WIFI_DISABLED_VALUE)) => {
                                Some(s.to_owned())
                            }
                            Some(_) => return Err(OpError::InvalidResponse),
                        },
                    }
                } else {
                    Some(parse_get(out)?)
                };
                match next {
                    Some(v) => replies.push(v),
                    None => {
                        emit_settings_done(
                            fx,
                            op_id,
                            Ok(SettingsOutput::WiFiStatus(RadioWiFiStatus::Unavailable)),
                        );
                        return Ok(None);
                    }
                }
                if let Some(cmd) = op.start_or_next()? {
                    return Ok(Some(cmd));
                }
                let WifiOp::ReadKeys { replies, .. } = &op else {
                    return Ok(None);
                };
                emit_settings_done(
                    fx,
                    op_id,
                    Ok(SettingsOutput::WiFiStatus(RadioWiFiStatus::Supported {
                        enabled: replies[0] == WIFI_ENABLED_VALUE,
                        network_name: non_sentinel(&replies[1], WIFI_NOT_SET),
                        associated: replies[2].trim() == WIFI_CONNECTED_STATUS,
                        ip_address: non_sentinel(replies[3].trim(), WIFI_NOT_CONNECTED),
                    })),
                );
                Ok(None)
            }
            WifiOp::ReadKeys {
                replies,
                is_creds: true,
                ..
            } => {
                replies.push(parse_get(out)?);
                if let Some(cmd) = op.start_or_next()? {
                    return Ok(Some(cmd));
                }
                let WifiOp::ReadKeys { replies, .. } = &mut op else {
                    return Ok(None);
                };
                let password = SecretString::new(replies.pop().unwrap_or_default());
                let ssid = non_sentinel(&replies.pop().unwrap_or_default(), WIFI_NOT_SET)
                    .unwrap_or_default();
                emit_settings_done(
                    fx,
                    op_id,
                    Ok(SettingsOutput::WiFiCredentials(RadioWiFiCredentials {
                        ssid,
                        password,
                    })),
                );
                Ok(None)
            }
            WifiOp::WriteSeq { .. } => {
                match expect_cli_reply(out).and_then(|r| validate_radio_cli_write(&r)) {
                    Ok(()) => {
                        self.mark_wifi_reboot_pending(fx);
                        if let Some(cmd) = op.start_or_next()? {
                            return Ok(Some(cmd));
                        }
                        emit_settings_done(fx, op_id, Ok(SettingsOutput::Unit));
                        Ok(None)
                    }
                    Err(err) => {
                        if !err.is_rejected_before_acceptance() {
                            self.mark_wifi_reboot_pending(fx);
                        }
                        Err(err)
                    }
                }
            }
            WifiOp::SaveCredentials { .. } => Ok(None),
        })();
        match res {
            Ok(Some(cmd)) => Some((op, cmd)),
            Ok(None) => None,
            Err(err) => {
                emit_settings_done(fx, op_id, Err(err));
                None
            }
        }
    }
}
