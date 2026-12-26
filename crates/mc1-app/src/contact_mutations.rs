use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::CommandOutput;
use crate::secret_store::RemoteOpId;
use crate::settings::{LocalRadioOp, scaled_latitude_e6, scaled_longitude_e6};
use crate::types::{EngineClock, EngineEffect};
use crate::watchlist_directory::is_watchlist_eligible;
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::backup::dto::ContactDto;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::mc1_log;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{Command, ContactFlags, ContactType, FLOOD_PATH_LEN_SENTINEL, MeshContact};
use tracing::Level;

pub(crate) fn contact_dto_to_mesh_contact(
    dto: &ContactDto,
    out_path_length: u8,
    out_path: Vec<u8>,
    flags: u8,
    last_modified_secs: u32,
) -> Option<MeshContact> {
    Some(MeshContact {
        public_key: dto.public_key.as_slice().try_into().ok()?,
        contact_type: ContactType::from_byte(dto.type_raw_value),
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
    PreReading,
    Writing,
}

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
        A::SetWatchlistWrite { is_member: true } => {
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
        A::ResetPath | A::SetWatchlistWrite { is_member: false } | A::RemoveContact => {}
    }
}

impl AppEngine {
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
            .active
            .as_ref()
            .is_some_and(|a| a.sync.is_contact_sync_in_flight())
            || self.has_active_op(op_id)
        {
            return emit_cm_done(fx, op_id, contact_id, Err(E::Busy));
        }
        if matches!(action, A::SetFavorite { is_favorite: false }) && contact.is_my_node {
            return emit_cm_done(
                fx,
                op_id,
                contact_id,
                Err(E::RemoveFromWatchlistBeforeUnfavorite),
            );
        }
        let Ok(pk_bytes) = <[u8; 32]>::try_from(contact.public_key.as_slice()) else {
            return emit_cm_done(fx, op_id, contact_id, Err(E::ContactNotFound));
        };
        let public_key = PublicKey(pk_bytes);
        if let A::SetWatchlistWrite { is_member } = action {
            let self_pk = self.active.as_ref().and_then(|a| a.public_key);
            let eligible = if is_member {
                is_watchlist_eligible(&contact, self_pk.as_ref().map(|pk| pk.0.as_slice()))
            } else {
                matches!(
                    ContactType::from_byte(contact.type_raw_value),
                    ContactType::Chat | ContactType::Repeater
                )
            };
            if !eligible {
                return emit_cm_done(fx, op_id, contact_id, Err(E::InvalidResponse));
            }
            if !is_member {
                self.store
                    .update_watchlist_membership(contact_id, radio_id.0, false)?;
                return self.with_sq(clock, fx, |this, cx| {
                    this.cancel_watchlist_for_contacts_into(radio_id, &[contact_id], cx)?;
                    emit_cm_done(cx.fx, op_id, contact_id, Ok(()))
                });
            }
        }
        if matches!(action, A::RemoveContact)
            && self
                .active
                .as_ref()
                .and_then(|a| a.public_key)
                .and_then(|pk| zc_vcontact_public_key(&pk.0))
                .is_some_and(|vk| vk == pk_bytes)
        {
            mc1_log!(
                Level::INFO,
                "removeContact ignored for ZephCore virtual contact"
            );
            return emit_cm_done(fx, op_id, contact_id, Ok(()));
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
            A::SetWatchlistWrite { is_member: false } => return Ok(()),
            _ => (
                ContactMutationStage::PreReading,
                Command::GetContactByKey {
                    public_key: pk_bytes,
                },
            ),
        };
        self.with_sq(clock, fx, |this, cx| {
            this.enqueue_contact_mutation_step(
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
        })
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
        match (m.stage, out) {
            (S::PreReading, Ok(CommandOutput::Contact(Some(mut live)))) => {
                apply_action_to_live_contact(&mut live, &m.action);
                m.stage = S::Writing;
                self.enqueue_contact_mutation_step(op_id, m, Command::UpdateContact(live), cx);
                Ok(())
            }
            (S::PreReading, Ok(CommandOutput::Contact(None))) => {
                emit_cm_done(cx.fx, op_id, cid, Err(E::ContactNotFound))
            }
            (S::PreReading, Ok(_)) => emit_cm_done(cx.fx, op_id, cid, Err(E::InvalidResponse)),
            (S::Writing, Ok(_)) => {
                if let Some(a) = self.active.as_mut() {
                    a.live_discovery
                        .arm_contact_quiet_window(cx.clock.monotonic);
                }
                match m.action {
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
                    }
                    A::ResetPath => self.mirror_flood_route_locally(radio_id, public_key, cx.fx)?,
                    A::SetFavorite { is_favorite } => {
                        self.store.update_contact_favorite(cid, is_favorite)?;
                    }
                    A::SetWatchlistWrite { is_member: true } => {
                        self.store.update_contact_favorite(cid, true)?;
                        self.store
                            .update_watchlist_membership(cid, radio_id.0, true)?;
                    }
                    A::SetWatchlistWrite { is_member: false } => return Ok(()),
                    A::SetTelemetryPermissions {
                        share_location,
                        share_environment,
                        share_base,
                    } => {
                        let bits = telemetry_permission_bits(
                            share_base,
                            share_location,
                            share_environment,
                        );
                        self.store
                            .update_contact_telemetry_permissions(cid, ContactFlags(bits))?;
                    }
                    A::SetRemoteCliAllowed { allowed } => {
                        self.store
                            .update_contact_remote_cli_permission(cid, allowed)?;
                    }
                    A::RemoveContact => {
                        self.finish_remove_contact_locally(radio_id, public_key, cid, cx)?;
                    }
                }
                emit_cm_done(cx.fx, op_id, cid, Ok(()))
            }
            (S::Writing, Err(SessionError::DeviceError { code }))
                if matches!(m.action, A::RemoveContact)
                    && code == meshcore::ErrorCode::NotFound.as_byte() =>
            {
                if let Some(a) = self.active.as_mut() {
                    a.live_discovery
                        .arm_contact_quiet_window(cx.clock.monotonic);
                }
                self.finish_remove_contact_locally(radio_id, public_key, cid, cx)?;
                emit_cm_done(cx.fx, op_id, cid, Ok(()))
            }
            (_, Err(SessionError::DeviceError { code }))
                if code == meshcore::ErrorCode::TableFull.as_byte() =>
            {
                emit_cm_done(cx.fx, op_id, cid, Err(E::RadioContactsFull))
            }
            (_, Err(err)) => emit_cm_done(cx.fx, op_id, cid, Err(E::from_session_error(err))),
        }
    }

    fn finish_remove_contact_locally(
        &mut self,
        radio_id: RadioId,
        public_key: PublicKey,
        cid: UuidBytes,
        cx: &mut Cx,
    ) -> AppRes {
        let (_, was_blocked) = self.store.delete_contact_returning_flags(cid)?;
        if was_blocked {
            self.load_and_sweep_blocked_names(radio_id)?;
        }
        self.cancel_watchlist_for_contacts_into(radio_id, &[cid], cx)?;
        for sess in self.store.fetch_remote_node_sessions(radio_id.0)? {
            if sess.public_key.as_slice() == public_key.0.as_slice() {
                self.remove_remote_node_session_internal(sess.id, cx)?;
            }
        }
        let rx_keys = self.store.fetch_contact_public_keys_by_prefix(radio_id.0)?;
        if let Some(a) = self.active.as_mut() {
            a.rx_log
                .set_contact_keys_from_raw(rx_keys, a.radio_private_key.as_ref());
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
        Ok(())
    }

    fn enqueue_contact_mutation_step(
        &mut self,
        op_id: RemoteOpId,
        op: ContactMutationOp,
        cmd: Command,
        cx: &mut Cx,
    ) {
        let cid = op.contact_id;
        let is_writing = matches!(op.stage, ContactMutationStage::Writing);
        match self.enqueue_command_into(CommandTag::LocalRadioOp(op_id), cmd, cx.clock, cx.sq) {
            Ok(handle) => {
                if let Some(a) = self.active.as_mut() {
                    if is_writing {
                        a.live_discovery
                            .arm_contact_quiet_window(cx.clock.monotonic);
                    }
                    a.settings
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
