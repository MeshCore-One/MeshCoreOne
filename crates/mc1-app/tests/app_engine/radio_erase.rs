use crate::common::raw::{
    FIXED_EPOCH, ack_writes, clock, complete_handshake, complete_handshake_with_contacts,
    load_fixture, mesh_contact_for, open_engine, seed_device, seed_pubkey, seed_uuid, tick,
};
use mc1_app::{
    AppEngine, EngineConnectionState, EngineEffect, EngineInput, PairingOutcome,
    RADIO_ERASE_REBOOT_GRACE_MS, WriteOutcome,
};
use mc1_codecs::{MonotonicMillis, RadioId};
use mc1_store::backup::dto::{BluetoothAddress, RadioEndpoint};
use meshcore::ContactType;
use serde_json::Value;

fn begin_erase(
    e: &mut AppEngine,
    radio_id: RadioId,
    is_factory_reset: bool,
    ms: u64,
    u: u32,
) -> Vec<EngineEffect> {
    e.step(
        EngineInput::BeginRadioErase {
            radio_id,
            is_factory_reset,
        },
        clock(ms, u),
    )
    .unwrap()
}
fn removed(
    e: &mut AppEngine,
    radio_id: RadioId,
    outcome: PairingOutcome,
    ms: u64,
    u: u32,
) -> Vec<EngineEffect> {
    e.step(
        EngineInput::PairingRemoved { radio_id, outcome },
        clock(ms, u),
    )
    .unwrap()
}
fn has_rm_pairing(effs: &[EngineEffect], rid: RadioId) -> bool {
    effs.iter()
        .any(|x| matches!(x, EngineEffect::Transport(mc1_app::TransportDirective::RemovePairing { radio_id, .. }) if *radio_id == rid))
}

#[test]
fn parity_pending_radio_erase_and_active_radio_isolation() {
    let steps = load_fixture("pending_radio_erase.json")["steps"]
        .as_array()
        .unwrap()
        .clone();
    let (_d, store, mut e) = open_engine();
    let (ra, pka) = (RadioId(seed_uuid(11)), seed_pubkey(0x41));
    let (rb, pkb, ble_b) = (
        RadioId(seed_uuid(21)),
        seed_pubkey(0x42),
        BluetoothAddress::CoreBluetoothUuid(seed_uuid(20)),
    );
    store
        .save_device(&seed_device(ra.0, pka, "Radio-A"))
        .unwrap();
    let mut b_dto = seed_device(rb.0, pkb, "Radio-B");
    b_dto.last_contact_sync = FIXED_EPOCH;
    store.save_device(&b_dto).unwrap();
    let peer_b = mesh_contact_for(
        seed_pubkey(0x52),
        "Peer-B",
        ContactType::Chat,
        0,
        Vec::new(),
        0,
    );
    for (rid, contact) in [
        (
            ra.0,
            mesh_contact_for(
                seed_pubkey(0x51),
                "Peer-A",
                ContactType::Chat,
                0,
                Vec::new(),
                0,
            ),
        ),
        (rb.0, peer_b.clone()),
    ] {
        let _ = store.save_contact_from_frame(rid, &contact).unwrap();
    }
    let _ = complete_handshake_with_contacts(
        &mut e,
        pkb,
        "Radio-B",
        11,
        Some(RadioEndpoint::Bluetooth {
            address: ble_b,
            display_name: Some("Radio-B".into()),
        }),
        &[peer_b],
        clock(0, 0),
    );
    assert_eq!(e.active().unwrap().radio_id(), Some(rb));

    let chk = |eng: &AppEngine, exp: &Value| {
        let name = exp["name"].as_str().unwrap();
        let erases = store.fetch_pending_radio_erases().unwrap();
        let flags: Vec<_> = exp["pendingIsFactoryReset"]
            .as_array()
            .unwrap()
            .iter()
            .map(Value::as_bool)
            .collect();
        let fb = store.fetch_device_by_radio_id(rb.0).unwrap();
        assert_eq!(
            (
                erases.len(),
                erases
                    .iter()
                    .map(|x| x.is_factory_reset)
                    .collect::<Vec<_>>()
            ),
            (exp["pendingEraseCount"].as_u64().unwrap() as usize, flags),
            "{name}"
        );
        assert_eq!(
            (
                store.fetch_device_by_radio_id(ra.0).unwrap().is_some(),
                store.fetch_contacts_without_avatars(ra.0).unwrap().len()
            ),
            (
                exp["radioADeviceExists"].as_bool().unwrap(),
                exp["radioAContactCount"].as_u64().unwrap() as usize
            ),
            "{name}"
        );
        assert_eq!(
            (
                fb.is_some(),
                eng.active().and_then(|a| a.radio_id()) == Some(rb),
                store.fetch_contacts_without_avatars(rb.0).unwrap().len()
            ),
            (
                exp["radioBDeviceExists"].as_bool().unwrap(),
                exp["radioBIsActive"].as_bool().unwrap(),
                exp["radioBContactCount"].as_u64().unwrap() as usize
            ),
            "{name}"
        );
    };

    assert!(has_rm_pairing(&begin_erase(&mut e, ra, false, 100, 1), ra));
    chk(&e, &steps[0]);
    let _ = removed(&mut e, ra, PairingOutcome::Cancelled, 150, 1);
    chk(&e, &steps[1]);
    let _ = begin_erase(&mut e, ra, true, 200, 2);
    assert!(
        removed(&mut e, ra, PairingOutcome::Cancelled, 210, 2).contains(&EngineEffect::Push(
            mc1_app::PushEvent::RadioEraseDeferred { radio_id: ra }
        ))
    );
    chk(&e, &steps[2]);
    let e3 = removed(&mut e, ra, PairingOutcome::Removed, 250, 2);
    assert!(
        !e3.iter().any(|x| matches!(
            x,
            EngineEffect::Transport(mc1_app::TransportDirective::TransportClose { .. })
        )) && e.active().unwrap().radio_id() == Some(rb)
    );
    chk(&e, &steps[3]);

    assert!(has_rm_pairing(&begin_erase(&mut e, rb, false, 500, 5), rb));
    let _ = removed(&mut e, rb, PairingOutcome::Cancelled, 510, 5);
    assert!(store.fetch_pending_radio_erases().unwrap().is_empty());

    let eb = begin_erase(&mut e, rb, true, 1_000, 10);
    let addr_b = store.fetch_pending_radio_erases().unwrap()[0].bluetooth_address;
    assert!(
        addr_b == Some(ble_b)
            && !eb.iter().any(|x| matches!(
                x,
                EngineEffect::Transport(mc1_app::TransportDirective::RemovePairing { .. })
            ))
    );
    let _ = ack_writes(&mut e, &eb, clock(1_050, 10));
    assert_eq!(
        e.next_deadline(),
        Some(MonotonicMillis(1_050 + RADIO_ERASE_REBOOT_GRACE_MS))
    );
    assert!(tick(&mut e, clock(1_050 + RADIO_ERASE_REBOOT_GRACE_MS - 1, 11)).is_empty());
    assert!(
        tick(&mut e, clock(1_050 + RADIO_ERASE_REBOOT_GRACE_MS, 11)).contains(
            &EngineEffect::Transport(mc1_app::TransportDirective::RemovePairing {
                radio_id: rb,
                bluetooth_address: Some(ble_b),
            })
        )
    );
    assert!(
        e.step(
            EngineInput::ResumePendingRadioErases {
                pairing_ready: false
            },
            clock(2_100, 12)
        )
        .unwrap()
        .contains(&EngineEffect::Push(
            mc1_app::PushEvent::RadioEraseDeferred { radio_id: rb }
        ))
    );
    assert_eq!(store.fetch_pending_radio_erases().unwrap().len(), 1);
    let fb = removed(&mut e, rb, PairingOutcome::Removed, 2_200, 12);
    assert!(
        fb.iter().any(|x| matches!(
            x,
            EngineEffect::Transport(mc1_app::TransportDirective::TransportClose { .. })
        )) && fb.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
                EngineConnectionState::Disconnected {
                    generation: Some(_),
                    reason: None,
                }
            ))
        ))
    );
    assert!(e.active().is_none() && store.fetch_device_by_radio_id(rb.0).unwrap().is_none());

    let (rc, pkc, ble_c) = (
        RadioId(seed_uuid(31)),
        seed_pubkey(0x43),
        BluetoothAddress::CoreBluetoothUuid(seed_uuid(30)),
    );
    store
        .save_device(&seed_device(rc.0, pkc, "Radio-C"))
        .unwrap();
    let (gc, _, _) = complete_handshake(
        &mut e,
        pkc,
        "Radio-C",
        7,
        Some(RadioEndpoint::Bluetooth {
            address: ble_c,
            display_name: Some("Radio-C".into()),
        }),
        clock(2_300, 13),
    );
    let ec = begin_erase(&mut e, rc, true, 2_400, 13);
    let addr_c = store.fetch_pending_radio_erases().unwrap()[0].bluetooth_address;
    assert_eq!(addr_c, Some(ble_c));
    let wid_c = ec
        .iter()
        .find_map(|x| match x {
            EngineEffect::Transport(mc1_app::TransportDirective::SendFrame {
                write_id, ..
            }) => Some(*write_id),
            _ => None,
        })
        .expect("factory reset frame");
    let c_err_fx = e
        .step(
            EngineInput::WriteCompleted {
                generation: gc,
                write_id: wid_c,
                outcome: WriteOutcome::LinkRejectedBeforeSubmit,
            },
            clock(2_450, 13),
        )
        .unwrap();
    assert!(
        !c_err_fx.iter().any(|x| matches!(
            x,
            EngineEffect::Transport(mc1_app::TransportDirective::RemovePairing { .. })
        )) && c_err_fx.contains(&EngineEffect::Push(
            mc1_app::PushEvent::RadioEraseDeferred { radio_id: rc }
        )) && store.fetch_pending_radio_erases().unwrap().is_empty()
            && store.fetch_device_by_radio_id(rc.0).unwrap().is_some()
    );

    let (rd, pkd) = (RadioId(seed_uuid(33)), seed_pubkey(0x44));
    store
        .save_device(&seed_device(rd.0, pkd, "Radio-D"))
        .unwrap();
    let _ = complete_handshake(&mut e, pkd, "Radio-D", 7, None, clock(2_500, 14));
    let ed = begin_erase(&mut e, rd, true, 2_600, 14);
    let _ = ack_writes(&mut e, &ed, clock(2_650, 14));
    assert_eq!(
        e.next_deadline(),
        Some(MonotonicMillis(2_650 + RADIO_ERASE_REBOOT_GRACE_MS))
    );
    let _ = removed(&mut e, rd, PairingOutcome::Removed, 2_700, 14);
    assert!(
        e.next_deadline().is_none()
            && tick(&mut e, clock(2_650 + RADIO_ERASE_REBOOT_GRACE_MS + 10, 16)).is_empty()
    );

    let legacy_addr = BluetoothAddress::CoreBluetoothUuid(seed_uuid(97));
    store.with_write_tx(|tx| {
        tx.execute(
            "INSERT INTO local_pending_radio_erases (radio_id, bluetooth_address_kind, bluetooth_address, radio_name, is_factory_reset) VALUES (?1, ?2, ?3, 'Legacy', NULL);",
            (&seed_uuid(99)[..], legacy_addr.sql_transport_kind(), legacy_addr.as_bytes()),
        )?;
        Ok(())
    }).unwrap();
    let lrid = RadioId(seed_uuid(99));
    assert!(
        e.step(
            EngineInput::ResumePendingRadioErases {
                pairing_ready: true
            },
            clock(2_500, 14)
        )
        .unwrap()
        .contains(&EngineEffect::Transport(
            mc1_app::TransportDirective::RemovePairing {
                radio_id: lrid,
                bluetooth_address: Some(legacy_addr),
            }
        ))
    );
    assert!(
        removed(&mut e, lrid, PairingOutcome::Cancelled, 2_600, 15).contains(&EngineEffect::Push(
            mc1_app::PushEvent::RadioEraseDeferred { radio_id: lrid }
        ))
    );
}
