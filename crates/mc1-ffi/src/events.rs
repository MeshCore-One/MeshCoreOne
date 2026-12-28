pub use mc1_app::{EngineConnectionState, PushEvent, SyncResult, TransportDirective};

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, uniffi::Enum)]
pub enum FfiDeadlineUpdate {
    #[default]
    Unchanged,
    Cleared,
    At {
        monotonic_ms: u64,
    },
}
