use crate::contact_mutations::contact_dto_to_mesh_contact;
use crate::engine::{AppEngine, SessionLifecycle};
use crate::error::{AppRes, CmdOut, Cx, Fx, Lq, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::node_config_planner::{
    ConfigImportPlanOptions, ConfigImportPreview, ConfigImportStep, ConfigSections, ImportAction,
    NodeConfig, NodeConfigAutoAddSettings, NodeConfigChannel, NodeConfigPositionSettings,
    NodeConfigTuningParams, build_contacts_for_export_with_nicknames, build_other_settings,
    build_radio_settings, encode_hex_lower, extract_contact_custom_names, plan_channel_writes,
    plan_config_import_with_options,
};
use crate::radio_link::{CommandHandle, CommandOutput, ContactFetchResult};
use crate::secret_store::RemoteOpId;
use crate::settings::{
    AUTO_ADD_MAX_HOPS_LIMIT, CLIENT_REPEAT_MIN_FIRMWARE_VERSION, PATH_HASH_MODE_MIN_FW,
    RadioWritePlan, dto_other_params, parse_cmd_out, truncate_node_name,
};
use crate::sync_channels::is_channel_configured;
use crate::types::{AUTO_ADD_MIN_FIRMWARE_VERSION, EngineClock, EngineEffect, SecretString};
use mc1_codecs::RadioId;
use mc1_store::mc1_log;
use mc1_store::store::ContactNicknameUpdate;
use mc1_store::store::contacts::ContactLocalFieldsPatch;
use meshcore::{ChannelInfo, Command, ErrorCode, InboundPacket, MeshContact};
use std::collections::{BTreeMap, VecDeque};
use tracing::Level;

type ImportContactsSnapshot = (BTreeMap<[u8; 32], MeshContact>, BTreeMap<[u8; 32], String>);

#[derive(Clone, Copy)]
enum ExportStage {
    PrivateKey,
    AutoAddConfig,
    DefaultFloodScope,
    TuningParams,
    Channel(u8),
    Contacts,
}

pub(crate) struct ActiveNodeConfigExport {
    pub(crate) op_id: RemoteOpId,
    pub(crate) radio_id: RadioId,
    pub(crate) sections: ConfigSections,
    firmware_version: u8,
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

    fn first_other_or_channel(&self) -> Option<ExportStage> {
        if !self.sections.other_settings {
            return self.first_channel_or_contacts();
        }
        if self.firmware_version >= AUTO_ADD_MIN_FIRMWARE_VERSION {
            Some(ExportStage::AutoAddConfig)
        } else if self.firmware_version >= PATH_HASH_MODE_MIN_FW {
            Some(ExportStage::DefaultFloodScope)
        } else {
            Some(ExportStage::TuningParams)
        }
    }

    fn next_command(&mut self) -> Option<Command> {
        let next = match self.stage {
            None => self
                .sections
                .node_identity
                .then_some(ExportStage::PrivateKey)
                .or_else(|| self.first_other_or_channel()),
            Some(ExportStage::PrivateKey) => self.first_other_or_channel(),
            Some(ExportStage::AutoAddConfig) => {
                if self.sections.other_settings && self.firmware_version >= PATH_HASH_MODE_MIN_FW {
                    Some(ExportStage::DefaultFloodScope)
                } else if self.sections.other_settings {
                    Some(ExportStage::TuningParams)
                } else {
                    self.first_channel_or_contacts()
                }
            }
            Some(ExportStage::DefaultFloodScope) => {
                if self.sections.other_settings {
                    Some(ExportStage::TuningParams)
                } else {
                    self.first_channel_or_contacts()
                }
            }
            Some(ExportStage::TuningParams) => self.first_channel_or_contacts(),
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
            ExportStage::AutoAddConfig => Some(Command::GetAutoAddConfig),
            ExportStage::DefaultFloodScope => Some(Command::GetDefaultFloodScope),
            ExportStage::TuningParams => Some(Command::GetTuningParams),
            ExportStage::Channel(index) => Some(Command::GetChannel { index }),
            ExportStage::Contacts => Some(Command::GetContacts { since_secs: None }),
        }
    }

    fn apply_reply(
        &mut self,
        out: CmdOut,
        contact_nicknames: &BTreeMap<[u8; 32], String>,
    ) -> Result<(), OpError> {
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
            Some(ExportStage::AutoAddConfig) => match out {
                Ok(CommandOutput::Packet(InboundPacket::AutoAddConfig(cfg))) => {
                    self.config.auto_add = Some(NodeConfigAutoAddSettings {
                        auto_add_config: cfg.bitmask,
                        auto_add_max_hops: cfg.max_hops.min(AUTO_ADD_MAX_HOPS_LIMIT),
                    });
                    Ok(())
                }
                Err(ref e)
                    if matches!(e, SessionError::FeatureDisabled)
                        || matches!(e, SessionError::DeviceError { code } if *code == ErrorCode::UnsupportedCommand.as_byte()) =>
                {
                    Ok(())
                }
                Ok(_) => Err(OpError::InvalidResponse),
                Err(e) => Err(OpError::from_session_error(e)),
            },
            Some(ExportStage::DefaultFloodScope) => match out {
                Ok(CommandOutput::Packet(InboundPacket::DefaultFloodScope(scope))) => {
                    self.config.default_flood_scope = scope.map(|s| s.name);
                    Ok(())
                }
                Err(ref e)
                    if matches!(e, SessionError::FeatureDisabled)
                        || matches!(e, SessionError::DeviceError { code } if *code == ErrorCode::UnsupportedCommand.as_byte()) =>
                {
                    Ok(())
                }
                Ok(_) => Err(OpError::InvalidResponse),
                Err(e) => Err(OpError::from_session_error(e)),
            },
            Some(ExportStage::TuningParams) => match out {
                Ok(CommandOutput::Packet(InboundPacket::TuningParams(tp))) => {
                    self.config.tuning_params = Some(NodeConfigTuningParams {
                        rx_delay_base_milli: tp.rx_delay_base_milli,
                        airtime_factor_milli: tp.airtime_factor_milli,
                    });
                    Ok(())
                }
                Err(SessionError::FeatureDisabled | SessionError::DeviceError { .. }) => Ok(()),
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
                self.config.contacts = Some(build_contacts_for_export_with_nicknames(
                    &res.contacts,
                    &self.self_public_key,
                    contact_nicknames,
                ));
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
    pending_repeat_freq_fetch: Option<(Box<NodeConfig>, ConfigSections)>,
    post_switchover_replan: Option<(Box<NodeConfig>, ConfigSections)>,
    contact_custom_names: BTreeMap<[u8; 32], String>,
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
        self.session().is_some_and(|s| {
            matches!(
                s.settings.node_config.active,
                Some(ActiveNodeConfigOp::Import(_))
            )
        })
    }

    fn require_ready_node_config_op(&self, op_id: RemoteOpId) -> Result<RadioId, OpError> {
        let s = self.session().ok_or(OpError::NotConnected)?;
        if !s.is_ready() {
            return Err(OpError::NotConnected);
        }
        let radio_id = s.radio_id;
        if self.has_active_op(op_id) {
            return Err(OpError::Cancelled);
        }
        if s.settings.node_config.active.is_some() {
            return Err(OpError::Busy);
        }
        Ok(radio_id)
    }

    fn take_active_node_config(&mut self) -> Option<ActiveNodeConfigOp> {
        self.session_mut()
            .and_then(|s| s.settings.node_config.active.take())
    }

    fn store_active_import(&mut self, imp: ActiveNodeConfigImport) {
        if let Some(s) = self.session_mut() {
            s.settings.node_config.active = Some(ActiveNodeConfigOp::Import(imp));
        }
    }

    pub(crate) fn on_node_config_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let Some(op) = self.take_active_node_config() else {
            return Ok(());
        };
        match op {
            ActiveNodeConfigOp::Export(mut exp) => {
                let op_id = exp.op_id;
                let contact_nicknames = if matches!(exp.stage, Some(ExportStage::Contacts)) {
                    self.sqlite_contact_nicknames(exp.radio_id)?
                } else {
                    BTreeMap::new()
                };
                if let Err(err) = exp.apply_reply(out, &contact_nicknames) {
                    return emit_exported(cx.fx, op_id, Err(err));
                }
                self.pump_export(exp, cx)
            }
            ActiveNodeConfigOp::Import(mut imp) => {
                imp.handle = None;
                let res = self.step_import(imp, out, cx);
                if res.is_err()
                    && self.session().is_some_and(|s| {
                        matches!(s.lifecycle, SessionLifecycle::PostSwitchoverImport)
                            && s.settings.node_config.active.is_none()
                    })
                {
                    let _ = self.teardown_active_connection(true, false, None, cx.fx);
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
        let radio_id = match self.require_ready_node_config_op(op_id) {
            Ok(rid) => rid,
            Err(err) => return emit_exported(fx, op_id, Err(err)),
        };
        let Some((info, max_channels, fw, client_repeat)) = self.session().and_then(|s| {
            Some((
                s.self_info()?.clone(),
                s.max_channels,
                s.firmware_version,
                s.client_repeat,
            ))
        }) else {
            return emit_exported(fx, op_id, Err(OpError::NotConnected));
        };
        let current_path_hash_mode = self.current_active_device().map(|d| d.path_hash_mode);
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
            path_hash_mode: if sections.other_settings && fw >= PATH_HASH_MODE_MIN_FW {
                current_path_hash_mode
            } else {
                None
            },
            client_repeat: (sections.radio_settings && fw >= CLIENT_REPEAT_MIN_FIRMWARE_VERSION)
                .then_some(client_repeat),
            channels: sections.channels.then(Vec::new),
            ..NodeConfig::default()
        };
        let exp = ActiveNodeConfigExport {
            op_id,
            radio_id,
            sections,
            firmware_version: fw,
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
            if let Some(s) = self.session_mut() {
                s.settings.node_config.active = Some(ActiveNodeConfigOp::Export(exp));
            }
            return Ok(());
        }
        emit_exported(cx.fx, op_id, Ok(exp.config))
    }

    fn sqlite_channel_slots(&self, radio_id: RadioId, max_ch: u8) -> AppRes<Vec<ChannelInfo>> {
        Ok(self
            .store
            .fetch_persisted_channel_slots(radio_id.0)?
            .into_iter()
            .filter(|slot| slot.slot.0 < max_ch && !slot.name.is_empty())
            .filter_map(|slot| {
                let secret: [u8; 16] = slot.secret.as_slice().get(..16)?.try_into().ok()?;
                Some(ChannelInfo {
                    index: slot.slot.0,
                    name: slot.name,
                    secret: meshcore::Secret::new(secret),
                })
            })
            .collect())
    }

    fn sqlite_contact_nicknames(&self, radio_id: RadioId) -> AppRes<BTreeMap<[u8; 32], String>> {
        Ok(self
            .store
            .fetch_contacts_without_avatars(radio_id.0)?
            .into_iter()
            .filter(|c| !c.is_virtual_local_cli)
            .filter_map(|c| {
                let pk = <[u8; 32]>::try_from(c.public_key.as_slice()).ok()?;
                let nick = c
                    .nickname
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())?;
                Some((pk, nick.to_owned()))
            })
            .collect())
    }

    fn sqlite_contacts_for_import(&self, radio_id: RadioId) -> AppRes<ImportContactsSnapshot> {
        let mut contacts = BTreeMap::new();
        let mut nicknames = BTreeMap::new();
        for c in self.store.fetch_contacts_without_avatars(radio_id.0)? {
            if c.is_virtual_local_cli {
                continue;
            }
            if let Some(mc) = contact_dto_to_mesh_contact(
                &c,
                c.out_path_length,
                c.out_path.clone(),
                c.flags,
                c.rf_last_modified_secs,
            ) {
                if let Some(nick) = c
                    .nickname
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                {
                    nicknames.insert(mc.public_key, nick.to_owned());
                }
                contacts.insert(mc.public_key, mc);
            }
        }
        Ok((contacts, nicknames))
    }

    fn plan_import_queue_for_radio(
        &self,
        radio_id: RadioId,
        config: &NodeConfig,
        sections: ConfigSections,
        include_identity_switchover: bool,
        force_write_channels_and_contacts: bool,
    ) -> AppRes<Result<VecDeque<ImportAction>, OpError>> {
        let (max_ch, max_contacts, self_info, live_pk, fw) =
            self.session().map_or((0, 0, None, None, None), |s| {
                let si = s.self_info().cloned();
                let pk = Some(si.as_ref().map_or(s.public_key.0, |i| i.public_key));
                (
                    s.max_channels,
                    usize::from(s.max_contacts),
                    si,
                    pk,
                    Some(s.firmware_version),
                )
            });
        let existing_channels = if sections.channels {
            self.sqlite_channel_slots(radio_id, max_ch)?
        } else {
            Vec::new()
        };
        let (existing_contacts, existing_custom_names) = if sections.contacts {
            self.sqlite_contacts_for_import(radio_id)?
        } else {
            (BTreeMap::new(), BTreeMap::new())
        };
        let max_tx = if sections.radio_settings {
            self_info.as_ref().map_or(0, |s| s.max_tx_power)
        } else {
            0
        };
        let current_device = self.current_active_device();
        let base_other_params = self_info
            .as_ref()
            .map(|s| s.other_params)
            .or_else(|| current_device.as_ref().map(dto_other_params));
        let current_path_hash_mode = current_device.as_ref().map(|d| d.path_hash_mode);
        let allowed_repeat_freq_ranges = self.allowed_repeat_freq_ranges();
        Ok(plan_config_import_with_options(
            config,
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
            ConfigImportPlanOptions {
                firmware_version: fw,
                current_path_hash_mode,
                allowed_repeat_freq_ranges,
                existing_contact_custom_names: Some(&existing_custom_names),
                force_write_channels_and_contacts,
                include_identity_switchover,
            },
        ))
    }

    pub(crate) fn handle_preview_node_config_import(
        &mut self,
        op_id: RemoteOpId,
        config: NodeConfig,
        sections: ConfigSections,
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
                    let max_ch = self.session().map_or(0, |s| s.max_channels);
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
        let contact_custom_names = if sections.contacts {
            config
                .contacts
                .as_deref()
                .map(extract_contact_custom_names)
                .unwrap_or_default()
        } else {
            BTreeMap::new()
        };
        let needs_repeat_freq_fetch = sections.radio_settings
            && config.client_repeat == Some(true)
            && self.session().is_some_and(|s| {
                s.firmware_version >= CLIENT_REPEAT_MIN_FIRMWARE_VERSION
                    && !s.settings.allowed_repeat_freq_queried
                    && s.settings.allowed_repeat_freq_ranges.is_none()
            });
        if needs_repeat_freq_fetch {
            return self.with_sq(clock, fx, |this, cx| {
                let Ok(handle) = this.enqueue_command_into(
                    CommandTag::NodeConfig,
                    Command::GetAllowedRepeatFreq,
                    cx.clock,
                    cx.sq,
                ) else {
                    emit_import_result(op_id, Err(OpError::NotConnected), cx.fx);
                    return Ok(());
                };
                this.store_active_import(ActiveNodeConfigImport {
                    op_id,
                    effective_radio_id: radio_id,
                    needs_post_switchover_sync: false,
                    handle: Some(handle),
                    queue: VecDeque::new(),
                    in_flight: None,
                    pending_repeat_freq_fetch: Some((Box::new(config), sections)),
                    post_switchover_replan: None,
                    contact_custom_names,
                    emit_contacts_changed: sections.contacts,
                    contacts_written: false,
                    total: 0,
                    current: 0,
                });
                Ok(())
            });
        }
        let queue =
            match self.plan_import_queue_for_radio(radio_id, &config, sections, true, false)? {
                Ok(q) => q,
                Err(err) => {
                    emit_import_result(op_id, Err(err), fx);
                    return Ok(());
                }
            };
        let post_switchover_replan =
            if matches!(queue.front(), Some(ImportAction::IdentitySwitchover(_))) {
                let mut sanitized = config;
                sanitized.private_key = None;
                Some((Box::new(sanitized), sections))
            } else {
                None
            };
        let total = queue.len();
        let imp = ActiveNodeConfigImport {
            op_id,
            effective_radio_id: radio_id,
            needs_post_switchover_sync: false,
            handle: None,
            queue,
            in_flight: None,
            pending_repeat_freq_fetch: None,
            post_switchover_replan,
            contact_custom_names,
            emit_contacts_changed: sections.contacts,
            contacts_written: false,
            total,
            current: 0,
        };
        self.with_sq(clock, fx, |this, cx| this.pump_import_actions(imp, cx))
    }

    fn step_import(&mut self, mut imp: ActiveNodeConfigImport, out: CmdOut, cx: &mut Cx) -> AppRes {
        if let Some((config, sections)) = imp.pending_repeat_freq_fetch.take() {
            self.cache_allowed_repeat_freq_reply(out);
            let queue = match self.plan_import_queue_for_radio(
                imp.effective_radio_id,
                &config,
                sections,
                true,
                false,
            )? {
                Ok(q) => q,
                Err(err) => {
                    return self.finish_node_config_import(imp, Err(err), cx);
                }
            };
            imp.post_switchover_replan =
                if matches!(queue.front(), Some(ImportAction::IdentitySwitchover(_))) {
                    let mut sanitized = *config;
                    sanitized.private_key = None;
                    Some((Box::new(sanitized), sections))
                } else {
                    None
                };
            imp.total = queue.len();
            imp.queue = queue;
            return self.pump_import_actions(imp, cx);
        }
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
            ImportAction::PathHashMode(width) => {
                let mode = width.wire_mode();
                let _ = self.persist_active_device_update(|mut d| {
                    d.path_hash_mode = mode;
                    d
                })?;
                cx.fx.push(EngineEffect::Dirty(
                    crate::types::DirtyScopes::DEVICES | crate::types::DirtyScopes::SETTINGS,
                ));
                imp.emit_progress(ConfigImportStep::OtherParameters, cx.fx);
            }
            ImportAction::AutoAdd(cfg) => {
                let _ = self.persist_active_device_update(|mut d| {
                    d.auto_add_config = cfg.bitmask;
                    d.auto_add_max_hops = cfg.max_hops.min(AUTO_ADD_MAX_HOPS_LIMIT);
                    d
                })?;
                cx.fx.push(EngineEffect::Dirty(
                    crate::types::DirtyScopes::DEVICES | crate::types::DirtyScopes::SETTINGS,
                ));
                imp.emit_progress(ConfigImportStep::OtherParameters, cx.fx);
            }
            ImportAction::DefaultFloodScope { name, scope_key } => {
                let saved = scope_key.is_some().then_some(name);
                let _ = self.persist_active_device_update(|mut d| {
                    d.default_flood_scope_name = saved.clone();
                    d
                })?;
                cx.fx.push(EngineEffect::Dirty(
                    crate::types::DirtyScopes::DEVICES | crate::types::DirtyScopes::SETTINGS,
                ));
                imp.emit_progress(ConfigImportStep::OtherParameters, cx.fx);
            }
            ImportAction::TuningParams(_) => {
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
                        preset_path_hash_width: None,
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
            ImportAction::Channel(info) => {
                let name = truncate_node_name(&info.name);
                self.commit_written_channel_slot(
                    radio_id,
                    ChannelInfo {
                        index: info.index,
                        name: name.clone(),
                        secret: info.secret,
                    },
                    !needs_sync,
                    cx.fx,
                )?;
                imp.emit_progress(ConfigImportStep::Channel { name }, cx.fx);
            }
            ImportAction::Contact(c) => {
                imp.contacts_written = true;
                if let Err(err) = self.store.save_contact_from_frame(radio_id.0, &c) {
                    mc1_log!(Level::WARN, "imported contact local save failed; next sync will reconcile", pub error = %err);
                } else if let Some(custom_name) = imp.contact_custom_names.get(&c.public_key)
                    && let Ok(Some(saved)) = self
                        .store
                        .fetch_contact_without_avatar_by_public_key(radio_id.0, &c.public_key)
                {
                    let _ = self.store.update_contact_local_fields(
                        saved.id,
                        ContactLocalFieldsPatch {
                            nickname: ContactNicknameUpdate::Set(custom_name.clone()),
                            is_blocked: None,
                            is_favorite: None,
                            clear_remote_cli: false,
                            is_pinned: None,
                            is_muted: None,
                            ocv: None,
                        },
                    );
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
        imp.emit_progress(ConfigImportStep::PrivateKey, cx.fx);
        if let Some((replan_cfg, replan_sections)) = imp.post_switchover_replan.take() {
            match self.plan_import_queue_for_radio(
                effective_radio_id,
                &replan_cfg,
                replan_sections,
                false,
                true,
            )? {
                Ok(queue) => {
                    imp.queue = queue;
                    imp.total = imp.current.saturating_add(imp.queue.len());
                }
                Err(err) => {
                    return self.finish_node_config_import(imp, Err(err), cx);
                }
            }
        }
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
                    if self.session().is_none() {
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
            cx.fx
                .push(EngineEffect::Dirty(crate::types::DirtyScopes::CONTACTS));
        }
        if result.is_err() {
            emit_import_result(op_id, result.clone(), cx.fx);
        }
        if needs_sync && self.session().is_some() {
            self.start_established_session(radio_id, cx)?;
        }
        if result.is_ok() {
            emit_import_result(op_id, result, cx.fx);
        }
        Ok(())
    }

    pub(crate) fn purge_node_config_secrets_on_lock(&mut self, cx: &mut Cx) {
        let op = self
            .session_mut()
            .and_then(|s| s.settings.node_config.active.take_if(|op| op.is_secret()));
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
        let recover_rid = self.session().and_then(|s| match &s.lifecycle {
            SessionLifecycle::PostSwitchoverImport => post_rid,
            _ => None,
        });
        if resume_post_switchover
            && let Some(rid) = recover_rid
            && let Err(err) = self.start_established_session(rid, cx)
        {
            let _ = self.teardown_active_connection(true, false, None, cx.fx);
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::connection::tests::{
        ack_writes, clk, ready_engine_with_other_params, rx, send_frames,
    };
    use crate::node_config_planner::{NodeConfigContact, NodeConfigRadioSettings};
    use crate::types::EngineInput;
    use meshcore::{CommandCode, ContactFlags, ContactType, MeshPath, ResponseCode};

    #[test]
    fn node_config_exports_and_imports_v2_fields_and_contact_custom_name() {
        let (_dir, store, mut engine, g, rid) =
            ready_engine_with_other_params([0x51; 32], [0; 4], false);
        let peer_pk = [0x99; 32];
        let peer = MeshContact {
            public_key: peer_pk,
            contact_type: ContactType::Chat,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: "Alice".into(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };
        store.save_contact_from_frame(rid.0, &peer).unwrap();
        let saved_peer = store
            .fetch_contact_without_avatar_by_public_key(rid.0, &peer_pk)
            .unwrap()
            .unwrap();
        store
            .update_contact_local_fields(
                saved_peer.id,
                ContactLocalFieldsPatch {
                    nickname: ContactNicknameUpdate::Set("Ali-Alias".into()),
                    is_blocked: None,
                    is_favorite: None,
                    clear_remote_cli: false,
                    is_pinned: None,
                    is_muted: None,
                    ocv: None,
                },
            )
            .unwrap();
        store
            .update_connection_device(rid.0, |mut d| {
                d.path_hash_mode = 2;
                Some(d)
            })
            .unwrap();

        let fx0 = engine
            .step(
                EngineInput::ExportNodeConfig {
                    op_id: RemoteOpId(901),
                    sections: ConfigSections {
                        other_settings: true,
                        radio_settings: true,
                        contacts: true,
                        ..ConfigSections::default()
                    },
                },
                clk(500),
            )
            .unwrap();
        let f0 = send_frames(&fx0);
        assert_eq!(f0[0].2[0], CommandCode::GetAutoAddConfig.as_byte());
        ack_writes(&mut engine, &fx0, 505);
        let fx1 = rx(
            &mut engine,
            g,
            vec![ResponseCode::AutoAddConfig.as_byte(), 0x05, 3],
            510,
        );
        assert_eq!(
            send_frames(&fx1)[0].2[0],
            CommandCode::GetDefaultFloodScope.as_byte()
        );
        ack_writes(&mut engine, &fx1, 515);
        let mut scope_frame = vec![ResponseCode::DefaultFloodScope.as_byte()];
        let mut name_buf = [0u8; 31];
        name_buf[..4].copy_from_slice(b"#bay");
        scope_frame.extend_from_slice(&name_buf);
        scope_frame.extend_from_slice(&[0xAB; 16]);
        let fx_tp = rx(&mut engine, g, scope_frame, 520);
        assert_eq!(
            send_frames(&fx_tp)[0].2[0],
            CommandCode::GetTuningParams.as_byte()
        );
        ack_writes(&mut engine, &fx_tp, 522);
        let mut tp_frame = vec![ResponseCode::TuningParams.as_byte()];
        tp_frame.extend_from_slice(&500u32.to_le_bytes());
        tp_frame.extend_from_slice(&1250u32.to_le_bytes());
        let fx2 = rx(&mut engine, g, tp_frame, 524);
        assert_eq!(
            send_frames(&fx2)[0].2[0],
            CommandCode::GetContacts.as_byte()
        );
        ack_writes(&mut engine, &fx2, 525);
        let _ = rx(
            &mut engine,
            g,
            vec![ResponseCode::ContactStart.as_byte(), 0, 0, 0, 0],
            530,
        );
        let mut cf = vec![ResponseCode::Contact.as_byte()];
        cf.extend_from_slice(&peer_pk);
        cf.push(ContactType::Chat.as_byte());
        cf.push(0);
        cf.push(0xFF);
        cf.extend_from_slice(&[0u8; 64]);
        let mut nbuf = [0u8; 32];
        nbuf[..5].copy_from_slice(b"Alice");
        cf.extend_from_slice(&nbuf);
        cf.extend_from_slice(&100u32.to_le_bytes());
        cf.extend_from_slice(&0i32.to_le_bytes());
        cf.extend_from_slice(&0i32.to_le_bytes());
        cf.extend_from_slice(&100u32.to_le_bytes());
        let _ = rx(&mut engine, g, cf, 535);
        let mut end = vec![ResponseCode::ContactEnd.as_byte()];
        end.extend_from_slice(&100u32.to_le_bytes());
        let fx_done = rx(&mut engine, g, end, 540);
        let exported = fx_done
            .iter()
            .find_map(|x| match x {
                EngineEffect::Op(crate::types::OpCompletion::NodeConfigExported {
                    op_id: RemoteOpId(901),
                    result: Ok(cfg),
                }) => Some(cfg.clone()),
                _ => None,
            })
            .expect("exported config");
        assert_eq!(exported.path_hash_mode, Some(2));
        assert_eq!(exported.client_repeat, Some(false));
        assert_eq!(
            exported.auto_add,
            Some(NodeConfigAutoAddSettings {
                auto_add_config: 0x05,
                auto_add_max_hops: 3,
            })
        );
        assert_eq!(exported.default_flood_scope.as_deref(), Some("#bay"));
        assert_eq!(
            exported.tuning_params,
            Some(NodeConfigTuningParams {
                rx_delay_base_milli: 500,
                airtime_factor_milli: 1250,
            })
        );
        assert_eq!(
            exported.contacts.as_ref().unwrap()[0]
                .custom_name
                .as_deref(),
            Some("Ali-Alias")
        );

        engine
            .session_mut()
            .unwrap()
            .settings
            .allowed_repeat_freq_ranges = Some(vec![(869_500, 869_550)]);
        let bob_pk = [0x88; 32];
        let import_cfg = NodeConfig {
            path_hash_mode: Some(1),
            client_repeat: Some(true),
            auto_add: Some(NodeConfigAutoAddSettings {
                auto_add_config: 0x03,
                auto_add_max_hops: 4,
            }),
            default_flood_scope: Some("#west".into()),
            tuning_params: Some(NodeConfigTuningParams {
                rx_delay_base_milli: 250,
                airtime_factor_milli: 1500,
            }),
            radio_settings: Some(NodeConfigRadioSettings {
                frequency: 869_525,
                bandwidth: 62_500,
                spreading_factor: 7,
                coding_rate: 8,
                tx_power: 20,
            }),
            contacts: Some(vec![NodeConfigContact {
                contact_type: ContactType::Chat.as_byte(),
                name: "Bob".into(),
                custom_name: Some("Bobby".into()),
                public_key: encode_hex_lower(&bob_pk),
                flags: 0,
                latitude: "0".into(),
                longitude: "0".into(),
                last_advert: 200,
                last_modified: 200,
                out_path: None,
                path_hash_mode: None,
            }]),
            ..NodeConfig::default()
        };

        let mut pending = send_frames(
            &engine
                .step(
                    EngineInput::ImportNodeConfig {
                        op_id: RemoteOpId(902),
                        config: Box::new(import_cfg),
                        sections: ConfigSections {
                            other_settings: true,
                            radio_settings: true,
                            contacts: true,
                            ..ConfigSections::default()
                        },
                    },
                    clk(600),
                )
                .unwrap(),
        );
        let mut opcodes = Vec::new();
        let mut set_radio_repeat = None;
        let mut t = 610u64;
        while !pending.is_empty() {
            let frames = std::mem::take(&mut pending);
            for (lg, wid, bytes) in frames {
                opcodes.push(bytes[0]);
                if bytes[0] == CommandCode::SetRadio.as_byte() {
                    set_radio_repeat = bytes.get(11).copied();
                }
                let _ = engine
                    .step(
                        EngineInput::WriteCompleted {
                            generation: lg,
                            write_id: wid,
                            outcome: crate::types::WriteOutcome::Acked,
                        },
                        clk(t),
                    )
                    .unwrap();
                t += 5;
                let fx_r = rx(&mut engine, g, vec![ResponseCode::Ok.as_byte()], t);
                pending.extend(send_frames(&fx_r));
                t += 5;
            }
        }
        assert!(opcodes.contains(&CommandCode::SetPathHashMode.as_byte()));
        assert!(opcodes.contains(&CommandCode::SetAutoAddConfig.as_byte()));
        assert!(opcodes.contains(&CommandCode::SetDefaultFloodScope.as_byte()));
        assert!(opcodes.contains(&CommandCode::SetTuningParams.as_byte()));
        assert_eq!(set_radio_repeat, Some(1));
        let dev = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
        assert_eq!(dev.path_hash_mode, 1);
        assert_eq!(dev.auto_add_config, 0x03);
        assert_eq!(dev.auto_add_max_hops, 4);
        assert_eq!(dev.default_flood_scope_name.as_deref(), Some("#west"));
        assert!(dev.client_repeat);
        let bob = store
            .fetch_contact_without_avatar_by_public_key(rid.0, &bob_pk)
            .unwrap()
            .expect("Bob saved");
        assert_eq!(bob.nickname.as_deref(), Some("Bobby"));
    }

    #[test]
    fn post_switchover_node_config_import_replans_and_writes_channels_and_contacts_for_target_radio()
     {
        let (_dir, store, mut engine, g, old_rid) =
            ready_engine_with_other_params([0x52; 32], [0; 4], false);
        let shared_contact_pk = [0xAA; 32];
        let shared_contact = MeshContact {
            public_key: shared_contact_pk,
            contact_type: ContactType::Chat,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: "SharedPeer".into(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };
        store
            .save_contact_from_frame(old_rid.0, &shared_contact)
            .unwrap();

        let new_priv = [0x33u8; 64];
        let mut scalar = [0u8; 32];
        scalar.copy_from_slice(&new_priv[..32]);
        let new_pub = curve25519_dalek::edwards::EdwardsPoint::mul_base_clamped(scalar)
            .compress()
            .to_bytes();

        let target_info = meshcore::SelfInfo {
            advertisement_type: ContactType::Chat,
            tx_power: 20,
            max_tx_power: 22,
            public_key: new_pub,
            latitude_e6: 0,
            longitude_e6: 0,
            other_params: meshcore::OtherParamsConfig::default(),
            radio_frequency_khz: 910_525,
            radio_bandwidth_hz: 62_500,
            radio_spreading_factor: 11,
            radio_coding_rate: 5,
            name: "TargetRadio".into(),
        };
        let target_caps = meshcore::DeviceCapabilities {
            firmware_version: 14,
            max_contacts: 100,
            max_channels: 8,
            ble_pin: 0,
            firmware_build: "2026".into(),
            model: "Test".into(),
            version: "v1.19.0".into(),
            client_repeat: false,
            path_hash_mode: 0,
        };
        let target_rid = RadioId(
            store
                .connect_radio(None, &target_info, &target_caps, 1_700_000_000_000)
                .unwrap()
                .device
                .radio_id,
        );
        store
            .update_connection_device(target_rid.0, |mut d| {
                d.pairing_state = mc1_store::backup::dto::PairingState::ImportedUnpaired;
                Some(d)
            })
            .unwrap();
        assert_ne!(target_rid, old_rid);
        store
            .save_contact_from_frame(target_rid.0, &shared_contact)
            .unwrap();
        let cfg = NodeConfig {
            private_key: Some(SecretString::new(encode_hex_lower(&new_priv))),
            channels: Some(vec![NodeConfigChannel {
                name: "Public".into(),
                secret: encode_hex_lower(&[0x11; 16]),
            }]),
            contacts: Some(vec![NodeConfigContact {
                contact_type: ContactType::Chat.as_byte(),
                name: "SharedPeer".into(),
                custom_name: Some("PostSwitchAlias".into()),
                public_key: encode_hex_lower(&shared_contact_pk),
                flags: 0,
                latitude: "0".into(),
                longitude: "0".into(),
                last_advert: 100,
                last_modified: 100,
                out_path: None,
                path_hash_mode: None,
            }]),
            ..NodeConfig::default()
        };

        let mut pending = send_frames(
            &engine
                .step(
                    EngineInput::ImportNodeConfig {
                        op_id: RemoteOpId(905),
                        config: Box::new(cfg),
                        sections: ConfigSections {
                            node_identity: true,
                            channels: true,
                            contacts: true,
                            ..ConfigSections::default()
                        },
                    },
                    clk(700),
                )
                .unwrap(),
        );
        let mut saw_set_channel = false;
        let mut saw_update_contact = false;
        let mut t = 710u64;
        for _ in 0..40 {
            if pending.is_empty() {
                break;
            }
            let frames = std::mem::take(&mut pending);
            for (lg, wid, bytes) in frames {
                let op = CommandCode::from_byte(bytes[0]).unwrap();
                if op == CommandCode::SetChannel {
                    saw_set_channel = true;
                }
                if op == CommandCode::UpdateContact {
                    saw_update_contact = true;
                }
                let _ = engine
                    .step(
                        EngineInput::WriteCompleted {
                            generation: lg,
                            write_id: wid,
                            outcome: crate::types::WriteOutcome::Acked,
                        },
                        clk(t),
                    )
                    .unwrap();
                t += 5;
                let replies = match op {
                    CommandCode::GetMessage => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                    CommandCode::AppStart => {
                        let mut si = vec![ResponseCode::SelfInfo.as_byte(), 1, 20, 22];
                        si.extend_from_slice(&new_pub);
                        si.extend_from_slice(&[0u8; 8]);
                        si.extend_from_slice(&[0u8; 4]);
                        si.extend_from_slice(&910_525u32.to_le_bytes());
                        si.extend_from_slice(&62_500u32.to_le_bytes());
                        si.extend_from_slice(&[11, 5]);
                        si.extend_from_slice(b"Switched");
                        vec![si]
                    }
                    CommandCode::GetTime => {
                        let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                        f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                        vec![f]
                    }
                    CommandCode::GetAutoAddConfig => {
                        vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
                    }
                    CommandCode::ExportPrivateKey => vec![vec![ResponseCode::Disabled.as_byte()]],
                    CommandCode::GetContacts => {
                        let mut cf = vec![ResponseCode::Contact.as_byte()];
                        cf.extend_from_slice(&shared_contact_pk);
                        cf.push(ContactType::Chat.as_byte());
                        cf.push(0);
                        cf.push(0xFF);
                        cf.extend_from_slice(&[0u8; 64]);
                        let mut nbuf = [0u8; 32];
                        nbuf[..10].copy_from_slice(b"SharedPeer");
                        cf.extend_from_slice(&nbuf);
                        cf.extend_from_slice(&100u32.to_le_bytes());
                        cf.extend_from_slice(&0i32.to_le_bytes());
                        cf.extend_from_slice(&0i32.to_le_bytes());
                        cf.extend_from_slice(&100u32.to_le_bytes());
                        let mut end = vec![ResponseCode::ContactEnd.as_byte()];
                        end.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                        vec![
                            vec![ResponseCode::ContactStart.as_byte(), 1, 0, 0, 0],
                            cf,
                            end,
                        ]
                    }
                    CommandCode::GetChannel => {
                        let mut f = vec![ResponseCode::ChannelInfo.as_byte(), 0];
                        let mut nb = [0u8; 32];
                        nb[..6].copy_from_slice(b"Public");
                        f.extend_from_slice(&nb);
                        f.extend_from_slice(&[0x11; 16]);
                        vec![f]
                    }
                    _ => vec![vec![ResponseCode::Ok.as_byte()]],
                };
                for r in replies {
                    let fx_r = rx(&mut engine, g, r, t);
                    pending.extend(send_frames(&fx_r));
                    t += 5;
                }
            }
        }
        assert!(
            saw_set_channel,
            "post-switchover import must write channel slots instead of skipping pre-switchover SQLite matches"
        );
        assert!(
            saw_update_contact,
            "post-switchover import must write contacts instead of skipping pre-switchover SQLite matches"
        );
        let new_rid = engine.active().unwrap().radio_id().unwrap();
        assert_ne!(new_rid, old_rid);
        let saved = store
            .fetch_contact_without_avatar_by_public_key(new_rid.0, &shared_contact_pk)
            .unwrap()
            .expect("contact persisted under post-switchover radio_id");
        assert_eq!(saved.nickname.as_deref(), Some("PostSwitchAlias"));
    }
}
