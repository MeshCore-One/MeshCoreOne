use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::local_radio_ops::LocalRadioOp;
use crate::radio_link::{CommandHandle, CommandOutput};
use crate::secret_store::RemoteOpId;
use crate::settings::{scaled_latitude_e6, scaled_longitude_e6};
use crate::types::{DirtyScopes, EngineClock, EngineEffect, FieldPatch};
use crate::watchlist::is_watchlist_eligible;
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::StorageError;
use mc1_store::backup::dto::ContactDto;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::BlockTransition;
use mc1_store::store::contacts::ContactLocalFieldsPatch;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{Command, ContactFlags, FLOOD_PATH_LEN_SENTINEL, MeshContact};
use std::collections::BTreeSet;

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct ContactOcvConfig {
    pub preset: Option<String>,
    pub custom_array: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct ContactLocalFieldsUpdate {
    pub nickname: FieldPatch<String>,
    pub is_blocked: Option<bool>,
    pub is_favorite: Option<bool>,
    pub clear_remote_cli: bool,
    pub is_pinned: Option<bool>,
    pub is_muted: Option<bool>,
    pub ocv: FieldPatch<ContactOcvConfig>,
}

impl ContactLocalFieldsUpdate {
    pub fn as_store_patch(&self) -> ContactLocalFieldsPatch<'_> {
        let ocv = match &self.ocv {
            FieldPatch::Unchanged => None,
            FieldPatch::Clear => Some((None, None)),
            FieldPatch::Set(cfg) => Some((cfg.preset.as_deref(), cfg.custom_array.as_deref())),
        };
        ContactLocalFieldsPatch {
            nickname: self.nickname.clone().into(),
            is_blocked: self.is_blocked,
            is_favorite: self.is_favorite,
            clear_remote_cli: self.clear_remote_cli,
            is_pinned: self.is_pinned,
            is_muted: self.is_muted,
            ocv,
        }
    }
}

pub(crate) fn contact_dto_to_mesh_contact(
    dto: &ContactDto,
    out_path_length: u8,
    out_path: Vec<u8>,
    flags: u8,
    last_modified_secs: u32,
) -> Option<MeshContact> {
    Some(MeshContact {
        public_key: dto.public_key.as_slice().try_into().ok()?,
        contact_type: dto.node_type.to_wire(),
        flags: ContactFlags(flags),
        out_path: meshcore::MeshPath::from_wire_lossy(out_path_length, &out_path),
        advertised_name: dto.name.clone(),
        last_advertisement_secs: dto.last_advert_timestamp,
        latitude_e6: scaled_latitude_e6(dto.latitude)?,
        longitude_e6: scaled_longitude_e6(dto.longitude)?,
        last_modified_secs,
    })
}

const TELEMETRY_PERMISSION_MASK: u8 = ContactFlags::TELEMETRY_BASE.0
    + ContactFlags::TELEMETRY_LOCATION.0
    + ContactFlags::TELEMETRY_ENVIRONMENT.0;

fn flags_with_bit(flags: u8, bit: u8, enabled: bool) -> u8 {
    if enabled { flags | bit } else { flags & !bit }
}

fn telemetry_permission_bits(base: bool, location: bool, env: bool) -> u8 {
    (u8::from(base) * ContactFlags::TELEMETRY_BASE.0)
        | (u8::from(location) * ContactFlags::TELEMETRY_LOCATION.0)
        | (u8::from(env) * ContactFlags::TELEMETRY_ENVIRONMENT.0)
}

pub(crate) fn emit_cm_done(
    fx: &mut Fx,
    op_id: RemoteOpId,
    contact_id: UuidBytes,
    result: Result<(), OpError>,
) -> AppRes {
    fx.push(EngineEffect::Op(
        crate::types::OpCompletion::ContactMutationCompleted {
            op_id,
            contact_id,
            result,
        },
    ));
    Ok(())
}

pub(crate) struct ContactMutationOp {
    pub(crate) radio_id: RadioId,
    pub(crate) public_key: PublicKey,
    pub(crate) contact_id: UuidBytes,
    pub(crate) stage: ContactMutationStage,
    pub(crate) action: ContactMutationAction,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum ContactMutationStage {
    Queued { seq: u64 },
    PreReading,
    Writing,
}

const QUEUED_MUTATION_HANDLE: CommandHandle = CommandHandle(0);

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ContactMutationAction {
    SetPath {
        out_path_length: u8,
        out_path: Vec<u8>,
    },
    ResetPath,
    SetFavorite {
        is_favorite: bool,
    },
    SetWatchlistWrite {
        is_member: bool,
    },
    SetTelemetryPermissions {
        share_location: bool,
        share_environment: bool,
        share_base: bool,
    },
    SetRemoteCliAllowed {
        allowed: bool,
    },
    SetBlocked {
        is_blocked: bool,
    },
    RemoveContact,
}

fn apply_action_to_live_contact(live: &mut MeshContact, action: &ContactMutationAction) {
    use ContactMutationAction as A;
    match action {
        A::SetPath {
            out_path_length,
            out_path,
        } => {
            live.out_path = meshcore::MeshPath::from_wire_lossy(*out_path_length, out_path);
        }
        A::SetFavorite { is_favorite } => {
            live.flags = ContactFlags(flags_with_bit(
                live.flags.0,
                ContactFlags::FAVORITE.0,
                *is_favorite,
            ));
        }
        A::SetWatchlistWrite { .. } => {
            live.flags = ContactFlags(flags_with_bit(live.flags.0, ContactFlags::FAVORITE.0, true));
        }
        A::SetTelemetryPermissions {
            share_location,
            share_environment,
            share_base,
        } => {
            live.flags = ContactFlags(
                (live.flags.0 & !TELEMETRY_PERMISSION_MASK)
                    | telemetry_permission_bits(*share_base, *share_location, *share_environment),
            );
        }
        A::SetRemoteCliAllowed { allowed } => {
            live.flags = ContactFlags(flags_with_bit(
                live.flags.0,
                ContactFlags::REMOTE_CLI_ALLOWED.0,
                *allowed,
            ));
        }
        A::SetBlocked { is_blocked: true } => {
            live.flags = ContactFlags(flags_with_bit(
                live.flags.0,
                ContactFlags::REMOTE_CLI_ALLOWED.0,
                false,
            ));
        }
        A::ResetPath | A::RemoveContact | A::SetBlocked { is_blocked: false } => {}
    }
}

impl AppEngine {
    /// Best-effort fire-and-forget radio `CMD_REMOVE_CONTACT` submission for contacts removed
    /// atomically from SQLite when `radio_id` is the active non-retiring session.
    pub fn queue_best_effort_radio_contact_removals(
        &mut self,
        radio_id: RadioId,
        public_keys: &[[u8; 32]],
        clock: EngineClock,
    ) -> AppRes<(u32, Vec<EngineEffect>)> {
        if public_keys.is_empty() || !self.session_for(radio_id).is_some_and(|s| !s.is_retiring()) {
            return Ok((0, Vec::new()));
        }
        let mut lq = crate::error::Lq::new();
        let mut fx = Vec::new();
        let mut queued = 0u32;
        for &public_key in public_keys {
            if self
                .enqueue_command_into(
                    CommandTag::FireAndForget(Some("batch remove contact")),
                    Command::RemoveContact { public_key },
                    clock,
                    &mut lq,
                )
                .is_ok()
            {
                queued = queued.saturating_add(1);
            }
        }
        self.drain_link_effects(lq.into_iter().collect(), clock, &mut fx)?;
        Ok((queued, fx))
    }

    pub(crate) fn persist_contact_route_and_notify(
        &self,
        radio_id: RadioId,
        public_key: PublicKey,
        out_path_length: u8,
        out_path: &[u8],
        fx: &mut Fx,
    ) -> AppRes {
        if let Some(c) =
            self.store
                .update_contact_route(radio_id.0, &public_key.0, out_path_length, out_path)?
        {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::RoutingChanged { contact_id: c.id },
            ));
        }
        Ok(())
    }

    pub(crate) fn mirror_flood_route_locally(
        &self,
        radio_id: RadioId,
        public_key: PublicKey,
        fx: &mut Fx,
    ) -> AppRes {
        self.persist_contact_route_and_notify(
            radio_id,
            public_key,
            FLOOD_PATH_LEN_SENTINEL,
            &[],
            fx,
        )
    }

    pub(crate) fn handle_contact_mutation(
        &mut self,
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        action: ContactMutationAction,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        use {ContactMutationAction as A, OpError as E};
        let (radio_id, contact) = match self.require_active_contact(contact_id) {
            Ok(pair) => pair,
            Err(e) => {
                return e.handle(|err| {
                    let _ = emit_cm_done(fx, op_id, contact_id, Err(err));
                });
            }
        };
        if self
            .session_for(radio_id)
            .is_some_and(|s| s.sync.is_contact_sync_in_flight())
            || self.has_active_op(op_id)
        {
            return emit_cm_done(fx, op_id, contact_id, Err(E::Busy));
        }
        let Ok(pk_bytes) = <[u8; 32]>::try_from(contact.public_key.as_slice()) else {
            return emit_cm_done(fx, op_id, contact_id, Err(E::ContactNotFound));
        };
        let public_key = PublicKey(pk_bytes);
        let is_vcontact = self.is_virtual_local_cli_contact(&contact, &pk_bytes);
        if matches!(
            action,
            A::SetWatchlistWrite { is_member: true }
                | A::RemoveContact
                | A::SetBlocked { is_blocked: true }
        ) && is_vcontact
        {
            return emit_cm_done(fx, op_id, contact_id, Err(E::VirtualLocalCliNotAllowed));
        }
        if let Some(s) = self.session_for_mut(radio_id) {
            let mut has_same_contact_op = false;
            let mut max_seq = 0u64;
            for (_, op) in s.settings.local_ops.values() {
                if let LocalRadioOp::ContactMutation(m) = op {
                    if m.contact_id == contact_id || m.public_key == public_key {
                        has_same_contact_op = true;
                    }
                    if let ContactMutationStage::Queued { seq } = m.stage {
                        max_seq = max_seq.max(seq);
                    }
                }
            }
            if has_same_contact_op {
                s.settings.local_ops.insert(
                    op_id,
                    (
                        QUEUED_MUTATION_HANDLE,
                        LocalRadioOp::ContactMutation(Box::new(ContactMutationOp {
                            radio_id,
                            public_key,
                            contact_id,
                            stage: ContactMutationStage::Queued {
                                seq: max_seq.saturating_add(1),
                            },
                            action,
                        })),
                    ),
                );
                return Ok(());
            }
        }
        self.with_sq(clock, fx, |this, cx| {
            this.dispatch_contact_mutation_now(op_id, radio_id, contact, public_key, action, cx)
        })
    }

    fn dispatch_contact_mutation_now(
        &mut self,
        op_id: RemoteOpId,
        radio_id: RadioId,
        contact: ContactDto,
        public_key: PublicKey,
        action: ContactMutationAction,
        cx: &mut Cx,
    ) -> AppRes {
        use {ContactMutationAction as A, OpError as E};
        let contact_id = contact.id;
        let pk_bytes = public_key.0;
        if matches!(action, A::SetFavorite { is_favorite: false }) && contact.is_my_node {
            return emit_cm_done(
                cx.fx,
                op_id,
                contact_id,
                Err(E::RemoveFromWatchlistBeforeUnfavorite),
            );
        }
        if let A::SetWatchlistWrite { is_member } = action {
            if !is_member {
                self.store
                    .update_watchlist_membership(contact_id, radio_id.0, false)?;
                self.cancel_watchlist_for_contacts_into(radio_id, &[contact_id], cx)?;
                return emit_cm_done(cx.fx, op_id, contact_id, Ok(()));
            }
            let self_pk = self.session_for(radio_id).map(|s| s.public_key);
            if !is_watchlist_eligible(&contact, self_pk.as_ref().map(|pk| pk.0.as_slice())) {
                return emit_cm_done(cx.fx, op_id, contact_id, Err(E::InvalidResponse));
            }
        }
        if let A::SetBlocked { is_blocked } = action
            && (!is_blocked || (contact.flags & ContactFlags::REMOTE_CLI_ALLOWED.0) == 0)
        {
            let res =
                self.commit_contact_blocked_locally(radio_id, contact_id, is_blocked, cx.fx)?;
            return emit_cm_done(cx.fx, op_id, contact_id, res);
        }
        let (stage, cmd) = match action {
            A::ResetPath => (
                ContactMutationStage::Writing,
                Command::ResetPath {
                    public_key: pk_bytes,
                },
            ),
            A::RemoveContact => (
                ContactMutationStage::Writing,
                Command::RemoveContact {
                    public_key: pk_bytes,
                },
            ),
            _ => (
                ContactMutationStage::PreReading,
                Command::GetContactByKey {
                    public_key: pk_bytes,
                },
            ),
        };
        self.enqueue_contact_mutation_step(
            op_id,
            ContactMutationOp {
                radio_id,
                public_key,
                contact_id,
                stage,
                action,
            },
            cmd,
            cx,
        );
        Ok(())
    }

    pub(crate) fn promote_queued_contact_mutations(&mut self, cx: &mut Cx) -> AppRes {
        loop {
            let next_op_id = self.session().and_then(|s| {
                let mut active_ids = BTreeSet::new();
                let mut active_pks = BTreeSet::new();
                for (_, op) in s.settings.local_ops.values() {
                    if let LocalRadioOp::ContactMutation(m) = op
                        && !matches!(m.stage, ContactMutationStage::Queued { .. })
                    {
                        active_ids.insert(m.contact_id);
                        active_pks.insert(m.public_key);
                    }
                }
                s.settings
                    .local_ops
                    .iter()
                    .filter_map(|(&op_id, (_, op))| match op {
                        LocalRadioOp::ContactMutation(m) => match m.stage {
                            ContactMutationStage::Queued { seq }
                                if !active_ids.contains(&m.contact_id)
                                    && !active_pks.contains(&m.public_key) =>
                            {
                                Some((seq, op_id))
                            }
                            _ => None,
                        },
                        _ => None,
                    })
                    .min_by_key(|&(seq, _)| seq)
                    .map(|(_, op_id)| op_id)
            });
            let Some(op_id) = next_op_id else {
                return Ok(());
            };
            let Some(op) =
                self.session_mut()
                    .and_then(|s| match s.settings.local_ops.remove(&op_id)? {
                        (_, LocalRadioOp::ContactMutation(m)) => Some(*m),
                        (handle, other) => {
                            s.settings.local_ops.insert(op_id, (handle, other));
                            None
                        }
                    })
            else {
                return Ok(());
            };
            let Some(contact) = self
                .store
                .fetch_contact_without_avatar_by_id(op.contact_id)?
                .filter(|c| c.radio_id == op.radio_id.0)
            else {
                emit_cm_done(cx.fx, op_id, op.contact_id, Err(OpError::ContactNotFound))?;
                continue;
            };
            self.dispatch_contact_mutation_now(
                op_id,
                op.radio_id,
                contact,
                op.public_key,
                op.action,
                cx,
            )?;
        }
    }

    pub(crate) fn on_contact_mutation_finished(
        &mut self,
        op_id: RemoteOpId,
        mut m: ContactMutationOp,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        use {ContactMutationAction as A, ContactMutationStage as S, OpError as E};
        let (radio_id, public_key, cid) = (m.radio_id, m.public_key, m.contact_id);
        let result = match (m.stage, out) {
            (S::PreReading, Ok(CommandOutput::Contact(Some(mut live)))) => {
                apply_action_to_live_contact(&mut live, &m.action);
                m.stage = S::Writing;
                self.enqueue_contact_mutation_step(op_id, m, Command::UpdateContact(live), cx);
                return Ok(());
            }
            (S::PreReading, Ok(CommandOutput::Contact(None)))
                if matches!(m.action, A::SetBlocked { is_blocked: true }) =>
            {
                self.commit_contact_blocked_locally(radio_id, cid, true, cx.fx)?
            }
            (S::PreReading, Ok(CommandOutput::Contact(None))) => Err(E::ContactNotFound),
            (S::PreReading, Ok(_)) => Err(E::InvalidResponse),
            (S::Writing, Ok(_)) => match m.action {
                A::SetPath {
                    out_path_length,
                    out_path,
                } => {
                    self.persist_contact_route_and_notify(
                        radio_id,
                        public_key,
                        out_path_length,
                        &out_path,
                        cx.fx,
                    )?;
                    Ok(())
                }
                A::ResetPath => {
                    self.mirror_flood_route_locally(radio_id, public_key, cx.fx)?;
                    Ok(())
                }
                A::SetFavorite { is_favorite } => {
                    self.store.update_contact_favorite(cid, is_favorite)?;
                    Ok(())
                }
                A::SetWatchlistWrite { .. } => {
                    self.store.update_contact_favorite(cid, true)?;
                    match self
                        .store
                        .update_watchlist_membership(cid, radio_id.0, true)
                    {
                        Ok(_) => Ok(()),
                        Err(StorageError::VirtualLocalCliNotAllowed) => {
                            Err(E::VirtualLocalCliNotAllowed)
                        }
                        Err(err) => return Err(AppEngineError::Storage(err)),
                    }
                }
                A::SetTelemetryPermissions {
                    share_location,
                    share_environment,
                    share_base,
                } => {
                    let bits =
                        telemetry_permission_bits(share_base, share_location, share_environment);
                    self.store
                        .update_contact_telemetry_permissions(cid, ContactFlags(bits))?;
                    Ok(())
                }
                A::SetRemoteCliAllowed { allowed } => {
                    self.store
                        .update_contact_remote_cli_permission(cid, allowed)?;
                    Ok(())
                }
                A::SetBlocked { is_blocked } => {
                    self.commit_contact_blocked_locally(radio_id, cid, is_blocked, cx.fx)?
                }
                A::RemoveContact => {
                    self.finish_remove_contact_locally(radio_id, public_key, cid, cx)?
                }
            },
            (S::Writing, Err(SessionError::DeviceError { code }))
                if matches!(m.action, A::RemoveContact)
                    && code == meshcore::ErrorCode::NotFound.as_byte() =>
            {
                self.finish_remove_contact_locally(radio_id, public_key, cid, cx)?
            }
            (S::Queued { .. }, _) => Err(E::Cancelled),
            (_, Err(SessionError::DeviceError { code }))
                if code == meshcore::ErrorCode::TableFull.as_byte() =>
            {
                Err(E::RadioContactsFull)
            }
            (_, Err(err)) => Err(E::from_session_error(err)),
        };
        emit_cm_done(cx.fx, op_id, cid, result)?;
        self.promote_queued_contact_mutations(cx)?;
        self.resume_live_delta_sync_after_contact_mutation(cx)
    }

    pub(crate) fn is_virtual_local_cli_contact(
        &self,
        contact: &ContactDto,
        pk_bytes: &[u8; 32],
    ) -> bool {
        contact.is_virtual_local_cli
            || self
                .session()
                .and_then(|s| zc_vcontact_public_key(&s.public_key.0))
                .is_some_and(|vk| vk == *pk_bytes)
    }

    fn commit_contact_blocked_locally(
        &mut self,
        radio_id: RadioId,
        contact_id: UuidBytes,
        is_blocked: bool,
        fx: &mut Fx,
    ) -> Result<Result<(), OpError>, AppEngineError> {
        let update = ContactLocalFieldsUpdate {
            is_blocked: Some(is_blocked),
            clear_remote_cli: is_blocked,
            ..Default::default()
        };
        match self
            .store
            .update_contact_local_fields(contact_id, update.as_store_patch())
        {
            Ok(commit) => {
                if commit.block_transition != BlockTransition::None {
                    self.load_and_sweep_blocked_names(radio_id)?;
                }
                fx.push(EngineEffect::Dirty(
                    DirtyScopes::CONTACTS | DirtyScopes::MESSAGES,
                ));
                Ok(Ok(()))
            }
            Err(StorageError::VirtualLocalCliNotAllowed) => {
                Ok(Err(OpError::VirtualLocalCliNotAllowed))
            }
            Err(StorageError::ContactNotFound) => Ok(Err(OpError::ContactNotFound)),
            Err(err) => Err(AppEngineError::Storage(err)),
        }
    }

    fn finish_remove_contact_locally(
        &mut self,
        radio_id: RadioId,
        public_key: PublicKey,
        cid: UuidBytes,
        cx: &mut Cx,
    ) -> Result<Result<(), OpError>, AppEngineError> {
        let (_, was_blocked) = match self.store.delete_contact_returning_flags(cid) {
            Ok(flags) => flags,
            Err(StorageError::VirtualLocalCliNotAllowed) => {
                return Ok(Err(OpError::VirtualLocalCliNotAllowed));
            }
            Err(err) => return Err(AppEngineError::Storage(err)),
        };
        if was_blocked {
            self.load_and_sweep_blocked_names(radio_id)?;
        }
        self.cancel_watchlist_for_contacts_into(radio_id, &[cid], cx)?;
        let keys = BTreeSet::from([public_key.0.to_vec()]);
        self.remove_remote_records_for_public_keys(radio_id, &keys, cx)?;
        let rx_keys = self.store.fetch_contact_public_keys_by_prefix(radio_id.0)?;
        if let Some(s) = self.session_for_mut(radio_id) {
            s.set_rx_log_contact_keys(rx_keys);
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::ContactsDeleted {
                radio_id,
                contact_ids: vec![cid],
                clear_storage_full: true,
            },
        ));
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::NodeStorageFullChanged {
                radio_id,
                is_full: false,
            },
        ));
        Ok(Ok(()))
    }

    fn enqueue_contact_mutation_step(
        &mut self,
        op_id: RemoteOpId,
        op: ContactMutationOp,
        cmd: Command,
        cx: &mut Cx,
    ) {
        let cid = op.contact_id;
        let radio_id = op.radio_id;
        match self.enqueue_command_into(CommandTag::LocalRadioOp(op_id), cmd, cx.clock, cx.sq) {
            Ok(handle) => {
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.settings
                        .local_ops
                        .insert(op_id, (handle, LocalRadioOp::ContactMutation(Box::new(op))));
                } else {
                    let _ = emit_cm_done(cx.fx, op_id, cid, Err(OpError::NotConnected));
                }
            }
            Err(_) => {
                let _ = emit_cm_done(cx.fx, op_id, cid, Err(OpError::NotConnected));
            }
        }
    }
}
