use crate::common::raw::{
    ack_writes, clock, complete_handshake, device_info_frame, drive_empty_sync,
    ed25519_public_key_from_expanded, is_remote_session_connected, make_clamped_key64,
    no_more_messages_frame, ok_frame, open_engine, rx, seed_connected_remote_session, seed_device,
    seed_pubkey, seed_uuid, seed_vcontact, self_info_frame,
};
use mc1_app::{
    ActiveConnection, AppEngine, ConnectionPhase, EngineConnectionState, EngineEffect, EngineInput,
    IdentityReceiptFailure, PrivateKeyBytes,
};
use mc1_codecs::{LinkGeneration, PublicKey, RadioId};
use mc1_store::backup::dto::{BluetoothAddress, RadioEndpoint};

fn drive_switchover(
    e: &mut AppEngine,
    g: LinkGeneration,
    prv: [u8; 64],
    reply_pk: [u8; 32],
    name: &str,
    ms: u64,
    u: u32,
) -> Vec<EngineEffect> {
    let mut all = Vec::new();
    let e1 = e
        .step(
            EngineInput::ImportIdentityKey {
                private_key: PrivateKeyBytes(prv),
            },
            clock(ms, u),
        )
        .unwrap();
    let _ = ack_writes(e, &e1, clock(ms, u));
    all.extend(e1.clone());

    if e1.iter().any(|x| {
        matches!(
            x,
            EngineEffect::Transport(mc1_app::TransportDirective::SendFrame { bytes, .. })
                if bytes.first() == Some(&0x0A)
        )
    }) {
        let flushed = rx(e, g, no_more_messages_frame(), clock(ms + 25, u));
        let _ = ack_writes(e, &flushed, clock(ms + 25, u));
        all.extend(flushed);
    }

    let e2 = rx(e, g, ok_frame(), clock(ms + 50, u));
    let _ = ack_writes(e, &e2, clock(ms + 50, u));
    all.extend(e2);

    let seed = rx(
        e,
        g,
        self_info_frame(reply_pk, name),
        clock(ms + 100, u + 1),
    );
    all.extend(seed.clone());
    if e.active()
        .is_some_and(|a| a.phase() == ConnectionPhase::Syncing)
    {
        all.extend(drive_empty_sync(e, g, &seed, clock(ms + 130, u + 1)));
    }
    all
}

#[test]
fn parity_identity_reconciliation_and_preserved_transport_switchover() {
    let (_d, store, mut e) = open_engine();
    let ble_addr = BluetoothAddress::CoreBluetoothUuid(seed_uuid(1));
    let pk1 = seed_pubkey(0x11);
    let key2 = make_clamped_key64(0x22);
    let pk2 = ed25519_public_key_from_expanded(&key2);
    let key3 = make_clamped_key64(0x33);
    let pk3 = ed25519_public_key_from_expanded(&key3);
    let key4 = make_clamped_key64(0x44);

    let g_rid = seed_uuid(4);
    let endpoint = Some(RadioEndpoint::Bluetooth {
        address: ble_addr,
        display_name: Some("Radio-1".into()),
    });
    let (g, _, _) = complete_handshake(&mut e, pk1, "Radio-1", 14, endpoint, clock(0, 0));
    let rid0 = e.active().unwrap().radio_id().unwrap();
    let st = store.fetch_device_by_radio_id(rid0.0).unwrap().unwrap();
    assert!(st.bluetooth_address() == Some(ble_addr) && st.public_key == pk1);

    store
        .save_device(&seed_device(g_rid, pk2, "Ghost-2"))
        .unwrap();
    let (vk_old, vk_ghost) = (
        seed_vcontact(&store, rid0, pk1),
        seed_vcontact(&store, RadioId(g_rid), pk1),
    );
    assert_eq!(vk_old, vk_ghost);
    let (src_s, g_s) = (seed_uuid(310), seed_uuid(311));
    seed_connected_remote_session(&store, &mut e, src_s, rid0, seed_pubkey(0x71));
    seed_connected_remote_session(&store, &mut e, g_s, RadioId(g_rid), seed_pubkey(0x72));

    let guard_info = meshcore::SelfInfo {
        advertisement_type: meshcore::ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: pk2,
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: meshcore::OtherParamsConfig::default(),
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 11,
        radio_coding_rate: 5,
        name: "Radio-1".to_owned(),
    };
    assert!(
        store
            .import_connection_identity(rid0.0, seed_pubkey(0x99), &guard_info, None, None)
            .unwrap()
            .is_none()
    );
    assert_eq!(store.fetch_devices().unwrap().len(), 2);

    let has_ready = |v: &[EngineEffect], pk| {
        v.iter().any(|x| {
            matches!(
                x,
                EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
                    EngineConnectionState::Ready {
                        generation,
                        radio_id,
                        public_key,
                        ..
                    }
                )) if *generation == g && *radio_id == RadioId(g_rid) && *public_key == PublicKey(pk)
            )
        })
    };
    let has_close = |v: &[EngineEffect]| {
        v.iter().any(|x| {
            matches!(
                x,
                EngineEffect::Transport(mc1_app::TransportDirective::TransportClose { .. })
            )
        })
    };

    let rot2 = drive_switchover(&mut e, g, key2, pk2, "Radio-1-Rotated", 100, 1);
    assert!(!has_close(&rot2) && has_ready(&rot2, pk2));
    assert_eq!(store.fetch_devices().unwrap().len(), 1);
    assert_eq!(e.active().unwrap().public_key().unwrap().0, pk2);
    assert!(
        store
            .fetch_device_by_bluetooth_address(ble_addr)
            .unwrap()
            .unwrap()
            .public_key
            == pk2
    );
    assert!(!is_remote_session_connected(&e, src_s));
    assert!(!is_remote_session_connected(&e, g_s));
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid0.0, &vk_old)
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(g_rid, &vk_ghost)
            .unwrap()
            .is_none()
    );

    let vk2 = seed_vcontact(&store, RadioId(g_rid), pk2);
    let same = drive_switchover(&mut e, g, key2, pk2, "Radio-1-SameKey", 350, 3);
    assert!(
        !has_close(&same)
            && has_ready(&same, pk2)
            && store
                .fetch_contact_without_avatar_by_public_key(g_rid, &vk2)
                .unwrap()
                .is_some()
    );

    let rot3 = drive_switchover(&mut e, g, key3, pk3, "Radio-1-Final", 600, 6);
    assert!(!has_close(&rot3) && has_ready(&rot3, pk3));
    assert_eq!(store.fetch_devices().unwrap().len(), 1);
    assert_eq!(e.active().unwrap().public_key().unwrap().0, pk3);

    let bad = drive_switchover(&mut e, g, key4, seed_pubkey(0x55), "Radio-Mismatch", 900, 9);
    assert!(
        bad.contains(&EngineEffect::Push(
            mc1_app::PushEvent::IdentityImportFailed(IdentityReceiptFailure::IdentityImportFailed)
        )) && has_close(&bad)
            && e.active().is_none()
            && store
                .fetch_device_by_bluetooth_address(ble_addr)
                .unwrap()
                .unwrap()
                .public_key
                == pk3
    );
}

#[test]
fn transport_link_promotes_to_established_session_and_identity_import_rebuilds_cleanly() {
    let (_d, store, mut e) = open_engine();
    let ble_addr = BluetoothAddress::CoreBluetoothUuid(seed_uuid(77));
    let ep = RadioEndpoint::Bluetooth {
        address: ble_addr,
        display_name: Some("Promo-BLE".into()),
    };
    let pk1 = seed_pubkey(0x21);
    let key2 = make_clamped_key64(0x62);
    let pk2 = ed25519_public_key_from_expanded(&key2);

    let fx_conn = e
        .step(
            EngineInput::TransportConnected {
                endpoint: Some(ep.clone()),
                utc_offset_secs: None,
            },
            clock(10, 1),
        )
        .unwrap();
    let g = ack_writes(&mut e, &fx_conn, clock(11, 1))[0].0;
    assert!(matches!(e.active(), Some(ActiveConnection::Handshaking(_))));
    assert!(e.active().unwrap().as_transport_link().is_some());
    assert!(e.active().unwrap().as_established().is_none());
    assert!(e.session().is_none());
    assert_eq!(e.active().unwrap().radio_id(), None);
    assert_eq!(e.active().unwrap().public_key(), None);
    assert_eq!(e.active().unwrap().phase(), ConnectionPhase::Handshaking);

    let fx_di = rx(&mut e, g, device_info_frame(14, 100, 1), clock(20, 1));
    let _ = ack_writes(&mut e, &fx_di, clock(21, 1));
    assert!(matches!(e.active(), Some(ActiveConnection::Handshaking(_))));
    assert!(e.session().is_none());

    let fx_si = rx(&mut e, g, self_info_frame(pk1, "PromoRadio"), clock(30, 1));
    let _ = ack_writes(&mut e, &fx_si, clock(31, 1));
    assert!(matches!(e.active(), Some(ActiveConnection::Handshaking(_))));
    assert!(e.session().is_none());

    let fx_fs = rx(&mut e, g, ok_frame(), clock(40, 1));
    let _ = ack_writes(&mut e, &fx_fs, clock(41, 1));
    assert!(matches!(e.active(), Some(ActiveConnection::Established(_))));
    assert!(e.active().unwrap().as_transport_link().is_none());
    let sess = e.session().expect("promoted to established session");
    let rid1 = sess.radio_id();
    assert_eq!(sess.public_key(), PublicKey(pk1));
    assert_eq!(sess.generation(), g);
    assert_eq!(sess.endpoint(), Some(&ep));
    assert_eq!(sess.phase(), ConnectionPhase::Syncing);

    let _ = drive_empty_sync(&mut e, g, &fx_fs, clock(50, 1));
    assert_eq!(e.session().unwrap().phase(), ConnectionPhase::Ready);

    let room_id = seed_uuid(901);
    seed_connected_remote_session(&store, &mut e, room_id, rid1, seed_pubkey(0x88));
    assert!(e.is_room_membership_connected(rid1, room_id));

    let ghost_rid = seed_uuid(902);
    store
        .save_device(&seed_device(ghost_rid, pk2, "GhostTarget"))
        .unwrap();

    let fx_rot = drive_switchover(&mut e, g, key2, pk2, "PromoRadio-New", 500, 5);
    assert!(fx_rot.iter().any(|ev| matches!(
        ev,
        EngineEffect::Push(mc1_app::PushEvent::IdentityImportSucceeded {
            radio_id,
            public_key,
        }) if *radio_id == RadioId(ghost_rid) && *public_key == PublicKey(pk2)
    )));
    let rebuilt = e.session().expect("rebuilt established session");
    assert_eq!(rebuilt.generation(), g);
    assert_eq!(rebuilt.endpoint(), Some(&ep));
    assert_eq!(rebuilt.radio_id(), RadioId(ghost_rid));
    assert_eq!(rebuilt.public_key(), PublicKey(pk2));
    assert_eq!(rebuilt.phase(), ConnectionPhase::Ready);
    assert!(!e.is_room_membership_connected(rid1, room_id));
}
