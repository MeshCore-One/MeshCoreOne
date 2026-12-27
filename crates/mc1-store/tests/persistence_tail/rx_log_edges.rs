use crate::common::persistence_seeds::{
    make_device, open_temp_store, seed_date, seed_pubkey, seed_uuid,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::RxLogEntryDto;
use mc1_store::store::diagnostics::{
    DECRYPT_STATUS_NO_MATCHING_KEY, DECRYPT_STATUS_SUCCESS, RX_LOG_KEEP_COUNT,
    RX_LOG_PRUNE_THRESHOLD, RxLogDecryptionUpdate, RxLogRegionUpdate, compute_packet_hash,
};
use meshcore::{PayloadType, RouteType};
use std::time::Duration;

#[allow(clippy::too_many_arguments)]
fn make_rx(
    id: UuidBytes,
    radio_id: UuidBytes,
    received_at: f64,
    channel_index: Option<i64>,
    payload_type: PayloadType,
    sender_timestamp: Option<i64>,
    decrypt_status: i64,
    packet_payload: Vec<u8>,
    transport_code: Option<Vec<u8>>,
) -> RxLogEntryDto {
    RxLogEntryDto {
        id,
        radio_id,
        received_at,
        snr: Some(6.0),
        rssi: Some(-85),
        route_type: i64::from(RouteType::Flood as u8),
        payload_type: i64::from(payload_type.as_byte()),
        payload_version: 0,
        transport_code,
        path_length: 1,
        path_nodes: vec![0xAA],
        packet_hash: compute_packet_hash(payload_type.as_byte(), 1, &packet_payload),
        raw_payload: packet_payload.clone(),
        packet_payload,
        channel_index,
        channel_name: channel_index.map(|i| format!("Ch{i}")),
        decrypt_status,
        from_contact_name: None,
        to_contact_name: None,
        sender_timestamp,
        region_scope: None,
        region_scope_matches: Vec::new(),
        payload_type_bits: i64::from(payload_type.as_byte()),
        decoded_text: None,
        datagram_data_type: None,
        datagram_data: None,
        summary: Default::default(),
    }
}

#[test]
fn rx_log_write_query_update_clear_erase_and_prune() {
    let (_dir, store) = open_temp_store();
    let (r1, r2) = (seed_uuid(1), seed_uuid(2));
    store
        .save_device(&make_device(
            seed_uuid(901),
            r1,
            seed_pubkey(0x11, 0).to_vec(),
            "R1",
            true,
            vec![],
            vec![],
        ))
        .unwrap();
    store
        .save_device(&make_device(
            seed_uuid(902),
            r2,
            seed_pubkey(0x12, 0).to_vec(),
            "R2",
            false,
            vec![],
            vec![],
        ))
        .unwrap();

    for i in 0..19u32 {
        let is_dm = i % 3 == 0;
        let payload = if is_dm {
            vec![0x00, 0xA0 + i as u8, 0x11, 0x22]
        } else {
            vec![0x01, i as u8, 0x33, 0x44]
        };
        store
            .save_rx_log_entry(make_rx(
                seed_uuid(100 + i),
                if i == 18 { r2 } else { r1 },
                seed_date(1000 + i as i64),
                (!is_dm).then_some(1),
                if is_dm {
                    PayloadType::TextMessage
                } else {
                    PayloadType::GroupText
                },
                Some(1_700_001_000 + i64::from(i)),
                if i % 2 == 0 {
                    DECRYPT_STATUS_SUCCESS
                } else {
                    DECRYPT_STATUS_NO_MATCHING_KEY
                },
                payload,
                (i % 4 == 0).then(|| vec![0x12, 0x34]),
            ))
            .unwrap();
    }

    assert_eq!(
        (
            store.count_rx_log_entries(r1).unwrap(),
            store.count_rx_log_entries(r2).unwrap()
        ),
        (18, 1)
    );
    assert_eq!(
        store.fetch_rx_log_entries(r1, 5).unwrap()[0].id,
        seed_uuid(117)
    );
    assert_eq!(
        store
            .find_rx_log_entry(r1, Some(1), 1_700_001_001)
            .unwrap()
            .map(|e| e.id),
        Some(seed_uuid(101))
    );
    assert_eq!(
        store
            .find_rx_log_entry(r1, None, 1_700_001_000)
            .unwrap()
            .map(|e| e.id),
        Some(seed_uuid(100))
    );
    assert_eq!(
        store
            .fetch_rx_log_entries_for_channel_sender_ts(r1, 1, 1_700_001_002)
            .unwrap()
            .len(),
        1
    );
    assert_eq!(
        store
            .fetch_rx_log_entries_in_window(
                r1,
                1,
                PayloadType::GroupText.as_byte(),
                seed_date(1001),
                seed_date(1005),
            )
            .unwrap()
            .len(),
        4
    );
    assert_eq!(
        store
            .fetch_entries_by_decrypt_status(r1, DECRYPT_STATUS_NO_MATCHING_KEY)
            .unwrap()
            .len(),
        9
    );
    assert_eq!(
        store
            .fetch_entries_with_transport_code(r1, 10)
            .unwrap()
            .len(),
        5
    );

    store.clear_rx_log_entries(r2).unwrap();
    assert_eq!(
        (
            store.count_rx_log_entries(r2).unwrap(),
            store.count_rx_log_entries(r1).unwrap()
        ),
        (0, 18)
    );

    store
        .batch_update_rx_log_decryption(&[RxLogDecryptionUpdate {
            id: seed_uuid(101),
            channel_index: Some(3),
            channel_name: Some("Three".into()),
            sender_timestamp: Some(1_700_009_999),
            decoded_text: Some("Alice: hi".into()),
            datagram_data_type: None,
            datagram_data: None,
        }])
        .unwrap();
    let updated = store
        .find_rx_log_entry(r1, Some(3), 1_700_009_999)
        .unwrap()
        .unwrap();
    assert_eq!(
        (
            updated.id,
            updated.decrypt_status,
            updated.decoded_text.as_deref()
        ),
        (seed_uuid(101), DECRYPT_STATUS_SUCCESS, Some("Alice: hi"))
    );

    let mut repl = updated;
    repl.channel_name = Some("ThreeUpdated".into());
    repl.received_at = seed_date(1500);
    store.save_rx_log_entry(repl).unwrap();
    assert_eq!(store.count_rx_log_entries(r1).unwrap(), 18);
    assert_eq!(
        store
            .find_rx_log_entry(r1, Some(3), 1_700_009_999)
            .unwrap()
            .unwrap()
            .channel_name
            .as_deref(),
        Some("ThreeUpdated")
    );
    assert_eq!(
        store
            .prepare_for_background(Duration::from_secs(2))
            .unwrap()
            .busy,
        0
    );

    let dev = store.fetch_device_by_id(seed_uuid(901)).unwrap().unwrap();
    store.begin_radio_erase(&dev, false).unwrap();
    store.complete_radio_erase(r1).unwrap();
    assert_eq!(store.count_rx_log_entries(r1).unwrap(), 0);

    for i in 0..(RX_LOG_KEEP_COUNT + RX_LOG_PRUNE_THRESHOLD + 1) {
        store
            .save_rx_log_entry(make_rx(
                seed_uuid(10_000 + i as u32),
                r2,
                seed_date(3000 + i as i64),
                Some(0),
                PayloadType::GroupText,
                None,
                DECRYPT_STATUS_SUCCESS,
                vec![(i & 0xFF) as u8, ((i >> 8) & 0xFF) as u8],
                None,
            ))
            .unwrap();
    }
    assert_eq!(
        store.count_rx_log_entries(r2).unwrap(),
        RX_LOG_KEEP_COUNT + 1
    );

    store
        .save_rx_log_entry(make_rx(
            seed_uuid(99_001),
            r2,
            seed_date(99_001),
            Some(0),
            PayloadType::GroupText,
            None,
            DECRYPT_STATUS_SUCCESS,
            vec![0xFE, 0xED],
            Some(vec![0x11, 0x22]),
        ))
        .unwrap();
    store
        .batch_update_rx_log_region(&[RxLogRegionUpdate {
            id: seed_uuid(99_001),
            region_scope: Some("Cascadia".into()),
            region_scope_matches: vec!["Cascadia".into()],
        }])
        .unwrap();
    let newest = &store.fetch_rx_log_entries(r2, 1).unwrap()[0];
    assert_eq!(newest.region_scope.as_deref(), Some("Cascadia"));
    assert_eq!(newest.region_scope_matches, vec!["Cascadia"]);
}
