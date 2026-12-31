use crate::link_dispatch::CommandTag;
use crate::link_types::{SessionError, WriteError};
use crate::node_config_planner::{CoordinateField, RadioField};
use crate::radio_link::{CommandOutput, LinkEffect};
use crate::secret_store::SecretStoreError;
use crate::types::{EngineEffect, IdentityReceiptFailure};
use mc1_store::StorageError;
use meshcore::{CryptoError, WireError};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum AppEngineError {
    #[error("storage error: {0}")]
    Storage(#[from] StorageError),
    #[error("session error: {0}")]
    Session(#[from] SessionError),
    #[error("crypto error: {0}")]
    Crypto(#[from] CryptoError),
    #[error("not connected")]
    NotConnected,
    #[error("invalid state: {0}")]
    InvalidState(&'static str),
    #[error("operation error: {0}")]
    Op(#[from] OpError),
}

#[derive(Debug, Error)]
#[error("{error}")]
pub struct StepError {
    #[source]
    pub error: AppEngineError,
    pub effects: Fx,
}

#[derive(Debug, Clone, PartialEq, Eq, Error)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum OpError {
    #[error("not connected")]
    NotConnected,
    #[error("connection lost")]
    ConnectionLost,
    #[error("device locked")]
    DeviceLocked,
    #[error("cancelled")]
    Cancelled,
    #[error("timeout")]
    Timeout,
    #[error("busy")]
    Busy,
    #[error("invalid input")]
    InvalidInput,
    #[error("invalid response")]
    InvalidResponse,
    #[error("parse error")]
    ParseError,
    #[error("feature disabled")]
    FeatureDisabled,
    #[error("write rejected")]
    WriteRejected,
    #[error("write failed")]
    WriteFailed,
    #[error("device error {code}")]
    DeviceError { code: u8 },
    #[error("data too large ({len} > {max})")]
    DataTooLarge { max: u32, len: u32 },
    #[error("storage error: {0}")]
    StorageError(String),
    #[error("session not found")]
    SessionNotFound,
    #[error("contact not found")]
    ContactNotFound,
    #[error("channel is not assigned to a radio slot")]
    ChannelNotSlotted,
    #[error("permission denied")]
    PermissionDenied,
    #[error("invalid password length")]
    InvalidPasswordLength,
    #[error("password not found")]
    PasswordNotFound,
    #[error("message too long")]
    MessageTooLong,
    #[error("radio contacts full")]
    RadioContactsFull,
    #[error("login failed: {0}")]
    LoginFailed(String),
    #[error("flood routed")]
    FloodRouted,
    #[error("preempted")]
    Preempted { after_hand_off: bool },
    #[error("invalid sensor setting")]
    InvalidSensorSetting,
    #[error("sensor setting rejected")]
    SensorSettingRejected,
    #[error("sensor outcome unknown")]
    SensorOutcomeUnknown,
    #[error("remove from watchlist before unfavorite")]
    RemoveFromWatchlistBeforeUnfavorite,
    #[error("operation not allowed on virtual local CLI contact")]
    VirtualLocalCliNotAllowed,
    #[error("radio CLI rejected: {0}")]
    RadioCliRejected(String),
    #[error("power off unsupported")]
    PowerOffUnsupported,
    #[error("invalid channel secret at index {index} (hex length {hex_length})")]
    InvalidChannelSecret { index: u32, hex_length: u32 },
    #[error("invalid contact public key for {name}")]
    InvalidContactPublicKey { name: String },
    #[error("invalid path hash mode {mode} for {name}")]
    InvalidPathHashMode { name: String, mode: u8 },
    #[error("invalid private key (hex length {hex_length})")]
    InvalidPrivateKey { hex_length: u32 },
    #[error("invalid radio setting: {field}")]
    InvalidRadioSettings { field: RadioField },
    #[error("no available channel slot for {name}")]
    NoAvailableChannelSlot { name: String },
    #[error("invalid coordinate: {field}")]
    InvalidCoordinate { field: CoordinateField },
    #[error("invalid out-path for {name}")]
    InvalidOutPath { name: String },
    #[error("contact capacity exceeded: needed {needed}, available {available}")]
    ContactCapacityExceeded { needed: u32, available: u32 },
    #[error("identity import failed: {0}")]
    IdentityImportFailed(IdentityReceiptFailure),
}

impl OpError {
    pub fn from_session_error(err: SessionError) -> Self {
        match err {
            SessionError::NotConnected => Self::NotConnected,
            SessionError::ConnectionLost => Self::ConnectionLost,
            SessionError::Cancelled => Self::Cancelled,
            SessionError::Preempted => Self::Preempted {
                after_hand_off: false,
            },
            SessionError::Timeout => Self::Timeout,
            SessionError::DeviceError { code } => Self::DeviceError { code },
            SessionError::FeatureDisabled => Self::FeatureDisabled,
            SessionError::WriteFailed(WriteError::Rejected) => Self::WriteRejected,
            SessionError::WriteFailed(WriteError::Failed) => Self::WriteFailed,
            SessionError::Wire(WireError::FrameLengthExceeded { max, len }) => Self::DataTooLarge {
                max: u32::try_from(max).unwrap_or(u32::MAX),
                len: u32::try_from(len).unwrap_or(u32::MAX),
            },
            SessionError::Wire(_) | SessionError::ParseError => Self::ParseError,
            SessionError::InvalidParameter => Self::InvalidInput,
        }
    }

    pub fn is_rejected_before_acceptance(&self) -> bool {
        matches!(self, Self::RadioCliRejected(_) | Self::InvalidInput)
    }
}

impl From<SecretStoreError> for OpError {
    fn from(err: SecretStoreError) -> Self {
        match err {
            SecretStoreError::DeviceLocked => Self::DeviceLocked,
            SecretStoreError::StorageUnavailable(msg) => Self::StorageError(msg),
        }
    }
}

pub(crate) type AppRes<T = ()> = Result<T, AppEngineError>;
pub(crate) type CmdOut = Result<CommandOutput, SessionError>;
pub(crate) type Lq = std::collections::VecDeque<LinkEffect<CommandTag>>;
pub(crate) type Fx = Vec<EngineEffect>;

pub(crate) struct Cx<'a> {
    pub(crate) clock: crate::types::EngineClock,
    pub(crate) sq: &'a mut Lq,
    pub(crate) fx: &'a mut Fx,
}

impl crate::engine::AppEngine {
    pub(crate) fn with_sq(
        &mut self,
        clock: crate::types::EngineClock,
        fx: &mut Fx,
        f: impl FnOnce(&mut Self, &mut Cx<'_>) -> AppRes,
    ) -> AppRes {
        let mut lq = Lq::new();
        let first_err = f(
            self,
            &mut Cx {
                clock,
                sq: &mut lq,
                fx,
            },
        )
        .err();
        let drain_res = self.drain_link_queue(lq, clock, fx);
        if let Some(err) = first_err {
            Err(err)
        } else {
            drain_res
        }
    }
}

pub(crate) fn push_ok(fx: &mut Fx, effect: impl Into<EngineEffect>) -> AppRes {
    fx.push(effect.into());
    Ok(())
}
