use crate::error::lock_unpoisoned;
use crate::runtime::FfiCancelToken;
use mc1_codecs::{media, meshseq};
use std::sync::{Arc, Mutex};

#[uniffi::export]
pub fn clean_mesh_seq_text(text: String) -> String {
    meshseq::clean_mesh_seq_text(&text)
}

#[uniffi::export]
pub fn clean_mesh_seq_name(name: String) -> String {
    meshseq::clean_mesh_seq_name(&name)
}

#[uniffi::export]
pub fn mesh_seq_data_field(text: String, sender_name: String, send_time: u32) -> Option<Vec<u8>> {
    meshseq::mesh_seq_data_field(&text, &sender_name, send_time)
}

#[uniffi::export]
pub fn mesh_seq_raw_payload(text: String) -> Option<Vec<u8>> {
    match meshseq::parse_pasted_mesh_seq(&text, None)? {
        media::MeshSeqPastedBody::Valid { raw_payload, .. } => Some(raw_payload),
        media::MeshSeqPastedBody::Oversized { .. } => None,
    }
}

#[uniffi::export]
pub fn trim_mesh_seq_text_edges(text: String) -> String {
    meshseq::trim_mesh_seq_text_edges(&text)
}

#[uniffi::export]
pub fn parse_mesh_seq_pasted(
    text: String,
    max_body_bytes: Option<u32>,
) -> Option<meshseq::MeshSeqPastedSummary> {
    meshseq::parse_pasted_summary(&text, max_body_bytes.map(|n| n as usize))
}

#[uniffi::export]
pub fn parse_mesh_seq_chat(text: String) -> Option<meshseq::MeshSeqChatParseRecord> {
    meshseq::parse_chat_summaries(&text)
}

#[uniffi::export]
pub fn fast_mesh_seq_display_summary(text: String, fallback_title: String) -> Option<String> {
    meshseq::fast_display_summary_text(&text, &fallback_title)
}

#[uniffi::export]
pub fn extract_mesh_seq_title(payload: Vec<u8>) -> Option<String> {
    meshseq::extract_title_message(&payload)
}

#[uniffi::export]
pub fn validate_mesh_seq_payload(text: String) -> Result<Vec<u8>, meshseq::MeshSeqCodecError> {
    let raw = match meshseq::parse_pasted_mesh_seq(&text, None) {
        Some(media::MeshSeqPastedBody::Valid { raw_payload, .. }) => raw_payload,
        Some(media::MeshSeqPastedBody::Oversized { .. }) | None => {
            return Err(meshseq::MeshSeqCodecError::Damaged);
        }
    };
    meshseq::validate_payload(&raw)?;
    Ok(raw)
}

#[derive(uniffi::Object)]
pub struct MeshSeqPreparedPlan {
    inner: meshseq::PreparedSynthPlan,
}

#[uniffi::export]
pub fn prepare_mesh_seq_plan(
    canonical_text: String,
    cancel: Option<Arc<FfiCancelToken>>,
) -> Option<Arc<MeshSeqPreparedPlan>> {
    let prepared = meshseq::PreparedSynthPlan::prepare_from_text(&canonical_text, || {
        cancel.as_ref().is_some_and(|token| token.is_cancelled())
    })?;
    Some(Arc::new(MeshSeqPreparedPlan { inner: prepared }))
}

#[uniffi::export]
impl MeshSeqPreparedPlan {
    pub fn pass_duration_seconds(&self) -> f64 {
        self.inner.plan.pass_duration_seconds()
    }

    pub fn is_playable(&self) -> bool {
        self.inner.plan.is_playable()
    }

    pub fn create_stream(
        &self,
        sample_rate: f64,
        looping: bool,
        start_time_seconds: f64,
        max_output_seconds: Option<f64>,
    ) -> Arc<MeshSeqSynthHandle> {
        Arc::new(MeshSeqSynthHandle {
            stream: Mutex::new(meshseq::SynthStream::new(
                self.inner.plan.clone(),
                sample_rate,
                looping,
                self.inner.trim_gain,
                true,
                start_time_seconds,
                max_output_seconds,
            )),
        })
    }
}

#[derive(uniffi::Object)]
pub struct MeshSeqSynthHandle {
    stream: Mutex<meshseq::SynthStream>,
}

#[uniffi::export]
impl MeshSeqSynthHandle {
    pub fn render_chunk_f32_le(&self, frame_count: u32, looping: bool) -> Option<Vec<u8>> {
        let frames = usize::try_from(frame_count).ok()?;
        lock_unpoisoned(&self.stream).render_chunk_f32_le(frames, looping)
    }

    pub fn is_finished(&self) -> bool {
        lock_unpoisoned(&self.stream).is_finished()
    }
}
