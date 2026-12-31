use crate::contact_mutations::contact_dto_to_mesh_contact;
use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, Lq, OpError, push_ok};
use crate::link_dispatch::{CommandTag, LoginOwner, LoginStep};
use crate::link_types::{MeshRequestPriority, SessionError};
use crate::radio_link::{CommandHandle, CommandOutput, RouteRepairPolicy};
use crate::remote_ops::LookupFailure;
use crate::remote_parsers::{resolve_permission_level, validate_remote_password_length};
use crate::secret_store::{LoginPasswordSource, RemoteOpId, SecretScope};
use crate::types::{EngineClock, EngineEffect, RemoteLoginOutcome, SecretString};
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::mc1_log;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, REMOTE_NODE_ROLE_ROOM_SERVER, REMOTE_NODE_ROLE_SENSOR,
    ROOM_PERMISSION_ADMIN, RemoteAdminTargetPresentation, RoomMembershipPresentation,
};
use meshcore::{Command, ContactType, ErrorCode, FLOOD_PATH_LEN_SENTINEL, LoginInfo};
use tracing::Level;

pub(crate) struct RemoteLoginRequest {
    pub(crate) op_id: RemoteOpId,
    pub(crate) target: RemoteLoginTarget,
    pub(crate) password: LoginPasswordSource,
    pub(crate) persistence: LoginPasswordPersistence,
    pub(crate) use_flood_override: bool,
}

pub(crate) enum RemoteLoginTarget {
    AdminPublicKey {
        public_key: PublicKey,
        role: u8,
        name: String,
        require_admin: bool,
        priority: MeshRequestPriority,
    },
    SensorContact {
        contact_id: UuidBytes,
        require_admin: bool,
    },
    JoinRoomContact {
        contact_id: UuidBytes,
    },
    ReconnectRoomMembership {
        room_membership_id: UuidBytes,
    },
}

impl RemoteLoginTarget {
    pub(crate) const fn scope(&self) -> SecretScope {
        match self {
            Self::AdminPublicKey { .. } | Self::SensorContact { .. } => SecretScope::RemoteAdmin,
            Self::JoinRoomContact { .. } | Self::ReconnectRoomMembership { .. } => {
                SecretScope::RoomMember
            }
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum LoginPasswordPersistence {
    StoreOrDelete { remember: bool },
    PreserveStored,
}

pub(crate) enum LoginExchangeState {
    Direct { handle: CommandHandle, healed: bool },
    HealingWrite(CommandHandle),
}

#[derive(Debug, Clone)]
pub(crate) enum LoginExchangeFailure {
    Session(SessionError),
    Remote(OpError),
    HealContactMissing,
}

impl LoginExchangeFailure {
    pub(crate) fn into_remote_error(self) -> OpError {
        match self {
            Self::Session(err) => OpError::from_session_error(err),
            Self::Remote(err) => err,
            Self::HealContactMissing => OpError::ContactNotFound,
        }
    }
}

const fn contact_type_for_role(role: u8) -> Option<ContactType> {
    match role {
        REMOTE_NODE_ROLE_REPEATER => Some(ContactType::Repeater),
        REMOTE_NODE_ROLE_ROOM_SERVER => Some(ContactType::Room),
        REMOTE_NODE_ROLE_SENSOR => Some(ContactType::Sensor),
        _ => None,
    }
}

pub(crate) struct LoginExchangeDriver {
    pub(crate) owner: LoginOwner,
    pub(crate) radio_id: RadioId,
    pub(crate) public_key: PublicKey,
    pub(crate) contact_type: Option<ContactType>,
    pub(crate) priority: MeshRequestPriority,
    pub(crate) allow_flood_fallback: bool,
    pub(crate) use_flood_override: bool,
    pub(crate) password: Option<SecretString>,
    pub(crate) state: Option<LoginExchangeState>,
}

impl LoginExchangeDriver {
    pub(crate) fn new(
        owner: LoginOwner,
        radio_id: RadioId,
        public_key: PublicKey,
        contact_type: Option<ContactType>,
        priority: MeshRequestPriority,
        password: SecretString,
    ) -> Self {
        Self {
            owner,
            radio_id,
            public_key,
            contact_type,
            priority,
            allow_flood_fallback: true,
            use_flood_override: false,
            password: Some(password),
            state: None,
        }
    }

    pub(crate) fn active_session_handle(&self) -> Option<CommandHandle> {
        match &self.state {
            Some(LoginExchangeState::Direct { handle, .. })
            | Some(LoginExchangeState::HealingWrite(handle)) => Some(*handle),
            None => None,
        }
    }

    pub(crate) fn matches_step(&self, step: LoginStep) -> bool {
        match step {
            LoginStep::Login => true,
            LoginStep::HealWrite => {
                matches!(self.state, Some(LoginExchangeState::HealingWrite(_)))
            }
        }
    }
}

pub(crate) enum LoginDriverStep {
    InProgress(LoginExchangeDriver),
    Authenticated {
        radio_id: RadioId,
        public_key: PublicKey,
        info: LoginInfo,
        password: Option<SecretString>,
    },
    Failed(LoginExchangeFailure),
}

pub(crate) struct LoginMeta {
    pub(crate) op_id: RemoteOpId,
    pub(crate) radio_id: RadioId,
    pub(crate) scope: SecretScope,
    pub(crate) record_id: UuidBytes,
    pub(crate) role: u8,
    pub(crate) persistence: LoginPasswordPersistence,
    pub(crate) require_admin: bool,
}

pub(crate) struct ActiveLoginOp {
    pub(crate) meta: LoginMeta,
    pub(crate) driver: LoginExchangeDriver,
}

impl ActiveLoginOp {
    pub(crate) fn active_session_handle(&self) -> Option<CommandHandle> {
        self.driver.active_session_handle()
    }
}

pub(crate) fn emit_login_done(
    fx: &mut Fx,
    op_id: RemoteOpId,
    scope: SecretScope,
    record_id: Option<UuidBytes>,
    result: Result<RemoteLoginOutcome, OpError>,
) -> AppRes {
    push_ok(
        fx,
        EngineEffect::Op(crate::types::OpCompletion::RemoteLoginCompleted {
            op_id,
            scope,
            record_id,
            result,
        }),
    )
}

struct ResolvedLoginTarget {
    radio_id: RadioId,
    public_key: PublicKey,
    scope: SecretScope,
    record_id: UuidBytes,
    role: u8,
    require_admin: bool,
    priority: MeshRequestPriority,
}

impl AppEngine {
    fn reinsert_login(&mut self, op: ActiveLoginOp) {
        if let Some(s) = self.session_mut() {
            s.remote_ops.active_logins.insert(op.meta.op_id, op);
        }
    }

    fn enqueue_login_mesh(
        &mut self,
        driver: &LoginExchangeDriver,
        healed: bool,
        clock: EngineClock,
        queue: &mut Lq,
    ) -> Result<CommandHandle, LoginExchangeFailure> {
        let pwd = driver
            .password
            .as_ref()
            .ok_or(LoginExchangeFailure::Remote(OpError::Cancelled))?;
        let tag = CommandTag::LoginStep {
            owner: driver.owner,
            step: LoginStep::Login,
        };
        let cmd = Command::SendLogin {
            destination: driver.public_key.0,
            password: meshcore::Secret::new(pwd.as_str().to_owned()),
        };
        let repair = if driver.use_flood_override && !healed {
            RouteRepairPolicy::FloodOverride
        } else if driver.allow_flood_fallback && !healed && self.remote_flood_fallback_enabled {
            RouteRepairPolicy::FallbackOnTimeout
        } else {
            RouteRepairPolicy::None
        };
        self.enqueue_mesh_command_into(
            tag,
            cmd,
            driver.priority,
            driver.contact_type,
            repair,
            clock,
            queue,
        )
        .map_err(|_| LoginExchangeFailure::Session(SessionError::NotConnected))
    }

    pub(crate) fn start_login_exchange(
        &mut self,
        driver: LoginExchangeDriver,
        clock: EngineClock,
        queue: &mut Lq,
    ) -> LoginDriverStep {
        self.enqueue_direct_login(driver, false, clock, queue)
    }

    fn enqueue_direct_login(
        &mut self,
        mut driver: LoginExchangeDriver,
        healed: bool,
        clock: EngineClock,
        queue: &mut Lq,
    ) -> LoginDriverStep {
        match self.enqueue_login_mesh(&driver, healed, clock, queue) {
            Ok(handle) => {
                driver.state = Some(LoginExchangeState::Direct { handle, healed });
                LoginDriverStep::InProgress(driver)
            }
            Err(err) => LoginDriverStep::Failed(err),
        }
    }

    fn start_login_heal_write(
        &mut self,
        mut driver: LoginExchangeDriver,
        watchlist_contact_id: Option<UuidBytes>,
        clock: EngineClock,
        queue: &mut Lq,
    ) -> AppRes<LoginDriverStep> {
        use {LoginExchangeFailure as F, OpError as E};
        let contact = match watchlist_contact_id {
            Some(cid) => self
                .store
                .fetch_contact_without_avatar_by_id(cid)?
                .filter(|c| c.radio_id == driver.radio_id.0 && c.is_my_node),
            None => self.store.fetch_contact_without_avatar_by_public_key(
                driver.radio_id.0,
                &driver.public_key.0,
            )?,
        };
        let Some(contact) = contact else {
            return Ok(LoginDriverStep::Failed(F::HealContactMissing));
        };
        let Some(frame) = contact_dto_to_mesh_contact(
            &contact,
            FLOOD_PATH_LEN_SENTINEL,
            Vec::new(),
            contact.flags,
            clock.unix.0,
        ) else {
            return Ok(LoginDriverStep::Failed(F::Remote(E::ContactNotFound)));
        };
        let tag = CommandTag::LoginStep {
            owner: driver.owner,
            step: LoginStep::HealWrite,
        };
        Ok(
            match self.enqueue_command_into(tag, Command::UpdateContact(frame), clock, queue) {
                Ok(handle) => {
                    driver.state = Some(LoginExchangeState::HealingWrite(handle));
                    LoginDriverStep::InProgress(driver)
                }
                Err(_) => LoginDriverStep::Failed(F::Session(SessionError::NotConnected)),
            },
        )
    }

    fn advance_login_driver(
        &mut self,
        driver: LoginExchangeDriver,
        step: LoginStep,
        watchlist_contact_id: Option<UuidBytes>,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes<LoginDriverStep> {
        use {LoginDriverStep as S, LoginExchangeFailure as F, OpError as E};
        let mut driver = driver;
        match step {
            LoginStep::Login => {
                let healed = matches!(
                    driver.state,
                    Some(LoginExchangeState::Direct { healed: true, .. })
                );
                Ok(match out {
                    Ok(CommandOutput::Login(Some(info))) => S::Authenticated {
                        radio_id: driver.radio_id,
                        public_key: driver.public_key,
                        info,
                        password: driver.password.take(),
                    },
                    Ok(CommandOutput::Login(None)) => S::Failed(F::Remote(E::LoginFailed(
                        "authentication failed".to_owned(),
                    ))),
                    Ok(_) => S::Failed(F::Remote(E::InvalidResponse)),
                    Err(SessionError::DeviceError { code })
                        if code == ErrorCode::NotFound.as_byte() && !healed =>
                    {
                        self.start_login_heal_write(driver, watchlist_contact_id, cx.clock, cx.sq)?
                    }
                    Err(err) => S::Failed(F::Session(err)),
                })
            }
            LoginStep::HealWrite => match out {
                Ok(_) => Ok(self.enqueue_direct_login(driver, true, cx.clock, cx.sq)),
                Err(SessionError::DeviceError { code })
                    if code == ErrorCode::TableFull.as_byte() =>
                {
                    Ok(S::Failed(F::Remote(E::RadioContactsFull)))
                }
                Err(err) => Ok(S::Failed(F::Session(err))),
            },
        }
    }

    fn resolve_login_target(
        &self,
        target: RemoteLoginTarget,
    ) -> Result<ResolvedLoginTarget, LookupFailure> {
        let storage_err = |e| LookupFailure::Fatal(AppEngineError::Storage(e));
        match target {
            RemoteLoginTarget::ReconnectRoomMembership { room_membership_id } => {
                let (radio_id, membership) =
                    self.require_active_room_membership(room_membership_id)?;
                let public_key = <[u8; 32]>::try_from(membership.public_key.as_slice())
                    .map(PublicKey)
                    .map_err(|_| LookupFailure::Op(OpError::SessionNotFound))?;
                Ok(ResolvedLoginTarget {
                    radio_id,
                    public_key,
                    scope: SecretScope::RoomMember,
                    record_id: membership.id,
                    role: REMOTE_NODE_ROLE_ROOM_SERVER,
                    require_admin: false,
                    priority: MeshRequestPriority::Interactive,
                })
            }
            RemoteLoginTarget::JoinRoomContact { contact_id } => {
                let (radio_id, c) = self.require_active_contact(contact_id)?;
                let public_key = <[u8; 32]>::try_from(c.public_key.as_slice())
                    .map(PublicKey)
                    .map_err(|_| LookupFailure::Op(OpError::ContactNotFound))?;
                let membership = self
                    .store
                    .reuse_or_create_room_membership(&RoomMembershipPresentation {
                        radio_id: radio_id.0,
                        public_key: public_key.0.to_vec(),
                        name: c.name,
                        latitude: c.latitude,
                        longitude: c.longitude,
                    })
                    .map_err(storage_err)?;
                Ok(ResolvedLoginTarget {
                    radio_id,
                    public_key,
                    scope: SecretScope::RoomMember,
                    record_id: membership.id,
                    role: REMOTE_NODE_ROLE_ROOM_SERVER,
                    require_admin: false,
                    priority: MeshRequestPriority::Interactive,
                })
            }
            RemoteLoginTarget::AdminPublicKey {
                public_key,
                role,
                name,
                require_admin,
                priority,
            } => {
                let radio_id = self.require_ready_radio_id().map_err(LookupFailure::Op)?;
                let (latitude, longitude) = self
                    .store
                    .fetch_contact_without_avatar_by_public_key(radio_id.0, &public_key.0)
                    .map_err(storage_err)?
                    .map_or((0.0, 0.0), |c| (c.latitude, c.longitude));
                let target = self
                    .store
                    .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                        radio_id: radio_id.0,
                        public_key: public_key.0.to_vec(),
                        name,
                        role,
                        latitude,
                        longitude,
                    })
                    .map_err(storage_err)?;
                Ok(ResolvedLoginTarget {
                    radio_id,
                    public_key,
                    scope: SecretScope::RemoteAdmin,
                    record_id: target.id,
                    role,
                    require_admin,
                    priority,
                })
            }
            RemoteLoginTarget::SensorContact {
                contact_id,
                require_admin,
            } => {
                let (radio_id, c) = self.require_active_contact(contact_id)?;
                let public_key = <[u8; 32]>::try_from(c.public_key.as_slice())
                    .map(PublicKey)
                    .map_err(|_| LookupFailure::Op(OpError::ContactNotFound))?;
                let target = self
                    .store
                    .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                        radio_id: radio_id.0,
                        public_key: public_key.0.to_vec(),
                        name: c.name,
                        role: REMOTE_NODE_ROLE_SENSOR,
                        latitude: c.latitude,
                        longitude: c.longitude,
                    })
                    .map_err(storage_err)?;
                Ok(ResolvedLoginTarget {
                    radio_id,
                    public_key,
                    scope: SecretScope::RemoteAdmin,
                    record_id: target.id,
                    role: REMOTE_NODE_ROLE_SENSOR,
                    require_admin,
                    priority: MeshRequestPriority::Interactive,
                })
            }
        }
    }

    pub(crate) fn handle_remote_login(
        &mut self,
        req: RemoteLoginRequest,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let RemoteLoginRequest {
            op_id,
            target,
            password,
            persistence,
            use_flood_override,
        } = req;
        let fallback_scope = target.scope();
        let fallback_id = match &target {
            RemoteLoginTarget::ReconnectRoomMembership { room_membership_id } => {
                Some(*room_membership_id)
            }
            _ => None,
        };
        if self.has_active_op(op_id) {
            return emit_login_done(fx, op_id, fallback_scope, fallback_id, Err(OpError::Busy));
        }
        let resolved = match self.resolve_login_target(target) {
            Ok(v) => v,
            Err(e) => {
                return e.handle(|err| {
                    let _ = emit_login_done(fx, op_id, fallback_scope, fallback_id, Err(err));
                });
            }
        };
        let mut driver = LoginExchangeDriver::new(
            LoginOwner::Remote(op_id),
            resolved.radio_id,
            resolved.public_key,
            contact_type_for_role(resolved.role),
            resolved.priority,
            SecretString::new(""),
        );
        driver.use_flood_override = use_flood_override;
        let meta = LoginMeta {
            op_id,
            radio_id: resolved.radio_id,
            scope: resolved.scope,
            record_id: resolved.record_id,
            role: resolved.role,
            persistence,
            require_admin: resolved.require_admin,
        };
        self.start_login_for_session(meta, driver, password, clock, fx)
    }

    fn start_login_for_session(
        &mut self,
        mut meta: LoginMeta,
        mut driver: LoginExchangeDriver,
        password: LoginPasswordSource,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            this.purge_matching_logins(meta.scope, meta.record_id, OpError::Cancelled, false, cx)?;
            let secret = match password {
                LoginPasswordSource::Explicit(secret) => secret,
                LoginPasswordSource::StoredOrEmpty | LoginPasswordSource::StoredRequired => {
                    let require_stored = matches!(password, LoginPasswordSource::StoredRequired);
                    match this.secret_store.load_secret(meta.scope, driver.public_key) {
                        Ok(Some(s)) => s,
                        Ok(None) if require_stored => {
                            return this.finish_login_failure(
                                meta,
                                OpError::PasswordNotFound,
                                cx.fx,
                            );
                        }
                        Ok(None) => {
                            if matches!(
                                meta.persistence,
                                LoginPasswordPersistence::StoreOrDelete { remember: true }
                            ) {
                                meta.persistence = LoginPasswordPersistence::PreserveStored;
                            }
                            SecretString::new("")
                        }
                        Err(err) => {
                            return this.finish_login_failure(meta, OpError::from(err), cx.fx);
                        }
                    }
                }
            };
            if let Err(err) = validate_remote_password_length(secret.as_str()) {
                return this.finish_login_failure(meta, err, cx.fx);
            }
            driver.password = Some(secret);
            let step = this.enqueue_direct_login(driver, false, cx.clock, cx.sq);
            this.apply_login_driver_step(meta, step, cx)
        })
    }

    fn apply_login_driver_step(
        &mut self,
        meta: LoginMeta,
        step: LoginDriverStep,
        cx: &mut Cx,
    ) -> AppRes {
        match step {
            LoginDriverStep::InProgress(driver) => {
                self.reinsert_login(ActiveLoginOp { meta, driver });
                Ok(())
            }
            LoginDriverStep::Authenticated {
                radio_id,
                public_key,
                info,
                password,
            } => self.finish_login_exchange(meta, radio_id, public_key, info, password, cx),
            LoginDriverStep::Failed(err) => {
                self.finish_login_failure(meta, err.into_remote_error(), cx.fx)
            }
        }
    }

    pub(crate) fn on_login_driver_callback(
        &mut self,
        owner: LoginOwner,
        step: LoginStep,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        match owner {
            LoginOwner::Remote(op_id) => {
                let Some(ActiveLoginOp { meta, driver }) = self
                    .session_mut()
                    .and_then(|s| s.remote_ops.active_logins.remove(&op_id))
                else {
                    return Ok(());
                };
                let next = self.advance_login_driver(driver, step, None, out, cx)?;
                self.apply_login_driver_step(meta, next, cx)
            }
            LoginOwner::Watchlist => {
                let Some((run, driver)) = self.take_watchlist_login(|d| d.matches_step(step))
                else {
                    return Ok(());
                };
                let cid = run.cid;
                let next = self.advance_login_driver(*driver, step, Some(cid), out, cx)?;
                self.apply_watchlist_login_step(run, next, cx)
            }
        }
    }

    fn finish_login_exchange(
        &mut self,
        meta: LoginMeta,
        radio_id: RadioId,
        public_key: PublicKey,
        info: LoginInfo,
        mut password: Option<SecretString>,
        cx: &mut Cx,
    ) -> AppRes {
        let permission_level =
            resolve_permission_level(meta.role, info.is_admin(), info.permissions);
        if meta.require_admin && permission_level != ROOM_PERMISSION_ADMIN {
            return self.finish_login_failure(meta, OpError::PermissionDenied, cx.fx);
        }
        let connected_at = Some(unix_secs_to_ms(cx.clock.unix.0));
        match meta.scope {
            SecretScope::RoomMember => {
                self.store.update_room_membership_login(
                    meta.record_id,
                    permission_level,
                    connected_at,
                )?;
                self.mark_room_membership_connected(radio_id, meta.record_id);
            }
            SecretScope::RemoteAdmin => {
                self.store.update_remote_admin_target_login(
                    meta.record_id,
                    permission_level,
                    connected_at,
                )?;
                self.mark_remote_admin_target_connected(radio_id, meta.record_id);
            }
        }
        let ambiguous_unconsumed = self.session().is_some_and(|s| {
            s.link.has_ambiguous_unconsumed_login(
                public_key.0,
                password.as_ref().map_or("", SecretString::as_str),
                cx.clock.monotonic,
            )
        });
        if !ambiguous_unconsumed {
            match meta.persistence {
                LoginPasswordPersistence::StoreOrDelete { remember: true } => {
                    if let Some(secret) = password.take() {
                        self.save_secret(meta.scope, public_key, &secret);
                    }
                }
                LoginPasswordPersistence::StoreOrDelete { remember: false } => {
                    self.delete_secret(meta.scope, public_key);
                }
                _ => {}
            }
        }
        let record_id = meta.record_id;
        let push = match meta.scope {
            SecretScope::RoomMember => crate::types::PushEvent::RoomMembershipUpdated {
                room_membership_id: record_id,
                is_connected: true,
                permission_level,
            },
            SecretScope::RemoteAdmin => crate::types::PushEvent::RemoteAdminTargetUpdated {
                target_id: record_id,
                is_connected: true,
                permission_level,
            },
        };
        cx.fx.push(EngineEffect::Push(push));
        self.clear_watchlist_failure_for_public_key(radio_id, public_key, cx.fx)?;
        emit_login_done(
            cx.fx,
            meta.op_id,
            meta.scope,
            Some(record_id),
            Ok(RemoteLoginOutcome {
                id: record_id,
                scope: meta.scope,
                is_admin: info.is_admin(),
                permission_level,
                acl_permissions: info.permissions,
                firmware_level: info.firmware_level,
            }),
        )
    }

    fn finish_login_failure(&mut self, meta: LoginMeta, err: OpError, fx: &mut Fx) -> AppRes {
        if meta.scope == SecretScope::RemoteAdmin && meta.role == REMOTE_NODE_ROLE_SENSOR {
            self.mark_sensor_disconnected(meta.radio_id, meta.record_id, fx)?;
        }
        emit_login_done(fx, meta.op_id, meta.scope, Some(meta.record_id), Err(err))
    }

    pub(crate) fn handle_logout_remote_node(
        &mut self,
        target_id: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, scope, public_key, permission_level) =
            match self.require_active_remote_admin_target(target_id) {
                Ok((rid, target)) => (
                    rid,
                    SecretScope::RemoteAdmin,
                    target.public_key,
                    target.permission_level,
                ),
                Err(LookupFailure::Op(OpError::SessionNotFound)) => {
                    match self.require_active_room_membership(target_id) {
                        Ok((rid, membership)) => (
                            rid,
                            SecretScope::RoomMember,
                            membership.public_key,
                            membership.permission_level,
                        ),
                        Err(e) => return e.handle(|_| {}),
                    }
                }
                Err(e) => return e.handle(|_| {}),
            };
        let Ok(destination) = <[u8; 32]>::try_from(public_key.as_slice()) else {
            return Ok(());
        };
        if let Some(session) = self.session_mut() {
            session
                .remote_ops
                .clear_peer_cli_state(destination[..6].try_into().unwrap_or([0u8; 6]));
        }
        self.with_sq(clock, fx, |this, cx| {
            this.purge_matching_logins(scope, target_id, OpError::Cancelled, false, cx)?;
            let push = match scope {
                SecretScope::RemoteAdmin => {
                    this.mark_remote_admin_target_disconnected(radio_id, target_id);
                    crate::types::PushEvent::RemoteAdminTargetUpdated {
                        target_id,
                        is_connected: false,
                        permission_level,
                    }
                }
                SecretScope::RoomMember => {
                    this.on_room_membership_disconnected(target_id, cx);
                    this.mark_room_membership_disconnected(radio_id, target_id);
                    crate::types::PushEvent::RoomMembershipUpdated {
                        room_membership_id: target_id,
                        is_connected: false,
                        permission_level,
                    }
                }
            };
            cx.fx.push(EngineEffect::Push(push));
            if let Err(err) = this.enqueue_command_into(
                CommandTag::FireAndForget(None),
                Command::SendLogout { destination },
                cx.clock,
                cx.sq,
            ) {
                mc1_log!(Level::WARN, "failed to enqueue remote logout", pub error = %err);
            }
            Ok(())
        })
    }

    pub(crate) fn handle_remove_remote_admin_target(
        &mut self,
        target_id: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if let Err(e) = self.require_active_remote_admin_target(target_id) {
            return e.handle(|_| {});
        }
        self.with_sq(clock, fx, |this, cx| {
            this.remove_remote_admin_target_internal(target_id, cx)
        })
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::types::{EngineInput, TransportDirective};
    use mc1_codecs::{MonotonicMillis, UnixSeconds};
    use mc1_store::db::{SqliteStore, StoragePaths};
    use mc1_store::store::rooms::{
        REMOTE_NODE_ROLE_REPEATER, ROOM_PERMISSION_GUEST, ROOM_PERMISSION_READ_WRITE,
    };
    use meshcore::{CommandCode, ContactType, MeshContact, MeshPath, ResponseCode};
    use std::sync::Arc;

    pub(crate) fn clk(ms: u64) -> EngineClock {
        EngineClock {
            monotonic: MonotonicMillis(ms),
            unix: UnixSeconds(1_700_000_000 + (ms / 1_000) as u32),
        }
    }

    pub(crate) fn pk(seed: u8) -> [u8; 32] {
        let mut b = [seed; 32];
        b[0] = seed;
        b[1] = seed.wrapping_add(1);
        b
    }

    pub(crate) fn send_frames(
        fx: &[EngineEffect],
    ) -> Vec<(
        mc1_codecs::LinkGeneration,
        crate::link_types::WriteId,
        Vec<u8>,
    )> {
        fx.iter()
            .filter_map(|e| match e {
                EngineEffect::Transport(TransportDirective::SendFrame {
                    generation,
                    write_id,
                    bytes,
                }) => Some((*generation, *write_id, bytes.as_slice().to_vec())),
                _ => None,
            })
            .collect()
    }

    pub(crate) fn ack_writes(e: &mut AppEngine, fx: &[EngineEffect], ms: u64) -> Vec<EngineEffect> {
        let mut out = Vec::new();
        for (fg, wid, _) in send_frames(fx) {
            out.extend(
                e.step(
                    EngineInput::WriteCompleted {
                        generation: fg,
                        write_id: wid,
                        outcome: crate::WriteOutcome::Acked,
                    },
                    clk(ms),
                )
                .unwrap(),
            );
        }
        out
    }

    #[derive(Default)]
    pub(crate) struct MemSecretStore(
        std::sync::Mutex<std::collections::BTreeMap<(SecretScope, PublicKey), SecretString>>,
    );

    impl crate::SecretStore for MemSecretStore {
        fn load_secret(
            &self,
            scope: SecretScope,
            public_key: PublicKey,
        ) -> Result<Option<SecretString>, crate::SecretStoreError> {
            Ok(self.0.lock().unwrap().get(&(scope, public_key)).cloned())
        }
        fn save_secret(
            &self,
            scope: SecretScope,
            public_key: PublicKey,
            secret: &SecretString,
        ) -> Result<(), crate::SecretStoreError> {
            self.0
                .lock()
                .unwrap()
                .insert((scope, public_key), secret.clone());
            Ok(())
        }
        fn delete_secret(
            &self,
            scope: SecretScope,
            public_key: PublicKey,
        ) -> Result<(), crate::SecretStoreError> {
            self.0.lock().unwrap().remove(&(scope, public_key));
            Ok(())
        }
    }

    pub(crate) fn ready_engine_with_fw_and_secrets(
        fw: u8,
        fw_str: &str,
        secrets: Arc<MemSecretStore>,
    ) -> (
        tempfile::TempDir,
        Arc<SqliteStore>,
        AppEngine,
        mc1_codecs::LinkGeneration,
        RadioId,
    ) {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut e = AppEngine::with_secret_store(Arc::clone(&store), secrets);
        let fx0 = e
            .step(
                EngineInput::TransportConnected {
                    endpoint: None,
                    utc_offset_secs: None,
                },
                clk(0),
            )
            .unwrap();
        let g = send_frames(&fx0)[0].0;
        let rx = |e: &mut AppEngine, data: Vec<u8>, ms: u64| {
            e.step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: data,
                },
                clk(ms),
            )
            .unwrap()
        };
        let mut dev = vec![ResponseCode::DeviceInfo.as_byte(), fw, 50, 0, 0, 0, 0, 0];
        dev.extend_from_slice(b"2026        ");
        dev.extend_from_slice(b"Test                                    ");
        let mut fw_buf = [b' '; 20];
        let copy_len = fw_str.len().min(fw_buf.len());
        fw_buf[..copy_len].copy_from_slice(&fw_str.as_bytes()[..copy_len]);
        dev.extend_from_slice(&fw_buf);
        let fx_dev = rx(&mut e, dev, 10);
        ack_writes(&mut e, &fx_dev, 15);
        let mut self_info = vec![ResponseCode::SelfInfo.as_byte(), 1, 20, 22];
        self_info.extend_from_slice(&pk(0x11));
        self_info.extend_from_slice(&[0u8; 8]);
        self_info.extend_from_slice(&[0u8; 4]);
        self_info.extend_from_slice(&910_525u32.to_le_bytes());
        self_info.extend_from_slice(&62_500u32.to_le_bytes());
        self_info.extend_from_slice(&[11, 5]);
        self_info.extend_from_slice(b"Radio");
        let mut pending: std::collections::VecDeque<_> =
            send_frames(&rx(&mut e, self_info, 20)).into();
        let mut ms = 30;
        while e
            .active()
            .is_some_and(|a| a.phase() != crate::ConnectionPhase::Ready)
        {
            let (_, _, bytes) = pending.pop_front().expect("stalled during handshake");
            let reply = match CommandCode::from_byte(bytes[0]).unwrap() {
                CommandCode::GetTime => {
                    let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                    f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                    vec![f]
                }
                CommandCode::GetContacts => {
                    vec![vec![ResponseCode::ContactStart.as_byte(), 0, 0, 0, 0], {
                        let mut f = vec![ResponseCode::ContactEnd.as_byte()];
                        f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                        f
                    }]
                }
                CommandCode::GetAutoAddConfig => {
                    vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
                }
                CommandCode::ExportPrivateKey => vec![vec![ResponseCode::Disabled.as_byte()]],
                CommandCode::GetMessage => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                _ => vec![vec![ResponseCode::Ok.as_byte()]],
            };
            for r in reply {
                ms += 10;
                pending.extend(send_frames(&rx(&mut e, r, ms)));
            }
        }
        let rid = e.active().unwrap().radio_id().unwrap();
        (dir, store, e, g, rid)
    }

    pub(crate) fn ready_engine_with_fw(
        fw: u8,
        fw_str: &str,
    ) -> (
        tempfile::TempDir,
        Arc<SqliteStore>,
        AppEngine,
        mc1_codecs::LinkGeneration,
        RadioId,
    ) {
        ready_engine_with_fw_and_secrets(fw, fw_str, Arc::new(MemSecretStore::default()))
    }

    pub(crate) fn ready_engine() -> (
        tempfile::TempDir,
        Arc<SqliteStore>,
        AppEngine,
        mc1_codecs::LinkGeneration,
        RadioId,
    ) {
        ready_engine_with_fw(8, "v1.8.0")
    }

    #[test]
    fn session_reconnect_persists_downgraded_permission_instead_of_locking_out() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let cases = [
            (
                0x41u8,
                REMOTE_NODE_ROLE_REPEATER,
                ROOM_PERMISSION_GUEST,
                0u8,
            ),
            (
                0x42u8,
                REMOTE_NODE_ROLE_REPEATER,
                ROOM_PERMISSION_READ_WRITE,
                1u8,
            ),
            (
                0x43u8,
                REMOTE_NODE_ROLE_SENSOR,
                ROOM_PERMISSION_READ_WRITE,
                1u8,
            ),
            (
                0x44u8,
                REMOTE_NODE_ROLE_REPEATER,
                ROOM_PERMISSION_ADMIN,
                1u8,
            ),
        ];
        let mut ms = 1_000u64;
        for (idx, (seed, role, stored_perm, reply_perm)) in cases.into_iter().enumerate() {
            let peer_pk = pk(seed);
            let target = store
                .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                    radio_id: rid.0,
                    public_key: peer_pk.to_vec(),
                    name: format!("Node-{idx}"),
                    role,
                    latitude: 0.0,
                    longitude: 0.0,
                })
                .unwrap();
            store
                .update_remote_admin_target_login(target.id, stored_perm, Some(1_000))
                .unwrap();

            let op_id = RemoteOpId(100 + idx as u64);
            let mut fx = Vec::new();
            e.handle_remote_login(
                RemoteLoginRequest {
                    op_id,
                    target: RemoteLoginTarget::AdminPublicKey {
                        public_key: PublicKey(peer_pk),
                        role,
                        name: format!("Node-{idx}"),
                        require_admin: false,
                        priority: MeshRequestPriority::Interactive,
                    },
                    password: LoginPasswordSource::StoredOrEmpty,
                    persistence: LoginPasswordPersistence::PreserveStored,
                    use_flood_override: false,
                },
                clk(ms),
                &mut fx,
            )
            .unwrap();
            ack_writes(&mut e, &fx, ms + 2);
            if send_frames(&fx)
                .iter()
                .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
            {
                let fx_login = e
                    .step(
                        EngineInput::InboundFrame {
                            generation: g,
                            bytes: vec![ResponseCode::Ok.as_byte()],
                        },
                        clk(ms + 4),
                    )
                    .unwrap();
                ack_writes(&mut e, &fx_login, ms + 6);
            }
            let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
            sent.extend_from_slice(&2_000u32.to_le_bytes());
            e.step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: sent,
                },
                clk(ms + 10),
            )
            .unwrap();
            let mut login = vec![ResponseCode::LoginSuccess.as_byte(), 0];
            login.extend_from_slice(&peer_pk[..6]);
            login.extend_from_slice(&0u32.to_le_bytes());
            login.extend_from_slice(&[reply_perm, 1]);
            let done = e
                .step(
                    EngineInput::InboundFrame {
                        generation: g,
                        bytes: login,
                    },
                    clk(ms + 20),
                )
                .unwrap();
            let outcome = done.iter().find_map(|x| match x {
                EngineEffect::Op(crate::types::OpCompletion::RemoteLoginCompleted {
                    op_id: id,
                    result,
                    ..
                }) if *id == op_id => Some(result.clone()),
                _ => None,
            });
            assert!(
                matches!(
                    outcome,
                    Some(Ok(ref o))
                        if !o.is_admin
                            && o.acl_permissions == reply_perm
                            && o.permission_level == ROOM_PERMISSION_GUEST
                ),
                "case {idx} should reconnect cleanly and accept downgraded ACL: {outcome:?}"
            );
            let persisted = store
                .fetch_remote_admin_target_by_id(target.id)
                .unwrap()
                .unwrap();
            assert_eq!(persisted.permission_level, ROOM_PERMISSION_GUEST);
            ms += 100;
        }

        let room_pk = pk(0x46);
        let room = store
            .reuse_or_create_room_membership(&RoomMembershipPresentation {
                radio_id: rid.0,
                public_key: room_pk.to_vec(),
                name: "RoomDown".to_owned(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_room_membership_login(room.id, ROOM_PERMISSION_ADMIN, Some(1_000))
            .unwrap();
        let room_op = RemoteOpId(199);
        let mut fx_room = Vec::new();
        e.handle_remote_login(
            RemoteLoginRequest {
                op_id: room_op,
                target: RemoteLoginTarget::ReconnectRoomMembership {
                    room_membership_id: room.id,
                },
                password: LoginPasswordSource::StoredOrEmpty,
                persistence: LoginPasswordPersistence::PreserveStored,
                use_flood_override: false,
            },
            clk(ms),
            &mut fx_room,
        )
        .unwrap();
        ack_writes(&mut e, &fx_room, ms + 5);
        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&2_000u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent,
            },
            clk(ms + 10),
        )
        .unwrap();
        let mut login = vec![ResponseCode::LoginSuccess.as_byte(), 0];
        login.extend_from_slice(&room_pk[..6]);
        login.extend_from_slice(&0u32.to_le_bytes());
        login.extend_from_slice(&[0, 1]);
        let done_room = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: login,
                },
                clk(ms + 20),
            )
            .unwrap();
        assert!(done_room.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteLoginCompleted {
                op_id: id,
                scope: SecretScope::RoomMember,
                result: Ok(o),
                ..
            }) if *id == room_op && o.permission_level == ROOM_PERMISSION_GUEST
        )));
        assert_eq!(
            store
                .fetch_room_membership_by_id(room.id)
                .unwrap()
                .unwrap()
                .permission_level,
            ROOM_PERMISSION_GUEST
        );
        ms += 100;

        let admin_pk = pk(0x45);
        let op_id = RemoteOpId(200);
        let mut fx = Vec::new();
        e.handle_remote_login(
            RemoteLoginRequest {
                op_id,
                target: RemoteLoginTarget::AdminPublicKey {
                    public_key: PublicKey(admin_pk),
                    role: REMOTE_NODE_ROLE_REPEATER,
                    name: "AdminOnly".to_owned(),
                    require_admin: true,
                    priority: MeshRequestPriority::Interactive,
                },
                password: LoginPasswordSource::Explicit(SecretString::new("guest")),
                persistence: LoginPasswordPersistence::PreserveStored,
                use_flood_override: false,
            },
            clk(ms),
            &mut fx,
        )
        .unwrap();
        ack_writes(&mut e, &fx, ms + 5);
        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&2_000u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent,
            },
            clk(ms + 10),
        )
        .unwrap();
        let mut login = vec![ResponseCode::LoginSuccess.as_byte(), 0];
        login.extend_from_slice(&admin_pk[..6]);
        login.extend_from_slice(&0u32.to_le_bytes());
        login.extend_from_slice(&[1, 1]);
        let done = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: login,
                },
                clk(ms + 20),
            )
            .unwrap();
        assert!(done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteLoginCompleted {
                op_id: id,
                result: Err(OpError::PermissionDenied),
                ..
            }) if *id == op_id
        )));
    }

    #[test]
    fn login_contact_heal_preserves_stored_direct_out_path_in_sqlite() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let peer_pk = pk(0x55);
        let direct_path = MeshPath::direct(1, vec![0xAA, 0xBB]).unwrap();
        let contact = MeshContact {
            public_key: peer_pk,
            contact_type: ContactType::Repeater,
            flags: meshcore::ContactFlags(0),
            out_path: direct_path.clone(),
            advertised_name: "DirectRepeater".to_owned(),
            last_advertisement_secs: 1_700_000_000,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 1_700_000_000,
        };
        store.save_contact_from_frame(rid.0, &contact).unwrap();

        let op_id = RemoteOpId(300);
        let mut fx = Vec::new();
        e.handle_remote_login(
            RemoteLoginRequest {
                op_id,
                target: RemoteLoginTarget::AdminPublicKey {
                    public_key: PublicKey(peer_pk),
                    role: REMOTE_NODE_ROLE_REPEATER,
                    name: "DirectRepeater".to_owned(),
                    require_admin: false,
                    priority: MeshRequestPriority::Interactive,
                },
                password: LoginPasswordSource::Explicit(SecretString::new("adm")),
                persistence: LoginPasswordPersistence::PreserveStored,
                use_flood_override: false,
            },
            clk(1_000),
            &mut fx,
        )
        .unwrap();
        ack_writes(&mut e, &fx, 1_002);
        if send_frames(&fx)
            .iter()
            .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
        {
            let fx_login = e
                .step(
                    EngineInput::InboundFrame {
                        generation: g,
                        bytes: vec![ResponseCode::Ok.as_byte()],
                    },
                    clk(1_004),
                )
                .unwrap();
            ack_writes(&mut e, &fx_login, 1_006);
        }

        let fx_nf = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: vec![ResponseCode::Error.as_byte(), ErrorCode::NotFound.as_byte()],
                },
                clk(1_010),
            )
            .unwrap();
        let heal_frames = send_frames(&fx_nf);
        assert_eq!(heal_frames.len(), 1);
        assert_eq!(heal_frames[0].2[0], CommandCode::UpdateContact.as_byte());
        ack_writes(&mut e, &fx_nf, 1_015);

        let fx_retry = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: vec![ResponseCode::Ok.as_byte()],
                },
                clk(1_020),
            )
            .unwrap();
        let retry_frames = send_frames(&fx_retry);
        assert_eq!(retry_frames.len(), 1);
        assert_eq!(retry_frames[0].2[0], CommandCode::SendLogin.as_byte());
        ack_writes(&mut e, &fx_retry, 1_025);

        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 1, 1, 2, 3, 4];
        sent.extend_from_slice(&2_000u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent,
            },
            clk(1_030),
        )
        .unwrap();
        let mut login = vec![ResponseCode::LoginSuccess.as_byte(), 1];
        login.extend_from_slice(&peer_pk[..6]);
        login.extend_from_slice(&0u32.to_le_bytes());
        login.extend_from_slice(&[ROOM_PERMISSION_ADMIN, 1]);
        let done = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: login,
                },
                clk(1_040),
            )
            .unwrap();
        assert!(done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteLoginCompleted {
                op_id: id,
                result: Ok(o),
                ..
            }) if *id == op_id && o.is_admin
        )));

        let stored = store
            .fetch_contact_without_avatar_by_public_key(rid.0, &peer_pk)
            .unwrap()
            .unwrap();
        assert_eq!(stored.out_path_length, direct_path.encoded_len());
        assert_eq!(stored.out_path, vec![0xAA, 0xBB]);
    }

    #[test]
    fn unconsumed_login_guard_freezes_secret_writes_and_deletes_within_lora_ttl() {
        use crate::SecretStore;

        let secrets = Arc::new(MemSecretStore::default());
        let (_dir, _store, mut e, g, _rid) =
            ready_engine_with_fw_and_secrets(8, "v1.8.0", Arc::clone(&secrets));
        let peer_pk = pk(0x88);
        secrets
            .save_secret(
                SecretScope::RemoteAdmin,
                PublicKey(peer_pk),
                &SecretString::new("good-pw"),
            )
            .unwrap();

        let op1 = RemoteOpId(901);
        let mut fx1 = Vec::new();
        e.handle_remote_login(
            RemoteLoginRequest {
                op_id: op1,
                target: RemoteLoginTarget::AdminPublicKey {
                    public_key: PublicKey(peer_pk),
                    role: REMOTE_NODE_ROLE_REPEATER,
                    name: "Hilltop".into(),
                    require_admin: false,
                    priority: MeshRequestPriority::Interactive,
                },
                password: LoginPasswordSource::Explicit(SecretString::new("good-pw")),
                persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                use_flood_override: false,
            },
            clk(1_000),
            &mut fx1,
        )
        .unwrap();
        assert_eq!(send_frames(&fx1)[0].2[0], CommandCode::SendLogin.as_byte());
        ack_writes(&mut e, &fx1, 1_005);
        let mut sent1 = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent1.extend_from_slice(&1_000u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent1,
            },
            clk(1_010),
        )
        .unwrap();

        let op2 = RemoteOpId(902);
        let mut fx2 = Vec::new();
        e.handle_remote_login(
            RemoteLoginRequest {
                op_id: op2,
                target: RemoteLoginTarget::AdminPublicKey {
                    public_key: PublicKey(peer_pk),
                    role: REMOTE_NODE_ROLE_REPEATER,
                    name: "Hilltop".into(),
                    require_admin: false,
                    priority: MeshRequestPriority::Interactive,
                },
                password: LoginPasswordSource::Explicit(SecretString::new("wrong-pw")),
                persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                use_flood_override: false,
            },
            clk(1_500),
            &mut fx2,
        )
        .unwrap();
        assert!(send_frames(&fx2).is_empty());

        let fx_tick = e.step(EngineInput::Tick, clk(6_010)).unwrap();
        assert_eq!(
            send_frames(&fx_tick)[0].2[0],
            CommandCode::SendLogin.as_byte()
        );
        ack_writes(&mut e, &fx_tick, 6_015);
        let mut sent2 = vec![ResponseCode::MessageSent.as_byte(), 0, 5, 6, 7, 8];
        sent2.extend_from_slice(&1_000u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent2,
            },
            clk(6_020),
        )
        .unwrap();

        let mut login_ok = vec![ResponseCode::LoginSuccess.as_byte(), 1];
        login_ok.extend_from_slice(&peer_pk[..6]);
        login_ok.extend_from_slice(&0u32.to_le_bytes());
        login_ok.extend_from_slice(&[ROOM_PERMISSION_ADMIN, 1]);
        let done2 = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: login_ok.clone(),
                },
                clk(6_500),
            )
            .unwrap();
        assert!(done2.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteLoginCompleted {
                op_id: id,
                result: Ok(_),
                ..
            }) if *id == op2
        )));
        assert_eq!(
            secrets
                .load_secret(SecretScope::RemoteAdmin, PublicKey(peer_pk))
                .unwrap()
                .map(|s| s.as_str().to_owned()),
            Some("good-pw".to_owned()),
            "ambiguous unconsumed login must not overwrite valid stored secret"
        );

        let op3 = RemoteOpId(903);
        let mut fx3 = Vec::new();
        e.handle_remote_login(
            RemoteLoginRequest {
                op_id: op3,
                target: RemoteLoginTarget::AdminPublicKey {
                    public_key: PublicKey(peer_pk),
                    role: REMOTE_NODE_ROLE_REPEATER,
                    name: "Hilltop".into(),
                    require_admin: false,
                    priority: MeshRequestPriority::Interactive,
                },
                password: LoginPasswordSource::Explicit(SecretString::new("other-pw")),
                persistence: LoginPasswordPersistence::StoreOrDelete { remember: false },
                use_flood_override: false,
            },
            clk(7_000),
            &mut fx3,
        )
        .unwrap();
        ack_writes(&mut e, &fx3, 7_005);
        let mut sent3 = vec![ResponseCode::MessageSent.as_byte(), 0, 9, 10, 11, 12];
        sent3.extend_from_slice(&1_000u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent3,
            },
            clk(7_010),
        )
        .unwrap();
        let _ = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: login_ok.clone(),
                },
                clk(7_020),
            )
            .unwrap();
        assert_eq!(
            secrets
                .load_secret(SecretScope::RemoteAdmin, PublicKey(peer_pk))
                .unwrap()
                .map(|s| s.as_str().to_owned()),
            Some("good-pw".to_owned()),
            "ambiguous unconsumed login must not delete valid stored secret"
        );

        let op4 = RemoteOpId(904);
        let mut fx4 = Vec::new();
        e.handle_remote_login(
            RemoteLoginRequest {
                op_id: op4,
                target: RemoteLoginTarget::AdminPublicKey {
                    public_key: PublicKey(peer_pk),
                    role: REMOTE_NODE_ROLE_REPEATER,
                    name: "Hilltop".into(),
                    require_admin: false,
                    priority: MeshRequestPriority::Interactive,
                },
                password: LoginPasswordSource::Explicit(SecretString::new("new-pw")),
                persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                use_flood_override: false,
            },
            clk(42_000),
            &mut fx4,
        )
        .unwrap();
        ack_writes(&mut e, &fx4, 42_005);
        let mut sent4 = vec![ResponseCode::MessageSent.as_byte(), 0, 13, 14, 15, 16];
        sent4.extend_from_slice(&1_000u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent4,
            },
            clk(42_010),
        )
        .unwrap();
        let _ = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: login_ok,
                },
                clk(42_020),
            )
            .unwrap();
        assert_eq!(
            secrets
                .load_secret(SecretScope::RemoteAdmin, PublicKey(peer_pk))
                .unwrap()
                .map(|s| s.as_str().to_owned()),
            Some("new-pw".to_owned()),
            "once 40s LoRa TTL expires, login secret persistence must resume normally"
        );
    }
}
