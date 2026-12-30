use crate::common::raw::{
    FIXED_EPOCH, clock, decode_hex, drive_to_ready_with, ed25519_public_key_from_expanded,
    load_fixture, make_test_message_dto, mesh_contact_for, open_engine, rx, rx_log_frame,
    seed_device, seed_uuid, test_encrypt_channel_raw, tick,
};
use mc1_app::{EngineClock, EngineEffect, EngineInput};
use mc1_codecs::{MonotonicMillis, RadioId, UnixSeconds};
use mc1_store::backup::dto::{BroadcastDeliveryStatus, DmDeliveryStatus, MessageStatus};
use mc1_store::store::diagnostics::{
    DECRYPT_STATUS_DM_NO_MATCHING_KEY, DECRYPT_STATUS_NO_MATCHING_KEY,
    DECRYPT_STATUS_NOT_APPLICABLE, DECRYPT_STATUS_PENDING, DECRYPT_STATUS_SUCCESS,
};
use mc1_store::store::messages::MESSAGE_DIRECTION_INCOMING;
use meshcore::{ContactType, ExpandedPrivateKey, PayloadType, RouteType};

fn status_name(raw: i64) -> &'static str {
    match raw {
        DECRYPT_STATUS_NOT_APPLICABLE => "notApplicable",
        DECRYPT_STATUS_NO_MATCHING_KEY => "noMatchingKey",
        DECRYPT_STATUS_SUCCESS => "success",
        DECRYPT_STATUS_PENDING => "pending",
        DECRYPT_STATUS_DM_NO_MATCHING_KEY => "dmNoMatchingKey",
        _ => "other",
    }
}

#[test]
fn parity_rx_log_decrypt_batch_region() {
    let f = load_fixture("rx_log_decrypt_batch_region.json");
    let (_d, store, mut e) = open_engine();
    let rid = RadioId(seed_uuid(8102));
    let rec_key: [u8; 64] = decode_hex(f["recipientExpandedKeyHex"].as_str().unwrap())
        .try_into()
        .unwrap();
    let rec_pk = ed25519_public_key_from_expanded(
        ExpandedPrivateKey::from_slice(&rec_key).unwrap().as_bytes(),
    );
    let sender_pk: [u8; 32] = decode_hex(f["senderEd25519PubKeyHex"].as_str().unwrap())
        .try_into()
        .unwrap();
    let secret: [u8; 16] = decode_hex(f["channelSecretHex"].as_str().unwrap())
        .try_into()
        .unwrap();
    store
        .save_device(&seed_device(rid.0, rec_pk, "RxRadio"))
        .unwrap();

    let fx_e = f["entries"].as_array().unwrap();
    let find = |l: &str| {
        fx_e.iter()
            .find(|x| x["label"].as_str() == Some(l))
            .unwrap()
    };
    let (ch_e, dm_e) = (find("channel_success"), find("dm_success"));
    let ch_idx = ch_e["channelIndex"].as_u64().unwrap() as u8;
    let c = mesh_contact_for(sender_pk, "Sender", ContactType::Chat, 0xFF, Vec::new(), 0);
    let (g, cur, _, _) = drive_to_ready_with(
        &mut e,
        rec_pk,
        "RxRadio",
        12,
        "RAK 4631",
        Some(rec_key),
        &[c],
        &[(ch_idx, "Ops".into(), secret)],
        clock(1_000, 0),
    );

    let ops_ch_id = store
        .fetch_channel_by_index(rid.0, ch_idx)
        .unwrap()
        .unwrap()
        .id;
    let mid = seed_uuid(8150);
    store
        .save_message(&make_test_message_dto(
            mid,
            rid,
            None,
            Some(ops_ch_id),
            "hello from ops",
            f["chMsgTimestamp"].as_u64().unwrap() as u32,
            MESSAGE_DIRECTION_INCOMING,
            MessageStatus::Received,
        ))
        .unwrap();

    let (raw_ch, raw_dm, raw_sh) = (
        decode_hex(f["rawChHex"].as_str().unwrap()),
        decode_hex(f["rawDmHex"].as_str().unwrap()),
        decode_hex(f["rawShortHex"].as_str().unwrap()),
    );
    for (i, p) in [&raw_ch, &raw_dm, &raw_sh].into_iter().enumerate() {
        let _ = rx(
            &mut e,
            g,
            rx_log_frame(20, -80, p),
            EngineClock {
                monotonic: MonotonicMillis(cur.monotonic.0 + i as u64 * 10),
                unix: UnixSeconds(FIXED_EPOCH + 10 + i as u32),
            },
        );
    }
    assert_eq!(
        store.fetch_rx_log_entries(rid.0, 10_000).unwrap().len(),
        f["countBeforeFlush"].as_u64().unwrap() as usize
    );
    let fclk = EngineClock {
        monotonic: MonotonicMillis(cur.monotonic.0 + 100),
        unix: UnixSeconds(FIXED_EPOCH + 20),
    };
    assert_eq!(e.next_deadline(), None);
    let _ = tick(&mut e, fclk);
    assert_eq!(
        store.fetch_rx_log_entries(rid.0, 10_000).unwrap().len(),
        f["countAfterFlush"].as_u64().unwrap() as usize
    );

    let rows = store.fetch_rx_log_entries(rid.0, 10).unwrap();
    let get = |r: &[u8]| rows.iter().find(|x| x.raw_payload == r).unwrap();
    let (ce, de, se) = (get(&raw_ch), get(&raw_dm), get(&raw_sh));
    assert_eq!(
        (
            ce.channel_id,
            ce.channel_name.as_deref(),
            status_name(ce.decrypt_status),
            ce.sender_timestamp
        ),
        (
            Some(ops_ch_id),
            Some("Ops"),
            ch_e["decryptStatus"].as_str().unwrap(),
            ch_e["senderTimestamp"].as_i64()
        )
    );
    assert_eq!(
        (
            status_name(de.decrypt_status),
            de.sender_timestamp,
            status_name(se.decrypt_status)
        ),
        (
            dm_e["decryptStatus"].as_str().unwrap(),
            dm_e["senderTimestamp"].as_i64(),
            "notApplicable"
        )
    );

    let bclk = EngineClock {
        monotonic: MonotonicMillis(fclk.monotonic.0 + 100),
        unix: UnixSeconds(FIXED_EPOCH + 25),
    };
    let region_fx = e
        .step(
            EngineInput::UpdateKnownRegions {
                regions: vec!["cascade".into()],
            },
            bclk,
        )
        .unwrap();
    assert_eq!(e.next_deadline(), None);
    assert!(
        region_fx
            .iter()
            .any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::MessagesRegionUpdated(ids)) if ids == &vec![mid]))
    );
    assert_eq!(
        store
            .fetch_rx_log_entries(rid.0, 10)
            .unwrap()
            .into_iter()
            .find(|x| x.raw_payload == raw_ch)
            .unwrap()
            .region_scope
            .as_deref(),
        f["rxEntryRegionAfterBackfill"].as_str()
    );
    assert_eq!(
        store
            .fetch_message(mid)
            .unwrap()
            .unwrap()
            .region_scope
            .as_deref(),
        f["channelMessageRegionAfterBackfill"].as_str()
    );

    store.clear_rx_log_entries(rid.0).unwrap();
    let hdr =
        (RouteType::Flood.as_byte() & 0x03) | ((PayloadType::GroupText.as_byte() & 0x0F) << 2);
    let mut mono = bclk.monotonic.0 + 100;
    for i in 0..1_099u32 {
        mono += 1;
        let _ = rx(
            &mut e,
            g,
            rx_log_frame(12, -90, &[hdr, 0, 0x8A, i as u8, (i >> 8) as u8]),
            EngineClock {
                monotonic: MonotonicMillis(mono),
                unix: UnixSeconds(FIXED_EPOCH + 100 + i),
            },
        );
    }
    assert_eq!(
        store.fetch_rx_log_entries(rid.0, 10_000).unwrap().len(),
        1_099
    );
    mono += 1;
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(12, -90, &[hdr, 0, 0x8A, 0x4B, 0x04]),
        EngineClock {
            monotonic: MonotonicMillis(mono),
            unix: UnixSeconds(FIXED_EPOCH + 1_199),
        },
    );
    assert_eq!(
        store.fetch_rx_log_entries(rid.0, 10_000).unwrap().len(),
        f["prunedCountAfter1105Inserts"].as_u64().unwrap() as usize
    );
}

#[test]
fn rx_log_ingest_decodes_directly_batch_redecrypts_on_channel_secret_and_keeps_repeats_past_500() {
    use mc1_app::WriteOutcome;
    use mc1_store::store::messages::MESSAGE_DIRECTION_OUTGOING;

    let (_d, store, mut e) = open_engine();
    let rid = RadioId(seed_uuid(8202));
    let rec_pk = [0x33u8; 32];
    let ops_secret = [0x44u8; 16];
    let late_secret = [0x55u8; 16];
    store
        .save_device(&seed_device(rid.0, rec_pk, "RxIngestRadio"))
        .unwrap();

    let (g, cur, _, _) = drive_to_ready_with(
        &mut e,
        rec_pk,
        "RxIngestRadio",
        14,
        "RAK 4631",
        None,
        &[],
        &[(1, "Ops".into(), ops_secret)],
        clock(1_000, 600),
    );
    let ops_ch_id = store.fetch_channel_by_index(rid.0, 1).unwrap().unwrap().id;

    let old_sent_id = seed_uuid(8210);
    let old_sent_ts = FIXED_EPOCH + 1;
    let mut old_msg = make_test_message_dto(
        old_sent_id,
        rid,
        None,
        Some(ops_ch_id),
        "first echo target",
        old_sent_ts,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent),
    );
    old_msg.created_at_ms = i64::from(old_sent_ts) * 1_000;
    store.save_message(&old_msg).unwrap();
    for i in 1..520u32 {
        let mut m = make_test_message_dto(
            seed_uuid(8300 + i),
            rid,
            None,
            Some(ops_ch_id),
            &format!("filler {i}"),
            FIXED_EPOCH + 1 + i,
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent),
        );
        m.created_at_ms = i64::from(FIXED_EPOCH + 1 + i) * 1_000;
        store.save_message(&m).unwrap();
    }

    let echo_raw = test_encrypt_channel_raw(
        &ops_secret,
        old_sent_ts,
        "RxIngestRadio: first echo target",
        &[0x99],
    );
    let echo_fx = rx(
        &mut e,
        g,
        rx_log_frame(16, -82, &echo_raw),
        EngineClock {
            monotonic: MonotonicMillis(cur.monotonic.0 + 10),
            unix: UnixSeconds(FIXED_EPOCH + 610),
        },
    );
    assert!(
        echo_fx.iter().any(|fx| matches!(
            fx,
            EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, count }) if *message_id == old_sent_id && *count == 1
        )),
        "repeater echo for sent message past 500 rows must not be dropped"
    );
    let direct_rows = store.fetch_rx_log_entries(rid.0, 10).unwrap();
    assert_eq!(direct_rows.len(), 1);
    assert_eq!(direct_rows[0].decrypt_status, DECRYPT_STATUS_SUCCESS);
    assert_eq!(direct_rows[0].channel_id, Some(ops_ch_id));
    assert_eq!(direct_rows[0].channel_name.as_deref(), Some("Ops"));
    assert_eq!(
        direct_rows[0].decoded_text.as_deref(),
        Some("RxIngestRadio: first echo target")
    );
    assert_eq!(store.fetch_message_repeats(old_sent_id).unwrap().len(), 1);

    let late_ts = FIXED_EPOCH + 620;
    let late_raw =
        test_encrypt_channel_raw(&late_secret, late_ts, "Bob: secret arrived later", &[0x77]);
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(12, -88, &late_raw),
        EngineClock {
            monotonic: MonotonicMillis(cur.monotonic.0 + 20),
            unix: UnixSeconds(late_ts),
        },
    );
    let before = store
        .fetch_rx_log_entries(rid.0, 10)
        .unwrap()
        .into_iter()
        .find(|r| r.raw_payload == late_raw)
        .unwrap();
    assert_eq!(before.decrypt_status, DECRYPT_STATUS_NO_MATCHING_KEY);
    assert_eq!(before.decoded_text, None);

    let set_clk = EngineClock {
        monotonic: MonotonicMillis(cur.monotonic.0 + 180_000),
        unix: UnixSeconds(late_ts + 180),
    };
    let set_fx = e
        .step(
            EngineInput::SetChannel {
                op_id: mc1_app::RemoteOpId(901),
                channel_index: 0,
                name: "LateOps".into(),
                secret: meshcore::Secret::new(late_secret),
            },
            set_clk,
        )
        .unwrap();
    let write_id = set_fx
        .iter()
        .find_map(|fx| match fx {
            EngineEffect::Transport(mc1_app::TransportDirective::SendFrame {
                write_id, ..
            }) => Some(*write_id),
            _ => None,
        })
        .expect("SetChannel SendFrame");
    let _ = e
        .step(
            EngineInput::WriteCompleted {
                generation: g,
                write_id,
                outcome: WriteOutcome::Acked,
            },
            EngineClock {
                monotonic: MonotonicMillis(set_clk.monotonic.0 + 5),
                unix: set_clk.unix,
            },
        )
        .unwrap();
    let _ = rx(
        &mut e,
        g,
        vec![0x00],
        EngineClock {
            monotonic: MonotonicMillis(set_clk.monotonic.0 + 10),
            unix: set_clk.unix,
        },
    );

    let after = store
        .fetch_rx_log_entries(rid.0, 10)
        .unwrap()
        .into_iter()
        .find(|r| r.raw_payload == late_raw)
        .unwrap();
    let late_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
    assert_eq!(after.decrypt_status, DECRYPT_STATUS_SUCCESS);
    assert_eq!(after.channel_id, Some(late_ch_id));
    assert_eq!(after.channel_name.as_deref(), Some("LateOps"));
    assert_eq!(
        after.decoded_text.as_deref(),
        Some("Bob: secret arrived later")
    );
    assert_eq!(after.sender_timestamp, Some(i64::from(late_ts)));
    assert!(
        store
            .fetch_rx_log_entries(rid.0, 10)
            .unwrap()
            .iter()
            .all(|r| r.decrypt_status == DECRYPT_STATUS_SUCCESS)
    );

    let page0 = store.fetch_rx_log_entries_page(rid.0, 1, 0).unwrap();
    let page1 = store.fetch_rx_log_entries_page(rid.0, 1, 1).unwrap();
    assert_eq!(page0.len(), 1);
    assert_eq!(page1.len(), 1);
    assert_ne!(page0[0].id, page1[0].id);
    assert_eq!(
        page0[0].decoded_text.as_deref(),
        Some("Bob: secret arrived later")
    );
    assert_eq!(
        page1[0].decoded_text.as_deref(),
        Some("RxIngestRadio: first echo target")
    );
}

#[test]
fn verified_rx_log_advert_dm_region_echo_path_update_trace_and_lastmod_zero() {
    use crate::common::raw::{
        ack_writes, contact_frame, contact_message_frame, contacts_end_frame, contacts_start_frame,
        current_time_frame, err_frame, make_clamped_key64, message_sent_frame, ok_frame,
        seed_pubkey, test_encrypt_dm_with_shared_secret,
    };
    use curve25519_dalek::{edwards::EdwardsPoint, scalar::Scalar};
    use mc1_app::{RemoteOpId, SimpleRadioOp, extract_trace_snr};
    use mc1_store::store::messages::MESSAGE_DIRECTION_OUTGOING;
    use meshcore::{
        CommandCode, ErrorCode, ResponseCode, TextType, calc_transport_code, derive_scope_key,
        ed25519_public_to_x25519, parse_rx_log, x25519_diffie_hellman,
    };
    use sha2::{Digest, Sha512};

    let sign_advert = |expanded: &[u8; 64], ts: u32, app_data: &[u8]| -> Vec<u8> {
        let pk = ed25519_public_key_from_expanded(expanded);
        let mut scalar_bytes = [0u8; 32];
        scalar_bytes.copy_from_slice(&expanded[..32]);
        let a = Scalar::from_bytes_mod_order(scalar_bytes);
        let mut msg = Vec::new();
        msg.extend_from_slice(&pk);
        msg.extend_from_slice(&ts.to_le_bytes());
        msg.extend_from_slice(&app_data[..app_data.len().min(32)]);
        let r_digest: [u8; 64] = Sha512::new()
            .chain_update(&expanded[32..64])
            .chain_update(&msg)
            .finalize()
            .into();
        let r = Scalar::from_bytes_mod_order_wide(&r_digest);
        let r_bytes = EdwardsPoint::mul_base(&r).compress().to_bytes();
        let k_digest: [u8; 64] = Sha512::new()
            .chain_update(r_bytes)
            .chain_update(pk)
            .chain_update(&msg)
            .finalize()
            .into();
        let k = Scalar::from_bytes_mod_order_wide(&k_digest);
        let s = r + k * a;
        let mut payload = Vec::with_capacity(100 + app_data.len());
        payload.extend_from_slice(&pk);
        payload.extend_from_slice(&ts.to_le_bytes());
        payload.extend_from_slice(&r_bytes);
        payload.extend_from_slice(&s.to_bytes());
        payload.extend_from_slice(app_data);
        payload
    };

    let encrypt_dm_raw = |route: RouteType,
                          transport_code: Option<[u8; 4]>,
                          path: &[u8],
                          dest_hash: u8,
                          src_hash: u8,
                          shared: &[u8; 32],
                          ts: u32,
                          text_type: TextType,
                          text: &str|
     -> Vec<u8> {
        let payload = test_encrypt_dm_with_shared_secret(
            dest_hash,
            src_hash,
            ts,
            text_type.as_byte() << 2,
            None,
            text,
            shared,
        );
        let hdr = (route.as_byte() & 0x03) | ((PayloadType::TextMessage.as_byte() & 0x0F) << 2);
        let mut raw = vec![hdr];
        if let Some(tc) = transport_code {
            raw.extend_from_slice(&tc);
        }
        raw.push(path.len() as u8);
        raw.extend_from_slice(path);
        raw.extend_from_slice(&payload);
        raw
    };

    let (_d, store, mut e) = open_engine();
    let self_expanded = make_clamped_key64(0x41);
    let self_pk = ed25519_public_key_from_expanded(&self_expanded);
    let alice_expanded = make_clamped_key64(0x52);
    let alice_pk = ed25519_public_key_from_expanded(&alice_expanded);
    let bob_pk = seed_pubkey(0x63);
    let ops_secret = [0x44u8; 16];
    let alice = mesh_contact_for(alice_pk, "Alice", ContactType::Chat, 0xFF, Vec::new(), 0);
    let mut zero_lm = mesh_contact_for(bob_pk, "ZeroLM", ContactType::Chat, 0xFF, Vec::new(), 0);
    zero_lm.last_modified_secs = 0;
    let orphan_pk = seed_pubkey(0x64);
    let orphan = mesh_contact_for(orphan_pk, "Orphan", ContactType::Chat, 0xFF, Vec::new(), 0);

    let (g, cur, _, _) = drive_to_ready_with(
        &mut e,
        self_pk,
        "MySelf",
        14,
        "RAK 4631",
        Some(self_expanded),
        std::slice::from_ref(&alice),
        &[(0, "Public".into(), ops_secret)],
        clock(1_000, 0),
    );
    let rid = e.active().unwrap().radio_id().unwrap();

    let _ = store
        .batch_upsert_discovered_nodes(rid.0, &[(&alice, i64::from(FIXED_EPOCH) * 1_000)])
        .unwrap();
    let valid_adv_payload = sign_advert(&alice_expanded, FIXED_EPOCH, b"Alice");
    let adv_hdr =
        (RouteType::Flood.as_byte() & 0x03) | ((PayloadType::Advert.as_byte() & 0x0F) << 2);
    let mut valid_adv_raw = vec![adv_hdr, 2, 0x11, 0x22];
    valid_adv_raw.extend_from_slice(&valid_adv_payload);
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(12, -80, &valid_adv_raw),
        clock(cur.monotonic.0 + 10, 10),
    );
    let alice_hop = || {
        store
            .fetch_discovered_nodes(rid.0)
            .unwrap()
            .into_iter()
            .find(|n| n.public_key.as_slice() == alice_pk.as_slice())
            .unwrap()
            .inbound_hop_count
    };
    assert_eq!(
        alice_hop(),
        Some(2),
        "positive witness: valid Ed25519 advert updates inbound_hop_count"
    );

    let rx_count_before = store.fetch_rx_log_entries(rid.0, 10_000).unwrap().len();
    let mut forged_payload = valid_adv_payload.clone();
    forged_payload[32..36].copy_from_slice(&u32::MAX.to_le_bytes());
    let mut forged_raw = vec![adv_hdr, 0];
    forged_raw.extend_from_slice(&forged_payload);
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(12, -75, &forged_raw),
        clock(cur.monotonic.0 + 20, 11),
    );
    assert_eq!(
        store.fetch_rx_log_entries(rid.0, 10_000).unwrap().len(),
        rx_count_before + 1,
        "positive witness: forged advert was ingested into rx_log"
    );
    assert_eq!(
        alice_hop(),
        Some(2),
        "forged Ed25519 advert must NOT poison inbound_hop_count"
    );

    let shared = x25519_diffie_hellman(
        &ExpandedPrivateKey::from_slice(&self_expanded)
            .unwrap()
            .x25519_secret(),
        &ed25519_public_to_x25519(&alice_pk).unwrap(),
    )
    .unwrap();
    let dm_ts = FIXED_EPOCH + 30;
    let tmp_dm = encrypt_dm_raw(
        RouteType::Flood,
        None,
        &[],
        self_pk[0],
        alice_pk[0],
        &shared,
        dm_ts,
        TextType::PlainText,
        "hello over flood",
    );
    let dm_payload = &tmp_dm[2..];
    let scope_key = derive_scope_key("cascade").unwrap();
    let tc0 = calc_transport_code(&scope_key, PayloadType::TextMessage.as_byte(), dm_payload);
    let tc = [tc0 as u8, (tc0 >> 8) as u8, 0, 0];
    let tc_flood_dm_raw = encrypt_dm_raw(
        RouteType::TcFlood,
        Some(tc),
        &[0xAA],
        self_pk[0],
        alice_pk[0],
        &shared,
        dm_ts,
        TextType::PlainText,
        "hello over flood",
    );
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(16, -77, &tc_flood_dm_raw),
        clock(cur.monotonic.0 + 30, 30),
    );
    let dm_rx_row = store
        .fetch_rx_log_entries(rid.0, 10)
        .unwrap()
        .into_iter()
        .find(|r| r.raw_payload == tc_flood_dm_raw)
        .unwrap();
    assert_eq!(dm_rx_row.decrypt_status, DECRYPT_STATUS_SUCCESS);
    assert_eq!(dm_rx_row.sender_timestamp, Some(i64::from(dm_ts)));
    let dm_fx = rx(
        &mut e,
        g,
        contact_message_frame(
            alice_pk[..6].try_into().unwrap(),
            1,
            TextType::PlainText.as_byte(),
            dm_ts,
            None,
            "hello over flood",
        ),
        clock(cur.monotonic.0 + 35, 30),
    );
    let dm_msg_id = dm_fx
        .iter()
        .find_map(|x| match x {
            EngineEffect::Push(mc1_app::PushEvent::InboundMessageCommitted {
                message_id, ..
            }) => Some(*message_id),
            _ => None,
        })
        .expect("flood DM committed");
    assert_eq!(
        store.fetch_message(dm_msg_id).unwrap().unwrap().path_nodes,
        Some(vec![0xAA]),
        "flood DM correlated path from decrypted RX log"
    );
    let reg_fx = e
        .step(
            EngineInput::UpdateKnownRegions {
                regions: vec!["cascade".into()],
            },
            clock(cur.monotonic.0 + 40, 31),
        )
        .unwrap();
    assert!(reg_fx.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::MessagesRegionUpdated(ids)) if ids.contains(&dm_msg_id)
    )));
    assert_eq!(
        store
            .fetch_message(dm_msg_id)
            .unwrap()
            .unwrap()
            .region_scope
            .as_deref(),
        Some("cascade"),
        "TcFlood DM region backfill must be live"
    );

    let third_party_raw = encrypt_dm_raw(
        RouteType::Direct,
        None,
        &[],
        self_pk[0] ^ 0xFF,
        alice_pk[0],
        &shared,
        dm_ts + 1,
        TextType::PlainText,
        "not for us",
    );
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(10, -85, &third_party_raw),
        clock(cur.monotonic.0 + 45, 32),
    );
    let third_row = store
        .fetch_rx_log_entries(rid.0, 20)
        .unwrap()
        .into_iter()
        .find(|r| r.raw_payload == third_party_raw)
        .expect("positive witness: third-party DM logged");
    assert_eq!(third_row.decrypt_status, DECRYPT_STATUS_NOT_APPLICABLE);

    let cli_dm_raw = encrypt_dm_raw(
        RouteType::Direct,
        None,
        &[],
        self_pk[0],
        alice_pk[0],
        &shared,
        dm_ts + 2,
        TextType::CliData,
        "01|OK",
    );
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(10, -84, &cli_dm_raw),
        clock(cur.monotonic.0 + 46, 33),
    );
    let cli_row = store
        .fetch_rx_log_entries(rid.0, 20)
        .unwrap()
        .into_iter()
        .find(|r| r.raw_payload == cli_dm_raw)
        .expect("positive witness: CliData DM logged");
    assert_eq!(cli_row.decrypt_status, DECRYPT_STATUS_NOT_APPLICABLE);

    let ops_ch_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
    let sent_ch_id = seed_uuid(3049);
    let echo_ts = FIXED_EPOCH + 50;
    let sent_msg = make_test_message_dto(
        sent_ch_id,
        rid,
        None,
        Some(ops_ch_id),
        "twin text",
        echo_ts,
        MESSAGE_DIRECTION_OUTGOING,
        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent),
    );
    store.save_message(&sent_msg).unwrap();
    let make_ch_raw = |sender: &str, path: &[u8]| -> Vec<u8> {
        test_encrypt_channel_raw(&ops_secret, echo_ts, &format!("{sender}: twin text"), path)
    };
    let other_echo_fx = rx(
        &mut e,
        g,
        rx_log_frame(12, -80, &make_ch_raw("OtherUser", &[0x91])),
        clock(cur.monotonic.0 + 50, 50),
    );
    assert!(
        !other_echo_fx
            .iter()
            .any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, .. }) if *message_id == sent_ch_id)),
        "other user's identical same-second text must NOT be misattributed as our echo"
    );
    let self_echo_fx = rx(
        &mut e,
        g,
        rx_log_frame(12, -80, &make_ch_raw("MySelf", &[0x92])),
        clock(cur.monotonic.0 + 51, 50),
    );
    assert!(
        self_echo_fx
            .iter()
            .any(|x| matches!(x, EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, count: 1 }) if *message_id == sent_ch_id)),
        "positive witness: own sender_name echo increments heard_repeats"
    );

    let mut path_push = vec![ResponseCode::PathUpdate.as_byte()];
    path_push.extend_from_slice(&alice_pk);
    let fx_pu = rx(&mut e, g, path_push, clock(cur.monotonic.0 + 70, 70));
    let pu_writes = ack_writes(&mut e, &fx_pu, clock(cur.monotonic.0 + 71, 70));
    assert!(
        pu_writes
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::GetContactByKey.as_byte())),
        "PathUpdate must directly issue GetContactByKey"
    );
    let updated_alice =
        mesh_contact_for(alice_pk, "Alice", ContactType::Chat, 2, vec![0xDE, 0xAD], 0);
    let fx_pu_done = rx(
        &mut e,
        g,
        contact_frame(&updated_alice),
        clock(cur.monotonic.0 + 72, 70),
    );
    assert!(fx_pu_done.contains(&EngineEffect::Dirty(mc1_app::DirtyScopes::CONTACTS)));
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &alice_pk)
            .unwrap()
            .unwrap()
            .out_path,
        vec![0xDE, 0xAD]
    );

    let inter_raw = decode_hex("2600785634120000000000aabb");
    assert_eq!(
        extract_trace_snr(&parse_rx_log(Some(12), Some(-70), &inter_raw).unwrap()),
        None
    );
    let flood_trace_raw = decode_hex("2500785634120000000000");
    assert_eq!(
        extract_trace_snr(&parse_rx_log(Some(12), Some(-70), &flood_trace_raw).unwrap()),
        None
    );
    let foreign_trace = decode_hex("260108785634120000000000aa");
    let fx_foreign_trace = rx(
        &mut e,
        g,
        rx_log_frame(16, -70, &foreign_trace),
        clock(cur.monotonic.0 + 80, 80),
    );
    assert!(
        !fx_foreign_trace.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::TraceSnrObserved { .. })
        )),
        "foreign trace tag must NOT emit TraceSnrObserved"
    );
    let fx_st = e
        .step(
            EngineInput::SimpleRadioCommand {
                op_id: RemoteOpId(3051),
                op: SimpleRadioOp::SendTrace {
                    tag: 0x1234_5678,
                    auth_code: 0,
                    hash_width: meshcore::TraceHashWidth::OneByte,
                    path: vec![0xAA],
                },
            },
            clock(cur.monotonic.0 + 81, 80),
        )
        .unwrap();
    let _ = ack_writes(&mut e, &fx_st, clock(cur.monotonic.0 + 82, 80));
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [1, 2, 3, 4], 500),
        clock(cur.monotonic.0 + 83, 80),
    );
    let fx_own_trace = rx(
        &mut e,
        g,
        rx_log_frame(16, -70, &foreign_trace),
        clock(cur.monotonic.0 + 84, 80),
    );
    assert!(fx_own_trace.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::TraceSnrObserved {
            tag: 0x1234_5678,
            ..
        })
    )));

    let _ = store.save_contact_from_frame(rid.0, &zero_lm).unwrap();
    let _ = store.save_contact_from_frame(rid.0, &orphan).unwrap();
    let fx_full = e
        .step(
            EngineInput::TriggerFullSync {
                force_full_sync: true,
            },
            clock(cur.monotonic.0 + 90, 90),
        )
        .unwrap();
    let mut pending = ack_writes(&mut e, &fx_full, clock(cur.monotonic.0 + 91, 90));
    while let Some(op) = pending.first().and_then(|(_, _, b)| b.first().copied()) {
        if op == CommandCode::GetContacts.as_byte() {
            break;
        }
        let reply = if op == CommandCode::GetTime.as_byte() {
            current_time_frame(FIXED_EPOCH + 90)
        } else if op == CommandCode::GetAutoAddConfig.as_byte() {
            err_frame(ErrorCode::UnsupportedCommand.as_byte())
        } else {
            ok_frame()
        };
        let fx_next = rx(&mut e, g, reply, clock(cur.monotonic.0 + 91, 90));
        pending = ack_writes(&mut e, &fx_next, clock(cur.monotonic.0 + 91, 90));
    }
    assert_eq!(
        pending[0].2.first(),
        Some(&CommandCode::GetContacts.as_byte())
    );
    let _ = rx(
        &mut e,
        g,
        contacts_start_frame(2),
        clock(cur.monotonic.0 + 92, 90),
    );
    let _ = rx(
        &mut e,
        g,
        contact_frame(&alice),
        clock(cur.monotonic.0 + 93, 90),
    );
    let _ = rx(
        &mut e,
        g,
        contacts_end_frame(Some(FIXED_EPOCH)),
        clock(cur.monotonic.0 + 94, 90),
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &bob_pk)
            .unwrap()
            .is_some(),
        "lastmod==0 contact must be preserved"
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &orphan_pk)
            .unwrap()
            .is_none(),
        "orphan contact must be pruned even when a lastmod==0 contact exists"
    );
}

#[test]
fn outgoing_dm_echoes_record_flood_and_direct_repeats_and_retry_clears_them() {
    use mc1_store::store::messages::MESSAGE_DIRECTION_OUTGOING;
    use meshcore::{INBOUND_DIRECT_PATH_LEN_SENTINEL, PacketPath, RoutingHashWidth};

    let (_d, store, mut e) = open_engine();
    let rid = RadioId(seed_uuid(8902));
    let mut self_pk = [0x11u8; 32];
    self_pk[0] = 0x5A;
    let mut alice_pk = [0x22u8; 32];
    alice_pk[0] = 0xA1;
    store
        .save_device(&seed_device(rid.0, self_pk, "MyNode"))
        .unwrap();

    let alice = mesh_contact_for(alice_pk, "Alice", ContactType::Chat, 0xFF, Vec::new(), 0);
    let (g, cur, _, _) = drive_to_ready_with(
        &mut e,
        self_pk,
        "MyNode",
        14,
        "RAK 4631",
        None,
        &[alice],
        &[],
        clock(1_000, 10),
    );
    let alice_id = store
        .fetch_contact_without_avatar_by_public_key(rid.0, &alice_pk)
        .unwrap()
        .unwrap()
        .id;

    let build_dm_packet = |route: RouteType, path: &[u8], dest_hash: u8, src_hash: u8, tag: u8| {
        let mut raw = vec![
            (route.as_byte() & 0x03) | ((PayloadType::TextMessage.as_byte() & 0x0F) << 2),
            path.len() as u8,
        ];
        raw.extend_from_slice(path);
        raw.extend_from_slice(&[dest_hash, src_hash, 0x01, 0x02, tag]);
        raw
    };

    let delivered_id = seed_uuid(8910);
    store
        .save_message(&make_test_message_dto(
            delivered_id,
            rid,
            Some(alice_id),
            None,
            "already delivered",
            FIXED_EPOCH + 1,
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered),
        ))
        .unwrap();
    let failed_id = seed_uuid(8911);
    store
        .save_message(&make_test_message_dto(
            failed_id,
            rid,
            Some(alice_id),
            None,
            "already failed",
            FIXED_EPOCH + 2,
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
        ))
        .unwrap();
    let settled_fx = rx(
        &mut e,
        g,
        rx_log_frame(
            16,
            -80,
            &build_dm_packet(RouteType::Flood, &[0x99], 0xA1, 0x5A, 1),
        ),
        clock(cur.monotonic.0 + 10, 20),
    );
    assert!(
        !settled_fx.iter().any(|fx| matches!(
            fx,
            EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { .. })
        )),
        "settled DMs must not receive echo repeats"
    );

    let active_id = seed_uuid(8912);
    store
        .save_message(&make_test_message_dto(
            active_id,
            rid,
            Some(alice_id),
            None,
            "hello alice",
            FIXED_EPOCH + 3,
            MESSAGE_DIRECTION_OUTGOING,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
        ))
        .unwrap();

    let foreign_fx = rx(
        &mut e,
        g,
        rx_log_frame(
            16,
            -80,
            &build_dm_packet(RouteType::Flood, &[0x88], 0xA1, 0x77, 2),
        ),
        clock(cur.monotonic.0 + 20, 21),
    );
    assert!(
        !foreign_fx.iter().any(|fx| matches!(
            fx,
            EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { .. })
        )),
        "foreign sender hash must not attribute echo to our outgoing DM"
    );

    let flood_fx = rx(
        &mut e,
        g,
        rx_log_frame(
            16,
            -78,
            &build_dm_packet(RouteType::Flood, &[0xC1, 0xC2], 0xA1, 0x5A, 3),
        ),
        clock(cur.monotonic.0 + 30, 22),
    );
    assert!(flood_fx.iter().any(|fx| matches!(
        fx,
        EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, count: 1 })
            if *message_id == active_id
    )));

    let direct_fx1 = rx(
        &mut e,
        g,
        rx_log_frame(
            12,
            -84,
            &build_dm_packet(RouteType::Direct, &[0xD1], 0xA1, 0x5A, 4),
        ),
        clock(cur.monotonic.0 + 40, 23),
    );
    assert!(direct_fx1.iter().any(|fx| matches!(
        fx,
        EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, count: 2 })
            if *message_id == active_id
    )));
    let direct_fx2 = rx(
        &mut e,
        g,
        rx_log_frame(
            10,
            -86,
            &build_dm_packet(RouteType::Direct, &[0xD2], 0xA1, 0x5A, 5),
        ),
        clock(cur.monotonic.0 + 50, 24),
    );
    assert!(direct_fx2.iter().any(|fx| matches!(
        fx,
        EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, count: 3 })
            if *message_id == active_id
    )));

    let repeats = store.fetch_message_repeats(active_id).unwrap();
    assert_eq!(repeats.len(), 3);
    assert_eq!(repeats[0].path_nodes, vec![0xC1, 0xC2]);
    assert_eq!(repeats[0].path_length, 2);
    assert_eq!(
        repeats[0].packet_path(),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 2,
            hops: vec![vec![0xC1], vec![0xC2]],
        })
    );
    assert!(repeats[1].path_nodes.is_empty());
    assert_eq!(repeats[1].path_length, INBOUND_DIRECT_PATH_LEN_SENTINEL);
    assert_eq!(
        repeats[1].packet_path(),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        })
    );
    assert!(repeats[2].path_nodes.is_empty());
    assert_eq!(repeats[2].path_length, INBOUND_DIRECT_PATH_LEN_SENTINEL);
    assert_eq!(
        store
            .fetch_message(active_id)
            .unwrap()
            .unwrap()
            .heard_repeats,
        3
    );

    let retry_fx = e
        .step(
            EngineInput::StageDirectMessageRetry {
                message_id: active_id,
                contact_id: alice_id,
                is_resend: false,
                is_single_attempt: false,
                refreshed_text: None,
            },
            clock(cur.monotonic.0 + 60, 25),
        )
        .unwrap();
    assert!(retry_fx.iter().any(|fx| matches!(
        fx,
        EngineEffect::Push(mc1_app::PushEvent::HeardRepeatRecorded { message_id, count: 0 })
            if *message_id == active_id
    )));
    assert!(store.fetch_message_repeats(active_id).unwrap().is_empty());
    assert_eq!(
        store
            .fetch_message(active_id)
            .unwrap()
            .unwrap()
            .heard_repeats,
        0
    );
}

#[test]
fn execute_trace_and_rx_log_surface_trace_hop_entries_and_packet_paths() {
    use crate::common::raw::{ack_writes, message_sent_frame};
    use mc1_app::{OpCompletion, RemoteOpId, TraceExecutionMode, TraceExecutionOutput};
    use meshcore::{
        CommandCode, FLOOD_PATH_LEN_SENTINEL, INBOUND_DIRECT_PATH_LEN_SENTINEL, OutboundRoute,
        PacketPath, ResponseCode, RoutingHashWidth, TraceHashWidth, TraceHopEntry,
    };

    let (_d, store, mut e) = open_engine();
    let rid = RadioId(seed_uuid(8950));
    let self_pk = [0x22; 32];
    store
        .save_device(&seed_device(rid.0, self_pk, "TraceRadio"))
        .unwrap();
    let flood_contact = mesh_contact_for(
        [0x33; 32],
        "FloodRep",
        ContactType::Repeater,
        FLOOD_PATH_LEN_SENTINEL,
        Vec::new(),
        0,
    );
    let direct_zero_contact = mesh_contact_for(
        [0x44; 32],
        "ZeroHopChat",
        ContactType::Chat,
        0,
        Vec::new(),
        0,
    );
    let (g, cur, _, _) = drive_to_ready_with(
        &mut e,
        self_pk,
        "TraceRadio",
        14,
        "RAK 4631",
        None,
        &[flood_contact.clone(), direct_zero_contact.clone()],
        &[],
        clock(1_000, 10),
    );

    let saved_flood = store
        .fetch_contact_without_avatar_by_public_key(rid.0, &flood_contact.public_key)
        .unwrap()
        .unwrap();
    let saved_direct = store
        .fetch_contact_without_avatar_by_public_key(rid.0, &direct_zero_contact.public_key)
        .unwrap()
        .unwrap();
    assert_eq!(saved_flood.out_path_length, FLOOD_PATH_LEN_SENTINEL);
    assert_eq!(saved_flood.outbound_route(), OutboundRoute::Flood);
    assert_eq!(
        saved_flood.packet_path(),
        PacketPath::OutboundRoute {
            route: OutboundRoute::Flood,
        }
    );
    assert_eq!(saved_direct.out_path_length, 0);
    assert_eq!(
        saved_direct.outbound_route(),
        OutboundRoute::Direct {
            hash_width: RoutingHashWidth::OneByte,
            hops: Vec::new(),
        }
    );

    let fx_exec = e
        .step(
            EngineInput::ExecuteTrace {
                op_id: RemoteOpId(4101),
                radio_id: rid,
                tag: 0xAABB_CCDD,
                auth_code: 0x0102_0304,
                hash_width: TraceHashWidth::TwoByte,
                path: vec![0x00, 0x00, 0xFF, 0xFF],
                mode: TraceExecutionMode::PathTrace,
            },
            clock(cur.monotonic.0 + 10, 12),
        )
        .unwrap();
    let sent = ack_writes(&mut e, &fx_exec, clock(cur.monotonic.0 + 12, 12));
    assert_eq!(sent.len(), 1);
    assert_eq!(sent[0].2[0], CommandCode::SendTrace.as_byte());
    assert_eq!(sent[0].2[9], TraceHashWidth::TwoByte.wire_flags());

    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [0xDD, 0xCC, 0xBB, 0xAA], 400),
        clock(cur.monotonic.0 + 15, 12),
    );

    let mut trace_frame = vec![ResponseCode::TraceData.as_byte(), 0, 4, 1];
    trace_frame.extend_from_slice(&0xAABB_CCDDu32.to_le_bytes());
    trace_frame.extend_from_slice(&0x0102_0304u32.to_le_bytes());
    trace_frame.extend_from_slice(&[0x00, 0x00, 0xFF, 0xFF]);
    trace_frame.extend_from_slice(&[12u8, (-4i8) as u8, 16u8]);
    let fx_done = rx(&mut e, g, trace_frame, clock(cur.monotonic.0 + 50, 13));
    let completed = fx_done.iter().find_map(|eff| match eff {
        EngineEffect::Op(OpCompletion::TraceCompleted {
            op_id: RemoteOpId(4101),
            result: Ok(TraceExecutionOutput::TraceData { trace, .. }),
        }) => Some(trace.clone()),
        _ => None,
    });
    let trace = completed.expect("TraceCompleted with TraceData");
    assert_eq!(trace.hash_width(), Some(TraceHashWidth::TwoByte));
    assert_eq!(
        trace.path,
        vec![
            TraceHopEntry::Intermediate {
                hop_hash: Some(vec![0x00, 0x00]),
                snr_quarter_db: 12,
            },
            TraceHopEntry::Intermediate {
                hop_hash: None,
                snr_quarter_db: -4,
            },
            TraceHopEntry::LocalReceiverSnr { snr_quarter_db: 16 },
        ]
    );

    let flood_hdr = (PayloadType::GroupText.as_byte() << 2) | RouteType::Flood.as_byte();
    let flood_raw = vec![flood_hdr, 0x41, 0x11, 0x22, 0x99, 0x01, 0x02];
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(8, -75, &flood_raw),
        clock(cur.monotonic.0 + 60, 14),
    );

    let direct_hdr = (PayloadType::TextMessage.as_byte() << 2) | RouteType::Direct.as_byte();
    let direct_raw = vec![direct_hdr, 0x01, 0xAB, 0x22, 0x44, 0x01, 0x02];
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(12, -70, &direct_raw),
        clock(cur.monotonic.0 + 65, 15),
    );

    let trace_hdr = (PayloadType::Trace.as_byte() << 2) | RouteType::Direct.as_byte();
    let mut trace_rx = vec![trace_hdr, 1, 8];
    trace_rx.extend_from_slice(&0x1122_3344u32.to_le_bytes());
    trace_rx.extend_from_slice(&0u32.to_le_bytes());
    trace_rx.push(TraceHashWidth::FourByte.wire_flags());
    trace_rx.extend_from_slice(&[0xAA, 0xBB, 0xCC, 0xDD]);
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(10, -72, &trace_rx),
        clock(cur.monotonic.0 + 70, 16),
    );

    let entries = store.fetch_rx_log_entries(rid.0, 10).unwrap();
    assert_eq!(entries.len(), 3);
    assert_eq!(entries[0].packet_path(), None);
    assert_eq!(
        entries[0].summary.trace_hash_width,
        Some(TraceHashWidth::FourByte)
    );
    assert_eq!(
        entries[1].packet_path(),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 1,
            hops: vec![vec![0xAB]],
        })
    );
    assert_eq!(
        entries[2].packet_path(),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::TwoByte,
            hop_count: 1,
            hops: vec![vec![0x11, 0x22]],
        })
    );

    let direct_dm_msg = mc1_store::backup::dto::MessageDto {
        path_length: INBOUND_DIRECT_PATH_LEN_SENTINEL,
        path_nodes: None,
        route_type: None,
        ..make_test_message_dto(
            seed_uuid(8951),
            rid,
            Some(saved_direct.id),
            None,
            "direct",
            FIXED_EPOCH,
            mc1_store::store::messages::MESSAGE_DIRECTION_INCOMING,
            mc1_store::backup::dto::MessageStatus::Received,
        )
    };
    assert_eq!(
        direct_dm_msg.packet_path(),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        })
    );

    let direct_adv_hdr = (PayloadType::Advert.as_byte() << 2) | RouteType::Direct.as_byte();
    let mut direct_adv_raw = vec![direct_adv_hdr, 0x00];
    direct_adv_raw.extend_from_slice(&[0x55; 32]);
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(14, -68, &direct_adv_raw),
        clock(cur.monotonic.0 + 75, 17),
    );
    let flood_adv_hdr = (PayloadType::Advert.as_byte() << 2) | RouteType::Flood.as_byte();
    let mut flood_adv_raw = vec![flood_adv_hdr, 0x01, 0x77];
    flood_adv_raw.extend_from_slice(&[0x66; 32]);
    let _ = rx(
        &mut e,
        g,
        rx_log_frame(9, -76, &flood_adv_raw),
        clock(cur.monotonic.0 + 80, 18),
    );
    let latest = store.fetch_rx_log_entries(rid.0, 2).unwrap();
    assert_eq!(
        latest[0].packet_path(),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 1,
            hops: vec![vec![0x77]],
        })
    );
    assert_eq!(
        latest[1].packet_path(),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        })
    );
}

#[test]
fn failed_execute_trace_enqueue_leaves_no_pending_trace_and_rejects_duplicate_active_op_id() {
    use crate::common::raw::{ack_writes, message_sent_frame};
    use mc1_app::{OpCompletion, OpError, RemoteOpId, TraceExecutionMode, TraceExecutionOutput};
    use meshcore::{ResponseCode, TraceHashWidth};

    let (_d, store, mut e) = open_engine();
    let rid = RadioId(seed_uuid(8960));
    let self_pk = [0x24; 32];
    store
        .save_device(&seed_device(rid.0, self_pk, "TraceHygiene"))
        .unwrap();
    let (g, cur, _, _) = drive_to_ready_with(
        &mut e,
        self_pk,
        "TraceHygiene",
        14,
        "RAK 4631",
        None,
        &[],
        &[],
        clock(1_000, 10),
    );

    let bad_op = RemoteOpId(5101);
    let fx_misaligned = e
        .step(
            EngineInput::ExecuteTrace {
                op_id: bad_op,
                radio_id: rid,
                tag: 0x1111_2222,
                auth_code: 0,
                hash_width: TraceHashWidth::TwoByte,
                path: vec![0xAA, 0xBB, 0xCC],
                mode: TraceExecutionMode::PathTrace,
            },
            clock(cur.monotonic.0 + 10, 11),
        )
        .unwrap();
    assert!(fx_misaligned.iter().any(|eff| matches!(
        eff,
        EngineEffect::Op(OpCompletion::TraceCompleted {
            op_id,
            result: Err(_),
        }) if *op_id == bad_op
    )));

    let fx_reuse = e
        .step(
            EngineInput::ExecuteTrace {
                op_id: bad_op,
                radio_id: rid,
                tag: 0x2222_3333,
                auth_code: 0,
                hash_width: TraceHashWidth::OneByte,
                path: vec![0xAA],
                mode: TraceExecutionMode::PathTrace,
            },
            clock(cur.monotonic.0 + 20, 12),
        )
        .unwrap();
    let sent = ack_writes(&mut e, &fx_reuse, clock(cur.monotonic.0 + 22, 12));
    assert_eq!(sent.len(), 1);
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [0x33, 0x33, 0x22, 0x22], 500),
        clock(cur.monotonic.0 + 25, 12),
    );

    let fx_dup = e
        .step(
            EngineInput::ExecuteTrace {
                op_id: bad_op,
                radio_id: rid,
                tag: 0x3333_4444,
                auth_code: 0,
                hash_width: TraceHashWidth::OneByte,
                path: vec![0xBB],
                mode: TraceExecutionMode::PathTrace,
            },
            clock(cur.monotonic.0 + 30, 13),
        )
        .unwrap();
    assert!(fx_dup.iter().any(|eff| matches!(
        eff,
        EngineEffect::Op(OpCompletion::TraceCompleted {
            op_id,
            result: Err(OpError::Cancelled),
        }) if *op_id == bad_op
    )));

    let mut trace_frame = vec![ResponseCode::TraceData.as_byte(), 0, 1, 0];
    trace_frame.extend_from_slice(&0x2222_3333u32.to_le_bytes());
    trace_frame.extend_from_slice(&0u32.to_le_bytes());
    trace_frame.extend_from_slice(&[0xAA, 8u8, 12u8]);
    let fx_complete = rx(&mut e, g, trace_frame, clock(cur.monotonic.0 + 40, 14));
    assert!(fx_complete.iter().any(|eff| matches!(
        eff,
        EngineEffect::Op(OpCompletion::TraceCompleted {
            op_id,
            result: Ok(TraceExecutionOutput::TraceData { .. }),
        }) if *op_id == bad_op
    )));

    let empty_op = RemoteOpId(5102);
    let fx_empty = e
        .step(
            EngineInput::ExecuteTrace {
                op_id: empty_op,
                radio_id: rid,
                tag: 0x4444_5555,
                auth_code: 0,
                hash_width: TraceHashWidth::OneByte,
                path: Vec::new(),
                mode: TraceExecutionMode::PathTrace,
            },
            clock(cur.monotonic.0 + 50, 15),
        )
        .unwrap();
    assert!(fx_empty.iter().any(|eff| matches!(
        eff,
        EngineEffect::Op(OpCompletion::TraceCompleted {
            op_id,
            result: Err(_),
        }) if *op_id == empty_op
    )));

    let fx_disc = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(cur.monotonic.0 + 60, 16),
        )
        .unwrap();
    assert!(
        !fx_disc
            .iter()
            .any(|eff| matches!(eff, EngineEffect::Op(OpCompletion::TraceCompleted { .. })))
    );
}
