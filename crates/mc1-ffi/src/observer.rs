use crate::error::{FfiError, lock_unpoisoned};
use crate::events::FfiDeadlineUpdate;
use mc1_app::{DirtyScopes, OpCompletion, PushEvent, TransportDirective, mc1_log};
use std::collections::VecDeque;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use tracing::Level;

pub const OBSERVER_LANE_CAPACITY: usize = 256;

#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct FfiEventBatch {
    pub transport_control: Vec<TransportDirective>,
    pub deadline_update: FfiDeadlineUpdate,
    pub events: Vec<PushEvent>,
    pub dirty_scopes_bits: u8,
}

impl FfiEventBatch {
    pub fn is_empty(&self) -> bool {
        self.transport_control.is_empty()
            && self.deadline_update == FfiDeadlineUpdate::Unchanged
            && self.events.is_empty()
            && self.dirty_scopes_bits == 0
    }
}

#[uniffi::export(with_foreign)]
pub trait Mc1EventObserver: Send + Sync {
    fn on_events(&self, batch: FfiEventBatch);
}

pub(crate) type ProgressCallback = Box<dyn FnOnce() + Send>;

pub(crate) struct QueuedCompletion {
    pub(crate) complete: Box<dyn FnOnce(Result<OpCompletion, FfiError>) + Send>,
    pub(crate) result: Result<OpCompletion, FfiError>,
    pub(crate) secret_sensitive: bool,
    pub(crate) lock_epoch: u64,
}

impl QueuedCompletion {
    pub(crate) fn redact_for_lock(&mut self) {
        if self.secret_sensitive
            && let Ok(ref mut op) = self.result
        {
            crate::runtime::zeroize_secret_completion(op);
            self.result = Err(FfiError::DeviceLocked);
        }
    }

    pub(crate) fn deliver(mut self, current_lock_epoch: u64) {
        if self.secret_sensitive && current_lock_epoch != self.lock_epoch {
            self.redact_for_lock();
        }
        (self.complete)(self.result);
    }

    pub(crate) fn close(mut self) {
        if self.secret_sensitive
            && let Ok(ref mut op) = self.result
        {
            crate::runtime::zeroize_secret_completion(op);
        }
        (self.complete)(Err(FfiError::Closed));
    }
}

#[derive(Default)]
struct DispatcherQueue {
    transport: VecDeque<TransportDirective>,
    deadline_slot: Option<Option<u64>>,
    callbacks: VecDeque<ProgressCallback>,
    completions: VecDeque<QueuedCompletion>,
    events: VecDeque<PushEvent>,
    rx_log: VecDeque<PushEvent>,
    dirty_scopes: DirtyScopes,
    closed: bool,
}

impl DispatcherQueue {
    fn is_empty(&self) -> bool {
        self.transport.is_empty()
            && self.deadline_slot.is_none()
            && self.callbacks.is_empty()
            && self.completions.is_empty()
            && self.events.is_empty()
            && self.rx_log.is_empty()
            && self.dirty_scopes.is_empty()
    }

    fn enqueue_transport(&mut self, dir: TransportDirective) {
        let dedup = matches!(
            dir,
            TransportDirective::CancelWrite { .. } | TransportDirective::TransportClose { .. }
        );
        if !(dedup && self.transport.contains(&dir)) {
            self.transport.push_back(dir);
        }
    }

    fn enqueue_push(&mut self, ev: PushEvent) {
        match ev {
            PushEvent::DirtyScopes(s) => self.dirty_scopes |= s,
            PushEvent::ContactsChanged { .. } | PushEvent::AdvertContactSyncCompleted { .. } => {
                self.dirty_scopes |= ev.dirty_scopes();
            }
            PushEvent::RxLogEntryRecorded { .. } => {
                if self.rx_log.len() >= OBSERVER_LANE_CAPACITY
                    && let Some(dropped) = self.rx_log.pop_front()
                {
                    self.dirty_scopes |= dropped.dirty_scopes();
                }
                self.rx_log.push_back(ev);
            }
            other => self.events.push_back(other),
        }
    }

    fn drain_batch(&mut self) -> (FfiEventBatch, Vec<ProgressCallback>, Vec<QueuedCompletion>) {
        let transport_control: Vec<TransportDirective> = self.transport.drain(..).collect();
        let deadline_update = match self.deadline_slot.take() {
            None => FfiDeadlineUpdate::Unchanged,
            Some(None) => FfiDeadlineUpdate::Cleared,
            Some(Some(monotonic_ms)) => FfiDeadlineUpdate::At { monotonic_ms },
        };
        let mut dirty = std::mem::take(&mut self.dirty_scopes);
        let mut events = Vec::with_capacity(self.events.len() + self.rx_log.len());
        for ev in self.events.drain(..) {
            dirty |= ev.dirty_scopes();
            events.push(ev);
        }
        events.extend(self.rx_log.drain(..));
        (
            FfiEventBatch {
                transport_control,
                deadline_update,
                events,
                dirty_scopes_bits: dirty.bits(),
            },
            self.callbacks.drain(..).collect(),
            self.completions.drain(..).collect(),
        )
    }
}

pub(crate) struct EventDispatcher {
    queue: Arc<(Mutex<DispatcherQueue>, Condvar)>,
    lock_epoch: Arc<AtomicU64>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl EventDispatcher {
    pub(crate) fn start(observer: Arc<dyn Mc1EventObserver>, lock_epoch: Arc<AtomicU64>) -> Self {
        let queue = Arc::new((Mutex::new(DispatcherQueue::default()), Condvar::new()));
        let wq = Arc::clone(&queue);
        let wl = Arc::clone(&lock_epoch);
        let thread = thread::spawn(move || {
            let (lock, cv) = &*wq;
            loop {
                let (batch, cbs, completions) = {
                    let mut g = lock_unpoisoned(lock);
                    while !g.closed && g.is_empty() {
                        g = cv.wait(g).unwrap_or_else(|p| p.into_inner());
                    }
                    if g.closed {
                        break;
                    }
                    g.drain_batch()
                };
                if !batch.is_empty()
                    && catch_unwind(AssertUnwindSafe(|| observer.on_events(batch))).is_err()
                {
                    mc1_log!(Level::ERROR, "mc1_event_observer panicked during on_events");
                }
                for cb in cbs {
                    if catch_unwind(AssertUnwindSafe(cb)).is_err() {
                        mc1_log!(Level::ERROR, "mc1_progress_observer panicked");
                    }
                }
                // Resolve OpFutures strictly after on_events and progress callbacks for causal ordering.
                for comp in completions {
                    let epoch = wl.load(Ordering::Acquire);
                    if catch_unwind(AssertUnwindSafe(|| comp.deliver(epoch))).is_err() {
                        mc1_log!(Level::ERROR, "mc1_op_completion panicked");
                    }
                }
            }
        });
        Self {
            queue,
            lock_epoch,
            thread: Mutex::new(Some(thread)),
        }
    }

    pub(crate) fn scrub_secret_completions_on_lock(&self) {
        let mut g = lock_unpoisoned(&self.queue.0);
        let current_epoch = self.lock_epoch.load(Ordering::Acquire);
        for comp in &mut g.completions {
            if comp.secret_sensitive && comp.lock_epoch != current_epoch {
                comp.redact_for_lock();
            }
        }
    }

    pub(crate) fn push_effects(
        &self,
        transport: Vec<TransportDirective>,
        push: Vec<PushEvent>,
        callbacks: Vec<ProgressCallback>,
        completions: Vec<QueuedCompletion>,
        silent_dirty: DirtyScopes,
        deadline: Option<Option<u64>>,
    ) {
        if transport.is_empty()
            && push.is_empty()
            && callbacks.is_empty()
            && completions.is_empty()
            && silent_dirty.is_empty()
            && deadline.is_none()
        {
            return;
        }
        let closed_completions = {
            let mut g = lock_unpoisoned(&self.queue.0);
            if g.closed {
                completions
            } else {
                for dir in transport {
                    g.enqueue_transport(dir);
                }
                for ev in push {
                    g.enqueue_push(ev);
                }
                g.dirty_scopes |= silent_dirty;
                g.callbacks.extend(callbacks);
                let current_epoch = self.lock_epoch.load(Ordering::Acquire);
                for mut comp in completions {
                    if comp.secret_sensitive && comp.lock_epoch != current_epoch {
                        comp.redact_for_lock();
                    }
                    g.completions.push_back(comp);
                }
                if let Some(dl) = deadline {
                    g.deadline_slot = Some(dl);
                }
                if !g.is_empty() {
                    self.queue.1.notify_one();
                }
                Vec::new()
            }
        };
        for comp in closed_completions {
            comp.close();
        }
    }

    pub(crate) fn push_completions(&self, completions: Vec<QueuedCompletion>) {
        self.push_effects(
            Vec::new(),
            Vec::new(),
            Vec::new(),
            completions,
            DirtyScopes::NONE,
            None,
        );
    }

    pub(crate) fn push_dirty_scopes(&self, scopes: DirtyScopes) {
        if scopes.is_empty() {
            return;
        }
        let mut g = lock_unpoisoned(&self.queue.0);
        if !g.closed {
            g.dirty_scopes |= scopes;
            self.queue.1.notify_one();
        }
    }

    pub(crate) fn shutdown(&self) {
        let dropped = {
            let mut g = lock_unpoisoned(&self.queue.0);
            let completions: Vec<QueuedCompletion> = g.completions.drain(..).collect();
            *g = DispatcherQueue {
                closed: true,
                ..DispatcherQueue::default()
            };
            self.queue.1.notify_all();
            completions
        };
        for comp in dropped {
            comp.close();
        }
        let mut thread = lock_unpoisoned(&self.thread);
        if thread
            .as_ref()
            .is_some_and(|t| t.thread().id() != thread::current().id())
            && let Some(t) = thread.take()
        {
            let _ = t.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use mc1_codecs::RadioId;
    use mc1_store::store::RxLogEntryDto;

    fn sample_rx_entry(idx: u32) -> RxLogEntryDto {
        RxLogEntryDto {
            id: [idx as u8; 16],
            radio_id: [1; 16],
            received_at: f64::from(idx),
            snr: Some(1.0),
            rssi: Some(-80),
            route_type: 1,
            payload_type: 5,
            payload_version: 0,
            transport_code: None,
            path_length: 0,
            path_nodes: Vec::new(),
            packet_payload: vec![idx as u8],
            raw_payload: vec![idx as u8],
            packet_hash: format!("{idx:08x}"),
            channel_index: None,
            channel_name: None,
            decrypt_status: 0,
            from_contact_name: None,
            to_contact_name: None,
            sender_timestamp: None,
            region_scope: None,
            region_scope_matches: Vec::new(),
            payload_type_bits: 0,
            decoded_text: None,
            datagram_data_type: None,
            datagram_data: None,
            summary: Default::default(),
        }
    }

    fn push_rx(q: &mut DispatcherQueue, range: std::ops::Range<u32>) {
        for idx in range {
            q.enqueue_push(PushEvent::RxLogEntryRecorded {
                entry: Box::new(sample_rx_entry(idx)),
            });
        }
    }

    #[test]
    fn rx_log_burst_preserves_all_state_lane_events_and_keeps_newest_rx_ring() {
        let mut q = DispatcherQueue::default();
        let sess_removed = [0xAA; 16];
        let sess_updated = [0xBB; 16];
        let msg_resolved = [0xCC; 16];
        let msg_retrying = [0xDD; 16];
        let msg_resent = [0xEE; 16];
        let contact_routed = [0xFF; 16];

        push_rx(&mut q, 0..250);
        q.enqueue_push(PushEvent::RemoteSessionRemoved {
            session_id: sess_removed,
        });
        q.enqueue_push(PushEvent::ContactsDeleted {
            radio_id: RadioId([1; 16]),
            contact_ids: vec![[0x77; 16]],
            clear_storage_full: false,
        });
        q.enqueue_push(PushEvent::RemoteSessionUpdated {
            session_id: sess_updated,
            is_connected: true,
            permission_level: 3,
        });
        q.enqueue_push(PushEvent::MessageStatusResolved {
            message_id: msg_resolved,
            status: 2,
            round_trip_time: Some(420),
            timestamp_updated: false,
        });
        q.enqueue_push(PushEvent::MessageRetrying {
            message_id: msg_retrying,
            attempt: 2,
            max_attempts: 4,
        });
        q.enqueue_push(PushEvent::MessageResent {
            message_id: msg_resent,
        });
        q.enqueue_push(PushEvent::RoutingChanged {
            contact_id: contact_routed,
        });
        push_rx(&mut q, 250..500);

        let (batch, _, _) = q.drain_batch();
        let removed_pos = batch
            .events
            .iter()
            .position(|e| matches!(e, PushEvent::RemoteSessionRemoved { session_id } if *session_id == sess_removed));
        let deleted_pos = batch
            .events
            .iter()
            .position(|e| matches!(e, PushEvent::ContactsDeleted { .. }));
        assert!(
            matches!((removed_pos, deleted_pos), (Some(r), Some(d)) if r < d),
            "lossless control/state events must preserve FIFO causal order"
        );
        assert!(batch.events.iter().any(|e| matches!(
            e,
            PushEvent::RemoteSessionUpdated {
                session_id,
                is_connected: true,
                permission_level: 3,
            } if *session_id == sess_updated
        )));
        assert!(batch.events.iter().any(|e| matches!(
            e,
            PushEvent::MessageStatusResolved {
                message_id,
                status: 2,
                round_trip_time: Some(420),
                timestamp_updated: false,
            } if *message_id == msg_resolved
        )));
        assert!(batch.events.iter().any(|e| matches!(
            e,
            PushEvent::MessageRetrying {
                message_id,
                attempt: 2,
                max_attempts: 4,
            } if *message_id == msg_retrying
        )));
        assert!(batch.events.iter().any(|e| matches!(
            e,
            PushEvent::MessageResent { message_id } if *message_id == msg_resent
        )));
        assert!(batch.events.iter().any(|e| matches!(
            e,
            PushEvent::RoutingChanged { contact_id } if *contact_id == contact_routed
        )));

        let rx_hashes: Vec<&str> = batch
            .events
            .iter()
            .filter_map(|e| match e {
                PushEvent::RxLogEntryRecorded { entry } => Some(entry.packet_hash.as_str()),
                _ => None,
            })
            .collect();
        assert_eq!(rx_hashes.len(), OBSERVER_LANE_CAPACITY);
        assert_eq!(rx_hashes.first().copied(), Some("000000f4"));
        assert_eq!(rx_hashes.last().copied(), Some("000001f3"));
        assert_ne!(batch.dirty_scopes_bits & DirtyScopes::RX_LOG.bits(), 0);
    }

    #[test]
    fn rx_log_dirty_scope_only_sets_on_overflow_or_explicit_invalidation() {
        let cap = OBSERVER_LANE_CAPACITY as u32;
        for (explicit, n, want_len, want_dirty) in [
            (false, 1, 1, false),
            (false, cap, OBSERVER_LANE_CAPACITY, false),
            (false, cap + 1, OBSERVER_LANE_CAPACITY, true),
            (true, 1, 1, true),
        ] {
            let mut q = DispatcherQueue::default();
            if explicit {
                q.enqueue_push(PushEvent::DirtyScopes(DirtyScopes::RX_LOG));
            }
            push_rx(&mut q, 0..n);
            let (batch, _, _) = q.drain_batch();
            assert_eq!(batch.events.len(), want_len);
            assert_eq!(
                batch.dirty_scopes_bits & DirtyScopes::RX_LOG.bits() != 0,
                want_dirty
            );
        }
    }

    #[test]
    fn dispatcher_shutdown_from_observer_thread_does_not_self_join() {
        let slot: Arc<Mutex<Option<Arc<EventDispatcher>>>> = Arc::new(Mutex::new(None));
        let done = Arc::new((Mutex::new(false), Condvar::new()));
        struct SelfShutdownObserver {
            slot: Arc<Mutex<Option<Arc<EventDispatcher>>>>,
            done: Arc<(Mutex<bool>, Condvar)>,
        }
        impl Mc1EventObserver for SelfShutdownObserver {
            fn on_events(&self, _batch: FfiEventBatch) {
                if let Some(d) = lock_unpoisoned(&self.slot).clone() {
                    d.shutdown();
                }
                *lock_unpoisoned(&self.done.0) = true;
                self.done.1.notify_all();
            }
        }
        let dispatcher = Arc::new(EventDispatcher::start(
            Arc::new(SelfShutdownObserver {
                slot: Arc::clone(&slot),
                done: Arc::clone(&done),
            }),
            Arc::new(AtomicU64::new(0)),
        ));
        *lock_unpoisoned(&slot) = Some(Arc::clone(&dispatcher));
        dispatcher.push_dirty_scopes(DirtyScopes::CONTACTS);
        let mut g = lock_unpoisoned(&done.0);
        while !*g {
            g = done.1.wait(g).unwrap_or_else(|p| p.into_inner());
        }
        dispatcher.shutdown();
    }

    #[test]
    fn drained_secret_completion_is_redacted_when_lock_epoch_advances_during_on_events() {
        use mc1_app::RemoteOpId;
        use std::sync::Barrier;

        let entered = Arc::new(Barrier::new(2));
        let release = Arc::new(Barrier::new(2));
        struct PausingObserver {
            entered: Arc<Barrier>,
            release: Arc<Barrier>,
        }
        impl Mc1EventObserver for PausingObserver {
            fn on_events(&self, _batch: FfiEventBatch) {
                self.entered.wait();
                self.release.wait();
            }
        }

        let lock_epoch = Arc::new(AtomicU64::new(0));
        let dispatcher = EventDispatcher::start(
            Arc::new(PausingObserver {
                entered: Arc::clone(&entered),
                release: Arc::clone(&release),
            }),
            Arc::clone(&lock_epoch),
        );

        let (secret_tx, secret_rx) = std::sync::mpsc::channel();
        let (public_tx, public_rx) = std::sync::mpsc::channel();
        dispatcher.push_effects(
            Vec::new(),
            Vec::new(),
            Vec::new(),
            vec![
                QueuedCompletion {
                    complete: Box::new(move |res| {
                        let _ = secret_tx.send(res);
                    }),
                    result: Ok(OpCompletion::RadioCliCompleted {
                        op_id: RemoteOpId(1),
                        result: Ok("top-secret-pwd".into()),
                    }),
                    secret_sensitive: true,
                    lock_epoch: 0,
                },
                QueuedCompletion {
                    complete: Box::new(move |res| {
                        let _ = public_tx.send(res);
                    }),
                    result: Ok(OpCompletion::RadioCliCompleted {
                        op_id: RemoteOpId(2),
                        result: Ok("NodeName".into()),
                    }),
                    secret_sensitive: false,
                    lock_epoch: 0,
                },
            ],
            DirtyScopes::CONTACTS,
            None,
        );

        entered.wait();
        lock_epoch.fetch_add(1, Ordering::AcqRel);
        dispatcher.scrub_secret_completions_on_lock();
        release.wait();

        assert!(matches!(
            secret_rx.recv().unwrap(),
            Err(FfiError::DeviceLocked)
        ));
        assert!(matches!(
            public_rx.recv().unwrap(),
            Ok(OpCompletion::RadioCliCompleted {
                result: Ok(ref s),
                ..
            }) if s == "NodeName"
        ));
        dispatcher.shutdown();
    }
}
