use crate::common::raw::{
    FIXED_EPOCH, ack_writes, clock, drive_to_ready_with, ed25519_public_key_from_expanded,
    make_clamped_key64, mesh_contact_for, message_sent_frame, open_engine, rx, rx_log_frame,
    seed_device, seed_uuid, test_encrypt_dm_with_shared_secret, tick,
};
use mc1_app::{AppEngine, EngineClock, EngineEffect, EngineInput};
use mc1_codecs::{DeviceId, LinkGeneration, MonotonicMillis};
use mc1_store::store::diagnostics::{DECRYPT_STATUS_DM_NO_MATCHING_KEY, DECRYPT_STATUS_SUCCESS};
use mc1_store::store::messages::MESSAGE_STATUS_SENT;
use meshcore::{
    ContactType, ExpandedPrivateKey, MeshContact, PayloadType, RouteType, ed25519_public_to_x25519,
    x25519_diffie_hellman,
};

fn dm_pkt(self_priv: &ExpandedPrivateKey, sender_pk: [u8; 32], ts: u32, text: &str) -> Vec<u8> {
    let sx = ed25519_public_to_x25519(&sender_pk).unwrap();
    let shared = x25519_diffie_hellman(&self_priv.x25519_secret(), &sx).unwrap();
    let payload = test_encrypt_dm_with_shared_secret(
        ed25519_public_key_from_expanded(self_priv.as_bytes())[0],
        sender_pk[0],
        ts,
        0,
        None,
        text,
        &shared,
    );
    let hdr =
        (RouteType::Direct.as_byte() & 0x03) | ((PayloadType::TextMessage.as_byte() & 0x0F) << 2);
    [&[hdr, 0][..], &payload].concat()
}

fn connect(
    e: &mut AppEngine,
    dev: DeviceId,
    pk: [u8; 32],
    priv_k: Option<[u8; 64]>,
    cs: &[MeshContact],
    clk: EngineClock,
) -> (LinkGeneration, EngineClock) {
    let chs = [(0u8, "Public".into(), [0x11; 16])];
    let (g, cur, _, _) = drive_to_ready_with(
        e,
        dev,
        pk,
        "EdgeRadio",
        12,
        "RAK 4631",
        priv_k,
        cs,
        &chs,
        clk,
    );
    (g, cur)
}

#[test]
fn private_key_single_owner_background_clear_and_disconnect_retains_sent_dm() {
    let (_d, store, mut e) = open_engine();
    let (dev, rid, raw) = (
        DeviceId(seed_uuid(7101)),
        seed_uuid(7102),
        make_clamped_key64(0x5A),
    );
    let pk_exp = ExpandedPrivateKey::from_slice(&raw).unwrap();
    let (self_pk, sender_pk) = (
        ed25519_public_key_from_expanded(pk_exp.as_bytes()),
        ed25519_public_key_from_expanded(&make_clamped_key64(0x6B)),
    );
    store
        .save_device(&seed_device(dev.0, rid, self_pk, "EdgeRadio", false))
        .unwrap();
    let contact = mesh_contact_for(sender_pk, "Sender", ContactType::Chat, 0xFF, Vec::new(), 0);

    let (g, mut clk) = connect(
        &mut e,
        dev,
        self_pk,
        Some(raw),
        &[contact],
        clock(1_000, 100),
    );
    let dm_fg = dm_pkt(&pk_exp, sender_pk, FIXED_EPOCH + 101, "fg dm");
    let _ = rx(&mut e, g, rx_log_frame(14, -75, &dm_fg), clk);

    assert!(
        e.step(EngineInput::AppDidEnterBackground, clk)
            .unwrap()
            .contains(&EngineEffect::Transport(
                mc1_app::TransportDirective::PrepareForBackground
            ))
    );
    assert_eq!(e.next_deadline(), None);
    clk.monotonic = MonotonicMillis(clk.monotonic.0 + 200);
    let _ = e
        .step(
            EngineInput::AppWillEnterForeground {
                utc_offset_secs: None,
            },
            clk,
        )
        .unwrap();
    assert_eq!(e.next_deadline(), None);
    let _ = tick(&mut e, clk);
    assert_eq!(
        store
            .fetch_rx_log_entries(rid, 10)
            .unwrap()
            .iter()
            .find(|x| x.raw_payload == dm_fg)
            .unwrap()
            .decrypt_status,
        DECRYPT_STATUS_SUCCESS
    );

    let (cid, dm_id) = (
        store.fetch_contacts_without_avatars(rid).unwrap()[0].id,
        seed_uuid(7120),
    );
    let inp = EngineInput::EnqueueDirectMessage {
        message_id: dm_id,
        contact_id: cid,
        text: "retain on disc".into(),
        text_type: 0,
        reply_to_id: None,
        is_resend: false,
        is_single_attempt: true,
    };
    let out = e.step(inp, clk).unwrap();
    let _ = ack_writes(&mut e, &out, clk);
    let _ = rx(
        &mut e,
        g,
        message_sent_frame(0, [0x11, 0x22, 0x33, 0x44], 1_000),
        clk,
    );
    assert_eq!(
        store.fetch_message(dm_id).unwrap().unwrap().status,
        MESSAGE_STATUS_SENT
    );

    let _ = rx(
        &mut e,
        g,
        rx_log_frame(10, -88, &[0x15, 0x00, 0xAA, 0xBB]),
        clk,
    );
    let disk_rx = || store.fetch_rx_log_entries(rid, 100).unwrap().len();
    assert_eq!(disk_rx(), 2);
    let _ = e
        .step(EngineInput::TransportDisconnected { generation: g }, clk)
        .unwrap();
    assert!(
        e.active().is_none()
            && store.fetch_message(dm_id).unwrap().unwrap().status == MESSAGE_STATUS_SENT
            && store.fetch_pending_sends_for_message(dm_id).unwrap().len() == 1
            && disk_rx() == 2
    );

    let (g2, clk2) = connect(
        &mut e,
        dev,
        self_pk,
        None,
        &[],
        clock(clk.monotonic.0 + 1_000, 105),
    );
    let dm_nk = dm_pkt(&pk_exp, sender_pk, FIXED_EPOCH + 106, "no key");
    let _ = rx(&mut e, g2, rx_log_frame(14, -75, &dm_nk), clk2);
    let _ = tick(&mut e, clk2);
    assert_eq!(
        store
            .fetch_rx_log_entries(rid, 10)
            .unwrap()
            .into_iter()
            .find(|x| x.raw_payload == dm_nk)
            .unwrap()
            .decrypt_status,
        DECRYPT_STATUS_DM_NO_MATCHING_KEY
    );
}
