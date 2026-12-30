#![cfg_attr(not(feature = "uniffi"), forbid(unsafe_code))]

#[cfg(feature = "uniffi")]
uniffi::setup_scaffolding!();

#[cfg(feature = "uniffi")]
mod uniffi_types {
    use meshcore::{
        OutboundRoute, PacketPath, RoutingHashWidth, RxLogPacketSummary, TraceHashWidth,
        lpp::LppSensorType,
    };

    uniffi::use_remote_type!(mc1_codecs::RoutingHashWidth);
    uniffi::use_remote_type!(mc1_codecs::TraceHashWidth);
    uniffi::use_remote_type!(mc1_codecs::OutboundRoute);
    uniffi::use_remote_type!(mc1_codecs::PacketPath);
    uniffi::use_remote_type!(mc1_codecs::RxLogPacketSummary);
    uniffi::use_remote_type!(mc1_codecs::LppSensorType);
}

pub mod backup;
pub mod backup_mapping;
pub mod channel_slots;
pub mod codec;
pub mod db;
pub mod error;
pub mod log;
#[cfg(feature = "apple-swiftdata-migration")]
pub mod migration;
pub mod store;
pub mod text_rules;
#[cfg(feature = "uniffi")]
pub mod uniffi_legacy;

pub use tracing as __tracing;

pub use backup::{
    ImportResult, ImportedDeviceSummary,
    dto::{ContactNodeType, OutboundRoute, PacketPath, RoutingHashWidth, TraceHashWidth},
    preferences::{PresetLocation, PresetLocationSource, TranslationTargetPreference},
};
pub use backup_mapping::{
    BackupDeviceCandidate, RadioIdMappingError, RadioIdMappingPlan, build_radio_id_mapping,
    build_radio_id_mapping_with_minter, remap_radio_id,
};
pub use channel_slots::{
    ChannelBatchSyncPlan, ChannelKind, ChannelSlotDeletion, ChannelSlotUpsert, FloodScope,
    PUBLIC_CHANNEL_SECRET, PersistedChannelSlot, RadioChannelSlotBinding, canonical_channel_secret,
    canonical_channel_secret_key, diff_channel_slots,
};
pub use error::{
    BackupError, MAX_BACKUP_COMPRESSED_BYTES, MAX_BACKUP_UNCOMPRESSED_BYTES,
    MAX_SUPPORTED_BACKUP_VERSION, StorageError,
};
pub use log::log_redaction;
pub use store::{
    DeleteDeviceOutcome, MeshNodeCoordinate, MeshNodeDirectory, MeshNodeEntry, MeshNodePrefixMatch,
    MeshNodeSource, OrphanedSecret, SecretScope,
};

#[macro_export]
#[doc(hidden)]
macro_rules! __mc1_log_emit {
    ($level:expr, $msg:literal, [], [$($out:tt)*]) => {{
        const {
            assert!(
                !$crate::log::contains_braces($msg),
                "mc1_log template literal must not contain format braces"
            );
        };
        $crate::__tracing::event!($level, $($out)* public.msg = ($msg as &'static str))
    }};
    ($level:expr, $msg:literal, [pub $k:ident = % $v:expr $(, $($rest:tt)*)?], [$($out:tt)*]) => {
        $crate::__mc1_log_emit!($level, $msg, [$($($rest)*)?], [$($out)* public.$k = %$v,])
    };
    ($level:expr, $msg:literal, [pub $k:ident = ? $v:expr $(, $($rest:tt)*)?], [$($out:tt)*]) => {
        $crate::__mc1_log_emit!($level, $msg, [$($($rest)*)?], [$($out)* public.$k = ?$v,])
    };
    ($level:expr, $msg:literal, [pub $k:ident = $v:expr $(, $($rest:tt)*)?], [$($out:tt)*]) => {
        $crate::__mc1_log_emit!($level, $msg, [$($($rest)*)?], [$($out)* public.$k = $v,])
    };
    ($level:expr, $msg:literal, [$k:ident = % $v:expr $(, $($rest:tt)*)?], [$($out:tt)*]) => {
        $crate::__mc1_log_emit!($level, $msg, [$($($rest)*)?], [$($out)* $k = %$v,])
    };
    ($level:expr, $msg:literal, [$k:ident = ? $v:expr $(, $($rest:tt)*)?], [$($out:tt)*]) => {
        $crate::__mc1_log_emit!($level, $msg, [$($($rest)*)?], [$($out)* $k = ?$v,])
    };
    ($level:expr, $msg:literal, [$k:ident = $v:expr $(, $($rest:tt)*)?], [$($out:tt)*]) => {
        $crate::__mc1_log_emit!($level, $msg, [$($($rest)*)?], [$($out)* $k = $v,])
    };
}

#[macro_export]
macro_rules! mc1_log {
    ($level:expr, $msg:literal $(, $($fields:tt)*)?) => {
        $crate::__mc1_log_emit!($level, $msg, [$($($fields)*)?], [])
    };
}
