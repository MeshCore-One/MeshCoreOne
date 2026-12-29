#![forbid(unsafe_code)]

use std::f64::consts::TAU;
use std::sync::Arc;
use std::time::{Duration, Instant};

use mc1_codecs::media::encode_base91;
use mc1_codecs::meshseq::dsp::{Biquad, BiquadKind, WaveTableBank};
use mc1_codecs::meshseq::tables::{
    INSTRUMENT_COUNT, InstrumentRecipe, SynthConstants, Waveform, instrument_level,
    instrument_recipe,
};
use mc1_codecs::meshseq::{
    MeshSeqDrumPattern, MeshSeqDrums, MeshSeqNote, MeshSeqPastedBody, MeshSeqSong, MeshSeqVoice,
    PreparedSynthPlan, RenderPlan, SynthStream, TEXT_PREFIX, WAVEFORM_BAR_COUNT, WaveformLoudness,
    build_waveform_bars, decode_song, inspect_pasted_mesh_seq, parse_pasted_summary,
};
use serde_json::Value;

fn decode_text(text: &str) -> MeshSeqSong {
    let MeshSeqPastedBody::Valid { raw_payload, .. } = inspect_pasted_mesh_seq(text, None).unwrap()
    else {
        panic!("expected valid sq1 text");
    };
    decode_song(&raw_payload).unwrap()
}

fn empty_song(steps_per_quarter: u8, bpm: u16) -> MeshSeqSong {
    MeshSeqSong {
        steps_per_quarter,
        bpm,
        custom_bar_steps: None,
        has_loop_flag: false,
        pickup_steps: None,
        swing_amount: 0,
        swing_sixteenths: false,
        message: None,
        voices: Vec::new(),
        voice_groups: Vec::new(),
        drums: MeshSeqDrums::with_bars(2),
    }
}

fn render_reference(song: MeshSeqSong, sample_rate: f64, seconds: f64, looping: bool) -> Vec<f32> {
    let mut stream = SynthStream::new(
        Arc::new(RenderPlan::new(song)),
        sample_rate,
        looping,
        1.0,
        false,
        0.0,
        None,
    );
    let target = (seconds * sample_rate).ceil() as usize;
    let mut output = Vec::with_capacity(target);
    while output.len() < target && !stream.is_finished() {
        let frames = 8192.min(target - output.len());
        let Some(chunk) = stream.render_next_chunk(frames) else {
            break;
        };
        output.extend_from_slice(&chunk);
    }
    output.resize(target, 0.0);
    output
}

#[test]
fn ringtone_demo_renders_finite_non_silent_audio_within_clipping_ceiling() {
    let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"";
    let prepared = PreparedSynthPlan::prepare_from_text(ringtone, || false).unwrap();
    assert!(prepared.plan.is_playable());
    assert!(prepared.trim_gain > 0.0 && prepared.trim_gain <= 1.0);

    let mut stream = SynthStream::new(
        prepared.plan,
        SynthConstants::DEFAULT_SAMPLE_RATE,
        false,
        prepared.trim_gain,
        true,
        0.0,
        None,
    );
    let mut chunk_count = 0usize;
    let mut max_abs = 0.0_f32;
    let mut sum_squares = 0.0_f64;
    let mut all_finite = true;

    while let Some(chunk) = stream.render_next_chunk(44_100) {
        chunk_count += 1;
        for sample in chunk {
            if !sample.is_finite() {
                all_finite = false;
            }
            max_abs = max_abs.max(sample.abs());
            sum_squares += f64::from(sample) * f64::from(sample);
        }
        if chunk_count > 20 {
            break;
        }
    }

    assert!(all_finite);
    assert!(chunk_count > 0);
    assert!(sum_squares > 0.01);
    assert!(max_abs <= 0.9201);
}

#[test]
fn all_128_gm_instruments_and_all_8_drums_produce_finite_non_silent_samples() {
    for instrument in 0..INSTRUMENT_COUNT {
        let mut song = empty_song(4, 120);
        let mut voice = MeshSeqVoice::new(60, instrument as u8);
        voice.notes.push(MeshSeqNote {
            start_step: 0,
            length_steps: 4,
            pitch: 60,
        });
        song.voices.push(voice);

        let mut stream = SynthStream::new(
            Arc::new(RenderPlan::new(song)),
            SynthConstants::DEFAULT_SAMPLE_RATE,
            false,
            1.0,
            true,
            0.0,
            None,
        );
        let chunk = stream.render_next_chunk(2205).unwrap_or_default();
        assert!(
            !chunk.is_empty(),
            "Instrument {instrument} produced empty chunk"
        );
        assert!(
            chunk.iter().all(|s| s.is_finite()),
            "Instrument {instrument} produced non-finite sample"
        );
        let peak = chunk.iter().fold(0.0_f32, |acc, &s| acc.max(s.abs()));
        assert!(peak > 1e-4, "Instrument {instrument} was silent");
    }

    for drum_sound in 0..MeshSeqDrumPattern::SOUND_COUNT {
        let mut pattern = MeshSeqDrumPattern::default();
        pattern.hits_by_sound[drum_sound].push(0);
        let mut song = empty_song(4, 120);
        song.drums = MeshSeqDrums {
            bars: 1,
            patterns: vec![pattern],
            soft_patterns: vec![MeshSeqDrumPattern::default()],
            order: Vec::new(),
            level: None,
        };

        let mut stream = SynthStream::new(
            Arc::new(RenderPlan::new(song)),
            SynthConstants::DEFAULT_SAMPLE_RATE,
            false,
            1.0,
            true,
            0.0,
            None,
        );
        let chunk = stream.render_next_chunk(2205).unwrap_or_default();
        assert!(!chunk.is_empty(), "Drum {drum_sound} produced empty chunk");
        assert!(
            chunk.iter().all(|s| s.is_finite()),
            "Drum {drum_sound} produced non-finite sample"
        );
        let peak = chunk.iter().fold(0.0_f32, |acc, &s| acc.max(s.abs()));
        assert!(peak > 1e-4, "Drum {drum_sound} was silent");
    }
}

#[test]
fn chunked_streaming_matches_single_pass_across_chunk_and_loop_boundaries() {
    let mut song = empty_song(4, 120);
    let mut voice = MeshSeqVoice::new(48, 102);
    voice.notes.push(MeshSeqNote {
        start_step: 0,
        length_steps: 8,
        pitch: 60,
    });
    song.voices.push(voice);
    let plan = Arc::new(RenderPlan::new(song));

    let mut one_shot = SynthStream::new(
        Arc::clone(&plan),
        SynthConstants::DEFAULT_SAMPLE_RATE,
        true,
        0.8,
        true,
        0.0,
        None,
    );
    let continuous = one_shot.render_next_chunk(88_200).unwrap_or_default();

    let mut chunked = SynthStream::new(
        plan,
        SynthConstants::DEFAULT_SAMPLE_RATE,
        true,
        0.8,
        true,
        0.0,
        None,
    );
    let part_a = chunked.render_next_chunk(44_100).unwrap_or_default();
    let part_b = chunked.render_next_chunk(44_100).unwrap_or_default();
    let mut combined = Vec::with_capacity(part_a.len() + part_b.len());
    combined.extend_from_slice(&part_a);
    combined.extend_from_slice(&part_b);

    assert_eq!(continuous.len(), combined.len());
    let max_diff = continuous
        .iter()
        .zip(combined.iter())
        .fold(0.0_f32, |acc, (&a, &b)| acc.max((a - b).abs()));
    assert!(max_diff < 1e-6);
}

#[test]
fn chunked_drum_streaming_matches_single_pass_across_pickup_and_high_swing() {
    struct DrumChunkCase {
        spq: u8,
        bpm: u16,
        pickup: u8,
        swing: u8,
        hit_steps: &'static [usize],
        sample_rate: f64,
        chunk_frames: usize,
    }

    let cases = [
        DrumChunkCase {
            spq: 14,
            bpm: 81,
            pickup: 7,
            swing: 100,
            hit_steps: &[21],
            sample_rate: 44_100.0,
            chunk_frames: 44_100,
        },
        DrumChunkCase {
            spq: 14,
            bpm: 81,
            pickup: 7,
            swing: 100,
            hit_steps: &[21],
            sample_rate: 16_000.0,
            chunk_frames: 16_000,
        },
        DrumChunkCase {
            spq: 14,
            bpm: 81,
            pickup: 7,
            swing: 100,
            hit_steps: &[0, 7, 14, 21, 28, 35],
            sample_rate: 16_000.0,
            chunk_frames: 16_000,
        },
        DrumChunkCase {
            spq: 14,
            bpm: 120,
            pickup: 3,
            swing: 90,
            hit_steps: &[0, 5, 13, 21, 27, 41],
            sample_rate: 16_000.0,
            chunk_frames: 8_000,
        },
        DrumChunkCase {
            spq: 10,
            bpm: 95,
            pickup: 5,
            swing: 100,
            hit_steps: &[0, 5, 10, 15, 20, 25],
            sample_rate: 16_000.0,
            chunk_frames: 4_000,
        },
        DrumChunkCase {
            spq: 8,
            bpm: 130,
            pickup: 2,
            swing: 100,
            hit_steps: &[0, 4, 8, 12, 16, 20],
            sample_rate: 16_000.0,
            chunk_frames: 5_333,
        },
        DrumChunkCase {
            spq: 4,
            bpm: 120,
            pickup: 1,
            swing: 85,
            hit_steps: &[0, 2, 4, 6, 8, 10],
            sample_rate: 16_000.0,
            chunk_frames: 3_200,
        },
    ];

    for case in cases {
        let mut pattern = MeshSeqDrumPattern::default();
        pattern.hits_by_sound[0] = case.hit_steps.to_vec();
        pattern.hits_by_sound[1] = case.hit_steps.iter().copied().filter(|&s| s > 0).collect();

        let mut song = empty_song(case.spq, case.bpm);
        song.pickup_steps = Some(case.pickup);
        song.swing_amount = case.swing;
        song.drums = MeshSeqDrums {
            bars: 2,
            patterns: vec![pattern],
            soft_patterns: vec![MeshSeqDrumPattern::default()],
            order: Vec::new(),
            level: None,
        };
        let plan = Arc::new(RenderPlan::new(song));
        let total_frames = case.chunk_frames * 3;

        let mut one_shot = SynthStream::new(
            Arc::clone(&plan),
            case.sample_rate,
            true,
            1.0,
            true,
            0.0,
            None,
        );
        let continuous = one_shot.render_next_chunk(total_frames).unwrap_or_default();

        let mut chunked = SynthStream::new(plan, case.sample_rate, true, 1.0, true, 0.0, None);
        let mut combined = Vec::with_capacity(total_frames);
        let mut first_chunk_peak = 0.0_f32;
        for chunk_index in 0..3 {
            let chunk = chunked
                .render_next_chunk(case.chunk_frames)
                .unwrap_or_default();
            if chunk_index == 0 {
                first_chunk_peak = chunk.iter().fold(0.0_f32, |acc, &s| acc.max(s.abs()));
            }
            combined.extend_from_slice(&chunk);
        }

        assert_eq!(continuous.len(), total_frames);
        assert_eq!(
            combined, continuous,
            "spq={} pickup={}",
            case.spq, case.pickup
        );
        assert!(first_chunk_peak > 1e-4, "spq={}", case.spq);
    }
}

#[test]
fn dense_10_voice_and_8_drum_fast_sequence_stays_within_polyphony_cap() {
    let mut voices = Vec::new();
    for v in 0..MeshSeqSong::MAX_VOICES {
        let mut voice = MeshSeqVoice::new(48, (v * 11) as u8);
        voice.notes = (0..64)
            .map(|step| MeshSeqNote {
                start_step: step,
                length_steps: 8,
                pitch: (48 + (v * 3 + step) % 24) as u8,
            })
            .collect();
        voices.push(voice);
    }
    let full_pattern: Vec<usize> = (0..64).collect();
    let pattern = MeshSeqDrumPattern {
        hits_by_sound: std::array::from_fn(|_| full_pattern.clone()),
    };
    let mut song = empty_song(15, 295);
    song.voices = voices;
    song.drums = MeshSeqDrums {
        bars: 1,
        patterns: vec![pattern],
        soft_patterns: vec![MeshSeqDrumPattern::default()],
        order: Vec::new(),
        level: None,
    };

    let plan = Arc::new(RenderPlan::new(song));
    let headroom = plan.estimate_headroom_gain_default();
    assert!(headroom < 1.0 && headroom > 0.0);

    let mut stream = SynthStream::new(plan, 16_000.0, true, headroom, true, 0.0, None);
    let chunk = stream.render_next_chunk(8_000).unwrap_or_default();

    assert_eq!(chunk.len(), 8_000);
    assert!(stream.active_voice_count() <= SynthConstants::MAX_ACTIVE_VOICES);
    assert!(stream.active_drum_count() <= SynthConstants::MAX_ACTIVE_DRUMS);
    assert!(chunk.iter().all(|&s| s.is_finite() && s.abs() <= 0.9201));
}

#[test]
fn zero_duration_song_returns_none_without_nan_or_hang() {
    let song = empty_song(4, 120);
    let plan = Arc::new(RenderPlan::new(song));
    assert!(!plan.is_playable());
    assert_eq!(plan.estimate_headroom_gain_default(), 1.0);

    let mut stream = SynthStream::new(
        plan,
        SynthConstants::DEFAULT_SAMPLE_RATE,
        false,
        1.0,
        true,
        0.0,
        None,
    );
    assert!(stream.is_finished());
    assert!(stream.render_next_chunk(44_100).is_none());
}

#[test]
fn melodic_chunk_size_invariance_at_85_and_136_bpm() {
    let sample_rate = SynthConstants::DEFAULT_SAMPLE_RATE;
    let total_frames = 44_100 * 3;

    for (bpm, boundary_step) in [(85_u16, 5_usize), (136_u16, 4_usize)] {
        let mut song = empty_song(4, bpm);
        let mut voice = MeshSeqVoice::new(60, 0);
        voice.notes = (0..32)
            .map(|step| MeshSeqNote {
                start_step: step,
                length_steps: 1,
                pitch: 60 + (step % 12) as u8,
            })
            .collect();
        song.voices.push(voice);

        let plan = Arc::new(RenderPlan::new(song));
        let boundary_note = &plan.notes[boundary_step];
        let boundary_sample = (boundary_note.start_seconds * sample_rate).round() as usize;
        assert_eq!(
            boundary_sample % 1_024,
            0,
            "expected bpm={bpm} step={boundary_step} to quantize onto a 1024-frame boundary"
        );
        assert!(
            boundary_note.start_seconds * sample_rate < boundary_sample as f64,
            "expected bpm={bpm} step={boundary_step} to round up onto chunk start"
        );

        let mut large_stream =
            SynthStream::new(Arc::clone(&plan), sample_rate, true, 1.0, true, 0.0, None);
        let mut large_out = Vec::with_capacity(total_frames);
        while large_out.len() < total_frames {
            let frames = 44_100.min(total_frames - large_out.len());
            let chunk = large_stream.render_next_chunk(frames).unwrap();
            large_out.extend_from_slice(&chunk);
        }

        let mut small_stream = SynthStream::new(plan, sample_rate, true, 1.0, true, 0.0, None);
        let mut small_out = Vec::with_capacity(total_frames);
        while small_out.len() < total_frames {
            let frames = 1_024.min(total_frames - small_out.len());
            let chunk = small_stream.render_next_chunk(frames).unwrap();
            small_out.extend_from_slice(&chunk);
        }

        let post_boundary_peak = small_out[boundary_sample..boundary_sample + 256]
            .iter()
            .fold(0.0_f32, |acc, &s| acc.max(s.abs()));
        assert!(
            post_boundary_peak > 1e-3,
            "expected non-silent boundary note at bpm={bpm}"
        );
        assert_eq!(
            small_out, large_out,
            "1024-frame and 44100-frame streams diverged at bpm={bpm}"
        );
    }
}

#[test]
fn mid_stream_unloop_on_pass_one_and_two_completes_pass_with_smooth_tail_fade() {
    let sample_rate = 16_000.0;
    let pad_instrument = (0..INSTRUMENT_COUNT)
        .find(|&idx| instrument_recipe(idx).release >= 0.8)
        .expect("expected long-release instrument") as u8;

    let mut song = empty_song(4, 120);
    song.custom_bar_steps = Some(8);
    song.drums = MeshSeqDrums::with_bars(1);
    let mut voice = MeshSeqVoice::new(60, pad_instrument);
    voice.notes.push(MeshSeqNote {
        start_step: 0,
        length_steps: 2,
        pitch: 60,
    });
    voice.notes.push(MeshSeqNote {
        start_step: 6,
        length_steps: 2,
        pitch: 72,
    });
    song.voices.push(voice);

    let plan = Arc::new(RenderPlan::new(song));
    assert!((plan.pass_duration_seconds - 1.0).abs() < 1e-9);

    let pass_samples = (plan.pass_duration_seconds * sample_rate).round() as usize;
    let tail_extension =
        (SynthConstants::MAX_TAIL_EXTENSION_SECONDS * sample_rate).round() as usize;
    let tail_fade_frames =
        ((SynthConstants::TAIL_FADE_SECONDS * sample_rate).round() as usize).max(1);

    let ref_total = pass_samples * 5;
    let mut reference_stream =
        SynthStream::new(Arc::clone(&plan), sample_rate, true, 1.0, true, 0.0, None);
    let reference = reference_stream.render_next_chunk(ref_total).unwrap();

    for unloop_pass in [1_usize, 2_usize] {
        let mut stream =
            SynthStream::new(Arc::clone(&plan), sample_rate, true, 1.0, true, 0.0, None);
        let unloop_at = unloop_pass * pass_samples + pass_samples / 2;
        let mut prefix = Vec::with_capacity(unloop_at);
        while prefix.len() < unloop_at {
            let frames = 1_024.min(unloop_at - prefix.len());
            prefix.extend_from_slice(&stream.render_next_chunk(frames).unwrap());
        }
        assert!(!stream.is_finished());

        stream.set_looping(false);
        let mut remainder = Vec::new();
        while let Some(chunk) = stream.render_next_chunk(1_024) {
            remainder.extend_from_slice(&chunk);
            assert!(
                remainder.len() <= pass_samples * 4,
                "stream failed to finish"
            );
        }
        assert!(stream.is_finished());

        let expected_end = (unloop_pass + 1) * pass_samples + tail_extension;
        assert_eq!(
            stream.rendered_frames(),
            expected_end as i64,
            "unloop on pass {unloop_pass} should finish active pass plus full tail"
        );

        let remaining_in_pass = pass_samples / 2;
        assert_eq!(
            &remainder[..remaining_in_pass],
            &reference[unloop_at..unloop_at + remaining_in_pass],
            "remaining notes in pass {unloop_pass} must not be dropped"
        );

        let next_pass_offset = remaining_in_pass + 256;
        let ref_next_pass = unloop_at + next_pass_offset;
        assert_ne!(
            &remainder[next_pass_offset..next_pass_offset + 512],
            &reference[ref_next_pass..ref_next_pass + 512],
            "next pass after unloop_pass={unloop_pass} must not trigger"
        );

        let pre_fade_start = remainder.len() - tail_fade_frames - 128;
        let pre_fade_peak = remainder[pre_fade_start..remainder.len() - tail_fade_frames]
            .iter()
            .fold(0.0_f32, |acc, &s| acc.max(s.abs()));
        assert!(
            pre_fade_peak > 1e-4,
            "expected active release tail before 5ms fade on pass {unloop_pass}"
        );
        assert!(
            remainder.last().copied().unwrap().abs() < 1e-6,
            "expected 5ms tail fade to end smoothly at zero on pass {unloop_pass}"
        );
    }

    let mut reenable_stream = SynthStream::new(plan, sample_rate, true, 1.0, true, 0.0, None);
    let first_unloop_at = pass_samples + pass_samples / 2;
    let mut rendered = Vec::new();
    while rendered.len() < first_unloop_at {
        let frames = 1_024.min(first_unloop_at - rendered.len());
        rendered.extend_from_slice(&reenable_stream.render_next_chunk(frames).unwrap());
    }
    reenable_stream.set_looping(false);
    rendered.extend_from_slice(&reenable_stream.render_next_chunk(1_024).unwrap());
    assert!(!reenable_stream.is_finished());

    reenable_stream.set_looping(true);
    let target_after_reenable = pass_samples * 3 + pass_samples / 2;
    while rendered.len() < target_after_reenable {
        let frames = 1_024.min(target_after_reenable - rendered.len());
        rendered.extend_from_slice(&reenable_stream.render_next_chunk(frames).unwrap());
    }
    assert!(!reenable_stream.is_finished());
    assert_eq!(rendered, reference[..target_after_reenable]);

    reenable_stream.set_looping(false);
    while reenable_stream.render_next_chunk(1_024).is_some() {}
    assert!(reenable_stream.is_finished());
    assert_eq!(
        reenable_stream.rendered_frames(),
        (4 * pass_samples + tail_extension) as i64
    );
}

#[test]
fn repeat_code_recipes_55_loudness_is_bit_identical_and_fast() {
    let mut payload = Vec::with_capacity(109);
    payload.push((4 << 4) | 15);
    payload.push(255);
    payload.push(0x01);
    payload.push(0);
    payload.push(55);
    payload.push(103);
    payload.push(0x08);
    for _ in 0..34 {
        payload.push(0xF7);
        payload.push(0xFE);
        payload.push(0x00);
    }
    assert_eq!(payload.len(), 109);

    let canonical = format!("{TEXT_PREFIX}{}", encode_base91(&payload));
    assert_eq!(canonical.len(), 137);

    let song = decode_song(&payload).unwrap();
    assert_eq!(song.voices[0].instrument, 55);
    assert_eq!(song.voices[0].notes.len(), 17_443);

    let start = Instant::now();
    let parsed = parse_pasted_summary(&canonical, None).expect("expected valid summary");
    let elapsed = start.elapsed();
    assert!(
        elapsed < Duration::from_millis(50),
        "137-char RECIPES[55] REPEAT_CODE loudness took {elapsed:?}"
    );

    let bars = build_waveform_bars(&song, WAVEFORM_BAR_COUNT);
    assert_eq!(bars.len(), WAVEFORM_BAR_COUNT);
    assert!(bars.iter().all(|&b| b.is_finite() && b > 0.5));
    if let mc1_codecs::meshseq::MeshSeqPastedSummary::Valid { summary, .. } = parsed {
        assert_eq!(summary.decode_summary_bars(), bars);
    } else {
        panic!("expected valid pasted summary");
    }

    let recipe = instrument_recipe(55);
    let step_seconds = song.step_duration_seconds();
    let total_swung = song.swung_step(song.total_steps()) - song.swung_step(0);
    let bucket_steps = total_swung / (WAVEFORM_BAR_COUNT as f64);
    let (bus_gain, voice_shares) = song.mix_factors();
    let voice_gain = bus_gain
        * voice_shares[0]
        * MeshSeqSong::level_gain(song.voices[0].level)
        * f64::from(instrument_level(55));
    let sustain = f64::from(recipe.sustain).min(0.35);
    let decay_steps = f64::from(recipe.decay).max(0.08) * 0.45 / step_seconds;
    let onset_weight = WaveformLoudness::amplitude_weight(55, 0, true);
    let body_weight = WaveformLoudness::amplitude_weight(55, 0, false);

    let mut power = vec![0.0_f64; WAVEFORM_BAR_COUNT];
    let max_bucket = (WAVEFORM_BAR_COUNT - 1) as f64;
    for note in &song.voices[0].notes {
        let note_start = song.swung_step(note.start_step);
        let note_end = song.swung_step(note.start_step + note.length_steps);
        let first_bucket = (note_start / bucket_steps).floor().clamp(0.0, max_bucket) as usize;
        let last_bucket = ((note_end - 0.0001).max(note_start) / bucket_steps)
            .floor()
            .clamp(first_bucket as f64, max_bucket) as usize;
        for (bucket, slot) in power
            .iter_mut()
            .enumerate()
            .take(last_bucket + 1)
            .skip(first_bucket)
        {
            let overlap_start = ((bucket as f64) * bucket_steps).max(note_start);
            let overlap_end = (((bucket + 1) as f64) * bucket_steps).min(note_end);
            let overlap = (overlap_end - overlap_start).max(0.0) / bucket_steps;
            if overlap <= 0.0 {
                continue;
            }
            let is_onset = bucket == first_bucket;
            let elapsed_steps = ((overlap_start + overlap_end) * 0.5 - note_start).max(0.0);
            let adsr = sustain + (1.0 - sustain) * (-elapsed_steps / decay_steps).exp();
            let envelope = if is_onset { 1.0 } else { 0.55 * adsr };
            let spectral = if is_onset { onset_weight } else { body_weight };
            let amp = voice_gain * spectral * envelope;
            *slot += amp * amp * overlap;
        }
    }
    let energies: Vec<f64> = power.into_iter().map(f64::sqrt).collect();
    let max_energy = energies.iter().copied().fold(0.0_f64, f64::max);
    let expected: Vec<f32> = energies
        .into_iter()
        .map(|e| ((e / max_energy) as f32).clamp(0.0, 1.0))
        .collect();
    for (idx, (&actual, &exp)) in bars.iter().zip(expected.iter()).enumerate() {
        assert_eq!(
            actual.to_bits(),
            exp.to_bits(),
            "waveform bar {idx} differed after pitch-weight caching"
        );
    }
}

#[test]
fn extension_10_fast_arp_collapses_group_suppresses_glide_and_renders_distinct_audio() {
    let song = decode_text("sq1:*t#BM5X/?*YhdzTc*TsaYJu_itcEuC?B=O,+<VPB{t!#)@^K#FVBDH9FvD");
    let mut glide_song = song.clone();
    for voice in &mut glide_song.voices[1..=3] {
        voice.glide = true;
    }

    let plan = RenderPlan::new(glide_song);
    let voice1_count = song.voices[0].notes.len();
    assert_eq!(plan.notes.len(), voice1_count + 6);
    let arp_notes: Vec<_> = plan.notes.iter().filter(|n| n.fast_arp.is_some()).collect();
    assert_eq!(arp_notes.len(), 6);
    assert!(arp_notes.iter().all(|n| {
        n.from_pitch.is_none() && n.fast_arp.as_ref().is_some_and(|a| a.step_seconds == 0.02)
    }));

    let mut fast_stream = SynthStream::new(
        Arc::new(RenderPlan::new(song.clone())),
        SynthConstants::DEFAULT_SAMPLE_RATE,
        false,
        1.0,
        true,
        0.0,
        None,
    );
    let fast_chunk = fast_stream.render_next_chunk(22_050).unwrap_or_default();
    assert_eq!(fast_chunk.len(), 22_050);
    assert!(fast_chunk.iter().any(|&s| s.abs() > 1e-4));
    assert!(
        fast_chunk
            .iter()
            .all(|&s| s.is_finite() && s.abs() <= 0.9201)
    );

    let mut chord_song = song.clone();
    chord_song.voices[1].fast_arp_ms = None;
    let mut chord_stream = SynthStream::new(
        Arc::new(RenderPlan::new(chord_song)),
        SynthConstants::DEFAULT_SAMPLE_RATE,
        false,
        1.0,
        true,
        0.0,
        None,
    );
    let chord_chunk = chord_stream.render_next_chunk(22_050).unwrap_or_default();
    assert_ne!(fast_chunk, chord_chunk);

    let mut noise_song = song;
    noise_song.voices[1].instrument = 122;
    let mut noise_stream = SynthStream::new(
        Arc::new(RenderPlan::new(noise_song)),
        SynthConstants::DEFAULT_SAMPLE_RATE,
        false,
        1.0,
        true,
        0.0,
        None,
    );
    let noise_chunk = noise_stream.render_next_chunk(8_820).unwrap_or_default();
    assert_eq!(noise_chunk.len(), 8_820);
    assert!(noise_chunk.iter().any(|&s| s.abs() > 1e-4));
    assert!(
        noise_chunk
            .iter()
            .all(|&s| s.is_finite() && s.abs() <= 0.9201)
    );
}

#[test]
fn harmonic_wavetables_peak_at_unity() {
    let mut count = 0usize;
    for idx in 0..INSTRUMENT_COUNT {
        if let Some(table) = WaveTableBank::harmonic_table(idx) {
            count += 1;
            let peak = table[..WaveTableBank::TABLE_SIZE]
                .iter()
                .fold(0.0_f32, |acc, &s| acc.max(s.abs()));
            assert!((peak - 1.0).abs() < 1e-5, "instrument {idx} peak {peak}");
        }
    }
    assert!(count > 0);
}

#[test]
fn lowpass_and_highpass_interpret_q_in_decibels() {
    let sample_rate = SynthConstants::DEFAULT_SAMPLE_RATE;
    let frequency = 1000.0;
    let q = 12.0;

    for kind in [BiquadKind::Lowpass, BiquadKind::Highpass] {
        let resonant = steady_gain(kind, frequency, q, frequency, sample_rate);
        assert!((resonant - q).abs() < 0.5, "resonant {resonant} vs {q}");
        assert!((resonant - 21.6).abs() > 4.0);
    }

    let band_side = steady_gain(BiquadKind::Bandpass, frequency, q, 1200.0, sample_rate);
    assert!((band_side - (-13.1)).abs() < 0.5);
    assert!((band_side - (-5.0)).abs() > 4.0);

    let mut lowpass = Biquad::new(BiquadKind::Lowpass, frequency, 0.0, sample_rate);
    let mut highpass = Biquad::new(BiquadKind::Highpass, frequency, 0.0, sample_rate);
    let mut lowpass_out = 0.0_f32;
    let mut highpass_out = 0.0_f32;
    for _ in 0..8000 {
        lowpass_out = lowpass.process(1.0);
        highpass_out = highpass.process(1.0);
    }
    assert!((lowpass_out - 1.0).abs() < 0.02);
    assert!(highpass_out.abs() < 0.02);
}

#[test]
fn pickup_and_swing_passes_start_at_zero_and_do_not_drift_across_loops() {
    let make_song = |custom_bar_steps: Option<u8>, note_length: usize| {
        let mut pattern = MeshSeqDrumPattern::default();
        pattern.hits_by_sound[0].push(0);
        let mut voice = MeshSeqVoice::new(60, 0);
        voice.notes.push(MeshSeqNote {
            start_step: 0,
            length_steps: note_length,
            pitch: 60,
        });
        let mut song = empty_song(4, 120);
        song.custom_bar_steps = custom_bar_steps;
        song.pickup_steps = Some(2);
        song.swing_amount = 50;
        song.voices.push(voice);
        song.drums = MeshSeqDrums {
            bars: 1,
            patterns: vec![pattern],
            soft_patterns: vec![MeshSeqDrumPattern::default()],
            order: Vec::new(),
            level: None,
        };
        song
    };

    let aligned = make_song(None, 4);
    let shortened = make_song(Some(5), 3);

    for (song, expect_straight) in [(&aligned, true), (&shortened, false)] {
        let plan = RenderPlan::new(song.clone());
        let straight = (song.total_steps() as f64) * song.step_duration_seconds();
        let swung_span = (song.swung_step(song.total_steps()) - plan.swung_origin_steps)
            * song.step_duration_seconds();
        assert_eq!(song.duration_seconds(), straight);
        assert_eq!(plan.pass_duration_seconds, swung_span);
        assert_eq!(plan.notes.first().map(|n| n.start_seconds), Some(0.0));
        if expect_straight {
            assert!((plan.pass_duration_seconds - straight).abs() < 1e-6);
        } else {
            assert!((plan.pass_duration_seconds - straight).abs() > 0.01);
        }

        let sample_rate = SynthConstants::DEFAULT_SAMPLE_RATE;
        let rendered = render_reference(
            song.clone(),
            sample_rate,
            plan.pass_duration_seconds * 2.25,
            true,
        );
        let onset = onset_seconds(&rendered, sample_rate, 0.02).unwrap_or(1.0);
        assert!(onset < 0.005, "onset {onset}");
        let first_peak = peak_time(&rendered, sample_rate, 0.0, 0.02).unwrap();
        let second_peak =
            peak_time(&rendered, sample_rate, plan.pass_duration_seconds, 0.02).unwrap();
        assert!(((second_peak - first_peak) - plan.pass_duration_seconds).abs() < 0.002);
    }
}

#[test]
fn rendered_audio_matches_frozen_webkit_reference() {
    let raw = include_str!("../../../fixtures/meshseq/meshseq-synth-reference.json");
    let fixture: Value = serde_json::from_str(raw).unwrap();

    let sample_rate = fixture["sampleRate"].as_f64().unwrap();
    let note_seconds = fixture["noteSeconds"].as_f64().unwrap();
    let capture_seconds = fixture["captureSeconds"].as_f64().unwrap();
    let fft_size = fixture["fftSize"].as_u64().unwrap() as usize;
    let fft_offset_seconds = fixture["fftOffsetSeconds"].as_f64().unwrap();
    let band_edges: Vec<f64> = fixture["bandEdgesHz"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_f64().unwrap())
        .collect();
    let onset_threshold = fixture["onsetThreshold"].as_f64().unwrap();
    let song_sample_rate = fixture["songSampleRate"].as_f64().unwrap();
    let song_capture_seconds = fixture["songCaptureSeconds"].as_f64().unwrap();
    let song_window_seconds = fixture["songWindowSeconds"].as_f64().unwrap();
    let midi_note = fixture["midiNote"].as_u64().unwrap() as u8;
    let tempo_bpm = fixture["tempoBPM"].as_u64().unwrap() as u16;
    let steps_per_quarter = fixture["stepsPerQuarter"].as_u64().unwrap() as u8;

    let sine_freq = fixture["sineCheck"]["frequency"].as_f64().unwrap();
    let sine_rms_db = fixture["sineCheck"]["rmsDB"].as_f64().unwrap();
    let sine_bands: Vec<f64> = fixture["sineCheck"]["bands"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_f64().unwrap())
        .collect();
    let sine_frames = (capture_seconds * sample_rate).ceil() as usize;
    let radians = TAU * sine_freq / sample_rate;
    let sine_samples: Vec<f32> = (0..sine_frames)
        .map(|idx| (radians * (idx as f64)).sin() as f32)
        .collect();
    let sine_metrics = spectrum_metrics(
        &sine_samples,
        sample_rate,
        fft_size,
        fft_offset_seconds,
        &band_edges,
    );
    assert!((sine_metrics.rms_db - sine_rms_db).abs() < 0.05);
    assert_eq!(sine_metrics.bands.len(), sine_bands.len());
    for (actual, expected) in sine_metrics.bands.iter().zip(sine_bands.iter()) {
        assert!((actual - expected).abs() < 0.001);
    }

    let instruments = fixture["instruments"].as_array().unwrap();
    let drums = fixture["drums"].as_array().unwrap();
    let songs = fixture["songs"].as_array().unwrap();
    assert_eq!(instruments.len(), INSTRUMENT_COUNT);
    assert_eq!(drums.len(), MeshSeqDrumPattern::SOUND_COUNT);

    let mut misses: Vec<(f64, String)> = Vec::new();
    let step_sec = 60.0 / f64::from(tempo_bpm) / f64::from(steps_per_quarter);
    let inst_len = ((note_seconds / step_sec).round() as usize).max(1);

    for entry in instruments {
        let index = entry["index"].as_u64().unwrap() as usize;
        let is_noise = entry["noise"].as_bool().unwrap();
        let expected_rms = entry["rmsDB"].as_f64().unwrap();
        let expected_peak = entry["peakDB"].as_f64().unwrap();
        let expected_bands: Vec<f64> = entry["bands"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_f64().unwrap())
            .collect();

        let recipe = instrument_recipe(index);
        if is_noise != recipe.is_pitched_noise {
            misses.push((1.0, format!("instrument {index} noise flag")));
        }

        let mut song = empty_song(steps_per_quarter, tempo_bpm);
        let mut voice = MeshSeqVoice::new(midi_note, index as u8);
        voice.notes.push(MeshSeqNote {
            start_step: 0,
            length_steps: inst_len,
            pitch: midi_note,
        });
        song.voices.push(voice);
        song.drums = MeshSeqDrums::with_bars(1);

        let rendered = render_reference(song, sample_rate, capture_seconds, false);
        let metrics = spectrum_metrics(
            &rendered,
            sample_rate,
            fft_size,
            fft_offset_seconds,
            &band_edges,
        );
        let limits = level_limits(recipe, is_noise);
        record_level(
            &mut misses,
            &format!("instrument {index}"),
            &metrics,
            expected_rms,
            expected_peak,
            &expected_bands,
            limits,
        );
    }

    let bar_steps = MeshSeqSong::STANDARD_BEATS_PER_BAR * usize::from(steps_per_quarter);
    let steps_needed = (capture_seconds / step_sec).ceil() as usize + 1;
    let drum_bars = steps_needed.div_ceil(bar_steps).max(1);
    for entry in drums {
        let index = entry["index"].as_u64().unwrap() as usize;
        let expected_rms = entry["rmsDB"].as_f64().unwrap();
        let expected_peak = entry["peakDB"].as_f64().unwrap();
        let expected_bands: Vec<f64> = entry["bands"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_f64().unwrap())
            .collect();

        let mut pattern = MeshSeqDrumPattern::default();
        pattern.hits_by_sound[index].push(0);
        let mut song = empty_song(steps_per_quarter, tempo_bpm);
        song.drums = MeshSeqDrums {
            bars: drum_bars,
            patterns: vec![pattern],
            soft_patterns: vec![MeshSeqDrumPattern::default()],
            order: Vec::new(),
            level: None,
        };

        let rendered = render_reference(song, sample_rate, capture_seconds, false);
        let metrics = spectrum_metrics(
            &rendered,
            sample_rate,
            fft_size,
            fft_offset_seconds,
            &band_edges,
        );
        let tonal = matches!(index, 0 | 5 | 6);
        let limits = if tonal { TONAL_LIMITS } else { NOISE_LIMITS };
        record_level(
            &mut misses,
            &format!("drum {index}"),
            &metrics,
            expected_rms,
            expected_peak,
            &expected_bands,
            limits,
        );
    }

    for entry in songs {
        let name = entry["name"].as_str().unwrap();
        let text = entry["text"].as_str().unwrap();
        let expected_headroom = entry["headroom"].as_f64().unwrap();
        let expected_pass = entry["passSeconds"].as_f64().unwrap();
        let expected_onset = entry["onsetSeconds"].as_f64().unwrap();
        let expected_windows: Vec<f64> = entry["windowRMSDB"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_f64().unwrap())
            .collect();

        let song = decode_text(text);
        let plan = RenderPlan::new(song.clone());
        let pass_delta = (plan.pass_duration_seconds - expected_pass).abs();
        if pass_delta > 0.001 {
            misses.push((
                pass_delta,
                format!(
                    "{name} pass {} vs {expected_pass}",
                    plan.pass_duration_seconds
                ),
            ));
        }
        let headroom = f64::from(plan.estimate_headroom_gain_default());
        if expected_headroom > 0.0 && headroom > 0.0 {
            let db = (20.0 * (headroom / expected_headroom).log10()).abs();
            if db > 3.0 {
                misses.push((
                    db,
                    format!("{name} headroom {headroom} vs {expected_headroom}"),
                ));
            }
        } else {
            misses.push((
                1.0,
                format!("{name} headroom {headroom} vs {expected_headroom}"),
            ));
        }

        let rendered = render_reference(song, song_sample_rate, song_capture_seconds, false);
        match onset_seconds(&rendered, song_sample_rate, onset_threshold) {
            Some(onset) => {
                let onset_delta = (onset - expected_onset).abs();
                if onset_delta > 0.02 {
                    misses.push((
                        onset_delta,
                        format!("{name} onset {onset} vs {expected_onset}"),
                    ));
                }
            }
            None => misses.push((1.0, format!("{name} produced no onset"))),
        }

        let windows = window_rms_db(&rendered, song_sample_rate, song_window_seconds);
        if windows.len() != expected_windows.len() {
            misses.push((
                (windows.len() as f64 - expected_windows.len() as f64).abs(),
                format!(
                    "{name} windows {} vs {}",
                    windows.len(),
                    expected_windows.len()
                ),
            ));
        }
        for (idx, (&actual, &expected)) in windows.iter().zip(expected_windows.iter()).enumerate() {
            if actual < -55.0 && expected < -55.0 {
                continue;
            }
            let limit = if actual.min(expected) < -40.0 {
                8.0
            } else {
                3.5
            };
            let delta = (actual - expected).abs();
            if delta > limit {
                misses.push((
                    delta - limit,
                    format!("{name} window {idx} {actual} vs {expected}"),
                ));
            }
        }
    }

    misses.sort_by(|a, b| b.0.total_cmp(&a.0));
    let summary: String = misses
        .iter()
        .take(12)
        .map(|(_, msg)| msg.as_str())
        .collect::<Vec<_>>()
        .join("\n");
    assert!(misses.is_empty(), "{} mismatches\n{summary}", misses.len());
}

#[derive(Clone, Copy)]
struct LevelLimits {
    rms_db: f64,
    peak_db: f64,
    band: f64,
}

const TONAL_LIMITS: LevelLimits = LevelLimits {
    rms_db: 1.5,
    peak_db: 2.5,
    band: 0.08,
};
const POLY_BLEP_LIMITS: LevelLimits = LevelLimits {
    rms_db: 2.0,
    peak_db: 2.5,
    band: 0.08,
};
const NOISE_LIMITS: LevelLimits = LevelLimits {
    rms_db: 4.0,
    peak_db: 6.0,
    band: 0.15,
};
const AMPLITUDE_FLOOR: f64 = 1e-12;

fn level_limits(recipe: &InstrumentRecipe, noise: bool) -> LevelLimits {
    if noise {
        return NOISE_LIMITS;
    }
    match recipe.waveform {
        Waveform::Sawtooth | Waveform::Square => POLY_BLEP_LIMITS,
        Waveform::Sine | Waveform::Triangle | Waveform::Harmonics(_) => TONAL_LIMITS,
    }
}

struct SpectrumMetrics {
    rms_db: f64,
    peak_db: f64,
    bands: Vec<f64>,
}

fn record_level(
    misses: &mut Vec<(f64, String)>,
    label: &str,
    actual: &SpectrumMetrics,
    expected_rms: f64,
    expected_peak: f64,
    expected_bands: &[f64],
    limits: LevelLimits,
) {
    let rms_delta = (actual.rms_db - expected_rms).abs();
    if rms_delta > limits.rms_db {
        misses.push((
            rms_delta - limits.rms_db,
            format!("{label} rms {} vs {expected_rms}", actual.rms_db),
        ));
    }
    let peak_delta = (actual.peak_db - expected_peak).abs();
    if peak_delta > limits.peak_db {
        misses.push((
            peak_delta - limits.peak_db,
            format!("{label} peak {} vs {expected_peak}", actual.peak_db),
        ));
    }
    for (idx, (&a, &e)) in actual.bands.iter().zip(expected_bands.iter()).enumerate() {
        let delta = (a - e).abs();
        if delta > limits.band {
            misses.push((
                delta - limits.band,
                format!("{label} band {idx} {a} vs {e}"),
            ));
        }
    }
}

fn steady_gain(kind: BiquadKind, frequency: f64, q: f64, tone: f64, sample_rate: f64) -> f64 {
    let mut filter = Biquad::new(kind, frequency, q, sample_rate);
    let radians = TAU * tone / sample_rate;
    let total = sample_rate.round() as usize;
    let measured = 4000usize;
    let mut sum = 0.0_f64;
    let mut input_sum = 0.0_f64;
    for index in 0..total {
        let input = (radians * (index as f64)).sin();
        let output = f64::from(filter.process(input as f32));
        if index >= total - measured {
            sum += output * output;
            input_sum += input * input;
        }
    }
    if input_sum <= 0.0 {
        return -55.0;
    }
    20.0 * (sum / input_sum).sqrt().max(AMPLITUDE_FLOOR).log10()
}

fn onset_seconds(samples: &[f32], sample_rate: f64, threshold: f64) -> Option<f64> {
    let limit = threshold as f32;
    samples
        .iter()
        .position(|&s| s.abs() >= limit)
        .map(|idx| (idx as f64) / sample_rate)
}

fn peak_time(samples: &[f32], sample_rate: f64, start: f64, duration: f64) -> Option<f64> {
    let begin = (start * sample_rate).round().max(0.0) as usize;
    let end = samples
        .len()
        .min(begin + ((duration * sample_rate).round() as usize).max(1));
    if begin >= end {
        return None;
    }
    let mut best = begin;
    let mut best_mag = 0.0_f32;
    for (idx, &sample) in samples.iter().enumerate().take(end).skip(begin) {
        let mag = sample.abs();
        if mag > best_mag {
            best_mag = mag;
            best = idx;
        }
    }
    (best_mag >= 0.02).then_some((best as f64) / sample_rate)
}

fn window_rms_db(samples: &[f32], sample_rate: f64, window_seconds: f64) -> Vec<f64> {
    let width = ((window_seconds * sample_rate).round() as usize).max(1);
    samples
        .chunks_exact(width)
        .map(|chunk| {
            let sum: f64 = chunk
                .iter()
                .map(|&s| {
                    let v = f64::from(s);
                    v * v
                })
                .sum();
            decibels((sum / (width as f64)).sqrt())
        })
        .collect()
}

fn decibels(amplitude: f64) -> f64 {
    20.0 * amplitude.max(AMPLITUDE_FLOOR).log10()
}

fn spectrum_metrics(
    samples: &[f32],
    sample_rate: f64,
    fft_size: usize,
    offset_seconds: f64,
    edges: &[f64],
) -> SpectrumMetrics {
    let rms_db = if samples.is_empty() {
        decibels(AMPLITUDE_FLOOR)
    } else {
        let sum: f64 = samples
            .iter()
            .map(|&s| {
                let v = f64::from(s);
                v * v
            })
            .sum();
        decibels((sum / (samples.len() as f64)).sqrt())
    };
    let peak = samples
        .iter()
        .fold(0.0_f64, |acc, &s| acc.max(f64::from(s).abs()));
    let peak_db = decibels(peak);
    let bands = band_fractions(samples, sample_rate, fft_size, offset_seconds, edges);
    SpectrumMetrics {
        rms_db,
        peak_db,
        bands,
    }
}

fn band_fractions(
    samples: &[f32],
    sample_rate: f64,
    fft_size: usize,
    offset_seconds: f64,
    edges: &[f64],
) -> Vec<f64> {
    if fft_size <= 1 || samples.is_empty() {
        return vec![0.0; edges.len() + 1];
    }
    let mut real = vec![0.0_f64; fft_size];
    let mut imag = vec![0.0_f64; fft_size];
    let offset = ((offset_seconds * sample_rate).floor() as usize).min(samples.len() - 1);
    let denom = (fft_size - 1) as f64;
    for (index, slot) in real.iter_mut().enumerate() {
        let sample = samples
            .get(offset + index)
            .copied()
            .map(f64::from)
            .unwrap_or(0.0);
        let hann = 0.5 * (1.0 - (TAU * (index as f64) / denom).cos());
        *slot = sample * hann;
    }
    fft_transform(&mut real, &mut imag);
    let mut energy = vec![0.0_f64; edges.len() + 1];
    for bin in 1..(fft_size / 2) {
        let frequency = ((bin as f64) * sample_rate) / (fft_size as f64);
        let power = real[bin] * real[bin] + imag[bin] * imag[bin];
        let band = edges
            .iter()
            .position(|&edge| frequency < edge)
            .unwrap_or(edges.len());
        energy[band] += power;
    }
    let total: f64 = energy.iter().sum();
    if total <= 0.0 {
        return energy;
    }
    energy.into_iter().map(|e| e / total).collect()
}

fn fft_transform(real: &mut [f64], imag: &mut [f64]) {
    let length = real.len();
    let mut index = 1usize;
    let mut reversed = 0usize;
    while index < length {
        let mut bit = length >> 1;
        while (reversed & bit) != 0 {
            reversed ^= bit;
            bit >>= 1;
        }
        reversed ^= bit;
        if index < reversed {
            real.swap(index, reversed);
            imag.swap(index, reversed);
        }
        index += 1;
    }
    let mut size = 2usize;
    while size <= length {
        let angle = -TAU / (size as f64);
        let step_real = angle.cos();
        let step_imag = angle.sin();
        let half = size >> 1;
        let mut start = 0usize;
        while start < length {
            let mut twiddle_real = 1.0_f64;
            let mut twiddle_imag = 0.0_f64;
            for offset in 0..half {
                let even_idx = start + offset;
                let odd_idx = even_idx + half;
                let even_real = real[even_idx];
                let even_imag = imag[even_idx];
                let mixed_real = real[odd_idx] * twiddle_real - imag[odd_idx] * twiddle_imag;
                let mixed_imag = real[odd_idx] * twiddle_imag + imag[odd_idx] * twiddle_real;
                real[odd_idx] = even_real - mixed_real;
                imag[odd_idx] = even_imag - mixed_imag;
                real[even_idx] = even_real + mixed_real;
                imag[even_idx] = even_imag + mixed_imag;
                let next_real = twiddle_real * step_real - twiddle_imag * step_imag;
                twiddle_imag = twiddle_real * step_imag + twiddle_imag * step_real;
                twiddle_real = next_real;
            }
            start += size;
        }
        size <<= 1;
    }
}
