pub mod chat;
pub mod decoder;
pub mod draft;
pub mod drum;
pub mod dsp;
pub mod error;
pub mod loudness;
pub mod plan;
pub mod song;
pub mod stream;
pub mod tables;
pub mod text;
pub mod voice;

pub use {
    chat::{
        FORMAT_BYTE, MAXIMUM_INSPECTABLE_BODY_CHARS, MeshSeqChatMatchRecord,
        MeshSeqChatParseRecord, MeshSeqPastedBody, MeshSeqPastedSummary, TEXT_PREFIX,
        fast_display_summary_text, find_mesh_seq_spans, inspect_pasted_mesh_seq, is_valid_v4_song,
        mesh_seq_data_field, mesh_seq_raw_payload_from_text, parse_channel_mesh_seq,
        parse_chat_summaries, parse_pasted_mesh_seq, parse_pasted_summary,
        prose_excluding_sequences, validate_payload,
    },
    decoder::{
        DEFAULT_SYNCHRONOUS_EVENT_CAP, MeshSeqSummaryRecord, SUPPORTED_REVISION,
        WAVEFORM_BAR_COUNT, decode_song, decode_song_capped, make_summary,
    },
    draft::{
        MAX_COMPOSED_CHANNEL_TEXT_BYTES, MeshSeqChannelDraft, evaluate_channel_draft,
        max_composed_channel_text_bytes,
    },
    error::MeshSeqCodecError,
    loudness::{
        AWeightFilter, WaveformLoudness, build_waveform_bars, decode_waveform_bars_le,
        encode_waveform_bars_le,
    },
    plan::{FastArp, PlannedNote, PreparedSynthPlan, RenderPlan},
    song::{
        FastArpGroup, FastArpGroupMap, MeshSeqDrumHit, MeshSeqDrumPattern, MeshSeqDrums,
        MeshSeqHeldSegment, MeshSeqNote, MeshSeqSong, MeshSeqVoice,
    },
    stream::SynthStream,
    text::{
        clean_mesh_seq_message, clean_mesh_seq_name, clean_mesh_seq_text, trim_mesh_seq_text_edges,
    },
    voice::ActiveVoice,
};
