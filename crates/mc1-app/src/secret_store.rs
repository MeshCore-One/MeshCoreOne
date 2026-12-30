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
