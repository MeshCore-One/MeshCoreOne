use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, OpError, push_ok};
use crate::link_dispatch::{CommandTag, RemoteCliStep};
use crate::link_types::MeshRequestPriority;
use crate::radio_cli::is_secret_cli_command;
use crate::radio_link::{CommandHandle, CommandOutput, OutboundRoomPeer, RouteRepairPolicy};
use crate::remote_ops::LookupFailure;
use crate::remote_parsers::{
    ClockSyncOutcome, FIRMWARE_REGION_NULL_TOKEN, MAX_REGION_ENTRIES, MAX_REGION_NAME_BYTES,
    MAX_SENSOR_SETTINGS_PAGES, ParsedDefaultScope, REGION_FETCH_CLI_TIMEOUT_MS,
    RegionMutationOutcome, RegionRemoveOutcome, RepeaterRegionEntry, SensorSetting,
    UNSCOPED_REGION_NAME, classify_clock_sync_response, classify_no_reply_command,
    classify_remote_advert_response, format_sensor_set_command, is_admin_password_change_command,
    is_default_scope_set_reply, is_password_change_successful, is_remote_region_load_command,
    parse_default_scope_reply, parse_region_get_reply, parse_region_home_reply,
    parse_region_name_list_reply, parse_region_tree_prefix, parse_remote_clock_reading,
    parse_room_allow_read_only_reply, parse_room_guest_password_reply, parse_sensor_get_value,
    parse_sensor_settings_page, reconstruct_region_tree, region_names_match,
    rewrite_remote_cli_command, strip_cli_error_prefix, strip_leading_cli_spaces,
    strip_region_hash, validate_region_token, validate_remote_password_length,
    validate_sensor_command, validate_sensor_setting_reply,
};
use crate::remote_timeout::{
    DEFAULT_CLI_TIMEOUT_MS, FIRE_AND_FORGET_CLI_MS, RECIPROCAL_PATH_SETTLE_DELAY_MS, cli_timeout_ms,
};
use crate::secret_store::{RemoteOpId, SecretScope};
use crate::types::{EngineClock, EngineEffect, RemoteCliOperation, RemoteCliOutput, SecretString};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, REMOTE_NODE_ROLE_ROOM_SERVER, REMOTE_NODE_ROLE_SENSOR,
    ROOM_PERMISSION_ADMIN, ROOM_PERMISSION_GUEST,
};
use mc1_store::{log_redaction, mc1_log};
use meshcore::protocol_limits::MAX_DIRECT_MESSAGE_LENGTH;
use meshcore::{
    CliResponse, Command, ContactType, InboundPacket, TextType, is_plausible_response,
    is_read_only_query, split_echoed_prefix,
};
use std::collections::{BTreeSet, VecDeque};
use tracing::Level;

pub(crate) fn emit_cli_done(
    fx: &mut Fx,
    op_id: RemoteOpId,
    public_key: PublicKey,
    result: Result<String, OpError>,
) -> AppRes {
    push_ok(
        fx,
        EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
            op_id,
            public_key,
            result,
        }),
    )
}

pub(crate) fn emit_typed_cli_done(
    fx: &mut Fx,
    op_id: RemoteOpId,
    public_key: PublicKey,
    result: Result<RemoteCliOutput, OpError>,
) -> AppRes {
    push_ok(
        fx,
        EngineEffect::Op(crate::types::OpCompletion::TypedRemoteCliCompleted {
            op_id,
            public_key,
            result,
        }),
    )
}

pub(crate) fn emit_cli_error(fx: &mut Fx, op: &QueuedCliOp, err: OpError) -> AppRes {
    match op.completion {
        CliCompletionMode::Raw => emit_cli_done(fx, op.op_id, op.public_key, Err(err)),
        CliCompletionMode::Typed(_) => emit_typed_cli_done(fx, op.op_id, op.public_key, Err(err)),
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub(crate) struct CliRequestId(pub(crate) u64);

#[derive(Default)]
pub(crate) struct PeerCliQueue {
    pub(crate) active: Option<ActiveCliExchange>,
    pub(crate) queued: VecDeque<QueuedCliOp>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum CliTargetKind {
    RemoteAdmin { role: u8 },
    RoomMembership,
    ChatContact,
}

impl CliTargetKind {
    const fn is_chat_contact(self) -> bool {
        matches!(self, Self::ChatContact)
    }

    const fn is_room_server(self) -> bool {
        matches!(
            self,
            Self::RoomMembership
                | Self::RemoteAdmin {
                    role: REMOTE_NODE_ROLE_ROOM_SERVER
                }
        )
    }

    const fn contact_type(self) -> Option<ContactType> {
        match self {
            Self::RoomMembership
            | Self::RemoteAdmin {
                role: REMOTE_NODE_ROLE_ROOM_SERVER,
            } => Some(ContactType::Room),
            Self::RemoteAdmin {
                role: REMOTE_NODE_ROLE_REPEATER,
            } => Some(ContactType::Repeater),
            Self::RemoteAdmin {
                role: REMOTE_NODE_ROLE_SENSOR,
            } => Some(ContactType::Sensor),
            Self::RemoteAdmin { .. } => None,
            Self::ChatContact => Some(ContactType::Chat),
        }
    }

    const fn secret_scope(self) -> Option<SecretScope> {
        match self {
            Self::RemoteAdmin { .. } => Some(SecretScope::RemoteAdmin),
            Self::RoomMembership => Some(SecretScope::RoomMember),
            Self::ChatContact => None,
        }
    }
}

pub(crate) enum SensorSetStage {
    Writing,
    VerifyingReadback,
}

pub(crate) enum RegionRemoveStage {
    Removing,
    ClearingDefaultScope,
    Saving,
}

pub(crate) enum RegionFetchStage {
    Dump,
    ListAllowed,
    ListDenied,
    GetDetails {
        current_name: String,
        current_flood_allowed: bool,
        pending: VecDeque<(String, bool)>,
    },
    GetHome,
}

pub(crate) enum TypedCliWorkflow {
    FetchSensorSettings {
        offset: u32,
        expected_total: Option<u32>,
        settings: Vec<SensorSetting>,
        seen_keys: BTreeSet<String>,
        visited_offsets: BTreeSet<u32>,
        pages_fetched: u32,
    },
    SetSensorSetting {
        key: String,
        value: String,
        verify_readback: bool,
        stage: SensorSetStage,
    },
    FetchRegions {
        stage: RegionFetchStage,
        entries: Vec<RepeaterRegionEntry>,
        seen_names: BTreeSet<String>,
        listed_names: Vec<(String, bool)>,
        home_known: bool,
    },
    FetchRegionDefaultScope,
    SetRegionFlood {
        save_to_flash: bool,
        saving: bool,
    },
    SetRegionDefaultScope {
        expected_name: Option<String>,
    },
    PutRegion {
        save_to_flash: bool,
        saving: bool,
    },
    RemoveRegion {
        clear_default_scope: bool,
        save_to_flash: bool,
        stage: RegionRemoveStage,
    },
    SaveRegions,
    GetRoomGuestPassword,
    SetRoomGuestPassword,
    GetRoomAllowReadOnly,
    SetRoomAllowReadOnly,
    ChangeAdminPassword,
    FetchRemoteClock,
    SyncRemoteClock,
    ForceRemoteAdvert,
    NoReplyAction,
}

pub(crate) enum CliCompletionMode {
    Raw,
    Typed(Box<TypedCliWorkflow>),
}

struct NextCliStep {
    command: SecretString,
    timeout_ms: u64,
    accepts_any_response: bool,
    is_no_reply: bool,
}

enum TypedStepTransition {
    Continue {
        next: NextCliStep,
        workflow: TypedCliWorkflow,
    },
    Finish {
        result: Result<RemoteCliOutput, OpError>,
        delete_target_secret: bool,
        disconnect_session: bool,
    },
}

fn finish_typed(result: Result<RemoteCliOutput, OpError>) -> TypedStepTransition {
    TypedStepTransition::Finish {
        result,
        delete_target_secret: false,
        disconnect_session: false,
    }
}

fn parse_ok_or_rejected(reply: &str) -> Result<(), OpError> {
    match CliResponse::parse(reply, None) {
        CliResponse::Ok => Ok(()),
        CliResponse::Error(msg) | CliResponse::UnknownCommand(msg) => Err(
            OpError::RadioCliRejected(strip_cli_error_prefix(&msg).to_owned()),
        ),
        _ => Err(OpError::InvalidResponse),
    }
}

fn map_sensor_write_error(err: OpError, verifying: bool) -> OpError {
    if matches!(err, OpError::Cancelled | OpError::DeviceLocked) {
        return err;
    }
    if verifying {
        return OpError::SensorOutcomeUnknown;
    }
    match err {
        OpError::NotConnected
        | OpError::PermissionDenied
        | OpError::SessionNotFound
        | OpError::Busy
        | OpError::InvalidSensorSetting
        | OpError::SensorSettingRejected => err,
        _ => OpError::SensorOutcomeUnknown,
    }
}

fn contains_ascii_ci(haystack: &str, needle: &str) -> bool {
    let h = haystack.as_bytes();
    let n = needle.as_bytes();
    !n.is_empty() && h.windows(n.len()).any(|w| w.eq_ignore_ascii_case(n))
}

fn step_sensor_settings_page(
    reply: &str,
    offset: u32,
    mut expected_total: Option<u32>,
    mut settings: Vec<SensorSetting>,
    mut seen_keys: BTreeSet<String>,
    mut visited_offsets: BTreeSet<u32>,
    pages_fetched: u32,
) -> TypedStepTransition {
    let page = match parse_sensor_settings_page(reply, offset) {
        Ok(page) => page,
        Err(err) => return finish_typed(Err(err)),
    };
    if expected_total.is_some_and(|total| total != page.total) {
        return finish_typed(Err(OpError::InvalidResponse));
    }
    expected_total = Some(page.total);
    let next_pages = pages_fetched.saturating_add(1);
    for setting in page.settings {
        if !seen_keys.insert(setting.key.clone()) {
            return finish_typed(Err(OpError::InvalidResponse));
        }
        settings.push(setting);
    }
    match page.next {
        None => finish_typed(Ok(RemoteCliOutput::SensorSettings(settings))),
        Some(next_offset) => {
            if next_offset <= offset
                || next_pages >= MAX_SENSOR_SETTINGS_PAGES
                || !visited_offsets.insert(next_offset)
            {
                return finish_typed(Err(OpError::InvalidResponse));
            }
            TypedStepTransition::Continue {
                next: NextCliStep {
                    command: SecretString::from(format!("sensor list {next_offset}")),
                    timeout_ms: DEFAULT_CLI_TIMEOUT_MS,
                    accepts_any_response: true,
                    is_no_reply: false,
                },
                workflow: TypedCliWorkflow::FetchSensorSettings {
                    offset: next_offset,
                    expected_total,
                    settings,
                    seen_keys,
                    visited_offsets,
                    pages_fetched: next_pages,
                },
            }
        }
    }
}

fn step_region_mutation(
    reply: &str,
    save_to_flash: bool,
    saving: bool,
    make_saving: impl FnOnce() -> TypedCliWorkflow,
) -> TypedStepTransition {
    if let Err(err) = parse_ok_or_rejected(reply) {
        return finish_typed(Err(err));
    }
    if saving {
        return finish_typed(Ok(RemoteCliOutput::RegionMutated(RegionMutationOutcome {
            saved_to_flash: true,
        })));
    }
    if save_to_flash {
        TypedStepTransition::Continue {
            next: NextCliStep {
                command: SecretString::from("region save"),
                timeout_ms: DEFAULT_CLI_TIMEOUT_MS,
                accepts_any_response: false,
                is_no_reply: false,
            },
            workflow: make_saving(),
        }
    } else {
        finish_typed(Ok(RemoteCliOutput::RegionMutated(RegionMutationOutcome {
            saved_to_flash: false,
        })))
    }
}

fn step_region_remove(
    reply: &str,
    clear_default_scope: bool,
    save_to_flash: bool,
    stage: RegionRemoveStage,
) -> TypedStepTransition {
    match stage {
        RegionRemoveStage::Removing => match CliResponse::parse(reply, None) {
            CliResponse::Ok => {
                if clear_default_scope {
                    TypedStepTransition::Continue {
                        next: NextCliStep {
                            command: SecretString::from(format!(
                                "region default {FIRMWARE_REGION_NULL_TOKEN}"
                            )),
                            timeout_ms: DEFAULT_CLI_TIMEOUT_MS,
                            accepts_any_response: true,
                            is_no_reply: false,
                        },
                        workflow: TypedCliWorkflow::RemoveRegion {
                            clear_default_scope,
                            save_to_flash,
                            stage: RegionRemoveStage::ClearingDefaultScope,
                        },
                    }
                } else if save_to_flash {
                    TypedStepTransition::Continue {
                        next: NextCliStep {
                            command: SecretString::from("region save"),
                            timeout_ms: DEFAULT_CLI_TIMEOUT_MS,
                            accepts_any_response: false,
                            is_no_reply: false,
                        },
                        workflow: TypedCliWorkflow::RemoveRegion {
                            clear_default_scope,
                            save_to_flash,
                            stage: RegionRemoveStage::Saving,
                        },
                    }
                } else {
                    finish_typed(Ok(RemoteCliOutput::RegionRemoved(
                        RegionRemoveOutcome::Removed {
                            saved_to_flash: false,
                        },
                    )))
                }
            }
            _ if contains_ascii_ci(reply, "not empty") => finish_typed(Ok(
                RemoteCliOutput::RegionRemoved(RegionRemoveOutcome::NotEmpty),
            )),
            _ if contains_ascii_ci(reply, "not found")
                || contains_ascii_ci(reply, "unknown region") =>
            {
                finish_typed(Ok(RemoteCliOutput::RegionRemoved(
                    RegionRemoveOutcome::UnknownRegion,
                )))
            }
            _ => finish_typed(Ok(RemoteCliOutput::RegionRemoved(
                RegionRemoveOutcome::Failed,
            ))),
        },
        RegionRemoveStage::ClearingDefaultScope => {
            if is_default_scope_set_reply(reply)
                && parse_default_scope_reply(reply) == Some(ParsedDefaultScope::Cleared)
            {
                finish_typed(Ok(RemoteCliOutput::RegionRemoved(
                    RegionRemoveOutcome::Removed {
                        saved_to_flash: true,
                    },
                )))
            } else {
                finish_typed(parse_ok_or_rejected(reply).and(Err(OpError::InvalidResponse)))
            }
        }
        RegionRemoveStage::Saving => finish_typed(parse_ok_or_rejected(reply).map(|()| {
            RemoteCliOutput::RegionRemoved(RegionRemoveOutcome::Removed {
                saved_to_flash: true,
            })
        })),
    }
}

fn step_sensor_setting_write(
    reply: &str,
    key: String,
    value: String,
    verify_readback: bool,
    stage: SensorSetStage,
) -> TypedStepTransition {
    match stage {
        SensorSetStage::Writing => match validate_sensor_setting_reply(reply) {
            Ok(()) if verify_readback => TypedStepTransition::Continue {
                next: NextCliStep {
                    command: SecretString::from(format!("sensor get {key}")),
                    timeout_ms: DEFAULT_CLI_TIMEOUT_MS,
                    accepts_any_response: true,
                    is_no_reply: false,
                },
                workflow: TypedCliWorkflow::SetSensorSetting {
                    key,
                    value,
                    verify_readback,
                    stage: SensorSetStage::VerifyingReadback,
                },
            },
            Ok(()) => finish_typed(Ok(RemoteCliOutput::SensorSetting(SensorSetting {
                key,
                value,
            }))),
            Err(OpError::SensorSettingRejected) => {
                finish_typed(Err(OpError::SensorSettingRejected))
            }
            Err(_) => finish_typed(Err(OpError::SensorOutcomeUnknown)),
        },
        SensorSetStage::VerifyingReadback => match parse_sensor_get_value(reply) {
            Ok(Some(actual)) if actual == value => {
                finish_typed(Ok(RemoteCliOutput::SensorSetting(SensorSetting {
                    key,
                    value,
                })))
            }
            _ => finish_typed(Err(OpError::SensorOutcomeUnknown)),
        },
    }
}

fn step_fetch_regions_next_detail_or_finish(
    entries: Vec<RepeaterRegionEntry>,
    seen_names: BTreeSet<String>,
    listed_names: Vec<(String, bool)>,
    home_known: bool,
    mut pending: VecDeque<(String, bool)>,
) -> TypedStepTransition {
    if let Some((name, flood_allowed)) = pending.pop_front() {
        let cmd = format!("region get {name}");
        return TypedStepTransition::Continue {
            next: NextCliStep {
                command: SecretString::from(cmd),
                timeout_ms: REGION_FETCH_CLI_TIMEOUT_MS,
                accepts_any_response: true,
                is_no_reply: false,
            },
            workflow: TypedCliWorkflow::FetchRegions {
                stage: RegionFetchStage::GetDetails {
                    current_name: name,
                    current_flood_allowed: flood_allowed,
                    pending,
                },
                entries,
                seen_names,
                listed_names,
                home_known,
            },
        };
    }
    if !home_known {
        return TypedStepTransition::Continue {
            next: NextCliStep {
                command: SecretString::from("region home"),
                timeout_ms: REGION_FETCH_CLI_TIMEOUT_MS,
                accepts_any_response: true,
                is_no_reply: false,
            },
            workflow: TypedCliWorkflow::FetchRegions {
                stage: RegionFetchStage::GetHome,
                entries,
                seen_names,
                listed_names,
                home_known,
            },
        };
    }
    finish_typed(Ok(RemoteCliOutput::Regions(reconstruct_region_tree(
        entries, None,
    ))))
}

fn step_fetch_regions(
    reply: &str,
    stage: RegionFetchStage,
    mut entries: Vec<RepeaterRegionEntry>,
    mut seen_names: BTreeSet<String>,
    mut listed_names: Vec<(String, bool)>,
    home_known: bool,
) -> TypedStepTransition {
    match stage {
        RegionFetchStage::Dump => {
            let Some(parsed) = parse_region_tree_prefix(reply) else {
                return finish_typed(Err(OpError::InvalidResponse));
            };
            if !parsed.truncated {
                return finish_typed(Ok(RemoteCliOutput::Regions(parsed.entries)));
            }
            let home_found = parsed.entries.iter().any(|e| e.is_home);
            for entry in &parsed.entries {
                seen_names.insert(strip_region_hash(&entry.name).to_owned());
            }
            entries = parsed.entries;
            TypedStepTransition::Continue {
                next: NextCliStep {
                    command: SecretString::from("region list allowed"),
                    timeout_ms: REGION_FETCH_CLI_TIMEOUT_MS,
                    accepts_any_response: true,
                    is_no_reply: false,
                },
                workflow: TypedCliWorkflow::FetchRegions {
                    stage: RegionFetchStage::ListAllowed,
                    entries,
                    seen_names,
                    listed_names,
                    home_known: home_found,
                },
            }
        }
        RegionFetchStage::ListAllowed => {
            let Ok(names) = parse_region_name_list_reply(reply) else {
                return finish_typed(Ok(RemoteCliOutput::Regions(reconstruct_region_tree(
                    entries, None,
                ))));
            };
            for name in names {
                listed_names.push((name, true));
            }
            TypedStepTransition::Continue {
                next: NextCliStep {
                    command: SecretString::from("region list denied"),
                    timeout_ms: REGION_FETCH_CLI_TIMEOUT_MS,
                    accepts_any_response: true,
                    is_no_reply: false,
                },
                workflow: TypedCliWorkflow::FetchRegions {
                    stage: RegionFetchStage::ListDenied,
                    entries,
                    seen_names,
                    listed_names,
                    home_known,
                },
            }
        }
        RegionFetchStage::ListDenied => {
            if let Ok(names) = parse_region_name_list_reply(reply) {
                for name in names {
                    listed_names.push((name, false));
                }
            }
            let mut queued = BTreeSet::new();
            let mut pending = VecDeque::new();
            for (name, flood_allowed) in &listed_names {
                let norm = strip_region_hash(name).to_owned();
                if !seen_names.contains(&norm)
                    && queued.insert(norm.clone())
                    && pending.len() < MAX_REGION_ENTRIES
                {
                    pending.push_back((norm, *flood_allowed));
                }
            }
            step_fetch_regions_next_detail_or_finish(
                entries,
                seen_names,
                listed_names,
                home_known,
                pending,
            )
        }
        RegionFetchStage::GetDetails {
            current_name,
            current_flood_allowed,
            pending,
        } => {
            if let Some(detail) = parse_region_get_reply(reply) {
                let norm = strip_region_hash(&detail.name).to_owned();
                if seen_names.insert(norm.clone()) {
                    entries.push(RepeaterRegionEntry {
                        name: norm,
                        parent_name: detail.parent_name,
                        depth: 1,
                        flood_allowed: detail.flood_allowed,
                        is_home: false,
                    });
                }
            } else if seen_names.insert(current_name.clone()) {
                entries.push(RepeaterRegionEntry {
                    name: current_name.clone(),
                    parent_name: (current_name != UNSCOPED_REGION_NAME)
                        .then(|| UNSCOPED_REGION_NAME.to_owned()),
                    depth: u32::from(current_name != UNSCOPED_REGION_NAME),
                    flood_allowed: current_flood_allowed,
                    is_home: false,
                });
            }
            step_fetch_regions_next_detail_or_finish(
                entries,
                seen_names,
                listed_names,
                home_known,
                pending,
            )
        }
        RegionFetchStage::GetHome => {
            let home_name = parse_region_home_reply(reply);
            finish_typed(Ok(RemoteCliOutput::Regions(reconstruct_region_tree(
                entries,
                home_name.as_deref(),
            ))))
        }
    }
}

fn advance_typed_workflow(
    workflow: TypedCliWorkflow,
    reply: Result<String, OpError>,
) -> TypedStepTransition {
    let reply = match reply {
        Ok(r) => r,
        Err(err) => {
            let mapped = match &workflow {
                TypedCliWorkflow::SetSensorSetting { stage, .. } => {
                    map_sensor_write_error(err, matches!(stage, SensorSetStage::VerifyingReadback))
                }
                _ => err,
            };
            return finish_typed(Err(mapped));
        }
    };
    match workflow {
        TypedCliWorkflow::FetchSensorSettings {
            offset,
            expected_total,
            settings,
            seen_keys,
            visited_offsets,
            pages_fetched,
        } => step_sensor_settings_page(
            &reply,
            offset,
            expected_total,
            settings,
            seen_keys,
            visited_offsets,
            pages_fetched,
        ),
        TypedCliWorkflow::SetSensorSetting {
            key,
            value,
            verify_readback,
            stage,
        } => step_sensor_setting_write(&reply, key, value, verify_readback, stage),
        TypedCliWorkflow::FetchRegions {
            stage,
            entries,
            seen_names,
            listed_names,
            home_known,
        } => step_fetch_regions(&reply, stage, entries, seen_names, listed_names, home_known),
        TypedCliWorkflow::FetchRegionDefaultScope => match parse_default_scope_reply(&reply) {
            Some(scope) => finish_typed(Ok(RemoteCliOutput::DefaultScope(scope))),
            None => finish_typed(Err(OpError::InvalidResponse)),
        },
        TypedCliWorkflow::SetRegionFlood {
            save_to_flash,
            saving,
        } => step_region_mutation(&reply, save_to_flash, saving, || {
            TypedCliWorkflow::SetRegionFlood {
                save_to_flash,
                saving: true,
            }
        }),
        TypedCliWorkflow::SetRegionDefaultScope { expected_name } => {
            if is_default_scope_set_reply(&reply)
                && let Some(scope) = parse_default_scope_reply(&reply)
            {
                let matches_request = match (&expected_name, &scope) {
                    (None, ParsedDefaultScope::Cleared) => true,
                    (Some(expected), ParsedDefaultScope::Named { name }) => {
                        region_names_match(expected, name)
                    }
                    _ => false,
                };
                if matches_request {
                    finish_typed(Ok(RemoteCliOutput::DefaultScope(scope)))
                } else {
                    finish_typed(Err(OpError::InvalidResponse))
                }
            } else {
                finish_typed(parse_ok_or_rejected(&reply).and(Err(OpError::InvalidResponse)))
            }
        }
        TypedCliWorkflow::PutRegion {
            save_to_flash,
            saving,
        } => step_region_mutation(&reply, save_to_flash, saving, || {
            TypedCliWorkflow::PutRegion {
                save_to_flash,
                saving: true,
            }
        }),
        TypedCliWorkflow::RemoveRegion {
            clear_default_scope,
            save_to_flash,
            stage,
        } => step_region_remove(&reply, clear_default_scope, save_to_flash, stage),
        TypedCliWorkflow::SaveRegions => finish_typed(parse_ok_or_rejected(&reply).map(|()| {
            RemoteCliOutput::RegionMutated(RegionMutationOutcome {
                saved_to_flash: true,
            })
        })),
        TypedCliWorkflow::GetRoomGuestPassword => finish_typed(Ok(RemoteCliOutput::GuestPassword(
            parse_room_guest_password_reply(&reply),
        ))),
        TypedCliWorkflow::SetRoomGuestPassword | TypedCliWorkflow::SetRoomAllowReadOnly => {
            finish_typed(parse_ok_or_rejected(&reply).map(|()| RemoteCliOutput::Unit))
        }
        TypedCliWorkflow::GetRoomAllowReadOnly => finish_typed(
            parse_room_allow_read_only_reply(&reply).map(RemoteCliOutput::AllowReadOnly),
        ),
        TypedCliWorkflow::ChangeAdminPassword => {
            if is_password_change_successful(&reply) {
                TypedStepTransition::Finish {
                    result: Ok(RemoteCliOutput::Unit),
                    delete_target_secret: true,
                    disconnect_session: false,
                }
            } else {
                finish_typed(parse_ok_or_rejected(&reply).and(Err(OpError::InvalidResponse)))
            }
        }
        TypedCliWorkflow::FetchRemoteClock => match parse_remote_clock_reading(&reply) {
            Some(reading) => finish_typed(Ok(RemoteCliOutput::Clock(reading))),
            None => finish_typed(Err(OpError::InvalidResponse)),
        },
        TypedCliWorkflow::SyncRemoteClock => {
            let outcome: ClockSyncOutcome = classify_clock_sync_response(&reply);
            finish_typed(Ok(RemoteCliOutput::ClockSync(outcome)))
        }
        TypedCliWorkflow::ForceRemoteAdvert => finish_typed(Ok(RemoteCliOutput::Advert(
            classify_remote_advert_response(&reply),
        ))),
        TypedCliWorkflow::NoReplyAction => {
            if reply.is_empty() {
                TypedStepTransition::Finish {
                    result: Ok(RemoteCliOutput::Unit),
                    delete_target_secret: false,
                    disconnect_session: true,
                }
            } else {
                match CliResponse::parse(&reply, None) {
                    CliResponse::Error(msg) | CliResponse::UnknownCommand(msg) => {
                        finish_typed(Err(OpError::RadioCliRejected(
                            strip_cli_error_prefix(&msg).to_owned(),
                        )))
                    }
                    _ => TypedStepTransition::Finish {
                        result: Ok(RemoteCliOutput::Unit),
                        delete_target_secret: false,
                        disconnect_session: true,
                    },
                }
            }
        }
    }
}

fn plan_typed_cli_operation(
    operation: RemoteCliOperation,
    unix_secs: i64,
) -> Result<(NextCliStep, TypedCliWorkflow, bool), OpError> {
    let is_secret = operation.is_secret();
    let step = |cmd: SecretString, timeout_ms, accepts_any_response, is_no_reply| NextCliStep {
        command: cmd,
        timeout_ms,
        accepts_any_response,
        is_no_reply,
    };
    let (next, workflow) = match operation {
        RemoteCliOperation::FetchSensorSettings => (
            step(
                SecretString::from("sensor list"),
                DEFAULT_CLI_TIMEOUT_MS,
                true,
                false,
            ),
            TypedCliWorkflow::FetchSensorSettings {
                offset: 0,
                expected_total: None,
                settings: Vec::new(),
                seen_keys: BTreeSet::new(),
                visited_offsets: BTreeSet::from([0]),
                pages_fetched: 0,
            },
        ),
        RemoteCliOperation::SetSensorSetting {
            key,
            value,
            verify_readback,
        } => {
            let cmd = format_sensor_set_command(&key, &value)?;
            (
                step(SecretString::from(cmd), DEFAULT_CLI_TIMEOUT_MS, true, false),
                TypedCliWorkflow::SetSensorSetting {
                    key,
                    value,
                    verify_readback,
                    stage: SensorSetStage::Writing,
                },
            )
        }
        RemoteCliOperation::FetchRegions => (
            step(
                SecretString::from("region"),
                REGION_FETCH_CLI_TIMEOUT_MS,
                true,
                false,
            ),
            TypedCliWorkflow::FetchRegions {
                stage: RegionFetchStage::Dump,
                entries: Vec::new(),
                seen_names: BTreeSet::new(),
                listed_names: Vec::new(),
                home_known: false,
            },
        ),
        RemoteCliOperation::FetchRegionDefaultScope => (
            step(
                SecretString::from("region default"),
                REGION_FETCH_CLI_TIMEOUT_MS,
                true,
                false,
            ),
            TypedCliWorkflow::FetchRegionDefaultScope,
        ),
        RemoteCliOperation::SetRegionFlood {
            name,
            allow_flood,
            save_to_flash,
        } => {
            let valid = if name == UNSCOPED_REGION_NAME {
                UNSCOPED_REGION_NAME
            } else {
                validate_region_token(&name, None)?
            };
            let verb = if allow_flood { "allowf" } else { "denyf" };
            (
                step(
                    SecretString::from(format!("region {verb} {valid}")),
                    DEFAULT_CLI_TIMEOUT_MS,
                    false,
                    false,
                ),
                TypedCliWorkflow::SetRegionFlood {
                    save_to_flash,
                    saving: false,
                },
            )
        }
        RemoteCliOperation::SetRegionDefaultScope { name } => {
            let (arg, expected_name) = match name.as_deref() {
                None => (FIRMWARE_REGION_NULL_TOKEN, None),
                Some(raw) => {
                    if raw == UNSCOPED_REGION_NAME {
                        return Err(OpError::InvalidInput);
                    }
                    let valid = validate_region_token(raw, Some(MAX_REGION_NAME_BYTES))?;
                    (valid, Some(strip_region_hash(valid).to_owned()))
                }
            };
            (
                step(
                    SecretString::from(format!("region default {arg}")),
                    DEFAULT_CLI_TIMEOUT_MS,
                    true,
                    false,
                ),
                TypedCliWorkflow::SetRegionDefaultScope { expected_name },
            )
        }
        RemoteCliOperation::PutRegion {
            name,
            parent_name,
            save_to_flash,
        } => {
            let valid = validate_region_token(&name, Some(MAX_REGION_NAME_BYTES))?;
            let cmd = match parent_name.as_deref() {
                Some(parent) if parent != UNSCOPED_REGION_NAME => {
                    let valid_parent = validate_region_token(parent, Some(MAX_REGION_NAME_BYTES))?;
                    format!("region put {valid} {valid_parent}")
                }
                _ => format!("region put {valid}"),
            };
            (
                step(
                    SecretString::from(cmd),
                    DEFAULT_CLI_TIMEOUT_MS,
                    false,
                    false,
                ),
                TypedCliWorkflow::PutRegion {
                    save_to_flash,
                    saving: false,
                },
            )
        }
        RemoteCliOperation::RemoveRegion {
            name,
            clear_default_scope,
            save_to_flash,
        } => {
            let valid = validate_region_token(&name, None)?;
            (
                step(
                    SecretString::from(format!("region remove {valid}")),
                    DEFAULT_CLI_TIMEOUT_MS,
                    false,
                    false,
                ),
                TypedCliWorkflow::RemoveRegion {
                    clear_default_scope,
                    save_to_flash,
                    stage: RegionRemoveStage::Removing,
                },
            )
        }
        RemoteCliOperation::SaveRegions => (
            step(
                SecretString::from("region save"),
                DEFAULT_CLI_TIMEOUT_MS,
                false,
                false,
            ),
            TypedCliWorkflow::SaveRegions,
        ),
        RemoteCliOperation::GetRoomGuestPassword => (
            step(
                SecretString::from("get guest.password"),
                DEFAULT_CLI_TIMEOUT_MS,
                true,
                false,
            ),
            TypedCliWorkflow::GetRoomGuestPassword,
        ),
        RemoteCliOperation::SetRoomGuestPassword { password } => {
            validate_remote_password_length(password.as_str())?;
            if password.as_str().chars().any(char::is_control) {
                return Err(OpError::InvalidInput);
            }
            (
                step(
                    SecretString::from(format!("set guest.password {}", password.as_str())),
                    DEFAULT_CLI_TIMEOUT_MS,
                    false,
                    false,
                ),
                TypedCliWorkflow::SetRoomGuestPassword,
            )
        }
        RemoteCliOperation::GetRoomAllowReadOnly => (
            step(
                SecretString::from("get allow.read.only"),
                DEFAULT_CLI_TIMEOUT_MS,
                true,
                false,
            ),
            TypedCliWorkflow::GetRoomAllowReadOnly,
        ),
        RemoteCliOperation::SetRoomAllowReadOnly { allow } => (
            step(
                SecretString::from(if allow {
                    "set allow.read.only on"
                } else {
                    "set allow.read.only off"
                }),
                DEFAULT_CLI_TIMEOUT_MS,
                false,
                false,
            ),
            TypedCliWorkflow::SetRoomAllowReadOnly,
        ),
        RemoteCliOperation::ChangeAdminPassword { new_password } => {
            if new_password.as_str().trim().is_empty()
                || new_password.as_str().chars().any(char::is_control)
            {
                return Err(OpError::InvalidInput);
            }
            validate_remote_password_length(new_password.as_str())?;
            (
                step(
                    SecretString::from(format!("password {}", new_password.as_str())),
                    DEFAULT_CLI_TIMEOUT_MS,
                    true,
                    false,
                ),
                TypedCliWorkflow::ChangeAdminPassword,
            )
        }
        RemoteCliOperation::FetchRemoteClock => (
            step(
                SecretString::from("clock"),
                DEFAULT_CLI_TIMEOUT_MS,
                false,
                false,
            ),
            TypedCliWorkflow::FetchRemoteClock,
        ),
        RemoteCliOperation::SyncRemoteClock => (
            step(
                SecretString::from(rewrite_remote_cli_command("clock sync", unix_secs)),
                DEFAULT_CLI_TIMEOUT_MS,
                false,
                false,
            ),
            TypedCliWorkflow::SyncRemoteClock,
        ),
        RemoteCliOperation::ForceRemoteAdvert => (
            step(
                SecretString::from("advert"),
                DEFAULT_CLI_TIMEOUT_MS,
                false,
                false,
            ),
            TypedCliWorkflow::ForceRemoteAdvert,
        ),
        RemoteCliOperation::RebootRemoteNode => (
            step(
                SecretString::from("reboot"),
                FIRE_AND_FORGET_CLI_MS,
                true,
                true,
            ),
            TypedCliWorkflow::NoReplyAction,
        ),
        RemoteCliOperation::PowerOffRemoteNode => (
            step(
                SecretString::from("poweroff"),
                FIRE_AND_FORGET_CLI_MS,
                true,
                true,
            ),
            TypedCliWorkflow::NoReplyAction,
        ),
    };
    Ok((next, workflow, is_secret))
}

pub(crate) struct QueuedCliOp {
    pub(crate) op_id: RemoteOpId,
    pub(crate) radio_id: RadioId,
    pub(crate) public_key: PublicKey,
    pub(crate) target_id: Option<UuidBytes>,
    pub(crate) target_kind: CliTargetKind,
    pub(crate) command: SecretString,
    pub(crate) raw_command: SecretString,
    pub(crate) is_secret: bool,
    pub(crate) timeout_ms: u64,
    pub(crate) accepts_any_response: bool,
    pub(crate) is_no_reply: bool,
    pub(crate) completion: CliCompletionMode,
}

impl QueuedCliOp {
    pub(crate) fn prefix6(&self) -> [u8; 6] {
        self.public_key.0[..6].try_into().unwrap_or([0u8; 6])
    }
}

pub(crate) struct ActiveCliExchange {
    pub(crate) op: QueuedCliOp,
    pub(crate) request_id: CliRequestId,
    pub(crate) wire_prefix: String,
    pub(crate) retried_untagged: bool,
    pub(crate) stage: CliExchangeStage,
}

pub(crate) enum CliExchangeStage {
    WaitingSendAck {
        handle: CommandHandle,
        attempted_flood_recovery: bool,
    },
    WaitingReply {
        deadline: MonotonicMillis,
        attempted_flood_recovery: bool,
        was_flood: bool,
    },
    FireAndForgetWait(MonotonicMillis),
    FloodRecovery(CommandHandle),
    Settling {
        settle_until: MonotonicMillis,
    },
}

impl ActiveCliExchange {
    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        match self.stage {
            CliExchangeStage::WaitingReply { deadline, .. }
            | CliExchangeStage::FireAndForgetWait(deadline) => Some(deadline),
            CliExchangeStage::Settling { settle_until } => Some(settle_until),
            _ => None,
        }
    }

    pub(crate) fn active_session_handle(&self) -> Option<CommandHandle> {
        match &self.stage {
            CliExchangeStage::WaitingSendAck { handle, .. }
            | CliExchangeStage::FloodRecovery(handle) => Some(*handle),
            _ => None,
        }
    }

    pub(crate) fn match_inbound_response(&self, text: &str) -> Option<String> {
        if !matches!(
            self.stage,
            CliExchangeStage::WaitingReply { .. } | CliExchangeStage::FireAndForgetWait(_)
        ) {
            return None;
        }
        if let Some((prefix, body)) = split_echoed_prefix(text) {
            (prefix == self.wire_prefix).then(|| body.to_owned())
        } else {
            let stripped = strip_leading_cli_spaces(self.op.command.as_str());
            (self.op.accepts_any_response || is_plausible_response(text, stripped))
                .then(|| text.to_owned())
        }
    }
}

impl AppEngine {
    fn reinsert_cli(&mut self, ex: ActiveCliExchange) {
        if let Some(s) = self.session_mut() {
            let p6 = ex.op.prefix6();
            s.remote_ops.cli.entry(p6).or_default().active = Some(ex);
        }
    }

    fn take_cli(&mut self, prefix6: [u8; 6]) -> Option<ActiveCliExchange> {
        self.session_mut()
            .and_then(|s| s.remote_ops.cli.get_mut(&prefix6)?.active.take())
    }

    fn fail_cli(&mut self, op: QueuedCliOp, err: OpError, cx: &mut Cx) -> AppRes {
        self.finish_cli_slot_and_advance(op, Err(err), cx)
    }

    fn admit_cli_op(
        &mut self,
        op_id: RemoteOpId,
        radio_id: RadioId,
        pk_slice: &[u8],
        missing_err: OpError,
        typed: bool,
        fx: &mut Fx,
    ) -> AppRes<Option<PublicKey>> {
        let emit_err = |fx: &mut Fx, pk: PublicKey, err: OpError| -> AppRes {
            if typed {
                emit_typed_cli_done(fx, op_id, pk, Err(err))
            } else {
                emit_cli_done(fx, op_id, pk, Err(err))
            }
        };
        let Ok(pk_bytes) = <[u8; 32]>::try_from(pk_slice) else {
            emit_err(fx, PublicKey([0u8; 32]), missing_err)?;
            return Ok(None);
        };
        let pk = PublicKey(pk_bytes);
        if let Err(err) = self.require_cli_ready(radio_id)? {
            emit_err(fx, pk, err)?;
            return Ok(None);
        }
        if self.has_active_op(op_id) {
            emit_err(fx, pk, OpError::Busy)?;
            return Ok(None);
        }
        Ok(Some(pk))
    }

    fn resolve_remote_cli_target(
        &self,
        target_id: UuidBytes,
    ) -> Result<(RadioId, CliTargetKind, Vec<u8>, u8), LookupFailure> {
        match self.require_active_remote_admin_target(target_id) {
            Ok((rid, target)) => Ok((
                rid,
                CliTargetKind::RemoteAdmin { role: target.role },
                target.public_key,
                target.permission_level,
            )),
            Err(LookupFailure::Op(OpError::SessionNotFound)) => {
                let (rid, membership) = self.require_active_room_membership(target_id)?;
                Ok((
                    rid,
                    CliTargetKind::RoomMembership,
                    membership.public_key,
                    membership.permission_level,
                ))
            }
            Err(e) => Err(e),
        }
    }

    pub(crate) fn handle_execute_remote_cli(
        &mut self,
        op_id: RemoteOpId,
        target_id: UuidBytes,
        operation: RemoteCliOperation,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let requires_sensor = matches!(
            operation,
            RemoteCliOperation::FetchSensorSettings | RemoteCliOperation::SetSensorSetting { .. }
        );
        let (radio_id, target_kind, public_key_bytes, permission_level) = if requires_sensor {
            match self.require_active_remote_admin_target(target_id) {
                Ok((rid, target)) if target.role == REMOTE_NODE_ROLE_SENSOR => (
                    rid,
                    CliTargetKind::RemoteAdmin { role: target.role },
                    target.public_key,
                    target.permission_level,
                ),
                Ok(_) => {
                    return emit_typed_cli_done(
                        fx,
                        op_id,
                        PublicKey([0u8; 32]),
                        Err(OpError::SessionNotFound),
                    );
                }
                Err(e) => {
                    return e.handle(|err| {
                        let _ = emit_typed_cli_done(fx, op_id, PublicKey([0u8; 32]), Err(err));
                    });
                }
            }
        } else {
            match self.resolve_remote_cli_target(target_id) {
                Ok(t) => t,
                Err(e) => {
                    return e.handle(|err| {
                        let _ = emit_typed_cli_done(fx, op_id, PublicKey([0u8; 32]), Err(err));
                    });
                }
            }
        };
        let Some(public_key) = self.admit_cli_op(
            op_id,
            radio_id,
            &public_key_bytes,
            OpError::SessionNotFound,
            true,
            fx,
        )?
        else {
            return Ok(());
        };
        if requires_sensor && !self.is_remote_admin_target_connected(radio_id, target_id) {
            return emit_typed_cli_done(fx, op_id, public_key, Err(OpError::NotConnected));
        }
        if permission_level != ROOM_PERMISSION_ADMIN {
            return emit_typed_cli_done(fx, op_id, public_key, Err(OpError::PermissionDenied));
        }
        let (step, workflow, is_secret) =
            match plan_typed_cli_operation(operation, i64::from(clock.unix.0)) {
                Ok(plan) => plan,
                Err(err) => return emit_typed_cli_done(fx, op_id, public_key, Err(err)),
            };
        let raw_command = step.command.clone();
        let op = QueuedCliOp {
            op_id,
            radio_id,
            public_key,
            target_id: Some(target_id),
            target_kind,
            command: step.command,
            raw_command,
            is_secret,
            timeout_ms: step.timeout_ms,
            accepts_any_response: step.accepts_any_response,
            is_no_reply: step.is_no_reply,
            completion: CliCompletionMode::Typed(Box::new(workflow)),
        };
        self.with_sq(clock, fx, |this, cx| this.enqueue_or_start_cli_op(op, cx))
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn handle_send_remote_cli_command(
        &mut self,
        op_id: RemoteOpId,
        target_id: UuidBytes,
        raw_command: SecretString,
        timeout_ms: Option<u64>,
        accepts_any_response: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, target_kind, public_key_bytes, permission_level) =
            match self.resolve_remote_cli_target(target_id) {
                Ok(t) => t,
                Err(e) => {
                    return e.handle(|err| {
                        let _ = emit_cli_done(fx, op_id, PublicKey([0u8; 32]), Err(err));
                    });
                }
            };
        let is_sensor = matches!(
            target_kind,
            CliTargetKind::RemoteAdmin {
                role: REMOTE_NODE_ROLE_SENSOR
            }
        );
        let Some(public_key) = self.admit_cli_op(
            op_id,
            radio_id,
            &public_key_bytes,
            OpError::SessionNotFound,
            false,
            fx,
        )?
        else {
            return Ok(());
        };
        if permission_level != ROOM_PERMISSION_ADMIN {
            return emit_cli_done(fx, op_id, public_key, Err(OpError::PermissionDenied));
        }
        let rewritten = SecretString::from(rewrite_remote_cli_command(
            raw_command.as_str(),
            i64::from(clock.unix.0),
        ));
        if is_remote_region_load_command(raw_command.as_str()) {
            return emit_cli_done(fx, op_id, public_key, Err(OpError::InvalidInput));
        }
        if is_sensor && let Err(err) = validate_sensor_command(raw_command.as_str()) {
            return emit_cli_done(fx, op_id, public_key, Err(err));
        }
        let is_no_reply = classify_no_reply_command(rewritten.as_str()).is_some();
        let is_secret = is_secret_cli_command(raw_command.as_str());
        let op = QueuedCliOp {
            op_id,
            radio_id,
            public_key,
            target_id: Some(target_id),
            target_kind,
            command: rewritten,
            raw_command,
            is_secret,
            timeout_ms: if is_no_reply {
                FIRE_AND_FORGET_CLI_MS
            } else {
                timeout_ms.unwrap_or(DEFAULT_CLI_TIMEOUT_MS)
            },
            accepts_any_response,
            is_no_reply,
            completion: CliCompletionMode::Raw,
        };
        self.with_sq(clock, fx, |this, cx| this.enqueue_or_start_cli_op(op, cx))
    }

    pub(crate) fn handle_send_contact_cli_command(
        &mut self,
        op_id: RemoteOpId,
        contact_id: UuidBytes,
        raw_command: SecretString,
        timeout_ms: Option<u64>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let (radio_id, contact) = match self.require_active_contact(contact_id) {
            Ok(p) => p,
            Err(e) => {
                return e.handle(|err| {
                    let _ = emit_cli_done(fx, op_id, PublicKey([0u8; 32]), Err(err));
                });
            }
        };
        let Some(public_key) = self.admit_cli_op(
            op_id,
            radio_id,
            &contact.public_key,
            OpError::ContactNotFound,
            false,
            fx,
        )?
        else {
            return Ok(());
        };
        let command = SecretString::from(strip_leading_cli_spaces(raw_command.as_str()));
        if is_remote_region_load_command(raw_command.as_str()) {
            return emit_cli_done(fx, op_id, public_key, Err(OpError::InvalidInput));
        }
        let is_no_reply = classify_no_reply_command(command.as_str()).is_some();
        let is_secret = is_secret_cli_command(raw_command.as_str());
        let op = QueuedCliOp {
            op_id,
            radio_id,
            public_key,
            target_id: None,
            target_kind: CliTargetKind::ChatContact,
            command,
            raw_command,
            is_secret,
            timeout_ms: if is_no_reply {
                FIRE_AND_FORGET_CLI_MS
            } else {
                timeout_ms.unwrap_or(DEFAULT_CLI_TIMEOUT_MS)
            },
            accepts_any_response: false,
            is_no_reply,
            completion: CliCompletionMode::Raw,
        };
        self.with_sq(clock, fx, |this, cx| this.enqueue_or_start_cli_op(op, cx))
    }

    pub(crate) fn enqueue_or_start_cli_op(&mut self, op: QueuedCliOp, cx: &mut Cx) -> AppRes {
        let Some(session) = self.session_mut() else {
            return emit_cli_error(cx.fx, &op, OpError::NotConnected);
        };
        let prefix6 = op.prefix6();
        if let Some(peer) = session.remote_ops.cli.get_mut(&prefix6)
            && peer.active.is_some()
        {
            peer.queued.push_back(op);
            return Ok(());
        }
        self.start_owned_cli_op(op, false, false, cx)
    }

    fn start_owned_cli_op(
        &mut self,
        mut op: QueuedCliOp,
        attempted_flood_recovery: bool,
        retried_untagged: bool,
        cx: &mut Cx,
    ) -> AppRes {
        if let Err(err) = self.require_cli_ready(op.radio_id)? {
            return self.fail_cli(op, err, cx);
        }
        let prefix6 = op.prefix6();
        let stripped = strip_leading_cli_spaces(op.command.as_str());
        let is_blank = op.raw_command.as_str().trim().is_empty();
        mc1_log!(Level::INFO, "sending remote CLI command", pub cmd = %log_redaction::cli_command(stripped));
        let Some(session) = self.session_mut() else {
            return emit_cli_error(cx.fx, &op, OpError::NotConnected);
        };
        let request_id = session.remote_ops.next_cli_request_id();
        let use_prefix = !is_blank
            && !retried_untagged
            && session.remote_ops.cli_peer_tagged.get(&prefix6) != Some(&false)
            && stripped.len() >= 2
            && stripped.len() + 3 <= MAX_DIRECT_MESSAGE_LENGTH;
        let (wire_prefix, wire_command) = if is_blank {
            // CMD_SEND_TXT_MSG requires at least one text byte (len >= 14).
            op.accepts_any_response = true;
            (String::new(), " ".to_owned())
        } else if use_prefix {
            let pfx = session.link.next_cli_wire_prefix();
            let cmd = format!("{pfx}{stripped}");
            (pfx, cmd)
        } else {
            (String::new(), stripped.to_owned())
        };
        let cmd = Command::SendText {
            destination_prefix: prefix6,
            text: meshcore::Secret::new(wire_command),
            timestamp_secs: cx.clock.unix.0,
            text_type: if op.target_kind.is_chat_contact() {
                TextType::CliCommand
            } else {
                TextType::CliData
            },
            attempt: 0,
        };
        let tag = CommandTag::RemoteCli {
            prefix6,
            step: RemoteCliStep::Send(request_id),
        };
        let enqueue_res = if op.target_kind.is_room_server() {
            self.enqueue_room_command_into(
                tag,
                cmd,
                OutboundRoomPeer::Cli {
                    public_key: op.public_key.0,
                },
                cx.clock,
                cx.sq,
            )
        } else {
            self.enqueue_command_into(tag, cmd, cx.clock, cx.sq)
        };
        match enqueue_res {
            Ok(handle) => {
                self.reinsert_cli(ActiveCliExchange {
                    op,
                    request_id,
                    wire_prefix,
                    retried_untagged,
                    stage: CliExchangeStage::WaitingSendAck {
                        handle,
                        attempted_flood_recovery,
                    },
                });
                Ok(())
            }
            Err(_) => self.fail_cli(op, OpError::NotConnected, cx),
        }
    }

    pub(crate) fn on_remote_cli_send_finished(
        &mut self,
        prefix6: [u8; 6],
        request_id: CliRequestId,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(mut ex) = self.take_cli(prefix6) else {
            return Ok(());
        };
        if ex.request_id != request_id {
            self.reinsert_cli(ex);
            return Ok(());
        }
        match ex.stage {
            CliExchangeStage::WaitingSendAck {
                attempted_flood_recovery,
                ..
            } => {
                let sent_info = match out {
                    Ok(CommandOutput::Packet(InboundPacket::MessageSent(info))) => info,
                    Ok(_) => return self.fail_cli(ex.op, OpError::InvalidResponse, cx),
                    Err(err) => {
                        return self.fail_cli(ex.op, OpError::from_session_error(err), cx);
                    }
                };
                let deadline =
                    MonotonicMillis(cx.clock.monotonic.0.saturating_add(cli_timeout_ms(
                        sent_info.suggested_timeout_ms,
                        ex.op.timeout_ms,
                        !ex.op.is_no_reply,
                    )));
                ex.stage = if ex.op.is_no_reply {
                    CliExchangeStage::FireAndForgetWait(deadline)
                } else {
                    CliExchangeStage::WaitingReply {
                        deadline,
                        attempted_flood_recovery,
                        was_flood: sent_info.is_flood_route(),
                    }
                };
                self.reinsert_cli(ex);
                Ok(())
            }
            _ => self.fail_cli(ex.op, OpError::InvalidResponse, cx),
        }
    }

    pub(crate) fn handle_inbound_cli_response(
        &mut self,
        radio_id: RadioId,
        sender_prefix: [u8; 6],
        text: String,
        cx: &mut Cx,
    ) -> AppRes {
        let matched = self
            .session()
            .and_then(|s| s.remote_ops.cli.get(&sender_prefix)?.active.as_ref())
            .and_then(|ex| ex.match_inbound_response(&text));
        let Some(response_body) = matched else {
            cx.fx.push(EngineEffect::Push(
                crate::types::PushEvent::InboundCliResponse {
                    radio_id,
                    sender_prefix,
                    text,
                },
            ));
            return Ok(());
        };
        let Some(ex) = self.take_cli(sender_prefix) else {
            return Ok(());
        };
        mc1_log!(
            Level::INFO,
            "received remote CLI response",
            pub len = response_body.len(),
            pub reply = %log_redaction::cli_response(
                &response_body,
                Some(ex.op.raw_command.as_str()),
                log_redaction::MAX_UNREDACTED_CMD_GRAPHEMES,
            )
        );
        let attempted_flood_recovery = match ex.stage {
            CliExchangeStage::WaitingReply {
                attempted_flood_recovery,
                ..
            } => attempted_flood_recovery,
            _ => false,
        };
        let echoed_prefix = split_echoed_prefix(&text).is_some();
        if echoed_prefix && let Some(session) = self.session_mut() {
            session
                .remote_ops
                .cli_peer_tagged
                .insert(sender_prefix, true);
        }
        let known_tagged = self
            .session()
            .is_some_and(|s| s.remote_ops.cli_peer_tagged.get(&sender_prefix) == Some(&true));
        if !ex.wire_prefix.is_empty()
            && !echoed_prefix
            && !ex.retried_untagged
            && !known_tagged
            && is_read_only_query(ex.op.command.as_str())
            && matches!(
                CliResponse::parse(&response_body, None),
                CliResponse::UnknownCommand(_)
            )
        {
            if let Some(session) = self.session_mut() {
                session
                    .remote_ops
                    .cli_peer_tagged
                    .insert(sender_prefix, false);
            }
            return self.start_owned_cli_op(ex.op, attempted_flood_recovery, true, cx);
        }
        if matches!(ex.op.completion, CliCompletionMode::Raw)
            && let Some(scope) = ex.op.target_kind.secret_scope()
            && is_admin_password_change_command(ex.op.raw_command.as_str())
            && is_password_change_successful(&response_body)
        {
            self.delete_secret(scope, ex.op.public_key);
        }
        self.finish_cli_slot_and_advance(ex.op, Ok(response_body), cx)
    }

    fn try_cli_flood_recovery(
        &mut self,
        mut ex: ActiveCliExchange,
        prefix6: [u8; 6],
        allow_flood: bool,
        cx: &mut Cx,
    ) -> AppRes {
        if let Some(scope) = ex.op.target_kind.secret_scope()
            && allow_flood
            && self.remote_flood_fallback_enabled
        {
            let password = match self.secret_store.load_secret(scope, ex.op.public_key) {
                Ok(Some(secret)) => secret.as_str().to_owned(),
                Ok(None) => return self.fail_cli(ex.op, OpError::Timeout, cx),
                Err(err) => return self.fail_cli(ex.op, OpError::from(err), cx),
            };
            let cmd = Command::SendLogin {
                destination: ex.op.public_key.0,
                password: meshcore::Secret::new(password),
            };
            match self.enqueue_mesh_command_into(
                CommandTag::RemoteCli {
                    prefix6,
                    step: RemoteCliStep::FloodLogin,
                },
                cmd,
                MeshRequestPriority::Interactive,
                ex.op.target_kind.contact_type(),
                RouteRepairPolicy::FloodOverride,
                cx.clock,
                cx.sq,
            ) {
                Ok(handle) => {
                    ex.stage = CliExchangeStage::FloodRecovery(handle);
                    self.reinsert_cli(ex);
                    Ok(())
                }
                Err(_) => self.fail_cli(ex.op, OpError::Timeout, cx),
            }
        } else {
            self.fail_cli(ex.op, OpError::Timeout, cx)
        }
    }

    pub(crate) fn fire_due_cli_timers(&mut self, cx: &mut Cx) -> AppRes {
        let due_prefixes: Vec<[u8; 6]> = self
            .session()
            .map(|s| {
                s.remote_ops
                    .cli
                    .iter()
                    .filter(|(_, q)| {
                        q.active
                            .as_ref()
                            .and_then(ActiveCliExchange::next_deadline)
                            .is_some_and(|d| cx.clock.monotonic >= d)
                    })
                    .map(|(&p, _)| p)
                    .collect()
            })
            .unwrap_or_default();
        for prefix6 in due_prefixes {
            let Some(mut ex) = self.take_cli(prefix6) else {
                continue;
            };
            match ex.stage {
                CliExchangeStage::FireAndForgetWait(_) => {
                    self.finish_cli_slot_and_advance(ex.op, Ok(String::new()), cx)?;
                }
                CliExchangeStage::WaitingReply {
                    attempted_flood_recovery,
                    was_flood,
                    ..
                } => {
                    if attempted_flood_recovery || was_flood {
                        self.fail_cli(ex.op, OpError::Timeout, cx)?;
                    } else {
                        let allow_flood = is_read_only_query(ex.op.command.as_str());
                        self.try_cli_flood_recovery(ex, prefix6, allow_flood, cx)?;
                    }
                }
                CliExchangeStage::Settling { .. } => {
                    self.start_owned_cli_op(ex.op, true, false, cx)?;
                }
                stage => {
                    ex.stage = stage;
                    self.reinsert_cli(ex);
                }
            }
        }
        Ok(())
    }

    pub(crate) fn on_remote_cli_flood_login_finished(
        &mut self,
        prefix6: [u8; 6],
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(mut ex) = self.take_cli(prefix6) else {
            return Ok(());
        };
        let CliExchangeStage::FloodRecovery(_) = ex.stage else {
            return self.fail_cli(ex.op, OpError::Timeout, cx);
        };
        match out {
            Ok(CommandOutput::Login(Some(info))) => {
                if !info.is_admin() {
                    return self.fail_cli(ex.op, OpError::PermissionDenied, cx);
                }
                ex.stage = CliExchangeStage::Settling {
                    settle_until: MonotonicMillis(
                        cx.clock
                            .monotonic
                            .0
                            .saturating_add(RECIPROCAL_PATH_SETTLE_DELAY_MS),
                    ),
                };
                self.reinsert_cli(ex);
                Ok(())
            }
            Ok(CommandOutput::Login(None)) => {
                if let Some(scope) = ex.op.target_kind.secret_scope() {
                    self.delete_secret(scope, ex.op.public_key);
                }
                self.fail_cli(ex.op, OpError::PermissionDenied, cx)
            }
            Ok(_) => self.fail_cli(ex.op, OpError::InvalidResponse, cx),
            Err(err) => self.fail_cli(ex.op, OpError::from_session_error(err), cx),
        }
    }

    fn disconnect_cli_target_session(
        &mut self,
        radio_id: RadioId,
        target_kind: CliTargetKind,
        target_id: Option<UuidBytes>,
        prefix6: [u8; 6],
        fx: &mut Fx,
    ) -> AppRes {
        if let Some(session) = self.session_mut() {
            session.remote_ops.clear_peer_cli_state(prefix6);
        }
        let Some(tid) = target_id else {
            return Ok(());
        };
        match target_kind {
            CliTargetKind::RemoteAdmin { .. } => {
                let perm = self
                    .store
                    .fetch_remote_admin_target_by_id(tid)?
                    .map_or(ROOM_PERMISSION_GUEST, |t| t.permission_level);
                self.mark_remote_admin_target_disconnected(radio_id, tid);
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::RemoteAdminTargetUpdated {
                        target_id: tid,
                        is_connected: false,
                        permission_level: perm,
                    },
                ));
            }
            CliTargetKind::RoomMembership => {
                let perm = self
                    .store
                    .fetch_room_membership_by_id(tid)?
                    .map_or(ROOM_PERMISSION_GUEST, |m| m.permission_level);
                self.mark_room_membership_disconnected(radio_id, tid);
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::RoomMembershipUpdated {
                        room_membership_id: tid,
                        is_connected: false,
                        permission_level: perm,
                    },
                ));
            }
            CliTargetKind::ChatContact => {}
        }
        Ok(())
    }

    fn advance_peer_cli_queue(&mut self, prefix6: [u8; 6], cx: &mut Cx) -> AppRes {
        let next_queued = self.session_mut().and_then(|session| {
            let peer = session.remote_ops.cli.get_mut(&prefix6)?;
            if let Some(next_op) = peer.queued.pop_front() {
                Some(next_op)
            } else {
                if peer.active.is_none() {
                    session.remote_ops.cli.remove(&prefix6);
                }
                None
            }
        });
        if let Some(next_op) = next_queued {
            self.start_owned_cli_op(next_op, false, false, cx)?;
        }
        Ok(())
    }

    pub(crate) fn finish_cli_slot_and_advance(
        &mut self,
        mut op: QueuedCliOp,
        result: Result<String, OpError>,
        cx: &mut Cx,
    ) -> AppRes {
        let prefix6 = op.prefix6();
        let completion = std::mem::replace(&mut op.completion, CliCompletionMode::Raw);
        match completion {
            CliCompletionMode::Raw => {
                if result.as_ref().is_ok_and(String::is_empty)
                    && op.is_no_reply
                    && !op.target_kind.is_chat_contact()
                {
                    self.disconnect_cli_target_session(
                        op.radio_id,
                        op.target_kind,
                        op.target_id,
                        prefix6,
                        cx.fx,
                    )?;
                }
                let _ = emit_cli_done(cx.fx, op.op_id, op.public_key, result);
                self.advance_peer_cli_queue(prefix6, cx)
            }
            CliCompletionMode::Typed(workflow) => match advance_typed_workflow(*workflow, result) {
                TypedStepTransition::Continue { next, workflow } => {
                    op.raw_command = next.command.clone();
                    op.command = next.command;
                    op.timeout_ms = next.timeout_ms;
                    op.accepts_any_response = next.accepts_any_response;
                    op.is_no_reply = next.is_no_reply;
                    op.completion = CliCompletionMode::Typed(Box::new(workflow));
                    self.start_owned_cli_op(op, false, false, cx)
                }
                TypedStepTransition::Finish {
                    result,
                    delete_target_secret,
                    disconnect_session,
                } => {
                    if delete_target_secret && let Some(scope) = op.target_kind.secret_scope() {
                        self.delete_secret(scope, op.public_key);
                    }
                    if disconnect_session {
                        self.disconnect_cli_target_session(
                            op.radio_id,
                            op.target_kind,
                            op.target_id,
                            prefix6,
                            cx.fx,
                        )?;
                    }
                    let _ = emit_typed_cli_done(cx.fx, op.op_id, op.public_key, result);
                    self.advance_peer_cli_queue(prefix6, cx)
                }
            },
        }
    }

    pub(crate) fn cancel_secret_cli_ops_on_lock(&mut self, cx: &mut Cx) -> AppRes {
        let Some(session) = self.session_mut() else {
            return Ok(());
        };
        let mut cancelled_active = Vec::new();
        for peer in session.remote_ops.cli.values_mut() {
            let mut kept = VecDeque::new();
            for q in std::mem::take(&mut peer.queued) {
                if q.is_secret {
                    let _ = emit_cli_error(cx.fx, &q, OpError::DeviceLocked);
                } else {
                    kept.push_back(q);
                }
            }
            peer.queued = kept;
            if peer.active.as_ref().is_some_and(|ex| {
                ex.op.is_secret || matches!(ex.stage, CliExchangeStage::FloodRecovery(_))
            }) && let Some(ex) = peer.active.take()
            {
                cancelled_active.push(ex);
            }
        }
        for ex in cancelled_active {
            if let Some(h) = ex.active_session_handle() {
                self.cancel_session_handle_into(h, cx.clock, cx.sq);
            }
            self.finish_cli_slot_and_advance(ex.op, Err(OpError::DeviceLocked), cx)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::remote_login::tests::{ack_writes, clk, pk, ready_engine, send_frames};
    use crate::types::EngineInput;
    use mc1_store::store::rooms::{REMOTE_NODE_ROLE_REPEATER, RemoteAdminTargetPresentation};
    use meshcore::{CommandCode, ResponseCode};

    fn cli_reply_frame(prefix6: &[u8; 6], text: &str) -> Vec<u8> {
        let mut f = vec![ResponseCode::ContactMessageReceivedV3.as_byte(), 12, 0, 0];
        f.extend_from_slice(prefix6);
        f.push(0x01);
        f.push(TextType::CliData.as_byte());
        f.extend_from_slice(&1_700_000_050u32.to_le_bytes());
        f.extend_from_slice(text.as_bytes());
        f
    }

    fn send_text_payload(frame: &[u8]) -> (TextType, &str) {
        assert_eq!(frame[0], CommandCode::SendMessage.as_byte());
        let tt = TextType::from_byte(frame[1]).unwrap();
        let text = std::str::from_utf8(&frame[13..]).unwrap();
        (tt, text)
    }

    #[test]
    fn cli_flood_recovery_returns_timeout_without_blank_login_and_uses_stored_secret() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let peer_pk = pk(0x61);
        let target = store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: rid.0,
                public_key: peer_pk.to_vec(),
                name: "Rep1".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_admin_target_login(target.id, ROOM_PERMISSION_ADMIN, Some(1_000))
            .unwrap();

        let op1 = RemoteOpId(500);
        let fx_scope = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op1,
                    target_id: target.id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(1_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx_scope, 1_002);
        let fx = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: vec![ResponseCode::Ok.as_byte()],
                },
                clk(1_004),
            )
            .unwrap();
        ack_writes(&mut e, &fx, 1_005);
        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&500u32.to_le_bytes());
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent.clone(),
            },
            clk(1_010),
        )
        .unwrap();

        let fx_to = e.step(EngineInput::Tick, clk(5_000)).unwrap();
        assert!(
            send_frames(&fx_to).is_empty(),
            "missing stored secret must not start flood recovery or send blank SendLogin"
        );
        assert!(fx_to.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Err(OpError::Timeout),
                ..
            }) if *op_id == op1
        )));

        e.save_secret(
            SecretScope::RemoteAdmin,
            PublicKey(peer_pk),
            &SecretString::new("adm123"),
        );
        let op2 = RemoteOpId(501);
        let fx2 = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op2,
                    target_id: target.id,
                    command: SecretString::new("get name"),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(6_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx2, 6_005);
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes: sent,
            },
            clk(6_010),
        )
        .unwrap();
        let fx_to2 = e.step(EngineInput::Tick, clk(10_000)).unwrap();
        let get_contact = send_frames(&fx_to2);
        assert_eq!(get_contact.len(), 1);
        assert_eq!(get_contact[0].2[0], CommandCode::GetContactByKey.as_byte());
        ack_writes(&mut e, &fx_to2, 10_005);
        let mut contact_frame = vec![ResponseCode::Contact.as_byte()];
        contact_frame.extend_from_slice(&peer_pk);
        contact_frame.push(meshcore::ContactType::Repeater.as_byte());
        contact_frame.push(0);
        contact_frame.push(1);
        let mut path_buf = [0u8; 64];
        path_buf[0] = 0xAA;
        contact_frame.extend_from_slice(&path_buf);
        let mut name_buf = [0u8; 32];
        name_buf[..4].copy_from_slice(b"Rep1");
        contact_frame.extend_from_slice(&name_buf);
        contact_frame.extend_from_slice(&1_700_000_000u32.to_le_bytes());
        contact_frame.extend_from_slice(&0i32.to_le_bytes());
        contact_frame.extend_from_slice(&0i32.to_le_bytes());
        contact_frame.extend_from_slice(&1_700_000_000u32.to_le_bytes());
        let fx_reset = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: contact_frame,
                },
                clk(10_010),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_reset)[0].2[0],
            CommandCode::ResetPath.as_byte()
        );
        ack_writes(&mut e, &fx_reset, 10_015);
        let fx_login = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: vec![ResponseCode::Ok.as_byte()],
                },
                clk(10_020),
            )
            .unwrap();
        let login_frame = send_frames(&fx_login)
            .into_iter()
            .find(|(_, _, b)| b[0] == CommandCode::SendLogin.as_byte())
            .expect("stored secret should trigger flood-recovery SendLogin");
        assert_eq!(&login_frame.2[33..], b"adm123");
    }

    #[test]
    fn empty_or_whitespace_remote_cli_line_encodes_as_single_space() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let peer_pk = pk(0x62);
        let prefix6: [u8; 6] = peer_pk[..6].try_into().unwrap();
        let target = store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: rid.0,
                public_key: peer_pk.to_vec(),
                name: "RepBlank".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_admin_target_login(target.id, ROOM_PERMISSION_ADMIN, Some(1_000))
            .unwrap();

        let op = RemoteOpId(600);
        let fx = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: op,
                    target_id: target.id,
                    command: SecretString::new("   "),
                    timeout_ms: Some(1_000),
                    accepts_any_response: false,
                },
                clk(1_000),
            )
            .unwrap();
        let frames = send_frames(&fx);
        assert_eq!(frames.len(), 1);
        assert_eq!(send_text_payload(&frames[0].2), (TextType::CliData, " "));
        ack_writes(&mut e, &fx, 1_005);
        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&500u32.to_le_bytes());
        let _ = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: sent,
                },
                clk(1_010),
            )
            .unwrap();
        let fx_done = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: cli_reply_frame(&prefix6, "OK - loaded 0 regions"),
                },
                clk(1_020),
            )
            .unwrap();
        assert!(fx_done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::RemoteCliCompleted {
                op_id,
                result: Ok(reply),
                ..
            }) if *op_id == op && reply == "OK - loaded 0 regions"
        )));
    }

    #[test]
    fn fetch_regions_recovers_truncated_159_byte_dump_and_validates_default_scope_exact_match() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let peer_pk = pk(0x63);
        let prefix6: [u8; 6] = peer_pk[..6].try_into().unwrap();
        let target = store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: rid.0,
                public_key: peer_pk.to_vec(),
                name: "RepBig".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_admin_target_login(target.id, ROOM_PERMISSION_ADMIN, Some(1_000))
            .unwrap();

        let drive_reply = |e: &mut AppEngine,
                           fx: Vec<EngineEffect>,
                           reply: &str,
                           t: u64|
         -> (String, Vec<EngineEffect>) {
            let frames = send_frames(&fx);
            assert_eq!(frames.len(), 1);
            let (_, wire_cmd) = send_text_payload(&frames[0].2);
            let cmd = wire_cmd.to_owned();
            let prefix_wire = wire_cmd
                .split_once('|')
                .map(|(p, _)| format!("{p}|"))
                .unwrap_or_default();
            ack_writes(e, &fx, t);
            let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
            sent.extend_from_slice(&500u32.to_le_bytes());
            let _ = e
                .step(
                    EngineInput::InboundFrame {
                        generation: g,
                        bytes: sent,
                    },
                    clk(t + 5),
                )
                .unwrap();
            let fx_next = e
                .step(
                    EngineInput::InboundFrame {
                        generation: g,
                        bytes: cli_reply_frame(&prefix6, &format!("{prefix_wire}{reply}")),
                    },
                    clk(t + 10),
                )
                .unwrap();
            (cmd, fx_next)
        };

        let mut full_dump = String::from("* F\n");
        for i in 0..18 {
            full_dump.push_str(&format!(" reg-{i:02} F\n"));
        }
        let truncated_159 =
            &full_dump[..crate::remote_parsers::FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES];

        let op_fetch = RemoteOpId(610);
        let fx0 = e
            .step(
                EngineInput::ExecuteRemoteCli {
                    op_id: op_fetch,
                    target_id: target.id,
                    operation: RemoteCliOperation::FetchRegions,
                },
                clk(2_000),
            )
            .unwrap();
        let (cmd0, fx1) = drive_reply(&mut e, fx0, truncated_159, 2_005);
        assert!(cmd0.ends_with("region"));
        let (cmd1, fx2) = drive_reply(&mut e, fx1, "*,reg-00,reg-17,bay", 2_020);
        assert!(cmd1.ends_with("region list allowed"));
        let (cmd2, fx3) = drive_reply(&mut e, fx2, "eu", 2_040);
        assert!(cmd2.ends_with("region list denied"));
        let (cmd3, fx4) = drive_reply(&mut e, fx3, " #reg-17 F", 2_060);
        assert!(cmd3.ends_with("region get reg-17"));
        let (cmd4, fx5) = drive_reply(&mut e, fx4, " #bay (#reg-17) F", 2_080);
        assert!(cmd4.ends_with("region get bay"));
        let (cmd5, fx6) = drive_reply(&mut e, fx5, " #eu ", 2_100);
        assert!(cmd5.ends_with("region get eu"));
        let (cmd6, fx_done) = drive_reply(&mut e, fx6, " home is #bay", 2_120);
        assert!(cmd6.ends_with("region home"));

        let regions = fx_done
            .iter()
            .find_map(|x| match x {
                EngineEffect::Op(crate::types::OpCompletion::TypedRemoteCliCompleted {
                    op_id,
                    result: Ok(RemoteCliOutput::Regions(entries)),
                    ..
                }) if *op_id == op_fetch => Some(entries.clone()),
                _ => None,
            })
            .expect("truncated FetchRegions must recover full tree");
        let bay = regions
            .iter()
            .find(|r| r.name == "bay")
            .expect("recovered child region");
        assert_eq!(bay.parent_name.as_deref(), Some("reg-17"));
        assert_eq!(bay.depth, 2);
        assert!(bay.is_home);
        assert!(bay.flood_allowed);
        let eu = regions
            .iter()
            .find(|r| r.name == "eu")
            .expect("recovered denied region");
        assert!(!eu.flood_allowed);

        let op_scope = RemoteOpId(611);
        let fx_s0 = e
            .step(
                EngineInput::ExecuteRemoteCli {
                    op_id: op_scope,
                    target_id: target.id,
                    operation: RemoteCliOperation::SetRegionDefaultScope {
                        name: Some("us".to_owned()),
                    },
                },
                clk(3_000),
            )
            .unwrap();
        let (_, fx_s_done) = drive_reply(&mut e, fx_s0, " default scope is now #us-west", 3_005);
        assert!(fx_s_done.iter().any(|x| matches!(
            x,
            EngineEffect::Op(crate::types::OpCompletion::TypedRemoteCliCompleted {
                op_id,
                result: Err(OpError::InvalidResponse),
                ..
            }) if *op_id == op_scope
        )));
    }

    #[test]
    fn room_password_change_deletes_room_member_scope_and_raw_reboot_disconnects_repeater() {
        let (_dir, store, mut e, g, rid) = ready_engine();
        let room_pk = pk(0x64);
        let room_p6: [u8; 6] = room_pk[..6].try_into().unwrap();
        let membership = store
            .reuse_or_create_room_membership(&mc1_store::store::rooms::RoomMembershipPresentation {
                radio_id: rid.0,
                public_key: room_pk.to_vec(),
                name: "RoomA".to_owned(),
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_room_membership_login(membership.id, ROOM_PERMISSION_ADMIN, Some(1_000))
            .unwrap();
        e.save_secret(
            SecretScope::RoomMember,
            PublicKey(room_pk),
            &SecretString::new("room-pw"),
        );
        e.save_secret(
            SecretScope::RemoteAdmin,
            PublicKey(room_pk),
            &SecretString::new("unrelated-admin-pw"),
        );

        let op_pw = RemoteOpId(620);
        let fx_pw = e
            .step(
                EngineInput::ExecuteRemoteCli {
                    op_id: op_pw,
                    target_id: membership.id,
                    operation: RemoteCliOperation::ChangeAdminPassword {
                        new_password: SecretString::new("new-room-pw"),
                    },
                },
                clk(2_000),
            )
            .unwrap();
        let frames = send_frames(&fx_pw);
        let (_, wire_cmd) = send_text_payload(&frames[0].2);
        let prefix = wire_cmd
            .split_once('|')
            .map(|(p, _)| format!("{p}|"))
            .unwrap_or_default();
        ack_writes(&mut e, &fx_pw, 2_005);
        let mut sent = vec![ResponseCode::MessageSent.as_byte(), 0, 1, 2, 3, 4];
        sent.extend_from_slice(&500u32.to_le_bytes());
        let _ = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: sent,
                },
                clk(2_010),
            )
            .unwrap();
        let _ = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: cli_reply_frame(&room_p6, &format!("{prefix}password now: new-room-pw")),
                },
                clk(2_020),
            )
            .unwrap();
        assert_eq!(
            e.secret_store
                .load_secret(SecretScope::RoomMember, PublicKey(room_pk))
                .unwrap(),
            None
        );
        assert_eq!(
            e.secret_store
                .load_secret(SecretScope::RemoteAdmin, PublicKey(room_pk))
                .unwrap()
                .map(|s| s.as_str().to_owned()),
            Some("unrelated-admin-pw".to_owned())
        );

        let rep_pk = pk(0x65);
        let rep = store
            .reuse_or_create_remote_admin_target(&RemoteAdminTargetPresentation {
                radio_id: rid.0,
                public_key: rep_pk.to_vec(),
                name: "RepReboot".to_owned(),
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude: 0.0,
                longitude: 0.0,
            })
            .unwrap();
        store
            .update_remote_admin_target_login(rep.id, ROOM_PERMISSION_ADMIN, Some(1_000))
            .unwrap();
        e.mark_remote_admin_target_connected(rid, rep.id);
        let fx_reb = e
            .step(
                EngineInput::SendRemoteCliCommand {
                    op_id: RemoteOpId(621),
                    target_id: rep.id,
                    command: SecretString::new("reboot"),
                    timeout_ms: None,
                    accepts_any_response: false,
                },
                clk(3_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx_reb, 3_005);
        let mut sent2 = vec![ResponseCode::MessageSent.as_byte(), 0, 5, 6, 7, 8];
        sent2.extend_from_slice(&500u32.to_le_bytes());
        let _ = e
            .step(
                EngineInput::InboundFrame {
                    generation: g,
                    bytes: sent2,
                },
                clk(3_010),
            )
            .unwrap();
        let dl = e.next_deadline().expect("fire-and-forget deadline");
        let fx_done = e
            .step(
                EngineInput::Tick,
                EngineClock {
                    monotonic: dl,
                    unix: mc1_codecs::UnixSeconds(1_700_000_010),
                },
            )
            .unwrap();
        assert!(!e.is_remote_admin_target_connected(rid, rep.id));
        assert!(fx_done.iter().any(|x| matches!(
            x,
            EngineEffect::Push(crate::types::PushEvent::RemoteAdminTargetUpdated {
                target_id,
                is_connected: false,
                ..
            }) if *target_id == rep.id
        )));
    }
}
