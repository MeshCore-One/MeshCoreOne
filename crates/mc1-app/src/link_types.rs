use meshcore::WireError;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct WriteId(pub u64);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WriteError {
    Rejected,
    Failed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MeshRequestPriority {
    Interactive,
    Background,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum SessionError {
    #[error("transport not connected")]
    NotConnected,
    #[error("connection lost")]
    ConnectionLost,
    #[error("operation cancelled")]
    Cancelled,
    #[error("operation preempted")]
    Preempted { after_hand_off: bool },
    #[error("operation timed out")]
    Timeout,
    #[error("device returned error code {code}")]
    DeviceError { code: u8 },
    #[error("feature disabled")]
    FeatureDisabled,
    #[error("write failed: {0:?}")]
    WriteFailed(WriteError),
    #[error("invalid parameter")]
    InvalidParameter,
    #[error("binary response parse error")]
    ParseError,
    #[error("{0}")]
    Wire(#[from] WireError),
}
