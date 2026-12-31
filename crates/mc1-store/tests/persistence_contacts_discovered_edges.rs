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
    let rid = seed_uuid(2);
    store
        .save_device(&make_device(
            rid,
            seed_pubkey(0x10, 0).to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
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
            ((i + 10) as i64) * 1_000,
        ));
    }
    let refs: Vec<(&_, i64)> = frames.iter().map(|(f, ts)| (f, *ts)).collect();
    store.batch_upsert_discovered_nodes(rid, &refs).unwrap();
    let nodes = store.fetch_discovered_nodes(rid).unwrap();
    assert_eq!(nodes.len(), MAX_DISCOVERED_NODES);
    let stale = store
        .batch_upsert_discovered_nodes(rid, &[(&frames[1].0, 1_000)])
        .unwrap()
        .pop()
        .unwrap();
    assert_eq!(stale.0.last_heard_ms, 11_000);
    assert_eq!(
        stale.0.id,
        mc1_store::codec::uuid_v5::derive_discovered_node_id(&rid, &frames[1].0.public_key)
    );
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
    let rid = seed_uuid(11);
    let self_pk = seed_pubkey(0x20, 0);
    store
        .save_device(&make_device(
            rid,
            self_pk.to_vec(),
            "R",
            mc1_store::backup::dto::PairingState::Paired,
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
            1_700_000_100_000,
        )
        .unwrap();
    let baseline = store
        .fetch_latest_battery_snapshots(std::slice::from_ref(&shared_pk))
        .unwrap();
    assert_eq!(baseline[&shared_pk].battery_millivolts, Some(3_850));

    let self_snap_ids = store
        .record_self_telemetry_snapshot(
            rid,
            &shared_pk,
            Some(&[mc1_store::backup::dto::TelemetrySnapshotEntryDto {
                channel: 1,
                is_mcu_temperature: false,
                sensor_type: mc1_store::backup::dto::LppSensorType::Voltage,
                value: 4.15,
            }]),
            None,
            1_700_000_200_000,
        )
        .unwrap()
        .expect("self snapshot created");
    assert_eq!(self_snap_ids.len(), 1);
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
            rid,
            seed_pubkey(0x31, 0).to_vec(),
            "HeardNode",
            mc1_store::backup::dto::PairingState::Paired,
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
        .batch_upsert_discovered_nodes(rid, &[(&frame_existing, 10_000_000)])
        .unwrap();

    let before = store.fetch_discovered_nodes(rid).unwrap();
    assert_eq!(before.len(), 1);
    assert_eq!(before[0].last_heard_ms, 10_000_000);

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
    assert_eq!(after_delayed.last_heard_ms, 10_000_000);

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
    assert_eq!(after_future.last_heard_ms, 10_400_000);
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
    assert_eq!(fresh_node.last_heard_ms, 10_500_000);
}

#[test]
fn zc_vcontact_projection_inclusions_exclusions_and_guards() {
    use common::persistence_seeds::make_msg;
    use mc1_codecs::zc_vcontact_public_key;
    use mc1_store::backup::dto::{MessageStatus, PairingState};
    use mc1_store::error::StorageError;
    use mc1_store::store::{
        ContactNicknameUpdate, TextRule, TextRuleLookIn, TextRuleMatchKind, TextRulesKind,
        TextRulesPreference, TextRulesSelection,
        contacts::ContactLocalFieldsPatch,
        messages::{DirectMessageAdmission, MESSAGE_DIRECTION_INCOMING},
    };
    use std::collections::{BTreeMap, BTreeSet};
    use std::sync::atomic::AtomicBool;

    let (_dir, store) = open_temp_store();
    let rid = seed_uuid(400);
    let radio_pk = seed_pubkey(0x41, 0);
    store
        .save_device(&make_device(
            rid,
            radio_pk.to_vec(),
            "ZephRadio",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();

    let vpk = zc_vcontact_public_key(&radio_pk).expect("32-byte radio key derives vcontact");
    let peer_pk = seed_pubkey(0x42, 0);

    let (vcontact_id, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(vpk, "Local CLI", ContactType::Chat, 0, 1_700_000_010),
        )
        .unwrap();
    let (peer_id, _) = store
        .save_contact_from_frame(
            rid,
            &make_contact_frame(peer_pk, "Alice", ContactType::Chat, 0, 1_700_000_011),
        )
        .unwrap();

    let v_by_id = store
        .fetch_contact_by_id(rid, vcontact_id)
        .unwrap()
        .expect("vcontact by id");
    assert!(v_by_id.is_virtual_local_cli);
    assert!(
        store
            .fetch_contact_without_avatar_by_id(vcontact_id)
            .unwrap()
            .unwrap()
            .is_virtual_local_cli
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid, &vpk)
            .unwrap()
            .unwrap()
            .is_virtual_local_cli
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_prefix(rid, &vpk[..6])
            .unwrap()
            .into_unique()
            .unwrap()
            .is_virtual_local_cli
    );

    let peer_by_id = store
        .fetch_contact_by_id(rid, peer_id)
        .unwrap()
        .expect("peer by id");
    assert!(!peer_by_id.is_virtual_local_cli);

    let serialized_v = serde_json::to_value(&v_by_id).unwrap();
    assert!(serialized_v.get("isVirtualLocalCli").is_none());
    assert!(serialized_v.get("is_virtual_local_cli").is_none());

    let all_contacts = store.fetch_contacts_without_avatars(rid).unwrap();
    assert_eq!(all_contacts.len(), 2);
    assert!(
        all_contacts
            .iter()
            .any(|c| c.id == vcontact_id && c.is_virtual_local_cli)
    );
    assert!(
        all_contacts
            .iter()
            .any(|c| c.id == peer_id && !c.is_virtual_local_cli)
    );

    let ids = store.fetch_contact_ids(rid).unwrap();
    assert!(ids.contains(&vcontact_id));
    assert!(ids.contains(&peer_id));

    let rule_pref = TextRulesPreference::new(
        BTreeMap::from([(TextRulesKind::DirectMessage, TextRulesSelection::All)]),
        vec![TextRule {
            id: seed_uuid(401),
            phrase: "spamtoken".to_owned(),
            look_in: TextRuleLookIn::Message,
            match_kind: TextRuleMatchKind::Contains,
        }],
    );

    let mut peer_spam_msg = make_msg(
        seed_uuid(402),
        rid,
        Some(peer_id),
        None,
        "peer spamtoken reply",
        1_700_000_100,
        1_700_000_100_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    peer_spam_msg.sender_key_prefix = Some(peer_pk[..6].to_vec());
    let (peer_admission, peer_recorded) = store
        .admit_direct_message_with_rules(
            &peer_spam_msg,
            0,
            Some(&peer_by_id),
            Some(&rule_pref),
            false,
        )
        .unwrap();
    assert_eq!(peer_admission, DirectMessageAdmission::Discarded);
    assert!(peer_recorded);

    let mut v_cli_msg = make_msg(
        seed_uuid(403),
        rid,
        Some(vcontact_id),
        None,
        "cli spamtoken status ok",
        1_700_000_101,
        1_700_000_101_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    v_cli_msg.sender_key_prefix = Some(vpk[..6].to_vec());
    let (v_admission, v_recorded) = store
        .admit_direct_message_with_rules(&v_cli_msg, 0, Some(&v_by_id), Some(&rule_pref), false)
        .unwrap();
    assert!(!v_recorded);
    match v_admission {
        DirectMessageAdmission::Saved(Some(updated)) => {
            assert_eq!(updated.id, vcontact_id);
            assert!(updated.is_virtual_local_cli);
        }
        other => panic!("expected vcontact DM saved, got {other:?}"),
    }

    let mut v_uncaptured_msg = make_msg(
        seed_uuid(404),
        rid,
        None,
        None,
        "uncaptured cli spamtoken ok",
        1_700_000_102,
        1_700_000_102_000,
        MESSAGE_DIRECTION_INCOMING,
        MessageStatus::Received,
    );
    v_uncaptured_msg.sender_key_prefix = Some(vpk[..6].to_vec());
    let (v_uncaptured_admission, v_uncaptured_recorded) = store
        .admit_direct_message_with_rules(&v_uncaptured_msg, 0, None, Some(&rule_pref), false)
        .unwrap();
    assert!(!v_uncaptured_recorded);
    assert_eq!(v_uncaptured_admission, DirectMessageAdmission::Saved(None));

    let convs = store.fetch_conversations(rid).unwrap();
    assert_eq!(convs.len(), 1);
    assert_eq!(convs[0].id, vcontact_id);
    assert!(convs[0].is_virtual_local_cli);

    let cancel = AtomicBool::new(false);
    let hits = store
        .search_global_messages_page(
            Some(rid),
            &mc1_store::store::message_search::MessageSearchFilter {
                raw_query: "spamtoken".to_owned(),
                include_direct: true,
                include_channels: false,
                include_rooms: false,
                ..Default::default()
            },
            None,
            20,
            &cancel,
        )
        .unwrap()
        .hits;
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].conversation_id, vcontact_id);
    assert_eq!(hits[0].id, v_cli_msg.id);

    let tr_convs = store
        .text_rules_conversations(Some(TextRulesKind::DirectMessage))
        .unwrap();
    assert_eq!(tr_convs.len(), 1);
    assert_eq!(tr_convs[0].key.conversation_id, peer_id);

    assert!(matches!(
        store.update_watchlist_membership(vcontact_id, rid, true),
        Err(StorageError::VirtualLocalCliNotAllowed)
    ));
    let peer_wl = store
        .update_watchlist_membership(peer_id, rid, true)
        .unwrap();
    assert!(peer_wl.is_my_node);
    assert!(!peer_wl.is_virtual_local_cli);

    store
        .with_write_tx(|tx| {
            tx.execute(
                "UPDATE contacts SET is_my_node = 1 WHERE id = ?1;",
                [&vcontact_id[..]],
            )?;
            Ok(())
        })
        .unwrap();
    let wl_contacts = store.fetch_watchlist_contacts(rid).unwrap();
    assert_eq!(wl_contacts.len(), 1);
    assert_eq!(wl_contacts[0].id, peer_id);

    assert!(matches!(
        store.update_contact_local_fields(
            vcontact_id,
            ContactLocalFieldsPatch {
                nickname: ContactNicknameUpdate::Unchanged,
                is_blocked: Some(true),
                is_favorite: None,
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: None,
                ocv: None,
            },
        ),
        Err(StorageError::VirtualLocalCliNotAllowed)
    ));
    let peer_blocked = store
        .update_contact_local_fields(
            peer_id,
            ContactLocalFieldsPatch {
                nickname: ContactNicknameUpdate::Unchanged,
                is_blocked: Some(true),
                is_favorite: None,
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: None,
                ocv: None,
            },
        )
        .unwrap();
    assert!(peer_blocked.contact.is_blocked);

    assert!(matches!(
        store.delete_contact(vcontact_id),
        Err(StorageError::VirtualLocalCliNotAllowed)
    ));
    let batch_deleted = store
        .delete_contacts(rid, &BTreeSet::from([vpk.to_vec(), peer_pk.to_vec()]))
        .unwrap();
    assert_eq!(batch_deleted, vec![peer_id]);
    assert!(
        store
            .fetch_contact_by_id(rid, vcontact_id)
            .unwrap()
            .is_some()
    );
    assert!(store.fetch_message(v_cli_msg.id).unwrap().is_some());

    store.clear_direct_conversation(vcontact_id).unwrap();
    assert!(store.fetch_message(v_cli_msg.id).unwrap().is_none());
    let survived = store
        .fetch_contact_by_id(rid, vcontact_id)
        .unwrap()
        .expect("clear preserves vcontact row");
    assert!(survived.is_virtual_local_cli);
    assert_eq!(survived.last_message_date_ms, None);

    assert!(store.delete_device(rid).unwrap().deleted);
    assert!(
        store
            .fetch_contact_without_avatar_by_id(vcontact_id)
            .unwrap()
            .is_none()
    );
}

#[test]
fn mesh_node_directory_merges_contacts_discovered_excludes_vcontact_and_preserves_unknown_type() {
    use mc1_store::{
        ContactNodeType, MeshNodeCoordinate, MeshNodePrefixMatch, MeshNodeSource,
        backup::dto::PairingState,
        store::{ContactNicknameUpdate, contacts::ContactLocalFieldsPatch},
    };
    use meshcore::{ContactFlags, MeshContact, MeshPath};

    let (_tmp, store) = open_temp_store();
    let rid = seed_uuid(9_001);
    let radio_pk = [0x42u8; 32];
    store
        .save_device(&make_device(
            rid,
            radio_pk.to_vec(),
            "Radio",
            PairingState::Paired,
            vec![],
            vec![],
        ))
        .unwrap();

    let saved_only_pk = [0x11u8; 32];
    let mut saved_only_frame =
        make_contact_frame(saved_only_pk, "SavedChat", ContactType::Chat, 0, 200);
    saved_only_frame.latitude_e6 = 37_774_900;
    saved_only_frame.longitude_e6 = -122_419_400;
    let (saved_only_id, _) = store
        .save_contact_from_frame(rid, &saved_only_frame)
        .unwrap();
    store
        .update_contact_local_fields(
            saved_only_id,
            ContactLocalFieldsPatch {
                nickname: ContactNicknameUpdate::Set("Alice Nick".to_owned()),
                is_blocked: None,
                is_favorite: Some(true),
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: None,
                ocv: None,
            },
        )
        .unwrap();

    let disc_only_pk = [0x22u8; 32];
    let mut disc_only_frame =
        make_contact_frame(disc_only_pk, "DiscRepeater", ContactType::Repeater, 0, 300);
    disc_only_frame.latitude_e6 = 45_515_200;
    disc_only_frame.longitude_e6 = -122_678_400;
    let disc_only = store
        .batch_upsert_discovered_nodes(rid, &[(&disc_only_frame, 1_500_000)])
        .unwrap()
        .pop()
        .unwrap()
        .0;
    store
        .set_inbound_hop_count(rid, &disc_only_pk, 3, Some(300))
        .unwrap();

    let mut merged_disc_newer_pk = [0x33u8; 32];
    merged_disc_newer_pk[0] = 0xAB;
    let mut merged_contact_frame = MeshContact {
        public_key: merged_disc_newer_pk,
        contact_type: ContactType::Repeater,
        flags: ContactFlags(0),
        out_path: MeshPath::direct(1, vec![0x01, 0x02]).unwrap(),
        advertised_name: "TowerAlpha".to_owned(),
        last_advertisement_secs: 400,
        latitude_e6: 10_000_000,
        longitude_e6: 20_000_000,
        last_modified_secs: 400,
    };
    let (merged_contact_id, _) = store
        .save_contact_from_frame(rid, &merged_contact_frame)
        .unwrap();
    store
        .update_contact_local_fields(
            merged_contact_id,
            ContactLocalFieldsPatch {
                nickname: ContactNicknameUpdate::Set("Hilltop".to_owned()),
                is_blocked: None,
                is_favorite: Some(true),
                clear_remote_cli: false,
                is_pinned: None,
                is_muted: None,
                ocv: None,
            },
        )
        .unwrap();
    merged_contact_frame.last_advertisement_secs = 550;
    merged_contact_frame.latitude_e6 = 47_606_200;
    merged_contact_frame.longitude_e6 = -122_332_100;
    let merged_disc_dto = store
        .batch_upsert_discovered_nodes(rid, &[(&merged_contact_frame, 2_000_000)])
        .unwrap()
        .pop()
        .unwrap()
        .0;
    store
        .set_inbound_hop_count(rid, &merged_disc_newer_pk, 2, Some(550))
        .unwrap();

    let mut merged_contact_newer_pk = [0x44u8; 32];
    merged_contact_newer_pk[0] = 0xAB;
    let mut newer_contact = MeshContact {
        public_key: merged_contact_newer_pk,
        contact_type: ContactType::Chat,
        flags: ContactFlags(0),
        out_path: MeshPath::flood(),
        advertised_name: "MobilePeer".to_owned(),
        last_advertisement_secs: 900,
        latitude_e6: 34_052_200,
        longitude_e6: -118_243_700,
        last_modified_secs: 900,
    };
    store.save_contact_from_frame(rid, &newer_contact).unwrap();
    newer_contact.last_advertisement_secs = 600;
    newer_contact.latitude_e6 = 1_000_000;
    newer_contact.longitude_e6 = 2_000_000;
    store
        .batch_upsert_discovered_nodes(rid, &[(&newer_contact, 1_900_000)])
        .unwrap();
    store
        .set_inbound_hop_count(rid, &merged_contact_newer_pk, 4, Some(600))
        .unwrap();

    let null_island_pk = [0x55u8; 32];
    let mut null_contact = MeshContact {
        public_key: null_island_pk,
        contact_type: ContactType::Unknown(0x7F),
        flags: ContactFlags(0),
        out_path: MeshPath::flood(),
        advertised_name: "FutureRole".to_owned(),
        last_advertisement_secs: 800,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: 800,
    };
    store.save_contact_from_frame(rid, &null_contact).unwrap();
    null_contact.last_advertisement_secs = 700;
    null_contact.latitude_e6 = 51_507_400;
    null_contact.longitude_e6 = -127_800;
    store
        .batch_upsert_discovered_nodes(rid, &[(&null_contact, 1_800_000)])
        .unwrap();

    let vpk = mc1_codecs::zc_vcontact_public_key(&radio_pk).unwrap();
    let vcontact_frame = MeshContact {
        public_key: vpk,
        contact_type: ContactType::Chat,
        flags: ContactFlags(0),
        out_path: MeshPath::flood(),
        advertised_name: "zc-vcontact".to_owned(),
        last_advertisement_secs: 999,
        latitude_e6: 12_345_600,
        longitude_e6: 65_432_100,
        last_modified_secs: 999,
    };
    let (vcontact_id, _) = store.save_contact_from_frame(rid, &vcontact_frame).unwrap();
    store
        .batch_upsert_discovered_nodes(rid, &[(&vcontact_frame, 3_000_000)])
        .unwrap();
    assert!(
        store
            .fetch_contact_by_id(rid, vcontact_id)
            .unwrap()
            .unwrap()
            .is_virtual_local_cli
    );

    let dir = store.fetch_mesh_node_directory(rid).unwrap();
    assert_eq!(dir.radio_id, rid);
    assert_eq!(dir.entries.len(), 5);
    assert!(dir.get_by_public_key(&vpk).is_none());
    assert!(
        store
            .fetch_mesh_node_by_public_key(rid, &vpk)
            .unwrap()
            .is_none()
    );
    assert_eq!(
        store.fetch_mesh_node_by_prefix(rid, &vpk[..4]).unwrap(),
        MeshNodePrefixMatch::None
    );

    let e_saved = dir.get_by_public_key(&saved_only_pk).unwrap();
    assert_eq!(e_saved.source, MeshNodeSource::SavedContact);
    assert!(e_saved.in_radio_contacts());
    assert_eq!(e_saved.contact_id, Some(saved_only_id));
    assert_eq!(e_saved.discovered_node_id, None);
    assert_eq!(e_saved.display_name, "Alice Nick");
    assert_eq!(e_saved.nickname.as_deref(), Some("Alice Nick"));
    assert_eq!(e_saved.node_type, ContactNodeType::Chat);
    assert_eq!(e_saved.inbound_hop_count, None);
    assert_eq!(
        e_saved.coordinate,
        Some(MeshNodeCoordinate {
            latitude: 37.7749,
            longitude: -122.4194,
        })
    );
    assert!(e_saved.is_favorite);

    let e_disc = dir.get_by_public_key(&disc_only_pk).unwrap();
    assert_eq!(e_disc.source, MeshNodeSource::DiscoveredOnly);
    assert!(!e_disc.in_radio_contacts());
    assert_eq!(e_disc.contact_id, None);
    assert_eq!(e_disc.discovered_node_id, Some(disc_only.id));
    assert_eq!(e_disc.display_name, "DiscRepeater");
    assert_eq!(e_disc.node_type, ContactNodeType::Repeater);
    assert_eq!(e_disc.inbound_hop_count, Some(3));
    assert_eq!(e_disc.inbound_hop_advert_timestamp, Some(300));
    assert_eq!(
        e_disc.coordinate,
        Some(MeshNodeCoordinate {
            latitude: 45.5152,
            longitude: -122.6784,
        })
    );

    let e_merged_disc_newer = dir.get_by_public_key(&merged_disc_newer_pk).unwrap();
    assert_eq!(e_merged_disc_newer.source, MeshNodeSource::Merged);
    assert!(e_merged_disc_newer.in_radio_contacts());
    assert_eq!(e_merged_disc_newer.contact_id, Some(merged_contact_id));
    assert_eq!(
        e_merged_disc_newer.discovered_node_id,
        Some(merged_disc_dto.id)
    );
    assert_eq!(e_merged_disc_newer.display_name, "Hilltop");
    assert_eq!(e_merged_disc_newer.inbound_hop_count, Some(2));
    assert_eq!(e_merged_disc_newer.out_path, vec![0x01, 0x02]);
    assert_eq!(e_merged_disc_newer.last_advert_timestamp, 550);
    assert_eq!(
        e_merged_disc_newer.coordinate,
        Some(MeshNodeCoordinate {
            latitude: 47.6062,
            longitude: -122.3321,
        })
    );

    let e_merged_contact_newer = dir.get_by_public_key(&merged_contact_newer_pk).unwrap();
    assert_eq!(e_merged_contact_newer.source, MeshNodeSource::Merged);
    assert_eq!(e_merged_contact_newer.inbound_hop_count, Some(4));
    assert_eq!(
        e_merged_contact_newer.coordinate,
        Some(MeshNodeCoordinate {
            latitude: 34.0522,
            longitude: -118.2437,
        })
    );

    let e_unknown = dir.get_by_public_key(&null_island_pk).unwrap();
    assert_eq!(e_unknown.node_type, ContactNodeType::Unknown(0x7F));
    assert_eq!(
        e_unknown.coordinate,
        Some(MeshNodeCoordinate {
            latitude: 51.5074,
            longitude: -0.1278,
        })
    );
    let stored_contact = store
        .fetch_contact_without_avatar_by_public_key(rid, &null_island_pk)
        .unwrap()
        .unwrap();
    assert_eq!(stored_contact.node_type, ContactNodeType::Unknown(0x7F));
    let json = serde_json::to_value(&stored_contact).unwrap();
    assert_eq!(json["typeRawValue"], 0x7F);
    let roundtripped: mc1_store::backup::dto::ContactDto = serde_json::from_value(json).unwrap();
    assert_eq!(roundtripped.node_type, ContactNodeType::Unknown(0x7F));

    match store.fetch_mesh_node_by_prefix(rid, &[0xAB]).unwrap() {
        MeshNodePrefixMatch::Ambiguous(items) => assert_eq!(items.len(), 2),
        other => panic!("expected Ambiguous for 0xAB, got {other:?}"),
    }
    match dir.match_prefix_of_type(&[0xAB], ContactNodeType::Repeater) {
        MeshNodePrefixMatch::Unique(entry) => assert_eq!(entry.public_key, merged_disc_newer_pk),
        other => panic!("expected Unique repeater for 0xAB, got {other:?}"),
    }
    assert_eq!(
        store
            .fetch_mesh_node_by_public_key(rid, &merged_disc_newer_pk)
            .unwrap()
            .as_ref(),
        Some(e_merged_disc_newer)
    );
}
