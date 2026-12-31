use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx};
use crate::link_dispatch::CommandTag;
use crate::radio_link::CommandOutput;
use crate::sync::SyncRunStage;
use crate::sync_inbound::DeliveryContext;
use crate::types::{EngineEffect, SyncPhaseStatus};
use mc1_store::mc1_log;
use meshcore::{Command, InboundPacket, ParsedRxLogData, PayloadType, read_u32_le_at};
use tracing::Level;

const TRACE_HEADER_BYTES: usize = 9;

pub fn extract_trace_snr(parsed: &ParsedRxLogData) -> Option<(u32, f64, Option<f64>)> {
    if parsed.route_type.is_flood()
        || parsed.payload_type != PayloadType::Trace
        || parsed.packet_payload.len() < TRACE_HEADER_BYTES
    {
        return None;
    }
    let path_len = parsed.path_length_byte();
    if usize::from(path_len) >= meshcore::MAX_PATH_BYTES {
        return None;
    }
    let flags = parsed.packet_payload[TRACE_HEADER_BYTES - 1];
    let path_sz = u16::from(flags & 0x03);
    let hash_len = parsed.packet_payload.len() - TRACE_HEADER_BYTES;
    let offset = usize::from(u16::from(path_len) << path_sz);
    if offset < hash_len {
        return None;
    }
    let tag = read_u32_le_at(&parsed.packet_payload, 0)?;
    let remote = parsed
        .trace_snrs_quarter_db()?
        .last()
        .map(|&s| f64::from(s) / 4.0);
    Some((tag, parsed.snr()?, remote))
}

impl AppEngine {
    pub(crate) fn start_message_polling_stage(&mut self, cx: &mut Cx) -> AppRes {
        self.end_sync_activity_once(cx.fx);
        let Some(s) = self.session_mut() else {
            return Ok(());
        };
        let Some(run) = s.sync.active_run_mut() else {
            return Ok(());
        };
        run.stage = SyncRunStage::PollingMessages {
            anchor: cx.clock.unix,
        };
        if s.erase_in_progress {
            return self.finish_message_polling(false, cx);
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::SyncPollNextMessage,
            Command::GetMessage,
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue message poll", pub error = %err);
            return self.fail_message_polling(cx);
        }
        Ok(())
    }

    pub(crate) fn on_sync_poll_next_message_finished(
        &mut self,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        if !self.session().is_some_and(|s| s.sync.is_polling_messages()) {
            return Ok(());
        }
        match out {
            Ok(CommandOutput::Packet(InboundPacket::NoMoreMessages)) => {
                if let Some(s) = self.session_mut()
                    && let Some(run) = s.sync.active_run_mut()
                {
                    run.messages_status = SyncPhaseStatus::Clean;
                }
                return self.finish_message_polling(true, cx);
            }
            Ok(CommandOutput::Packet(
                InboundPacket::ContactMessageReceived(_)
                | InboundPacket::ChannelMessageReceived(_)
                | InboundPacket::ChannelDataReceived(_),
            )) => {}
            Ok(_) => {
                mc1_log!(Level::WARN, "unexpected output during message poll");
                return self.fail_message_polling(cx);
            }
            Err(err) => {
                mc1_log!(Level::WARN, "message polling failed", pub error = %err);
                return self.fail_message_polling(cx);
            }
        }
        if self.is_active_erase_in_progress() {
            return self.finish_message_polling(false, cx);
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::SyncPollNextMessage,
            Command::GetMessage,
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue next message poll", pub error = %err);
            return self.fail_message_polling(cx);
        }
        Ok(())
    }

    fn fail_message_polling(&mut self, cx: &mut Cx) -> AppRes {
        if let Some(s) = self.session_mut()
            && let Some(run) = s.sync.active_run_mut()
        {
            run.messages_status = SyncPhaseStatus::Failed;
        }
        self.finish_message_polling(true, cx)
    }

    fn finish_message_polling(&mut self, enable_auto_fetch: bool, cx: &mut Cx) -> AppRes {
        if let Some(s) = self.session_mut() {
            s.sync.suppress_notifications = false;
            if enable_auto_fetch {
                let eff = s.link.set_auto_fetch(true, cx.clock.monotonic);
                cx.sq.extend(eff);
            }
        }
        self.complete_active_sync(cx)
    }

    fn message_delivery_context(&self) -> DeliveryContext {
        self.session()
            .and_then(|s| match s.sync.active_run()?.stage {
                SyncRunStage::PollingMessages { anchor } => {
                    Some(DeliveryContext::InitialSync { anchor })
                }
                _ => None,
            })
            .unwrap_or(DeliveryContext::Live)
    }

    pub(crate) fn handle_session_inbound_packet(
        &mut self,
        packet: &InboundPacket,
        cx: &mut Cx,
    ) -> AppRes {
        let retiring = self.session().is_some_and(|s| s.is_retiring());
        let flushing_pre_import = self
            .session()
            .is_some_and(|s| s.is_flushing_pre_import_queue());
        if retiring && !flushing_pre_import {
            return Ok(());
        }
        if retiring {
            if self.is_active_erase_in_progress() {
                return Ok(());
            }
            match packet {
                InboundPacket::ContactMessageReceived(msg) => {
                    self.handle_inbound_contact_message(msg.clone(), DeliveryContext::Live, cx)?;
                }
                InboundPacket::ChannelMessageReceived(msg) => {
                    self.handle_inbound_channel_message(
                        msg.clone(),
                        DeliveryContext::Live,
                        cx.clock,
                        cx.fx,
                    )?;
                }
                InboundPacket::ChannelDataReceived(d) => {
                    self.handle_inbound_channel_datagram(
                        d.clone(),
                        DeliveryContext::Live,
                        cx.clock,
                        cx.fx,
                    )?;
                }
                _ => {}
            }
            return Ok(());
        }
        match packet {
            InboundPacket::Advertisement(pk) => {
                self.handle_inbound_advertisement(*pk, cx.clock, cx.fx)?
            }
            InboundPacket::NewContact(c) => {
                self.handle_inbound_new_contact(c.clone(), cx.clock, cx.fx)?
            }
            InboundPacket::PathUpdate(pk) => self.handle_inbound_path_update(*pk, cx)?,
            InboundPacket::ContactDeleted(pk) => self.handle_inbound_contact_deleted(*pk, cx)?,
            InboundPacket::ContactsFull => self.handle_inbound_contacts_full(cx.fx)?,
            InboundPacket::ContactMessageReceived(msg) if !self.is_active_erase_in_progress() => {
                let ctx = self.message_delivery_context();
                self.handle_inbound_contact_message(msg.clone(), ctx, cx)?;
            }
            InboundPacket::ChannelMessageReceived(msg) if !self.is_active_erase_in_progress() => {
                let ctx = self.message_delivery_context();
                self.handle_inbound_channel_message(msg.clone(), ctx, cx.clock, cx.fx)?;
            }
            InboundPacket::ChannelDataReceived(d) if !self.is_active_erase_in_progress() => {
                let ctx = self.message_delivery_context();
                self.handle_inbound_channel_datagram(d.clone(), ctx, cx.clock, cx.fx)?;
            }
            InboundPacket::RxLogData(parsed) => {
                self.handle_inbound_rx_log_data(parsed, cx.clock, cx.fx)?;
                if let Some((tag, local_snr, remote_snr)) = extract_trace_snr(parsed)
                    && let Some(radio_id) = self
                        .session()
                        .and_then(|s| s.active_trace_tags.contains(&tag).then_some(s.radio_id))
                {
                    cx.fx.push(EngineEffect::Push(
                        crate::types::PushEvent::TraceSnrObserved {
                            tag,
                            local_snr,
                            remote_snr,
                            radio_id,
                        },
                    ));
                    self.complete_pending_trace_snr(
                        radio_id, tag, local_snr, remote_snr, cx.clock, cx.fx,
                    );
                }
            }
            InboundPacket::TraceData(t) => {
                self.complete_pending_trace_data(t, cx.clock, cx.fx);
                if let Some(s) = self.session_mut() {
                    s.active_trace_tags.retain(|&tag| tag != t.tag);
                }
            }
            InboundPacket::DiscoverResponse(r) => self.on_discover_response_for_region_discovery(r),
            InboundPacket::Acknowledgement { code, trip_time_ms } => {
                self.handle_inbound_acknowledgement(*code, *trip_time_ms, cx)?;
            }
            _ => {}
        }
        Ok(())
    }

    fn is_active_erase_in_progress(&self) -> bool {
        self.session().is_some_and(|s| s.erase_in_progress)
    }
}
