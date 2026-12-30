use crate::custom_types::UuidBytes;
use crate::error::{FfiError, lock_unpoisoned};
use crate::events::FfiDeadlineUpdate;
use mc1_app::{DirtyScopes, OpCompletion, PushEvent, TransportDirective, mc1_log};
use mc1_codecs::RadioId;
use mc1_store::store::RxLogEntryDto;
use std::collections::VecDeque;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use tracing::Level;

pub const OBSERVER_LANE_CAPACITY: usize = 256;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiRxPacketPulse {
    pub radio_id: RadioId,
    pub entry_id: UuidBytes,
    pub received_at_ms: i64,
}

impl FfiRxPacketPulse {
    fn from_entry(entry: &RxLogEntryDto) -> Self {
        let received_at_ms = if entry.received_at.is_finite() {
            (entry.received_at * 1_000.0).round() as i64
        } else {
            0
        };
        Self {
            radio_id: RadioId(entry.radio_id),
            entry_id: entry.id,
            received_at_ms,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct FfiEventBatch {
    pub transport_control: Vec<TransportDirective>,
    pub deadline_update: FfiDeadlineUpdate,
    pub events: Vec<PushEvent>,
    pub rx_pulses: Vec<FfiRxPacketPulse>,
    pub rx_log_entries: Vec<RxLogEntryDto>,
    pub dirty_scopes_bits: u8,
}

impl FfiEventBatch {
    pub fn is_empty(&self) -> bool {
        self.transport_control.is_empty()
            && self.deadline_update == FfiDeadlineUpdate::Unchanged
            && self.events.is_empty()
            && self.rx_pulses.is_empty()
            && self.rx_log_entries.is_empty()
            && self.dirty_scopes_bits == 0
    }
}

#[uniffi::export(with_foreign)]
pub trait Mc1EventObserver: Send + Sync {
    fn on_events(&self, batch: FfiEventBatch);
}

pub(crate) type ProgressCallback = Box<dyn FnOnce() + Send>;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub(crate) struct LockEpoch(pub(crate) u64);

#[derive(Default)]
pub(crate) struct AtomicLockEpoch(AtomicU64);

impl AtomicLockEpoch {
    pub(crate) fn load(&self) -> LockEpoch {
        LockEpoch(self.0.load(Ordering::Acquire))
    }

    pub(crate) fn advance(&self) -> LockEpoch {
        LockEpoch(self.0.fetch_add(1, Ordering::AcqRel).wrapping_add(1))
    }
}

pub(crate) trait SecretScrub {
    fn scrub_secrets(&mut self);
}

impl SecretScrub for OpCompletion {
    fn scrub_secrets(&mut self) {
        crate::runtime::zeroize_secret_completion(self);
    }
}

pub(crate) struct SecretPayload<T: SecretScrub> {
    value: Option<T>,
    captured_at: LockEpoch,
}

impl<T: SecretScrub> SecretPayload<T> {
    pub(crate) fn new(value: T, captured_at: LockEpoch) -> Self {
        Self {
            value: Some(value),
            captured_at,
        }
    }

    pub(crate) fn scrub_if_stale(&mut self, current: LockEpoch) {
        if current != self.captured_at {
            self.scrub();
        }
    }

    pub(crate) fn scrub(&mut self) {
        if let Some(mut v) = self.value.take() {
            v.scrub_secrets();
        }
    }

    pub(crate) fn deliver(mut self, current: LockEpoch) -> Option<T> {
        if current == self.captured_at {
            self.value.take()
        } else {
            self.scrub();
            None
        }
    }
}

impl<T: SecretScrub> Drop for SecretPayload<T> {
    fn drop(&mut self) {
        self.scrub();
    }
}

enum CompletionPayload {
    Public(Result<OpCompletion, FfiError>),
    Secret(SecretPayload<OpCompletion>),
}

pub(crate) struct QueuedCompletion {
    complete: Box<dyn FnOnce(Result<OpCompletion, FfiError>) + Send>,
    payload: CompletionPayload,
}

impl QueuedCompletion {
    pub(crate) fn public(
        complete: Box<dyn FnOnce(Result<OpCompletion, FfiError>) + Send>,
        result: Result<OpCompletion, FfiError>,
    ) -> Self {
        Self {
            complete,
            payload: CompletionPayload::Public(result),
        }
    }

    pub(crate) fn secret(
        complete: Box<dyn FnOnce(Result<OpCompletion, FfiError>) + Send>,
        op: OpCompletion,
        lock_epoch: LockEpoch,
    ) -> Self {
        Self {
            complete,
            payload: CompletionPayload::Secret(SecretPayload::new(op, lock_epoch)),
        }
    }

    pub(crate) fn scrub_if_stale(&mut self, current: LockEpoch) {
        if let CompletionPayload::Secret(payload) = &mut self.payload {
            payload.scrub_if_stale(current);
        }
    }

    pub(crate) fn deliver(self, current: LockEpoch) {
        let res = match self.payload {
            CompletionPayload::Public(res) => res,
            CompletionPayload::Secret(payload) => {
                payload.deliver(current).ok_or(FfiError::DeviceLocked)
            }
        };
        (self.complete)(res);
    }

    pub(crate) fn close(self) {
        drop(self.payload);
        (self.complete)(Err(FfiError::Closed));
    }
}

fn is_coalescible_push_event(ev: &PushEvent) -> bool {
    use PushEvent as P;
    match ev {
        P::ContactAdvertisementApplied { .. }
        | P::RoutingChanged { .. }
        | P::MessagesRegionUpdated(_)
        | P::HeardRepeatRecorded { .. }
        | P::MessageStatusResolved { .. }
        | P::MessageRetrying { .. }
        | P::MessageResent { .. }
        | P::ReactionCommitted { .. }
        | P::ReactionStatusResolved { .. }
        | P::ReactionDeleted { .. }
        | P::RoomMessageStatusUpdated { .. } => true,
        P::ConnectionStateChanged(_)
        | P::IdentityImportSucceeded { .. }
        | P::IdentityImportFailed(_)
        | P::ChannelSlotOccupantsChanged { .. }
        | P::RadioEraseDeferred { .. }
        | P::SyncActivityStarted
        | P::SyncActivityEnded
        | P::SyncCompleted { .. }
        | P::SyncExhausted { .. }
        | P::NewContactDiscovered { .. }
        | P::OrphanDirectMessagesAdopted { .. }
        | P::ContactsDeleted { .. }
        | P::NodeStorageFullChanged { .. }
        | P::InboundMessageCommitted { .. }
        | P::InboundCliResponse { .. }
        | P::RoomMembershipUpdated { .. }
        | P::RemoteAdminTargetUpdated { .. }
        | P::RoomMessageCommitted { .. }
        | P::RoomConnectionRecovered { .. }
        | P::RoomMembershipRemoved { .. }
        | P::RemoteAdminTargetRemoved { .. }
        | P::WatchlistRefreshStarted { .. }
        | P::WatchlistPhaseChanged { .. }
        | P::WatchlistTargetCompleted { .. }
        | P::WatchlistFailuresUpdated { .. }
        | P::WatchlistRefreshFinished { .. }
        | P::RadioWiFiChanged { .. }
        | P::TraceSnrObserved { .. }
        | P::RxLogEntryRecorded { .. }
        | P::MeshBattery(_)
        | P::MeshTraceData(_)
        | P::MeshDiscoverResponse(_) => false,
    }
}

#[derive(Default)]
struct DispatcherQueue {
    transport: VecDeque<TransportDirective>,
    deadline_slot: FfiDeadlineUpdate,
    callbacks: VecDeque<ProgressCallback>,
    completions: VecDeque<QueuedCompletion>,
    control_events: VecDeque<PushEvent>,
    coalescible_events: VecDeque<PushEvent>,
    rx_pulses: VecDeque<FfiRxPacketPulse>,
    rx_log_entries: VecDeque<RxLogEntryDto>,
    dirty_scopes: DirtyScopes,
    closed: bool,
}

impl DispatcherQueue {
    fn is_empty(&self) -> bool {
        self.transport.is_empty()
            && self.deadline_slot == FfiDeadlineUpdate::Unchanged
            && self.callbacks.is_empty()
            && self.completions.is_empty()
            && self.control_events.is_empty()
            && self.coalescible_events.is_empty()
            && self.rx_pulses.is_empty()
            && self.rx_log_entries.is_empty()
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

    fn enqueue_push(&mut self, ev: PushEvent, rx_log_streaming_enabled: bool) {
        match ev {
            PushEvent::RxLogEntryRecorded { entry } => {
                if self.rx_pulses.len() >= OBSERVER_LANE_CAPACITY {
                    self.rx_pulses.pop_front();
                }
                self.rx_pulses
                    .push_back(FfiRxPacketPulse::from_entry(&entry));
                if rx_log_streaming_enabled {
                    if self.rx_log_entries.len() >= OBSERVER_LANE_CAPACITY {
                        self.rx_log_entries.pop_front();
                        self.dirty_scopes |= DirtyScopes::RX_LOG;
                    }
                    self.rx_log_entries.push_back(*entry);
                }
            }
            other if is_coalescible_push_event(&other) => {
                if self.coalescible_events.len() >= OBSERVER_LANE_CAPACITY
                    && let Some(dropped) = self.coalescible_events.pop_front()
                {
                    self.dirty_scopes |= dropped.dirty_scopes();
                }
                self.coalescible_events.push_back(other);
            }
            other => self.control_events.push_back(other),
        }
    }

    fn drain_batch(&mut self) -> (FfiEventBatch, Vec<ProgressCallback>, Vec<QueuedCompletion>) {
        let transport_control: Vec<TransportDirective> = self.transport.drain(..).collect();
        let deadline_update =
            std::mem::replace(&mut self.deadline_slot, FfiDeadlineUpdate::Unchanged);
        let mut dirty = std::mem::take(&mut self.dirty_scopes);
        let mut events =
            Vec::with_capacity(self.control_events.len() + self.coalescible_events.len());
        for ev in self.control_events.drain(..) {
            dirty |= ev.dirty_scopes();
            events.push(ev);
        }
        for ev in self.coalescible_events.drain(..) {
            dirty |= ev.dirty_scopes();
            events.push(ev);
        }
        let rx_pulses: Vec<FfiRxPacketPulse> = self.rx_pulses.drain(..).collect();
        let rx_log_entries: Vec<RxLogEntryDto> = self.rx_log_entries.drain(..).collect();
        (
            FfiEventBatch {
                transport_control,
                deadline_update,
                events,
                rx_pulses,
                rx_log_entries,
                dirty_scopes_bits: dirty.bits(),
            },
            self.callbacks.drain(..).collect(),
            self.completions.drain(..).collect(),
        )
    }
}

pub(crate) struct EventDispatcher {
    queue: Arc<(Mutex<DispatcherQueue>, Condvar)>,
    lock_epoch: Arc<AtomicLockEpoch>,
    rx_log_streaming_enabled: AtomicBool,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl EventDispatcher {
    pub(crate) fn start(
        observer: Arc<dyn Mc1EventObserver>,
        lock_epoch: Arc<AtomicLockEpoch>,
    ) -> Self {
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
                    let epoch = wl.load();
                    if catch_unwind(AssertUnwindSafe(|| comp.deliver(epoch))).is_err() {
                        mc1_log!(Level::ERROR, "mc1_op_completion panicked");
                    }
                }
            }
        });
        Self {
            queue,
            lock_epoch,
            rx_log_streaming_enabled: AtomicBool::new(false),
            thread: Mutex::new(Some(thread)),
        }
    }

    pub(crate) fn set_rx_log_streaming_enabled(&self, enabled: bool) {
        let mut g = lock_unpoisoned(&self.queue.0);
        self.rx_log_streaming_enabled
            .store(enabled, Ordering::Release);
        if !enabled {
            g.rx_log_entries.clear();
        }
    }

    pub(crate) fn scrub_secret_completions_on_lock(&self) {
        let mut g = lock_unpoisoned(&self.queue.0);
        let current_epoch = self.lock_epoch.load();
        for comp in &mut g.completions {
            comp.scrub_if_stale(current_epoch);
        }
    }

    pub(crate) fn push_effects(
        &self,
        transport: Vec<TransportDirective>,
        push: Vec<PushEvent>,
        callbacks: Vec<ProgressCallback>,
        completions: Vec<QueuedCompletion>,
        silent_dirty: DirtyScopes,
        deadline: FfiDeadlineUpdate,
    ) {
        if transport.is_empty()
            && push.is_empty()
            && callbacks.is_empty()
            && completions.is_empty()
            && silent_dirty.is_empty()
            && deadline == FfiDeadlineUpdate::Unchanged
        {
            return;
        }
        let closed_completions = {
            let mut g = lock_unpoisoned(&self.queue.0);
            if g.closed {
                completions
            } else {
                let rx_streaming = self.rx_log_streaming_enabled.load(Ordering::Acquire);
                for dir in transport {
                    g.enqueue_transport(dir);
                }
                for ev in push {
                    g.enqueue_push(ev, rx_streaming);
                }
                g.dirty_scopes |= silent_dirty;
                g.callbacks.extend(callbacks);
                let current_epoch = self.lock_epoch.load();
                for mut comp in completions {
                    comp.scrub_if_stale(current_epoch);
                    g.completions.push_back(comp);
                }
                if deadline != FfiDeadlineUpdate::Unchanged {
                    g.deadline_slot = deadline;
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
            FfiDeadlineUpdate::Unchanged,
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
    use mc1_store::backup::dto::{DmDeliveryStatus, MessageStatus};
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
            channel_id: None,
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

    fn push_rx(q: &mut DispatcherQueue, range: std::ops::Range<u32>, streaming: bool) {
        for idx in range {
            q.enqueue_push(
                PushEvent::RxLogEntryRecorded {
                    entry: Box::new(sample_rx_entry(idx)),
                },
                streaming,
            );
        }
    }

    #[test]
    fn rx_log_burst_preserves_all_state_lane_events_and_keeps_newest_rx_ring() {
        let mut q = DispatcherQueue::default();
        let room_removed = [0xAA; 16];
        let room_updated = [0xBB; 16];
        let admin_removed = [0xA1; 16];
        let admin_updated = [0xB1; 16];
        let msg_resolved = [0xCC; 16];
        let msg_retrying = [0xDD; 16];
        let msg_resent = [0xEE; 16];
        let contact_routed = [0xFF; 16];

        push_rx(&mut q, 0..250, true);
        q.enqueue_push(
            PushEvent::RoomMembershipRemoved {
                room_membership_id: room_removed,
            },
            true,
        );
        q.enqueue_push(
            PushEvent::RemoteAdminTargetRemoved {
                target_id: admin_removed,
            },
            true,
        );
        q.enqueue_push(
            PushEvent::ContactsDeleted {
                radio_id: RadioId([1; 16]),
                contact_ids: vec![[0x77; 16]],
                clear_storage_full: false,
            },
            true,
        );
        q.enqueue_push(
            PushEvent::RoomMembershipUpdated {
                room_membership_id: room_updated,
                is_connected: true,
                permission_level: 3,
            },
            true,
        );
        q.enqueue_push(
            PushEvent::RemoteAdminTargetUpdated {
                target_id: admin_updated,
                is_connected: true,
                permission_level: 2,
            },
            true,
        );
        q.enqueue_push(
            PushEvent::MessageStatusResolved {
                message_id: msg_resolved,
                status: MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
                round_trip_time: Some(420),
                timestamp_updated: false,
            },
            true,
        );
        q.enqueue_push(
            PushEvent::MessageRetrying {
                message_id: msg_retrying,
                attempt: 2,
                max_attempts: 4,
            },
            true,
        );
        q.enqueue_push(
            PushEvent::MessageResent {
                message_id: msg_resent,
            },
            true,
        );
        q.enqueue_push(
            PushEvent::RoutingChanged {
                contact_id: contact_routed,
            },
            true,
        );
        push_rx(&mut q, 250..500, true);

        let (batch, _, _) = q.drain_batch();
        let removed_pos = batch.events.iter().position(|e| {
            matches!(e, PushEvent::RoomMembershipRemoved { room_membership_id } if *room_membership_id == room_removed)
        });
        let admin_removed_pos = batch.events.iter().position(|e| {
            matches!(e, PushEvent::RemoteAdminTargetRemoved { target_id } if *target_id == admin_removed)
        });
        let deleted_pos = batch
            .events
            .iter()
            .position(|e| matches!(e, PushEvent::ContactsDeleted { .. }));
        assert!(
            matches!((removed_pos, admin_removed_pos, deleted_pos), (Some(r), Some(a), Some(d)) if r < a && a < d),
            "lossless control/state events must preserve FIFO causal order"
        );
        assert!(batch.events.iter().any(|e| matches!(
            e,
            PushEvent::RoomMembershipUpdated {
                room_membership_id,
                is_connected: true,
                permission_level: 3,
            } if *room_membership_id == room_updated
        )));
        assert!(batch.events.iter().any(|e| matches!(
            e,
            PushEvent::RemoteAdminTargetUpdated {
                target_id,
                is_connected: true,
                permission_level: 2,
            } if *target_id == admin_updated
        )));
        assert!(batch.events.iter().any(|e| matches!(
            e,
            PushEvent::MessageStatusResolved {
                message_id,
                status: MessageStatus::DmOutgoing(DmDeliveryStatus::Sent),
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
        assert!(
            !batch
                .events
                .iter()
                .any(|e| matches!(e, PushEvent::RxLogEntryRecorded { .. }))
        );

        let rx_hashes: Vec<&str> = batch
            .rx_log_entries
            .iter()
            .map(|entry| entry.packet_hash.as_str())
            .collect();
        assert_eq!(rx_hashes.len(), OBSERVER_LANE_CAPACITY);
        assert_eq!(rx_hashes.first().copied(), Some("000000f4"));
        assert_eq!(rx_hashes.last().copied(), Some("000001f3"));
        assert_eq!(batch.rx_pulses.len(), OBSERVER_LANE_CAPACITY);
        assert_eq!(
            batch.rx_pulses.first().map(|p| p.received_at_ms),
            Some(244_000)
        );
        assert_eq!(
            batch.rx_pulses.last().map(|p| p.received_at_ms),
            Some(499_000)
        );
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
                q.dirty_scopes |= DirtyScopes::RX_LOG;
            }
            push_rx(&mut q, 0..n, true);
            let (batch, _, _) = q.drain_batch();
            assert!(batch.events.is_empty());
            assert_eq!(batch.rx_pulses.len(), want_len);
            assert_eq!(batch.rx_log_entries.len(), want_len);
            assert_eq!(
                batch.dirty_scopes_bits & DirtyScopes::RX_LOG.bits() != 0,
                want_dirty
            );
        }
    }

    #[test]
    fn rx_log_streaming_disabled_emits_pulses_with_zero_entries_and_no_spurious_dirty() {
        let cap = OBSERVER_LANE_CAPACITY as u32;
        for (explicit, n, want_pulses, want_dirty) in [
            (false, 1, 1, false),
            (false, cap, OBSERVER_LANE_CAPACITY, false),
            (false, cap + 16, OBSERVER_LANE_CAPACITY, false),
            (true, 1, 1, true),
        ] {
            let mut q = DispatcherQueue::default();
            if explicit {
                q.dirty_scopes |= DirtyScopes::RX_LOG;
            }
            push_rx(&mut q, 0..n, false);
            let (batch, _, _) = q.drain_batch();
            assert!(batch.events.is_empty());
            assert!(batch.rx_log_entries.is_empty());
            assert_eq!(batch.rx_pulses.len(), want_pulses);
            assert_eq!(
                batch.dirty_scopes_bits & DirtyScopes::RX_LOG.bits() != 0,
                want_dirty
            );
        }
    }

    #[test]
    fn coalescible_lane_overflow_sets_dirty_scopes_and_preserves_control_and_notifications() {
        let mut q = DispatcherQueue::default();
        let rid = RadioId([0x42; 16]);
        let msg_notify_id = [0x91; 16];
        let contact_notify_id = [0x92; 16];
        let deleted_id = [0x93; 16];

        for idx in 0..200u32 {
            q.enqueue_push(
                PushEvent::HeardRepeatRecorded {
                    message_id: [idx as u8; 16],
                    count: i64::from(idx),
                },
                false,
            );
        }
        q.enqueue_push(
            PushEvent::InboundMessageCommitted {
                radio_id: rid,
                message_id: msg_notify_id,
                contact_id: Some([0x10; 16]),
                channel_id: None,
                suppress_notification: false,
            },
            false,
        );
        q.enqueue_push(
            PushEvent::NewContactDiscovered {
                radio_id: rid,
                contact_id: contact_notify_id,
                public_key: mc1_codecs::PublicKey([0x20; 32]),
                name: "Beacon".into(),
                contact_type: 1,
                suppress_notification: false,
            },
            false,
        );
        q.enqueue_push(
            PushEvent::ContactsDeleted {
                radio_id: rid,
                contact_ids: vec![deleted_id],
                clear_storage_full: false,
            },
            false,
        );
        for idx in 0..200u32 {
            q.enqueue_push(
                PushEvent::ContactAdvertisementApplied {
                    radio_id: rid,
                    public_key: mc1_codecs::PublicKey([idx as u8; 32]),
                },
                false,
            );
        }

        let (batch, _, _) = q.drain_batch();
        let msg_pos = batch.events.iter().position(|e| {
            matches!(e, PushEvent::InboundMessageCommitted { message_id, .. } if *message_id == msg_notify_id)
        });
        let contact_pos = batch.events.iter().position(|e| {
            matches!(e, PushEvent::NewContactDiscovered { contact_id, .. } if *contact_id == contact_notify_id)
        });
        let del_pos = batch
            .events
            .iter()
            .position(|e| matches!(e, PushEvent::ContactsDeleted { .. }));
        assert!(
            matches!((msg_pos, contact_pos, del_pos), (Some(m), Some(c), Some(d)) if m < c && c < d),
            "control and notification events must never be dropped or reordered"
        );
        let coalescible_count = batch
            .events
            .iter()
            .filter(|e| is_coalescible_push_event(e))
            .count();
        assert_eq!(coalescible_count, OBSERVER_LANE_CAPACITY);
        let want_dirty = (DirtyScopes::MESSAGES | DirtyScopes::CONTACTS).bits();
        assert_eq!(batch.dirty_scopes_bits & want_dirty, want_dirty);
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
            Arc::new(AtomicLockEpoch::default()),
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

        let lock_epoch = Arc::new(AtomicLockEpoch::default());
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
                QueuedCompletion::secret(
                    Box::new(move |res| {
                        let _ = secret_tx.send(res);
                    }),
                    OpCompletion::SettingsOpCompleted {
                        op_id: RemoteOpId(1),
                        result: Ok(mc1_app::SettingsOutput::CliReply("top-secret-pwd".into())),
                    },
                    LockEpoch(0),
                ),
                QueuedCompletion::public(
                    Box::new(move |res| {
                        let _ = public_tx.send(res);
                    }),
                    Ok(OpCompletion::SettingsOpCompleted {
                        op_id: RemoteOpId(2),
                        result: Ok(mc1_app::SettingsOutput::CliReply("NodeName".into())),
                    }),
                ),
            ],
            DirtyScopes::CONTACTS,
            FfiDeadlineUpdate::Unchanged,
        );

        entered.wait();
        lock_epoch.advance();
        dispatcher.scrub_secret_completions_on_lock();
        release.wait();

        assert!(matches!(
            secret_rx.recv().unwrap(),
            Err(FfiError::DeviceLocked)
        ));
        assert!(matches!(
            public_rx.recv().unwrap(),
            Ok(OpCompletion::SettingsOpCompleted {
                result: Ok(mc1_app::SettingsOutput::CliReply(ref s)),
                ..
            }) if s == "NodeName"
        ));
        dispatcher.shutdown();
    }

    #[test]
    fn watchlist_lifecycle_events_preserve_fifo_order_in_single_batch() {
        let mut q = DispatcherQueue::default();
        let radio_id = mc1_codecs::RadioId([0x11; 16]);
        for ev in [
            PushEvent::WatchlistRefreshStarted { radio_id, total: 1 },
            PushEvent::WatchlistPhaseChanged {
                radio_id,
                contact_id: [0x22; 16],
                phase: mc1_app::WatchlistPhase::FetchingStatus,
            },
            PushEvent::WatchlistFailuresUpdated {
                radio_id,
                failures: Vec::new(),
            },
            PushEvent::WatchlistTargetCompleted {
                radio_id,
                contact_id: [0x22; 16],
                outcome: mc1_app::WatchlistTargetOutcome::Succeeded,
                completed: 1,
                total: 1,
            },
            PushEvent::WatchlistRefreshFinished {
                radio_id,
                completed: 1,
                total: 1,
                cancelled: false,
            },
        ] {
            q.enqueue_push(ev, false);
        }
        let (batch, _, _) = q.drain_batch();
        assert_eq!(batch.events.len(), 5);
        assert!(matches!(
            batch.events[0],
            PushEvent::WatchlistRefreshStarted { .. }
        ));
        assert!(matches!(
            batch.events[1],
            PushEvent::WatchlistPhaseChanged { .. }
        ));
        assert!(matches!(
            batch.events[2],
            PushEvent::WatchlistFailuresUpdated { .. }
        ));
        assert!(matches!(
            batch.events[3],
            PushEvent::WatchlistTargetCompleted { .. }
        ));
        assert!(matches!(
            batch.events[4],
            PushEvent::WatchlistRefreshFinished { .. }
        ));
    }
}
