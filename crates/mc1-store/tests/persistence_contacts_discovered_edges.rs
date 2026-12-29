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
            1_700_000_100.0,
        )
        .unwrap();
    let baseline = store
        .fetch_latest_battery_snapshots(std::slice::from_ref(&shared_pk))
        .unwrap();
    assert_eq!(baseline[&shared_pk].battery_millivolts, Some(3_850));

    let self_snap_id = store
        .record_self_telemetry_snapshot(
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
        1_700_000_100.0,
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
        1_700_000_101.0,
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
        1_700_000_102.0,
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
        .search_global_messages(rid, "spamtoken", true, false, false, false, 20, &cancel)
        .unwrap();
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
    assert_eq!(survived.last_message_date, None);

    assert!(store.delete_device(rid).unwrap());
    assert!(
        store
            .fetch_contact_without_avatar_by_id(vcontact_id)
            .unwrap()
            .is_none()
    );
}
