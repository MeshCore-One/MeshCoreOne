use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx};
use crate::link_dispatch::CommandTag;
use crate::radio_link::CommandOutput;
use crate::sync::{ActiveSyncWork, SyncRunStage};
use crate::sync_contacts::{
    AdvertSyncRun, classify_contact_watermark, plan_advert_contact_sync_since,
};
use crate::types::{ADVERT_SYNC_DEBOUNCE_MS, EngineClock, EngineEffect};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::mc1_log;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{Command, MeshContact};
use std::collections::BTreeSet;
use tracing::Level;

const MAX_CONCURRENT_PATH_UPDATES: usize = 8;

#[derive(Default)]
pub(crate) struct LiveDiscoveryState {
    pending_unknown_adverts: BTreeSet<[u8; 32]>,
    pending_path_updates: BTreeSet<[u8; 32]>,
    needs_delta_sync: bool,
    debounce_deadline: Option<MonotonicMillis>,
    deferred_by_contact_mutation: bool,
    has_pending_fg_update: bool,
}

impl LiveDiscoveryState {
    fn arm(&mut self, now: MonotonicMillis) {
        let debounce = MonotonicMillis(now.0.saturating_add(ADVERT_SYNC_DEBOUNCE_MS));
        self.debounce_deadline.get_or_insert(debounce);
    }

    pub(crate) fn next_deadline(&self, fg: bool, can_delta: bool) -> Option<MonotonicMillis> {
        (fg && can_delta && self.needs_delta_sync)
            .then_some(self.debounce_deadline)
            .flatten()
    }

    pub(crate) fn take_matching_unknown_adverts(
        &mut self,
        fetched: &[MeshContact],
    ) -> Vec<[u8; 32]> {
        let mut matched = Vec::new();
        for c in fetched {
            if self.pending_unknown_adverts.remove(&c.public_key) {
                matched.push(c.public_key);
            }
        }
        matched
    }

    pub(crate) fn reconcile_fetched_contacts(
        &mut self,
        fetched: &[MeshContact],
        is_complete_full_snapshot: bool,
        matched_unknown: bool,
    ) {
        let had_unknown = matched_unknown || !self.pending_unknown_adverts.is_empty();
        for c in fetched {
            self.pending_unknown_adverts.remove(&c.public_key);
        }
        if self.pending_unknown_adverts.is_empty() && (is_complete_full_snapshot || had_unknown) {
            self.needs_delta_sync = false;
            self.debounce_deadline = None;
        }
    }
}

fn push_discovered(
    fx: &mut Fx,
    radio_id: RadioId,
    contact_id: UuidBytes,
    pk: [u8; 32],
    name: String,
    contact_type: u8,
    suppress: bool,
) {
    fx.push(EngineEffect::Push(
        crate::types::PushEvent::NewContactDiscovered {
            radio_id,
            contact_id,
            public_key: PublicKey(pk),
            name,
            contact_type,
            suppress_notification: suppress,
        },
    ));
}

impl AppEngine {
    fn discovery_scope(&self) -> Option<(RadioId, PublicKey)> {
        let s = self.session()?;
        if s.erase_in_progress || s.is_retiring() {
            return None;
        }
        Some((s.radio_id, s.public_key))
    }

    fn touch_heard(
        &mut self,
        rid: RadioId,
        pk: &[u8; 32],
        advert_ts: u32,
        seen_ts: u32,
    ) -> AppRes<bool> {
        Ok(self
            .store
            .touch_contact_heard(rid.0, pk, f64::from(advert_ts), f64::from(seen_ts))?)
    }

    pub(crate) fn handle_inbound_advertisement(
        &mut self,
        pk: [u8; 32],
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((rid, _)) = self.discovery_scope() else {
            return Ok(());
        };
        let ts = clock.unix.0;
        let known = self.touch_heard(rid, &pk, ts, ts)?;
        let is_in_foreground = self.is_in_foreground;
        if let Some(s) = self.session_for_mut(rid) {
            let ld = &mut s.live_discovery;
            ld.needs_delta_sync = true;
            if !known {
                ld.pending_unknown_adverts.insert(pk);
            }
            if is_in_foreground {
                ld.arm(clock.monotonic);
            } else if known {
                ld.has_pending_fg_update = true;
            }
        }
        if known && self.is_in_foreground {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ContactAdvertisementApplied {
                    radio_id: rid,
                    public_key: PublicKey(pk),
                },
            ));
        }
        Ok(())
    }

    pub(crate) fn handle_inbound_new_contact(
        &mut self,
        contact: MeshContact,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((rid, _)) = self.discovery_scope() else {
            return Ok(());
        };
        let results = self
            .store
            .batch_upsert_discovered_nodes(rid.0, &[(&contact, unix_secs_to_ms(clock.unix.0))])?;
        if results.is_empty() {
            return Ok(());
        }
        let suppress = self
            .session_for(rid)
            .is_some_and(|s| s.sync.suppress_notifications);
        for (n, is_new) in results {
            let Ok(pk) = <[u8; 32]>::try_from(n.public_key.as_slice()) else {
                continue;
            };
            if is_new {
                push_discovered(fx, rid, n.id, pk, n.name, n.node_type.as_byte(), suppress);
            } else if self.is_in_foreground {
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::ContactAdvertisementApplied {
                        radio_id: rid,
                        public_key: PublicKey(pk),
                    },
                ));
            }
        }
        if !self.is_in_foreground
            && let Some(s) = self.session_for_mut(rid)
        {
            s.live_discovery.has_pending_fg_update = true;
        }
        Ok(())
    }

    pub(crate) fn handle_inbound_path_update(&mut self, pk: [u8; 32], cx: &mut Cx) -> AppRes {
        let Some((rid, _)) = self.discovery_scope() else {
            return Ok(());
        };
        let is_in_foreground = self.is_in_foreground;
        let Some(s) = self.session_for_mut(rid) else {
            return Ok(());
        };
        if s.live_discovery.pending_path_updates.contains(&pk) {
            return Ok(());
        }
        let contact_sync_in_flight = s.sync.is_contact_sync_in_flight();
        let full_contacts_pending = matches!(
            &s.sync.work,
            ActiveSyncWork::Ordinary(run)
                if !matches!(
                    run.stage,
                    SyncRunStage::SyncingChannels(_) | SyncRunStage::PollingMessages { .. }
                )
        );
        let over_cap = s.live_discovery.pending_path_updates.len() >= MAX_CONCURRENT_PATH_UPDATES;
        if !s.is_ready() || contact_sync_in_flight || over_cap {
            if (!contact_sync_in_flight && !full_contacts_pending) || over_cap {
                let ld = &mut s.live_discovery;
                ld.needs_delta_sync = true;
                if is_in_foreground {
                    ld.arm(cx.clock.monotonic);
                }
            }
            return Ok(());
        }
        s.live_discovery.pending_path_updates.insert(pk);
        if let Err(err) = self.enqueue_command_into(
            CommandTag::LiveDiscoveryPathUpdate { public_key: pk },
            Command::GetContactByKey { public_key: pk },
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue GetContactByKey for PathUpdate", pub error = %err);
            if let Some(s) = self.session_for_mut(rid) {
                let ld = &mut s.live_discovery;
                ld.pending_path_updates.remove(&pk);
                ld.needs_delta_sync = true;
                if is_in_foreground {
                    ld.arm(cx.clock.monotonic);
                }
            }
        }
        Ok(())
    }

    pub(crate) fn on_live_discovery_path_update_finished(
        &mut self,
        pk: [u8; 32],
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        if let Some(s) = self.session_mut() {
            s.live_discovery.pending_path_updates.remove(&pk);
        }
        let Some((rid, _)) = self.discovery_scope() else {
            return Ok(());
        };
        match out {
            Ok(CommandOutput::Contact(Some(mut contact))) => {
                let is_blocked = self
                    .store
                    .fetch_contact_without_avatar_by_public_key(rid.0, &contact.public_key)?
                    .is_some_and(|c| c.is_blocked);
                if is_blocked {
                    self.strip_blocked_remote_cli_flag(&mut contact, cx);
                }
                let _ = self.store.batch_save_contacts_from_frames(
                    rid.0,
                    &[contact],
                    f64::from(cx.clock.unix.0),
                )?;
                if !self
                    .session_for(rid)
                    .is_some_and(|s| s.rx_log.has_contact_key(&pk))
                {
                    self.refresh_rx_log_contacts_and_reprocess(rid, cx.fx)?;
                }
                cx.fx
                    .push(EngineEffect::Dirty(crate::types::DirtyScopes::CONTACTS));
            }
            Ok(CommandOutput::Contact(None)) => {}
            Ok(_) | Err(_) => {
                let is_in_foreground = self.is_in_foreground;
                if let Some(s) = self.session_for_mut(rid) {
                    let ld = &mut s.live_discovery;
                    ld.needs_delta_sync = true;
                    if is_in_foreground {
                        ld.arm(cx.clock.monotonic);
                    }
                }
            }
        }
        Ok(())
    }

    pub(crate) fn handle_inbound_contact_deleted(&mut self, pk: [u8; 32], cx: &mut Cx) -> AppRes {
        let Some((rid, self_pk)) = self.discovery_scope() else {
            return Ok(());
        };
        if zc_vcontact_public_key(&self_pk.0).as_ref() == Some(&pk) {
            return Ok(());
        }
        if let Some(s) = self.session_for_mut(rid) {
            s.live_discovery.pending_unknown_adverts.remove(&pk);
        }
        let keys = BTreeSet::from([pk.to_vec()]);
        let prev_fails = self.store.fetch_watchlist_failures(rid.0)?.len();
        let deleted_ids = self.store.delete_contacts(rid.0, &keys)?;
        if deleted_ids.is_empty() {
            return Ok(());
        }
        self.cancel_watchlist_for_contacts_into(rid, &deleted_ids, cx)?;
        self.remove_remote_records_for_public_keys(rid, &keys, cx)?;
        let rx_keys = self.store.fetch_contact_public_keys_by_prefix(rid.0)?;
        if let Some(s) = self.session_for_mut(rid) {
            s.set_rx_log_contact_keys(rx_keys);
        }
        let after_fails = self.store.fetch_watchlist_failures(rid.0)?;
        if after_fails.len() != prev_fails {
            Self::emit_watchlist_failures(rid, after_fails, cx.fx);
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::ContactsDeleted {
                radio_id: rid,
                contact_ids: deleted_ids,
                clear_storage_full: true,
            },
        ));
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::NodeStorageFullChanged {
                radio_id: rid,
                is_full: false,
            },
        ));
        Ok(())
    }

    pub(crate) fn handle_inbound_contacts_full(&mut self, fx: &mut Fx) -> AppRes {
        if let Some((radio_id, _)) = self.discovery_scope() {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::NodeStorageFullChanged {
                    radio_id,
                    is_full: true,
                },
            ));
        }
        Ok(())
    }

    pub(crate) fn fire_due_live_discovery_timers(
        &mut self,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((rid, _)) = self.discovery_scope() else {
            return Ok(());
        };
        let due = self
            .session_for(rid)
            .and_then(|s| s.live_discovery.debounce_deadline)
            .is_some_and(|d| clock.monotonic >= d);
        if !due {
            return Ok(());
        }
        if let Some(s) = self.session_for_mut(rid) {
            s.live_discovery.debounce_deadline = None;
        }
        self.with_sq(clock, fx, |this, cx| {
            this.maybe_rearm_or_fire_live_delta_sync(cx)
        })
    }

    pub(crate) fn on_app_foregrounded_live_discovery(&mut self, cx: &mut Cx) -> AppRes {
        let Some((rid, _)) = self.discovery_scope() else {
            return Ok(());
        };
        let upd = self
            .session_for_mut(rid)
            .is_some_and(|s| std::mem::take(&mut s.live_discovery.has_pending_fg_update));
        if upd {
            cx.fx
                .push(EngineEffect::Dirty(crate::types::DirtyScopes::CONTACTS));
        }
        self.maybe_rearm_or_fire_live_delta_sync(cx)
    }

    pub(crate) fn resume_live_delta_sync_after_contact_mutation(&mut self, cx: &mut Cx) -> AppRes {
        let resume = self.session_mut().is_some_and(|s| {
            if std::mem::take(&mut s.live_discovery.deferred_by_contact_mutation) {
                s.live_discovery.debounce_deadline = None;
                true
            } else {
                false
            }
        });
        if resume {
            self.maybe_rearm_or_fire_live_delta_sync(cx)?;
        }
        Ok(())
    }

    pub(crate) fn maybe_rearm_or_fire_live_delta_sync(&mut self, cx: &mut Cx) -> AppRes {
        if !self.is_in_foreground {
            return Ok(());
        }
        let Some((rid, _)) = self.discovery_scope() else {
            return Ok(());
        };
        let Some(unknown) = self.session_for_mut(rid).and_then(|s| {
            if !s.live_discovery.needs_delta_sync
                || s.live_discovery
                    .debounce_deadline
                    .is_some_and(|dl| cx.clock.monotonic < dl)
            {
                return None;
            }
            s.live_discovery.debounce_deadline = None;
            if !s.is_ready() || !s.sync.is_idle() {
                s.live_discovery.arm(cx.clock.monotonic);
                return None;
            }
            if s.has_active_contact_mutation() {
                s.live_discovery.deferred_by_contact_mutation = true;
                s.live_discovery.arm(cx.clock.monotonic);
                return None;
            }
            s.live_discovery.deferred_by_contact_mutation = false;
            s.live_discovery.needs_delta_sync = false;
            Some(std::mem::take(
                &mut s.live_discovery.pending_unknown_adverts,
            ))
        }) else {
            return Ok(());
        };
        let stored = self
            .store
            .fetch_device_by_radio_id(rid.0)?
            .map(|d| d.last_contact_sync);
        let since_secs = plan_advert_contact_sync_since(classify_contact_watermark(stored), false);
        if let Some(s) = self.session_for_mut(rid) {
            s.sync.work = ActiveSyncWork::Advert(AdvertSyncRun {
                since_secs,
                auto_unknown: unknown,
            });
        }
        if let Err(err) = self.enqueue_contact_fetch(true, since_secs, cx.clock, cx.sq) {
            mc1_log!(Level::WARN, "failed to enqueue auto advert contact delta sync", pub error = %err);
            if let Some(s) = self.session_for_mut(rid)
                && let ActiveSyncWork::Advert(run) = std::mem::take(&mut s.sync.work)
            {
                s.live_discovery.needs_delta_sync = true;
                s.live_discovery
                    .pending_unknown_adverts
                    .extend(run.auto_unknown);
                s.live_discovery.arm(cx.clock.monotonic);
            }
            self.maybe_promote_waiting_ordinary_sync(cx)?;
        }
        Ok(())
    }

    pub(crate) fn finish_auto_advert_delta_round(
        &mut self,
        rid: RadioId,
        unknown_at_start: BTreeSet<[u8; 32]>,
        fetched: &[MeshContact],
        clock: EngineClock,
        synced: bool,
        fx: &mut Fx,
    ) -> AppRes {
        if !synced {
            if let Some(s) = self.session_for_mut(rid) {
                let ld = &mut s.live_discovery;
                ld.needs_delta_sync = true;
                ld.pending_unknown_adverts.extend(unknown_at_start);
                ld.arm(clock.monotonic);
            }
            return Ok(());
        }
        let discovered_entries: Vec<(&MeshContact, i64)> = fetched
            .iter()
            .filter(|c| unknown_at_start.contains(&c.public_key))
            .map(|c| (c, unix_secs_to_ms(clock.unix.0)))
            .collect();
        if !discovered_entries.is_empty() {
            let _ = self
                .store
                .batch_upsert_discovered_nodes(rid.0, &discovered_entries)?;
        }
        let suppress = self
            .session_for(rid)
            .is_some_and(|s| s.sync.suppress_notifications);
        let mut emitted = false;
        for pk in unknown_at_start {
            if let Some(c) = self
                .store
                .fetch_contact_without_avatar_by_public_key(rid.0, &pk)?
            {
                push_discovered(fx, rid, c.id, pk, c.name, c.node_type.as_byte(), suppress);
                emitted = true;
            }
        }
        if !emitted {
            fx.push(EngineEffect::Dirty(crate::types::DirtyScopes::CONTACTS));
        }
        Ok(())
    }
}
