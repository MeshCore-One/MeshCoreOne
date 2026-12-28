use crate::engine::{ActiveConnection, AppEngine};
use crate::error::{AppRes, CmdOut, Cx};
use crate::link_dispatch::CommandTag;
use crate::radio_link::CommandOutput;
use crate::sync::SyncRunStage;
use crate::sync_inbound::DeliveryContext;
use crate::types::{
    EngineEffect, MESSAGE_DRAIN_MAX_RETRIES, RESYNC_RETRY_INTERVAL_MS, SyncPhaseStatus,
};
use mc1_codecs::MonotonicMillis;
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
        let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) else {
            return Ok(());
        };
        run.stage = SyncRunStage::PollingMessages {
            anchor: cx.clock.unix,
        };
        if self.is_active_erase_in_progress() {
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
        if !self
            .active
            .as_ref()
            .is_some_and(|a| a.sync.is_polling_messages())
        {
            return Ok(());
        }
        match out {
            Ok(CommandOutput::Packet(InboundPacket::NoMoreMessages)) => {
                if let Some(a) = self.active.as_mut() {
                    a.sync.message_drain_retry = None;
                    if let Some(run) = a.sync.active_run_mut() {
                        run.messages_status = SyncPhaseStatus::Clean;
                    }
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
        if let Some(a) = self.active.as_mut() {
            if let Some(run) = a.sync.active_run_mut() {
                run.messages_status = SyncPhaseStatus::Failed;
            }
            a.sync.message_drain_retry = Some((
                MonotonicMillis(
                    cx.clock
                        .monotonic
                        .0
                        .saturating_add(RESYNC_RETRY_INTERVAL_MS),
                ),
                0,
            ));
        }
        self.finish_message_polling(true, cx)
    }

    pub(crate) fn fire_message_drain_retry(&mut self, cx: &mut Cx) -> AppRes {
        let Some(attempt) = self.active.as_mut().and_then(|a| {
            let (dl, attempt) = a.sync.message_drain_retry?;
            (cx.clock.monotonic >= dl).then(|| {
                a.sync.message_drain_retry = None;
                attempt
            })
        }) else {
            return Ok(());
        };
        if self.is_active_erase_in_progress() {
            return Ok(());
        }
        let next_attempt = attempt.saturating_add(1);
        if let Err(err) = self.enqueue_command_into(
            CommandTag::SyncRetryDrainMessage {
                attempt: next_attempt,
            },
            Command::GetMessage,
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue offline drain retry", pub error = %err);
            self.schedule_next_message_drain_retry(next_attempt, cx.clock.monotonic);
        }
        Ok(())
    }

    pub(crate) fn on_sync_retry_drain_message_finished(
        &mut self,
        attempt: u8,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        if self.is_active_erase_in_progress() {
            return Ok(());
        }
        match out {
            Ok(CommandOutput::Packet(InboundPacket::NoMoreMessages)) => {}
            Ok(CommandOutput::Packet(
                InboundPacket::ContactMessageReceived(_)
                | InboundPacket::ChannelMessageReceived(_)
                | InboundPacket::ChannelDataReceived(_),
            )) => {
                if let Err(err) = self.enqueue_command_into(
                    CommandTag::SyncRetryDrainMessage { attempt: 0 },
                    Command::GetMessage,
                    cx.clock,
                    cx.sq,
                ) {
                    mc1_log!(Level::WARN, "failed to enqueue next offline drain retry", pub error = %err);
                    self.schedule_next_message_drain_retry(0, cx.clock.monotonic);
                }
            }
            Ok(_) | Err(_) => self.schedule_next_message_drain_retry(attempt, cx.clock.monotonic),
        }
        Ok(())
    }

    fn schedule_next_message_drain_retry(&mut self, attempts_used: u8, now: MonotonicMillis) {
        if attempts_used < MESSAGE_DRAIN_MAX_RETRIES
            && let Some(a) = self.active.as_mut()
        {
            a.sync.message_drain_retry = Some((
                MonotonicMillis(now.0.saturating_add(RESYNC_RETRY_INTERVAL_MS)),
                attempts_used,
            ));
        }
    }

    fn finish_message_polling(&mut self, enable_auto_fetch: bool, cx: &mut Cx) -> AppRes {
        if let Some(a) = self.active.as_mut() {
            a.sync.suppress_notifications = false;
            if enable_auto_fetch {
                let eff = a.link.set_auto_fetch(true, cx.clock.monotonic);
                cx.sq.extend(eff);
            }
            if let Some(run) = a.sync.active_run_mut() {
                run.stage = SyncRunStage::StartingAutoFetch;
            }
        }
        self.complete_active_sync(cx)
    }

    fn message_delivery_context(&self) -> DeliveryContext {
        self.active
            .as_ref()
            .and_then(|a| a.sync.active_run())
            .and_then(|r| match r.stage {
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
        if self
            .active
            .as_ref()
            .is_some_and(ActiveConnection::is_retiring)
        {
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
                        .active
                        .as_ref()
                        .and_then(|a| a.active_trace_tags.contains(&tag).then_some(a.radio_id)?)
                {
                    cx.fx.push(EngineEffect::Push(
                        crate::types::PushEvent::TraceSnrObserved {
                            tag,
                            local_snr,
                            remote_snr,
                            radio_id,
                        },
                    ));
                }
            }
            InboundPacket::TraceData(t) => {
                if let Some(a) = self.active.as_mut() {
                    a.active_trace_tags.retain(|&tag| tag != t.tag);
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
        self.active.as_ref().is_some_and(|a| a.erase_in_progress)
    }
}
