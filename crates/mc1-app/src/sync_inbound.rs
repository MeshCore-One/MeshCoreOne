use crate::engine::AppEngine;
use crate::error::{AppRes, Cx, Fx};
use crate::rx_log::canonical_context_from_rx_entry;
use crate::types::{
    EngineClock, EngineEffect, INBOUND_FUTURE_TIMESTAMP_TOLERANCE_SECS,
    INBOUND_PAST_TIMESTAMP_TOLERANCE_SECS, REACTION_CANDIDATE_QUERY_LIMIT,
};
use mc1_codecs::media::is_mco_image_text;
use mc1_codecs::reactions::{
    compute_mco_reaction_hash, generate_message_hash, is_reaction_text, parse_channel_reaction,
    parse_mco_reaction,
};
use mc1_codecs::{
    ChannelSenderDisplayName, RadioId, UnixSeconds, channel_sender_display_names_match,
    channel_text_dedup_key, direct_message_dedup_key,
};
use mc1_store::backup::dto::{ContactDto, MessageDto, MessageStatus};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::{derive_message_id, ms_to_unix_secs_floor, unix_secs_to_ms};
use mc1_store::store::RxLogEntryDto;
use mc1_store::store::messages::{
    ChannelMessageSaveOutcome, DirectMessageAdmission, IncomingCanonicalContext,
    IncomingPathAdmission, MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING,
};
use mc1_store::store::reactions::is_channel_datagram;
use mc1_store::store::{ChannelIdTextRulesInput, ChannelTextRulesDecision, UnassignedChannelFrame};
use meshcore::{ChannelMessage, ContactMessage, TextType};

const UNKNOWN_CHANNEL_SENDER: &str = "Unknown";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum DeliveryContext {
    Live,
    InitialSync { anchor: UnixSeconds },
}

pub const fn adjust_inbound_timestamp(wire_ts: u32, receive_unix: u32) -> (u32, bool, Option<u32>) {
    if wire_ts > receive_unix.saturating_add(INBOUND_FUTURE_TIMESTAMP_TOLERANCE_SECS)
        || wire_ts < receive_unix.saturating_sub(INBOUND_PAST_TIMESTAMP_TOLERANCE_SECS)
    {
        (receive_unix, true, Some(wire_ts))
    } else {
        (wire_ts, false, None)
    }
}

pub fn contains_self_mention(text: &str, self_node_name: &str) -> bool {
    !self_node_name.is_empty()
        && !is_mco_image_text(text)
        && text
            .to_lowercase()
            .contains(&format!("@[{}]", self_node_name.to_lowercase()))
}

pub fn parse_channel_sender_and_body(raw: &str) -> (Option<&str>, &str) {
    if let Some((prefix, rest)) = raw.split_once(':') {
        let sender = prefix.trim();
        let body = rest.trim();
        return ((!sender.is_empty()).then_some(sender), body);
    }
    (None, raw)
}

#[derive(Clone, Default)]
pub(crate) struct InboundRxContext {
    pub(crate) path_length_override: Option<u8>,
    pub(crate) rssi: Option<i64>,
    pub(crate) path_nodes: Option<Vec<u8>>,
    pub(crate) route_type: Option<u8>,
    pub(crate) region_scope: Option<String>,
    pub(crate) region_scope_matches: Vec<String>,
}

impl InboundRxContext {
    pub(crate) fn from_rx_entry(entry: &RxLogEntryDto) -> Self {
        Self {
            path_length_override: u8::try_from(entry.path_length).ok(),
            rssi: entry.rssi,
            path_nodes: Some(entry.path_nodes.clone()),
            route_type: u8::try_from(entry.route_type).ok().filter(|v| *v <= 3),
            region_scope: entry.region_scope.clone(),
            region_scope_matches: entry.region_scope_matches.clone(),
        }
    }
}

pub(crate) fn emit_inbound_committed(
    fx: &mut Fx,
    radio_id: RadioId,
    message_id: UuidBytes,
    contact_id: Option<UuidBytes>,
    channel_id: Option<UuidBytes>,
    suppress_notification: bool,
) {
    fx.push(EngineEffect::Push(
        crate::types::PushEvent::InboundMessageCommitted {
            radio_id,
            message_id,
            contact_id,
            channel_id,
            suppress_notification,
        },
    ));
}

pub(crate) fn emit_incoming_path_admission(
    admission: IncomingPathAdmission,
    message_id: UuidBytes,
    emit_canonical: bool,
    fx: &mut Fx,
) {
    match admission {
        IncomingPathAdmission::AdoptedCanonical if emit_canonical => {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::MessagesRegionUpdated(vec![message_id]),
            ));
        }
        IncomingPathAdmission::RecordedExtra(count) => {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::HeardRepeatRecorded { message_id, count },
            ));
        }
        _ => {}
    }
}

pub(crate) fn new_incoming_message_dto(
    id: UuidBytes,
    radio_id: RadioId,
    text: String,
    ts: (u32, bool, Option<u32>),
    received: (i64, DeliveryContext),
    wire_path_length: u8,
    rx: InboundRxContext,
) -> MessageDto {
    let (timestamp, timestamp_corrected, sender_timestamp) = ts;
    let (received_at_ms, ctx) = received;
    let mut dto = crate::send_queue::outgoing_message_dto(
        id,
        radio_id,
        text,
        timestamp,
        MessageStatus::Received,
    );
    dto.created_at_ms = received_at_ms;
    dto.sort_date_ms = match ctx {
        DeliveryContext::Live => received_at_ms,
        DeliveryContext::InitialSync { anchor } => unix_secs_to_ms(anchor.0),
    };
    dto.direction = MESSAGE_DIRECTION_INCOMING;
    dto.status = MessageStatus::Received;
    dto.text_type = TextType::PlainText.as_byte();
    dto.path_length = rx.path_length_override.unwrap_or(wire_path_length);
    dto.rssi = rx.rssi;
    dto.path_nodes = rx.path_nodes;
    dto.timestamp_corrected = timestamp_corrected;
    dto.sender_timestamp = sender_timestamp;
    dto.route_type = rx.route_type;
    dto.region_scope = rx.region_scope;
    dto.region_scope_matches = rx.region_scope_matches;
    dto
}

impl AppEngine {
    pub(crate) fn active_inbound_scope(&self) -> Option<(RadioId, String, bool)> {
        let s = self.session()?;
        if s.erase_in_progress || (s.is_retiring() && !s.is_flushing_pre_import_queue()) {
            return None;
        }
        Some((
            s.radio_id,
            s.node_name().to_owned(),
            s.sync.suppress_notifications,
        ))
    }

    pub(crate) fn is_channel_sender_blocked(&self, sender: &str) -> bool {
        let Some(norm) = ChannelSenderDisplayName::normalize(sender) else {
            return false;
        };
        self.session()
            .is_some_and(|s| s.sync.blocked_names.contains(&norm.match_key))
    }

    pub(crate) fn handle_inbound_contact_message(
        &mut self,
        msg: ContactMessage,
        ctx: DeliveryContext,
        cx: &mut Cx,
    ) -> AppRes {
        let Some((radio_id, _, _)) = self.active_inbound_scope() else {
            return Ok(());
        };
        if msg.text_type == TextType::CliData {
            return self.handle_inbound_cli_response(
                radio_id,
                msg.sender_public_key_prefix,
                msg.text,
                cx,
            );
        }
        if msg.text_type == TextType::Signed {
            return self.handle_inbound_room_message(radio_id, msg, cx.clock, cx.fx);
        }
        if msg.text_type == TextType::CliCommand {
            return Ok(());
        }
        let existing = self
            .store
            .fetch_contact_without_avatar_by_prefix(radio_id.0, &msg.sender_public_key_prefix)?
            .into_unique();
        self.admit_direct_message_resolved(msg, ctx, existing, cx.clock, cx.fx)
    }

    fn admit_direct_message_resolved(
        &mut self,
        msg: ContactMessage,
        ctx: DeliveryContext,
        contact: Option<ContactDto>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, self_name, suppress)) = self.active_inbound_scope() else {
            return Ok(());
        };
        let receive_unix = clock.unix.0;
        let received_at_ms = unix_secs_to_ms(receive_unix);
        let (display_ts, corrected, sender_ts) =
            adjust_inbound_timestamp(msg.sender_timestamp_secs, receive_unix);
        let contact_id = contact.as_ref().map(|c| c.id);
        let dedup_key = direct_message_dedup_key(
            &msg.sender_public_key_prefix,
            msg.sender_timestamp_secs,
            msg.text_type.as_byte(),
            &msg.text,
        );
        let msg_id = derive_message_id(&radio_id.0, &dedup_key);
        let rx_entry = self.store.find_dm_rx_log_entry(
            radio_id.0,
            msg.sender_timestamp_secs,
            &msg.sender_public_key_prefix,
        )?;
        let mut dto = new_incoming_message_dto(
            msg_id,
            radio_id,
            msg.text.clone(),
            (display_ts, corrected, sender_ts),
            (received_at_ms, ctx),
            msg.path_length,
            rx_entry
                .as_ref()
                .map(InboundRxContext::from_rx_entry)
                .unwrap_or_default(),
        );
        dto.contact_id = contact_id;
        dto.snr = msg.snr();
        dto.sender_key_prefix = Some(msg.sender_public_key_prefix.to_vec());
        dto.sender_node_name = contact.as_ref().map(|c| c.name.clone());
        dto.deduplication_key = Some(dedup_key);
        dto.contains_self_mention = contains_self_mention(&msg.text, &self_name);
        let is_viewing = self.is_in_foreground
            && contact_id.is_some()
            && self
                .session_for(radio_id)
                .is_some_and(|s| s.sync.active_conversation_contact == contact_id);
        let (admission, recorded_blocked) = self.store.admit_direct_message_with_rules(
            &dto,
            msg.text_type.as_byte(),
            contact.as_ref(),
            self.text_rules_preference.as_ref(),
            is_viewing,
        )?;
        if recorded_blocked {
            fx.push(EngineEffect::Dirty(crate::types::DirtyScopes::SETTINGS));
        }
        match admission {
            DirectMessageAdmission::Discarded | DirectMessageAdmission::Replay(_) => Ok(()),
            DirectMessageAdmission::Reaction(c) => {
                self.process_dm_reaction(radio_id, &c, &msg.text, received_at_ms, fx)
            }
            DirectMessageAdmission::Saved(current_contact) => {
                let is_blocked = current_contact.as_ref().is_some_and(|c| c.is_blocked);
                if let Some(current) = current_contact {
                    let ts = dto.sender_timestamp.unwrap_or(dto.timestamp);
                    let hash = generate_message_hash(&dto.text, ts);
                    let mco_hash = compute_mco_reaction_hash(ts, None, &dto.text);
                    self.flush_pending_dm_reactions(
                        radio_id,
                        &current,
                        &[hash.as_str(), mco_hash.as_str()],
                        dto.id,
                        fx,
                    )?;
                }
                emit_inbound_committed(
                    fx,
                    radio_id,
                    dto.id,
                    contact_id,
                    None,
                    suppress || is_blocked,
                );
                Ok(())
            }
        }
    }

    pub(crate) fn handle_inbound_channel_message(
        &mut self,
        msg: ChannelMessage,
        ctx: DeliveryContext,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, self_name, suppress)) = self.active_inbound_scope() else {
            return Ok(());
        };
        let is_verified = self
            .session_for(radio_id)
            .is_some_and(|s| s.verified_slots.contains(&msg.channel_index));
        let channel_id = if is_verified {
            self.store
                .fetch_channel_id_for_slot(radio_id.0, msg.channel_index)?
        } else {
            None
        };
        let Some(channel_id) = channel_id else {
            if is_verified && let Some(s) = self.session_for_mut(radio_id) {
                s.verified_slots.remove(&msg.channel_index);
            }
            let frame = UnassignedChannelFrame::Text {
                txt_type: msg.text_type.as_byte(),
                text: msg.text,
                path_len: msg.path_length,
                snr_quarter_db: msg.snr_quarter_db,
                sender_timestamp: msg.sender_timestamp_secs,
            };
            self.store.append_unassigned_channel_message(
                radio_id.0,
                msg.channel_index,
                unix_secs_to_ms(clock.unix.0),
                &frame,
            )?;
            return Ok(());
        };
        let receive_unix = clock.unix.0;
        let received_at_ms = unix_secs_to_ms(receive_unix);
        self.admit_inbound_channel_text_for_channel(
            radio_id,
            channel_id,
            &self_name,
            suppress,
            msg.text_type.as_byte(),
            &msg.text,
            msg.path_length,
            msg.snr(),
            msg.sender_timestamp_secs,
            ctx,
            receive_unix,
            received_at_ms,
            fx,
        )
    }

    pub(crate) fn promote_unassigned_channel_messages(
        &mut self,
        radio_id: RadioId,
        slot_index: u8,
        channel_id: UuidBytes,
        fx: &mut Fx,
    ) -> AppRes {
        let rows = self
            .store
            .drain_unassigned_channel_messages(radio_id.0, slot_index)?;
        if rows.is_empty() {
            return Ok(());
        }
        let (self_name, suppress) = self.session_for(radio_id).map_or_else(
            || (String::new(), true),
            |s| (s.node_name().to_owned(), s.sync.suppress_notifications),
        );
        for row in rows {
            let receive_unix = ms_to_unix_secs_floor(row.received_at_ms);
            let ctx = DeliveryContext::InitialSync {
                anchor: UnixSeconds(receive_unix),
            };
            match row.frame {
                UnassignedChannelFrame::Text {
                    txt_type,
                    text,
                    path_len,
                    snr_quarter_db,
                    sender_timestamp,
                } => {
                    self.admit_inbound_channel_text_for_channel(
                        radio_id,
                        channel_id,
                        &self_name,
                        suppress,
                        txt_type,
                        &text,
                        path_len,
                        snr_quarter_db.map(|v| f64::from(v) / 4.0),
                        sender_timestamp,
                        ctx,
                        receive_unix,
                        row.received_at_ms,
                        fx,
                    )?;
                }
                UnassignedChannelFrame::GroupData {
                    data_type,
                    payload_bytes,
                    path_len,
                    snr_quarter_db,
                } => {
                    self.admit_inbound_channel_datagram_for_channel(
                        radio_id,
                        channel_id,
                        suppress,
                        data_type,
                        &payload_bytes,
                        path_len,
                        f64::from(snr_quarter_db) / 4.0,
                        ctx,
                        receive_unix,
                        row.received_at_ms,
                        fx,
                    )?;
                }
            }
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn admit_inbound_channel_text_for_channel(
        &mut self,
        radio_id: RadioId,
        channel_id: UuidBytes,
        self_name: &str,
        suppress: bool,
        txt_type: u8,
        text: &str,
        path_length: u8,
        snr: Option<f64>,
        sender_timestamp_secs: u32,
        ctx: DeliveryContext,
        receive_unix: u32,
        received_at_ms: i64,
        fx: &mut Fx,
    ) -> AppRes {
        let (sender_opt, body) = parse_channel_sender_and_body(text);
        let Some(canonical_secret) = self.channel_canonical_secret(channel_id)? else {
            return Ok(());
        };
        let dedup_key =
            channel_text_dedup_key(&canonical_secret, sender_timestamp_secs, sender_opt, body);
        let matching_rx = self.matching_channel_text_rx_entries(
            radio_id,
            channel_id,
            &canonical_secret,
            sender_timestamp_secs,
            &dedup_key,
        )?;
        let rx_ctx = matching_rx
            .first()
            .map(InboundRxContext::from_rx_entry)
            .unwrap_or_default();
        if let Some(existing) = self
            .store
            .fetch_message_by_dedup_key(&dedup_key, radio_id.0)?
        {
            if let Some(ref path) = rx_ctx.path_nodes {
                let cctx = IncomingCanonicalContext {
                    route_type: rx_ctx.route_type.map(i64::from),
                    region_scope: rx_ctx.region_scope.clone(),
                    region_scope_matches: rx_ctx.region_scope_matches.clone(),
                };
                let admission = self.store.admit_incoming_path(
                    existing.id,
                    path,
                    rx_ctx.path_length_override.unwrap_or(path_length),
                    snr,
                    rx_ctx.rssi,
                    received_at_ms,
                    None,
                    Some(&cctx),
                )?;
                emit_incoming_path_admission(admission, existing.id, true, fx);
            }
            return Ok(());
        }
        if sender_opt.is_some_and(|s| self.is_channel_sender_blocked(s)) {
            return Ok(());
        }
        if let ChannelTextRulesDecision::Suppressed { recorded } =
            self.store.admit_channel_text_rules_by_id(
                &ChannelIdTextRulesInput {
                    radio_id: radio_id.0,
                    channel_id,
                    sender_timestamp: sender_timestamp_secs,
                    wire_text_type: txt_type,
                    wire_text: text.as_bytes(),
                    field_sender: sender_opt,
                    field_body: body,
                    arrived_at_ms: received_at_ms,
                    is_reaction: is_reaction_text(body, false),
                },
                self.text_rules_preference.as_ref(),
            )?
        {
            if recorded {
                fx.push(EngineEffect::Dirty(crate::types::DirtyScopes::SETTINGS));
            }
            return Ok(());
        }
        let reaction_sender = sender_opt.unwrap_or(UNKNOWN_CHANNEL_SENDER);
        if let Some(mco) = parse_mco_reaction(body) {
            let candidates = self.store.fetch_channel_message_candidates(
                radio_id.0,
                channel_id,
                REACTION_CANDIDATE_QUERY_LIMIT,
            )?;
            let payload = crate::sync_inbound_extras::ReactionPayload {
                sender_name: reaction_sender.to_owned(),
                emoji: mco.emoji,
                message_hash: mco.dart_hash,
                raw_text: body.to_owned(),
                received_at_ms,
            };
            if let Some(target) = candidates.into_iter().find(|c| {
                if is_reaction_text(&c.text, false) || is_channel_datagram(c) {
                    return false;
                }
                let sender = if c.direction == MESSAGE_DIRECTION_OUTGOING {
                    c.sender_node_name
                        .as_deref()
                        .or_else(|| (!self_name.is_empty()).then_some(self_name))
                } else {
                    c.sender_node_name.as_deref()
                };
                compute_mco_reaction_hash(
                    c.sender_timestamp.unwrap_or(c.timestamp),
                    sender,
                    &c.text,
                ) == payload.message_hash
            }) {
                self.admit_channel_reaction(radio_id, channel_id, target.id, payload, fx)?;
            } else {
                self.enqueue_pending_channel_reaction(
                    radio_id,
                    crate::sync_inbound_extras::PendingChannelReaction {
                        channel_id,
                        target_sender: None,
                        payload,
                    },
                );
            }
            return Ok(());
        }
        if let Some(parsed) = parse_channel_reaction(body) {
            let tid = self
                .store
                .find_channel_message_for_reaction(
                    radio_id.0,
                    channel_id,
                    &parsed,
                    Some(self_name),
                    REACTION_CANDIDATE_QUERY_LIMIT,
                )?
                .map(|m| m.id);
            let payload = crate::sync_inbound_extras::ReactionPayload {
                sender_name: reaction_sender.to_owned(),
                emoji: parsed.emoji,
                message_hash: parsed.message_hash,
                raw_text: body.to_owned(),
                received_at_ms,
            };
            if let Some(tid) = tid {
                self.admit_channel_reaction(radio_id, channel_id, tid, payload, fx)?;
            } else {
                self.enqueue_pending_channel_reaction(
                    radio_id,
                    crate::sync_inbound_extras::PendingChannelReaction {
                        channel_id,
                        target_sender: Some(parsed.target_sender),
                        payload,
                    },
                );
            }
            return Ok(());
        }
        let ts = adjust_inbound_timestamp(sender_timestamp_secs, receive_unix);
        let is_own = sender_opt.is_some_and(|s| channel_sender_display_names_match(s, self_name));
        let self_mention = !is_own && contains_self_mention(body, self_name);
        let msg_id = derive_message_id(&radio_id.0, &dedup_key);
        let mut dto = new_incoming_message_dto(
            msg_id,
            radio_id,
            body.to_owned(),
            ts,
            (received_at_ms, ctx),
            path_length,
            rx_ctx,
        );
        dto.channel_id = Some(channel_id);
        dto.text_type = txt_type;
        dto.snr = snr;
        dto.sender_node_name = sender_opt.map(ToOwned::to_owned);
        dto.deduplication_key = Some(dedup_key);
        dto.contains_self_mention = self_mention;
        let is_viewing = self.is_viewing_channel(radio_id, channel_id);
        if let ChannelMessageSaveOutcome::Duplicate(existing_id) =
            self.store.save_received_channel_message(&dto, is_viewing)?
        {
            for entry in &matching_rx {
                self.admit_rx_entry_path(existing_id, entry, fx)?;
            }
            return Ok(());
        }
        for entry in matching_rx.iter().skip(1) {
            self.admit_rx_entry_path(dto.id, entry, fx)?;
        }
        let ts_for_hash = dto.sender_timestamp.unwrap_or(dto.timestamp);
        let mco_hash = compute_mco_reaction_hash(ts_for_hash, sender_opt, &dto.text);
        if let Some(sender) = sender_opt {
            let hash = generate_message_hash(&dto.text, ts_for_hash);
            self.flush_pending_channel_reactions(
                radio_id,
                channel_id,
                Some(sender),
                &[hash.as_str(), mco_hash.as_str()],
                dto.id,
                fx,
            )?;
        } else {
            self.flush_pending_channel_reactions(
                radio_id,
                channel_id,
                None,
                &[mco_hash.as_str()],
                dto.id,
                fx,
            )?;
        }
        emit_inbound_committed(fx, radio_id, dto.id, None, Some(channel_id), suppress);
        Ok(())
    }

    pub(crate) fn admit_rx_entry_path(
        &mut self,
        message_id: UuidBytes,
        entry: &RxLogEntryDto,
        fx: &mut Fx,
    ) -> AppRes {
        let cctx = canonical_context_from_rx_entry(entry);
        let admission = self.store.admit_incoming_path(
            message_id,
            &entry.path_nodes,
            u8::try_from(entry.path_length).unwrap_or(0),
            entry.snr,
            entry.rssi,
            entry.received_at_ms,
            Some(entry.id),
            Some(&cctx),
        )?;
        emit_incoming_path_admission(admission, message_id, false, fx);
        Ok(())
    }

    fn matching_channel_text_rx_entries(
        &self,
        radio_id: RadioId,
        channel_id: UuidBytes,
        canonical_secret: &[u8; 16],
        sender_timestamp_secs: u32,
        dedup_key: &str,
    ) -> AppRes<Vec<RxLogEntryDto>> {
        let raw = self.store.fetch_rx_log_entries_for_channel_sender_ts(
            radio_id.0,
            channel_id,
            sender_timestamp_secs,
        )?;
        Ok(raw
            .into_iter()
            .filter(|entry| {
                let Some(text) = entry.decoded_text.as_deref() else {
                    return false;
                };
                let (sender_opt, body) = parse_channel_sender_and_body(text);
                channel_text_dedup_key(canonical_secret, sender_timestamp_secs, sender_opt, body)
                    == dedup_key
            })
            .collect())
    }

    pub(crate) fn is_viewing_channel(&self, radio_id: RadioId, channel_id: UuidBytes) -> bool {
        self.is_in_foreground
            && self
                .session_for(radio_id)
                .is_some_and(|s| s.sync.active_conversation_channel == Some(channel_id))
    }
}
