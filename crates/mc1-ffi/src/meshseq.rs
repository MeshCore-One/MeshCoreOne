use crate::error::lock_unpoisoned;
use crate::runtime::FfiCancelToken;
use mc1_codecs::meshseq;
use std::borrow::Cow;
use std::sync::atomic::{AtomicBool, Ordering};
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
pub fn prose_excluding_mesh_seq(text: String) -> String {
    meshseq::prose_excluding_sequences(&text)
        .map(Cow::into_owned)
        .unwrap_or_default()
}

#[uniffi::export]
pub fn inspect_mesh_seq_pasted(
    text: String,
    max_body_bytes: u32,
) -> Option<meshseq::MeshSeqPastedBody> {
    meshseq::inspect_pasted_mesh_seq(&text, Some(max_body_bytes as usize))
}

#[uniffi::export]
pub fn mesh_seq_evaluate_channel_draft(
    text: String,
    sender_name_byte_count: u32,
    supports_channel_data: Option<bool>,
    sender_name: Option<String>,
) -> Option<meshseq::MeshSeqChannelDraft> {
    meshseq::evaluate_channel_draft(
        &text,
        sender_name_byte_count,
        supports_channel_data,
        sender_name.as_deref(),
    )
}

#[uniffi::export]
pub fn parse_mesh_seq_chat(text: String) -> Option<meshseq::MeshSeqChatParseRecord> {
    meshseq::parse_chat_summaries(&text)
}

#[uniffi::export]
pub fn parse_mesh_seq_bytes(bytes: Vec<u8>) -> Option<meshseq::MeshSeqSummaryRecord> {
    meshseq::parse_payload_summary(&bytes)
}

#[uniffi::export]
pub fn fast_mesh_seq_display_summary(text: String, fallback_title: String) -> Option<String> {
    meshseq::fast_display_summary_text(&text, &fallback_title)
}

#[uniffi::export]
pub fn fast_mesh_seq_summary_bytes(bytes: Vec<u8>, fallback_title: String) -> Option<String> {
    meshseq::fast_display_summary_payload(&bytes, &fallback_title)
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
pub fn prepare_mesh_seq_plan_bytes(
    bytes: Vec<u8>,
    cancel: Option<Arc<FfiCancelToken>>,
) -> Option<Arc<MeshSeqPreparedPlan>> {
    let prepared = meshseq::PreparedSynthPlan::prepare_from_payload(&bytes, || {
        cancel.as_ref().is_some_and(|token| token.is_cancelled())
    })
    .ok()
    .flatten()?;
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
            state: Mutex::new(SynthHandleState {
                stream: meshseq::SynthStream::new(
                    Arc::clone(&self.inner.plan),
                    sample_rate,
                    looping,
                    self.inner.trim_gain,
                    true,
                    start_time_seconds,
                    max_output_seconds,
                ),
                scratch: Vec::new(),
            }),
            looping: AtomicBool::new(looping),
        })
    }
}

struct SynthHandleState {
    stream: meshseq::SynthStream,
    scratch: Vec<f32>,
}

#[derive(uniffi::Object)]
pub struct MeshSeqSynthHandle {
    state: Mutex<SynthHandleState>,
    looping: AtomicBool,
}

#[uniffi::export]
impl MeshSeqSynthHandle {
    pub fn set_looping(&self, looping: bool) {
        self.looping.store(looping, Ordering::Release);
    }

    pub fn render_chunk_f32_le(&self, frame_count: u32) -> Option<Vec<u8>> {
        let frames = usize::try_from(frame_count).ok()?;
        let mut state = lock_unpoisoned(&self.state);
        state
            .stream
            .set_looping(self.looping.load(Ordering::Acquire));
        if state.stream.is_finished() || frames == 0 {
            return None;
        }
        if state.scratch.len() < frames {
            state.scratch.resize(frames, 0.0);
        }
        let SynthHandleState { stream, scratch } = &mut *state;
        let written = stream.render_chunk(&mut scratch[..frames]);
        if written == 0 {
            return None;
        }
        let mut bytes = Vec::with_capacity(written * 4);
        for &sample in &scratch[..written] {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        Some(bytes)
    }

    pub fn is_finished(&self) -> bool {
        lock_unpoisoned(&self.state).stream.is_finished()
    }
}
