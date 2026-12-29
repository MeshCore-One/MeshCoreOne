use crate::common::persistence_seeds::{
    make_device, make_msg as seed_msg, open_temp_store, seed_date, seed_pubkey, seed_uuid,
};
use mc1_store::backup::dto::MessageDto;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::diagnostics::{ChannelMessageRegionUpdate, DmMessageRegionUpdate};
use mc1_store::store::messages::{
    IncomingCanonicalContext, IncomingPathAdmission, MESSAGE_DIRECTION_INCOMING,
    MESSAGE_DIRECTION_OUTGOING, MESSAGE_STATUS_DELIVERED,
};
use meshcore::RouteType;

fn make_msg(id: UuidBytes, radio_id: UuidBytes, text: &str, ts: u32, epoch: f64) -> MessageDto {
    let mut m = seed_msg(
        id,
        radio_id,
        None,
        Some(0),
        text,
        ts,
        epoch,
        MESSAGE_DIRECTION_INCOMING,
        MESSAGE_STATUS_DELIVERED,
    );
    m.is_read = false;
    m.path_length = 0xFF;
    m.sender_node_name = None;
    m
}

#[test]
fn admit_incoming_path_canonical_context_and_region_route_backfill() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(701);
    store
        .save_device(&make_device(
            seed_uuid(700),
            rid,
            seed_pubkey(1, 0).to_vec(),
            "Radio",
            true,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let (unscoped, ambig, keep_ambig, keep_route) = (
        seed_uuid(702),
        seed_uuid(703),
        seed_uuid(704),
        seed_uuid(705),
    );
    let mut m_keep_ambig = make_msg(keep_ambig, rid, "ka", 1_703_700_003, seed_date(5));
    m_keep_ambig.region_scope_matches = vec!["North".into(), "South".into()];
    let mut m_keep_route = make_msg(keep_route, rid, "kr", 1_703_700_004, seed_date(7));
    m_keep_route.route_type = Some(RouteType::TcFlood.as_byte());
    for m in [
        make_msg(unscoped, rid, "u", 1_703_700_001, seed_date(1)),
        make_msg(ambig, rid, "a", 1_703_700_002, seed_date(3)),
        m_keep_ambig,
        m_keep_route,
    ] {
        store.save_message(&m).unwrap();
    }

    let admit = |id, path: &[u8], dt, route: RouteType, scope: Option<&str>, matches: &[&str]| {
        store.admit_incoming_path(
            id,
            path,
            1,
            Some(5.0),
            Some(-80),
            seed_date(dt),
            None,
            Some(&IncomingCanonicalContext {
                route_type: Some(i64::from(route.as_byte())),
                region_scope: scope.map(ToOwned::to_owned),
                region_scope_matches: matches.iter().map(|s| (*s).to_owned()).collect(),
            }),
        )
    };
    assert_eq!(
        admit(unscoped, &[0x11], 2, RouteType::Flood, None, &[]).unwrap(),
        IncomingPathAdmission::AdoptedCanonical
    );
    let _ = admit(
        ambig,
        &[0x22],
        4,
        RouteType::TcFlood,
        None,
        &["North", "South"],
    )
    .unwrap();
    let _ = admit(
        keep_ambig,
        &[0x33],
        6,
        RouteType::TcFlood,
        Some("Other"),
        &["Other"],
    )
    .unwrap();
    let _ = admit(
        keep_route,
        &[0x44],
        8,
        RouteType::Flood,
        Some("Cascade"),
        &["Cascade"],
    )
    .unwrap();

    let (su, sa, ska, skr) = (
        store.fetch_message(unscoped).unwrap().unwrap(),
        store.fetch_message(ambig).unwrap().unwrap(),
        store.fetch_message(keep_ambig).unwrap().unwrap(),
        store.fetch_message(keep_route).unwrap().unwrap(),
    );
    assert_eq!(
        (
            su.route_type,
            su.region_scope,
            su.region_scope_matches.is_empty()
        ),
        (Some(RouteType::Flood.as_byte()), None, true)
    );
    assert_eq!(
        (sa.route_type, sa.region_scope, sa.region_scope_matches),
        (
            Some(RouteType::TcFlood.as_byte()),
            None,
            vec!["North".to_owned(), "South".to_owned()]
        )
    );
    assert_eq!(
        (ska.route_type, ska.region_scope, ska.region_scope_matches),
        (
            Some(RouteType::TcFlood.as_byte()),
            None,
            vec!["North".to_owned(), "South".to_owned()]
        )
    );
    assert_eq!(
        (
            skr.route_type,
            skr.region_scope.as_deref(),
            skr.region_scope_matches
        ),
        (
            Some(RouteType::TcFlood.as_byte()),
            Some("Cascade"),
            vec!["Cascade".into()]
        )
    );

    let (inc_unk, out_id, dm_unk) = (seed_uuid(706), seed_uuid(707), seed_uuid(708));
    let mut m_out = make_msg(out_id, rid, "out", 1_703_800_002, seed_date(10));
    m_out.direction = MESSAGE_DIRECTION_OUTGOING;
    let mut m_dm = make_msg(dm_unk, rid, "dm", 1_703_800_003, seed_date(11));
    m_dm.channel_index = None;
    m_dm.contact_id = Some(seed_uuid(709));
    m_dm.sender_key_prefix = Some(vec![0xAB, 0xCD]);
    for m in [
        make_msg(inc_unk, rid, "inc", 1_703_800_001, seed_date(9)),
        m_out,
        m_dm,
    ] {
        store.save_message(&m).unwrap();
    }
    store
        .batch_update_message_regions(&[
            (inc_unk, None, vec![]),
            (out_id, Some("Cascade".into()), vec!["Cascade".into()]),
        ])
        .unwrap();
    store
        .batch_update_channel_message_region(
            rid,
            &[ChannelMessageRegionUpdate {
                channel_index: 0,
                sender_timestamp: 1_703_800_001,
                region_scope: Some("Cascade".into()),
                region_scope_matches: vec!["Cascade".into()],
            }],
        )
        .unwrap();
    store
        .batch_update_dm_message_region(
            rid,
            &[DmMessageRegionUpdate {
                sender_prefix_byte: 0xAB,
                sender_timestamp: 1_703_800_003,
                region_scope: Some("Germany".into()),
                region_scope_matches: vec!["Germany".into()],
            }],
        )
        .unwrap();
    assert_eq!(
        store.fetch_message(inc_unk).unwrap().unwrap().route_type,
        Some(RouteType::TcFlood.as_byte())
    );
    assert_eq!(
        store.fetch_message(out_id).unwrap().unwrap().route_type,
        None
    );
    assert_eq!(
        store.fetch_message(dm_unk).unwrap().unwrap().route_type,
        Some(RouteType::TcFlood.as_byte())
    );
}

#[test]
fn outgoing_admit_sent_echo_deduplicates_identical_path_repeats_without_rx_log() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(801);
    store
        .save_device(&make_device(
            seed_uuid(800),
            rid,
            seed_pubkey(2, 0).to_vec(),
            "Radio",
            true,
            Vec::new(),
            Vec::new(),
        ))
        .unwrap();

    let out_id = seed_uuid(802);
    let mut m_out = make_msg(out_id, rid, "echo-out", 1_703_900_001, seed_date(1));
    m_out.direction = MESSAGE_DIRECTION_OUTGOING;
    store.save_message(&m_out).unwrap();

    let c1 = store
        .admit_sent_echo(
            out_id,
            1_703_900_001,
            seed_date(2),
            &[0xAA, 0xBB],
            2,
            Some(4.5),
            Some(-75),
            None,
        )
        .unwrap();
    let c2 = store
        .admit_sent_echo(
            out_id,
            1_703_900_001,
            seed_date(3),
            &[0xAA, 0xBB],
            2,
            Some(5.0),
            Some(-72),
            None,
        )
        .unwrap();
    let c3 = store
        .admit_sent_echo(
            out_id,
            1_703_900_001,
            seed_date(4),
            &[0xCC, 0xDD],
            2,
            Some(5.5),
            Some(-70),
            None,
        )
        .unwrap();
    assert_eq!((c1, c2, c3), (Some(1), None, Some(2)));
    assert_eq!(store.fetch_message_repeats(out_id).unwrap().len(), 2);
    assert_eq!(
        store.fetch_message(out_id).unwrap().unwrap().heard_repeats,
        2
    );

    let inc_id = seed_uuid(803);
    store
        .save_message(&make_msg(inc_id, rid, "inc", 1_703_900_002, seed_date(4)))
        .unwrap();
    assert_eq!(
        store
            .admit_incoming_path(
                inc_id,
                &[0x11],
                1,
                Some(3.0),
                Some(-80),
                seed_date(5),
                None,
                None,
            )
            .unwrap(),
        IncomingPathAdmission::AdoptedCanonical
    );
    assert_eq!(
        store
            .admit_incoming_path(
                inc_id,
                &[0xAA, 0xBB],
                2,
                Some(4.0),
                Some(-78),
                seed_date(6),
                None,
                None,
            )
            .unwrap(),
        IncomingPathAdmission::RecordedExtra(1)
    );
    assert_eq!(
        store
            .admit_incoming_path(
                inc_id,
                &[0xAA, 0xBB],
                2,
                Some(4.2),
                Some(-77),
                seed_date(7),
                None,
                None,
            )
            .unwrap(),
        IncomingPathAdmission::Unchanged
    );
    assert_eq!(store.fetch_message_repeats(inc_id).unwrap().len(), 1);
    assert_eq!(
        store.fetch_message(inc_id).unwrap().unwrap().heard_repeats,
        1
    );
}
