#![forbid(unsafe_code)]

use std::collections::{BTreeMap, BTreeSet};

use mc1_codecs::media::{MAXIMUM_CHANNEL_DATA_BYTES, decode_base91, encode_base91};
use mc1_codecs::meshseq::{
    DEFAULT_SYNCHRONOUS_EVENT_CAP, MAXIMUM_INSPECTABLE_BODY_CHARS, MeshSeqChannelDraft,
    MeshSeqCodecError, MeshSeqDrumPattern, MeshSeqPastedBody, MeshSeqPastedSummary, MeshSeqSong,
    TEXT_PREFIX, WAVEFORM_BAR_COUNT, clean_mesh_seq_message, clean_mesh_seq_name,
    clean_mesh_seq_text, decode_song, decode_song_capped, evaluate_channel_draft,
    fast_display_summary_text, inspect_pasted_mesh_seq, make_summary,
    max_composed_channel_text_bytes, mesh_seq_data_field, parse_channel_mesh_seq,
    parse_chat_summaries, parse_pasted_summary, prose_excluding_sequences,
    trim_mesh_seq_text_edges, validate_payload,
};
use serde_json::Value;

const KIT_NAMES: [&str; 8] = [
    "kick",
    "snare",
    "closed hat",
    "open hat",
    "clap",
    "low block",
    "high block",
    "crash",
];
const LETTERS: [char; 8] = ['A', 'B', 'C', 'D', 'E', 'F', 'G', 'H'];

fn decode_hex(s: &str) -> Vec<u8> {
    let clean: String = s.chars().filter(|c| !c.is_whitespace()).collect();
    assert!(clean.len().is_multiple_of(2));
    (0..clean.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&clean[i..i + 2], 16).unwrap())
        .collect()
}

fn by_kit_map(pattern: &MeshSeqDrumPattern, pattern_steps: usize) -> BTreeMap<String, Vec<usize>> {
    let mut map = BTreeMap::new();
    for (sound, name) in KIT_NAMES.iter().enumerate() {
        let mut steps: Vec<usize> = pattern.hits_by_sound[sound]
            .iter()
            .copied()
            .filter(|&step| step < pattern_steps)
            .collect();
        steps.sort_unstable();
        if !steps.is_empty() {
            map.insert((*name).to_owned(), steps);
        }
    }
    map
}

fn assert_song_matches_vector(song: &MeshSeqSong, revision: u8, expect: &Value, name: &str) {
    assert_eq!(
        usize::from(revision),
        expect["revision"].as_u64().unwrap() as usize,
        "{name}: revision"
    );
    assert_eq!(
        usize::from(song.steps_per_quarter),
        expect["grid"].as_u64().unwrap() as usize,
        "{name}: grid"
    );
    assert_eq!(
        usize::from(song.bpm),
        expect["bpm"].as_u64().unwrap() as usize,
        "{name}: bpm"
    );
    assert_eq!(
        song.bar_steps(),
        expect["bar_steps"].as_u64().unwrap() as usize,
        "{name}: bar_steps"
    );
    assert_eq!(
        song.total_steps(),
        expect["length_steps"].as_u64().unwrap() as usize,
        "{name}: length_steps"
    );
    assert_eq!(
        song.has_loop_flag,
        expect["loop"].as_bool().unwrap_or(false),
        "{name}: loop"
    );

    let actual_pickup = (song.lead_steps() > 0)
        .then_some(song.pickup_steps)
        .flatten()
        .map(u64::from);
    assert_eq!(actual_pickup, expect["pickup"].as_u64(), "{name}: pickup");

    let actual_groups: Option<Vec<Vec<u64>>> = if song.voice_groups.is_empty() {
        None
    } else {
        Some(
            song.voice_groups
                .iter()
                .map(|g| g.iter().map(|&idx| (idx + 1) as u64).collect())
                .collect(),
        )
    };
    let expected_groups: Option<Vec<Vec<u64>>> = expect["groups"].as_array().map(|arr| {
        arr.iter()
            .map(|g| {
                g.as_array()
                    .unwrap()
                    .iter()
                    .map(|v| v.as_u64().unwrap())
                    .collect()
            })
            .collect()
    });
    assert_eq!(actual_groups, expected_groups, "{name}: groups");

    assert_eq!(
        song.message.as_deref(),
        expect["message"].as_str(),
        "{name}: message"
    );

    let actual_swing = (song.swing_amount > 0).then_some(u64::from(song.swing_amount));
    assert_eq!(actual_swing, expect["swing"].as_u64(), "{name}: swing");

    let actual_swing16 = song.swing_sixteenths.then_some(true);
    assert_eq!(
        actual_swing16,
        expect["swing16"].as_bool(),
        "{name}: swing16"
    );

    let actual_fast_arp: Vec<Value> = song
        .voice_groups
        .iter()
        .filter_map(|group| {
            let &first = group.first()?;
            let ms = song.voices[first].fast_arp_ms?;
            let combined: Vec<_> = group
                .iter()
                .flat_map(|&idx| song.voices[idx].notes.iter().copied())
                .collect();
            let held: Vec<Value> = MeshSeqSong::held_segments(&combined)
                .into_iter()
                .map(|seg| {
                    serde_json::json!([
                        seg.start_step,
                        seg.length_steps,
                        seg.pitches.into_iter().map(u64::from).collect::<Vec<_>>()
                    ])
                })
                .collect();
            Some(serde_json::json!({
                "group": first + 1,
                "ms": ms,
                "held": held,
            }))
        })
        .collect();
    let expected_fast_arp = expect["fast_arp"].as_array().cloned().unwrap_or_default();
    assert_eq!(actual_fast_arp, expected_fast_arp, "{name}: fast_arp");

    let active_voices: Vec<(usize, _)> = song
        .voices
        .iter()
        .enumerate()
        .filter(|(_, v)| !v.notes.is_empty() || v.end_step > 0)
        .map(|(idx, v)| (idx + 1, v))
        .collect();
    let expected_voices = expect["voices"].as_array().cloned().unwrap_or_default();
    assert_eq!(
        active_voices.len(),
        expected_voices.len(),
        "{name}: active voice count"
    );

    for ((voice_num, voice), exp_voice) in active_voices.iter().zip(expected_voices.iter()) {
        assert_eq!(
            *voice_num,
            exp_voice["voice"].as_u64().unwrap() as usize,
            "{name}: voice number"
        );
        assert_eq!(
            u64::from(voice.instrument),
            exp_voice["instrument"].as_u64().unwrap(),
            "{name}: voice {voice_num} instrument"
        );
        assert_eq!(
            u64::from(voice.lowest_note),
            exp_voice["lowest"].as_u64().unwrap(),
            "{name}: voice {voice_num} lowest"
        );
        assert_eq!(
            voice.level.map(u64::from),
            exp_voice["level"].as_u64(),
            "{name}: voice {voice_num} level"
        );

        let mut sorted_notes = voice.notes.clone();
        sorted_notes.sort_by_key(|n| (n.start_step, n.length_steps, n.pitch));
        let actual_notes: Vec<[u64; 3]> = sorted_notes
            .iter()
            .map(|n| {
                [
                    n.start_step as u64,
                    n.length_steps as u64,
                    u64::from(n.pitch),
                ]
            })
            .collect();
        let expected_notes: Vec<[u64; 3]> = exp_voice["notes"]
            .as_array()
            .unwrap()
            .iter()
            .map(|n| {
                let arr = n.as_array().unwrap();
                [
                    arr[0].as_u64().unwrap(),
                    arr[1].as_u64().unwrap(),
                    arr[2].as_u64().unwrap(),
                ]
            })
            .collect();
        assert_eq!(
            actual_notes, expected_notes,
            "{name}: voice {voice_num} notes"
        );

        let last_end = sorted_notes
            .iter()
            .map(|n| n.start_step + n.length_steps)
            .max()
            .unwrap_or(0);
        let ends_at = (voice.end_step > last_end).then_some(voice.end_step as u64);
        assert_eq!(
            ends_at,
            exp_voice["ends_at"].as_u64(),
            "{name}: voice {voice_num} ends_at"
        );

        if let Some(expected_swung) = exp_voice["swung_starts"].as_array() {
            let actual_swung: Vec<f64> = sorted_notes
                .iter()
                .map(|n| song.swung_step(n.start_step))
                .collect();
            assert_eq!(
                actual_swung.len(),
                expected_swung.len(),
                "{name}: swung len"
            );
            for (a, b) in actual_swung.iter().zip(expected_swung.iter()) {
                let bv = b.as_f64().unwrap();
                assert!((a - bv).abs() < 1e-9, "{name}: swung mismatch {a} vs {bv}");
            }
        }

        if let Some(expected_glides) = exp_voice["glides_from"].as_array() {
            let mut copy = song.clone();
            copy.voices[*voice_num - 1].notes = sorted_notes;
            let actual_glides: Vec<Option<u64>> = copy
                .glide_from_pitches(*voice_num - 1)
                .into_iter()
                .map(|p| p.map(u64::from))
                .collect();
            let expected_opt: Vec<Option<u64>> =
                expected_glides.iter().map(|v| v.as_u64()).collect();
            assert_eq!(actual_glides, expected_opt, "{name}: glides_from");
            assert_eq!(
                voice.glide,
                exp_voice["glide"].as_bool().unwrap_or(false),
                "{name}: glide flag"
            );
        }
    }

    let hits = song.drum_events(None);
    let pattern_steps = song.pattern_steps();
    let has_pattern_hits = song
        .drums
        .patterns
        .iter()
        .any(|p| p.has_hits(pattern_steps));

    if let Some(exp_drums) = expect["drums"].as_object() {
        assert!(
            !hits.is_empty() || has_pattern_hits,
            "{name}: expected drums"
        );
        assert_eq!(
            song.drums.bars,
            exp_drums["bars"].as_u64().unwrap() as usize,
            "{name}: drum bars"
        );
        assert_eq!(
            pattern_steps,
            exp_drums["pattern_steps"].as_u64().unwrap() as usize,
            "{name}: drum pattern_steps"
        );
        assert_eq!(
            song.drums.level.map(u64::from),
            exp_drums.get("level").and_then(Value::as_u64),
            "{name}: drum level"
        );

        let raw_order: Vec<usize> = if song.drums.order.is_empty() {
            vec![0]
        } else {
            song.drums.order.clone()
        };
        let used_extra: Vec<usize> = raw_order
            .iter()
            .copied()
            .filter(|&pat| pat > 0 && pat < song.drums.patterns.len())
            .collect::<BTreeSet<_>>()
            .into_iter()
            .collect();
        let mut used_patterns = vec![0usize];
        used_patterns.extend_from_slice(&used_extra);

        let order_string: String = raw_order
            .iter()
            .map(|&pat| {
                let mapped = if pat == 0 {
                    0
                } else {
                    used_extra
                        .iter()
                        .position(|&x| x == pat)
                        .map_or(0, |pos| pos + 1)
                };
                LETTERS[mapped]
            })
            .collect();
        assert_eq!(
            order_string,
            exp_drums["order"].as_str().unwrap(),
            "{name}: drum order"
        );

        let exp_patterns = exp_drums["patterns"].as_array().unwrap();
        assert_eq!(
            used_patterns.len(),
            exp_patterns.len(),
            "{name}: patterns len"
        );
        for (&pat_index, exp_pat) in used_patterns.iter().zip(exp_patterns.iter()) {
            let actual_map = by_kit_map(&song.drums.patterns[pat_index], pattern_steps);
            let expected_map: BTreeMap<String, Vec<usize>> = exp_pat
                .as_object()
                .unwrap()
                .iter()
                .map(|(k, v)| {
                    (
                        k.clone(),
                        v.as_array()
                            .unwrap()
                            .iter()
                            .map(|n| n.as_u64().unwrap() as usize)
                            .collect(),
                    )
                })
                .collect();
            assert_eq!(actual_map, expected_map, "{name}: pattern {pat_index}");
        }

        let exp_soft = exp_drums["soft"].as_array().unwrap();
        assert_eq!(used_patterns.len(), exp_soft.len(), "{name}: soft len");
        for (&pat_index, exp_s) in used_patterns.iter().zip(exp_soft.iter()) {
            let actual_map = by_kit_map(&song.drums.soft_patterns[pat_index], pattern_steps);
            let expected_map: BTreeMap<String, Vec<usize>> = exp_s
                .as_object()
                .unwrap()
                .iter()
                .map(|(k, v)| {
                    (
                        k.clone(),
                        v.as_array()
                            .unwrap()
                            .iter()
                            .map(|n| n.as_u64().unwrap() as usize)
                            .collect(),
                    )
                })
                .collect();
            assert_eq!(actual_map, expected_map, "{name}: soft pattern {pat_index}");
        }

        let actual_hits: Vec<[u64; 3]> = hits
            .iter()
            .map(|h| [h.step as u64, u64::from(h.sound), u64::from(h.is_soft)])
            .collect();
        let expected_hits: Vec<[u64; 3]> = exp_drums["hits"]
            .as_array()
            .unwrap()
            .iter()
            .map(|h| {
                let arr = h.as_array().unwrap();
                [
                    arr[0].as_u64().unwrap(),
                    arr[1].as_u64().unwrap(),
                    arr[2].as_u64().unwrap(),
                ]
            })
            .collect();
        assert_eq!(actual_hits, expected_hits, "{name}: drum hits");
    } else {
        assert!(
            hits.is_empty() && !has_pattern_hits,
            "{name}: expected no drums"
        );
    }
}

#[test]
fn passes_all_55_official_meshseq_test_vectors() {
    let raw = include_str!("../../../fixtures/meshseq/meshseq-test-vectors.json");
    let root: Value = serde_json::from_str(raw).unwrap();
    let vectors = root["vectors"].as_array().unwrap();
    assert_eq!(vectors.len(), 55);

    let mut valid_count = 0usize;
    let mut error_count = 0usize;

    for vector in vectors {
        let name = vector["name"].as_str().unwrap();
        let expect = &vector["expect"];
        let expected_error = expect["error"].as_str();

        let payload: Vec<u8> = if let Some(text) = vector["text"].as_str() {
            let cleaned = clean_mesh_seq_text(text);
            let body = cleaned
                .strip_prefix(TEXT_PREFIX)
                .unwrap_or_else(|| panic!("{name}: cleaned prefix"));
            let decoded_canonical = decode_base91(body)
                .ok()
                .filter(|raw| !raw.is_empty() && encode_base91(raw) == body);
            if let Some(err_label) = expected_error {
                error_count += 1;
                match decoded_canonical {
                    None => {
                        assert_eq!(err_label, "not canonical", "{name}: unexpected text reject");
                        assert!(parse_pasted_summary(&cleaned, None).is_none(), "{name}");
                        continue;
                    }
                    Some(raw_payload) => raw_payload,
                }
            } else {
                match inspect_pasted_mesh_seq(&cleaned, None) {
                    Some(MeshSeqPastedBody::Valid { raw_payload, .. }) => {
                        if let Some(hex) = vector["hex"].as_str() {
                            assert_eq!(raw_payload, decode_hex(hex), "{name}: hex parity");
                        }
                        raw_payload
                    }
                    other => panic!("{name}: expected valid pasted body, got {other:?}"),
                }
            }
        } else if let Some(hex) = vector["hex"].as_str() {
            if expected_error.is_some() {
                error_count += 1;
            }
            decode_hex(hex)
        } else {
            panic!("{name}: vector had neither text nor hex");
        };

        if let Some(err_label) = expected_error {
            let expected_codec_err = if err_label == "newer revision" {
                MeshSeqCodecError::Unsupported
            } else {
                MeshSeqCodecError::Damaged
            };
            assert_eq!(
                decode_song(&payload),
                Err(expected_codec_err),
                "{name}: error classification ({err_label})"
            );
            assert_eq!(
                validate_payload(&payload),
                Err(expected_codec_err),
                "{name}: validate_payload ({err_label})"
            );
            continue;
        }

        valid_count += 1;
        let song = decode_song(&payload).unwrap_or_else(|e| panic!("{name}: decode failed: {e:?}"));
        let revision = payload[0] >> 4;
        assert_song_matches_vector(&song, revision, expect, name);

        let canonical_text = format!("{TEXT_PREFIX}{}", encode_base91(&payload));
        let summary = make_summary(&song, payload.len(), &canonical_text);
        assert_eq!(summary.canonical_text, canonical_text, "{name}: canonical");
        assert_eq!(
            summary.payload_byte_count as usize,
            payload.len(),
            "{name}: byte count"
        );
        assert!(summary.duration_seconds.is_finite(), "{name}: finite dur");
        assert!(
            (summary.duration_seconds - song.duration_seconds()).abs() < 1e-12,
            "{name}: duration"
        );
        assert_eq!(summary.is_playable, song.is_playable(), "{name}: playable");
        assert_eq!(summary.bpm, song.bpm, "{name}: bpm");
        assert_eq!(
            summary.meter_label,
            song.meter_display_string(),
            "{name}: meter_label"
        );
        assert_eq!(
            summary.voice_count as usize,
            song.voices.iter().filter(|v| !v.notes.is_empty()).count(),
            "{name}: voice_count"
        );
        assert_eq!(
            summary.has_drums,
            song.effective_drum_order().is_some(),
            "{name}: has_drums"
        );
        assert_eq!(
            summary.loop_by_default,
            song.loops_by_default(),
            "{name}: loop_by_default"
        );
        assert_eq!(summary.message, song.message, "{name}: summary message");
        assert_eq!(
            summary.waveform_bars_f32_le.len(),
            WAVEFORM_BAR_COUNT * 4,
            "{name}: 192 waveform bytes"
        );
        let bars = summary.decode_summary_bars();
        assert_eq!(bars.len(), WAVEFORM_BAR_COUNT, "{name}: 48 bars");
        assert!(
            bars.iter()
                .all(|&b| b.is_finite() && (0.0..=1.0).contains(&b)),
            "{name}: bars finite in 0..=1"
        );
        let has_audible_content = summary.voice_count > 0 || summary.has_drums;
        if has_audible_content {
            assert!(
                bars.iter().any(|&b| b > 0.0),
                "{name}: expected non-zero waveform bar"
            );
        }
    }

    assert_eq!(valid_count + error_count, 55);
    assert_eq!(valid_count, 41);
    assert_eq!(error_count, 14);
}

#[test]
fn rejects_over_limit_multi_bar_empty_drums_bad_revs_and_event_bombs() {
    let mut multi_bar_over_limit = vec![
        0x44, 0x00, 0x74, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x03, 0x00,
        0x1F, 0x07,
    ];
    assert_eq!(
        decode_song(&multi_bar_over_limit),
        Err(MeshSeqCodecError::Damaged)
    );
    assert!(validate_payload(&multi_bar_over_limit).is_err());

    multi_bar_over_limit[15] = 0x13;
    multi_bar_over_limit.pop();
    multi_bar_over_limit[13] = 0x02;
    let valid_multi = decode_song(&multi_bar_over_limit).unwrap();
    assert_eq!(valid_multi.drums.bars, 4);
    assert_eq!(valid_multi.pattern_steps(), 64);
    assert_eq!(valid_multi.total_steps(), 1280);

    let empty_drums = [0x44, 0x50, 0x04, 0x00];
    assert_eq!(decode_song(&empty_drums), Err(MeshSeqCodecError::Damaged));
    assert!(validate_payload(&empty_drums).is_err());

    let ext1_only_drums = [0x44, 0x50, 0x10, 0x01, 0x05, 0x01, 0x01, 0x01, 0x00, 0x20];
    let ext1_song = decode_song(&ext1_only_drums).unwrap();
    assert_eq!(ext1_song.total_steps(), 16);
    assert_eq!(ext1_song.drum_events(None).len(), 1);
    assert!(validate_payload(&ext1_only_drums).is_ok());

    let newer_rev = [0x54, 0x50, 0x01, 60, 4, 1, 0x08];
    let older_rev = [0x34, 0x50, 0x01, 60, 4, 1, 0x08];
    assert_eq!(decode_song(&newer_rev), Err(MeshSeqCodecError::Unsupported));
    assert_eq!(decode_song(&older_rev), Err(MeshSeqCodecError::Damaged));

    let mut bomb = vec![0x44, 0x50, 0x11];
    let mut single_voice = vec![60u8, 81, 61, 0x08];
    for _ in 0..20 {
        single_voice.extend_from_slice(&[0xF7, 0xFE, 0x00]);
    }
    bomb.extend_from_slice(&single_voice);
    let mut ext2 = vec![0xFFu8];
    for _ in 0..8 {
        ext2.extend_from_slice(&single_voice);
    }
    let ext2_len = ext2.len();
    bomb.push(2);
    if ext2_len < 128 {
        bomb.push(ext2_len as u8);
    } else {
        bomb.push(0x80 | (ext2_len as u8 & 0x7F));
        bomb.push((ext2_len >> 7) as u8);
    }
    bomb.extend_from_slice(&ext2);
    let title = b"bomb test";
    bomb.push(7);
    bomb.push(title.len() as u8);
    bomb.extend_from_slice(title);

    assert_eq!(
        decode_song_capped(&bomb, DEFAULT_SYNCHRONOUS_EVENT_CAP),
        Err(MeshSeqCodecError::Damaged)
    );
    assert!(validate_payload(&bomb).is_err());
    let canonical = format!("{TEXT_PREFIX}{}", encode_base91(&bomb));
    assert!(parse_pasted_summary(&canonical, None).is_none());
    assert!(inspect_pasted_mesh_seq(&canonical, None).is_none());
}

#[test]
fn waveform_loudness_and_summary_invariants() {
    let ranking_payload = [
        0x44, 0x50, 0x03, 36, 8, 3, 0x0F, 0x07, 0xEF, 36, 0, 3, 0x07, 0x0F, 0x07,
    ];
    let ranking_summary = make_summary(
        &decode_song(&ranking_payload).unwrap(),
        ranking_payload.len(),
        TEXT_PREFIX,
    );
    let bars = ranking_summary.decode_summary_bars();
    assert_eq!(bars.len(), WAVEFORM_BAR_COUNT);
    let low_sine = bars[0];
    let harmonic_bass = bars[16];
    let high_sine = bars[32];
    assert!(high_sine > harmonic_bass, "{high_sine} <= {harmonic_bass}");
    assert!(harmonic_bass > low_sine, "{harmonic_bass} <= {low_sine}");
    assert!(
        low_sine < high_sine * 0.35,
        "{low_sine} >= {}",
        high_sine * 0.35
    );

    let drum_payload = [0x44, 0x50, 0x04, 0x03, 0x01, 0x00, 0x00, 0x01];
    let drum_summary = make_summary(
        &decode_song(&drum_payload).unwrap(),
        drum_payload.len(),
        TEXT_PREFIX,
    );
    let drum_bars = drum_summary.decode_summary_bars();
    assert_eq!(drum_bars.len(), WAVEFORM_BAR_COUNT);
    assert!(
        drum_bars[24] > drum_bars[0],
        "{} <= {}",
        drum_bars[24],
        drum_bars[0]
    );

    let rest_only = [0x44, 0x50, 0x01, 60, 0x00, 0x02, 0x07, 0x07];
    let rest_summary = make_summary(
        &decode_song(&rest_only).unwrap(),
        rest_only.len(),
        TEXT_PREFIX,
    );
    assert!(rest_summary.is_playable);
    assert_eq!(
        rest_summary.decode_summary_bars(),
        vec![0.0; WAVEFORM_BAR_COUNT]
    );

    let note_then_rest = [0x44, 0x50, 0x01, 60, 81, 2, 0x08, 0x07];
    let tail_summary = make_summary(
        &decode_song(&note_then_rest).unwrap(),
        note_then_rest.len(),
        TEXT_PREFIX,
    );
    let tail_bars = tail_summary.decode_summary_bars();
    assert_eq!(tail_bars.first().copied(), Some(1.0));
    assert_eq!(tail_bars.last().copied(), Some(0.0));

    let short_loop = [0x44, 0x50, 0x81, 60, 81, 1, 0x08];
    let short_summary = make_summary(
        &decode_song(&short_loop).unwrap(),
        short_loop.len(),
        TEXT_PREFIX,
    );
    assert!(!short_summary.loop_by_default);
    assert!(short_summary.is_playable);

    let one_sec_loop = [0x44, 20, 0x81, 60, 81, 1, 0x0B];
    let one_sec_summary = make_summary(
        &decode_song(&one_sec_loop).unwrap(),
        one_sec_loop.len(),
        TEXT_PREFIX,
    );
    assert!((one_sec_summary.duration_seconds - 1.0).abs() < 1e-6);
    assert!(one_sec_summary.loop_by_default);

    let ext10 = [
        0x44, 0x50, 0x13, 60, 80, 2, 0x05, 0x0D, 64, 80, 2, 0x0D, 0x0D, 10, 5, 1, 35, 0, 50, 0x99,
        6, 2, 0x03, 0x00,
    ];
    let song = decode_song(&ext10).unwrap();
    assert_eq!(song.voice_groups, vec![vec![0, 1]]);
    assert_eq!(song.voices[0].fast_arp_ms, Some(35));
    assert_eq!(song.voices[1].fast_arp_ms, None);
    let (bus_gain, voice_share) = song.mix_factors();
    assert_eq!(bus_gain, 1.0);
    assert_eq!(voice_share, vec![1.0, 0.0]);
    let ext10_summary = make_summary(&song, ext10.len(), TEXT_PREFIX);
    assert!(ext10_summary.decode_summary_bars()[0] > 0.0);

    let repeated_ext10 = [0x44, 0x50, 0x11, 60, 81, 1, 0x08, 10, 0, 10, 2, 0, 35];
    assert_eq!(
        decode_song(&repeated_ext10),
        Err(MeshSeqCodecError::Damaged)
    );
}

#[test]
fn chat_scan_utf16_spans_prose_display_summary_and_text_cleaner() {
    let song1 = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"";
    let raw = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();

    assert_eq!(
        clean_mesh_seq_text(
            " \u{201C}sq1:\u{2026}#fKA\u{00A0}\u{200B}\n\u{FEFF}yc\u{02BA}\u{201D} "
        ),
        "\"sq1:...#fKAyc\"\""
    );
    assert_eq!(
        clean_mesh_seq_message("\u{FEFF}\u{00A0}\u{3000}".as_bytes()),
        None
    );
    assert_eq!(clean_mesh_seq_name("\u{FEFF}\u{200E}\u{001F}  "), "");
    let long_dirty = format!("  \u{202E}Alice   {}\u{00A0}", "B".repeat(40));
    let cleaned_name = clean_mesh_seq_name(&long_dirty);
    assert_eq!(cleaned_name.chars().count(), 32);
    assert!(cleaned_name.starts_with("Alice B"));
    let padded_before_max = format!("{}\u{00A0}BCDE", "A".repeat(39));
    assert_eq!(
        clean_mesh_seq_message(padded_before_max.as_bytes()).as_deref(),
        Some("A".repeat(39).as_str())
    );
    assert_eq!(trim_mesh_seq_text_edges("\u{200B}  hi \u{FEFF}"), "hi");

    for edge in [
        "sq1:",
        "check sq1:",
        "sq1:\u{200B}",
        "sq1:.",
        "sq1:!\u{200B}",
        "sq1:hello",
    ] {
        assert_eq!(
            prose_excluding_sequences(edge).as_deref(),
            Some(edge),
            "{edge}"
        );
        assert!(parse_chat_summaries(edge).is_none(), "{edge}");
        assert!(
            inspect_pasted_mesh_seq(edge, Some(MAXIMUM_INSPECTABLE_BODY_CHARS)).is_none(),
            "{edge}"
        );
        assert!(
            parse_pasted_summary(edge, Some(MAXIMUM_INSPECTABLE_BODY_CHARS)).is_none(),
            "{edge}"
        );
    }

    match parse_pasted_summary(
        &format!("\u{FEFF}{song1}\u{200B}"),
        Some(MAXIMUM_INSPECTABLE_BODY_CHARS),
    ) {
        Some(MeshSeqPastedSummary::Valid {
            canonical_text,
            raw_payload,
            summary,
        }) => {
            assert_eq!(canonical_text, song1);
            assert_eq!(raw_payload, raw);
            assert_eq!(summary.waveform_bars_f32_le.len(), WAVEFORM_BAR_COUNT * 4);
        }
        other => panic!("expected Valid pasted summary, got {other:?}"),
    }
    let giant = format!("{TEXT_PREFIX}{}", encode_base91(&[0x11; 300]));
    assert!(matches!(
        parse_pasted_summary(&giant, Some(MAXIMUM_INSPECTABLE_BODY_CHARS)),
        Some(MeshSeqPastedSummary::Oversized { .. })
    ));
    assert!(
        parse_pasted_summary(&format!("{song1}."), Some(MAXIMUM_INSPECTABLE_BODY_CHARS)).is_none()
    );

    let prefixed = format!("🎵 check {song1}! nice");
    let chat = parse_chat_summaries(&prefixed).unwrap();
    assert_eq!(chat.matches.len(), 1);
    assert_eq!(chat.prose_text, "🎵 check ! nice");
    assert_eq!(chat.matches[0].start_utf16, 9);
    assert_eq!(
        chat.matches[0].end_utf16,
        9 + song1.encode_utf16().count() as u32
    );
    assert_eq!(chat.matches[0].canonical_text, song1);
    assert_eq!(chat.matches[0].raw_payload, raw);
    assert_eq!(
        chat.matches[0].summary.waveform_bars_f32_le.len(),
        WAVEFORM_BAR_COUNT * 4
    );
    assert_eq!(
        prose_excluding_sequences(&prefixed).as_deref(),
        Some("🎵 check ! nice")
    );

    let punct_inv = format!("{song1}.\u{200B}");
    let punct_chat = parse_chat_summaries(&punct_inv).unwrap();
    assert_eq!(punct_chat.matches.len(), 1);
    assert_eq!(punct_chat.prose_text, "");
    assert_eq!(prose_excluding_sequences(&punct_inv), None);

    let zwj_emoji = format!("👨‍👩‍👧‍👦 ❤️‍🔥 🏳️‍🌈 {song1}");
    assert_eq!(
        prose_excluding_sequences(&zwj_emoji).as_deref(),
        Some("👨‍👩‍👧‍👦 ❤️‍🔥 🏳️‍🌈")
    );
    let indic_zwj = format!("क्\u{200D}ष {song1}");
    assert_eq!(
        prose_excluding_sequences(&indic_zwj).as_deref(),
        Some("क्\u{200D}ष")
    );
    let double_zwj = format!("👨\u{200D}\u{200D}👩 {song1}");
    assert_eq!(
        prose_excluding_sequences(&double_zwj).as_deref(),
        Some("👨👩")
    );
    let dangling_zwj = format!("listen \u{200D}{song1} now");
    assert_eq!(
        prose_excluding_sequences(&dangling_zwj).as_deref(),
        Some("listen now")
    );
    let trailing_punct_zwj = format!("listen {song1}!\u{200D} now");
    assert_eq!(
        prose_excluding_sequences(&trailing_punct_zwj).as_deref(),
        Some("listen ! now")
    );
    let only_zwj = format!("\u{200D}{song1} \u{200D}");
    assert_eq!(prose_excluding_sequences(&only_zwj), None);
    assert_eq!(
        prose_excluding_sequences(&format!("a\u{200B}\u{200D}b a\u{200D}\u{200B}b {song1}"))
            .as_deref(),
        Some("ab ab")
    );
    assert_eq!(
        prose_excluding_sequences(&format!("a\n\u{200D}b\u{200D}\nc {song1}")).as_deref(),
        Some("a\nb\nc")
    );

    let mut titled_raw = raw.clone();
    titled_raw[2] |= 0x10;
    let title_bytes = b"Traveler";
    titled_raw.push(7);
    titled_raw.push(title_bytes.len() as u8);
    titled_raw.extend_from_slice(title_bytes);
    let titled_song = format!("{TEXT_PREFIX}{}", encode_base91(&titled_raw));

    assert_eq!(
        fast_display_summary_text(&format!("listen {song1}"), "Music sequence").as_deref(),
        Some("listen ♪ Music sequence")
    );
    assert_eq!(
        fast_display_summary_text(&format!("listen {song1}"), "♪").as_deref(),
        Some("listen ♪")
    );
    assert_eq!(
        fast_display_summary_text(&format!("listen {titled_song}"), "Music sequence").as_deref(),
        Some("listen ♪ Traveler")
    );
    assert_eq!(
        fast_display_summary_text(&format!("{song1} {titled_song}"), "Music sequence").as_deref(),
        Some("♪ Music sequence ♪ Traveler")
    );
    assert_eq!(
        fast_display_summary_text(song1, "Music sequence").as_deref(),
        Some("Music sequence")
    );
    assert_eq!(
        fast_display_summary_text(&titled_song, "Music sequence").as_deref(),
        Some("♪ Traveler")
    );
    assert_eq!(
        fast_display_summary_text("plain text", "Music sequence"),
        None
    );

    assert_eq!(
        parse_channel_mesh_seq(&format!("  {song1}  ")),
        Some((song1.to_owned(), raw.clone()))
    );
    assert_eq!(parse_channel_mesh_seq(song1).map(|(_, p)| p), Some(raw));
    let df = mesh_seq_data_field(song1, "Alice", 1_700_000_000).unwrap();
    assert_eq!(df[0], 5);
    assert_eq!(&df[1..6], b"Alice");
    assert_eq!(df[6], 0x44);
}

fn playable_body(message_bytes: usize) -> Vec<u8> {
    let mut body = vec![0x44, 0x50, 0x11, 60, 81, 1, 0x08, 0x07];
    if message_bytes < 128 {
        body.push(message_bytes as u8);
    } else {
        body.push(0x80 | (message_bytes & 0x7F) as u8);
        body.push((message_bytes >> 7) as u8);
    }
    body.extend(std::iter::repeat_n(b'x', message_bytes));
    body
}

#[test]
fn inspect_pasted_and_channel_draft_evaluate_165_and_139_budgets() {
    let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"";
    let raw_ringtone = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();

    assert_eq!(
        inspect_pasted_mesh_seq(
            &format!("\u{FEFF}{ringtone}\u{200B}"),
            Some(MAXIMUM_INSPECTABLE_BODY_CHARS)
        ),
        Some(MeshSeqPastedBody::Valid {
            canonical_text: ringtone.to_owned(),
            raw_payload: raw_ringtone,
        })
    );
    assert_eq!(
        inspect_pasted_mesh_seq("sq1:AAAA", Some(MAXIMUM_INSPECTABLE_BODY_CHARS)),
        None
    );
    assert_eq!(
        inspect_pasted_mesh_seq("plain text", Some(MAXIMUM_INSPECTABLE_BODY_CHARS)),
        None
    );
    let giant = format!("{TEXT_PREFIX}{}", encode_base91(&[0x11; 300]));
    assert!(matches!(
        inspect_pasted_mesh_seq(&giant, Some(MAXIMUM_INSPECTABLE_BODY_CHARS)),
        Some(MeshSeqPastedBody::Oversized { .. })
    ));

    let datagram = evaluate_channel_draft(ringtone, 5, Some(true), None).unwrap();
    assert!(datagram.is_sendable());
    assert!(!datagram.is_over_limit());
    match datagram {
        MeshSeqChannelDraft::Datagram {
            summary,
            byte_count,
            max_bytes,
        } => {
            assert_eq!(max_bytes, MAXIMUM_CHANNEL_DATA_BYTES as u32);
            assert!(byte_count <= max_bytes);
            assert!(summary.is_playable);
        }
        other => panic!("expected Datagram, got {other:?}"),
    }

    let group_text = evaluate_channel_draft(ringtone, 5, Some(false), None).unwrap();
    assert!(group_text.is_sendable());
    assert!(!group_text.is_over_limit());
    match group_text {
        MeshSeqChannelDraft::GroupText {
            byte_count,
            max_bytes,
            ..
        } => {
            assert_eq!(max_bytes, max_composed_channel_text_bytes(5) as u32);
            assert_eq!(max_bytes, 132);
            assert_eq!(byte_count, ringtone.len() as u32);
        }
        other => panic!("expected GroupText, got {other:?}"),
    }

    let clamped_group = evaluate_channel_draft(ringtone, 40, Some(false), None).unwrap();
    assert!(matches!(
        clamped_group,
        MeshSeqChannelDraft::GroupText { max_bytes: 106, .. }
    ));

    let mut big_payload = vec![0x44, 0x50, 0x01, 60, 4, 118];
    big_payload.extend(std::iter::repeat_n(0x0B, 118));
    let big_text = format!("{TEXT_PREFIX}{}", encode_base91(&big_payload));
    assert!(big_text.len() > max_composed_channel_text_bytes(5));
    let legacy_needs_fw = evaluate_channel_draft(&big_text, 5, Some(false), None).unwrap();
    assert!(!legacy_needs_fw.is_sendable());
    assert!(!legacy_needs_fw.is_over_limit());
    assert!(matches!(
        legacy_needs_fw,
        MeshSeqChannelDraft::RequiresChannelDataFirmware { summary: Some(_) }
    ));

    let sender_name = "救援隊";
    let sender_bytes = sender_name.len() as u32;
    let text_165 = format!("{TEXT_PREFIX}{}", encode_base91(&playable_body(140)));
    let exact = evaluate_channel_draft(&text_165, sender_bytes, Some(true), None).unwrap();
    assert!(exact.is_sendable());
    assert!(!exact.is_over_limit());
    assert!(matches!(
        exact,
        MeshSeqChannelDraft::Datagram {
            byte_count: 165,
            max_bytes: 165,
            ..
        }
    ));

    let nil_fw = evaluate_channel_draft(&text_165, sender_bytes, None, None).unwrap();
    assert!(nil_fw.is_sendable());
    assert!(matches!(
        nil_fw,
        MeshSeqChannelDraft::Datagram {
            byte_count: 165,
            max_bytes: 165,
            ..
        }
    ));

    let text_166 = format!("{TEXT_PREFIX}{}", encode_base91(&playable_body(141)));
    let over = evaluate_channel_draft(&text_166, sender_bytes, Some(true), None).unwrap();
    assert!(!over.is_sendable());
    assert!(over.is_over_limit());
    assert!(matches!(
        over,
        MeshSeqChannelDraft::Datagram {
            byte_count: 166,
            max_bytes: 165,
            ..
        }
    ));

    let legacy_over = evaluate_channel_draft(&text_166, sender_bytes, Some(false), None).unwrap();
    assert!(matches!(
        legacy_over,
        MeshSeqChannelDraft::RequiresChannelDataFirmware { summary: Some(_) }
    ));

    let dirty_sender = "A".repeat(40);
    let cleaned_fit = format!("{TEXT_PREFIX}{}", encode_base91(&playable_body(112)));
    let dirty_draft = evaluate_channel_draft(
        &cleaned_fit,
        dirty_sender.len() as u32,
        Some(true),
        Some(&dirty_sender),
    )
    .unwrap();
    assert!(dirty_draft.is_sendable());

    let oversized = evaluate_channel_draft(&giant, 5, Some(true), None).unwrap();
    assert!(!oversized.is_sendable());
    assert!(oversized.is_over_limit());
    assert!(matches!(
        oversized,
        MeshSeqChannelDraft::Oversized {
            byte_count,
            max_bytes: 165,
        } if byte_count > 165
    ));

    for non_mesh_seq in [
        "plain text",
        "sq1: check this out!",
        "sq1:invalid\\",
        "sq1:invalid!",
        "sq1:hello",
        &format!("{ringtone}."),
        &format!("sq1:{}", "\\".repeat(2000)),
    ] {
        assert_eq!(
            evaluate_channel_draft(non_mesh_seq, 5, Some(true), None),
            None,
            "{non_mesh_seq}"
        );
    }
}
