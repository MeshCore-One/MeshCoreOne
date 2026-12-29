#![forbid(unsafe_code)]

use mc1_codecs::grapheme::{graphemes, is_emoji_grapheme, truncate_graphemes};
use mc1_codecs::media::{
    Base91Error, ChannelMessagePreflightError, MAX_COMPOSED_CHANNEL_TEXT_BYTES,
    MAXIMUM_CHANNEL_DATA_BYTES, MCO_IMAGE_APP_DATA_TYPE, MessageTransport,
    channel_app_data_envelope_framed_len, classify_channel_datagram_for_transport,
    clean_mesh_seq_name, decode_base91, decode_channel_app_data_envelope, encode_base91,
    encode_channel_app_data_envelope, is_base91_text, max_channel_text_bytes,
    max_composed_channel_text_bytes, max_composed_channel_text_bytes_for_name, mesh_seq_data_field,
    parse_channel_mesh_seq, prepare_channel_message,
};
use mc1_codecs::reactions::{
    MCO_EMOJI_TABLE, compute_mco_reaction_hash, format_reaction_summary, generate_message_hash,
    generate_untimed_hash, is_reaction_text, parse_channel_reaction, parse_dm_reaction,
    parse_mco_reaction,
};

#[test]
fn prepare_channel_message_enforces_fw11_165b_datagram_and_139b_composed_text_budget() {
    assert_eq!(max_channel_text_bytes("Alice"), 153);
    assert_eq!(max_channel_text_bytes(&"X".repeat(40)), 127);
    assert_eq!(max_composed_channel_text_bytes(5), 132);
    assert_eq!(max_composed_channel_text_bytes(40), 106);
    assert_eq!(max_composed_channel_text_bytes_for_name("Alice"), 132);
    assert_eq!(
        max_composed_channel_text_bytes_for_name(&"X".repeat(40)),
        106
    );

    let exact_plain = "a".repeat(132);
    let ok_plain = prepare_channel_message(&exact_plain, "Alice", 10, false).unwrap();
    assert_eq!(ok_plain.canonical_text, exact_plain);
    assert!(ok_plain.force_group_text);
    assert_eq!(ok_plain.wire_byte_count, 132);
    assert_eq!(ok_plain.max_wire_bytes, 132);

    let over_plain = "a".repeat(133);
    assert_eq!(
        prepare_channel_message(&over_plain, "Alice", 10, false),
        Err(ChannelMessagePreflightError::MessageTooLong {
            max: 132,
            actual: 133,
        })
    );

    let small_im4 = format!("im4:{}", encode_base91(&[0x00; 4]));
    assert_eq!(
        prepare_channel_message(&small_im4, "Alice", 10, false),
        Err(ChannelMessagePreflightError::ChannelDataUnsupported)
    );
    let ok_im4 = prepare_channel_message(&format!("  {small_im4}  "), "Alice", 11, false).unwrap();
    assert_eq!(ok_im4.canonical_text, small_im4);
    assert_eq!(ok_im4.sender_node_name.as_deref(), Some("Alice"));
    assert!(!ok_im4.force_group_text);
    assert_eq!(ok_im4.max_wire_bytes, MAXIMUM_CHANNEL_DATA_BYTES as u32);
    assert_eq!(
        prepare_channel_message(&small_im4, "", 11, false),
        Err(ChannelMessagePreflightError::InvalidDatagramPayload)
    );
    let ok_im4_text = prepare_channel_message(&small_im4, "", 11, true).unwrap();
    assert!(ok_im4_text.force_group_text);

    let damaged_im4 = format!("im4:{}", encode_base91(&[0x01; 8]));
    assert_eq!(
        prepare_channel_message(&damaged_im4, "Alice", 11, false),
        Err(ChannelMessagePreflightError::InvalidDatagramPayload)
    );
    assert_eq!(
        prepare_channel_message(&damaged_im4, "Alice", 11, true),
        Err(ChannelMessagePreflightError::InvalidDatagramPayload)
    );

    let sample_im3 = "im3:g/5WjAL`NA";
    let promoted = prepare_channel_message(sample_im3, "Alice", 11, false).unwrap();
    assert!(promoted.canonical_text.starts_with("im4:"));
    assert!(!promoted.force_group_text);
    assert_eq!(promoted.sender_node_name.as_deref(), Some("Alice"));
    assert_eq!(promoted.max_wire_bytes, MAXIMUM_CHANNEL_DATA_BYTES as u32);
    assert_eq!(
        prepare_channel_message(sample_im3, "", 11, false),
        Err(ChannelMessagePreflightError::InvalidDatagramPayload)
    );
    let legacy_im3 = prepare_channel_message(sample_im3, "Alice", 10, false).unwrap();
    assert_eq!(legacy_im3.canonical_text, sample_im3);
    assert!(legacy_im3.force_group_text);
    let forced_im3 = prepare_channel_message(sample_im3, "Alice", 11, true).unwrap();
    assert_eq!(forced_im3.canonical_text, sample_im3);
    assert!(forced_im3.force_group_text);

    let damaged_im3 = format!("im3:{}", encode_base91(&[0x13, 0x00, 0x00, 0x00, 0x1F]));
    assert_eq!(
        prepare_channel_message(&damaged_im3, "Alice", 11, true),
        Err(ChannelMessagePreflightError::InvalidDatagramPayload)
    );
    assert_eq!(
        prepare_channel_message(&damaged_im3, "Alice", 10, false),
        Err(ChannelMessagePreflightError::InvalidDatagramPayload)
    );
    let unsupported_im5 = format!("im5:{}", encode_base91(&[0x15, 0x00, 0x01]));
    assert_eq!(
        prepare_channel_message(&unsupported_im5, "Alice", 11, true),
        Err(ChannelMessagePreflightError::InvalidDatagramPayload)
    );

    let mut oversized_v4_body = vec![0x00u8, 0, 0, 0, 1, 0x9C, 0x01];
    oversized_v4_body.extend(std::iter::repeat_n(b't', 156));
    let oversized_im4 = format!("im4:{}", encode_base91(&oversized_v4_body));
    assert!(matches!(
        prepare_channel_message(&oversized_im4, "Alice", 11, false),
        Err(ChannelMessagePreflightError::MessageTooLong {
            max: MAXIMUM_CHANNEL_DATA_BYTES,
            actual,
        }) if actual > MAXIMUM_CHANNEL_DATA_BYTES
    ));

    let short_sq = "  sq1:#fKAyc7W0pXd1Em&+\"uJPY\"  ";
    let modern_sq = prepare_channel_message(short_sq, "Alice", 11, false).unwrap();
    assert_eq!(modern_sq.canonical_text, "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"");
    assert_eq!(modern_sq.sender_node_name.as_deref(), Some("Alice"));
    assert!(!modern_sq.force_group_text);

    let legacy_sq = prepare_channel_message(short_sq, "Alice", 10, false).unwrap();
    assert_eq!(legacy_sq.canonical_text, "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"");
    assert_eq!(legacy_sq.sender_node_name, None);
    assert!(legacy_sq.force_group_text);

    let mut long_song_raw = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();
    long_song_raw[2] |= 0x10;
    let long_title = vec![b'T'; 120];
    long_song_raw.push(7);
    long_song_raw.push(long_title.len() as u8);
    long_song_raw.extend_from_slice(&long_title);
    let long_sq = format!("sq1:{}", encode_base91(&long_song_raw));
    assert!(long_sq.len() > max_composed_channel_text_bytes_for_name("Alice"));
    assert_eq!(
        prepare_channel_message(&long_sq, "Alice", 10, false),
        Err(ChannelMessagePreflightError::ChannelDataUnsupported)
    );
    assert!(prepare_channel_message(&long_sq, "Alice", 11, false).is_ok());

    let mut huge_song_raw = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();
    huge_song_raw[2] |= 0x10;
    let huge_title = vec![b'Z'; 150];
    huge_song_raw.push(7);
    huge_song_raw.push(0x80 | (huge_title.len() as u8 & 0x7F));
    huge_song_raw.push((huge_title.len() >> 7) as u8);
    huge_song_raw.extend_from_slice(&huge_title);
    let huge_sq = format!("sq1:{}", encode_base91(&huge_song_raw));
    assert!(matches!(
        prepare_channel_message(&huge_sq, "Alice", 11, false),
        Err(ChannelMessagePreflightError::MessageTooLong {
            max: MAXIMUM_CHANNEL_DATA_BYTES,
            actual,
        }) if actual > MAXIMUM_CHANNEL_DATA_BYTES
    ));

    let encoded = encode_channel_app_data_envelope(&[0x14, 0x01, 0x02], "Alice");
    assert_eq!(channel_app_data_envelope_framed_len(3, 5), encoded.len());
    let (sender_name, app_payload) =
        decode_channel_app_data_envelope(&encoded).expect("valid envelope");
    assert_eq!(sender_name, "Alice");
    assert_eq!(app_payload, &[0x14, 0x01, 0x02]);
    assert!(decode_channel_app_data_envelope(&[0x80, 0x00, 0x01]).is_none());
    assert!(decode_channel_app_data_envelope(&[0x81, 0x81, 0x81, 0x81, 0x01, 0x41]).is_none());
}

#[test]
fn channel_139_byte_ceiling_prevents_172b_legacy_log_rx_data_overflow() {
    use meshcore::{
        AES_BLOCK_LEN, InboundPacket, LEGACY_MAX_FRAME_PAYLOAD_LEN, LOG_RX_DATA_HEADER_LEN,
        MAC_LEN, PayloadType, ResponseCode, RouteType, RxLogPath, parse_packet,
    };

    let build_regional_1hop_grp_txt_log_rx_frame = |composed_text_bytes: usize| -> Vec<u8> {
        let plaintext_unpadded_len = 4 + 1 + composed_text_bytes;
        let ciphertext_len = plaintext_unpadded_len.div_ceil(AES_BLOCK_LEN) * AES_BLOCK_LEN;
        let rf_header = (PayloadType::GroupText.as_byte() << 2) | RouteType::TcFlood.as_byte();
        let mut frame = Vec::new();
        frame.push(ResponseCode::LogData.as_byte());
        frame.push(20u8);
        frame.push((-70i8) as u8);
        assert_eq!(frame.len(), LOG_RX_DATA_HEADER_LEN);
        frame.push(rf_header);
        frame.extend_from_slice(&[0x12, 0x34, 0x56, 0x78]);
        frame.push(1u8);
        frame.push(0xAAu8);
        frame.push(0x42u8);
        frame.extend(std::iter::repeat_n(0xBBu8, MAC_LEN));
        frame.extend(std::iter::repeat_n(0xCCu8, ciphertext_len));
        frame
    };

    assert_eq!(MAX_COMPOSED_CHANNEL_TEXT_BYTES, 139);
    let frame_139 = build_regional_1hop_grp_txt_log_rx_frame(139);
    let frame_140 = build_regional_1hop_grp_txt_log_rx_frame(140);

    assert_eq!(frame_139.len(), 157);
    assert!(frame_139.len() <= LEGACY_MAX_FRAME_PAYLOAD_LEN);
    assert_eq!(frame_140.len(), 173);
    assert!(frame_140.len() > LEGACY_MAX_FRAME_PAYLOAD_LEN);

    match parse_packet(&frame_139).expect("139B composed LOG_RX_DATA parses cleanly") {
        InboundPacket::RxLogData(rx) => {
            assert_eq!(rx.route_type, RouteType::TcFlood);
            assert_eq!(rx.payload_type, PayloadType::GroupText);
            assert!(matches!(rx.path, RxLogPath::Hops(ref p) if p.hop_count() == Some(1)));
            assert_eq!(rx.packet_payload.len(), 1 + MAC_LEN + 9 * AES_BLOCK_LEN);
        }
        other => panic!("expected RxLogData, got {other:?}"),
    }
    match parse_packet(&frame_140).expect("140B composed LOG_RX_DATA parses on modern Tier-1") {
        InboundPacket::RxLogData(rx) => {
            assert_eq!(rx.packet_payload.len(), 1 + MAC_LEN + 10 * AES_BLOCK_LEN);
        }
        other => panic!("expected RxLogData, got {other:?}"),
    }

    let sender = "Alice";
    let body_at_139 = "m".repeat(139 - sender.len() - 2);
    let body_at_140 = "m".repeat(140 - sender.len() - 2);
    assert!(prepare_channel_message(&body_at_139, sender, 14, false).is_ok());
    assert_eq!(
        prepare_channel_message(&body_at_140, sender, 14, false),
        Err(ChannelMessagePreflightError::MessageTooLong {
            max: 132,
            actual: 133,
        })
    );
}

#[test]
fn mesh_seq_v4_validates_ext_soft_drum_masks() {
    let base = decode_base91("#fKAyc7W0pXd1Em&+\"uJPY\"").unwrap();
    let byte_count =
        ((usize::from(base[0] & 0x0F) * 4) * (usize::from((base[2] >> 5) & 3) + 1)).div_ceil(8);
    assert!(byte_count >= 2);

    let mut valid = base.clone();
    valid[2] |= 0x10;
    valid.push(4);
    valid.push((2 + byte_count) as u8);
    valid.push(0);
    valid.push(0x01);
    valid.extend(std::iter::repeat_n(0xAA, byte_count));
    let valid_sq = format!("sq1:{}", encode_base91(&valid));
    assert_eq!(
        parse_channel_mesh_seq(&valid_sq).map(|(_, raw)| raw),
        Some(valid)
    );

    let mut valid_empty_mask = base.clone();
    valid_empty_mask[2] |= 0x10;
    valid_empty_mask.extend_from_slice(&[4, 2, 0, 0x00]);
    let valid_empty_sq = format!("sq1:{}", encode_base91(&valid_empty_mask));
    assert_eq!(
        parse_channel_mesh_seq(&valid_empty_sq).map(|(_, raw)| raw),
        Some(valid_empty_mask)
    );

    let mut truncated_header = base.clone();
    truncated_header[2] |= 0x10;
    truncated_header.extend_from_slice(&[4, 1, 0]);
    assert_eq!(
        parse_channel_mesh_seq(&format!("sq1:{}", encode_base91(&truncated_header))),
        None
    );

    let mut truncated_mask_bytes = base.clone();
    truncated_mask_bytes[2] |= 0x10;
    truncated_mask_bytes.push(4);
    truncated_mask_bytes.push((2 + byte_count - 1) as u8);
    truncated_mask_bytes.push(0);
    truncated_mask_bytes.push(0x01);
    truncated_mask_bytes.extend(std::iter::repeat_n(0xAA, byte_count - 1));
    assert_eq!(
        parse_channel_mesh_seq(&format!("sq1:{}", encode_base91(&truncated_mask_bytes))),
        None
    );

    let mut trailing_after_valid = base;
    trailing_after_valid[2] |= 0x10;
    trailing_after_valid.extend_from_slice(&[4, 3, 0, 0x00, 1]);
    assert_eq!(
        parse_channel_mesh_seq(&format!("sq1:{}", encode_base91(&trailing_after_valid))),
        None
    );
}

#[test]
fn base91_grapheme_emoji_and_reactions_invariants() {
    assert!(!is_base91_text("") && is_base91_text("ABC!") && !is_base91_text("AB-C"));
    for len in 0..=64 {
        let data: Vec<u8> = (0..len).map(|i| ((i * 73) & 0xFF) as u8).collect();
        let enc = encode_base91(&data);
        assert_eq!(decode_base91(&enc).unwrap(), data);
    }
    assert_eq!(decode_base91("A-B"), Err(Base91Error::InvalidCharacter));

    for &emoji in MCO_EMOJI_TABLE {
        assert!(
            is_emoji_grapheme(emoji),
            "MCO_EMOJI_TABLE entry must classify as emoji: {emoji:?}"
        );
    }
    assert!(
        is_emoji_grapheme("⌚")
            && is_emoji_grapheme("⌚\u{FE0F}")
            && !is_emoji_grapheme("⌚\u{FE0E}")
            && !is_emoji_grapheme("⌚\u{0301}")
            && !is_emoji_grapheme("❤\u{FE0E}")
            && !is_emoji_grapheme("♠")
            && !is_emoji_grapheme("▶")
            && !is_emoji_grapheme("✔")
            && !is_emoji_grapheme("★")
            && is_emoji_grapheme("❤️")
            && is_emoji_grapheme("♠️")
            && !is_emoji_grapheme("a\u{0301}")
            && !is_emoji_grapheme("1\u{0301}")
            && !is_emoji_grapheme("#\u{0301}")
            && !is_emoji_grapheme("*\u{0301}")
            && !is_emoji_grapheme("1\u{FE0F}")
            && !is_emoji_grapheme("1\u{FE0E}")
            && is_emoji_grapheme("1\u{20E3}")
            && is_emoji_grapheme("1️⃣")
            && is_emoji_grapheme("#️⃣")
            && is_emoji_grapheme("*️⃣")
            && is_emoji_grapheme("🀄")
            && is_emoji_grapheme("🇺🇸")
    );
    assert_eq!(
        graphemes("a\u{007F}\u{0301}b").collect::<Vec<_>>(),
        vec!["a", "\u{007F}", "\u{0301}", "b"]
    );
    assert_eq!(graphemes("🇺🇸🇺🇸").collect::<Vec<_>>(), vec!["🇺🇸", "🇺🇸"]);
    assert_eq!(graphemes("क\u{094D}ष").count(), 1);
    assert_eq!(graphemes("क\u{093C}\u{094D}\u{200D}ष").count(), 1);
    assert_eq!(graphemes("क\u{094D}\u{200C}ष").count(), 2);
    assert_eq!(graphemes("❤️‍🔥").count(), 1);
    assert_eq!(graphemes("👍🏻👩‍🚀").count(), 2);
    assert_eq!(truncate_graphemes("👍🏻👩‍🚀abc", 2), "👍🏻👩‍🚀");

    let valid_body = "#fKAyc7W0pXd1Em&+\"uJPY\"";
    let valid_raw = decode_base91(valid_body).unwrap();
    assert_eq!(
        parse_channel_mesh_seq(&format!("\u{200B} sq1:\u{FEFF}{valid_body}\u{200D} "))
            .map(|(_, raw)| raw),
        Some(valid_raw.clone())
    );
    assert_eq!(parse_channel_mesh_seq(&format!("sq1: {valid_body}")), None);
    assert_eq!(parse_channel_mesh_seq("sq1:A"), None);
    let invalid_song = format!("sq1:{}", encode_base91(&[0x41, 0x01, 0x02]));
    assert_eq!(parse_channel_mesh_seq(&invalid_song), None);

    let sq = format!("sq1:{valid_body}");
    let sender = "  Alice \u{200B}  ";
    let df = mesh_seq_data_field(&sq, sender, 1_700_000_000).unwrap();
    assert_eq!(
        (df[0] as usize, &df[1..1 + sender.len()]),
        (sender.len(), sender.as_bytes())
    );
    let img_v4 = format!("  im4:{}  ", encode_base91(&[1, 2, 3]));
    let transport =
        MessageTransport::infer(Some(1), true, &img_v4, None, Some("Bob"), Some("out-ID"));
    assert_eq!(
        classify_channel_datagram_for_transport(transport, &img_v4, 100, None, Some("Bob"))
            .map(|(t, _)| t),
        Some(MCO_IMAGE_APP_DATA_TYPE)
    );
    assert_eq!(clean_mesh_seq_name("\u{FEFF}\u{200E}\u{001F}  "), "");

    let hash = generate_message_hash("hello mesh", 1_700_000_000);
    assert_eq!(hash.len(), 8);
    assert_eq!(generate_untimed_hash(b"payload").len(), 8);

    let dm_wire = format!("👍\n{hash}");
    assert!(is_reaction_text(&dm_wire, true));
    let dm = parse_dm_reaction(&dm_wire).unwrap();
    assert_eq!(
        (dm.emoji.as_str(), dm.message_hash.as_str()),
        ("👍", hash.as_str())
    );

    let ch_wire = format!("@[Alice]🔥\n{hash}");
    assert!(is_reaction_text(&ch_wire, false));
    let ch = parse_channel_reaction(&ch_wire).unwrap();
    assert_eq!(
        (
            ch.target_sender.as_str(),
            ch.emoji.as_str(),
            ch.message_hash.as_str()
        ),
        ("Alice", "🔥", hash.as_str())
    );

    let mco_hash = compute_mco_reaction_hash(1_700_000_000, Some("Alice"), "hello mesh");
    let mco = parse_mco_reaction(&format!("r:{mco_hash}:00")).unwrap();
    assert_eq!(
        (mco.emoji.as_str(), mco.dart_hash.as_str()),
        ("👍", mco_hash.as_str())
    );
    assert_eq!(
        format_reaction_summary([("🔥", 20.0), ("👍", 10.0), ("🔥", 5.0)]).as_deref(),
        Some("🔥:2,👍:1")
    );
}

#[test]
fn matches_derive_uuid_and_channel_dedup_vectors() {
    use mc1_codecs::{
        DeviceId, PublicKey, derive_device_id, derive_device_uuid_bytes, format_uuid_upper,
        parse_uuid, room_message_dedup_key,
    };
    use meshcore::decode_hex;
    use serde_json::Value;

    let raw = include_str!("../../../fixtures/identity/derive-uuid.json");
    let root: Value = serde_json::from_str(raw).unwrap();
    let vectors = root["vectors"].as_array().unwrap();
    assert!(!vectors.is_empty());

    for entry in vectors {
        let key_bytes = decode_hex(entry["publicKeyHex"].as_str().unwrap()).unwrap();
        let expected_uuid = entry["uuid"].as_str().unwrap();

        let uuid_bytes = derive_device_uuid_bytes(&key_bytes);
        assert_eq!(format_uuid_upper(&uuid_bytes), expected_uuid);

        let pk = PublicKey(key_bytes.try_into().unwrap());
        assert_eq!(derive_device_id(&pk), DeviceId(uuid_bytes));
    }

    let sample = [
        0x72, 0xCD, 0x6E, 0x84, 0x22, 0xC4, 0x07, 0xFB, 0x6D, 0x09, 0x86, 0x90, 0xF1, 0x13, 0x0B,
        0x7D,
    ];
    let formatted = format_uuid_upper(&sample);
    assert_eq!(formatted, "72CD6E84-22C4-07FB-6D09-8690F1130B7D");
    assert_eq!(parse_uuid(&formatted), Some(sample));
    assert_eq!(parse_uuid(&formatted.to_ascii_lowercase()), Some(sample));
    assert_eq!(parse_uuid("72CD6E84-22C4-07FB-6D09-8690F1130B7"), None);
    assert_eq!(parse_uuid("72CD6E84X22C4-07FB-6D09-8690F1130B7D"), None);
    assert_eq!(parse_uuid("72CD6E84-22C4-07FB-6D09-8690F1130B7G"), None);

    let dedup_raw = include_str!("../../../fixtures/channel/dedup-vectors.json");
    let dedup_vectors: Value = serde_json::from_str(dedup_raw).unwrap();
    for entry in dedup_vectors.as_array().unwrap() {
        let label = entry["label"].as_str().unwrap();
        let timestamp = u32::try_from(entry["timestamp"].as_u64().unwrap()).unwrap();
        let author = decode_hex(entry["authorHex"].as_str().unwrap()).unwrap();
        let text = entry["text"].as_str().unwrap();
        let expected_key = entry["key"].as_str().unwrap();
        assert_eq!(
            room_message_dedup_key(timestamp, &author, text),
            expected_key,
            "{label}"
        );
    }
}

#[test]
fn matches_log_redaction_vectors_and_idempotency() {
    use mc1_codecs::log_redaction::{cli_command, cli_response, node_name, redact_text};
    use serde_json::Value;

    let raw = include_str!("../../../fixtures/logging/redaction-vectors.json");
    let root: Value = serde_json::from_str(raw).unwrap();

    let cli_commands = root["cli_command"].as_array().unwrap();
    assert!(!cli_commands.is_empty());
    for entry in cli_commands {
        let label = entry["label"].as_str().unwrap();
        let input = entry["input"].as_str().unwrap();
        let expected = entry["expected"].as_str().unwrap();
        assert_eq!(cli_command(input), expected, "cli_command:{label}");
    }

    let cli_responses = root["cli_response"].as_array().unwrap();
    assert!(!cli_responses.is_empty());
    for entry in cli_responses {
        let label = entry["label"].as_str().unwrap();
        let response = entry["response"].as_str().unwrap();
        let command = entry["command"].as_str();
        let max_graphemes = usize::try_from(entry["max_graphemes"].as_u64().unwrap()).unwrap();
        let expected = entry["expected"].as_str().unwrap();
        assert_eq!(
            cli_response(response, command, max_graphemes),
            expected,
            "cli_response:{label}"
        );
    }

    let redact_cases = root["redact_text"].as_array().unwrap();
    assert!(!redact_cases.is_empty());
    for entry in redact_cases {
        let label = entry["label"].as_str().unwrap();
        let input = entry["input"].as_str().unwrap();
        let expected = entry["expected"].as_str().unwrap();
        let first = redact_text(input);
        assert_eq!(first, expected, "redact_text:{label}");
        assert_eq!(
            redact_text(&first),
            first,
            "redact_text idempotency:{label}"
        );
    }

    let node_names = root["node_name"].as_array().unwrap();
    assert!(!node_names.is_empty());
    for entry in node_names {
        let label = entry["label"].as_str().unwrap();
        let input = entry["input"].as_str().unwrap();
        let expected = entry["expected"].as_str().unwrap();
        assert_eq!(node_name(input), expected, "node_name:{label}");
    }
}

#[test]
fn channel_secret_seed_and_zc_vcontact_public_key_invariants() {
    use mc1_codecs::{ChannelSecret16, Seed32, zc_vcontact_public_key};
    use meshcore::Secret;

    let ch = ChannelSecret16::new([0xAB; 16]);
    assert_eq!(ch.as_bytes(), &[0xAB; 16]);
    assert_eq!(format!("{ch:?}"), "ChannelSecret16([REDACTED])");
    let ch_secret: Secret<[u8; 16]> = ch.clone().into();
    assert_eq!(&*ch_secret, &[0xAB; 16]);
    assert_eq!(ChannelSecret16::from(ch_secret), ch);

    let seed = Seed32::new([0xCD; 32]);
    assert_eq!(seed.as_bytes(), &[0xCD; 32]);
    assert_eq!(format!("{seed:?}"), "Seed32([REDACTED])");
    let seed_secret: Secret<[u8; 32]> = seed.clone().into();
    assert_eq!(&*seed_secret, &[0xCD; 32]);
    assert_eq!(Seed32::from(seed_secret), seed);

    assert_eq!(zc_vcontact_public_key(&[0x11; 31]), None);
    assert_eq!(zc_vcontact_public_key(&[0x11; 33]), None);
    let self_pk = [0x42u8; 32];
    let vpk = zc_vcontact_public_key(&self_pk).expect("32-byte key derives vcontact");
    assert_ne!(vpk, self_pk);
    assert_eq!(zc_vcontact_public_key(&self_pk), Some(vpk));
}

#[test]
fn sha256_wire_dedup_keys_are_domain_separated_and_framed() {
    use mc1_codecs::media::{MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE};
    use mc1_codecs::{
        channel_datagram_dedup_key, channel_text_dedup_key, direct_message_dedup_key,
    };
    use std::collections::HashSet;

    let secret_a = [0x11u8; 16];
    let secret_b = [0x22u8; 16];
    let ts = 1_700_000_123u32;

    let k_none = channel_text_dedup_key(&secret_a, ts, None, "a:b");
    let k_empty = channel_text_dedup_key(&secret_a, ts, Some(""), "a:b");
    let k_split_1 = channel_text_dedup_key(&secret_a, ts, Some("a"), ":b");
    let k_split_2 = channel_text_dedup_key(&secret_a, ts, Some("a:b"), "");
    let k_other_secret = channel_text_dedup_key(&secret_b, ts, Some("a:b"), "");
    let k_other_ts = channel_text_dedup_key(&secret_a, ts + 1, Some("a:b"), "");

    let keys = [
        &k_none,
        &k_empty,
        &k_split_1,
        &k_split_2,
        &k_other_secret,
        &k_other_ts,
    ];
    for key in keys {
        assert_eq!(key.len(), 64);
        assert!(
            key.bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        );
    }
    let unique: HashSet<&String> = keys.into_iter().collect();
    assert_eq!(unique.len(), 6);
    assert_eq!(k_none, channel_text_dedup_key(&secret_a, ts, None, "a:b"));

    let dg_img =
        channel_datagram_dedup_key(&secret_a, MCO_IMAGE_APP_DATA_TYPE, &[0x05, 0x41, 0x14]);
    let dg_seq = channel_datagram_dedup_key(&secret_a, MESH_SEQ_APP_DATA_TYPE, &[0x05, 0x41, 0x14]);
    let dg_img_b =
        channel_datagram_dedup_key(&secret_b, MCO_IMAGE_APP_DATA_TYPE, &[0x05, 0x41, 0x14]);
    let dg_img_other =
        channel_datagram_dedup_key(&secret_a, MCO_IMAGE_APP_DATA_TYPE, &[0x05, 0x41, 0x15]);
    assert_eq!(dg_img.len(), 64);
    assert_ne!(dg_img, dg_seq);
    assert_ne!(dg_img, dg_img_b);
    assert_ne!(dg_img, dg_img_other);

    let prefix_a = [0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF];
    let prefix_b = [0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0x00];
    let dm_plain = direct_message_dedup_key(&prefix_a, ts, 0, "hello");
    let dm_cli = direct_message_dedup_key(&prefix_a, ts, 1, "hello");
    let dm_other_prefix = direct_message_dedup_key(&prefix_b, ts, 0, "hello");
    let dm_other_ts = direct_message_dedup_key(&prefix_a, ts + 1, 0, "hello");
    let dm_other_body = direct_message_dedup_key(&prefix_a, ts, 0, "hello!");
    assert_eq!(dm_plain.len(), 64);
    let dm_set: HashSet<&String> = [
        &dm_plain,
        &dm_cli,
        &dm_other_prefix,
        &dm_other_ts,
        &dm_other_body,
    ]
    .into_iter()
    .collect();
    assert_eq!(dm_set.len(), 5);
}

#[test]
fn inline_media_classifier_and_mecp_searchable_text_and_reaction_entries() {
    use mc1_codecs::mecp::{code_description, searchable_text};
    use mc1_codecs::media::has_inline_media_text;
    use mc1_codecs::reactions::{
        ReactionSummaryEntry, build_reaction_summary_entries, format_reaction_summary_entries,
        parse_reaction_summary,
    };

    assert!(has_inline_media_text("im3:ABCD"));
    assert!(has_inline_media_text("  im4:ABCD  "));
    assert!(has_inline_media_text("sq1:ABCD"));
    assert!(has_inline_media_text("Check this tune sq1:ABCD."));
    assert!(has_inline_media_text("Tune \u{200B}sq1:AB\u{201C}CD!"));
    assert!(!has_inline_media_text("hello plain world"));
    assert!(!has_inline_media_text("sq1:"));
    assert!(!has_inline_media_text("sq1:   "));
    assert!(!has_inline_media_text("foosq1:ABCD"));
    assert!(!has_inline_media_text("sq1:bad'quote"));
    assert!(!has_inline_media_text("im99:ABCD"));
    assert!(!has_inline_media_text(&format!("sq1:{}", "A".repeat(241))));

    assert_eq!(code_description("M01"), Some("Injury"));
    assert_eq!(code_description("Z99"), None);
    let mecp_search = searchable_text("MECP/0/M01 T01 2pax ridge").unwrap();
    assert!(mecp_search.contains("MECP/0/M01 T01 2pax ridge"));
    assert!(mecp_search.contains("MAYDAY"));
    assert!(mecp_search.contains("Injury"));
    assert!(mecp_search.contains("Road blocked"));
    let private_mecp = searchable_text("MECP/3/Z99 drill note").unwrap();
    assert!(private_mecp.contains("ROUTINE"));
    assert!(private_mecp.contains("drill note"));
    assert_eq!(searchable_text("plain text"), None);
    assert_eq!(searchable_text("MECP/invalid"), None);

    let entries = build_reaction_summary_entries([("🔥", 20.0), ("👍", 10.0), ("🔥", 5.0)]);
    assert_eq!(
        entries,
        vec![
            ReactionSummaryEntry {
                emoji: "🔥".to_owned(),
                count: 2,
            },
            ReactionSummaryEntry {
                emoji: "👍".to_owned(),
                count: 1,
            },
        ]
    );
    let formatted = format_reaction_summary_entries(&entries).unwrap();
    assert_eq!(formatted, "🔥:2,👍:1");
    assert_eq!(parse_reaction_summary(&formatted), entries);
    assert!(parse_reaction_summary("").is_empty());
}
