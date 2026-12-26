use crate::contact_mutations::contact_dto_to_mesh_contact;
use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppRes, CmdOut, Cx, Fx, Lq, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::node_config_planner::{
    ConfigImportPreview, ConfigImportStep, ConfigSections, DeviceChannelSlot, ImportAction,
    NodeConfig, NodeConfigChannel, NodeConfigPositionSettings, build_contact_config,
    build_other_settings, build_radio_settings, encode_hex_lower, plan_channel_writes,
    plan_config_import,
};
use crate::radio_link::{CommandHandle, CommandOutput, ContactFetchResult};
use crate::secret_store::RemoteOpId;
use crate::settings::{RadioWritePlan, dto_other_params, parse_cmd_out, truncate_node_name};
use crate::sync_channels::is_channel_configured;
use crate::types::{EngineClock, EngineEffect, SecretString};
use mc1_codecs::RadioId;
use mc1_store::mc1_log;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{ChannelInfo, Command, ErrorCode, InboundPacket, MeshContact};
use std::collections::{BTreeMap, VecDeque};
use tracing::Level;

#[derive(Clone, Copy)]
enum ExportStage {
    PrivateKey,
    Channel(u8),
    Contacts,
}

pub(crate) struct ActiveNodeConfigExport {
    pub(crate) op_id: RemoteOpId,
    pub(crate) sections: ConfigSections,
    self_public_key: [u8; 32],
    max_channels: u8,
    stage: Option<ExportStage>,
    config: NodeConfig,
    pub(crate) handle: CommandHandle,
}

impl ActiveNodeConfigExport {
    fn first_channel_or_contacts(&self) -> Option<ExportStage> {
        if self.sections.channels && self.max_channels > 0 {
            Some(ExportStage::Channel(0))
        } else {
            self.sections.contacts.then_some(ExportStage::Contacts)
        }
    }

    fn next_command(&mut self) -> Option<Command> {
        let next = match self.stage {
            None => self
                .sections
                .node_identity
                .then_some(ExportStage::PrivateKey)
                .or_else(|| self.first_channel_or_contacts()),
            Some(ExportStage::PrivateKey) => self.first_channel_or_contacts(),
            Some(ExportStage::Channel(idx)) => idx
                .checked_add(1)
                .filter(|&next_idx| next_idx < self.max_channels)
                .map(ExportStage::Channel)
                .or_else(|| self.sections.contacts.then_some(ExportStage::Contacts)),
            Some(ExportStage::Contacts) => None,
        };
        self.stage = next;
        match next? {
            ExportStage::PrivateKey => Some(Command::ExportPrivateKey),
            ExportStage::Channel(index) => Some(Command::GetChannel { index }),
            ExportStage::Contacts => Some(Command::GetContacts { since_secs: None }),
        }
    }

    fn apply_reply(&mut self, out: CmdOut) -> Result<(), OpError> {
        match self.stage {
            Some(ExportStage::PrivateKey) => match out {
                Ok(CommandOutput::Packet(InboundPacket::PrivateKey(raw))) => {
                    self.config.private_key = Some(SecretString::new(encode_hex_lower(&*raw)));
                    Ok(())
                }
                Err(ref e)
                    if matches!(e, SessionError::FeatureDisabled)
                        || matches!(e, SessionError::DeviceError { code } if *code == ErrorCode::UnsupportedCommand.as_byte()) =>
                {
                    mc1_log!(
                        Level::WARN,
                        "private key export disabled or unsupported by firmware"
                    );
                    Ok(())
                }
                Ok(_) => Err(OpError::InvalidResponse),
                Err(e) => Err(OpError::from_session_error(e)),
            },
            Some(ExportStage::Channel(_)) => {
                let info = parse_cmd_out(out, |o| match o {
                    CommandOutput::Packet(InboundPacket::ChannelInfo(v)) => Some(v),
                    _ => None,
                })?;
                if is_channel_configured(&info) {
                    self.config
                        .channels
                        .get_or_insert_with(Vec::new)
                        .push(NodeConfigChannel {
                            name: info.name,
                            secret: encode_hex_lower(&*info.secret),
                        });
                }
                Ok(())
            }
            Some(ExportStage::Contacts) => {
                let res: ContactFetchResult = parse_cmd_out(out, |o| match o {
                    CommandOutput::Contacts(v) => Some(v),
                    _ => None,
                })?;
                if !res.is_complete_snapshot {
                    return Err(OpError::InvalidResponse);
                }
                let v_key = zc_vcontact_public_key(self.self_public_key.as_slice());
                self.config.contacts = Some(
                    res.contacts
                        .iter()
                        .filter(|c| v_key.is_none_or(|vk| c.public_key != vk))
                        .map(build_contact_config)
                        .collect(),
                );
                Ok(())
            }
            None => Err(OpError::InvalidResponse),
        }
    }
}

pub(crate) struct ActiveNodeConfigImport {
    pub(crate) op_id: RemoteOpId,
    pub(crate) effective_radio_id: RadioId,
    pub(crate) needs_post_switchover_sync: bool,
    pub(crate) handle: Option<CommandHandle>,
    queue: VecDeque<ImportAction>,
    in_flight: Option<ImportAction>,
    emit_contacts_changed: bool,
    contacts_written: bool,
    total: usize,
    current: usize,
}

impl ActiveNodeConfigImport {
    pub(crate) fn has_retained_secret(&self) -> bool {
        self.queue
            .iter()
            .chain(self.in_flight.iter())
            .any(|a| matches!(a, ImportAction::IdentitySwitchover(_)))
    }

    fn emit_progress(&mut self, step: ConfigImportStep, fx: &mut Fx) {
        self.current = self.current.saturating_add(1);
        fx.push(EngineEffect::Op(
            crate::types::OpCompletion::NodeConfigImportProgress {
                op_id: self.op_id,
                step,
                current: self.current,
                total: self.total,
            },
        ));
    }

    fn replan_other_params(&mut self, post_other: meshcore::OtherParamsConfig) {
        let mut next_queue = VecDeque::with_capacity(self.queue.len());
        for action in self.queue.drain(..) {
            match action {
                ImportAction::OtherParams { intent, .. } => {
                    let cfg = intent.apply_to(post_other);
                    if cfg != post_other {
                        next_queue.push_back(ImportAction::OtherParams {
                            intent,
                            config: cfg,
                        });
                    } else {
                        self.total = self.total.saturating_sub(1);
                    }
                }
                other => next_queue.push_back(other),
            }
        }
        self.queue = next_queue;
    }
}

pub(crate) enum ActiveNodeConfigOp {
    Export(ActiveNodeConfigExport),
    Import(ActiveNodeConfigImport),
}

impl ActiveNodeConfigOp {
    pub(crate) fn op_id(&self) -> RemoteOpId {
        match self {
            Self::Export(e) => e.op_id,
            Self::Import(i) => i.op_id,
        }
    }

    pub(crate) fn is_secret(&self) -> bool {
        match self {
            Self::Export(e) => e.sections.node_identity || e.sections.channels,
            Self::Import(i) => i.has_retained_secret(),
        }
    }
}

#[derive(Default)]
pub(crate) struct NodeConfigOpsState {
    pub(crate) active: Option<ActiveNodeConfigOp>,
}

fn emit_exported(fx: &mut Fx, op_id: RemoteOpId, result: Result<NodeConfig, OpError>) -> AppRes {
    fx.push(EngineEffect::Op(
        crate::types::OpCompletion::NodeConfigExported { op_id, result },
    ));
    Ok(())
}

fn emit_import_result(op_id: RemoteOpId, result: Result<(), OpError>, fx: &mut Fx) {
    fx.push(EngineEffect::Op(
        crate::types::OpCompletion::NodeConfigImported { op_id, result },
    ));
}

impl AppEngine {
    pub(crate) fn is_node_config_import_running(&self) -> bool {
        self.active.as_ref().is_some_and(|a| {
            matches!(
                a.settings.node_config.active,
                Some(ActiveNodeConfigOp::Import(_))
            )
        })
    }

    fn require_ready_node_config_op(&self, op_id: RemoteOpId) -> Result<RadioId, OpError> {
        let a = self.active.as_ref().ok_or(OpError::NotConnected)?;
        if !matches!(a.lifecycle, ConnectionLifecycle::Ready) {
            return Err(OpError::NotConnected);
        }
        let radio_id = a.radio_id.ok_or(OpError::NotConnected)?;
        if self.has_active_op(op_id) {
            return Err(OpError::Cancelled);
        }
        if a.settings.node_config.active.is_some() {
            return Err(OpError::Busy);
        }
        Ok(radio_id)
    }

    fn take_active_node_config(&mut self) -> Option<ActiveNodeConfigOp> {
        self.active
            .as_mut()
            .and_then(|a| a.settings.node_config.active.take())
    }

    fn store_active_import(&mut self, imp: ActiveNodeConfigImport) {
        if let Some(a) = self.active.as_mut() {
            a.settings.node_config.active = Some(ActiveNodeConfigOp::Import(imp));
        }
    }

    pub(crate) fn on_node_config_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let Some(op) = self.take_active_node_config() else {
            return Ok(());
        };
        match op {
            ActiveNodeConfigOp::Export(mut exp) => {
                let op_id = exp.op_id;
                if let Err(err) = exp.apply_reply(out) {
                    return emit_exported(cx.fx, op_id, Err(err));
                }
                self.pump_export(exp, cx)
            }
            ActiveNodeConfigOp::Import(mut imp) => {
                imp.handle = None;
                let res = self.step_import(imp, out, cx);
                if res.is_err()
                    && self.active.as_ref().is_some_and(|a| {
                        matches!(a.lifecycle, ConnectionLifecycle::PostSwitchoverImport)
                            && a.settings.node_config.active.is_none()
                    })
                {
                    let _ = self.teardown_active_connection(true, false, cx.fx);
                }
                res
            }
        }
    }

    pub(crate) fn cancel_node_config_op(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            this.abort_node_config_ops_and_recover(OpError::Cancelled, true, cx)
        })
    }

    pub(crate) fn handle_export_node_config(
        &mut self,
        op_id: RemoteOpId,
        sections: ConfigSections,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if let Err(err) = self.require_ready_node_config_op(op_id) {
            return emit_exported(fx, op_id, Err(err));
        }
        let Some((info, max_channels)) = self
            .active
            .as_ref()
            .and_then(|a| Some((a.link.self_info()?.clone(), a.max_channels)))
        else {
            return emit_exported(fx, op_id, Err(OpError::NotConnected));
        };
        let config = NodeConfig {
            name: sections.node_identity.then(|| info.name.clone()),
            public_key: sections
                .node_identity
                .then(|| encode_hex_lower(&info.public_key)),
            radio_settings: sections.radio_settings.then(|| build_radio_settings(&info)),
            position_settings: sections
                .position_settings
                .then(|| NodeConfigPositionSettings {
                    latitude: format!("{}", info.latitude()),
                    longitude: format!("{}", info.longitude()),
                }),
            other_settings: sections.other_settings.then(|| build_other_settings(&info)),
            channels: sections.channels.then(Vec::new),
            ..NodeConfig::default()
        };
        let exp = ActiveNodeConfigExport {
            op_id,
            sections,
            self_public_key: info.public_key,
            max_channels,
            stage: None,
            config,
            handle: CommandHandle(0),
        };
        self.with_sq(clock, fx, |this, cx| this.pump_export(exp, cx))
    }

    fn pump_export(&mut self, mut exp: ActiveNodeConfigExport, cx: &mut Cx) -> AppRes {
        let op_id = exp.op_id;
        if let Some(cmd) = exp.next_command() {
            let Ok(handle) =
                self.enqueue_command_into(CommandTag::NodeConfig, cmd, cx.clock, cx.sq)
            else {
                return emit_exported(cx.fx, op_id, Err(OpError::NotConnected));
            };
            exp.handle = handle;
            if let Some(a) = self.active.as_mut() {
                a.settings.node_config.active = Some(ActiveNodeConfigOp::Export(exp));
            }
            return Ok(());
        }
        emit_exported(cx.fx, op_id, Ok(exp.config))
    }

    fn sqlite_channel_slots(
        &self,
        radio_id: RadioId,
        max_ch: u8,
    ) -> AppRes<Vec<DeviceChannelSlot>> {
        let persisted: BTreeMap<_, _> = self
            .store
            .fetch_channels(radio_id.0)?
            .into_iter()
            .map(|c| (c.index, c))
            .collect();
        Ok((0..max_ch)
            .map(|index| {
                let c = persisted.get(&index).filter(|c| !c.name.is_empty());
                DeviceChannelSlot {
                    index,
                    name: c.map(|x| x.name.clone()).unwrap_or_default(),
                    secret: c
                        .and_then(|x| x.secret.get(..16)?.try_into().ok())
                        .unwrap_or([0; 16]),
                    is_configured: c.is_some(),
                }
            })
            .collect())
    }

    pub(crate) fn handle_preview_node_config_import(
        &mut self,
        op_id: RemoteOpId,
        config: NodeConfig,
        sections: ConfigSections,
        _clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let result = match self.require_ready_node_config_op(op_id) {
            Err(err) => Err(err),
            Ok(radio_id) => match sections
                .channels
                .then_some(config.channels.as_deref())
                .flatten()
            {
                None => Ok(ConfigImportPreview {
                    channels_overwrite_existing: false,
                }),
                Some(channels) => {
                    let max_ch = self.active.as_ref().map_or(0, |a| a.max_channels);
                    let existing = self.sqlite_channel_slots(radio_id, max_ch)?;
                    plan_channel_writes(channels, max_ch, &existing).map(|(_, overwrite)| {
                        ConfigImportPreview {
                            channels_overwrite_existing: overwrite,
                        }
                    })
                }
            },
        };
        fx.push(EngineEffect::Op(
            crate::types::OpCompletion::NodeConfigImportPreviewed { op_id, result },
        ));
        Ok(())
    }

    pub(crate) fn handle_import_node_config(
        &mut self,
        op_id: RemoteOpId,
        config: NodeConfig,
        sections: ConfigSections,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let radio_id = match self.require_ready_node_config_op(op_id) {
            Ok(rid) => rid,
            Err(err) => {
                emit_import_result(op_id, Err(err), fx);
                return Ok(());
            }
        };
        let (max_ch, max_contacts, self_info, live_pk) =
            self.active.as_ref().map_or((0, 0, None, None), |a| {
                let si = a.link.self_info().cloned();
                let pk = si
                    .as_ref()
                    .map(|s| s.public_key)
                    .or_else(|| a.public_key.map(|p| p.0));
                (a.max_channels, usize::from(a.max_contacts), si, pk)
            });
        let existing_channels = if sections.channels {
            self.sqlite_channel_slots(radio_id, max_ch)?
        } else {
            Vec::new()
        };
        let existing_contacts: BTreeMap<[u8; 32], MeshContact> = if sections.contacts {
            self.store
                .fetch_contacts_without_avatars(radio_id.0)?
                .into_iter()
                .filter_map(|c| {
                    let mc = contact_dto_to_mesh_contact(
                        &c,
                        c.out_path_length,
                        c.out_path.clone(),
                        c.flags,
                        c.last_modified,
                    )?;
                    Some((mc.public_key, mc))
                })
                .collect()
        } else {
            BTreeMap::new()
        };
        let max_tx = if sections.radio_settings {
            self_info.as_ref().map_or(0, |s| s.max_tx_power)
        } else {
            0
        };
        let base_other_params = self_info
            .as_ref()
            .map(|s| s.other_params)
            .or_else(|| self.current_active_device().map(|d| dto_other_params(&d)));
        let queue = match plan_config_import(
            &config,
            sections,
            max_ch,
            max_contacts,
            max_tx,
            &existing_channels,
            &existing_contacts,
            live_pk,
            self_info.as_ref(),
            base_other_params,
            self.resolved_live_client_repeat(),
        ) {
            Ok(q) => q,
            Err(err) => {
                emit_import_result(op_id, Err(err), fx);
                return Ok(());
            }
        };
        let total = queue.len();
        let imp = ActiveNodeConfigImport {
            op_id,
            effective_radio_id: radio_id,
            needs_post_switchover_sync: false,
            handle: None,
            queue,
            in_flight: None,
            emit_contacts_changed: sections.contacts,
            contacts_written: false,
            total,
            current: 0,
        };
        self.with_sq(clock, fx, |this, cx| this.pump_import_actions(imp, cx))
    }

    fn step_import(&mut self, mut imp: ActiveNodeConfigImport, out: CmdOut, cx: &mut Cx) -> AppRes {
        if let Err(err) = parse_cmd_out(out, |o| matches!(o, CommandOutput::Unit).then_some(())) {
            return self.finish_node_config_import(imp, Err(err), cx);
        }
        if let Some(action) = imp.in_flight.take() {
            let op_id = imp.op_id;
            if let Err(err) = self.commit_import_action(&mut imp, action, cx) {
                emit_import_result(op_id, Err(OpError::StorageError(err.to_string())), cx.fx);
                return Err(err);
            }
        }
        self.pump_import_actions(imp, cx)
    }

    fn commit_import_action(
        &mut self,
        imp: &mut ActiveNodeConfigImport,
        action: ImportAction,
        cx: &mut Cx,
    ) -> AppRes {
        let (radio_id, needs_sync) = (imp.effective_radio_id, imp.needs_post_switchover_sync);
        match action {
            ImportAction::IdentitySwitchover(_) => {}
            ImportAction::NodeName(n) => {
                self.commit_node_name(n, cx.fx)?;
                imp.emit_progress(ConfigImportStep::NodeName, cx.fx);
            }
            ImportAction::Coordinates {
                latitude_e6,
                longitude_e6,
            } => {
                self.commit_coordinates(latitude_e6, longitude_e6, cx.fx)?;
                imp.emit_progress(ConfigImportStep::Position, cx.fx);
            }
            ImportAction::OtherParams { intent, .. } => {
                self.commit_other_params(intent, cx.fx)?;
                imp.emit_progress(ConfigImportStep::OtherParameters, cx.fx);
            }
            ImportAction::Radio {
                settings,
                client_repeat,
            } => {
                self.commit_radio_plan(
                    RadioWritePlan {
                        frequency_khz: settings.frequency,
                        bandwidth_hz: settings.bandwidth,
                        spreading_factor: settings.spreading_factor,
                        coding_rate: settings.coding_rate,
                        client_repeat,
                        applied_preset_id: None,
                        preset_path_hash_mode: None,
                    },
                    None,
                    true,
                    cx.fx,
                )?;
                imp.emit_progress(ConfigImportStep::RadioParameters, cx.fx);
            }
            ImportAction::TxPower(p) => {
                self.commit_tx_power(p, cx.fx)?;
                imp.emit_progress(ConfigImportStep::TxPower, cx.fx);
            }
            ImportAction::Channel(w) => {
                let name = truncate_node_name(&w.name);
                self.commit_written_channel_slot(
                    radio_id,
                    ChannelInfo {
                        index: w.index,
                        name: name.clone(),
                        secret: meshcore::Secret::new(w.secret),
                    },
                    !needs_sync,
                    cx.fx,
                )?;
                imp.emit_progress(ConfigImportStep::Channel { name }, cx.fx);
            }
            ImportAction::Contact(c) => {
                imp.contacts_written = true;
                if let Some(a) = self.active.as_mut() {
                    a.live_discovery
                        .arm_contact_quiet_window(cx.clock.monotonic);
                }
                if let Err(err) = self.store.save_contact_from_frame(radio_id.0, &c) {
                    mc1_log!(Level::WARN, "imported contact local save failed; next sync will reconcile", pub error = %err);
                }
                imp.emit_progress(
                    ConfigImportStep::Contact {
                        name: c.advertised_name,
                    },
                    cx.fx,
                );
            }
        }
        Ok(())
    }

    pub(crate) fn on_config_import_identity_switchover_committed(
        &mut self,
        effective_radio_id: RadioId,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(ActiveNodeConfigOp::Import(mut imp)) = self.take_active_node_config() else {
            return Ok(());
        };
        imp.effective_radio_id = effective_radio_id;
        imp.needs_post_switchover_sync = true;
        if let Some(post_other) = self
            .active
            .as_ref()
            .and_then(|a| a.link.self_info().map(|s| s.other_params))
            .or_else(|| self.current_active_device().map(|d| dto_other_params(&d)))
        {
            imp.replan_other_params(post_other);
        }
        imp.emit_progress(ConfigImportStep::PrivateKey, cx.fx);
        self.pump_import_actions(imp, cx)
    }

    fn pump_import_actions(&mut self, mut imp: ActiveNodeConfigImport, cx: &mut Cx) -> AppRes {
        let op_id = imp.op_id;
        loop {
            let Some(action) = imp.queue.pop_front() else {
                return self
                    .finish_node_config_import(imp, Ok(()), cx)
                    .inspect_err(|err| {
                        emit_import_result(
                            op_id,
                            Err(OpError::StorageError(err.to_string())),
                            cx.fx,
                        );
                    });
            };
            match action {
                ImportAction::IdentitySwitchover(key) => {
                    if self.active.is_none() {
                        return self.finish_node_config_import(imp, Err(OpError::NotConnected), cx);
                    }
                    self.store_active_import(imp);
                    if let Err(err) = self.begin_identity_switchover_into(key, true, cx) {
                        if self.is_node_config_import_running() {
                            let op_err = match &err {
                                crate::error::AppEngineError::Storage(s) => {
                                    OpError::StorageError(s.to_string())
                                }
                                _ => OpError::IdentityImportFailed(
                                    crate::types::IdentityReceiptFailure::IdentityImportFailed,
                                ),
                            };
                            self.abort_node_config_ops(op_err, cx.fx);
                        }
                        return Err(err);
                    }
                    return Ok(());
                }
                action => {
                    let Some(cmd) = action.wire_command() else {
                        continue;
                    };
                    let Ok(handle) =
                        self.enqueue_command_into(CommandTag::NodeConfig, cmd, cx.clock, cx.sq)
                    else {
                        return self.finish_node_config_import(imp, Err(OpError::NotConnected), cx);
                    };
                    imp.in_flight = Some(action);
                    imp.handle = Some(handle);
                    self.store_active_import(imp);
                    return Ok(());
                }
            }
        }
    }

    fn finish_node_config_import(
        &mut self,
        imp: ActiveNodeConfigImport,
        result: Result<(), OpError>,
        cx: &mut Cx,
    ) -> AppRes {
        let (op_id, needs_sync, radio_id, should_emit_contacts) = (
            imp.op_id,
            imp.needs_post_switchover_sync,
            imp.effective_radio_id,
            imp.emit_contacts_changed && (result.is_ok() || imp.contacts_written),
        );
        drop(imp);
        if should_emit_contacts {
            cx.fx.push(EngineEffect::Push(
                crate::types::PushEvent::ContactsChanged { radio_id },
            ));
        }
        if result.is_err() {
            emit_import_result(op_id, result.clone(), cx.fx);
        }
        if needs_sync && self.active.is_some() {
            self.start_established_session(radio_id, cx)?;
        }
        if result.is_ok() {
            emit_import_result(op_id, result, cx.fx);
        }
        Ok(())
    }

    pub(crate) fn purge_node_config_secrets_on_lock(&mut self, cx: &mut Cx) {
        let op = self
            .active
            .as_mut()
            .and_then(|a| a.settings.node_config.active.take_if(|op| op.is_secret()));
        if let Some(op) = op {
            self.finish_aborted_node_config(
                op,
                OpError::DeviceLocked,
                Some((cx.clock, cx.sq)),
                cx.fx,
            );
        }
    }

    pub(crate) fn abort_node_config_ops(&mut self, err: OpError, fx: &mut Fx) {
        if let Some(op) = self.take_active_node_config() {
            let _ = self.finish_aborted_node_config(op, err, None, fx);
        }
    }

    pub(crate) fn abort_node_config_ops_and_recover(
        &mut self,
        err: OpError,
        resume_post_switchover: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(op) = self.take_active_node_config() else {
            return Ok(());
        };
        let post_rid = self.finish_aborted_node_config(op, err, Some((cx.clock, cx.sq)), cx.fx);
        if resume_post_switchover
            && self.active.as_ref().is_some_and(|a| {
                matches!(
                    &a.lifecycle,
                    ConnectionLifecycle::Switchover(sw)
                        if matches!(
                            sw.stage,
                            crate::identity::IdentitySwitchoverStage::WaitingContactQuiet { .. }
                        )
                )
            })
        {
            return self.teardown_active_connection(true, false, cx.fx);
        }
        if resume_post_switchover
            && let Some(rid) = post_rid
            && self
                .active
                .as_ref()
                .is_some_and(|a| matches!(a.lifecycle, ConnectionLifecycle::PostSwitchoverImport))
            && let Err(err) = self.start_established_session(rid, cx)
        {
            let _ = self.teardown_active_connection(true, false, cx.fx);
            return Err(err);
        }
        Ok(())
    }

    fn finish_aborted_node_config(
        &mut self,
        op: ActiveNodeConfigOp,
        err: OpError,
        live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) -> Option<RadioId> {
        let (handle, post_rid) = match op {
            ActiveNodeConfigOp::Export(exp) => {
                let _ = emit_exported(fx, exp.op_id, Err(err));
                (Some(exp.handle), None)
            }
            ActiveNodeConfigOp::Import(mut imp) => {
                let (h, rid, op_id) = (
                    imp.handle.take(),
                    imp.needs_post_switchover_sync
                        .then_some(imp.effective_radio_id),
                    imp.op_id,
                );
                drop(imp);
                emit_import_result(op_id, Err(err), fx);
                (h, rid)
            }
        };
        if let (Some((clock, queue)), Some(h)) = (live_cancel, handle) {
            self.cancel_session_handle_into(h, clock, queue);
        }
        post_rid
    }
}
