use crate::types::SecretString;
use mc1_codecs::PublicKey;
pub use mc1_store::SecretScope;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct RemoteOpId(pub u64);

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SecretStoreError {
    DeviceLocked,
    StorageUnavailable(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum LoginPasswordSource {
    Explicit(SecretString),
    StoredOrEmpty,
    StoredRequired,
}

pub trait SecretStore: Send + Sync {
    fn load_secret(
        &self,
        scope: SecretScope,
        public_key: PublicKey,
    ) -> Result<Option<SecretString>, SecretStoreError>;
    fn save_secret(
        &self,
        scope: SecretScope,
        public_key: PublicKey,
        secret: &SecretString,
    ) -> Result<(), SecretStoreError>;
    fn delete_secret(
        &self,
        scope: SecretScope,
        public_key: PublicKey,
    ) -> Result<(), SecretStoreError>;
    /// Returns true when the secret store implementation owns draining SQLite `local_pending_secret_ops`
    /// asynchronously off the engine worker thread.
    fn manages_pending_secret_outbox(&self) -> bool {
        false
    }
    /// Non-blocking signal to drain any pending secret ops when `manages_pending_secret_outbox()` is true.
    fn schedule_outbox_flush(&self) {}
}

#[derive(Debug, Default)]
pub struct NoopSecretStore;

impl SecretStore for NoopSecretStore {
    fn load_secret(
        &self,
        _scope: SecretScope,
        _public_key: PublicKey,
    ) -> Result<Option<SecretString>, SecretStoreError> {
        Ok(None)
    }

    fn save_secret(
        &self,
        _scope: SecretScope,
        _public_key: PublicKey,
        _secret: &SecretString,
    ) -> Result<(), SecretStoreError> {
        Ok(())
    }

    fn delete_secret(
        &self,
        _scope: SecretScope,
        _public_key: PublicKey,
    ) -> Result<(), SecretStoreError> {
        Ok(())
    }
}
