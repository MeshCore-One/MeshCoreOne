use alloc::{string::String, vec::Vec};

use crate::{
    cli::cli_wire_prefix,
    crypto::Secret,
    frame::MAX_FRAME_PAYLOAD_LEN,
    types::*,
    wire::{encode_update_contact, pad_array, pad32_name, pkt, utf8_prefix},
};

wire_enum! {
    pub enum Command {
        Start { client_id: Option<String> }, QueryDevice, GetBattery, GetTime,
        SetTime { timestamp_secs: u32 }, SetName { name: String },
        SetCoordinates { latitude_e6: i32, longitude_e6: i32 }, SetTxPower { power: i8 },
        SetRadio {
            frequency_khz: u32, bandwidth_hz: u32, spreading_factor: u8, coding_rate: u8,
            client_repeat: Option<bool>,
        },
        SetDevicePin { pin: Secret<u32> },
        SetOtherParams { config: OtherParamsConfig },
        GetAutoAddConfig, SetAutoAddConfig(AutoAddConfig), GetAllowedRepeatFreq,
        GetTuningParams, SetTuningParams(TuningParams),
        GetSelfTelemetry, GetCustomVars, SetCustomVar { key: String, value: Secret<String> },
        ExportPrivateKey, ImportPrivateKey(Secret<[u8; 64]>), GetStats(StatsType),
        SendAdvertisement { flood: bool }, Reboot, FactoryReset,
        SendNodeDiscoverRequest {
            filter: u8, prefix_only: bool, tag: u32, since_secs: Option<u32>,
        },
        GetContacts { since_secs: Option<u32> }, GetContactByKey { public_key: [u8; 32] },
        UpdateContact(MeshContact), ResetPath { public_key: [u8; 32] },
        RemoveContact { public_key: [u8; 32] }, ShareContact { public_key: [u8; 32] },
        GetMessage,
        SendText {
            destination_prefix: [u8; 6], text: Secret<String>, timestamp_secs: u32,
            text_type: TextType, attempt: u8,
        },
        SendChannelMessage { channel: u8, text: Secret<String>, timestamp_secs: u32 },
        SendChannelData {
            channel_index: u8, data_type: u16, payload: Secret<Vec<u8>>, path: MeshPath,
        },
        SetFloodScope { scope: Option<Secret<FloodScopeKey>> },
        SetDefaultFloodScope { name: String, scope_key: Option<Secret<[u8; 16]>> },
        GetDefaultFloodScope, SetPathHashMode { width: RoutingHashWidth },
        SendTrace { tag: u32, auth_code: u32, hash_width: TraceHashWidth, path: Vec<u8> },
        GetChannel { index: u8 }, SetChannel { index: u8, name: String, secret: Secret<[u8; 16]> },
        SendLogout { destination: [u8; 32] },
        RunCli { command: Secret<String> }, RequestStatus { public_key: [u8; 32] },
        RequestTelemetry { public_key: [u8; 32] }, RequestOwnerInfo { public_key: [u8; 32] },
        RequestAvgMinMax { public_key: [u8; 32], start_secs_ago: u32, end_secs_ago: u32 },
        RequestAccessList { public_key: [u8; 32] },
        RequestNeighbours {
            public_key: [u8; 32], count: u8, offset: u16, order_by: u8, pubkey_prefix_length: u8,
            tag: u32,
        },
        SendLogin { destination: [u8; 32], password: Secret<String> },
        DiscoverPath { destination: [u8; 32] },
        RequestRegions { public_key: [u8; 32], path: MeshPath },
    }
}

fn encode_anon_regions(public_key: &[u8; 32], path: &MeshPath) -> Result<Vec<u8>, WireError> {
    path.validate()?;
    if path.is_flood() {
        return Err(WireError::InvalidArgument(
            "request_regions requires a direct path",
        ));
    }
    let mut b =
        pkt!(SendAnonReq: public_key, AnonRequestType::Regions.as_byte(), path.encoded_len());
    path.hops().rev().for_each(|h| b.extend_from_slice(h));
    Ok(b)
}

wire_enum! {
    #[derive(Copy)]
    pub enum ExpectedReply {
        Ok, Response(ResponseCode), Stats(StatsType), Reboot, SelfTelemetry,
        ContactByKey([u8; 32]), Contacts, GetMessage, Channel(u8), Cli { prefix: Option<[u8; 3]> },
    }
}

wire_enum! {
    pub enum LocalReplyMatch {
        Unit, Packet(InboundPacket), Contact(Option<MeshContact>), CliReply(String),
        DeviceError { code: Option<ErrorCode> }, FeatureDisabled,
    }
}

pub fn match_local_reply(
    expect: &ExpectedReply,
    self_p6: Option<[u8; 6]>,
    pkt: &InboundPacket,
) -> Option<LocalReplyMatch> {
    use {ExpectedReply as E, InboundPacket as P, LocalReplyMatch as M};
    Some(match (expect, pkt) {
        (E::Reboot | E::Contacts, _) => return None,
        (E::ContactByKey(_), P::Error(Some(ErrorCode::NotFound))) => M::Contact(None),
        (_, P::Error(code)) => M::DeviceError { code: *code },
        (E::Ok, P::Ok) => M::Unit,
        (E::Ok | E::Response(ResponseCode::PrivateKey), P::Disabled) => M::FeatureDisabled,
        (E::Response(code), _) if crate::wire::response_code(pkt) == Some(*code) => {
            M::Packet(pkt.clone())
        }
        (E::Stats(StatsType::Core), P::StatsCore(_))
        | (E::Stats(StatsType::Radio), P::StatsRadio(_))
        | (E::Stats(StatsType::Packets), P::StatsPackets(_))
        | (
            E::GetMessage,
            P::ContactMessageReceived(_)
            | P::ChannelMessageReceived(_)
            | P::ChannelDataReceived(_)
            | P::NoMoreMessages,
        ) => M::Packet(pkt.clone()),
        (E::SelfTelemetry, P::TelemetryResponse(r))
            if self_p6.is_some_and(|p| p == r.public_key_prefix) =>
        {
            M::Packet(pkt.clone())
        }
        (E::ContactByKey(pk), P::Contact(c)) if &c.public_key == pk => M::Contact(Some(c.clone())),
        (E::Channel(idx), P::ChannelInfo(info)) if info.index == *idx => M::Packet(pkt.clone()),
        (E::Cli { prefix }, P::CliReply(text)) => {
            let rest = prefix.as_ref().map_or(Some(text.as_bytes()), |p| {
                text.as_bytes().strip_prefix(p.as_slice())
            })?;
            M::CliReply(String::from_utf8_lossy(rest).into_owned())
        }
        _ => return None,
    })
}

pub fn encode_command(cmd: &Command) -> Result<(Vec<u8>, ExpectedReply), WireError> {
    use {Command as C, ExpectedReply as E, ResponseCode as R};
    let ok = |b| (b, E::Ok);
    let sent = |b| (b, E::Response(R::MessageSent));
    let max_len = |len, max| {
        (len <= max)
            .then_some(())
            .ok_or(WireError::PayloadTooLarge { len, max })
    };
    let no_nul = |b: &[u8], msg| {
        (!b.contains(&0))
            .then_some(())
            .ok_or(WireError::InvalidArgument(msg))
    };
    macro_rules! enc {
        ($cmd:expr;
            $( $pat:pat => $kind:ident ( $code:ident $( : $($arg:expr),+ )? $( => $r:expr )? ) ),+ $(,)?
            ; $( $extra:pat => $body:expr ),+ $(,)?
        ) => {
            match $cmd {
                $( $pat => enc!(@reply $kind, pkt!($code $( : $($arg),+ )?) $(, $r)?), )+
                $( $extra => $body, )+
            }
        };
        (@reply ok, $b:expr) => { ok($b) };
        (@reply sent, $b:expr) => { sent($b) };
        (@reply resp, $b:expr, $r:expr) => { ($b, E::Response($r)) };
        (@reply raw, $b:expr, $e:expr) => { ($b, $e) };
    }
    Ok(enc!(cmd;
        C::QueryDevice => resp(DeviceQuery: 0x03u8 => R::DeviceInfo),
        C::GetBattery => resp(GetBattery => R::Battery),
        C::GetTime => resp(GetTime => R::CurrentTime),
        C::SetTime { timestamp_secs: ts } => ok(SetTime: *ts),
        C::SetCoordinates { latitude_e6: lat, longitude_e6: lon } => ok(SetCoordinates: *lat, *lon, &[0u8; 4]),
        C::SetTxPower { power } => ok(SetTxPower: *power as u8),
        C::SetRadio { frequency_khz: f, bandwidth_hz: bw, spreading_factor: sf, coding_rate: cr, client_repeat: rp } =>
            ok(SetRadio: *f, *bw, *sf, *cr, rp.map(u8::from)),
        C::SetDevicePin { pin } => ok(SetDevicePin: **pin),
        C::GetAutoAddConfig => resp(GetAutoAddConfig => R::AutoAddConfig),
        C::SetAutoAddConfig(v) => ok(SetAutoAddConfig: v.bitmask, v.max_hops),
        C::GetAllowedRepeatFreq => resp(GetAllowedRepeatFreq => R::AllowedRepeatFreq),
        C::GetTuningParams => resp(GetTuningParams => R::TuningParams),
        C::SetTuningParams(v) => ok(SetTuningParams: v.rx_delay_base_milli, v.airtime_factor_milli),
        C::GetSelfTelemetry => raw(SendTelemetryReq: &[0u8; 3] => E::SelfTelemetry),
        C::GetCustomVars => resp(GetCustomVars => R::CustomVars),
        C::ExportPrivateKey => resp(ExportPrivateKey => R::PrivateKey),
        C::ImportPrivateKey(k) => ok(ImportPrivateKey: &**k),
        C::GetStats(kind) => raw(GetStats: kind.as_byte() => E::Stats(*kind)),
        C::SendAdvertisement { flood } => ok(SendAdvertisement: flood.then_some(1u8)),
        C::Reboot => raw(Reboot: b"reboot".as_slice() => E::Reboot),
        C::FactoryReset => raw(FactoryReset: b"reset".as_slice() => E::Reboot),
        C::SendNodeDiscoverRequest { filter, prefix_only, tag, since_secs } =>
            ok(SendControlData: 0x80u8 | u8::from(*prefix_only), *filter, *tag, *since_secs),
        C::GetContacts { since_secs: s } => raw(GetContacts: *s => E::Contacts),
        C::GetContactByKey { public_key: k } => raw(GetContactByKey: k => E::ContactByKey(*k)),
        C::ResetPath { public_key: k } => ok(ResetPath: k),
        C::RemoveContact { public_key: k } => ok(RemoveContact: k),
        C::ShareContact { public_key: k } => ok(ShareContact: k),
        C::GetMessage => raw(GetMessage => E::GetMessage),
        C::GetDefaultFloodScope => resp(GetDefaultFloodScope => R::DefaultFloodScope),
        C::GetChannel { index } => raw(GetChannel: *index => E::Channel(*index)),
        C::SetChannel { index, name, secret } => ok(SetChannel: *index, &pad32_name(name), &**secret),
        C::SendLogout { destination: d } => ok(SendLogout: d),
        C::RequestStatus { public_key: k } => sent(SendStatusRequest: k),
        C::RequestTelemetry { public_key: k } => sent(SendTelemetryReq: &[0u8; 3], k),
        C::RequestOwnerInfo { public_key: k } => sent(BinaryRequest: k, BinaryRequestType::OwnerInfo.as_byte()),
        C::RequestAvgMinMax { public_key: k, start_secs_ago: s, end_secs_ago: e } =>
            sent(BinaryRequest: k, BinaryRequestType::GetAvgMinMax.as_byte(), *s, *e, &[0u8; 2]),
        C::RequestAccessList { public_key: k } =>
            sent(BinaryRequest: k, BinaryRequestType::GetAccessList.as_byte(), &[0u8; 2]),
        C::DiscoverPath { destination: d } => sent(PathDiscovery: 0u8, d),
        ;
        C::Start { client_id: id } => {
            let cid = id.as_deref().unwrap_or("mc1");
            max_len(cid.len(), MAX_FRAME_PAYLOAD_LEN - 8)?;
            (pkt!(AppStart: 0x03u8, &[0x20u8; 6], cid), E::Response(R::SelfInfo))
        },
        C::SetName { name } => {
            let trimmed = utf8_prefix(name, protocol_limits::MAX_USABLE_NAME_BYTES);
            if trimmed.is_empty() { return Err(WireError::InvalidArgument("node name must not be empty")); }
            no_nul(trimmed.as_bytes(), "node name contains NUL")?;
            ok(pkt!(SetName: trimmed))
        },
        C::SetCustomVar { key, value } => {
            if key.is_empty() || key.contains(':') { return Err(WireError::InvalidArgument("invalid custom var key")); }
            no_nul(key.as_bytes(), "custom var key contains NUL")?;
            no_nul(value.as_bytes(), "custom var value contains NUL")?;
            let total = 2 + key.len() + value.len();
            if total < 4 { return Err(bad_len("set_custom_var", 4, total)); }
            max_len(total, MAX_FRAME_PAYLOAD_LEN)?;
            ok(pkt!(SetCustomVar: key.as_str(), b':', value.as_str()))
        },
        C::SendText { destination_prefix: p, text, timestamp_secs: ts, text_type: tt, attempt: a } => {
            if *tt == TextType::Signed { return Err(WireError::InvalidArgument("signed text_type unsupported")); }
            if text.is_empty() { return Err(WireError::InvalidArgument("send_text must not be empty")); }
            no_nul(text.as_bytes(), "send_text contains NUL")?;
            let limit = if *tt == TextType::PlainText && *a > 3 {
                protocol_limits::MAX_DM_TEXT_BYTES
            } else {
                protocol_limits::MAX_DIRECT_MESSAGE_LENGTH
            };
            max_len(text.len(), limit)?;
            sent(pkt!(SendMessage: tt.as_byte(), *a, *ts, p, text.as_str()))
        },
        C::SendChannelMessage { channel: ch, text, timestamp_secs: ts } => {
            no_nul(text.as_bytes(), "send_channel_message contains NUL")?;
            max_len(text.len(), protocol_limits::MAX_CHANNEL_MESSAGE_TEXT_BYTES)?;
            ok(pkt!(SendChannelMessage: TextType::PlainText.as_byte(), *ch, *ts, text.as_str()))
        },
        C::RequestNeighbours { public_key: k, count, offset, order_by, pubkey_prefix_length: pl, tag } => {
            if !(1..=32).contains(pl) { return Err(WireError::InvalidArgument("pubkey_prefix_length must be 1..=32")); }
            sent(pkt!(BinaryRequest: k, BinaryRequestType::Neighbours.as_byte(), 0u8, *count, *offset, *order_by, *pl, *tag))
        },
        C::SendLogin { destination: d, password: pw } => {
            no_nul(pw.as_bytes(), "login password contains NUL")?;
            max_len(pw.len(), protocol_limits::MAX_REMOTE_PASSWORD_BYTES)?;
            sent(pkt!(SendLogin: d, pw.as_str()))
        },
        C::UpdateContact(c) => {
            c.out_path.validate()?;
            ok(encode_update_contact(c))
        },
        C::SetFloodScope { scope } => ok(match scope.as_deref() {
            None => pkt!(SetFloodScope: 0u8),
            Some(FloodScopeKey::Unscoped) => pkt!(SetFloodScope: 1u8),
            Some(FloodScopeKey::Key(k)) => pkt!(SetFloodScope: 0u8, k),
        }),
        C::RequestRegions { public_key, path } => sent(encode_anon_regions(public_key, path)?),
        C::SetOtherParams { config: c } => {
            let tm = ((c.telemetry_mode_environment & 3) << 4) | ((c.telemetry_mode_location & 3) << 2) | (c.telemetry_mode_base & 3);
            ok(pkt!(SetOtherParams: u8::from(c.manual_add_contacts), tm, c.advertisement_location_policy, c.multi_acks))
        },
        C::SetDefaultFloodScope { name, scope_key } => ok(match scope_key {
            Some(k) => {
                if name.is_empty() {
                    return Err(WireError::InvalidArgument("default flood scope name must not be empty when key is set"));
                }
                no_nul(name.as_bytes(), "default flood scope name contains NUL")?;
                let p = pad_array::<31>(utf8_prefix(name, protocol_limits::MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES).as_bytes());
                pkt!(SetDefaultFloodScope: &p, &**k)
            }
            None => pkt!(SetDefaultFloodScope),
        }),
        C::SetPathHashMode { width } => ok(pkt!(SetPathHashMode: 0u8, width.wire_mode())),
        C::SendTrace { tag, auth_code, hash_width, path } => {
            if path.is_empty() { return Err(bad_len("send_trace path", 1, 0)); }
            max_len(path.len(), MAX_FRAME_PAYLOAD_LEN - 10)?;
            let step = usize::from(hash_width.byte_len());
            if !path.len().is_multiple_of(step) {
                return Err(WireError::InvalidArgument("send_trace path length must be a multiple of trace hash width"));
            }
            if (path.len() / step) > usize::from(MAX_HOP_COUNT) {
                return Err(bad_len("send_trace hops", usize::from(MAX_HOP_COUNT), path.len() / step));
            }
            sent(pkt!(SendTrace: *tag, *auth_code, hash_width.wire_flags(), path.as_slice()))
        },
        C::SendChannelData { channel_index: ch, data_type: dt, payload, path } => {
            if *dt == 0 { return Err(WireError::InvalidDataType(0)); }
            path.validate()?;
            let mut b = pkt!(SendChannelData: *ch, path.encoded_len(), path.bytes(), *dt);
            max_len(
                payload.len(),
                MAX_FRAME_PAYLOAD_LEN
                    .saturating_sub(b.len())
                    .min(protocol_limits::MAXIMUM_CHANNEL_DATA_BYTES),
            )?;
            b.extend_from_slice(payload);
            ok(b)
        },
        C::RunCli { command } => {
            let b = command.as_bytes();
            let max_cli_len = MAX_FRAME_PAYLOAD_LEN - 1;
            if !(2..=max_cli_len).contains(&b.len()) {
                return Err(bad_len("cli command", max_cli_len, b.len()));
            }
            no_nul(b, "cli command contains NUL")?;
            (pkt!(RunCliCommand: command.as_str()), E::Cli { prefix: cli_wire_prefix(command) })
        }
    ))
}
