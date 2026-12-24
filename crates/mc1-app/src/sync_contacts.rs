use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, Lq};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::{CommandOutput, ContactFetchResult};
use crate::sync::{ActiveSyncWork, SyncRunStage};
use crate::types::{
    AdoptedContactMessages, AdvertContactSyncOutcome, ContactWatermarkKind, EngineClock,
    EngineEffect, INCREMENTAL_SINCE_OVERLAP_SECS, NO_CONTACT_WATERMARK, SyncPhaseStatus,
};
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::mc1_log;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{Command, ContactFlags, ErrorCode};
use std::collections::{BTreeSet, VecDeque};
use tracing::Level;

#[derive(Debug, Clone)]
pub(crate) struct AdvertSyncRun {
    pub(crate) since_secs: Option<u32>,
    pub(crate) auto_unknown: Option<BTreeSet<[u8; 32]>>,
}

pub const fn classify_contact_watermark(stored: Option<u32>) -> ContactWatermarkKind {
    match stored {
        None | Some(NO_CONTACT_WATERMARK) => ContactWatermarkKind::None,
        Some(raw) => ContactWatermarkKind::Incremental(raw),
    }
}

pub(crate) fn plan_advert_contact_sync_since(
    watermark: ContactWatermarkKind,
    full_refetch: bool,
) -> Option<u32> {
    if full_refetch {
        return None;
    }
    match watermark {
        ContactWatermarkKind::None => None,
        ContactWatermarkKind::Incremental(s) => Some(incremental_since(s)),
    }
}

pub const fn incremental_since(stored: u32) -> u32 {
    stored.saturating_sub(INCREMENTAL_SINCE_OVERLAP_SECS)
}

fn emit_advert_sync_done(
    fx: &mut Fx,
    radio_id: RadioId,
    outcome: AdvertContactSyncOutcome,
) -> AppRes {
    fx.push(EngineEffect::Push(
        crate::types::PushEvent::AdvertContactSyncCompleted { radio_id, outcome },
    ));
    Ok(())
}

impl AppEngine {
    pub(crate) fn start_contact_sync_stage(&mut self, cx: &mut Cx) -> AppRes {
        let Some((radio_id, force_full_sync)) = self
            .active
            .as_ref()
            .and_then(|a| Some((a.radio_id?, a.sync.active_run()?.force_full_sync)))
        else {
            return Ok(());
        };
        let since_secs = if force_full_sync {
            None
        } else {
            let stored = self
                .store
                .fetch_device_by_radio_id(radio_id.0)?
                .map(|d| d.last_contact_sync);
            plan_advert_contact_sync_since(classify_contact_watermark(stored), false)
        };
        self.begin_connect_contact_fetch(since_secs, cx)
    }

    pub(crate) fn enqueue_contact_fetch(
        &mut self,
        for_advert: bool,
        since_secs: Option<u32>,
        clock: EngineClock,
        sq: &mut Lq,
    ) -> AppRes {
        let needs_iter_reset = self
            .active
            .as_mut()
            .is_some_and(|a| std::mem::replace(&mut a.sync.contacts_iter_may_be_dirty, false));
        let (tag, cmd) = if needs_iter_reset {
            (
                CommandTag::SyncResetContactsIter {
                    for_advert,
                    since_secs,
                },
                Command::Start { client_id: None },
            )
        } else {
            (
                CommandTag::GetContacts { for_advert },
                Command::GetContacts { since_secs },
            )
        };
        self.enqueue_command_into(tag, cmd, clock, sq)?;
        Ok(())
    }

    pub(crate) fn strip_blocked_remote_cli_flag(
        &mut self,
        contact: &mut meshcore::MeshContact,
        cx: &mut Cx,
    ) {
        if contact.flags.contains(ContactFlags::REMOTE_CLI_ALLOWED) {
            contact.flags = ContactFlags(contact.flags.0 & !ContactFlags::REMOTE_CLI_ALLOWED.0);
            if let Err(err) = self.enqueue_command_into(
                CommandTag::FireAndForget(Some("blocked contact radio update")),
                Command::UpdateContact(contact.clone()),
                cx.clock,
                cx.sq,
            ) {
                mc1_log!(Level::WARN, "failed to enqueue blocked contact CLI clear", pub error = %err);
            }
        }
    }

    fn begin_connect_contact_fetch(&mut self, since_secs: Option<u32>, cx: &mut Cx) -> AppRes {
        if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
            run.stage = SyncRunStage::SyncingContacts(since_secs);
        }
        if let Err(err) = self.enqueue_contact_fetch(false, since_secs, cx.clock, cx.sq) {
            mc1_log!(Level::WARN, "failed to enqueue contact sync", pub error = %err);
            if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
                run.contacts_status = SyncPhaseStatus::Failed;
            }
            return self.complete_active_sync(cx);
        }
        Ok(())
    }

    pub(crate) fn on_sync_reset_contacts_iter_finished(
        &mut self,
        for_advert: bool,
        since_secs: Option<u32>,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        if let Err(err) = out {
            mc1_log!(Level::WARN, "CMD_APP_START contacts iterator reset failed", pub error = %err);
            if let Some(a) = self.active.as_mut() {
                a.sync.contacts_iter_may_be_dirty = true;
            }
            return if for_advert {
                self.on_advert_get_contacts_finished(Err(err), cx)
            } else {
                self.on_sync_get_contacts_finished(Err(err), cx)
            };
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::GetContacts { for_advert },
            Command::GetContacts { since_secs },
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue GetContacts after iterator reset", pub error = %err);
            return if for_advert {
                self.on_advert_get_contacts_finished(Err(SessionError::NotConnected), cx)
            } else {
                self.on_sync_get_contacts_finished(Err(SessionError::NotConnected), cx)
            };
        }
        Ok(())
    }

    fn note_contact_fetch_error(&mut self, err: &SessionError) {
        let dirty = matches!(err, SessionError::Timeout)
            || matches!(err, SessionError::DeviceError { code } if *code == ErrorCode::BadState.as_byte());
        if dirty && let Some(a) = self.active.as_mut() {
            a.sync.contacts_iter_may_be_dirty = true;
        }
    }

    fn real_contact_count(&self, radio_id: RadioId, self_pk: PublicKey) -> AppRes<usize> {
        let keys = self.store.fetch_contact_public_keys(radio_id.0)?;
        let vkey = zc_vcontact_public_key(&self_pk.0);
        Ok(keys
            .iter()
            .filter(|k| vkey.as_ref().is_none_or(|vk| k.as_slice() != vk.as_slice()))
            .count())
    }

    pub(crate) fn on_sync_get_contacts_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let Some((radio_id, self_pk, since_secs)) = self.active.as_ref().and_then(|a| {
            let SyncRunStage::SyncingContacts(since_secs) = a.sync.active_run()?.stage else {
                return None;
            };
            Some((a.radio_id?, a.public_key?, since_secs))
        }) else {
            return Ok(());
        };
        let fetch_result = match out {
            Ok(CommandOutput::Contacts(r)) => r,
            Err(err) => {
                self.note_contact_fetch_error(&err);
                mc1_log!(Level::WARN, "contact sync failed", pub error = %err);
                if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
                    run.contacts_status = SyncPhaseStatus::Failed;
                }
                return self.complete_active_sync(cx);
            }
            Ok(_) => {
                mc1_log!(Level::WARN, "contact sync failed");
                if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
                    run.contacts_status = SyncPhaseStatus::Failed;
                }
                return self.complete_active_sync(cx);
            }
        };
        let reported_total = fetch_result.reported_total;
        self.apply_fetched_contacts(radio_id, self_pk, since_secs, fetch_result, cx)?;
        if since_secs.is_some()
            && let Some(total) = reported_total
            && self.real_contact_count(radio_id, self_pk)?
                > usize::try_from(total).unwrap_or(usize::MAX)
        {
            return self.begin_connect_contact_fetch(None, cx);
        }
        if let Some(a) = self.active.as_mut() {
            if since_secs.is_none() {
                a.sync.full_contact_sync_completed = true;
            }
            if let Some(run) = a.sync.active_run_mut() {
                run.contacts_status = SyncPhaseStatus::Clean;
            }
        }
        self.start_channel_sync_stage(cx)
    }

    pub(crate) fn handle_trigger_advert_contact_sync(
        &mut self,
        full_refetch: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, is_ready, full_completed, busy)) = self.active.as_ref().and_then(|a| {
            Some((
                a.radio_id?,
                matches!(a.lifecycle, crate::engine::ConnectionLifecycle::Ready),
                a.sync.full_contact_sync_completed,
                !a.sync.is_idle(),
            ))
        }) else {
            return Err(AppEngineError::NotConnected);
        };
        if !is_ready {
            return emit_advert_sync_done(fx, radio_id, AdvertContactSyncOutcome::NotReady);
        }
        if busy {
            return emit_advert_sync_done(fx, radio_id, AdvertContactSyncOutcome::Busy);
        }
        let stored = self
            .store
            .fetch_device_by_radio_id(radio_id.0)?
            .map(|d| d.last_contact_sync);
        let watermark = classify_contact_watermark(stored);
        if matches!(watermark, ContactWatermarkKind::None) && !full_completed {
            return emit_advert_sync_done(fx, radio_id, AdvertContactSyncOutcome::NotReady);
        }
        let since_secs = plan_advert_contact_sync_since(watermark, full_refetch);
        if let Some(a) = self.active.as_mut() {
            a.sync.work = ActiveSyncWork::Advert(AdvertSyncRun {
                since_secs,
                auto_unknown: None,
            });
        }
        let mut sq = VecDeque::new();
        if let Err(err) = self.enqueue_contact_fetch(true, since_secs, clock, &mut sq) {
            if let Some(a) = self.active.as_mut() {
                a.sync.work = ActiveSyncWork::Idle;
            }
            mc1_log!(Level::WARN, "failed to enqueue advert contact sync", pub error = %err);
            emit_advert_sync_done(fx, radio_id, AdvertContactSyncOutcome::Failed)?;
            self.maybe_promote_waiting_ordinary_sync(&mut Cx {
                clock,
                sq: &mut sq,
                fx,
            })?;
            return self.drain_link_queue(sq, clock, fx);
        }
        self.drain_link_queue(sq, clock, fx)
    }

    pub(crate) fn on_advert_get_contacts_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let Some((radio_id, self_pk, run)) = self.active.as_mut().and_then(|a| {
            let run = match std::mem::take(&mut a.sync.work) {
                ActiveSyncWork::Advert(run) => run,
                other => {
                    a.sync.work = other;
                    return None;
                }
            };
            Some((a.radio_id?, a.public_key?, run))
        }) else {
            return Ok(());
        };
        let mut fetched_for_advert = Vec::new();
        let result_outcome = match out {
            Ok(CommandOutput::Contacts(fetch_result)) => {
                if run.auto_unknown.is_some() {
                    fetched_for_advert = fetch_result.contacts.clone();
                }
                self.apply_fetched_contacts(radio_id, self_pk, run.since_secs, fetch_result, cx)?;
                AdvertContactSyncOutcome::Synced
            }
            Err(err) => {
                self.note_contact_fetch_error(&err);
                AdvertContactSyncOutcome::Failed
            }
            Ok(_) => AdvertContactSyncOutcome::Failed,
        };
        if let Some(unknown) = run.auto_unknown {
            self.finish_auto_advert_delta_round(
                radio_id,
                unknown,
                &fetched_for_advert,
                cx.clock,
                matches!(result_outcome, AdvertContactSyncOutcome::Synced),
                cx.fx,
            )?;
        } else {
            emit_advert_sync_done(cx.fx, radio_id, result_outcome)?;
        }
        self.maybe_promote_waiting_ordinary_sync(cx)
    }

    fn apply_fetched_contacts(
        &mut self,
        radio_id: RadioId,
        self_pk: PublicKey,
        since_secs: Option<u32>,
        mut fetch_result: ContactFetchResult,
        cx: &mut Cx,
    ) -> AppRes {
        let blocked_pks: BTreeSet<Vec<u8>> = self
            .store
            .fetch_blocked_contacts_with_avatar_meta(radio_id.0)?
            .into_iter()
            .map(|c| c.contact.public_key)
            .collect();
        if !blocked_pks.is_empty() {
            for contact in &mut fetch_result.contacts {
                if blocked_pks.contains(contact.public_key.as_slice()) {
                    self.strip_blocked_remote_cli_flag(contact, cx);
                }
            }
        }
        let _ = self.store.batch_save_contacts_from_frames(
            radio_id.0,
            &fetch_result.contacts,
            f64::from(cx.clock.unix.0),
        )?;
        if !fetch_result.contacts.is_empty() {
            let pairs: Vec<_> = self
                .store
                .fetch_contacts_without_avatars(radio_id.0)?
                .into_iter()
                .map(|c| (c.id, c.public_key))
                .collect();
            let adopted = self
                .store
                .adopt_orphaned_direct_messages(radio_id.0, &pairs)?;
            let suppress = self
                .active
                .as_ref()
                .is_some_and(|a| a.sync.suppress_notifications);
            if !adopted.is_empty() && !suppress {
                let mut entries = Vec::with_capacity(adopted.len());
                for contact_id in adopted.into_keys() {
                    let newest_unread_message_id = self
                        .store
                        .newest_unread_incoming_message(contact_id)?
                        .map(|m| m.id);
                    entries.push(AdoptedContactMessages {
                        contact_id,
                        newest_unread_message_id,
                    });
                }
                cx.fx.push(EngineEffect::Push(
                    crate::types::PushEvent::OrphanDirectMessagesAdopted {
                        radio_id,
                        adopted: entries,
                    },
                ));
            }
        }
        let max_mod = fetch_result
            .contacts
            .iter()
            .map(|c| c.last_modified_secs)
            .max()
            .or(fetch_result.most_recent_lastmod)
            .unwrap_or(0);
        if max_mod > 0 {
            self.store
                .update_device_last_contact_sync(radio_id.0, max_mod)?;
        }
        if since_secs.is_none()
            && fetch_result.is_complete_snapshot
            && let Some(total) = fetch_result
                .reported_total
                .and_then(|t| usize::try_from(t).ok())
        {
            let device_pks: BTreeSet<Vec<u8>> = fetch_result
                .contacts
                .iter()
                .map(|c| c.public_key.to_vec())
                .collect();
            let vkey = zc_vcontact_public_key(&self_pk.0);
            let local_contacts = self.store.fetch_contacts_without_avatars(radio_id.0)?;
            let unreported_zero_lastmod: BTreeSet<Vec<u8>> = local_contacts
                .iter()
                .filter(|c| {
                    c.last_modified == 0
                        && !device_pks.contains(&c.public_key)
                        && vkey
                            .as_ref()
                            .is_none_or(|vk| c.public_key.as_slice() != vk.as_slice())
                })
                .map(|c| c.public_key.clone())
                .collect();
            let exact_match = total == fetch_result.contacts.len();
            let zero_lastmod_match = total > fetch_result.contacts.len()
                && total
                    == fetch_result
                        .contacts
                        .len()
                        .saturating_add(unreported_zero_lastmod.len());
            if exact_match || zero_lastmod_match {
                let orphans: BTreeSet<Vec<u8>> = local_contacts
                    .into_iter()
                    .map(|c| c.public_key)
                    .filter(|pk| {
                        !device_pks.contains(pk)
                            && vkey
                                .as_ref()
                                .is_none_or(|vk| pk.as_slice() != vk.as_slice())
                            && (!zero_lastmod_match || !unreported_zero_lastmod.contains(pk))
                    })
                    .collect();
                if !orphans.is_empty() {
                    let deleted_ids = self.store.delete_contacts(radio_id.0, &orphans)?;
                    self.cancel_watchlist_for_contacts_into(radio_id, &deleted_ids, cx)?;
                    for sess in self.store.fetch_remote_node_sessions(radio_id.0)? {
                        if orphans.contains(&sess.public_key) {
                            self.remove_remote_node_session_internal(sess.id, cx)?;
                        }
                    }
                    if !deleted_ids.is_empty() {
                        cx.fx.push(EngineEffect::Push(
                            crate::types::PushEvent::ContactsDeleted {
                                radio_id,
                                contact_ids: deleted_ids,
                                clear_storage_full: false,
                            },
                        ));
                    }
                }
            }
        }
        self.refresh_rx_log_contacts_and_reprocess(radio_id, cx.fx)
    }
}
