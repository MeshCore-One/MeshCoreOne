use crate::engine::AppEngine;
use crate::error::{AppRes, Fx};
use crate::sync_inbound::emit_inbound_committed;
use crate::sync_inbound::{
    DeliveryContext, InboundRxContext, adjust_inbound_timestamp, new_incoming_message_dto,
};
use crate::types::{
    DATAGRAM_RX_CORRELATION_WINDOW_SECS, EngineClock, EngineEffect, PENDING_REACTIONS_CAP,
    REACTION_CANDIDATE_QUERY_LIMIT,
};
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport, encode_base91,
    is_valid_v4_song,
};
use mc1_codecs::reactions::{
    compute_mco_reaction_hash, generate_untimed_hash, parse_dm_reaction, parse_mco_reaction,
};
use mc1_codecs::{RadioId, channel_mco_image_dedup_key, channel_mesh_seq_dedup_key};
use mc1_store::backup::dto::{ContactDto, MessageDto, ReactionDto};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::messages::{ChannelMessageSaveOutcome, MESSAGE_DIRECTION_OUTGOING};
use mc1_store::store::{ChannelTextRulesDecision, ChannelTextRulesInput};
use meshcore::{ChannelDatagram, PayloadType};
use std::collections::VecDeque;

const MCO_IMAGE_SUBTYPE_NIBBLE: u8 = 0x01;
const MCO_IMAGE_V4_SUBTYPE: u8 = 0x14;
const MESH_SEQ_FORMAT_BYTE: u8 = 0x44;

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

pub(crate) fn channel_datagram_dedup_key(
    channel_index: u8,
    data_type: u16,
    raw_data: &[u8],
) -> Option<String> {
    match data_type {
        MCO_IMAGE_APP_DATA_TYPE => Some(channel_mco_image_dedup_key(channel_index, raw_data)),
        MESH_SEQ_APP_DATA_TYPE => Some(channel_mesh_seq_dedup_key(channel_index, raw_data)),
        _ => None,
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct ReactionPayload {
    pub(crate) sender_name: String,
    pub(crate) emoji: String,
    pub(crate) message_hash: String,
    pub(crate) raw_text: String,
    pub(crate) received_at: f64,
}

pub(crate) fn emit_reaction_committed(
    fx: &mut Fx,
    radio_id: RadioId,
    admission: mc1_store::store::reactions::ReactionAdmission,
    contact_id: Option<UuidBytes>,
    channel_index: Option<u8>,
) {
    if admission.inserted {
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::ReactionCommitted {
                radio_id,
                message_id: admission.message_id,
                summary: admission.summary,
                contact_id,
                channel_index,
            },
        ));
    }
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct PendingChannelReaction {
    pub(crate) channel_index: u8,
    pub(crate) target_sender: String,
    pub(crate) payload: ReactionPayload,
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct PendingDmReaction {
    pub(crate) contact_id: UuidBytes,
    pub(crate) payload: ReactionPayload,
}

use mc1_codecs::media::decode_channel_app_data_envelope;

fn decode_channel_datagram_payload(
    channel_index: u8,
    data_type: u16,
    raw_data: &[u8],
    app_payload: &[u8],
) -> Option<(String, String, Option<u32>)> {
    match data_type {
        MCO_IMAGE_APP_DATA_TYPE => {
            let &first = app_payload.first()?;
            if (first >> 4) != MCO_IMAGE_SUBTYPE_NIBBLE {
                return None;
            }
            let encoded = if first == MCO_IMAGE_V4_SUBTYPE {
                let body = app_payload.get(1..)?;
                if body.is_empty() {
                    return None;
                }
                format!("im4:{}", encode_base91(body))
            } else {
                format!("im{}:{}", first & 0x0F, encode_base91(app_payload))
            };
            Some((
                channel_mco_image_dedup_key(channel_index, raw_data),
                encoded,
                None,
            ))
        }
        MESH_SEQ_APP_DATA_TYPE => {
            if app_payload.len() <= 5
                || app_payload[0] != MESH_SEQ_FORMAT_BYTE
                || !is_valid_v4_song(&app_payload[5..])
            {
                return None;
            }
            let ts = u32::from_le_bytes(app_payload[1..5].try_into().ok()?);
            Some((
                channel_mesh_seq_dedup_key(channel_index, raw_data),
                format!("sq1:{}", encode_base91(&app_payload[5..])),
                Some(ts),
            ))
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
        received_at: f64,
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
            if let Some(target) = candidates.into_iter().find(|c| {
                compute_mco_reaction_hash(c.sender_timestamp.unwrap_or(c.timestamp), None, &c.text)
                    == mco.dart_hash
            }) {
                self.admit_dm_reaction(
                    radio_id,
                    contact,
                    target.id,
                    ReactionPayload {
                        sender_name,
                        emoji: mco.emoji,
                        message_hash: mco.dart_hash,
                        raw_text: raw_text.to_owned(),
                        received_at,
                    },
                    fx,
                )?;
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
            received_at,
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
        &mut self,
        radio_id: RadioId,
        message_id: UuidBytes,
        channel_index: Option<u8>,
        contact_id: Option<UuidBytes>,
        p: ReactionPayload,
    ) -> AppRes<ReactionDto> {
        Ok(ReactionDto {
            id: mc1_store::codec::uuid_v4::new_uuid_v4()?,
            message_id,
            emoji: p.emoji,
            sender_name: p.sender_name,
            message_hash: p.message_hash,
            raw_text: p.raw_text,
            received_at: p.received_at,
            channel_index,
            contact_id,
            radio_id: radio_id.0,
        })
    }

    fn admit_dm_reaction(
        &mut self,
        radio_id: RadioId,
        contact: &ContactDto,
        target_message_id: UuidBytes,
        payload: ReactionPayload,
        fx: &mut Fx,
    ) -> AppRes {
        let dto =
            self.build_reaction(radio_id, target_message_id, None, Some(contact.id), payload)?;
        if let Some(adm) = self.store.admit_direct_message_reaction(&dto, contact)? {
            emit_reaction_committed(fx, radio_id, adm, Some(contact.id), None);
        }
        Ok(())
    }

    pub(crate) fn flush_pending_dm_reactions(
        &mut self,
        radio_id: RadioId,
        contact: &ContactDto,
        message_hash: &str,
        target_message_id: UuidBytes,
        fx: &mut Fx,
    ) -> AppRes {
        let matched = self
            .pending_dm_reactions
            .get_mut(&radio_id)
            .map(|q| {
                drain_matching_items(q, |i| {
                    i.contact_id == contact.id && i.payload.message_hash == message_hash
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
        let Some((sender, app_payload)) = decode_channel_app_data_envelope(&dgram.data) else {
            return Ok(());
        };
        let Some((dedup_key, text, wire_send_time)) = decode_channel_datagram_payload(
            dgram.channel_index,
            dgram.data_type,
            &dgram.data,
            app_payload,
        ) else {
            return Ok(());
        };
        let receive_unix = clock.unix.0;
        let received_at = f64::from(receive_unix);
        if let Some(existing) = self
            .store
            .fetch_message_by_dedup_key(&dedup_key, radio_id.0)?
        {
            if existing.direction != MESSAGE_DIRECTION_OUTGOING {
                self.harvest_datagram_paths(
                    radio_id,
                    &existing,
                    dgram.data_type,
                    &dgram.data,
                    existing.created_at,
                    fx,
                )?;
            }
            return Ok(());
        }
        if self.is_channel_sender_blocked(&sender) {
            return Ok(());
        }
        let channel = self
            .store
            .fetch_channel_by_index(radio_id.0, dgram.channel_index)?;
        let wire_text = format!("{sender}: {text}");
        if let ChannelTextRulesDecision::Suppressed { recorded } =
            self.store.admit_channel_text_rules(
                &ChannelTextRulesInput {
                    radio_id: radio_id.0,
                    channel_index: dgram.channel_index,
                    sender_timestamp: wire_send_time.unwrap_or(0),
                    wire_text_type: meshcore::TextType::PlainText.as_byte(),
                    wire_text: wire_text.as_bytes(),
                    field_sender: (!sender.is_empty()).then_some(sender.as_str()),
                    field_body: &text,
                    arrived_at: received_at,
                    is_reaction: false,
                },
                self.text_rules_preference.as_ref(),
            )?
        {
            if recorded {
                fx.push(EngineEffect::Push(crate::types::PushEvent::DirtyScopes(
                    crate::types::DirtyScopes::SETTINGS,
                )));
            }
            return Ok(());
        }
        let ts = match wire_send_time {
            Some(ts) if ts != 0 => adjust_inbound_timestamp(ts, receive_unix),
            _ => (receive_unix, true, Some(0)),
        };
        let sender_node_name = if dgram.data_type == MESH_SEQ_APP_DATA_TYPE || !sender.is_empty() {
            Some(sender.clone())
        } else {
            None
        };
        let mut dto = new_incoming_message_dto(
            mc1_store::codec::uuid_v4::new_uuid_v4()?,
            radio_id,
            text,
            ts,
            (received_at, ctx),
            dgram.path_length,
            InboundRxContext::default(),
        );
        dto.channel_index = Some(dgram.channel_index);
        dto.snr = Some(dgram.snr());
        dto.sender_node_name = sender_node_name;
        dto.deduplication_key = Some(dedup_key.clone());
        dto.transport_raw_value = Some(
            match dgram.data_type {
                MCO_IMAGE_APP_DATA_TYPE => MessageTransport::ChannelDataMcoImage,
                MESH_SEQ_APP_DATA_TYPE => MessageTransport::ChannelDataMeshSeq,
                _ => MessageTransport::Text,
            }
            .as_i64() as u8,
        );
        if matches!(
            self.store.save_received_channel_message(&dto)?,
            ChannelMessageSaveOutcome::Duplicate(_)
        ) {
            return Ok(());
        }
        self.harvest_datagram_paths(
            radio_id,
            &dto,
            dgram.data_type,
            &dgram.data,
            dto.created_at,
            fx,
        )?;
        if !sender.is_empty() {
            let hash = generate_untimed_hash(&dgram.data);
            self.flush_pending_channel_reactions(
                radio_id,
                dgram.channel_index,
                &sender,
                &hash,
                dto.id,
                fx,
            )?;
        }
        self.update_channel_counters_after_receive(
            channel.as_ref().map(|c| c.id),
            dgram.channel_index,
            received_at,
            false,
        )?;
        emit_inbound_committed(
            fx,
            radio_id,
            dto.id,
            None,
            Some(dgram.channel_index),
            suppress,
        );
        Ok(())
    }

    pub(crate) fn harvest_datagram_paths(
        &mut self,
        radio_id: RadioId,
        message: &MessageDto,
        data_type: u16,
        blob: &[u8],
        anchor_epoch: f64,
        fx: &mut Fx,
    ) -> AppRes {
        let Some(channel_index) = message.channel_index else {
            return Ok(());
        };
        let raw = self.store.fetch_rx_log_entries_in_window(
            radio_id.0,
            channel_index,
            PayloadType::GroupData.as_byte(),
            anchor_epoch - DATAGRAM_RX_CORRELATION_WINDOW_SECS,
            anchor_epoch + DATAGRAM_RX_CORRELATION_WINDOW_SECS,
        )?;
        let matching: Vec<_> = raw
            .into_iter()
            .filter(|e| {
                e.channel_index == Some(i64::from(channel_index))
                    && e.datagram_data_type == Some(data_type)
                    && e.datagram_data.as_deref() == Some(blob)
            })
            .collect();
        let is_outgoing = message.direction == MESSAGE_DIRECTION_OUTGOING;
        for e in matching {
            if is_outgoing {
                let Ok(path_len) = u8::try_from(e.path_length) else {
                    continue;
                };
                if let Some(count) = self.store.admit_sent_echo(
                    message.id,
                    message.timestamp,
                    e.received_at,
                    &e.path_nodes,
                    path_len,
                    e.snr,
                    e.rssi,
                    Some(e.id),
                )? {
                    fx.push(EngineEffect::Push(
                        crate::types::PushEvent::HeardRepeatRecorded {
                            message_id: message.id,
                            count,
                        },
                    ));
                }
            } else {
                self.admit_rx_entry_path(message.id, &e, fx)?;
            }
        }
        Ok(())
    }

    pub(crate) fn admit_channel_reaction(
        &mut self,
        radio_id: RadioId,
        channel_index: u8,
        target_message_id: UuidBytes,
        payload: ReactionPayload,
        fx: &mut Fx,
    ) -> AppRes {
        let dto = self.build_reaction(
            radio_id,
            target_message_id,
            Some(channel_index),
            None,
            payload,
        )?;
        if let Some(adm) = self.store.admit_reaction(&dto)? {
            emit_reaction_committed(fx, radio_id, adm, None, Some(channel_index));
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
        channel_index: u8,
        sender_name: &str,
        message_hash: &str,
        target_message_id: UuidBytes,
        fx: &mut Fx,
    ) -> AppRes {
        let matched = self
            .pending_reactions
            .get_mut(&radio_id)
            .map(|q| {
                drain_matching_items(q, |i| {
                    i.channel_index == channel_index
                        && i.target_sender == sender_name
                        && i.payload.message_hash == message_hash
                })
            })
            .unwrap_or_default();
        for i in matched {
            self.admit_channel_reaction(radio_id, channel_index, target_message_id, i.payload, fx)?;
        }
        Ok(())
    }
}
