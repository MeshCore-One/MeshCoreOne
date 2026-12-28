use thiserror::Error;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Error)]
pub enum MeshSeqCodecError {
    #[error("unsupported MeshSeq format")]
    Unsupported,
    #[error("damaged MeshSeq payload")]
    Damaged,
}
