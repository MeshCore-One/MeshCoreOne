use crate::engine::AppEngine;
use crate::error::{AppRes, Fx};
use crate::sync_inbound::emit_inbound_committed;
use crate::sync_inbound::{
    DeliveryContext, InboundRxContext, adjust_inbound_timestamp, new_incoming_message_dto,
};
use crate::types::{
    DATAGRAM_RX_CORRELATION_WINDOW_MS, EngineClock, EngineEffect, PENDING_REACTIONS_CAP,
    REACTION_CANDIDATE_QUERY_LIMIT,
};
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, decode_channel_app_data_envelope,
};
use mc1_codecs::meshseq::{FORMAT_BYTE as MESH_SEQ_FORMAT_BYTE, validate_payload};
use mc1_codecs::reactions::{
    compute_mco_reaction_hash, generate_untimed_hash, parse_dm_reaction, parse_mco_reaction,
};
use mc1_codecs::{RadioId, channel_datagram_dedup_key};
use mc1_store::backup::dto::{
    ContactDto, MessageDto, MessagePayloadKind, ReactionDto, ReactionStatus,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::{derive_message_id, derive_reaction_id, unix_secs_to_ms};
use mc1_store::store::messages::{ChannelMessageSaveOutcome, MESSAGE_DIRECTION_OUTGOING};
use mc1_store::store::{ChannelIdTextRulesInput, ChannelTextRulesDecision, UnassignedChannelFrame};
use meshcore::{ChannelDatagram, PayloadType};
use std::collections::VecDeque;

const MCO_IMAGE_SUBTYPE_NIBBLE: u8 = 0x01;
const MCO_IMAGE_V4_SUBTYPE: u8 = 0x14;

pub(crate) fn bounded_push_back<T>(queue: &mut VecDeque<T>, cap: usize, item: T) {
    if queue.len() >= cap {
        queue.pop_front();
    }
    queue.push_back(item);
}

fn drain_matching_items<T>(queue: &mut VecDeque<T>, mut pred: impl FnMut(&T) -> bool) -> Vec<T> {
    let mut matched = Vec::new();
    let mut remaining = VecDeque::with_capacity(queue.len());
    while let Some(item) = queue.pop_front() {
        if pred(&item) {
            matched.push(item);
        } else {
            remaining.push_back(item);
        }
    }
    *queue = remaining;
    matched
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct ReactionPayload {
    pub(crate) sender_name: String,
    pub(crate) emoji: String,
    pub(crate) message_hash: String,
    pub(crate) raw_text: String,
    pub(crate) received_at_ms: i64,
}

pub(crate) fn emit_reaction_committed(
    fx: &mut Fx,
    radio_id: RadioId,
    admission: mc1_store::store::reactions::ReactionAdmission,
    contact_id: Option<UuidBytes>,
    channel_id: Option<UuidBytes>,
) {
    if admission.inserted {
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::ReactionCommitted {
                radio_id,
                message_id: admission.message_id,
                summary: admission.summary,
                contact_id,
                channel_id,
            },
        ));
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct PendingChannelReaction {
    pub(crate) channel_id: UuidBytes,
    pub(crate) target_sender: Option<String>,
    pub(crate) payload: ReactionPayload,
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct PendingDmReaction {
    pub(crate) contact_id: UuidBytes,
    pub(crate) payload: ReactionPayload,
}

struct DecodedChannelDatagram {
    payload_kind: MessagePayloadKind,
    wire_send_time: Option<u32>,
}

fn decode_channel_datagram_payload(
    data_type: u16,
    app_payload: &[u8],
) -> Option<DecodedChannelDatagram> {
    match data_type {
        MCO_IMAGE_APP_DATA_TYPE => {
            let &first = app_payload.first()?;
            if (first >> 4) != MCO_IMAGE_SUBTYPE_NIBBLE {
                return None;
            }
            if first == MCO_IMAGE_V4_SUBTYPE && app_payload.len() <= 1 {
                return None;
            }
            Some(DecodedChannelDatagram {
                payload_kind: MessagePayloadKind::McoImage,
                wire_send_time: None,
            })
        }
        MESH_SEQ_APP_DATA_TYPE => {
            if app_payload.len() <= 5
                || app_payload[0] != MESH_SEQ_FORMAT_BYTE
                || validate_payload(&app_payload[5..]).is_err()
            {
                return None;
            }
            let ts = u32::from_le_bytes(app_payload[1..5].try_into().ok()?);
            Some(DecodedChannelDatagram {
                payload_kind: MessagePayloadKind::MeshSeq,
                wire_send_time: Some(ts),
            })
        }
        _ => None,
    }
}

impl AppEngine {
    pub(crate) fn process_dm_reaction(
        &mut self,
        radio_id: RadioId,
        contact: &ContactDto,
        raw_text: &str,
        received_at_ms: i64,
        fx: &mut Fx,
    ) -> AppRes {
        let sender_name = contact
            .nickname
            .as_deref()
            .unwrap_or(&contact.name)
            .to_owned();
        if let Some(mco) = parse_mco_reaction(raw_text) {
            let candidates = self.store.fetch_dm_message_candidates(
                radio_id.0,
                contact.id,
                REACTION_CANDIDATE_QUERY_LIMIT,
            )?;
            let payload = ReactionPayload {
                sender_name,
                emoji: mco.emoji,
                message_hash: mco.dart_hash,
                raw_text: raw_text.to_owned(),
                received_at_ms,
            };
            if let Some(target) = candidates.into_iter().find(|c| {
                compute_mco_reaction_hash(c.sender_timestamp.unwrap_or(c.timestamp), None, &c.text)
                    == payload.message_hash
            }) {
                self.admit_dm_reaction(radio_id, contact, target.id, payload, fx)?;
            } else {
                let q = self.pending_dm_reactions.entry(radio_id).or_default();
                bounded_push_back(
                    q,
                    PENDING_REACTIONS_CAP,
                    PendingDmReaction {
                        contact_id: contact.id,
                        payload,
                    },
                );
            }
            return Ok(());
        }
        let Some(parsed) = parse_dm_reaction(raw_text) else {
            return Ok(());
        };
        let payload = ReactionPayload {
            sender_name,
            emoji: parsed.emoji,
            message_hash: parsed.message_hash,
            raw_text: raw_text.to_owned(),
            received_at_ms,
        };
        if let Some(target) = self.store.find_dm_message_for_reaction(
            radio_id.0,
            contact.id,
            &payload.message_hash,
            REACTION_CANDIDATE_QUERY_LIMIT,
        )? {
            self.admit_dm_reaction(radio_id, contact, target.id, payload, fx)?;
        } else {
            let q = self.pending_dm_reactions.entry(radio_id).or_default();
            bounded_push_back(
                q,
                PENDING_REACTIONS_CAP,
                PendingDmReaction {
                    contact_id: contact.id,
                    payload,
                },
            );
        }
        Ok(())
    }

    fn build_reaction(
        &self,
        radio_id: RadioId,
        message_id: UuidBytes,
        contact_id: Option<UuidBytes>,
        p: ReactionPayload,
    ) -> ReactionDto {
        let id = derive_reaction_id(&message_id, &p.sender_name, &p.emoji);
        ReactionDto {
            id,
            message_id,
            emoji: p.emoji,
            sender_name: p.sender_name,
            message_hash: p.message_hash,
            raw_text: p.raw_text,
            received_at_ms: p.received_at_ms,
            contact_id,
            radio_id: radio_id.0,
            status: ReactionStatus::Incoming,
            failure_seen: false,
            updated_at_ms: 0,
        }
    }

    fn admit_dm_reaction(
        &mut self,
        radio_id: RadioId,
        contact: &ContactDto,
        target_message_id: UuidBytes,
        payload: ReactionPayload,
        fx: &mut Fx,
    ) -> AppRes {
        let dto = self.build_reaction(radio_id, target_message_id, Some(contact.id), payload);
        if let Some(adm) = self.store.admit_direct_message_reaction(&dto, contact)? {
            emit_reaction_committed(fx, radio_id, adm, Some(contact.id), None);
        }
        Ok(())
    }

    pub(crate) fn flush_pending_dm_reactions(
        &mut self,
        radio_id: RadioId,
        contact: &ContactDto,
        message_hashes: &[&str],
        target_message_id: UuidBytes,
        fx: &mut Fx,
    ) -> AppRes {
        let matched = self
            .pending_dm_reactions
            .get_mut(&radio_id)
            .map(|q| {
                drain_matching_items(q, |i| {
                    i.contact_id == contact.id
                        && message_hashes.contains(&i.payload.message_hash.as_str())
                })
            })
            .unwrap_or_default();
        for i in matched {
            self.admit_dm_reaction(radio_id, contact, target_message_id, i.payload, fx)?;
        }
        Ok(())
    }

    pub(crate) fn handle_inbound_channel_datagram(
        &mut self,
        dgram: ChannelDatagram,
        ctx: DeliveryContext,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, _, suppress)) = self.active_inbound_scope() else {
            return Ok(());
        };
        let is_verified = self
            .session_for(radio_id)
            .is_some_and(|s| s.verified_slots.contains(&dgram.channel_index));
        let channel_id = if is_verified {
            self.store
                .fetch_channel_id_for_slot(radio_id.0, dgram.channel_index)?
        } else {
            None
        };
        let Some(channel_id) = channel_id else {
            if is_verified && let Some(s) = self.session_for_mut(radio_id) {
                s.verified_slots.remove(&dgram.channel_index);
            }
            let frame = UnassignedChannelFrame::GroupData {
                data_type: dgram.data_type,
                payload_bytes: dgram.data,
                path_len: dgram.path_length,
                snr_quarter_db: dgram.snr_quarter_db,
            };
            self.store.append_unassigned_channel_message(
                radio_id.0,
                dgram.channel_index,
                unix_secs_to_ms(clock.unix.0),
                &frame,
            )?;
            return Ok(());
        };
        let receive_unix = clock.unix.0;
        let received_at_ms = unix_secs_to_ms(receive_unix);
        self.admit_inbound_channel_datagram_for_channel(
            radio_id,
            channel_id,
            suppress,
            dgram.data_type,
            &dgram.data,
            dgram.path_length,
            dgram.snr(),
            ctx,
            receive_unix,
            received_at_ms,
            fx,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn admit_inbound_channel_datagram_for_channel(
        &mut self,
        radio_id: RadioId,
        channel_id: UuidBytes,
        suppress: bool,
        data_type: u16,
        data: &[u8],
        path_length: u8,
        snr: f64,
        ctx: DeliveryContext,
        receive_unix: u32,
        received_at_ms: i64,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((sender, app_payload)) = decode_channel_app_data_envelope(data) else {
            return Ok(());
        };
        let Some(decoded) = decode_channel_datagram_payload(data_type, app_payload) else {
            return Ok(());
        };
        let Some(canonical_secret) = self.channel_canonical_secret(channel_id)? else {
            return Ok(());
        };
        let dedup_key = channel_datagram_dedup_key(&canonical_secret, data_type, data);
        if let Some(existing) = self
            .store
            .fetch_message_by_dedup_key(&dedup_key, radio_id.0)?
        {
            if existing.direction != MESSAGE_DIRECTION_OUTGOING {
                self.harvest_datagram_paths(
                    radio_id,
                    &existing,
                    data_type,
                    data,
                    existing.created_at_ms,
                    fx,
                )?;
            }
            return Ok(());
        }
        if self.is_channel_sender_blocked(&sender) {
            return Ok(());
        }
        if let ChannelTextRulesDecision::Suppressed { recorded } =
            self.store.admit_channel_text_rules_by_id(
                &ChannelIdTextRulesInput {
                    radio_id: radio_id.0,
                    channel_id,
                    sender_timestamp: decoded.wire_send_time.unwrap_or(0),
                    wire_text_type: meshcore::TextType::PlainText.as_byte(),
                    wire_text: data,
                    field_sender: (!sender.is_empty()).then_some(sender.as_str()),
                    field_body: "",
                    arrived_at_ms: received_at_ms,
                    is_reaction: false,
                },
                self.text_rules_preference.as_ref(),
            )?
        {
            if recorded {
                fx.push(EngineEffect::Dirty(crate::types::DirtyScopes::SETTINGS));
            }
            return Ok(());
        }
        let has_wire_send_time = decoded.wire_send_time.is_some_and(|ts| ts != 0);
        let ts = match decoded.wire_send_time {
            Some(ts) if ts != 0 => adjust_inbound_timestamp(ts, receive_unix),
            _ => (receive_unix, true, Some(0)),
        };
        let sender_node_name = if data_type == MESH_SEQ_APP_DATA_TYPE || !sender.is_empty() {
            Some(sender.clone())
        } else {
            None
        };
        let msg_id = derive_message_id(&radio_id.0, &dedup_key);
        let mut dto = new_incoming_message_dto(
            msg_id,
            radio_id,
            String::new(),
            ts,
            (received_at_ms, ctx),
            path_length,
            InboundRxContext::default(),
        );
        dto.channel_id = Some(channel_id);
        dto.snr = Some(snr);
        dto.sender_node_name = sender_node_name;
        dto.deduplication_key = Some(dedup_key);
        dto.payload_kind = decoded.payload_kind;
        dto.media_blob = Some(data.to_vec());
        dto.has_wire_send_time = has_wire_send_time;
        dto.has_inline_media = false;
        dto.transport_raw_value = Some(decoded.payload_kind.to_transport().as_i64() as u8);
        let is_viewing = self.is_viewing_channel(radio_id, channel_id);
        if let ChannelMessageSaveOutcome::Duplicate(existing_id) =
            self.store.save_received_channel_message(&dto, is_viewing)?
        {
            if let Some(existing) = self.store.fetch_message(existing_id)?
                && existing.direction != MESSAGE_DIRECTION_OUTGOING
            {
                self.harvest_datagram_paths(
                    radio_id,
                    &existing,
                    data_type,
                    data,
                    existing.created_at_ms,
                    fx,
                )?;
            }
            return Ok(());
        }
        self.harvest_datagram_paths(radio_id, &dto, data_type, data, dto.created_at_ms, fx)?;
        if !sender.is_empty() {
            let hash = generate_untimed_hash(data);
            self.flush_pending_channel_reactions(
                radio_id,
                channel_id,
                Some(sender.as_str()),
                &[hash.as_str()],
                dto.id,
                fx,
            )?;
        }
        emit_inbound_committed(fx, radio_id, dto.id, None, Some(channel_id), suppress);
        Ok(())
    }

    pub(crate) fn harvest_datagram_paths(
        &mut self,
        radio_id: RadioId,
        message: &MessageDto,
        data_type: u16,
        blob: &[u8],
        anchor_epoch_ms: i64,
        fx: &mut Fx,
    ) -> AppRes {
        let Some(channel_id) = message.channel_id else {
            return Ok(());
        };
        let raw = self.store.fetch_rx_log_entries_in_window(
            radio_id.0,
            channel_id,
            PayloadType::GroupData.as_byte(),
            anchor_epoch_ms.saturating_sub(DATAGRAM_RX_CORRELATION_WINDOW_MS),
            anchor_epoch_ms.saturating_add(DATAGRAM_RX_CORRELATION_WINDOW_MS),
        )?;
        let matching: Vec<_> = raw
            .into_iter()
            .filter(|e| {
                e.channel_id == Some(channel_id)
                    && e.datagram_data_type == Some(data_type)
                    && e.datagram_data.as_deref() == Some(blob)
            })
            .collect();
        for e in matching {
            self.admit_rx_entry_path(message.id, &e, fx)?;
        }
        Ok(())
    }

    pub(crate) fn admit_channel_reaction(
        &mut self,
        radio_id: RadioId,
        channel_id: UuidBytes,
        target_message_id: UuidBytes,
        payload: ReactionPayload,
        fx: &mut Fx,
    ) -> AppRes {
        let dto = self.build_reaction(radio_id, target_message_id, None, payload);
        if let Some(adm) = self.store.admit_reaction(&dto)? {
            emit_reaction_committed(fx, radio_id, adm, None, Some(channel_id));
        }
        Ok(())
    }

    pub(crate) fn enqueue_pending_channel_reaction(
        &mut self,
        radio_id: RadioId,
        pending: PendingChannelReaction,
    ) {
        let q = self.pending_reactions.entry(radio_id).or_default();
        bounded_push_back(q, PENDING_REACTIONS_CAP, pending);
    }

    pub(crate) fn flush_pending_channel_reactions(
        &mut self,
        radio_id: RadioId,
        channel_id: UuidBytes,
        sender_name: Option<&str>,
        message_hashes: &[&str],
        target_message_id: UuidBytes,
        fx: &mut Fx,
    ) -> AppRes {
        let matched = self
            .pending_reactions
            .get_mut(&radio_id)
            .map(|q| {
                drain_matching_items(q, |i| {
                    i.channel_id == channel_id
                        && i.target_sender
                            .as_deref()
                            .is_none_or(|ts| Some(ts) == sender_name)
                        && message_hashes.contains(&i.payload.message_hash.as_str())
                })
            })
            .unwrap_or_default();
        for i in matched {
            self.admit_channel_reaction(radio_id, channel_id, target_message_id, i.payload, fx)?;
        }
        Ok(())
    }
}
