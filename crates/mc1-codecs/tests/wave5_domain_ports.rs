use std::collections::BTreeSet;

use mc1_codecs::channel_sender::{
    ChannelMessageOriginalFields, ChannelMessageParts, extract_channel_message_original_fields,
    parse_channel_message,
};
use mc1_codecs::maidenhead::{
    MaidenheadPrecision, build_maidenhead_grid, decode_maidenhead, encode_maidenhead,
    maidenhead_longitude_ranges, maidenhead_spelled_out,
};
use mc1_codecs::mecp::{
    MECP_PACK_STEMS, MecpCatalog, MecpSeverity, code_description, mecp_all_categories,
    mecp_all_codes, mecp_can_read, mecp_contains_matching_phrase, mecp_display_text, mecp_eta_text,
    mecp_license_text, mecp_localization_tag, mecp_normalize_locale, mecp_preferred_localization,
    mecp_presented_reading, mecp_quantity_line, mecp_reading, mecp_supported_locales,
    mecp_ui_string, searchable_text, searchable_text_all_locales, searchable_text_localized,
};
use mc1_codecs::ocv::{
    BatteryTier, LOW_BATTERY_ALLOWED_THRESHOLDS, LOW_BATTERY_CRITICAL_FLOOR,
    LOW_BATTERY_DEFAULT_THRESHOLD, LowBatteryAlertPolicy, LowBatteryAlertTracker,
    OCV_MAX_VALID_MILLIVOLTS, OCV_MIN_VALID_MILLIVOLTS, OCV_POINT_COUNT, OcvCurveValidationError,
    OcvPreset, OcvPresetCategory, active_ocv_array, battery_tier, encode_custom_ocv_array,
    estimate_battery_percent, evaluate_low_battery_alerts, linear_battery_percent,
    load_ocv_editor_state, low_battery_policy_thresholds, normalize_low_battery_threshold,
    ocv_field_has_error, ocv_percent_at_index, ocv_preset_for_manufacturer, ocv_voltage_to_percent,
    parse_custom_ocv_array, validate_ocv_curve,
};
use mc1_codecs::path_encoding::{
    EditablePathHop, MAX_HOP_COUNT, MAX_PATH_BYTES, MAX_PATH_HASH_MODE, MAX_TRACE_HASH_MODE,
    MIN_TRACE_HASH_MODE, PathEncodingError, PathLenDecoded, PathSaveRejection, RESERVED_HASH_MODE,
    RoutingHashWidth, TraceHashWidth, VALID_TRACE_HASH_SIZES, decode_path_len,
    effective_trace_hash_width, effective_trace_mode, encode_editable_path, encode_path_len,
    format_trace_hex_path, inferred_trace_hash_mode, inferred_trace_hash_width,
    insert_editable_hop, max_hops_for_hash_size, max_hops_for_trace_hash_width, move_editable_hop,
    normalize_editable_hop, parse_editable_hex_hops, parse_trace_hex_path, path_hash_mode,
    path_hops, remove_editable_hop, reverse_editable_hops, routing_hash_size,
    routing_hash_width_matching_trace, trace_hash_mode_for_size, trace_hash_size,
    try_encode_path_len, validate_editable_path_save, validate_path_len,
};
use mc1_codecs::quick_reply::{
    ACK_SIGNAL_TEMPLATE_ID, MeasurementSystem, QuickRepliesPreferences,
    QuickReplyCodecPathSeparator, QuickReplyCodecTemplateKind, QuickReplyCodecToken,
    QuickReplyCodecZeroHopStyle, QuickReplyContext, QuickReplyEnvironmentInput,
    QuickReplyPathFormat, QuickReplyResolution, QuickReplyRoutingInput, QuickReplySegment,
    QuickReplyTemplate, decode_quick_replies_preferences_json, decode_quick_reply_template_json,
    encode_quick_replies_preferences_json, encode_quick_reply_template_json,
    format_quick_reply_for_editor, measurement_system_for_locale, parse_quick_reply_text,
    resolve_quick_reply, resolve_quick_reply_detailed, sample_quick_reply_context,
};
use mc1_codecs::radio_options::{
    RX_LOG_HEARD_REPEAT_FRAME_BUDGET, STANDARD_LORA_BANDWIDTHS_HZ, format_lora_bandwidth_khz,
    group_text_rx_log_frame_byte_count, nearest_lora_bandwidth_hz,
};

// ===========================================================================
// 1. QuickReplyResolver & Drift #4 Fixes
// ===========================================================================

#[test]
fn quick_reply_drift_fixes_snr_non_finite_rounding_and_uk_metric_altitude() {
    let snr_tpl = QuickReplyTemplate::new(
        "11111111-1111-1111-1111-111111111111",
        Some(QuickReplyCodecTemplateKind::MessageReply),
        vec![QuickReplySegment::token(QuickReplyCodecToken::Snr)],
    );

    // Drift 4a: Non-finite SNR -> Unavailable(Snr), never "nan dB" or "+inf dB"
    for bad_snr in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY, f64::MAX] {
        let ctx = QuickReplyContext::from_routing(
            QuickReplyRoutingInput {
                sender_name: Some("Alex".to_owned()),
                is_flood_routed: true,
                path_hops: vec!["2A".to_owned()],
                is_zero_hop: false,
                is_path_unavailable: false,
                snr: Some(bad_snr),
                rssi: None,
                message_received_at_unix_seconds: None,
                message_received_at_utc_offset_seconds: None,
                arrival_count: None,
                first_hop_name: None,
                last_hop_name: None,
            },
            QuickReplyEnvironmentInput::default(),
        );
        assert_eq!(
            resolve_quick_reply_detailed(&snr_tpl, &ctx, QuickReplyPathFormat::default()),
            QuickReplyResolution::Unavailable {
                missing_token: Some(QuickReplyCodecToken::Snr)
            },
            "non-finite/overflowing SNR {bad_snr:?} must be unavailable"
        );
    }

    // Drift 4b: Deterministic half-away-from-zero tenths rounding + -0.0 normalization
    let snr_cases = [
        (0.05, "+0.1 dB"),
        (-0.05, "-0.1 dB"),
        (0.15, "+0.2 dB"),
        (0.25, "+0.3 dB"),
        (-0.25, "-0.3 dB"),
        (-0.04, "0.0 dB"),
        (-0.0, "0.0 dB"),
        (0.0, "0.0 dB"),
        (8.5, "+8.5 dB"),
        (-4.0, "-4.0 dB"),
    ];
    for (snr, expected) in snr_cases {
        let ctx = QuickReplyContext::from_routing(
            QuickReplyRoutingInput {
                sender_name: None,
                is_flood_routed: true,
                path_hops: vec![],
                is_zero_hop: true,
                is_path_unavailable: false,
                snr: Some(snr),
                rssi: None,
                message_received_at_unix_seconds: None,
                message_received_at_utc_offset_seconds: None,
                arrival_count: None,
                first_hop_name: None,
                last_hop_name: None,
            },
            QuickReplyEnvironmentInput::default(),
        );
        assert_eq!(
            resolve_quick_reply(&snr_tpl, &ctx, QuickReplyPathFormat::default()).as_deref(),
            Some(expected),
            "snr={snr}"
        );
    }

    // Drift 4c: MeasurementSystem locale mapping (only US, LR, MM -> Imperial; UK/GB -> Metric!)
    for imperial_tag in [
        "en-US",
        "en_US",
        "en_US.UTF-8",
        "zh-Hans-US",
        "en-LR",
        "my-MM",
        "US",
        "LR",
        "MM",
        "en_US_POSIX",
    ] {
        assert_eq!(
            measurement_system_for_locale(imperial_tag),
            MeasurementSystem::Imperial,
            "expected Imperial for {imperial_tag}"
        );
    }
    for metric_tag in [
        "en-GB",
        "en_GB",
        "en-UK",
        "GB",
        "UK",
        "de-DE",
        "fr_FR",
        "ko-KR",
        "en-CA",
        "en-AU",
        "zh-Hans-CN",
        "en",
        "",
    ] {
        assert_eq!(
            measurement_system_for_locale(metric_tag),
            MeasurementSystem::Metric,
            "expected Metric for {metric_tag}"
        );
    }

    let alt_tpl = QuickReplyTemplate::new(
        "22222222-2222-2222-2222-222222222222",
        Some(QuickReplyCodecTemplateKind::QuickMessage),
        vec![QuickReplySegment::token(QuickReplyCodecToken::Altitude)],
    );
    let uk_ctx = QuickReplyContext::standalone(QuickReplyEnvironmentInput {
        altitude_meters: Some(1609.0),
        measurement_system: measurement_system_for_locale("en_GB"),
        ..Default::default()
    });
    assert_eq!(
        resolve_quick_reply(&alt_tpl, &uk_ctx, QuickReplyPathFormat::default()).as_deref(),
        Some("1609 m")
    );
    let us_ctx = QuickReplyContext::standalone(QuickReplyEnvironmentInput {
        altitude_meters: Some(1609.0),
        measurement_system: measurement_system_for_locale("en-US"),
        ..Default::default()
    });
    assert_eq!(
        resolve_quick_reply(&alt_tpl, &us_ctx, QuickReplyPathFormat::default()).as_deref(),
        Some("5279 ft")
    );
}

#[test]
fn quick_reply_full_resolution_codec_and_forward_compatible_json() {
    assert_eq!(QuickReplyCodecToken::ALL.len(), 20);
    assert_eq!(
        QuickReplyCodecToken::available_for(QuickReplyCodecTemplateKind::QuickMessage).len(),
        9
    );
    assert_eq!(
        QuickReplyCodecToken::available_for(QuickReplyCodecTemplateKind::MessageReply).len(),
        20
    );

    // 2026-12-06 17:10 PST (UTC-8 = -28800s) -> 2026-12-07 01:10:00Z = 1_796_605_800
    let fixed_now_utc = 1_796_605_800_i64;
    let pst_offset = -8 * 3600;
    let quick_tokens =
        QuickReplyCodecToken::available_for(QuickReplyCodecTemplateKind::QuickMessage);
    let shared_segments = parse_quick_reply_text(
        "{time} {utc} {date} {battery} {voltage} {region} {grid} {coords} {altitude}",
        Some(&quick_tokens),
    );
    let shared_tpl = QuickReplyTemplate::new(
        "33333333-3333-3333-3333-333333333333",
        Some(QuickReplyCodecTemplateKind::QuickMessage),
        shared_segments,
    );
    let metric_ctx = QuickReplyContext::standalone(QuickReplyEnvironmentInput {
        has_connected_radio: true,
        battery_percent: Some(84),
        battery_voltage: Some(4.05),
        region: Some(" #us-west ".to_owned()),
        latitude: Some(37.7749),
        longitude: Some(-122.4194),
        altitude_meters: Some(1609.0),
        now_unix_seconds: fixed_now_utc,
        now_utc_offset_seconds: pst_offset,
        measurement_system: MeasurementSystem::Metric,
    });
    assert_eq!(
        resolve_quick_reply(&shared_tpl, &metric_ctx, QuickReplyPathFormat::default()).as_deref(),
        Some("17:10 01:10Z 2026-12-06 84% 4.05V #us-west CM87ss 37.774900, -122.419400 1609 m")
    );

    // Path formats & direct-DM gating
    let ack_tpl = &QuickRepliesPreferences::default_templates()[0];
    let flood_ctx = QuickReplyContext::from_routing(
        QuickReplyRoutingInput {
            sender_name: Some("Alex".to_owned()),
            is_flood_routed: true,
            path_hops: vec![
                "2A".to_owned(),
                "BB".to_owned(),
                "EE".to_owned(),
                "CC".to_owned(),
            ],
            is_zero_hop: false,
            is_path_unavailable: false,
            snr: Some(8.5),
            rssi: Some(-94),
            message_received_at_unix_seconds: Some(fixed_now_utc - 3600),
            message_received_at_utc_offset_seconds: None,
            arrival_count: Some(3),
            first_hop_name: Some("Ridge".to_owned()),
            last_hop_name: None,
        },
        QuickReplyEnvironmentInput {
            now_unix_seconds: fixed_now_utc,
            now_utc_offset_seconds: pst_offset,
            ..Default::default()
        },
    );
    assert_eq!(
        resolve_quick_reply(ack_tpl, &flood_ctx, QuickReplyPathFormat::default()).as_deref(),
        Some("ack, 2A,BB,EE,CC")
    );
    assert_eq!(
        resolve_quick_reply(
            ack_tpl,
            &flood_ctx,
            QuickReplyPathFormat {
                separator: QuickReplyCodecPathSeparator::Arrow,
                uppercase_hex: false,
                zero_hop_style: QuickReplyCodecZeroHopStyle::ZeroHop,
            }
        )
        .as_deref(),
        Some("ack, 2a → bb → ee → cc")
    );

    // Direct-routed DM never resolves path templates even when path_hops is non-empty
    let direct_dm = QuickReplyContext::from_routing(
        QuickReplyRoutingInput {
            sender_name: Some("Alice".to_owned()),
            is_flood_routed: false,
            path_hops: vec!["AA".to_owned(), "BB".to_owned()],
            is_zero_hop: false,
            is_path_unavailable: false,
            snr: Some(6.0),
            rssi: None,
            message_received_at_unix_seconds: None,
            message_received_at_utc_offset_seconds: None,
            arrival_count: None,
            first_hop_name: Some("Ignored".to_owned()),
            last_hop_name: Some("Ignored".to_owned()),
        },
        QuickReplyEnvironmentInput::default(),
    );
    assert!(direct_dm.is_path_unavailable);
    assert!(!direct_dm.is_zero_hop);
    assert!(direct_dm.path_hops.is_empty());
    assert_eq!(
        resolve_quick_reply(ack_tpl, &direct_dm, QuickReplyPathFormat::default()),
        None
    );

    // Text codec round-trip & restricted tokens
    let ack_signal = &QuickRepliesPreferences::default_templates()[1];
    let formatted = format_quick_reply_for_editor(&ack_signal.segments);
    assert_eq!(formatted, "ack. {hops}, {snr}");
    assert_eq!(
        parse_quick_reply_text(&formatted, None),
        ack_signal.segments
    );
    assert_eq!(
        parse_quick_reply_text("{TIME} {batt} {path} {battery}", Some(&quick_tokens)),
        vec![
            QuickReplySegment::token(QuickReplyCodecToken::Time),
            QuickReplySegment::text(" {batt} {path} "),
            QuickReplySegment::token(QuickReplyCodecToken::Battery),
        ]
    );

    // Forward-compatible JSON decode skips unknown tokens/segments/kinds and preserves empty array
    let mixed_json = r#"{
      "templates": [
        {
          "id": "11111111-1111-1111-1111-111111111111",
          "segments": [
            {"type": "text", "value": "ack, "},
            {"type": "token", "value": "path"}
          ]
        },
        {
          "id": "22222222-2222-2222-2222-222222222222",
          "segments": [{"type": "token", "value": "futureToken"}]
        },
        {
          "id": "33333333-3333-3333-3333-333333333333",
          "segments": [{"type": "futureSegment", "value": "x"}]
        },
        {
          "id": "44444444-4444-4444-4444-444444444444",
          "kind": "futureKind",
          "segments": [{"type": "text", "value": "ignored"}]
        },
        {
          "id": "55555555-5555-5555-5555-555555555555",
          "segments": [{"type": "text", "value": "ping"}]
        }
      ],
      "pathFormat": {
        "separator": "slash",
        "uppercaseHex": false,
        "zeroHopStyle": "futureZero"
      }
    }"#;
    let decoded = decode_quick_replies_preferences_json(mixed_json).unwrap();
    assert_eq!(decoded.templates.len(), 2);
    assert_eq!(
        decoded.templates[0].kind,
        QuickReplyCodecTemplateKind::MessageReply
    );
    assert_eq!(
        decoded.templates[1].kind,
        QuickReplyCodecTemplateKind::QuickMessage
    );
    assert_eq!(
        decoded.path_format.separator,
        QuickReplyCodecPathSeparator::Comma
    );
    assert!(!decoded.path_format.uppercase_hex);
    assert_eq!(
        decoded.path_format.zero_hop_style,
        QuickReplyCodecZeroHopStyle::Direct
    );

    let round_tripped =
        decode_quick_replies_preferences_json(&encode_quick_replies_preferences_json(&decoded))
            .unwrap();
    assert_eq!(round_tripped, decoded);

    let empty = decode_quick_replies_preferences_json(r#"{"templates":[]}"#).unwrap();
    assert!(empty.templates.is_empty());
    let missing = decode_quick_replies_preferences_json("{}").unwrap();
    assert_eq!(
        missing.templates,
        QuickRepliesPreferences::default_templates()
    );

    // Legacy ack-signal migration
    let legacy_prefs = QuickRepliesPreferences {
        templates: vec![QuickReplyTemplate {
            id: ACK_SIGNAL_TEMPLATE_ID.to_owned(),
            kind: QuickReplyCodecTemplateKind::MessageReply,
            segments: QuickRepliesPreferences::legacy_ack_signal_segments(),
        }],
        path_format: QuickReplyPathFormat::default(),
    };
    let migrated = legacy_prefs.replacing_unmodified_ack_signal_template();
    assert_eq!(
        migrated.templates[0],
        QuickRepliesPreferences::default_templates()[1]
    );

    // Single-template JSON round-trip & sample context
    let tpl_json = encode_quick_reply_template_json(&migrated.templates[0]);
    assert_eq!(
        decode_quick_reply_template_json(&tpl_json).as_ref(),
        Some(&migrated.templates[0])
    );
    let sample = sample_quick_reply_context(
        QuickReplyCodecTemplateKind::MessageReply,
        0,
        MeasurementSystem::Metric,
    );
    assert_eq!(
        resolve_quick_reply(
            &migrated.templates[0],
            &sample,
            QuickReplyPathFormat::default()
        )
        .as_deref(),
        Some("ack. 4 hops, +8.5 dB")
    );
}

// ===========================================================================
// 2. PathEncoding, PathEditLogic, TraceHashModes & Drift #1 Fix
// ===========================================================================

#[test]
fn path_encoding_drift1_clamp_and_strict_validation() {
    assert_eq!(MAX_PATH_HASH_MODE, 2);
    assert_eq!(MAX_HOP_COUNT, 63);
    assert_eq!(MAX_PATH_BYTES, 64);
    assert_eq!(max_hops_for_hash_size(1), Some(63));
    assert_eq!(max_hops_for_hash_size(2), Some(32));
    assert_eq!(max_hops_for_hash_size(3), Some(21));
    assert_eq!(max_hops_for_hash_size(0), None);
    assert_eq!(max_hops_for_hash_size(4), None);

    // Drift #1: (hash_size: 3, hop_count: 30) deterministically clamps to 21 hops -> 0x95
    assert_eq!(encode_path_len(3, 30), Some(0x95));
    assert_eq!(
        decode_path_len(0x95),
        Some(PathLenDecoded {
            hash_size: 3,
            hop_count: 21,
            byte_length: 63,
        })
    );
    // Strict validator rejects (3, 30) and (3, 22)
    assert_eq!(
        try_encode_path_len(3, 30),
        Err(PathEncodingError::TooManyHops {
            hash_size: 3,
            hop_count: 30,
            max_hops: 21,
        })
    );
    assert_eq!(
        validate_path_len(3, 22),
        Err(PathEncodingError::TooManyHops {
            hash_size: 3,
            hop_count: 22,
            max_hops: 21,
        })
    );
    assert_eq!(
        try_encode_path_len(4, 1),
        Err(PathEncodingError::InvalidHashSize { hash_size: 4 })
    );
    assert_eq!(encode_path_len(0, 1), None);
    assert_eq!(decode_path_len(0xC0), None);
    assert_eq!(decode_path_len(0xFF), None);
    assert_eq!(decode_path_len((2 << 6) | 22), None);
    assert_eq!(path_hash_mode(0xC0), RESERVED_HASH_MODE);
    assert_eq!(path_hash_mode((2 << 6) | 22), 2);

    // Round-trip encode <-> decode across all valid widths
    for hash_size in 1..=3 {
        let max_hops = max_hops_for_hash_size(hash_size).unwrap();
        for hop_count in [0u32, 1, 7, u32::from(max_hops)] {
            let encoded = encode_path_len(hash_size, hop_count).unwrap();
            assert_eq!(try_encode_path_len(hash_size, hop_count), Ok(encoded));
            let decoded = decode_path_len(encoded).unwrap();
            assert_eq!(decoded.hash_size, hash_size);
            assert_eq!(decoded.hop_count, hop_count as u8);
            assert_eq!(decoded.byte_length, hash_size * hop_count as u8);
        }
    }

    // Hop chunking including trailing partial chunk and zero hash size
    let chunks = path_hops(&[0xA3, 0x7F, 0x42], 2);
    assert_eq!(chunks.len(), 2);
    assert_eq!(chunks[0].hex, "A37F");
    assert_eq!(chunks[1].hex, "42");
    assert!(path_hops(&[1, 2, 3], 0).is_empty());
}

#[test]
fn path_edit_logic_and_trace_hash_modes_parity() {
    let pk1 = vec![0xA1, 0xB2, 0xC3, 0x00, 0x00, 0x00];
    let pk2 = vec![0xC3, 0xD4, 0xE5, 0x00, 0x00, 0x00];

    // Widening via public key
    let hop_with_pk = EditablePathHop {
        hash_bytes: vec![0xA1],
        public_key: Some(pk1.clone()),
        resolved_name: Some("H1".to_owned()),
    };
    let widened = normalize_editable_hop(&hop_with_pk, 3).unwrap();
    assert_eq!(widened.hash_bytes, vec![0xA1, 0xB2, 0xC3]);
    assert_eq!(widened.resolved_name.as_deref(), Some("H1"));

    // Narrowing unresolved hop
    let wide_unresolved = EditablePathHop {
        hash_bytes: vec![0xA1, 0xB2, 0xC3],
        public_key: None,
        resolved_name: None,
    };
    assert_eq!(
        normalize_editable_hop(&wide_unresolved, 1)
            .unwrap()
            .hash_bytes,
        vec![0xA1]
    );

    // Narrower unresolved hop stays short and triggers HopResizeRequired
    let narrow_unresolved = EditablePathHop {
        hash_bytes: vec![0xA1],
        public_key: None,
        resolved_name: None,
    };
    let stayed_short = normalize_editable_hop(&narrow_unresolved, 3).unwrap();
    assert_eq!(stayed_short.hash_bytes, vec![0xA1]);
    assert_eq!(
        validate_editable_path_save(&[stayed_short], 3, 21).unwrap(),
        Some(PathSaveRejection::HopResizeRequired)
    );
    assert_eq!(
        validate_editable_path_save(std::slice::from_ref(&hop_with_pk), 2, 32).unwrap(),
        None
    );

    // TooManyHops rejection
    let too_many: Vec<EditablePathHop> = (0..22u8)
        .map(|i| EditablePathHop {
            hash_bytes: vec![i, i.wrapping_add(1), i.wrapping_add(2)],
            public_key: None,
            resolved_name: None,
        })
        .collect();
    assert_eq!(
        validate_editable_path_save(&too_many, 3, 21).unwrap(),
        Some(PathSaveRejection::TooManyHops { max_hop_count: 21 })
    );

    // Encode editable path
    let encoded = encode_editable_path(
        &[
            hop_with_pk.clone(),
            EditablePathHop {
                hash_bytes: vec![0xC3],
                public_key: Some(pk2.clone()),
                resolved_name: Some("H2".to_owned()),
            },
        ],
        2,
    )
    .unwrap();
    assert_eq!(encoded.path, vec![0xA1, 0xB2, 0xC3, 0xD4]);
    assert_eq!(encoded.path_len, 0x42);

    // Hex parsing & list mutations (insert/remove/move/reverse)
    let parsed = parse_editable_hex_hops("a1b2, c3d4 → e5f6", 2).unwrap();
    assert_eq!(parsed.len(), 3);
    assert_eq!(parsed[0].hash_bytes, vec![0xA1, 0xB2]);
    let moved = move_editable_hop(&parsed, 0, 3).unwrap();
    assert_eq!(moved[2].hash_bytes, vec![0xA1, 0xB2]);
    let removed = remove_editable_hop(&moved, 1).unwrap();
    assert_eq!(removed.len(), 2);
    let inserted = insert_editable_hop(&removed, 1, hop_with_pk).unwrap();
    assert_eq!(inserted.len(), 3);
    let reversed = reverse_editable_hops(&parsed);
    assert_eq!(reversed[0].hash_bytes, vec![0xE5, 0xF6]);

    // TraceHashModes parity
    assert_eq!(VALID_TRACE_HASH_SIZES, [1, 2, 4, 8]);
    assert_eq!(MIN_TRACE_HASH_MODE, 0);
    assert_eq!(MAX_TRACE_HASH_MODE, 3);
    assert_eq!(trace_hash_size(0), Some(1));
    assert_eq!(trace_hash_size(1), Some(2));
    assert_eq!(trace_hash_size(2), Some(4));
    assert_eq!(trace_hash_size(3), Some(8));
    assert_eq!(trace_hash_size(4), None);
    assert_eq!(routing_hash_size(2), Some(3));
    assert_eq!(trace_hash_mode_for_size(8), Some(3));
    assert_eq!(trace_hash_mode_for_size(3), None);
    assert_eq!(
        routing_hash_width_matching_trace(RoutingHashWidth::ThreeByte),
        None
    );
    assert_eq!(
        effective_trace_hash_width(None, Some(RoutingHashWidth::ThreeByte)),
        TraceHashWidth::OneByte
    );
    assert_eq!(
        effective_trace_hash_width(
            Some(TraceHashWidth::EightByte),
            Some(RoutingHashWidth::ThreeByte)
        ),
        TraceHashWidth::EightByte
    );
    assert_eq!(effective_trace_mode(None, Some(1)), 1);
    assert_eq!(effective_trace_mode(None, Some(2)), 0);
    assert_eq!(effective_trace_mode(Some(3), Some(0)), 3);
    assert_eq!(max_hops_for_trace_hash_width(TraceHashWidth::EightByte), 8);
    assert_eq!(
        inferred_trace_hash_width("0102030405060708, AABBCCDDEEFF0011"),
        Some(TraceHashWidth::EightByte)
    );
    assert_eq!(inferred_trace_hash_mode(" 31A7 , 4F09 ,"), Some(1));
    assert_eq!(inferred_trace_hash_mode("1A,2B3C"), None);
    assert_eq!(inferred_trace_hash_mode("1A2B3C,4D5E6F"), None);
    let trace_bytes = parse_trace_hex_path("31A7, 4F09", TraceHashWidth::TwoByte).unwrap();
    assert_eq!(trace_bytes, vec![0x31, 0xA7, 0x4F, 0x09]);
    assert_eq!(
        format_trace_hex_path(&trace_bytes, TraceHashWidth::TwoByte, true),
        "31A7,4F09"
    );
}

// ===========================================================================
// 3. ChannelMessageFormat & Drift #3 Fix
// ===========================================================================

#[test]
fn channel_message_format_preserves_newlines_with_horizontal_only_trimming() {
    assert_eq!(parse_channel_message(""), None);
    assert_eq!(parse_channel_message("no colon here"), None);
    assert_eq!(parse_channel_message(": leading colon"), None);

    assert_eq!(
        parse_channel_message("Alice: hello"),
        Some(ChannelMessageParts {
            sender_name: "Alice".to_owned(),
            message_text: "hello".to_owned(),
        })
    );
    assert_eq!(
        parse_channel_message("Alice:"),
        Some(ChannelMessageParts {
            sender_name: "Alice".to_owned(),
            message_text: String::new(),
        })
    );

    // Drift #3: Leading/trailing \n MUST be preserved while ' ' and '\t' are trimmed!
    assert_eq!(
        parse_channel_message("  Alice \t : \t \nline 1\nline 2\n  "),
        Some(ChannelMessageParts {
            sender_name: "Alice".to_owned(),
            message_text: "\nline 1\nline 2\n".to_owned(),
        })
    );

    // original_fields strips only a single framing space after ':'
    assert_eq!(
        extract_channel_message_original_fields("Alice:  \nhello\n"),
        ChannelMessageOriginalFields {
            sender: Some("Alice".to_owned()),
            body: " \nhello\n".to_owned(),
        }
    );
    assert_eq!(
        extract_channel_message_original_fields("plain message"),
        ChannelMessageOriginalFields {
            sender: None,
            body: "plain message".to_owned(),
        }
    );
}

// ===========================================================================
// 4. OCV Presets, Curve Math & LowBatteryAlertPolicy
// ===========================================================================

#[test]
fn ocv_all_21_presets_interpolation_validation_and_low_battery_hysteresis() {
    assert_eq!(OcvPreset::ALL.len(), 21);
    assert_eq!(OcvPreset::selectable_presets().len(), 20);
    assert_eq!(OcvPreset::battery_chemistry_presets().len(), 6);
    assert_eq!(OcvPreset::node_presets().len(), 7);

    // Every preset has 11 valid strictly descending points and round-trips raw_value
    for preset in OcvPreset::ALL {
        assert_eq!(OcvPreset::from_raw(preset.raw_value()), Some(preset));
        assert!(!preset.display_name().is_empty());
        let curve = preset.ocv_millivolts();
        assert_eq!(curve.len(), OCV_POINT_COUNT);
        assert_eq!(
            validate_ocv_curve(&curve),
            None,
            "preset {}",
            preset.raw_value()
        );
        for &mv in &curve {
            assert!((OCV_MIN_VALID_MILLIVOLTS..=OCV_MAX_VALID_MILLIVOLTS).contains(&mv));
        }
        assert_eq!(ocv_voltage_to_percent(curve[0] + 100, &curve), 100);
        assert_eq!(ocv_voltage_to_percent(curve[0], &curve), 100);
        assert_eq!(ocv_voltage_to_percent(curve[5], &curve), 50);
        assert_eq!(ocv_voltage_to_percent(curve[10], &curve), 0);
        assert_eq!(
            ocv_voltage_to_percent(curve[10].saturating_sub(100), &curve),
            0
        );
    }

    assert_eq!(
        OcvPreset::LiIon.category(),
        OcvPresetCategory::BatteryChemistry
    );
    assert_eq!(
        OcvPreset::TrackerT1000E.category(),
        OcvPresetCategory::DeviceSpecific
    );
    assert_eq!(
        OcvPreset::Custom.category(),
        OcvPresetCategory::DeviceSpecific
    );

    // Exact case-sensitive manufacturer lookup
    assert_eq!(
        ocv_preset_for_manufacturer("Seeed Tracker T1000-e"),
        Some(OcvPreset::TrackerT1000E)
    );
    assert_eq!(
        ocv_preset_for_manufacturer("Seeed SenseCAP MeshTracker X1"),
        Some(OcvPreset::MeshTrackerX1)
    );
    assert_eq!(ocv_preset_for_manufacturer("seeed tracker t1000-e"), None);

    // Linear fallback & interpolation
    assert_eq!(linear_battery_percent(4200), 100);
    assert_eq!(linear_battery_percent(3600), 50);
    assert_eq!(linear_battery_percent(3180), 15);
    assert_eq!(linear_battery_percent(3100), 8);
    assert_eq!(linear_battery_percent(3000), 0);
    assert_eq!(estimate_battery_percent(3600, &[]), 50);
    assert_eq!(battery_tier(10), BatteryTier::Critical);
    assert_eq!(battery_tier(20), BatteryTier::Low);
    assert_eq!(battery_tier(50), BatteryTier::Medium);
    assert_eq!(battery_tier(51), BatteryTier::Full);

    // Custom CSV parsing & curve validation
    let custom = vec![
        4000, 3900, 3800, 3700, 3600, 3500, 3400, 3300, 3200, 3100, 3000,
    ];
    let encoded = encode_custom_ocv_array(&custom);
    assert_eq!(
        parse_custom_ocv_array(&encoded).as_deref(),
        Some(custom.as_slice())
    );
    assert_eq!(active_ocv_array(Some("custom"), Some(&encoded)), custom);
    assert_eq!(
        load_ocv_editor_state(Some("custom"), Some(&encoded)).preset,
        OcvPreset::Custom
    );
    assert_eq!(
        active_ocv_array(Some("custom"), Some("invalid")),
        OcvPreset::LiIon.ocv_millivolts().to_vec()
    );

    let mut ascending = OcvPreset::LiIon.ocv_millivolts().to_vec();
    ascending[2] = 4100;
    assert_eq!(
        validate_ocv_curve(&ascending),
        Some(OcvCurveValidationError::NotDescending)
    );
    assert!(ocv_field_has_error(1, &ascending));
    assert!(ocv_field_has_error(2, &ascending));

    let mut out_of_range = OcvPreset::LiIon.ocv_millivolts().to_vec();
    out_of_range[5] = 50;
    assert_eq!(
        validate_ocv_curve(&out_of_range),
        Some(OcvCurveValidationError::OutOfRange { percent: 50 })
    );
    assert_eq!(ocv_percent_at_index(0), Some(100));
    assert_eq!(ocv_percent_at_index(10), Some(0));
    assert_eq!(ocv_percent_at_index(11), None);

    // LowBatteryAlertPolicy & hysteresis tracker
    assert_eq!(LOW_BATTERY_DEFAULT_THRESHOLD, 20);
    assert_eq!(LOW_BATTERY_ALLOWED_THRESHOLDS, [5, 10, 15, 20, 25, 30]);
    for (raw, expected) in [
        (-4, 5),
        (0, 5),
        (7, 5),
        (8, 10),
        (12, 10),
        (13, 15),
        (22, 20),
        (23, 25),
        (27, 25),
        (28, 30),
        (100, 30),
    ] {
        assert_eq!(normalize_low_battery_threshold(raw), expected);
    }
    assert_eq!(
        low_battery_policy_thresholds(LowBatteryAlertPolicy::new(5)),
        vec![LOW_BATTERY_CRITICAL_FLOOR]
    );
    assert_eq!(
        low_battery_policy_thresholds(LowBatteryAlertPolicy::new(20)),
        vec![20, 5]
    );

    let policy = LowBatteryAlertPolicy::new(20);
    let step1 = evaluate_low_battery_alerts(20, &[], policy);
    assert_eq!(step1.newly_crossed, vec![20]);
    let step2 = evaluate_low_battery_alerts(24, &[20], policy);
    assert_eq!(step2.remaining_notified, vec![20]);
    assert!(step2.newly_crossed.is_empty());
    let step3 = evaluate_low_battery_alerts(25, &[20], policy);
    assert!(step3.remaining_notified.is_empty());

    let mut tracker = LowBatteryAlertTracker::new();
    let crossed = tracker.unnotified_crossed_thresholds(4, "radio-1", policy);
    assert_eq!(crossed, vec![20, 5]);
    tracker.mark_notified(&crossed, "radio-1");
    tracker.rearm_recovered(10, "radio-1");
    assert_eq!(
        tracker.unnotified_crossed_thresholds(4, "radio-1", policy),
        vec![5]
    );
}

// ===========================================================================
// 5. MaidenheadLocator
// ===========================================================================

#[test]
fn maidenhead_encoding_decoding_grid_and_all_southwest_edges() {
    assert_eq!(
        encode_maidenhead(47.6062, -122.3321, MaidenheadPrecision::Field).as_deref(),
        Some("CN")
    );
    assert_eq!(
        encode_maidenhead(47.6062, -122.3321, MaidenheadPrecision::Square).as_deref(),
        Some("CN87")
    );
    assert_eq!(
        encode_maidenhead(47.6062, -122.3321, MaidenheadPrecision::Subsquare).as_deref(),
        Some("CN87uo")
    );
    let ext = encode_maidenhead(47.6062, -122.3321, MaidenheadPrecision::ExtendedSquare).unwrap();
    assert_eq!(ext.len(), 8);
    assert!(ext.starts_with("CN87uo"));

    // Boundary & invalid cases
    assert_eq!(
        encode_maidenhead(90.0, -122.3321, MaidenheadPrecision::Field).as_deref(),
        Some("CR")
    );
    assert_eq!(
        encode_maidenhead(47.6062, 180.0, MaidenheadPrecision::Field).as_deref(),
        Some("AN")
    );
    assert_eq!(
        encode_maidenhead(47.6062, 180.0 - 1e-9, MaidenheadPrecision::Subsquare).as_deref(),
        Some("RN97xo")
    );
    assert_eq!(
        encode_maidenhead(f64::NAN, 0.0, MaidenheadPrecision::Field),
        None
    );
    assert_eq!(
        encode_maidenhead(90.1, 0.0, MaidenheadPrecision::Field),
        None
    );
    assert_eq!(
        encode_maidenhead(0.0, -180.1, MaidenheadPrecision::Field),
        None
    );

    // Decode & round-trip center
    let bounds = decode_maidenhead(&ext).unwrap();
    assert_eq!(bounds.precision, MaidenheadPrecision::ExtendedSquare);
    assert_eq!(
        encode_maidenhead(
            bounds.center_latitude,
            bounds.center_longitude,
            MaidenheadPrecision::ExtendedSquare
        )
        .as_deref(),
        Some(ext.as_str())
    );
    assert_eq!(decode_maidenhead("ZZ00"), None);
    assert_eq!(maidenhead_spelled_out(" CN87uo "), "C N 8 7 u o");

    // Exhaustive subsquare southwest-edge round-trip (matches MaidenheadLocatorTest.kt)
    let fields: Vec<char> = ('A'..='R').collect();
    let subs: Vec<char> = ('a'..='x').collect();
    for (fi, &fch) in fields.iter().enumerate() {
        for sq in 0..10usize {
            for (si, &sch) in subs.iter().enumerate() {
                let lon =
                    -180.0 + (fi as f64) * 20.0 + (sq as f64) * 2.0 + (si as f64) * (5.0 / 60.0);
                let expected_lon = format!("{fch}A{sq}0{sch}a");
                assert_eq!(
                    encode_maidenhead(-90.0, lon, MaidenheadPrecision::Subsquare).as_deref(),
                    Some(expected_lon.as_str())
                );
                let lat =
                    -90.0 + (fi as f64) * 10.0 + (sq as f64) * 1.0 + (si as f64) * (2.5 / 60.0);
                let expected_lat = format!("A{fch}0{sq}a{sch}");
                assert_eq!(
                    encode_maidenhead(lat, -180.0, MaidenheadPrecision::Subsquare).as_deref(),
                    Some(expected_lat.as_str())
                );
            }
        }
    }

    // Grid builder & antimeridian ranges
    let ranges = maidenhead_longitude_ranges(170.0, -170.0).unwrap();
    assert_eq!(ranges.len(), 2);
    let grid = build_maidenhead_grid(47.0, 48.0, -123.0, -122.0, 400.0, 400.0).unwrap();
    assert!(!grid.lines.is_empty());
    assert!(!grid.labels.is_empty());
    assert!(grid.covers(
        47.0,
        48.0,
        &maidenhead_longitude_ranges(-123.0, -122.0).unwrap()
    ));
}

// ===========================================================================
// 6. Embedded 12-Locale MECP Catalog (including Korean `ko`)
// ===========================================================================

#[test]
fn mecp_all_12_locales_completeness_korean_and_pluralization() {
    let locales = mecp_supported_locales();
    assert_eq!(locales.len(), 12);
    assert_eq!(MECP_PACK_STEMS.len(), 12);
    assert!(
        locales
            .iter()
            .any(|l| l.stem == "ko" && l.language_name == "한국어")
    );
    assert!(mecp_license_text().contains("Attribution 4.0 International"));

    // Locale normalization & fallback
    assert_eq!(mecp_normalize_locale("zh-Hans"), "zh-cn");
    assert_eq!(mecp_normalize_locale("zh-Hans-CN"), "zh-cn");
    assert_eq!(mecp_normalize_locale("zh_CN"), "zh-cn");
    assert_eq!(mecp_normalize_locale("zh-Hant"), "en");
    assert_eq!(mecp_normalize_locale("zh-TW"), "en");
    assert_eq!(mecp_normalize_locale("ko-KR"), "ko");
    assert_eq!(mecp_normalize_locale("ko_KR"), "ko");
    assert_eq!(mecp_normalize_locale("uk-UA"), "uk");
    assert_eq!(mecp_normalize_locale("ja-JP"), "en");
    assert_eq!(mecp_localization_tag("zh_CN"), "zh-Hans");
    assert_eq!(mecp_preferred_localization("zh", "TW"), "zh-Hant");
    assert_eq!(mecp_preferred_localization("zh", "CN"), "zh-Hans");

    // Verify all 12 packs have all 12 categories and all 120 codes matching en.json
    let en_codes: BTreeSet<String> = mecp_all_codes("en").into_iter().map(|c| c.code).collect();
    assert_eq!(en_codes.len(), 120);
    assert_eq!(mecp_all_categories("en").len(), 12);
    for stem in MECP_PACK_STEMS {
        let codes = mecp_all_codes(stem);
        assert_eq!(codes.len(), 120, "locale {stem} code count mismatch");
        assert_eq!(
            mecp_all_categories(stem).len(),
            12,
            "locale {stem} category count mismatch"
        );
        for code in ["R03", "H07", "S07"] {
            let text = MecpCatalog::code_text(code, stem).unwrap();
            assert!(
                text.contains('[') && text.contains(']'),
                "locale {stem} code {code} missing [slot]: {text}"
            );
        }
        // R03 ETA rendering fills bracket slot for all 12 locales
        let eta_display = mecp_display_text("MECP/1/R03 15", stem);
        assert!(
            !eta_display.contains('['),
            "unfilled R03 slot in {stem}: {eta_display}"
        );
        assert!(
            eta_display.contains("15"),
            "missing 15 in {stem}: {eta_display}"
        );
        // H07 shelter count rendering fills bracket slot for all 12 locales
        let shelter_display = mecp_display_text("MECP/3/H07 4pax", stem);
        assert!(
            !shelter_display.contains('['),
            "unfilled H07 slot in {stem}: {shelter_display}"
        );
        assert!(
            shelter_display.contains('4'),
            "missing 4 in {stem}: {shelter_display}"
        );
    }

    // Verify Korean ko.json has EVERY exact JSON key from en.json (codes, severities, categories, ui)
    let en_json: serde_json::Value =
        serde_json::from_str(include_str!("../src/mecp_locales/en.json")).unwrap();
    let ko_json: serde_json::Value =
        serde_json::from_str(include_str!("../src/mecp_locales/ko.json")).unwrap();
    for section in ["severities", "categories", "codes", "ui"] {
        let en_keys: BTreeSet<&str> = en_json[section]
            .as_object()
            .unwrap()
            .keys()
            .map(String::as_str)
            .collect();
        let ko_keys: BTreeSet<&str> = ko_json[section]
            .as_object()
            .unwrap()
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(
            en_keys, ko_keys,
            "ko.json section '{section}' keys differ from en.json"
        );
    }

    // Canonical English reading & display
    let canonical = "MECP/0/M01 M02 T04 3pax 48.8566,2.3522 @1430 @en";
    let expected_en = [
        "MAYDAY",
        "Injury",
        "Unconscious person",
        "Flooding",
        "3 people",
        "14:30",
        "48.8566,2.3522 @en",
    ]
    .join("\n");
    assert_eq!(
        mecp_reading(canonical, "en").as_deref(),
        Some(expected_en.as_str())
    );
    assert_eq!(
        mecp_display_text(canonical, "en"),
        expected_en.replace('\n', " ")
    );
    assert_eq!(
        mecp_display_text("MECP/1/R03 15", "en"),
        "URGENT ETA 15 minutes"
    );
    assert_eq!(
        mecp_display_text("MECP/1/R03 2h", "en"),
        "URGENT ETA 2 hours"
    );
    assert_eq!(
        mecp_display_text("MECP/1/R03 1h30min", "en"),
        "URGENT ETA 1 hour, 30 minutes"
    );
    assert!(mecp_display_text("MECP/1/R03 near", "en").contains("[time]"));
    assert!(mecp_display_text("MECP/3/H07 4pax", "en").contains("Have shelter / space for 4pax"));

    // Korean rendering, slots, quantity & ETA
    let ko_canonical = mecp_display_text("MECP/0/M01 3pax", "ko-KR");
    assert!(ko_canonical.contains("메이데이"));
    assert!(ko_canonical.contains("부상"));
    assert!(ko_canonical.contains("3명"));
    assert_eq!(
        mecp_display_text("MECP/1/R03 1h30min", "ko"),
        "긴급 도착 예정 1시간 30분"
    );
    assert_eq!(
        mecp_display_text("MECP/3/H07 4pax", "ko"),
        "일반 4명용 대피소 / 공간 있음 4명"
    );
    assert_eq!(
        mecp_display_text("MECP/0/Z99", "ko"),
        "메이데이 Z99: 알 수 없는 코드"
    );
    assert_eq!(
        mecp_ui_string("unknown_code", "ko").as_deref(),
        Some("알 수 없는 코드")
    );
    assert_eq!(
        MecpCatalog::severity_info(MecpSeverity::Mayday, "ko").local,
        "메이데이"
    );

    // Slavic & all-locale quantity pluralization
    let quantity_cases = [
        (1, "en", "1 person"),
        (3, "en", "3 people"),
        (1, "de", "1 Person"),
        (3, "de", "3 Personen"),
        (1, "es", "1 persona"),
        (3, "es", "3 personas"),
        (0, "fr", "0 personne"),
        (1, "fr", "1 personne"),
        (3, "fr", "3 personnes"),
        (1, "it", "1 persona"),
        (3, "it", "3 persone"),
        (1, "nl", "1 persoon"),
        (3, "nl", "3 personen"),
        (1, "pt", "1 pessoa"),
        (3, "pt", "3 pessoas"),
        (1, "zh-Hans", "1 人"),
        (3, "zh-Hans", "3 人"),
        (1, "ko", "1명"),
        (3, "ko", "3명"),
        (1, "pl", "1 osoba"),
        (2, "pl", "2 osoby"),
        (5, "pl", "5 osób"),
        (21, "pl", "21 osób"),
        (22, "pl", "22 osoby"),
        (1, "ru", "1 человек"),
        (2, "ru", "2 человека"),
        (5, "ru", "5 человек"),
        (21, "ru", "21 человек"),
        (22, "ru", "22 человека"),
        (1, "uk", "1 людина"),
        (2, "uk", "2 людини"),
        (5, "uk", "5 людей"),
        (21, "uk", "21 людина"),
        (22, "uk", "22 людини"),
    ];
    for (count, locale, expected) in quantity_cases {
        assert_eq!(
            mecp_quantity_line(count, locale),
            expected,
            "{locale} {count}"
        );
    }
    // Overflow guard on ETA
    assert_eq!(mecp_eta_text(i64::MAX, "en"), i64::MAX.to_string());

    // Unified code_description & localized / multi-locale searchable_text
    assert_eq!(code_description("M01"), Some("Injury"));
    assert_eq!(code_description("Z99"), None);
    let en_search = searchable_text("MECP/0/M01").unwrap();
    assert!(en_search.contains("MAYDAY") && en_search.contains("Injury"));
    let ko_search = searchable_text_localized("MECP/0/M01", "ko").unwrap();
    assert!(
        ko_search.contains("메이데이")
            && ko_search.contains("부상")
            && ko_search.contains("Injury")
    );
    let all_search = searchable_text_all_locales("MECP/0/M01").unwrap();
    assert!(
        all_search.contains("Verletzung")
            && all_search.contains("受伤")
            && all_search.contains("부상")
    );
    assert!(mecp_contains_matching_phrase(&["부상".to_owned()], "ko"));
    assert!(mecp_contains_matching_phrase(&["injury".to_owned()], "ko"));
    assert!(mecp_can_read(canonical));
    assert!(!mecp_can_read("hello"));
    assert_eq!(mecp_presented_reading("hello", "en").reading, None);
}

// ===========================================================================
// 7. RadioOptions & ProtocolLimits Helpers
// ===========================================================================

#[test]
fn radio_options_and_rx_log_frame_byte_count() {
    assert_eq!(STANDARD_LORA_BANDWIDTHS_HZ.len(), 10);
    assert_eq!(nearest_lora_bandwidth_hz(7_799), 7_800);
    assert_eq!(nearest_lora_bandwidth_hz(7_801), 7_800);
    assert_eq!(nearest_lora_bandwidth_hz(125_000), 125_000);
    assert_eq!(nearest_lora_bandwidth_hz(999_999), 500_000);
    assert_eq!(format_lora_bandwidth_khz(7_800), "7.8");
    assert_eq!(format_lora_bandwidth_khz(31_250), "31.25");
    assert_eq!(format_lora_bandwidth_khz(125_000), "125");
    assert_eq!(format_lora_bandwidth_khz(500_000), "500");
    assert_eq!(format_lora_bandwidth_khz(12_345), "12.35");

    // 139 composed bytes + 5 plaintext header = 144 (9 AES blocks) + 3 payload + 2 hdr + 4 transport + 1 hop + 3 rxlog push = 157?
    // Wait: let's verify exact formula from ProtocolLimits.swift:
    // plaintext = 5 + 139 = 144 -> padded = 144 -> payload = 1 + 2 + 144 = 147
    // raw = 2 + 4 + 1 + 147 = 154 -> + 3 = 157 (<= 172 budget); at 140 bytes -> plaintext 145 -> padded 160 -> 173 (> 172!)
    assert_eq!(group_text_rx_log_frame_byte_count(139, true, 1), 157);
    assert!(group_text_rx_log_frame_byte_count(139, true, 1) <= RX_LOG_HEARD_REPEAT_FRAME_BUDGET);
    assert_eq!(group_text_rx_log_frame_byte_count(140, true, 1), 173);
    assert!(group_text_rx_log_frame_byte_count(140, true, 1) > RX_LOG_HEARD_REPEAT_FRAME_BUDGET);
}
