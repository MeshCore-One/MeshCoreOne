#![forbid(unsafe_code)]

mod common;

use common::persistence_seeds::{
    make_contact_frame, make_device, open_temp_store, seed_pubkey, seed_uuid,
};
use mc1_store::store::discovered_nodes::MAX_DISCOVERED_NODES;
use meshcore::ContactType;

#[test]
fn discovered_nodes_cap_stale_received_at_and_clear() {
    let (_dir, store) = open_temp_store();
    let (dev_id, rid) = (seed_uuid(1), seed_uuid(2));
    store
        .save_device(&make_device(
            dev_id,
            rid,
            seed_pubkey(0x10, 0).to_vec(),
            "R",
            true,
            vec![],
            vec![],
        ))
        .unwrap();

    let mut frames = Vec::new();
    for i in 0..=MAX_DISCOVERED_NODES {
        let mut pk = [0u8; 32];
        pk[0..4].copy_from_slice(&(i as u32).to_be_bytes());
        frames.push((
            make_contact_frame(pk, "N", ContactType::Repeater, 0, i as u32),
            (i + 10) as f64,
        ));
    }
    let refs: Vec<(&_, f64)> = frames.iter().map(|(f, ts)| (f, *ts)).collect();
    store.batch_upsert_discovered_nodes(rid, &refs).unwrap();
    let nodes = store.fetch_discovered_nodes(rid).unwrap();
    assert_eq!(nodes.len(), MAX_DISCOVERED_NODES);
    let stale = store
        .batch_upsert_discovered_nodes(rid, &[(&frames[1].0, 1.0)])
        .unwrap()
        .pop()
        .unwrap();
    assert_eq!(stale.0.last_heard, 11.0);
    store
        .delete_discovered_node_by_public_key(rid, &nodes[0].public_key)
        .unwrap();
    store.clear_discovered_nodes(rid).unwrap();
    assert!(store.fetch_discovered_nodes(rid).unwrap().is_empty());
}

#[test]
fn batch_save_contacts_preserves_favorite_and_flags_and_battery_ignores_self_snapshot() {
    use mc1_store::store::NodeStatusMetrics;
    use mc1_store::store::contacts::ContactLocalFieldsPatch;
    use meshcore::ContactFlags;

    let (_dir, store) = open_temp_store();
    let (dev_id, rid) = (seed_uuid(10), seed_uuid(11));
    let self_pk = seed_pubkey(0x20, 0);
    store
        .save_device(&make_device(
            dev_id,
            rid,
            self_pk.to_vec(),
            "R",
            true,
            vec![],
            vec![],
        ))
        .unwrap();

    let pk_fav = seed_pubkey(0x31, 0);
    let pk_local_fav = seed_pubkey(0x32, 0);
    let pk_new_fav = seed_pubkey(0x33, 0);

    let (cid_fav, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(pk_fav, "FavOld", ContactType::Chat, 0, 1_700_000_010),
        )
        .unwrap();
    store.update_contact_favorite(cid_fav, true).unwrap();
    let pre_fav = store
        .fetch_contact_without_avatar_by_id(cid_fav)
        .unwrap()
        .unwrap();
    assert!(pre_fav.is_favorite && (pre_fav.flags & ContactFlags::FAVORITE.0) != 0);

    let (cid_local_fav, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(
                pk_local_fav,
                "LocalFav",
                ContactType::Chat,
                0,
                1_700_000_010,
            ),
        )
        .unwrap();
    store
        .update_contact_local_fields(
            cid_local_fav,
            ContactLocalFieldsPatch {
                nickname: mc1_store::store::ContactNicknameUpdate::Unchanged,
                is_blocked: None,
                is_favorite: Some(true),
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: None,
                ocv: None,
            },
        )
        .unwrap();
    let pre_local = store
        .fetch_contact_without_avatar_by_id(cid_local_fav)
        .unwrap()
        .unwrap();
    assert!(pre_local.is_favorite && (pre_local.flags & ContactFlags::FAVORITE.0) != 0);

    let mut f_fav = make_contact_frame(pk_fav, "FavNew", ContactType::Chat, 0, 1_700_000_050);
    f_fav.flags = ContactFlags::TELEMETRY_BASE;
    let f_local = make_contact_frame(
        pk_local_fav,
        "LocalNew",
        ContactType::Chat,
        0,
        1_700_000_060,
    );
    let mut f_new = make_contact_frame(pk_new_fav, "BrandNew", ContactType::Chat, 0, 1_700_000_070);
    f_new.flags = ContactFlags::FAVORITE;

    store
        .batch_save_contacts_from_frames(rid, &[f_fav, f_local, f_new], 1_700_000_100.0)
        .unwrap();

    let after_fav = store
        .fetch_contact_without_avatar_by_id(cid_fav)
        .unwrap()
        .unwrap();
    assert_eq!(after_fav.name, "FavNew");
    assert!(after_fav.is_favorite);
    assert_eq!(
        after_fav.flags,
        ContactFlags::FAVORITE.0 | ContactFlags::TELEMETRY_BASE.0
    );
    assert_eq!(after_fav.last_heard_timestamp, Some(1_700_000_050));

    let after_local = store
        .fetch_contact_without_avatar_by_id(cid_local_fav)
        .unwrap()
        .unwrap();
    assert_eq!(after_local.name, "LocalNew");
    assert!(after_local.is_favorite && (after_local.flags & ContactFlags::FAVORITE.0) != 0);

    let after_new = store
        .fetch_contact_without_avatar_by_public_key(rid, &pk_new_fav)
        .unwrap()
        .unwrap();
    assert!(after_new.is_favorite && (after_new.flags & ContactFlags::FAVORITE.0) != 0);

    let shared_pk = self_pk.to_vec();
    store
        .record_node_status_snapshot(
            &shared_pk,
            Some(&NodeStatusMetrics {
                battery_millivolts: Some(3_850),
                ..Default::default()
            }),
            None,
            None,
            None,
            1_700_000_100.0,
        )
        .unwrap();
    let baseline = store
        .fetch_latest_battery_snapshots(std::slice::from_ref(&shared_pk))
        .unwrap();
    assert_eq!(baseline[&shared_pk].battery_millivolts, Some(3_850));

    let self_snap_id = store
        .record_self_telemetry_snapshot(
            dev_id,
            rid,
            &shared_pk,
            Some(&[mc1_store::backup::dto::TelemetrySnapshotEntryDto {
                channel: 1,
                entry_type: "Voltage".to_owned(),
                value: 4.15,
            }]),
            None,
            1_700_000_200.0,
        )
        .unwrap()
        .expect("self snapshot created");
    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE node_status_snapshots SET battery_millivolts = 4150 WHERE id = ?1;",
                [&self_snap_id[..]],
            )?;
            Ok(())
        })
        .unwrap();
    let self_snaps = store
        .fetch_self_telemetry_snapshots(rid, &shared_pk)
        .unwrap();
    assert_eq!(self_snaps.len(), 1);
    assert_eq!(self_snaps[0].battery_millivolts, Some(4_150));

    let after_self = store
        .fetch_latest_battery_snapshots(std::slice::from_ref(&shared_pk))
        .unwrap();
    let remote = after_self
        .get(&shared_pk)
        .expect("remote battery snapshot must remain visible");
    assert_eq!(remote.battery_millivolts, Some(3_850));
    assert_eq!(remote.self_radio_id, None);
}

#[test]
fn touch_contact_heard_is_monotonic_and_future_clamped_on_discovered_nodes() {
    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(300);
    store
        .save_device(&make_device(
            seed_uuid(301),
            rid,
            seed_pubkey(0x31, 0).to_vec(),
            "HeardNode",
            true,
            vec![],
            vec![],
        ))
        .unwrap();

    let pk_existing = seed_pubkey(0x32, 0);
    let pk_fresh = seed_pubkey(0x33, 0);
    let frame_existing = make_contact_frame(pk_existing, "PeerA", ContactType::Chat, 0, 10_000);
    let frame_fresh = make_contact_frame(pk_fresh, "PeerB", ContactType::Chat, 0, 10_000);
    store.save_contact_from_frame(rid, &frame_existing).unwrap();
    store.save_contact_from_frame(rid, &frame_fresh).unwrap();
    store
        .batch_upsert_discovered_nodes(rid, &[(&frame_existing, 10_000.0)])
        .unwrap();

    let before = store.fetch_discovered_nodes(rid).unwrap();
    assert_eq!(before.len(), 1);
    assert_eq!(before[0].last_heard, 10_000.0);

    assert!(
        store
            .touch_contact_heard(rid, &pk_existing, 9_000.0, 10_050.0)
            .unwrap()
    );
    let after_delayed = store
        .fetch_discovered_nodes(rid)
        .unwrap()
        .into_iter()
        .find(|n| n.public_key == pk_existing)
        .unwrap();
    assert_eq!(after_delayed.last_heard, 10_000.0);

    assert!(
        store
            .touch_contact_heard(rid, &pk_existing, 50_000.0, 10_100.0)
            .unwrap()
    );
    let after_future = store
        .fetch_discovered_nodes(rid)
        .unwrap()
        .into_iter()
        .find(|n| n.public_key == pk_existing)
        .unwrap();
    assert_eq!(after_future.last_heard, 10_400.0);
    assert_eq!(
        store
            .fetch_contact_without_avatar_by_public_key(rid, &pk_existing)
            .unwrap()
            .unwrap()
            .last_heard_timestamp,
        Some(10_400)
    );

    assert!(
        store
            .touch_contact_heard(rid, &pk_fresh, 90_000.0, 10_200.0)
            .unwrap()
    );
    let fresh_node = store
        .fetch_discovered_nodes(rid)
        .unwrap()
        .into_iter()
        .find(|n| n.public_key == pk_fresh)
        .unwrap();
    assert_eq!(fresh_node.last_heard, 10_500.0);
}
