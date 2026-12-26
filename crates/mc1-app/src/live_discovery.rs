use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppRes, CmdOut, Cx, Fx};
use crate::link_dispatch::CommandTag;
use crate::radio_link::CommandOutput;
use crate::sync::ActiveSyncWork;
use crate::sync_contacts::{
    AdvertSyncRun, classify_contact_watermark, plan_advert_contact_sync_since,
};
use crate::types::{ADVERT_SYNC_DEBOUNCE_MS, ContactWatermarkKind, EngineClock, EngineEffect};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::mc1_log;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{Command, MeshContact};
use std::collections::BTreeSet;
use tracing::Level;

const CONTACT_MUTATION_QUIET_WINDOW_MS: u64 = 5_500;

#[derive(Default)]
pub(crate) struct LiveDiscoveryState {
    pending_unknown_adverts: BTreeSet<[u8; 32]>,
    pending_path_updates: BTreeSet<[u8; 32]>,
    needs_delta_sync: bool,
    debounce_deadline: Option<MonotonicMillis>,
    contact_quiet_until: Option<MonotonicMillis>,
    has_pending_fg_update: bool,
}

impl LiveDiscoveryState {
    fn arm(&mut self, now: MonotonicMillis) {
        let debounce = MonotonicMillis(now.0.saturating_add(ADVERT_SYNC_DEBOUNCE_MS));
        let target = match self.contact_quiet_until {
            Some(quiet) if quiet > debounce => quiet,
            _ => debounce,
        };
        self.debounce_deadline.get_or_insert(target);
    }

    pub(crate) fn arm_contact_quiet_window(&mut self, now: MonotonicMillis) {
        let until = MonotonicMillis(now.0.saturating_add(CONTACT_MUTATION_QUIET_WINDOW_MS));
        self.contact_quiet_until = Some(match self.contact_quiet_until {
            Some(prev) if prev > until => prev,
            _ => until,
        });
        if let Some(dl) = self.debounce_deadline
            && dl < until
        {
            self.debounce_deadline = Some(until);
        }
    }

    pub(crate) fn contact_quiet_until(&self) -> Option<MonotonicMillis> {
        self.contact_quiet_until
    }

    pub(crate) fn next_deadline(&self, fg: bool, can_delta: bool) -> Option<MonotonicMillis> {
        (fg && can_delta && self.needs_delta_sync)
            .then_some(self.debounce_deadline)
            .flatten()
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
        let a = self.active.as_ref()?;
        if a.erase_in_progress || a.is_retiring() {
            return None;
        }
        Some((a.radio_id?, a.public_key?))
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
        if let Some(ld) = self.active.as_mut().map(|a| &mut a.live_discovery) {
            ld.needs_delta_sync = true;
            if !known {
                ld.pending_unknown_adverts.insert(pk);
            }
            if self.is_in_foreground {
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
            .batch_upsert_discovered_nodes(rid.0, &[(&contact, f64::from(clock.unix.0))])?;
        if results.is_empty() {
            return Ok(());
        }
        let suppress = self
            .active
            .as_ref()
            .is_some_and(|a| a.sync.suppress_notifications);
        for (n, is_new) in results {
            let Ok(pk) = <[u8; 32]>::try_from(n.public_key.as_slice()) else {
                continue;
            };
            if is_new {
                push_discovered(fx, rid, n.id, pk, n.name, n.type_raw_value, suppress);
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
            && let Some(a) = self.active.as_mut()
        {
            a.live_discovery.has_pending_fg_update = true;
        }
        Ok(())
    }

    pub(crate) fn handle_inbound_path_update(&mut self, pk: [u8; 32], cx: &mut Cx) -> AppRes {
        if self.discovery_scope().is_none() {
            return Ok(());
        }
        let inserted = self
            .active
            .as_mut()
            .is_some_and(|a| a.live_discovery.pending_path_updates.insert(pk));
        if !inserted {
            return Ok(());
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::LiveDiscoveryPathUpdate { public_key: pk },
            Command::GetContactByKey { public_key: pk },
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue GetContactByKey for PathUpdate", pub error = %err);
            if let Some(ld) = self.active.as_mut().map(|a| &mut a.live_discovery) {
                ld.pending_path_updates.remove(&pk);
                ld.needs_delta_sync = true;
                if self.is_in_foreground {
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
        if let Some(ld) = self.active.as_mut().map(|a| &mut a.live_discovery) {
            ld.pending_path_updates.remove(&pk);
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
                self.refresh_rx_log_contacts_and_reprocess(rid, cx.fx)?;
                cx.fx.push(EngineEffect::Push(
                    crate::types::PushEvent::ContactsChanged { radio_id: rid },
                ));
            }
            Ok(CommandOutput::Contact(None)) => {}
            Ok(_) | Err(_) => {
                if let Some(ld) = self.active.as_mut().map(|a| &mut a.live_discovery) {
                    ld.needs_delta_sync = true;
                    if self.is_in_foreground {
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
        if let Some(ld) = self.active.as_mut().map(|a| &mut a.live_discovery) {
            ld.pending_unknown_adverts.remove(&pk);
        }
        let keys = BTreeSet::from([pk.to_vec()]);
        let prev_fails = self.store.fetch_watchlist_failures(rid.0)?.len();
        let deleted_ids = self.store.delete_contacts(rid.0, &keys)?;
        if deleted_ids.is_empty() {
            return Ok(());
        }
        let sessions: Vec<_> = self
            .store
            .fetch_remote_node_sessions(rid.0)?
            .into_iter()
            .filter(|s| keys.contains(&s.public_key))
            .collect();
        self.cancel_watchlist_for_contacts_into(rid, &deleted_ids, cx)?;
        for s in sessions {
            self.remove_remote_node_session_internal(s.id, cx)?;
        }
        let rx_keys = self.store.fetch_contact_public_keys_by_prefix(rid.0)?;
        if let Some(a) = self.active.as_mut() {
            a.rx_log
                .set_contact_keys_from_raw(rx_keys, a.radio_private_key.as_ref());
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
        if self.discovery_scope().is_none() {
            return Ok(());
        }
        let due = self
            .active
            .as_ref()
            .and_then(|a| a.live_discovery.debounce_deadline)
            .is_some_and(|d| clock.monotonic >= d);
        if !due {
            return Ok(());
        }
        if let Some(a) = self.active.as_mut() {
            a.live_discovery.debounce_deadline = None;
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
            .active
            .as_mut()
            .is_some_and(|a| std::mem::take(&mut a.live_discovery.has_pending_fg_update));
        if upd {
            cx.fx.push(EngineEffect::Push(
                crate::types::PushEvent::ContactsChanged { radio_id: rid },
            ));
        }
        self.maybe_rearm_or_fire_live_delta_sync(cx)
    }

    pub(crate) fn maybe_rearm_or_fire_live_delta_sync(&mut self, cx: &mut Cx) -> AppRes {
        if !self.is_in_foreground {
            return Ok(());
        }
        let Some((rid, _)) = self.discovery_scope() else {
            return Ok(());
        };
        let Some((full_done, unknown)) = self.active.as_mut().and_then(|a| {
            let ld = &mut a.live_discovery;
            if !ld.needs_delta_sync
                || ld
                    .debounce_deadline
                    .is_some_and(|dl| cx.clock.monotonic < dl)
            {
                return None;
            }
            ld.debounce_deadline = None;
            if !matches!(a.lifecycle, ConnectionLifecycle::Ready) || !a.sync.is_idle() {
                ld.arm(cx.clock.monotonic);
                return None;
            }
            let has_active_contact_mutation = a.settings.local_ops.values().any(|(_, op)| {
                matches!(
                    op,
                    crate::settings::LocalRadioOp::ContactMutation(_)
                        | crate::settings::LocalRadioOp::AddContact { .. }
                )
            });
            if has_active_contact_mutation {
                ld.arm_contact_quiet_window(cx.clock.monotonic);
                ld.debounce_deadline = ld.contact_quiet_until;
                return None;
            }
            if let Some(until) = ld.contact_quiet_until {
                if cx.clock.monotonic < until {
                    ld.debounce_deadline = Some(until);
                    return None;
                }
                ld.contact_quiet_until = None;
            }
            ld.needs_delta_sync = false;
            Some((
                a.sync.full_contact_sync_completed,
                std::mem::take(&mut ld.pending_unknown_adverts),
            ))
        }) else {
            return Ok(());
        };
        let stored = self
            .store
            .fetch_device_by_radio_id(rid.0)?
            .map(|d| d.last_contact_sync);
        let wm = classify_contact_watermark(stored);
        if matches!(wm, ContactWatermarkKind::None) && !full_done {
            if let Some(ld) = self.active.as_mut().map(|a| &mut a.live_discovery) {
                ld.needs_delta_sync = true;
                ld.pending_unknown_adverts.extend(unknown);
                ld.arm(cx.clock.monotonic);
            }
            return Ok(());
        }
        let since_secs = plan_advert_contact_sync_since(wm, false);
        if let Some(a) = self.active.as_mut() {
            a.sync.work = ActiveSyncWork::Advert(AdvertSyncRun {
                since_secs,
                auto_unknown: Some(unknown),
            });
        }
        if let Err(err) = self.enqueue_contact_fetch(true, since_secs, cx.clock, cx.sq) {
            mc1_log!(Level::WARN, "failed to enqueue auto advert contact delta sync", pub error = %err);
            if let Some(a) = self.active.as_mut()
                && let ActiveSyncWork::Advert(run) = std::mem::take(&mut a.sync.work)
            {
                a.live_discovery.needs_delta_sync = true;
                if let Some(restored) = run.auto_unknown {
                    a.live_discovery.pending_unknown_adverts.extend(restored);
                }
                a.live_discovery.arm(cx.clock.monotonic);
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
            if let Some(ld) = self.active.as_mut().map(|a| &mut a.live_discovery) {
                ld.needs_delta_sync = true;
                ld.pending_unknown_adverts.extend(unknown_at_start);
                ld.arm(clock.monotonic);
            }
            return Ok(());
        }
        let discovered_entries: Vec<(&MeshContact, f64)> = fetched
            .iter()
            .filter(|c| unknown_at_start.contains(&c.public_key))
            .map(|c| (c, f64::from(clock.unix.0)))
            .collect();
        if !discovered_entries.is_empty() {
            let _ = self
                .store
                .batch_upsert_discovered_nodes(rid.0, &discovered_entries)?;
        }
        let suppress = self
            .active
            .as_ref()
            .is_some_and(|a| a.sync.suppress_notifications);
        let mut emitted = false;
        for pk in unknown_at_start {
            if let Some(c) = self
                .store
                .fetch_contact_without_avatar_by_public_key(rid.0, &pk)?
            {
                push_discovered(fx, rid, c.id, pk, c.name, c.type_raw_value, suppress);
                emitted = true;
            }
        }
        if !emitted {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ContactsChanged { radio_id: rid },
            ));
        }
        Ok(())
    }
}
