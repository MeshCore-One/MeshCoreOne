use crate::error::{AppRes, Cx, Fx, OpError, StepError};
use crate::identity::IdentitySwitchoverState;
use crate::link_dispatch::CommandTag;
use crate::live_discovery::LiveDiscoveryState;
use crate::radio_link::{CommandHandle, RadioLink};
use crate::remote_admin::emit_admin_abort;
use crate::remote_cli::emit_cli_error;
use crate::remote_login::{LoginPasswordPersistence, RemoteLoginRequest, RemoteLoginTarget};
use crate::remote_ops::RemoteOpsState;
use crate::room_server::{RoomServerState, emit_room_refresh};
use crate::rx_log::RxLogState;
use crate::secret_store::{LoginPasswordSource, NoopSecretStore, RemoteOpId, SecretStore};
use crate::send_queue::SendQueueState;
use crate::settings::SettingsOpsState;
use crate::sync::SyncState;
use crate::sync_inbound_extras::{PendingChannelReaction, PendingDmReaction};
use crate::types::{
    ConnectionPhase, DirtyScopes, EngineClock, EngineConnectionState, EngineEffect, EngineInput,
    LinkDropReason, RadioCapabilities,
};
use crate::watchlist::WatchlistRunState;
use mc1_codecs::{LinkGeneration, MonotonicMillis, PublicKey, RadioId};
use mc1_store::backup::dto::{BluetoothAddress, RadioEndpoint};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::SqliteStore;
use meshcore::{DeviceCapabilities, ExpandedPrivateKey, SelfInfo};
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::sync::Arc;

#[derive(Debug)]
pub(crate) enum HandshakeState {
    DeviceInfo,
    SelfInfo(DeviceCapabilities),
    FloodScopeReset(Box<(DeviceCapabilities, SelfInfo)>),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum HandshakeStep {
    QueryDevice,
    Start,
    FloodScopeReset,
}

pub(crate) enum SessionLifecycle {
    Syncing,
    Ready,
    Switchover(Box<IdentitySwitchoverState>),
    PostSwitchoverImport,
}

pub struct TransportLink {
    pub(crate) generation: LinkGeneration,
    pub(crate) endpoint: Option<RadioEndpoint>,
    pub(crate) utc_offset_secs: Option<i32>,
    pub(crate) link: RadioLink<CommandTag>,
    pub(crate) handshake: HandshakeState,
}

impl TransportLink {
    pub(crate) fn new(
        generation: LinkGeneration,
        endpoint: Option<RadioEndpoint>,
        utc_offset_secs: Option<i32>,
        link: RadioLink<CommandTag>,
    ) -> Self {
        Self {
            generation,
            endpoint,
            utc_offset_secs,
            link,
            handshake: HandshakeState::DeviceInfo,
        }
    }

    pub fn generation(&self) -> LinkGeneration {
        self.generation
    }

    pub fn endpoint(&self) -> Option<&RadioEndpoint> {
        self.endpoint.as_ref()
    }

    pub fn self_info(&self) -> Option<&meshcore::SelfInfo> {
        self.link.self_info()
    }
}

pub struct EstablishedRadioSession {
    pub(crate) generation: LinkGeneration,
    pub(crate) lifecycle: SessionLifecycle,
    pub(crate) endpoint: Option<RadioEndpoint>,
    pub(crate) utc_offset_secs: Option<i32>,
    pub(crate) radio_id: RadioId,
    pub(crate) public_key: PublicKey,
    pub(crate) firmware_version: u8,
    pub(crate) firmware_version_string: String,
    pub(crate) max_contacts: u16,
    pub(crate) max_channels: u8,
    pub(crate) client_repeat: bool,
    pub(crate) erase_in_progress: bool,
    pub(crate) awaiting_factory_reset: Option<(Option<BluetoothAddress>, CommandHandle)>,
    pub(crate) wifi_reboot_pending: bool,
    pub(crate) manufacturer_name: String,
    pub(crate) link: RadioLink<CommandTag>,
    pub(crate) radio_private_key: Option<ExpandedPrivateKey>,
    pub(crate) private_key_export_unsupported: bool,
    pub(crate) active_trace_tags: VecDeque<u32>,
    pub(crate) verified_slots: BTreeSet<u8>,
    pub(crate) sync: SyncState,
    pub(crate) live_discovery: LiveDiscoveryState,
    pub(crate) rx_log: RxLogState,
    pub(crate) send_queue: SendQueueState,
    pub(crate) remote_ops: RemoteOpsState,
    pub(crate) rooms: RoomServerState,
    pub(crate) watchlist: WatchlistRunState,
    pub(crate) settings: SettingsOpsState,
}

impl EstablishedRadioSession {
    #[allow(clippy::too_many_arguments)]
    fn build(
        generation: LinkGeneration,
        lifecycle: SessionLifecycle,
        endpoint: Option<RadioEndpoint>,
        utc_offset_secs: Option<i32>,
        radio_id: RadioId,
        public_key: PublicKey,
        firmware_version: u8,
        firmware_version_string: String,
        max_contacts: u16,
        max_channels: u8,
        client_repeat: bool,
        erase_in_progress: bool,
        wifi_reboot_pending: bool,
        manufacturer_name: String,
        link: RadioLink<CommandTag>,
        settings: SettingsOpsState,
    ) -> Self {
        Self {
            generation,
            lifecycle,
            endpoint,
            utc_offset_secs,
            radio_id,
            public_key,
            firmware_version,
            firmware_version_string,
            max_contacts,
            max_channels,
            client_repeat,
            erase_in_progress,
            awaiting_factory_reset: None,
            wifi_reboot_pending,
            manufacturer_name,
            link,
            radio_private_key: None,
            private_key_export_unsupported: false,
            active_trace_tags: VecDeque::new(),
            verified_slots: BTreeSet::new(),
            sync: SyncState::default(),
            live_discovery: LiveDiscoveryState::default(),
            rx_log: RxLogState::default(),
            send_queue: SendQueueState::default(),
            remote_ops: RemoteOpsState::default(),
            rooms: RoomServerState::default(),
            watchlist: WatchlistRunState::default(),
            settings,
        }
    }

    pub(crate) fn from_transport_link(
        transport: TransportLink,
        radio_id: RadioId,
        public_key: PublicKey,
        caps: &DeviceCapabilities,
        erase_in_progress: bool,
    ) -> Self {
        Self::build(
            transport.generation,
            SessionLifecycle::Syncing,
            transport.endpoint,
            transport.utc_offset_secs,
            radio_id,
            public_key,
            caps.firmware_version,
            caps.version.clone(),
            caps.max_contacts,
            caps.max_channels,
            caps.client_repeat,
            erase_in_progress,
            false,
            caps.model.clone(),
            transport.link,
            SettingsOpsState::default(),
        )
    }

    pub(crate) fn replace_for_identity_switchover(
        mut self,
        radio_id: RadioId,
        public_key: PublicKey,
        new_info: SelfInfo,
        erase_in_progress: bool,
    ) -> (Self, bool) {
        let preserved_node_config = std::mem::take(&mut self.settings.node_config);
        let has_import = matches!(
            preserved_node_config.active,
            Some(crate::node_config::ActiveNodeConfigOp::Import(_))
        );
        let retained_ram_flood_scope = self.link.confirmed_flood_scope();
        self.link
            .reset_for_switchover(new_info, retained_ram_flood_scope);
        let lifecycle = if has_import {
            SessionLifecycle::PostSwitchoverImport
        } else {
            SessionLifecycle::Syncing
        };
        let settings = SettingsOpsState {
            node_config: preserved_node_config,
            allowed_repeat_freq_ranges: self.settings.allowed_repeat_freq_ranges,
            allowed_repeat_freq_queried: self.settings.allowed_repeat_freq_queried,
            ..Default::default()
        };
        let rebuilt = Self::build(
            self.generation,
            lifecycle,
            self.endpoint,
            self.utc_offset_secs,
            radio_id,
            public_key,
            self.firmware_version,
            self.firmware_version_string,
            self.max_contacts,
            self.max_channels,
            self.client_repeat,
            erase_in_progress,
            self.wifi_reboot_pending,
            self.manufacturer_name,
            self.link,
            settings,
        );
        (rebuilt, has_import)
    }

    pub fn generation(&self) -> LinkGeneration {
        self.generation
    }

    pub fn phase(&self) -> ConnectionPhase {
        match self.lifecycle {
            SessionLifecycle::Syncing => ConnectionPhase::Syncing,
            SessionLifecycle::Ready => ConnectionPhase::Ready,
            SessionLifecycle::Switchover(_) | SessionLifecycle::PostSwitchoverImport => {
                ConnectionPhase::Retiring
            }
        }
    }

    pub fn endpoint(&self) -> Option<&RadioEndpoint> {
        self.endpoint.as_ref()
    }

    pub fn radio_id(&self) -> RadioId {
        self.radio_id
    }

    pub fn public_key(&self) -> PublicKey {
        self.public_key
    }

    pub fn capabilities(&self) -> RadioCapabilities {
        RadioCapabilities {
            firmware_version: self.firmware_version,
            firmware_version_string: self.firmware_version_string.clone(),
            manufacturer_name: self.manufacturer_name.clone(),
            max_contacts: self.max_contacts,
            max_channels: self.max_channels,
            client_repeat: self.client_repeat,
        }
    }

    pub fn self_info(&self) -> Option<&meshcore::SelfInfo> {
        self.link.self_info()
    }

    pub fn verified_slots(&self) -> &BTreeSet<u8> {
        &self.verified_slots
    }

    pub(crate) fn node_name(&self) -> &str {
        self.link.self_info().map_or("", |i| i.name.as_str())
    }

    pub(crate) fn is_ready(&self) -> bool {
        matches!(self.lifecycle, SessionLifecycle::Ready)
    }

    pub(crate) fn is_syncing(&self) -> bool {
        matches!(self.lifecycle, SessionLifecycle::Syncing)
    }

    pub(crate) fn is_syncing_or_ready(&self) -> bool {
        matches!(
            self.lifecycle,
            SessionLifecycle::Syncing | SessionLifecycle::Ready
        )
    }

    pub(crate) fn enter_syncing(&mut self) {
        self.lifecycle = SessionLifecycle::Syncing;
    }

    pub(crate) fn enter_ready(&mut self) {
        self.lifecycle = SessionLifecycle::Ready;
    }

    pub(crate) fn set_rx_log_contact_keys(
        &mut self,
        raw_by_prefix: impl IntoIterator<Item = (u8, Vec<Vec<u8>>)>,
    ) -> bool {
        self.rx_log
            .set_contact_keys_from_raw(raw_by_prefix, self.radio_private_key.as_ref())
    }

    pub(crate) fn install_exported_private_key(&mut self, key: ExpandedPrivateKey) {
        self.rx_log.rebuild_dm_secrets(Some(&key));
        self.radio_private_key = Some(key);
    }

    pub(crate) fn mark_private_key_export_unsupported(&mut self) {
        self.private_key_export_unsupported = true;
    }

    pub(crate) fn has_active_contact_mutation(&self) -> bool {
        self.settings.local_ops.values().any(|(_, op)| {
            matches!(
                op,
                crate::local_radio_ops::LocalRadioOp::ContactMutation(_)
                    | crate::local_radio_ops::LocalRadioOp::AddContact { .. }
            )
        })
    }

    pub(crate) fn is_retiring(&self) -> bool {
        matches!(
            self.lifecycle,
            SessionLifecycle::Switchover(_) | SessionLifecycle::PostSwitchoverImport
        )
    }

    pub(crate) fn is_flushing_pre_import_queue(&self) -> bool {
        matches!(
            &self.lifecycle,
            SessionLifecycle::Switchover(sw)
                if matches!(
                    sw.stage,
                    crate::identity::IdentitySwitchoverStage::FlushingSourceRadioQueueBeforeImport { .. }
                )
        )
    }
}

pub enum ActiveConnection {
    Handshaking(Box<TransportLink>),
    Established(Box<EstablishedRadioSession>),
}

static EMPTY_VERIFIED_SLOTS: BTreeSet<u8> = BTreeSet::new();

impl ActiveConnection {
    pub fn generation(&self) -> LinkGeneration {
        match self {
            Self::Handshaking(tl) => tl.generation,
            Self::Established(s) => s.generation,
        }
    }

    pub fn phase(&self) -> ConnectionPhase {
        match self {
            Self::Handshaking(_) => ConnectionPhase::Handshaking,
            Self::Established(s) => s.phase(),
        }
    }

    pub fn endpoint(&self) -> Option<&RadioEndpoint> {
        match self {
            Self::Handshaking(tl) => tl.endpoint.as_ref(),
            Self::Established(s) => s.endpoint.as_ref(),
        }
    }

    pub fn radio_id(&self) -> Option<RadioId> {
        match self {
            Self::Handshaking(_) => None,
            Self::Established(s) => Some(s.radio_id),
        }
    }

    pub fn public_key(&self) -> Option<PublicKey> {
        match self {
            Self::Handshaking(_) => None,
            Self::Established(s) => Some(s.public_key),
        }
    }

    pub fn self_info(&self) -> Option<&meshcore::SelfInfo> {
        self.link().self_info()
    }

    pub fn verified_slots(&self) -> &BTreeSet<u8> {
        match self {
            Self::Handshaking(_) => &EMPTY_VERIFIED_SLOTS,
            Self::Established(s) => &s.verified_slots,
        }
    }

    pub fn as_transport_link(&self) -> Option<&TransportLink> {
        match self {
            Self::Handshaking(tl) => Some(tl),
            Self::Established(_) => None,
        }
    }

    pub fn as_established(&self) -> Option<&EstablishedRadioSession> {
        match self {
            Self::Handshaking(_) => None,
            Self::Established(s) => Some(s),
        }
    }

    pub(crate) fn link(&self) -> &RadioLink<CommandTag> {
        match self {
            Self::Handshaking(tl) => &tl.link,
            Self::Established(s) => &s.link,
        }
    }

    pub(crate) fn link_mut(&mut self) -> &mut RadioLink<CommandTag> {
        match self {
            Self::Handshaking(tl) => &mut tl.link,
            Self::Established(s) => &mut s.link,
        }
    }

    pub(crate) fn set_utc_offset_secs(&mut self, offset: i32) {
        match self {
            Self::Handshaking(tl) => tl.utc_offset_secs = Some(offset),
            Self::Established(s) => s.utc_offset_secs = Some(offset),
        }
    }
}

pub struct AppEngine {
    pub(crate) store: Arc<SqliteStore>,
    pub(crate) secret_store: Arc<dyn SecretStore>,
    pub(crate) remote_flood_fallback_enabled: bool,
    pub(crate) dm_send_budget: crate::types::DmSendBudget,
    pub(crate) connected_room_memberships: BTreeMap<RadioId, BTreeSet<UuidBytes>>,
    pub(crate) connected_remote_admin_targets: BTreeMap<RadioId, BTreeSet<UuidBytes>>,
    pub(crate) watchlist_firmware_checked: BTreeMap<(RadioId, UuidBytes), u32>,
    pub(crate) swept_blocked_names: BTreeMap<RadioId, BTreeSet<String>>,
    pub(crate) pending_reactions: BTreeMap<RadioId, VecDeque<PendingChannelReaction>>,
    pub(crate) pending_dm_reactions: BTreeMap<RadioId, VecDeque<PendingDmReaction>>,
    pub(crate) region_rate_limits: crate::region_discovery::RegionRateLimits,
    pub(crate) next_generation: u64,
    pub(crate) is_in_foreground: bool,
    pub(crate) last_clock_unix_secs: u32,
    pub(crate) text_rules_preference: Option<mc1_store::store::TextRulesPreference>,
    pub(crate) active: Option<ActiveConnection>,
}

impl AppEngine {
    pub fn new(store: Arc<SqliteStore>) -> Self {
        Self::with_secret_store(store, Arc::new(NoopSecretStore))
    }

    pub fn with_secret_store(store: Arc<SqliteStore>, secret_store: Arc<dyn SecretStore>) -> Self {
        Self {
            store,
            secret_store,
            remote_flood_fallback_enabled: true,
            dm_send_budget: crate::types::DmSendBudget::default(),
            connected_room_memberships: BTreeMap::new(),
            connected_remote_admin_targets: BTreeMap::new(),
            watchlist_firmware_checked: BTreeMap::new(),
            swept_blocked_names: BTreeMap::new(),
            pending_reactions: BTreeMap::new(),
            pending_dm_reactions: BTreeMap::new(),
            region_rate_limits: crate::region_discovery::RegionRateLimits::default(),
            next_generation: 1,
            is_in_foreground: true,
            last_clock_unix_secs: 0,
            text_rules_preference: None,
            active: None,
        }
    }

    pub fn is_room_membership_connected(
        &self,
        radio_id: RadioId,
        room_membership_id: UuidBytes,
    ) -> bool {
        self.connected_room_memberships
            .get(&radio_id)
            .is_some_and(|set| set.contains(&room_membership_id))
    }

    pub fn connected_room_memberships(&self) -> &BTreeMap<RadioId, BTreeSet<UuidBytes>> {
        &self.connected_room_memberships
    }

    pub fn connected_room_memberships_for_radio(
        &self,
        radio_id: RadioId,
    ) -> Option<&BTreeSet<UuidBytes>> {
        self.connected_room_memberships.get(&radio_id)
    }

    pub fn mark_room_membership_disconnected(
        &mut self,
        radio_id: RadioId,
        room_membership_id: UuidBytes,
    ) -> bool {
        let Some(set) = self.connected_room_memberships.get_mut(&radio_id) else {
            return false;
        };
        let removed = set.remove(&room_membership_id);
        if set.is_empty() {
            self.connected_room_memberships.remove(&radio_id);
        }
        removed
    }

    pub fn mark_room_membership_connected(
        &mut self,
        radio_id: RadioId,
        room_membership_id: UuidBytes,
    ) -> bool {
        self.connected_room_memberships
            .entry(radio_id)
            .or_default()
            .insert(room_membership_id)
    }

    pub fn is_remote_admin_target_connected(
        &self,
        radio_id: RadioId,
        target_id: UuidBytes,
    ) -> bool {
        self.connected_remote_admin_targets
            .get(&radio_id)
            .is_some_and(|set| set.contains(&target_id))
    }

    pub fn connected_remote_admin_targets(&self) -> &BTreeMap<RadioId, BTreeSet<UuidBytes>> {
        &self.connected_remote_admin_targets
    }

    pub fn connected_remote_admin_targets_for_radio(
        &self,
        radio_id: RadioId,
    ) -> Option<&BTreeSet<UuidBytes>> {
        self.connected_remote_admin_targets.get(&radio_id)
    }

    pub fn mark_remote_admin_target_disconnected(
        &mut self,
        radio_id: RadioId,
        target_id: UuidBytes,
    ) -> bool {
        let Some(set) = self.connected_remote_admin_targets.get_mut(&radio_id) else {
            return false;
        };
        let removed = set.remove(&target_id);
        if set.is_empty() {
            self.connected_remote_admin_targets.remove(&radio_id);
        }
        removed
    }

    pub fn mark_remote_admin_target_connected(
        &mut self,
        radio_id: RadioId,
        target_id: UuidBytes,
    ) -> bool {
        self.connected_remote_admin_targets
            .entry(radio_id)
            .or_default()
            .insert(target_id)
    }

    pub fn disconnect_all_sessions_for_radio(&mut self, radio_id: RadioId) {
        self.connected_room_memberships.remove(&radio_id);
        self.connected_remote_admin_targets.remove(&radio_id);
    }

    pub(crate) fn clear_runtime_caches_for_radio(&mut self, radio_id: RadioId) {
        self.disconnect_all_sessions_for_radio(radio_id);
        self.watchlist_firmware_checked
            .retain(|(rid, _), _| *rid != radio_id);
        self.swept_blocked_names.remove(&radio_id);
        self.pending_reactions.remove(&radio_id);
        self.pending_dm_reactions.remove(&radio_id);
        self.region_rate_limits.remove_radio(radio_id);
    }

    pub(crate) fn clear_all_runtime_caches(&mut self) {
        self.connected_room_memberships.clear();
        self.connected_remote_admin_targets.clear();
        self.watchlist_firmware_checked.clear();
        self.swept_blocked_names.clear();
        self.pending_reactions.clear();
        self.pending_dm_reactions.clear();
        self.region_rate_limits.clear();
    }

    pub(crate) fn has_active_op(&self, op_id: RemoteOpId) -> bool {
        self.session().is_some_and(|s| {
            s.remote_ops.active_logins.contains_key(&op_id)
                || s.remote_ops.active_admins.contains_key(&op_id)
                || s.remote_ops.cli.values().any(|p| {
                    p.active.as_ref().is_some_and(|e| e.op.op_id == op_id)
                        || p.queued.iter().any(|q| q.op_id == op_id)
                })
                || s.rooms.manual_refreshes.contains_key(&op_id)
                || s.settings
                    .active
                    .as_ref()
                    .is_some_and(|o| o.op_id == Some(op_id))
                || s.settings.queue.iter().any(|(id, _)| *id == Some(op_id))
                || s.settings.region_discovery.op_id() == Some(op_id)
                || s.settings
                    .node_config
                    .active
                    .as_ref()
                    .is_some_and(|o| o.op_id() == op_id)
                || s.settings.local_ops.contains_key(&op_id)
                || s.settings.pending_traces.contains_key(&op_id)
        })
    }

    fn cancel_handle_and_drain(
        &mut self,
        handle: Option<CommandHandle>,
        clock: EngineClock,
        fx: &mut Fx,
        after: impl FnOnce(&mut Self, &mut Cx) -> AppRes,
    ) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            if let Some(h) = handle {
                this.cancel_session_handle_into(h, cx.clock, cx.sq);
            }
            after(this, cx)
        })
    }

    pub(crate) fn handle_cancel_engine_op(
        &mut self,
        op_id: RemoteOpId,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some(s) = self.session_mut() else {
            return Ok(());
        };
        if let Some(op) = s.remote_ops.active_logins.remove(&op_id) {
            return self.with_sq(clock, fx, |this, cx| {
                this.abort_login_list(vec![op], OpError::Cancelled, true, cx)
            });
        }
        if let Some(op) = s.remote_ops.active_admins.remove(&op_id) {
            return self.cancel_handle_and_drain(op.active_session_handle(), clock, fx, |_, cx| {
                emit_admin_abort(cx.fx, &op, OpError::Cancelled);
                Ok(())
            });
        }
        for peer in s.remote_ops.cli.values_mut() {
            if let Some(pos) = peer.queued.iter().position(|q| q.op_id == op_id)
                && let Some(q) = peer.queued.remove(pos)
            {
                return emit_cli_error(fx, &q, OpError::Cancelled);
            }
            if let Some(ex) = peer.active.take_if(|ex| ex.op.op_id == op_id) {
                return self.cancel_handle_and_drain(
                    ex.active_session_handle(),
                    clock,
                    fx,
                    |this, cx| this.finish_cli_slot_and_advance(ex.op, Err(OpError::Cancelled), cx),
                );
            }
        }
        if let Some((sid, handle)) = s.rooms.manual_refreshes.remove(&op_id) {
            return self.cancel_handle_and_drain(Some(handle), clock, fx, |_, cx| {
                emit_room_refresh(cx.fx, op_id, sid, Err(OpError::Cancelled))
            });
        }
        if let Some(pos) = s
            .settings
            .queue
            .iter()
            .position(|(id, _)| *id == Some(op_id))
        {
            if s.settings.queue.remove(pos).is_some() {
                crate::settings::emit_settings_done(fx, op_id, Err(OpError::Cancelled));
            }
            return Ok(());
        }
        if let Some(active) = s.settings.active.take_if(|o| o.op_id == Some(op_id)) {
            return self.cancel_handle_and_drain(Some(active.handle), clock, fx, |this, cx| {
                match active.state {
                    crate::settings::LaneState::RadioWritingPathHash { mut plan, .. } => {
                        plan.applied_preset_id = None;
                        this.commit_radio_plan(plan, None, true, cx.fx)?;
                    }
                    crate::settings::LaneState::RepairingTelemetryBaseGrants {
                        repaired, ..
                    } if !repaired.is_empty() => {
                        cx.fx.push(EngineEffect::Dirty(DirtyScopes::CONTACTS));
                    }
                    _ => {}
                }
                crate::settings::emit_settings_done(cx.fx, op_id, Err(OpError::Cancelled));
                this.pump_radio_lane(cx)
            });
        }
        if s.settings.region_discovery.op_id() == Some(op_id) {
            return self.handle_cancel_region_discovery(clock, fx);
        }
        if s.settings
            .node_config
            .active
            .as_ref()
            .is_some_and(|op| op.op_id() == op_id)
        {
            return self.cancel_node_config_op(clock, fx);
        }
        if let Some((handle, op)) = s.settings.local_ops.remove(&op_id) {
            if let Some(t) = s.settings.pending_traces.remove(&op_id)
                && !s.settings.pending_traces.values().any(|o| o.tag == t.tag)
            {
                s.active_trace_tags.retain(|&x| x != t.tag);
            }
            return self.cancel_handle_and_drain(Some(handle), clock, fx, |this, cx| {
                op.emit_error(op_id, OpError::Cancelled, cx.fx);
                this.promote_queued_contact_mutations(cx)
            });
        }
        if let Some(t) = s.settings.pending_traces.remove(&op_id) {
            if !s.settings.pending_traces.values().any(|o| o.tag == t.tag) {
                s.active_trace_tags.retain(|&x| x != t.tag);
            }
            crate::trace::emit_trace_done(fx, op_id, Err(OpError::Cancelled));
        }
        Ok(())
    }

    pub const fn dm_send_budget(&self) -> crate::types::DmSendBudget {
        self.dm_send_budget
    }

    pub fn active(&self) -> Option<&ActiveConnection> {
        self.active.as_ref()
    }

    pub(crate) fn has_active_link(&self) -> bool {
        self.active.is_some()
    }

    pub(crate) fn active_link_generation(&self) -> Option<LinkGeneration> {
        self.active.as_ref().map(ActiveConnection::generation)
    }

    pub(crate) fn active_link_mut(
        &mut self,
    ) -> Option<(LinkGeneration, &mut RadioLink<CommandTag>)> {
        self.active.as_mut().map(|a| (a.generation(), a.link_mut()))
    }

    pub(crate) fn set_active_utc_offset_secs(&mut self, offset: i32) {
        if let Some(active) = self.active.as_mut() {
            active.set_utc_offset_secs(offset);
        }
    }

    pub(crate) fn transport_link(&self) -> Option<&TransportLink> {
        match self.active.as_ref()? {
            ActiveConnection::Handshaking(tl) => Some(tl),
            ActiveConnection::Established(_) => None,
        }
    }

    pub(crate) fn transport_link_mut(&mut self) -> Option<&mut TransportLink> {
        match self.active.as_mut()? {
            ActiveConnection::Handshaking(tl) => Some(tl),
            ActiveConnection::Established(_) => None,
        }
    }

    pub fn session(&self) -> Option<&EstablishedRadioSession> {
        match self.active.as_ref()? {
            ActiveConnection::Handshaking(_) => None,
            ActiveConnection::Established(s) => Some(s),
        }
    }

    pub(crate) fn session_mut(&mut self) -> Option<&mut EstablishedRadioSession> {
        match self.active.as_mut()? {
            ActiveConnection::Handshaking(_) => None,
            ActiveConnection::Established(s) => Some(s),
        }
    }

    pub(crate) fn session_for(&self, radio_id: RadioId) -> Option<&EstablishedRadioSession> {
        self.session().filter(|s| s.radio_id == radio_id)
    }

    pub(crate) fn session_for_mut(
        &mut self,
        radio_id: RadioId,
    ) -> Option<&mut EstablishedRadioSession> {
        self.session_mut().filter(|s| s.radio_id == radio_id)
    }

    pub(crate) fn session_with_store(&self) -> Option<(&EstablishedRadioSession, &SqliteStore)> {
        Some((self.session()?, self.store.as_ref()))
    }

    pub(crate) fn session_for_with_store(
        &self,
        radio_id: RadioId,
    ) -> Option<(&EstablishedRadioSession, &SqliteStore)> {
        let (session, store) = self.session_with_store()?;
        (session.radio_id == radio_id).then_some((session, store))
    }

    pub(crate) fn session_mut_with_store(
        &mut self,
    ) -> Option<(&mut EstablishedRadioSession, &SqliteStore)> {
        match self.active.as_mut()? {
            ActiveConnection::Handshaking(_) => None,
            ActiveConnection::Established(s) => Some((s.as_mut(), self.store.as_ref())),
        }
    }

    pub(crate) fn session_for_mut_with_store(
        &mut self,
        radio_id: RadioId,
    ) -> Option<(&mut EstablishedRadioSession, &SqliteStore)> {
        let (session, store) = self.session_mut_with_store()?;
        (session.radio_id == radio_id).then_some((session, store))
    }

    pub(crate) fn channel_canonical_secret(
        &self,
        channel_id: UuidBytes,
    ) -> AppRes<Option<[u8; 16]>> {
        if let Some(secret) = self.session().and_then(|s| {
            s.rx_log
                .channel_secrets
                .get(&channel_id)
                .and_then(|bytes| <[u8; 16]>::try_from(bytes.as_slice()).ok())
        }) {
            return Ok(Some(secret));
        }
        Ok(self.store.fetch_channel_by_id(channel_id)?.and_then(|ch| {
            <[u8; 16]>::try_from(mc1_store::channel_slots::canonical_channel_secret(
                &ch.secret,
            ))
            .ok()
        }))
    }

    pub fn next_deadline(&self) -> Option<MonotonicMillis> {
        match self.active.as_ref()? {
            ActiveConnection::Handshaking(tl) => tl.link.next_deadline(),
            ActiveConnection::Established(s) => {
                let synced_or_ready = s.is_syncing_or_ready();
                let can_run_delta = s.is_ready() && s.sync.is_idle();
                [
                    s.link.next_deadline(),
                    s.sync.next_deadline(synced_or_ready),
                    s.live_discovery
                        .next_deadline(self.is_in_foreground, can_run_delta),
                    s.send_queue.next_deadline(),
                    s.remote_ops.next_deadline(),
                    s.rooms.next_deadline(self.is_in_foreground),
                    s.settings.next_deadline(),
                ]
                .into_iter()
                .flatten()
                .min()
            }
        }
    }

    pub fn step(&mut self, input: EngineInput, clock: EngineClock) -> Result<Fx, StepError> {
        self.last_clock_unix_secs = clock.unix.0;
        let mut effects = Vec::new();
        match self.dispatch_step(input, clock, &mut effects) {
            Ok(()) => Ok(effects),
            Err(error) => Err(StepError { error, effects }),
        }
    }

    fn dispatch_step(&mut self, input: EngineInput, clock: EngineClock, fx: &mut Fx) -> AppRes {
        use EngineInput as I;
        match input {
            I::SimpleRadioCommand { op_id, op } => {
                self.handle_simple_radio_command(op_id, op, clock, fx)?
            }
            I::ExecuteTrace {
                op_id,
                radio_id,
                tag,
                auth_code,
                hash_width,
                path,
                mode,
            } => self.handle_execute_trace(
                op_id, radio_id, tag, auth_code, hash_width, path, mode, clock, fx,
            )?,
            I::TransportConnected {
                endpoint,
                utc_offset_secs,
            } => {
                self.flush_pending_secret_ops();
                self.handle_transport_connected(endpoint, utc_offset_secs, clock, fx)?;
            }
            I::TransportDisconnected { generation, reason } => {
                self.handle_transport_disconnected(generation, reason, fx)?
            }
            I::InboundFrame { generation, bytes } => {
                if let Some(eff) = self
                    .active_link_mut()
                    .filter(|(g, _)| *g == generation)
                    .map(|(_, link)| link.handle_inbound_frame(&bytes, clock))
                {
                    self.drain_link_effects(eff, clock, fx)?;
                }
                self.maybe_query_allowed_repeat_freq(clock, fx)?;
            }
            I::WriteCompleted {
                generation,
                write_id,
                outcome,
            } => {
                if let Some(eff) = self
                    .active_link_mut()
                    .filter(|(g, _)| *g == generation)
                    .map(|(_, link)| {
                        link.handle_write_completed(write_id, outcome.to_write_result(), clock)
                    })
                {
                    self.drain_link_effects(eff, clock, fx)?;
                }
            }
            I::Tick => self.handle_tick(clock, fx)?,
            I::AppDidEnterBackground => {
                self.is_in_foreground = false;
                self.with_sq(clock, fx, |this, cx| {
                    this.stop_active_keep_alive_into(cx);
                    Ok(())
                })?;
                fx.push(EngineEffect::Transport(
                    crate::types::TransportDirective::PrepareForBackground,
                ));
            }
            I::AppWillEnterForeground { utc_offset_secs } => {
                self.is_in_foreground = true;
                self.flush_pending_secret_ops();
                self.handle_foreground_sync_resume(utc_offset_secs, clock, fx)?;
                if let Some(mid) = self.session().and_then(|s| {
                    (s.is_ready() && s.rooms.keep_alive.is_none())
                        .then_some(s.rooms.active_room_membership)
                        .flatten()
                }) {
                    self.with_sq(clock, fx, |this, cx| {
                        this.activate_room_keep_alive_into(mid, cx)
                    })?;
                }
            }
            I::DisconnectRequested { fail_pending_acks } => self.teardown_active_connection(
                true,
                fail_pending_acks,
                Some(LinkDropReason::LocalDisconnect),
                fx,
            )?,
            I::ImportIdentityKey { private_key } => {
                self.handle_import_identity_key(private_key, clock, fx)?
            }
            I::TriggerFullSync { force_full_sync } => {
                self.handle_trigger_full_sync(force_full_sync, clock, fx)?
            }
            I::SetActiveConversation {
                contact_id,
                channel_id,
            } => {
                if let Some(s) = self.session_mut() {
                    s.sync.active_conversation_contact = contact_id;
                    s.sync.active_conversation_channel = channel_id;
                }
            }
            I::SetTextRulesPreference(pref) => {
                self.text_rules_preference =
                    pref.map(mc1_store::store::TextRulesPreference::normalized);
            }
            I::RefreshBlockedNames => self.handle_refresh_blocked_names()?,
            I::UpdateKnownRegions { regions } => self.handle_update_known_regions(regions, fx)?,
            I::EnqueueDirectMessage {
                message_id,
                contact_id,
                text,
                text_type,
                reply_to_id,
                is_resend,
                is_single_attempt,
            } => {
                self.handle_dm_stage_request(
                    crate::send_queue::DmStageRequest {
                        message_id,
                        contact_id,
                        is_resend,
                        is_single_attempt,
                        mode: crate::send_queue::DmStageMode::Enqueue {
                            text,
                            text_type,
                            reply_to_id,
                        },
                    },
                    clock,
                    fx,
                )?;
            }
            I::StageDirectMessageRetry {
                message_id,
                contact_id,
                is_resend,
                is_single_attempt,
                refreshed_text,
            } => {
                self.handle_dm_stage_request(
                    crate::send_queue::DmStageRequest {
                        message_id,
                        contact_id,
                        is_resend,
                        is_single_attempt,
                        mode: crate::send_queue::DmStageMode::Retry { refreshed_text },
                    },
                    clock,
                    fx,
                )?;
            }
            I::EnqueueChannelMessage {
                message_id,
                channel_id,
                text,
                text_type,
                is_resend,
                force_group_text,
            } => {
                self.handle_enqueue_channel_message(
                    crate::send_queue::EnqueueChannelMessageRequest {
                        message_id,
                        channel_id,
                        text,
                        text_type,
                        is_resend,
                        force_group_text,
                    },
                    clock,
                    fx,
                )?;
            }
            I::EnqueueChannelDatagram {
                message_id,
                channel_id,
                payload_kind,
                media_blob,
                is_resend,
            } => {
                self.handle_enqueue_channel_datagram(
                    crate::send_queue::EnqueueChannelDatagramRequest {
                        message_id,
                        channel_id,
                        payload_kind,
                        media_blob,
                        is_resend,
                    },
                    clock,
                    fx,
                )?;
            }
            I::EnqueueReaction {
                reaction_id,
                target_message_id,
                emoji,
                contact_id,
                channel_id,
                sender_name,
            } => {
                self.handle_enqueue_reaction(
                    reaction_id,
                    target_message_id,
                    emoji,
                    contact_id,
                    channel_id,
                    sender_name,
                    clock,
                    fx,
                )?;
            }
            I::RetryReaction { reaction_id } => {
                self.handle_retry_reaction(reaction_id, clock, fx)?;
            }
            I::DeleteReaction { reaction_id } => {
                self.handle_delete_reaction(reaction_id, clock, fx)?;
            }
            I::BeginRadioErase {
                radio_id,
                is_factory_reset,
            } => self.handle_begin_radio_erase(radio_id, is_factory_reset, clock, fx)?,
            I::PairingRemoved { radio_id, outcome } => {
                self.handle_pairing_removed(radio_id, outcome, clock, fx)?
            }
            I::ResumePendingRadioErases { pairing_ready } => {
                self.handle_resume_pending_radio_erases(pairing_ready, fx)?
            }
            I::BackupImportCommitted => {
                self.clear_all_runtime_caches();
            }
            I::ProtectedDataWillBecomeUnavailable => self.handle_device_locked(clock, fx)?,
            I::ProtectedDataDidBecomeAvailable => self.flush_pending_secret_ops(),
            I::SetRemoteFloodFallbackEnabled(enabled) => {
                self.remote_flood_fallback_enabled = enabled
            }
            I::SetDmSendBudget {
                direct_attempts,
                flood_attempts,
            } => {
                self.dm_send_budget =
                    crate::types::DmSendBudget::clamped(direct_attempts, flood_attempts);
            }
            I::LoginRemoteNode {
                op_id,
                public_key,
                role,
                name,
                password,
                password_persistence,
                require_admin,
                priority,
                use_flood_override,
            } => {
                self.handle_remote_login(
                    RemoteLoginRequest {
                        op_id,
                        target: RemoteLoginTarget::AdminPublicKey {
                            public_key,
                            role,
                            name,
                            require_admin,
                            priority,
                        },
                        password,
                        persistence: password_persistence,
                        use_flood_override,
                    },
                    clock,
                    fx,
                )?;
            }
            I::ConnectSensor {
                op_id,
                contact_id,
                password,
                password_persistence,
                require_admin,
                use_flood_override,
            } => {
                self.handle_remote_login(
                    RemoteLoginRequest {
                        op_id,
                        target: RemoteLoginTarget::SensorContact {
                            contact_id,
                            require_admin,
                        },
                        password,
                        persistence: password_persistence,
                        use_flood_override,
                    },
                    clock,
                    fx,
                )?;
            }
            I::LogoutRemoteNode { target_id } => {
                self.handle_logout_remote_node(target_id, clock, fx)?
            }
            I::RemoveRemoteAdminTarget { target_id } => {
                self.handle_remove_remote_admin_target(target_id, clock, fx)?
            }
            I::SendRemoteCliCommand {
                op_id,
                target_id,
                command,
                timeout_ms,
                accepts_any_response,
            } => {
                self.handle_send_remote_cli_command(
                    op_id,
                    target_id,
                    command,
                    timeout_ms,
                    accepts_any_response,
                    clock,
                    fx,
                )?;
            }
            I::SendContactCliCommand {
                op_id,
                contact_id,
                command,
                timeout_ms,
            } => self.handle_send_contact_cli_command(
                op_id, contact_id, command, timeout_ms, clock, fx,
            )?,
            I::ExecuteRemoteCli {
                op_id,
                target_id,
                operation,
            } => self.handle_execute_remote_cli(op_id, target_id, operation, clock, fx)?,
            I::BinaryQuery {
                op_id,
                public_key,
                request,
                allow_flood_fallback,
            } => self.handle_binary_query_request(
                op_id,
                public_key,
                request,
                allow_flood_fallback,
                clock,
                fx,
            )?,
            I::FetchAllRemoteNeighbours {
                op_id,
                public_key,
                order_by,
                pubkey_prefix_length,
                priority,
                allow_flood_fallback,
            } => {
                self.handle_fetch_all_remote_neighbours(
                    op_id,
                    public_key,
                    order_by,
                    pubkey_prefix_length,
                    priority,
                    allow_flood_fallback,
                    clock,
                    fx,
                )?;
            }
            I::DiscoverContactPath {
                op_id,
                contact_id,
                priority,
            } => self.handle_discover_contact_path(op_id, contact_id, priority, clock, fx)?,
            I::ContactMutation {
                op_id,
                contact_id,
                action,
            } => self.handle_contact_mutation(op_id, contact_id, action, clock, fx)?,
            I::JoinRoom {
                op_id,
                contact_id,
                password,
                password_persistence,
                use_flood_override,
            } => self.handle_remote_login(
                RemoteLoginRequest {
                    op_id,
                    target: RemoteLoginTarget::JoinRoomContact { contact_id },
                    password,
                    persistence: password_persistence,
                    use_flood_override,
                },
                clock,
                fx,
            )?,
            I::ReconnectRoom {
                op_id,
                room_membership_id,
                use_flood_override,
            } => self.handle_remote_login(
                RemoteLoginRequest {
                    op_id,
                    target: RemoteLoginTarget::ReconnectRoomMembership { room_membership_id },
                    password: LoginPasswordSource::StoredOrEmpty,
                    persistence: LoginPasswordPersistence::PreserveStored,
                    use_flood_override,
                },
                clock,
                fx,
            )?,
            I::LeaveRoom {
                op_id,
                room_membership_id,
            } => self.handle_leave_room(op_id, room_membership_id, clock, fx)?,
            I::SendRoomMessage {
                op_id,
                room_membership_id,
                message_id,
                text,
            } => self.stage_room_post(
                op_id,
                message_id,
                Some((room_membership_id, text)),
                clock,
                fx,
            )?,
            I::RetryRoomMessage { op_id, message_id } => {
                self.stage_room_post(op_id, message_id, None, clock, fx)?
            }
            I::SetActiveRoomMembership { room_membership_id } => {
                self.handle_set_active_room_membership(room_membership_id, clock, fx)?
            }
            I::RefreshRoomMessages {
                op_id,
                room_membership_id,
            } => self.handle_refresh_room_messages(op_id, room_membership_id, clock, fx)?,
            I::ClearWatchlistFailure {
                radio_id,
                contact_id,
            } => self.clear_watchlist_failure(radio_id, contact_id, fx)?,
            I::StartWatchlistRefresh { scope } => {
                self.handle_start_watchlist_refresh(scope, clock, fx)?
            }
            I::CancelWatchlistRefresh => self.handle_cancel_watchlist_refresh(clock, fx)?,
            I::Settings { op_id, command } => {
                self.handle_settings_command(op_id, command, clock, fx)?
            }
            I::ExportNodeConfig { op_id, sections } => {
                self.handle_export_node_config(op_id, sections, clock, fx)?
            }
            I::PreviewNodeConfigImport {
                op_id,
                config,
                sections,
            } => self.handle_preview_node_config_import(op_id, *config, sections, fx)?,
            I::ImportNodeConfig {
                op_id,
                config,
                sections,
            } => self.handle_import_node_config(op_id, *config, sections, clock, fx)?,
            I::DiscoverRegions {
                op_id,
                known_regions,
                tag,
            } => self.handle_discover_regions(op_id, known_regions, tag, clock, fx)?,
            I::CancelRegionDiscovery => self.handle_cancel_region_discovery(clock, fx)?,
            I::SetChannel {
                op_id,
                channel_index,
                name,
                secret,
            } => {
                self.handle_channel_write(op_id, channel_index, Some((name, secret)), clock, fx)?
            }
            I::ClearChannel {
                op_id,
                channel_index,
            } => self.handle_channel_write(op_id, channel_index, None, clock, fx)?,
            I::DeleteChannel {
                op_id,
                radio_id,
                channel_id,
            } => self.handle_delete_channel(op_id, radio_id, channel_id, clock, fx)?,
            I::AddContact { op_id, contact } => {
                self.handle_add_contact(op_id, *contact, clock, fx)?
            }
            I::CancelEngineOp { op_id } => self.handle_cancel_engine_op(op_id, clock, fx)?,
        }
        Ok(())
    }

    fn handle_transport_disconnected(
        &mut self,
        generation: LinkGeneration,
        reason: LinkDropReason,
        fx: &mut Fx,
    ) -> AppRes {
        if self.active_link_generation() != Some(generation) {
            return Ok(());
        }
        self.teardown_active_connection_inner(true, false, false, Some(reason), fx)
    }

    fn handle_tick(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        let link_due = self
            .active
            .as_ref()
            .and_then(|a| a.link().next_deadline())
            .is_some_and(|deadline| clock.monotonic >= deadline);
        if link_due {
            let link_effects = if let Some((_, link)) = self.active_link_mut() {
                link.handle_deadline_elapsed(clock)
            } else {
                Vec::new()
            };
            self.drain_link_effects(link_effects, clock, fx)?;
        }

        if self.session().is_some() {
            self.fire_due_sync_timers(clock, fx)?;
            self.fire_due_live_discovery_timers(clock, fx)?;
            self.fire_due_send_queue_timers(clock, fx)?;
            self.fire_due_remote_ops_timers(clock, fx)?;
            self.fire_due_room_timers(clock, fx)?;
            self.fire_due_settings_timers(clock, fx)?;
        }
        Ok(())
    }

    pub(crate) fn disconnect_remote_admin_targets_for_radio(&mut self, radio_id: RadioId) {
        self.connected_remote_admin_targets.remove(&radio_id);
    }

    pub(crate) fn teardown_active_connection(
        &mut self,
        request_transport_close: bool,
        fail_pending_acks: bool,
        reason: Option<LinkDropReason>,
        fx: &mut Fx,
    ) -> AppRes {
        self.teardown_active_connection_inner(
            false,
            request_transport_close,
            fail_pending_acks,
            reason,
            fx,
        )
    }

    pub(crate) fn teardown_active_connection_inner(
        &mut self,
        disconnect_link: bool,
        request_transport_close: bool,
        fail_pending_acks: bool,
        reason: Option<LinkDropReason>,
        fx: &mut Fx,
    ) -> AppRes {
        if matches!(self.active, Some(ActiveConnection::Handshaking(_))) {
            let Some(ActiveConnection::Handshaking(mut tl)) = self.active.take() else {
                return Ok(());
            };
            let generation = tl.generation;
            if disconnect_link {
                let ((), cancels) = tl.link.on_transport_disconnected_observing(|_| ());
                for write_id in cancels {
                    fx.push(EngineEffect::Transport(
                        crate::types::TransportDirective::CancelWrite {
                            generation,
                            write_id,
                        },
                    ));
                }
            }
            drop(tl);
            if request_transport_close {
                fx.push(EngineEffect::Transport(
                    crate::types::TransportDirective::TransportClose { generation },
                ));
            }
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ConnectionStateChanged(
                    EngineConnectionState::Disconnected {
                        generation: Some(generation),
                        reason,
                    },
                ),
            ));
            return Ok(());
        }

        let (settings_op_dispatched, factory_reset_dispatched) =
            if let Some(session) = self.session_mut() {
                let settings_handle = session.settings.active.as_ref().map(|op| op.handle);
                let factory_handle = session.awaiting_factory_reset.map(|(_, h)| h);
                if disconnect_link {
                    let generation = session.generation;
                    let (dispatched, cancels) =
                        session.link.on_transport_disconnected_observing(|link| {
                            (
                                settings_handle.is_some_and(|h| link.is_handle_dispatched(h)),
                                factory_handle.is_some_and(|h| link.is_handle_dispatched(h)),
                            )
                        });
                    for write_id in cancels {
                        fx.push(EngineEffect::Transport(
                            crate::types::TransportDirective::CancelWrite {
                                generation,
                                write_id,
                            },
                        ));
                    }
                    dispatched
                } else {
                    (
                        settings_handle.is_some_and(|h| session.link.is_handle_dispatched(h)),
                        factory_handle.is_some_and(|h| session.link.is_handle_dispatched(h)),
                    )
                }
            } else {
                (false, false)
            };
        self.teardown_settings_on_disconnect(settings_op_dispatched, fx);
        let (disconnected_radio_id, failed_retry_room_messages) =
            self.teardown_remote_ops(OpError::NotConnected, None, fx)?;
        self.end_sync_activity_once(fx);

        let Some(ActiveConnection::Established(session)) = self.active.take() else {
            return Ok(());
        };

        let mut cancel_unsubmitted_factory_reset = None;
        let rid = session.radio_id;
        if let Some((bluetooth_address, _)) = session.awaiting_factory_reset {
            if factory_reset_dispatched {
                fx.push(EngineEffect::Transport(
                    crate::types::TransportDirective::RemovePairing {
                        radio_id: rid,
                        bluetooth_address,
                    },
                ));
            } else {
                cancel_unsubmitted_factory_reset = Some(rid);
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::RadioEraseDeferred { radio_id: rid },
                ));
            }
        }
        let tracked_acks = if fail_pending_acks {
            session.send_queue.tracked_acks()
        } else {
            Vec::new()
        };
        let in_flight_reactions = if fail_pending_acks {
            session.send_queue.in_flight_reactions()
        } else {
            Vec::new()
        };
        let generation = session.generation;
        drop(session);

        if request_transport_close {
            fx.push(EngineEffect::Transport(
                crate::types::TransportDirective::TransportClose { generation },
            ));
        }
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected {
                generation: Some(generation),
                reason,
            }),
        ));
        for message_id in failed_retry_room_messages {
            let _ = self.store.update_room_message_status(
                message_id,
                mc1_store::backup::dto::BroadcastDeliveryStatus::Failed,
                None,
                None,
            );
        }
        if let Some(rid) = disconnected_radio_id {
            self.disconnect_remote_admin_targets_for_radio(rid);
        }
        if !tracked_acks.is_empty() {
            self.fail_all_tracked_acks(tracked_acks, fx)?;
        }
        if !in_flight_reactions.is_empty() {
            self.fail_all_in_flight_reactions(in_flight_reactions, fx)?;
        }
        if let Some(rid) = cancel_unsubmitted_factory_reset {
            self.store.cancel_radio_erase(rid.0)?;
        }
        Ok(())
    }
}
