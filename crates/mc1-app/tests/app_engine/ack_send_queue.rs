use crate::common::raw::{
    FIXED_EPOCH, clock, drive_to_ready_with, make_test_message_dto, mesh_contact_for, open_engine,
    seed_device, seed_pubkey, seed_uuid,
};
use mc1_app::EngineInput;
use mc1_codecs::{DeviceId, RadioId};
use mc1_store::store::messages::{MESSAGE_DIRECTION_INCOMING, MESSAGE_STATUS_DELIVERED};
use meshcore::ContactType;

#[test]
fn dm_reaction_admission_dedups_and_enforces_radio_partition() {
    let (_d, store, mut e) = open_engine();
    let (dev, rid, frid, self_pk) = (
        DeviceId(seed_uuid(9201)),
        RadioId(seed_uuid(9202)),
        RadioId(seed_uuid(9203)),
        seed_pubkey(0x11),
    );
    store
        .save_device(&seed_device(dev.0, rid.0, self_pk, "QueueRadio", false))
        .unwrap();
    store
        .save_device(&seed_device(
            seed_uuid(9204),
            frid.0,
            seed_pubkey(0x33),
            "OtherRadio",
            false,
        ))
        .unwrap();
    let peer = mesh_contact_for(
        seed_pubkey(0x22),
        "Bob",
        ContactType::Chat,
        0xFF,
        Vec::new(),
        0,
    );
    let pid = store.save_contact_from_frame(rid.0, &peer).unwrap().0;
    let (tgt, ftgt) = (seed_uuid(9222), seed_uuid(9223));
    store
        .save_message(&make_test_message_dto(
            tgt,
            rid,
            Some(pid),
            None,
            "react to me",
            FIXED_EPOCH,
            MESSAGE_DIRECTION_INCOMING,
            MESSAGE_STATUS_DELIVERED,
        ))
        .unwrap();
    store
        .save_message(&make_test_message_dto(
            ftgt,
            frid,
            None,
            None,
            "foreign target",
            FIXED_EPOCH,
            MESSAGE_DIRECTION_INCOMING,
            MESSAGE_STATUS_DELIVERED,
        ))
        .unwrap();

    let (_, clk, _, _) = drive_to_ready_with(
        &mut e,
        dev,
        self_pk,
        "SendRadio",
        12,
        "RAK 4631",
        None,
        &[peer],
        &[],
        clock(1_000, 10),
    );

    let mut enq = |target: [u8; 16]| {
        e.step(
            EngineInput::EnqueueReaction {
                message_id: None,
                target_message_id: target,
                emoji: "👍".into(),
                contact_id: Some(pid),
                channel_index: None,
                sender_name: "SendRadio".into(),
            },
            clk,
        )
        .unwrap()
    };

    let _ = enq(tgt);
    let rows = store.fetch_pending_sends(rid.0).unwrap();
    assert_eq!(rows.len(), 1);
    assert!(rows[0].is_single_attempt);

    let _ = enq(tgt);
    assert_eq!(
        store.fetch_pending_sends(rid.0).unwrap().len(),
        1,
        "duplicate reaction on same target must be suppressed"
    );

    let _ = enq(ftgt);
    assert!(
        store.fetch_pending_sends(frid.0).unwrap().is_empty(),
        "cross-radio reaction target must be rejected"
    );
}
