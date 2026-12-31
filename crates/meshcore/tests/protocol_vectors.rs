use std::collections::BTreeMap;

use meshcore::lpp::{LppDataPoint, LppSensorType, LppValue, decode_lpp, encode_lpp_data_float};
use meshcore::{
    AllowedRepeatFreqRange, AutoAddConfig, BatteryInfo, BatteryStorage, ChannelDatagram,
    ChannelInfo, ChannelMessage, Command, CommandCode, ContactFlags, ContactMessage, ContactType,
    ControlDataPacket, CoreStats, DefaultFloodScope, DeviceCapabilities, DiscoverResponse,
    ErrorCode, ExpectedReply, FLOOD_PATH_LEN_SENTINEL, FloodScopeKey,
    INBOUND_DIRECT_PATH_LEN_SENTINEL, InboundPacket, LocalReplyMatch, LoginInfo,
    MAX_CHANNEL_MESSAGE_TEXT_BYTES, MAX_DM_TEXT_BYTES, MAX_FRAME_PAYLOAD_LEN, MAX_HOP_COUNT,
    MeshContact, MeshPath, MessageSentInfo, Neighbour, NeighboursResponse, OtherParamsConfig,
    OutboundRoute, PERM_ACL_ADMIN, PacketPath, PacketStats, ParsedRxLogData, PathInfo, PayloadType,
    RadioStats, RawDataPacket, ResponseCode, RouteType, RoutingHashWidth, RxLogPacketSummary,
    RxLogPath, Secret, SelfInfo, StatsType, StatusTail, StreamFramer, TelemetryResponse, TextType,
    TraceHashWidth, TraceHopEntry, TraceInfo, TuningParams, WireError, decode_hex, decode_path_len,
    encode_command, encode_hex_lower, encode_outbound_frame, match_local_reply, parse_avg_min_max,
    parse_neighbours, parse_owner_info, parse_packet, parse_regions, parse_rx_log,
    parse_rx_log_packet_summary, parse_rx_log_packet_summary_for_entry, parse_status_body,
    response_code,
};
use proptest::prelude::*;
use serde_json::Value;

fn test_pk() -> [u8; 32] {
    std::array::from_fn(|i| ((i * 7 + 3) & 0xFF) as u8)
}
fn close(a: f64, b: f64) -> bool {
    (a - b).abs() < 1e-6
}
fn frame_in(p: &[u8]) -> Vec<u8> {
    [b">".as_slice(), &(p.len() as u16).to_le_bytes(), p].concat()
}
fn hb(v: &Value, k: &str) -> Vec<u8> {
    decode_hex(v[k].as_str().unwrap()).unwrap()
}
fn ha<const N: usize>(v: &Value, k: &str) -> [u8; N] {
    hb(v, k).try_into().unwrap()
}
fn u8f(v: &Value, k: &str) -> u8 {
    v[k].as_u64().unwrap() as u8
}
fn u16f(v: &Value, k: &str) -> u16 {
    v[k].as_u64().unwrap() as u16
}
fn u32f(v: &Value, k: &str) -> u32 {
    v[k].as_u64().unwrap() as u32
}
fn i8f(v: &Value, k: &str) -> i8 {
    v[k].as_i64().unwrap() as i8
}
fn i16f(v: &Value, k: &str) -> i16 {
    v[k].as_i64().unwrap() as i16
}
fn snrq(v: &Value, k: &str) -> i8 {
    (v[k].as_f64().unwrap() * 4.0).round() as i8
}
fn e6(v: &Value, k: &str) -> i32 {
    (v[k].as_f64().unwrap() * 1_000_000.0).round() as i32
}
fn mk_contact(
    pk: [u8; 32],
    ty: ContactType,
    flags: ContactFlags,
    out_path: MeshPath,
    name: &str,
    times: (u32, u32),
    coords: (i32, i32),
) -> MeshContact {
    MeshContact {
        public_key: pk,
        contact_type: ty,
        flags,
        out_path,
        advertised_name: name.into(),
        last_advertisement_secs: times.0,
        latitude_e6: coords.0,
        longitude_e6: coords.1,
        last_modified_secs: times.1,
    }
}

#[test]
fn command_builder_vectors_and_reply_expectations() {
    let root: Value = serde_json::from_str(include_str!(
        "../../../fixtures/protocol/protocol_vectors.json"
    ))
    .unwrap();
    let builders = root["builders"].as_object().unwrap();
    let (key, ts) = (test_pk(), 1_700_000_000_u32);
    let pfx: [u8; 6] = key[..6].try_into().unwrap();
    let ch_sec: [u8; 16] = decode_hex("8b3387e9c5cdea6ac9e5edbaa115cd72")
        .unwrap()
        .try_into()
        .unwrap();
    let sc_key: [u8; 16] = decode_hex("a0a1a2a3a4a5a6a7a8a9aaabacadaeaf")
        .unwrap()
        .try_into()
        .unwrap();
    let priv_key: [u8; 64] = std::array::from_fn(|i| ((i * 5 + 1) & 0xFF) as u8);
    let contact = mk_contact(
        key,
        ContactType::Chat,
        ContactFlags::FAVORITE,
        MeshPath::direct(1, vec![0x11, 0x22]).unwrap(),
        "Relay-1",
        (ts, 0),
        (37_774_900, -122_419_400),
    );
    macro_rules! cmds {
        ($($name:literal => $cmd:expr => $reply:expr),+ $(,)?) => {{
            use {Command::*, ExpectedReply as E, ResponseCode as R};
            $(
                let (bytes, got) = encode_command(&$cmd).unwrap();
                assert_eq!(got, $reply, "{} reply", $name);
                assert_eq!(encode_hex_lower(&bytes), builders[$name].as_str().unwrap(), $name);
            )+
        }};
    }
    cmds! {
        "appStart" => Start { client_id: Some("MC1".into()) } => E::Response(R::SelfInfo),
        "deviceQuery" => QueryDevice => E::Response(R::DeviceInfo),
        "exportPrivateKey" => ExportPrivateKey => E::Response(R::PrivateKey),
        "factoryReset" => FactoryReset => E::Reboot,
        "getAutoAddConfig" => GetAutoAddConfig => E::Response(R::AutoAddConfig),
        "getBattery" => GetBattery => E::Response(R::Battery),
        "getChannel" => GetChannel { index: 2 } => E::Channel(2),
        "getContactByKey" => GetContactByKey { public_key: key } => E::ContactByKey(key),
        "getContactsAll" => GetContacts { since_secs: None } => E::Contacts,
        "getContactsSince" => GetContacts { since_secs: Some(ts) } => E::Contacts,
        "getCustomVars" => GetCustomVars => E::Response(R::CustomVars),
        "getDefaultFloodScope" => GetDefaultFloodScope => E::Response(R::DefaultFloodScope),
        "getMessage" => GetMessage => E::GetMessage,
        "getSelfTelemetry" => GetSelfTelemetry => E::SelfTelemetry,
        "getStatsCore" => GetStats(StatsType::Core) => E::Stats(StatsType::Core),
        "getStatsPackets" => GetStats(StatsType::Packets) => E::Stats(StatsType::Packets),
        "getStatsRadio" => GetStats(StatsType::Radio) => E::Stats(StatsType::Radio),
        "getTime" => GetTime => E::Response(R::CurrentTime),
        "importPrivateKey" => ImportPrivateKey(Secret::new(priv_key)) => E::Ok,
        "reboot" => Reboot => E::Reboot,
        "removeContact" => RemoveContact { public_key: key } => E::Ok,
        "resetPath" => ResetPath { public_key: key } => E::Ok,
        "runCliCommand" => RunCli { command: "ver".into() } => E::Cli { prefix: None },
        "sendAdvertisementFlood" => SendAdvertisement { flood: true } => E::Ok,
        "sendAdvertisementLocal" => SendAdvertisement { flood: false } => E::Ok,
        "sendAnonReq" => RequestRegions { public_key: key, path: MeshPath::direct(1, vec![0x11]).unwrap() } => E::Response(R::MessageSent),
        "sendChannelData" => SendChannelData { channel_index: 1, data_type: 0x0102, payload: Secret::new(vec![0xAA, 0xBB, 0xCC]), path: MeshPath::direct(1, vec![0x11]).unwrap() } => E::Ok,
        "sendChannelMessage" => SendChannelMessage { channel: 0, text: "Ping".into(), timestamp_secs: ts } => E::Ok,
        "sendCommand" => SendText { destination_prefix: pfx, text: "status".into(), text_type: TextType::CliData, timestamp_secs: ts, attempt: 0 } => E::Response(R::MessageSent),
        "sendLogin" => SendLogin { destination: key, password: "secret".into() } => E::Response(R::MessageSent),
        "sendLogout" => SendLogout { destination: key } => E::Ok,
        "sendMessage" => SendText { destination_prefix: pfx, text: "Hello mesh".into(), text_type: TextType::PlainText, timestamp_secs: ts, attempt: 1 } => E::Response(R::MessageSent),
        "sendNodeDiscoverRequest" => SendNodeDiscoverRequest { filter: 0x0F, prefix_only: true, tag: 0x0102_0304, since_secs: Some(ts) } => E::Ok,
        "sendPathDiscovery" => DiscoverPath { destination: key } => E::Response(R::MessageSent),
        "sendStatusRequest" => RequestStatus { public_key: key } => E::Response(R::MessageSent),
        "sendTrace" => SendTrace { tag: 0x1122_3344, auth_code: 0x5566_7788, hash_width: TraceHashWidth::TwoByte, path: vec![0xAA, 0xBB] } => E::Response(R::MessageSent),
        "setAutoAddConfig" => SetAutoAddConfig(AutoAddConfig { bitmask: 5, max_hops: 3 }) => E::Ok,
        "setChannel" => SetChannel { index: 2, name: "#ops".into(), secret: Secret::new(ch_sec) } => E::Ok,
        "setCoordinates" => SetCoordinates { latitude_e6: 37_774_900, longitude_e6: -122_419_400 } => E::Ok,
        "setCustomVar" => SetCustomVar { key: "k".into(), value: "v".into() } => E::Ok,
        "setDefaultFloodScope" => SetDefaultFloodScope { name: "#north".into(), scope_key: Some(Secret::new(sc_key)) } => E::Ok,
        "setDevicePin" => SetDevicePin { pin: Secret::new(123_456) } => E::Ok,
        "setFloodScope" => SetFloodScope { scope: Some(Secret::new(FloodScopeKey::Key(sc_key))) } => E::Ok,
        "setFloodScopeUnscoped" => SetFloodScope { scope: Some(Secret::new(FloodScopeKey::Unscoped)) } => E::Ok,
        "setName" => SetName { name: "Alpha-1".into() } => E::Ok,
        "setOtherParams" => SetOtherParams { config: OtherParamsConfig { manual_add_contacts: true, telemetry_mode_environment: 0, telemetry_mode_location: 1, telemetry_mode_base: 2, advertisement_location_policy: 1, multi_acks: 2 } } => E::Ok,
        "setPathHashMode" => SetPathHashMode { width: RoutingHashWidth::ThreeByte } => E::Ok,
        "setRadio" => SetRadio { frequency_khz: 910_525, bandwidth_hz: 62_500, spreading_factor: 7, coding_rate: 5, client_repeat: Some(true) } => E::Ok,
        "setTime" => SetTime { timestamp_secs: ts } => E::Ok,
        "setTxPower" => SetTxPower { power: 22 } => E::Ok,
        "shareContact" => ShareContact { public_key: key } => E::Ok,
        "updateContact" => UpdateContact(contact) => E::Ok,
    }
    macro_rules! check_raw {
        ($($cmd:expr => ($bytes:expr, $reply:expr);)+) => {{
            use {Command::*, ExpectedReply as E, ResponseCode as R};
            $(assert_eq!(encode_command(&$cmd).unwrap(), ($bytes, $reply));)+
        }};
    }
    check_raw! {
        SetFloodScope { scope: None } => (vec![0x36, 0x00], E::Ok);
        RequestTelemetry { public_key: key } => ([&[0x27, 0, 0, 0][..], &key].concat(), E::Response(R::MessageSent));
        RequestOwnerInfo { public_key: key } => ([&[0x32][..], &key, &[0x07]].concat(), E::Response(R::MessageSent));
        RequestAvgMinMax { public_key: key, start_secs_ago: 3600, end_secs_ago: 60 } => (
            [&[0x32][..], &key, &[0x04], &3600u32.to_le_bytes(), &60u32.to_le_bytes(), &[0, 0]].concat(),
            E::Response(R::MessageSent)
        );
        RequestAccessList { public_key: key } => (
            [&[0x32][..], &key, &[0x05, 0, 0]].concat(),
            E::Response(R::MessageSent)
        );
        RequestNeighbours { public_key: key, count: 8, offset: 2, order_by: 1, pubkey_prefix_length: 6, tag: 0x1122_3344 } => (
            [&[0x32][..], &key, &[0x06, 0, 8], &2u16.to_le_bytes(), &[1, 6], &0x1122_3344u32.to_le_bytes()].concat(),
            E::Response(R::MessageSent)
        );
    }
}

#[test]
fn inbound_packet_vectors_and_parsed_getters() {
    let root: Value = serde_json::from_str(include_str!(
        "../../../fixtures/protocol/protocol_vectors.json"
    ))
    .unwrap();
    let inbound = root["inboundPackets"].as_object().unwrap();
    let contact_from = |f: &Value| {
        mk_contact(
            ha(f, "publicKeyHex"),
            ContactType::from_byte(u8f(f, "typeRawValue")),
            ContactFlags(u8f(f, "flags")),
            MeshPath::from_wire_lossy(u8f(f, "outPathLength"), &hb(f, "outPathHex")),
            f["advertisedName"].as_str().unwrap(),
            (u32f(f, "lastAdvertisement"), u32f(f, "lastModified")),
            (e6(f, "latitude"), e6(f, "longitude")),
        )
    };
    macro_rules! verify_inbound {
        ($parsed:expr, $name:expr, $kind:expr, $f:expr; $($k:literal => $body:expr),+ $(,)?) => {
            match $kind {
                $($k => $body,)+
                other => panic!("unexpected inbound kind {}: {other}", $name),
            }
        };
    }
    for (name, entry) in inbound {
        if matches!(
            name.as_str(),
            "advertPathResponseHex"
                | "contactURIHex"
                | "logDataRawHex"
                | "signStartHex"
                | "signatureHex"
                | "tuningParamsResponseHex"
        ) {
            continue;
        }
        let (raw, kind, f) = (
            hb(entry, "rawHex"),
            entry["expectedKind"].as_str().unwrap(),
            &entry["fields"],
        );
        if kind == "parseFailure" {
            if raw[0] >= 0x80 {
                assert_eq!(
                    parse_packet(&raw),
                    Ok(InboundPacket::UnknownPush {
                        code: raw[0],
                        payload: raw[1..].to_vec(),
                    }),
                    "{name}"
                );
            } else {
                assert_eq!(
                    parse_packet(&raw),
                    Err(WireError::UnknownResponseCode(raw[0])),
                    "{name}"
                );
            }
            continue;
        }
        let parsed = parse_packet(&raw).unwrap_or_else(|e| panic!("{name}: {e:?}"));
        use InboundPacket as P;
        verify_inbound!(parsed, name, kind, f;
            "ok" => assert_eq!(parsed, P::Ok, "{name}"),
            "error" => assert_eq!(parsed, P::Error(f["code"].as_u64().map(|v| ErrorCode::from_byte(v as u8))), "{name}"),
            "acknowledgement" => assert_eq!(parsed, P::Acknowledgement { code: ha(f, "codeHex"), trip_time_ms: f["tripTime"].as_u64().map(|v| v as u32) }, "{name}"),
            "advertisement" => assert_eq!(parsed, P::Advertisement(ha(f, "publicKeyHex")), "{name}"),
            "pathUpdate" => assert_eq!(parsed, P::PathUpdate(ha(f, "publicKeyHex")), "{name}"),
            "contactDeleted" => assert_eq!(parsed, P::ContactDeleted(ha(f, "publicKeyHex")), "{name}"),
            "autoAddConfig" => assert_eq!(parsed, P::AutoAddConfig(AutoAddConfig { bitmask: u8f(f, "bitmask"), max_hops: u8f(f, "maxHops") }), "{name}"),
            "allowedRepeatFreq" => {
                let expected: Vec<AllowedRepeatFreqRange> = f["ranges"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|r| AllowedRepeatFreqRange {
                        lower_freq_khz: u32f(r, "lowerKHz"),
                        upper_freq_khz: u32f(r, "upperKHz"),
                    })
                    .collect();
                assert_eq!(parsed, P::AllowedRepeatFreq(expected), "{name}");
            },
            "battery" => assert_eq!(parsed, P::Battery(BatteryInfo { level_mv: u16f(f, "level"), storage: f["usedStorageKB"].as_u64().zip(f["totalStorageKB"].as_u64()).map(|(u, t)| BatteryStorage { used_kb: u as u32, total_kb: t as u32 }) }), "{name}"),
            "binaryResponse" => assert_eq!(parsed, P::BinaryResponse { tag: ha(f, "tagHex"), data: hb(f, "dataHex") }, "{name}"),
            "channelDataReceived" => {
                let P::ChannelDataReceived(ref d) = parsed else { panic!("{name}") };
                assert!(close(d.snr(), f["snr"].as_f64().unwrap()), "{name}");
                assert_eq!(*d, ChannelDatagram { channel_index: u8f(f, "channelIndex"), path_length: u8f(f, "pathLength"), data_type: u16f(f, "dataType"), data: hb(f, "dataHex"), snr_quarter_db: snrq(f, "snr") }, "{name}");
            },
            "channelInfo" => assert_eq!(parsed, P::ChannelInfo(ChannelInfo { index: u8f(f, "index"), name: f["name"].as_str().unwrap().into(), secret: Secret::new(ha(f, "secretHex")) }), "{name}"),
            "channelMessageReceived" => {
                let P::ChannelMessageReceived(ref m) = parsed else { panic!("{name}") };
                assert_eq!(m.snr().map(|v| (v * 4.0).round()), f["snr"].as_f64().map(|v| (v * 4.0).round()), "{name}");
                assert_eq!(*m, ChannelMessage { channel_index: u8f(f, "channelIndex"), path_length: u8f(f, "pathLength"), text_type: TextType::from_byte(u8f(f, "textType")).unwrap(), sender_timestamp_secs: u32f(f, "senderTimestamp"), text: f["text"].as_str().unwrap().into(), snr_quarter_db: f["snr"].as_f64().map(|s| (s * 4.0).round() as i8) }, "{name}");
            },
            "cliReply" => assert_eq!(parsed, P::CliReply(f["text"].as_str().unwrap().into()), "{name}"),
            "contact" => {
                let P::Contact(ref c) = parsed else { panic!("{name}") };
                assert!(close(c.latitude(), f["latitude"].as_f64().unwrap()) && close(c.longitude(), f["longitude"].as_f64().unwrap()), "{name}");
                assert_eq!(*c, contact_from(f), "{name}");
            },
            "newContact" => assert_eq!(parsed, P::NewContact(contact_from(&inbound["contactHex"]["fields"])), "{name}"),
            "contactsStart" => assert_eq!(parsed, P::ContactsStart { count: u32f(f, "count") }, "{name}"),
            "contactsEnd" => assert_eq!(parsed, P::ContactsEnd { last_modified_secs: f["lastModified"].as_u64().map(|v| v as u32) }, "{name}"),
            "contactsFull" => assert_eq!(parsed, P::ContactsFull, "{name}"),
            "disabled" => assert_eq!(parsed, P::Disabled, "{name}"),
            "messagesWaiting" => assert_eq!(parsed, P::MessagesWaiting, "{name}"),
            "noMoreMessages" => assert_eq!(parsed, P::NoMoreMessages, "{name}"),
            "currentTime" => assert_eq!(parsed, P::CurrentTime(u32f(f, "time")), "{name}"),
            "contactMessageReceived" => {
                let P::ContactMessageReceived(ref m) = parsed else { panic!("{name}") };
                assert_eq!(m.snr().map(|v| (v * 4.0).round()), f["snr"].as_f64().map(|v| (v * 4.0).round()), "{name}");
                assert_eq!(*m, ContactMessage { sender_public_key_prefix: ha(f, "senderPublicKeyPrefixHex"), path_length: u8f(f, "pathLength"), text_type: TextType::from_byte(u8f(f, "textType")).unwrap(), sender_timestamp_secs: u32f(f, "senderTimestamp"), signature: f["signatureHex"].as_str().map(|h| decode_hex(h).unwrap().try_into().unwrap()), text: f["text"].as_str().unwrap().into(), snr_quarter_db: f["snr"].as_f64().map(|s| (s * 4.0).round() as i8) }, "{name}");
            },
            "customVars" => assert_eq!(parsed, P::CustomVars(f["vars"].as_object().unwrap().iter().map(|(k, v)| (k.clone(), v.as_str().unwrap().into())).collect()), "{name}"),
            "defaultFloodScope" => assert_eq!(parsed, P::DefaultFloodScope(Some(DefaultFloodScope { name: f["name"].as_str().unwrap().into(), scope_key: Secret::new(ha(f, "scopeKeyHex")) })), "{name}"),
            "deviceInfo" => assert_eq!(parsed, P::DeviceInfo(DeviceCapabilities { firmware_version: u8f(f, "firmwareVersion"), max_contacts: u16f(f, "maxContacts"), max_channels: u8f(f, "maxChannels"), ble_pin: u32f(f, "blePin"), firmware_build: f["firmwareBuild"].as_str().unwrap().into(), model: f["model"].as_str().unwrap().into(), version: f["version"].as_str().unwrap().into(), client_repeat: f["clientRepeat"].as_bool().unwrap(), path_hash_mode: u8f(f, "pathHashMode") }), "{name}"),
            "discoverResponse" => {
                let P::DiscoverResponse(ref d) = parsed else { panic!("{name}") };
                assert!(close(d.snr_in(), f["snrIn"].as_f64().unwrap()) && close(d.snr(), f["snr"].as_f64().unwrap()), "{name}");
                assert_eq!(*d, DiscoverResponse { node_type: ContactType::from_byte(u8f(f, "nodeType")), snr_in_quarter_db: snrq(f, "snrIn"), snr_quarter_db: snrq(f, "snr"), rssi: i8f(f, "rssi"), path_length: 0, tag: ha(f, "tagHex"), public_key: hb(f, "publicKeyHex") }, "{name}");
            },
            "loginFailed" => assert_eq!(parsed, P::LoginFailed { public_key_prefix: f["publicKeyPrefixHex"].as_str().map(|h| decode_hex(h).unwrap().try_into().unwrap()) }, "{name}"),
            "loginSuccess" => {
                let P::LoginSuccess(ref l) = parsed else { panic!("{name}") };
                let is_admin = f["isAdmin"].as_bool().unwrap();
                assert_eq!(l.is_admin(), is_admin, "{name}");
                let expected_perms = if is_admin {
                    u8f(f, "permissions") | PERM_ACL_ADMIN
                } else {
                    u8f(f, "permissions")
                };
                assert_eq!(*l, LoginInfo { permissions: expected_perms, public_key_prefix: ha(f, "publicKeyPrefixHex"), server_time_secs: f["serverTime"].as_u64().map(|v| v as u32), firmware_level: f["firmwareLevel"].as_u64().map(|v| v as u8) }, "{name}");
            },
            "messageSent" => assert_eq!(parsed, P::MessageSent(MessageSentInfo { route: u8f(f, "route"), expected_ack: ha(f, "expectedAckHex"), suggested_timeout_ms: u32f(f, "suggestedTimeoutMs") }), "{name}"),
            "pathResponse" => assert_eq!(parsed, P::PathResponse(PathInfo { public_key_prefix: ha(f, "publicKeyPrefixHex"), out_path: MeshPath::from_wire_lossy(u8f(f, "outPathLength"), &hb(f, "outPathHex")), in_path: MeshPath::from_wire_lossy(u8f(f, "inPathLength"), &hb(f, "inPathHex")) }), "{name}"),
            "privateKey" => assert_eq!(parsed, P::PrivateKey(Secret::new(ha(f, "privateKeyHex"))), "{name}"),
            "controlData" => assert_eq!(parsed, P::ControlData(ControlDataPacket { snr_quarter_db: snrq(f, "snr"), rssi: i8f(f, "rssi"), path_length: u8f(f, "pathLength"), payload_type: u8f(f, "payloadType"), payload: hb(f, "payloadHex") }), "{name}"),
            "rawData" => assert_eq!(parsed, P::RawData(RawDataPacket { snr_quarter_db: snrq(f, "snr"), rssi: i8f(f, "rssi"), payload: hb(f, "payloadHex") }), "{name}"),
            "rxLogData" => {
                let P::RxLogData(ref rx) = parsed else { panic!("{name}") };
                assert_eq!((rx.route_type, rx.payload_type, rx.path_length_byte(), rx.packet_payload.as_slice()), (RouteType::from_byte(u8f(f, "routeType")).unwrap(), PayloadType::from_bits(u8f(f, "payloadType")), u8f(f, "pathLength"), hb(f, "packetPayloadHex").as_slice()), "{name}");
            },
            "selfInfo" => {
                let P::SelfInfo(ref s) = parsed else { panic!("{name}") };
                assert!(close(s.latitude(), f["latitude"].as_f64().unwrap()) && close(s.longitude(), f["longitude"].as_f64().unwrap()), "{name}");
                assert_eq!(*s, SelfInfo { advertisement_type: ContactType::from_byte(u8f(f, "advertisementType")), tx_power: i8f(f, "txPower"), max_tx_power: i8f(f, "maxTxPower"), public_key: ha(f, "publicKeyHex"), latitude_e6: e6(f, "latitude"), longitude_e6: e6(f, "longitude"), other_params: OtherParamsConfig { manual_add_contacts: f["manualAddContacts"].as_bool().unwrap(), telemetry_mode_base: u8f(f, "telemetryModeBase"), telemetry_mode_location: u8f(f, "telemetryModeLocation"), telemetry_mode_environment: u8f(f, "telemetryModeEnvironment"), advertisement_location_policy: u8f(f, "advertisementLocationPolicy"), multi_acks: u8f(f, "multiAcks") }, radio_frequency_khz: (f["radioFrequency"].as_f64().unwrap() * 1000.0).round() as u32, radio_bandwidth_hz: (f["radioBandwidth"].as_f64().unwrap() * 1000.0).round() as u32, radio_spreading_factor: u8f(f, "radioSpreadingFactor"), radio_coding_rate: u8f(f, "radioCodingRate"), name: f["name"].as_str().unwrap().into() }, "{name}");
            },
            "statsCore" => assert_eq!(parsed, P::StatsCore(CoreStats { battery_mv: u16f(f, "batteryMV"), uptime_seconds: u32f(f, "uptimeSeconds"), errors: u16f(f, "errors"), queue_length: u8f(f, "queueLength") }), "{name}"),
            "statsPackets" => assert_eq!(parsed, P::StatsPackets(PacketStats { received: u32f(f, "received"), sent: u32f(f, "sent"), flood_tx: u32f(f, "floodTx"), direct_tx: u32f(f, "directTx"), flood_rx: u32f(f, "floodRx"), direct_rx: u32f(f, "directRx"), receive_errors: u32f(f, "receiveErrors") }), "{name}"),
            "statsRadio" => assert_eq!(parsed, P::StatsRadio(RadioStats { noise_floor: i16f(f, "noiseFloor"), last_rssi: i8f(f, "lastRSSI"), last_snr_quarter_db: snrq(f, "lastSNR"), tx_airtime_seconds: u32f(f, "txAirtimeSeconds"), rx_airtime_seconds: u32f(f, "rxAirtimeSeconds") }), "{name}"),
            "statusResponse" => {
                let P::StatusResponse(s) = parsed else { panic!("{name}") };
                assert!(matches!(s.tail, StatusTail::Unresolved(_)), "{name}");
                let resolved = s.resolve_tail(Some(ContactType::Repeater));
                assert!(close(resolved.last_snr(), f["lastSNR"].as_f64().unwrap()), "{name}");
                assert_eq!((resolved.public_key_prefix, resolved.battery_mv, resolved.tx_queue_length, resolved.noise_floor, resolved.last_rssi, resolved.rx_airtime(), resolved.receive_errors()), (ha::<6>(f, "publicKeyPrefixHex"), u16f(f, "battery"), u16f(f, "txQueueLength"), i16f(f, "noiseFloor"), i16f(f, "lastRSSI"), u32f(f, "rxAirtime"), u32f(f, "receiveErrors")), "{name}");
            },
            "statusResponseRoom60b" => {
                let P::StatusResponse(s) = parsed else { panic!("{name}") };
                assert!(matches!(s.tail, StatusTail::Unresolved(_)), "{name}");
                let resolved = s.resolve_tail(Some(ContactType::Room));
                assert_eq!(resolved.tail, StatusTail::Room52 { posted_count: u16f(f, "postedCount"), post_push_count: u16f(f, "postPushCount") }, "{name}");
                assert_eq!((resolved.room_server_posted_count(), resolved.room_server_post_push_count(), resolved.rx_airtime()), (Some(u16f(f, "postedCount")), Some(u16f(f, "postPushCount")), 0), "{name}");
            },
            "telemetryResponse" => {
                let raw_data = hb(f, "rawDataHex");
                assert_eq!(parsed, P::TelemetryResponse(TelemetryResponse { public_key_prefix: ha(f, "publicKeyPrefixHex"), tag: None, raw_data: raw_data.clone() }), "{name}");
                assert_eq!(decode_lpp(&raw_data), vec![LppDataPoint { channel: 1, sensor_type: LppSensorType::Temperature, value: LppValue::Float(25.5) }], "{name}");
            },
            "traceData" => {
                let raw_path = f["path"].as_array().unwrap();
                let last_idx = raw_path.len().saturating_sub(1);
                let expected_path = raw_path
                    .iter()
                    .enumerate()
                    .map(|(idx, n)| {
                        let snr_quarter_db = snrq(n, "snr");
                        if idx == last_idx && n["hashHex"].is_null() {
                            TraceHopEntry::LocalReceiverSnr { snr_quarter_db }
                        } else {
                            TraceHopEntry::Intermediate {
                                hop_hash: n["hashHex"].as_str().map(|h| decode_hex(h).unwrap()),
                                snr_quarter_db,
                            }
                        }
                    })
                    .collect();
                assert_eq!(parsed, P::TraceData(TraceInfo { tag: u32f(f, "tag"), auth_code: u32f(f, "authCode"), flags: u8f(f, "flags"), path_length: u8f(f, "pathLength"), path: expected_path }), "{name}");
            },
        );
    }
    let rx = &root["rxLog"];
    let rx_raw = hb(rx, "rawHex");
    assert_eq!(
        parse_rx_log(None, None, &rx_raw).unwrap(),
        ParsedRxLogData {
            snr_quarter_db: None,
            rssi: None,
            raw_payload: rx_raw,
            route_type: RouteType::from_byte(u8f(rx, "routeType")).unwrap(),
            payload_type: PayloadType::from_bits(u8f(rx, "payloadType")),
            payload_version: u8f(rx, "payloadVersion"),
            transport_code: None,
            path: RxLogPath::Hops(MeshPath::from_wire_lossy(
                u8f(rx, "pathLength"),
                &hb(rx, "pathNodesHex"),
            )),
            packet_payload: hb(rx, "packetPayloadHex"),
        }
    );
}

#[test]
fn match_local_reply_secret_redaction_and_mesh_path_invariants() {
    use {ExpectedReply as E, InboundPacket as P, LocalReplyMatch as M, ResponseCode as R};
    let pk = test_pk();
    let p6: [u8; 6] = pk[..6].try_into().unwrap();
    let contact = mk_contact(
        pk,
        ContactType::Repeater,
        ContactFlags::default(),
        MeshPath::flood(),
        "Node",
        (0, 0),
        (0, 0),
    );
    let telem = P::TelemetryResponse(TelemetryResponse {
        public_key_prefix: p6,
        tag: None,
        raw_data: vec![1],
    });
    let ch = P::ChannelInfo(ChannelInfo {
        index: 3,
        name: "Ops".into(),
        secret: Secret::new([1; 16]),
    });
    let sp = P::StatsPackets(PacketStats {
        received: 1,
        sent: 2,
        flood_tx: 3,
        direct_tx: 4,
        flood_rx: 5,
        direct_rx: 6,
        receive_errors: 7,
    });
    macro_rules! check_reply {
        ($($e:expr, $p6:expr, $pkt:expr => $want:expr;)+) => { $(assert_eq!(match_local_reply(&$e, $p6, &$pkt), $want);)+ };
    }
    check_reply! {
        E::Ok, None, P::Ok => Some(M::Unit);
        E::Ok, None, P::Disabled => Some(M::FeatureDisabled);
        E::Response(R::PrivateKey), None, P::Disabled => Some(M::FeatureDisabled);
        E::Response(R::CurrentTime), None, P::CurrentTime(9) => Some(M::Packet(P::CurrentTime(9)));
        E::Reboot, None, P::Ok => None;
        E::Contacts, None, P::Ok => None;
        E::ContactByKey(pk), None, P::Error(Some(ErrorCode::NotFound)) => Some(M::Contact(None));
        E::ContactByKey(pk), None, P::Error(Some(ErrorCode::BadState)) => Some(M::DeviceError { code: Some(ErrorCode::BadState) });
        E::Ok, None, P::Error(None) => Some(M::DeviceError { code: None });
        E::Ok, None, P::Error(Some(ErrorCode::Unknown(0))) => Some(M::DeviceError { code: Some(ErrorCode::Unknown(0)) });
        E::Ok, None, P::Error(Some(ErrorCode::Unknown(0x7F))) => Some(M::DeviceError { code: Some(ErrorCode::Unknown(0x7F)) });
        E::ContactByKey(pk), None, P::Contact(contact.clone()) => Some(M::Contact(Some(contact.clone())));
        E::ContactByKey([0xFF; 32]), None, P::Contact(contact) => None;
        E::SelfTelemetry, Some(p6), telem.clone() => Some(M::Packet(telem.clone()));
        E::SelfTelemetry, Some([0; 6]), telem => None;
        E::Channel(3), None, ch.clone() => Some(M::Packet(ch.clone()));
        E::Channel(4), None, ch => None;
        E::Cli { prefix: None }, None, P::CliReply("ok".into()) => Some(M::CliReply("ok".into()));
        E::Cli { prefix: Some(*b"ab|") }, None, P::CliReply("ab|v1".into()) => Some(M::CliReply("v1".into()));
        E::Cli { prefix: Some(*b"ab|") }, None, P::CliReply("cd|v1".into()) => None;
        E::GetMessage, None, P::NoMoreMessages => Some(M::Packet(P::NoMoreMessages));
        E::Stats(StatsType::Packets), None, sp.clone() => Some(M::Packet(sp));
    }
    assert_eq!(
        (
            response_code(&P::NoMoreMessages),
            response_code(&P::CurrentTime(1))
        ),
        (None, Some(R::CurrentTime))
    );

    let secret_str = "SUPER_SECRET_TOKEN_99";
    let redacted = [
        format!("{:?}", Command::ImportPrivateKey(Secret::new([0xAB; 64]))),
        format!(
            "{:?}",
            Command::SendLogin {
                destination: [1; 32],
                password: secret_str.into(),
            }
        ),
        format!(
            "{:?}",
            Command::SetDevicePin {
                pin: Secret::new(987_654),
            }
        ),
        format!(
            "{:?}",
            Command::SetFloodScope {
                scope: Some(Secret::new(FloodScopeKey::Key([0xEF; 16]))),
            }
        ),
        format!("{:?}", FloodScopeKey::Key([0xEF; 16])),
    ];
    for dbg in redacted {
        assert!(
            dbg.contains("[REDACTED]") && !dbg.contains(secret_str) && !dbg.contains("987654"),
            "{dbg}"
        );
    }

    let p2 = MeshPath::direct(2, vec![0x11, 0x22, 0x33, 0x44]).unwrap();
    assert_eq!(
        (p2.encoded_len(), p2.hash_size(), p2.hop_count()),
        (0x42, Some(2), Some(2))
    );
    assert_eq!(
        p2.hops().rev().collect::<Vec<_>>(),
        vec![&[0x33, 0x44][..], &[0x11, 0x22][..]]
    );
    assert!(MeshPath::direct(4, vec![1; 4]).is_err() && MeshPath::direct(2, vec![1; 3]).is_err());
    assert_eq!(
        &encode_command(&Command::RequestRegions {
            public_key: [0xAA; 32],
            path: p2
        })
        .unwrap()
        .0[34..39],
        &[0x42, 0x33, 0x44, 0x11, 0x22]
    );
    assert!(
        encode_command(&Command::RequestRegions {
            public_key: [0xAA; 32],
            path: MeshPath::flood()
        })
        .is_err()
    );
}

#[test]
fn framer_path_len_lpp_and_wire_validation_invariants() {
    assert_eq!(
        encode_outbound_frame(&[1, 2, 3]).unwrap(),
        vec![b'<', 3, 0, 1, 2, 3]
    );
    assert_eq!(encode_outbound_frame(&[]), Err(WireError::EmptyFrame));
    assert_eq!(
        encode_outbound_frame(&[0u8; MAX_FRAME_PAYLOAD_LEN + 1]),
        Err(WireError::FrameLengthExceeded {
            len: MAX_FRAME_PAYLOAD_LEN + 1,
            max: MAX_FRAME_PAYLOAD_LEN
        })
    );
    let mut oversized = [
        b">\xc8\x00".as_slice(),
        &[0; 50],
        &frame_in(&[0x05, 0xDE, 0xAD]),
    ]
    .concat();
    oversized.resize(3 + 200, 0x55);
    oversized.extend_from_slice(&frame_in(&[0x0A]));
    let mut sf = StreamFramer::new();
    assert_eq!(
        sf.decode_chunk(&oversized),
        vec![vec![0x05, 0xDE, 0xAD], vec![0x0A]]
    );
    let _ = sf.decode_chunk(&[b'>', 5, 0, 1]);
    assert!(sf.buffered_len() > 0);
    sf.clear();
    assert_eq!(sf.buffered_len(), 0);

    for b in 0u8..=255 {
        let (mode, hops) = (b >> 6, b & 0x3F);
        let byte_len = usize::from(mode + 1) * usize::from(hops);
        match decode_path_len(b) {
            Some(d) => {
                assert!(mode <= 2 && byte_len <= 64);
                let p = MeshPath::direct(d.hash_size, vec![0xAA; d.byte_length]).unwrap();
                assert_eq!(p.encoded_len(), b);
            }
            None => assert!(mode > 2 || byte_len > 64),
        }
    }

    let root: Value = serde_json::from_str(include_str!(
        "../../../fixtures/protocol/protocol_vectors.json"
    ))
    .unwrap();
    assert_eq!(
        decode_lpp(&hb(&root["lpp"], "rawHex")).len(),
        root["lpp"]["pointCount"].as_u64().unwrap() as usize
    );
    let mut cur = vec![0x01, LppSensorType::Current as u8, 0xFF, 0x83];
    cur.resize(16, 0x00);
    assert_eq!(
        decode_lpp(&cur),
        vec![LppDataPoint {
            channel: 1,
            sensor_type: LppSensorType::Current,
            value: LppValue::Float(-0.125)
        }]
    );
    let lpp_pts =
        decode_lpp(b"\x01\xf0\x08\x01\x00\x00\x01\x00\x00\x02\x02\x67\x00\xff\x03\xfa\x01");
    assert_eq!(
        (lpp_pts.len(), lpp_pts[0].sensor_type, &lpp_pts[1].value),
        (2, LppSensorType::Polyline, &LppValue::Float(25.5))
    );
    assert_eq!(decode_lpp(b"\x01\x67\x00\xff\x09").len(), 1);
    assert!(decode_lpp(b"\x01\xf0\x07\x01\x00\x00\x01\x00\x00\x02").is_empty());
    assert!(decode_lpp(b"\x01\xf0\x08\x01\x00\x00\x01\x00\x00").is_empty());

    let hdr = |c: u8| vec![c, 0, 1, 2, 3, 4, 5, 6];
    let st = |tail: &[u8]| [hdr(0x87), vec![0; 48], tail.to_vec()].concat();
    assert_eq!(
        parse_packet(&[hdr(0x87), vec![0; 47]].concat()),
        Err(WireError::Truncated)
    );
    assert!(
        matches!(parse_packet(&st(&[])), Ok(InboundPacket::StatusResponse(s)) if s.tail == StatusTail::Legacy48)
    );
    assert!(
        matches!(parse_packet(&st(&[7, 0, 3, 0])), Ok(InboundPacket::StatusResponse(s)) if s.tail == StatusTail::Unresolved([7, 0, 3, 0, 0, 0, 0, 0]))
    );
    let raw_60b = st(&[
        &99u32.to_le_bytes()[..],
        &4u32.to_le_bytes(),
        &[0xDE, 0xAD, 0xBE, 0xEF],
    ]
    .concat());
    let Ok(InboundPacket::StatusResponse(ambig_60)) = parse_packet(&raw_60b) else {
        panic!("expected status response");
    };
    assert_eq!(
        ambig_60.tail,
        StatusTail::Unresolved([99, 0, 0, 0, 4, 0, 0, 0])
    );
    assert_eq!(
        ambig_60.resolve_tail(Some(ContactType::Repeater)).tail,
        StatusTail::Repeater56 {
            rx_airtime: 99,
            receive_errors: 4
        }
    );
    assert_eq!(
        ambig_60.resolve_tail(Some(ContactType::Room)).tail,
        StatusTail::Room52 {
            posted_count: 99,
            post_push_count: 0
        }
    );
    let unresolved = parse_status_body(
        &[&[0u8; 48][..], &7u16.to_le_bytes(), &3u16.to_le_bytes()].concat(),
        [1; 6],
        None,
    )
    .unwrap();
    let room = unresolved.resolve_tail(Some(ContactType::Room));
    assert_eq!(
        (
            room.room_server_posted_count(),
            room.room_server_post_push_count(),
            room.rx_airtime()
        ),
        (Some(7), Some(3), 0)
    );
    assert_eq!(
        unresolved
            .resolve_tail(Some(ContactType::Repeater))
            .rx_airtime(),
        u32::from_le_bytes([7, 0, 3, 0])
    );

    assert_eq!(
        parse_packet(b"\x8c\x00\x01\x02\x03"),
        Err(WireError::Truncated)
    );
    assert_eq!(
        parse_packet(b"\x8c\x00\x01\x02\x03\x04"),
        Ok(InboundPacket::BinaryResponse {
            tag: [1, 2, 3, 4],
            data: vec![]
        })
    );
    assert!(
        matches!(parse_packet(b"\x8e\x10\xaa\x00\x80\x0c\x01\x02\x03\x04"), Ok(InboundPacket::ControlData(c)) if c.payload_type == 0x80)
    );
    assert_eq!(
        parse_packet(b"\x8e\x10\xaa\x00\x7f\x0c"),
        Err(WireError::InvalidDataType(0x7F))
    );
    assert_eq!(
        parse_packet(&hdr(ResponseCode::PathDiscoveryResponse.as_byte())),
        Err(WireError::Truncated)
    );
    assert_eq!(
        parse_packet(&[ResponseCode::AutoAddConfig.as_byte()]),
        Err(WireError::Truncated)
    );
    assert_eq!(
        parse_packet(&[ResponseCode::AutoAddConfig.as_byte(), 0x05]),
        Ok(InboundPacket::AutoAddConfig(AutoAddConfig {
            bitmask: 0x05,
            max_hops: 0,
        }))
    );
    assert_eq!(ContactType::from_byte(0), ContactType::None);
    assert_eq!(ContactType::from_byte(9), ContactType::Unknown(9));
    assert_eq!(ContactType::Unknown(9).as_byte(), 9);
    assert_eq!(ContactType::from_known_byte(0), None);
    assert_eq!(ContactType::from_known_byte(9), None);
    assert_eq!(ContactType::from_known_byte(2), Some(ContactType::Repeater));
    assert_eq!(
        parse_packet(b"\x15gps:,mode:1"),
        Ok(InboundPacket::CustomVars(BTreeMap::from([
            ("gps".into(), String::new()),
            ("mode".into(), "1".into())
        ])))
    );
    assert!(matches!(
        parse_packet(b"\x89\x00\x03\x01\x01\x00\x00\x00\x02\x00\x00\x00\xaa\xbb\xcc\x04\x08"),
        Err(WireError::InvalidArgument(_))
    ));
    assert_eq!(
        parse_packet(&[ResponseCode::Stats.as_byte(), 9]),
        Err(WireError::UnknownStatsType(9))
    );
    assert_eq!(
        parse_owner_info(b"\nRelay\nOwner\x00"),
        meshcore::OwnerInfoResponse {
            firmware_version: String::new(),
            node_name: "Relay".into(),
            owner_info: "Owner".into()
        }
    );
    assert_eq!(
        parse_regions(&[0, 0, 0, 0, b'#', b'a', b',', b'*', b',', 0xFF]).unwrap(),
        vec!["#a", "\u{FFFD}"]
    );

    let nb_ok = [&[1, 0, 1, 0, 0xAA][..], &0x8000_0001u32.to_le_bytes(), &[4]].concat();
    assert_eq!(
        parse_neighbours(&nb_ok, [1; 6], [2; 4], 1).unwrap(),
        NeighboursResponse {
            public_key_prefix: [1; 6],
            tag: [2; 4],
            total_count: 1,
            neighbours: vec![Neighbour {
                public_key_prefix: vec![0xAA],
                seconds_ago: 0x8000_0001,
                snr_quarter_db: 4
            }],
        }
    );
    assert_eq!(
        parse_neighbours(&[1, 0, 1, 0, 0xAA, 1, 0], [1; 6], [2; 4], 1),
        Err(WireError::Truncated)
    );
    assert!(matches!(
        parse_neighbours(&nb_ok, [1; 6], [2; 4], 0),
        Err(WireError::InvalidArgument(_))
    ));
    assert!(matches!(
        parse_neighbours(&[0xFF, 0xFF, 0, 0], [1; 6], [2; 4], 1),
        Err(WireError::InvalidArgument(_))
    ));

    let mut login = [
        &[0x85, 0, 1, 2, 3, 4, 5, 6][..],
        &1_700_000_000u32.to_le_bytes(),
        &[0, 7],
    ]
    .concat();
    for (ind, fw, perm, admin) in [
        (0, 0, 0, false),
        (0, 1, 1, false),
        (0, 0x42, 0x42, false),
        (1, 0xC3, 0xC3, true),
        (1, 3, 3, true),
        (0, 3, 3, true),
    ] {
        (login[1], login[12]) = (ind, fw);
        let Ok(InboundPacket::LoginSuccess(l)) = parse_packet(&login) else {
            panic!()
        };
        assert_eq!((l.permissions, l.is_admin()), (perm, admin));
    }

    let trace_raw = [
        RouteType::Direct.as_byte() | (PayloadType::Trace.as_byte() << 2),
        2,
        0xFC,
        0x08,
        1,
        2,
        3,
        4,
        0,
        0,
        0,
        0,
        0,
        0xAA,
    ];
    let pt = parse_rx_log(Some(12), Some(-80), &trace_raw).unwrap();
    assert_eq!(
        (pt.trace_snrs_quarter_db(), pt.path_nodes()),
        (Some(&[-4i8, 8][..]), &[][..])
    );

    macro_rules! assert_bad_cmds { ($($c:expr),+ $(,)?) => { $(assert!(encode_command(&$c).is_err());)+ }; }
    assert_bad_cmds!(
        Command::SetDefaultFloodScope {
            name: String::new(),
            scope_key: Some(Secret::new([1; 16]))
        },
        Command::SetDefaultFloodScope {
            name: "ab\0cd".into(),
            scope_key: Some(Secret::new([1; 16]))
        },
        Command::SetName {
            name: String::new()
        },
        Command::SendText {
            destination_prefix: [1; 6],
            text: "".into(),
            timestamp_secs: 1,
            text_type: TextType::PlainText,
            attempt: 0
        },
        Command::SendText {
            destination_prefix: [1; 6],
            text: Secret::new("a".repeat(161)),
            timestamp_secs: 1,
            text_type: TextType::PlainText,
            attempt: 0
        },
        Command::SendText {
            destination_prefix: [1; 6],
            text: Secret::new("a".repeat(MAX_DM_TEXT_BYTES + 1)),
            timestamp_secs: 1,
            text_type: TextType::PlainText,
            attempt: 4
        },
        Command::SendText {
            destination_prefix: [1; 6],
            text: "hi".into(),
            timestamp_secs: 1,
            text_type: TextType::Signed,
            attempt: 0
        },
        Command::SendChannelMessage {
            channel: 0,
            text: "a\0b".into(),
            timestamp_secs: 1
        },
        Command::SendChannelMessage {
            channel: 0,
            text: Secret::new("a".repeat(MAX_CHANNEL_MESSAGE_TEXT_BYTES + 1)),
            timestamp_secs: 1
        },
        Command::SendLogin {
            destination: [1; 32],
            password: Secret::new("a".repeat(16))
        },
        Command::RequestNeighbours {
            public_key: [1; 32],
            count: 5,
            offset: 0,
            order_by: 0,
            pubkey_prefix_length: 0,
            tag: 1
        },
        Command::RunCli {
            command: "a".into()
        },
        Command::RunCli {
            command: "ab\0cd".into()
        },
        Command::SendChannelData {
            channel_index: 1,
            data_type: 0,
            payload: Secret::new(vec![1]),
            path: MeshPath::flood()
        },
        Command::SendTrace {
            tag: 1,
            auth_code: 2,
            hash_width: TraceHashWidth::TwoByte,
            path: vec![1, 2, 3]
        },
        Command::SendTrace {
            tag: 1,
            auth_code: 2,
            hash_width: TraceHashWidth::OneByte,
            path: vec![0xAA; 64]
        },
    );
    assert!(
        encode_command(&Command::SendText {
            destination_prefix: [1; 6],
            text: Secret::new("a".repeat(160)),
            timestamp_secs: 1,
            text_type: TextType::PlainText,
            attempt: 3,
        })
        .is_ok()
    );
    assert!(
        encode_command(&Command::SendText {
            destination_prefix: [1; 6],
            text: Secret::new("a".repeat(MAX_DM_TEXT_BYTES)),
            timestamp_secs: 1,
            text_type: TextType::PlainText,
            attempt: 4,
        })
        .is_ok()
    );
    assert!(
        encode_command(&Command::SendChannelMessage {
            channel: 0,
            text: Secret::new("a".repeat(MAX_CHANNEL_MESSAGE_TEXT_BYTES)),
            timestamp_secs: 1,
        })
        .is_ok()
    );
    assert!(
        encode_command(&Command::SendTrace {
            tag: 1,
            auth_code: 2,
            hash_width: TraceHashWidth::OneByte,
            path: vec![0xAA; 63],
        })
        .is_ok()
    );
    assert_eq!(
        encode_command(&Command::RunCli {
            command: "  zz|xy".into()
        })
        .unwrap()
        .1,
        ExpectedReply::Cli {
            prefix: Some(*b"zz|")
        }
    );
    assert_eq!(
        encode_command(&Command::Start { client_id: None })
            .unwrap()
            .0,
        b"\x01\x03      mc1"
    );
}

#[test]
fn ed25519_and_advert_signature_verification() {
    let pk1: [u8; 32] =
        decode_hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
            .unwrap()
            .try_into()
            .unwrap();
    let sig1: [u8; 64] = decode_hex(
        "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155\
         5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
    )
    .unwrap()
    .try_into()
    .unwrap();
    assert!(meshcore::verify_ed25519(&pk1, b"", &sig1));
    assert!(!meshcore::verify_ed25519(&pk1, b"x", &sig1));
    let mut bad_sig1 = sig1;
    bad_sig1[63] ^= 0x01;
    assert!(!meshcore::verify_ed25519(&pk1, b"", &bad_sig1));
    const ED25519_L: [u8; 32] = [
        0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58, 0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde,
        0x14, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x10,
    ];
    let mut non_canon = sig1;
    let mut carry = 0u16;
    for i in 0..32 {
        let sum = u16::from(non_canon[32 + i]) + u16::from(ED25519_L[i]) + carry;
        non_canon[32 + i] = sum as u8;
        carry = sum >> 8;
    }
    assert_eq!(carry, 0);
    assert!(!meshcore::verify_ed25519(&pk1, b"", &non_canon));

    let mut id_pk = [0u8; 32];
    id_pk[0] = 1;
    let mut forged_id_sig = [0u8; 64];
    forged_id_sig[0] = 1;
    assert!(!meshcore::verify_ed25519(&id_pk, b"", &forged_id_sig));

    let pk2: [u8; 32] =
        decode_hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
            .unwrap()
            .try_into()
            .unwrap();
    let sig2: [u8; 64] = decode_hex(
        "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da\
         085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
    )
    .unwrap()
    .try_into()
    .unwrap();
    assert!(meshcore::verify_ed25519(&pk2, &[0x72], &sig2));

    assert!(meshcore::verify_advert_signature(&[0u8; 99]).is_none());
    let mut forged = vec![0u8; 104];
    forged[..32].copy_from_slice(&pk1);
    forged[32..36].copy_from_slice(&u32::MAX.to_le_bytes());
    forged[36..100].copy_from_slice(&sig1);
    assert!(meshcore::verify_advert_signature(&forged).is_none());

    let adv1_ts: u32 = 1_750_000_000;
    let adv1_sig: [u8; 64] = decode_hex(
        "28583d5143192c891b651cd04ffdec7fef9be27856a337a630da9fd278f213c3\
         0b5f5e83a2a1dc34c44d9707f5ed6e28bfa9fb4a18fe79f2b8dd7a735354f50c",
    )
    .unwrap()
    .try_into()
    .unwrap();
    let mut adv1 = Vec::new();
    adv1.extend_from_slice(&pk1);
    adv1.extend_from_slice(&adv1_ts.to_le_bytes());
    adv1.extend_from_slice(&adv1_sig);
    adv1.extend_from_slice(b"MeshNode");
    assert_eq!(
        meshcore::verify_advert_signature(&adv1),
        Some((&pk1, adv1_ts))
    );

    let adv2_ts: u32 = 1_750_000_001;
    let adv2_sig: [u8; 64] = decode_hex(
        "9192cd962bffc99544a1e3bd8454de0dc8c300a0ef0c2ea67d296093257a0511\
         e36b419a7b1949b3e10301e13d88eb6dff5b716395b7a7d1e28ebc608338310d",
    )
    .unwrap()
    .try_into()
    .unwrap();
    let app2: Vec<u8> = (0x20u8..(0x20u8 + 40)).collect();
    let mut adv2 = Vec::new();
    adv2.extend_from_slice(&pk1);
    adv2.extend_from_slice(&adv2_ts.to_le_bytes());
    adv2.extend_from_slice(&adv2_sig);
    adv2.extend_from_slice(&app2);
    assert_eq!(
        meshcore::verify_advert_signature(&adv2),
        Some((&pk1, adv2_ts))
    );
    let mut adv2_tail_mut = adv2.clone();
    adv2_tail_mut[100 + 32] ^= 0xFF;
    assert_eq!(
        meshcore::verify_advert_signature(&adv2_tail_mut),
        Some((&pk1, adv2_ts))
    );
    let mut adv2_signed_mut = adv2;
    adv2_signed_mut[100 + 31] ^= 0xFF;
    assert!(meshcore::verify_advert_signature(&adv2_signed_mut).is_none());
}

#[test]
fn parse_rx_log_packet_summary_trace_and_control() {
    let trace_pt = PayloadType::Trace.as_byte();
    for (flags, expected_hash_size, expected_trace_width) in [
        (0x00u8, 1u8, Some(TraceHashWidth::OneByte)),
        (0x41, 2, Some(TraceHashWidth::TwoByte)),
        (0x82, 4, Some(TraceHashWidth::FourByte)),
        (0xFF, 8, Some(TraceHashWidth::EightByte)),
    ] {
        let hs = usize::from(expected_hash_size);
        let h0: Vec<u8> = (0..hs).map(|i| 0x10 + i as u8).collect();
        let h1: Vec<u8> = (0..hs).map(|i| 0x80 + i as u8).collect();
        let mut payload = vec![0u8; 8];
        payload.push(flags);
        payload.extend_from_slice(&h0);
        payload.extend_from_slice(&h1);
        assert_eq!(
            parse_rx_log_packet_summary(trace_pt, 3, &payload),
            RxLogPacketSummary {
                path_hash_size: expected_hash_size,
                hop_count: 3,
                sender_prefix: None,
                recipient_prefix: None,
                advert_public_key: None,
                trace_target_hashes: Some(vec![h0, h1]),
                trace_hash_width: expected_trace_width,
                packet_path: None,
            }
        );
    }

    let empty_hashes = [0, 0, 0, 0, 0, 0, 0, 0, 0x02];
    let uneven_hashes = [0, 0, 0, 0, 0, 0, 0, 0, 0x02, 1, 2, 3, 4, 5];
    assert_eq!(
        parse_rx_log_packet_summary(trace_pt, 2, &[0u8; 8]),
        RxLogPacketSummary {
            path_hash_size: 1,
            hop_count: 2,
            ..Default::default()
        }
    );
    assert_eq!(
        parse_rx_log_packet_summary(trace_pt, 1, &empty_hashes),
        RxLogPacketSummary {
            path_hash_size: 4,
            hop_count: 1,
            trace_hash_width: Some(TraceHashWidth::FourByte),
            ..Default::default()
        }
    );
    assert_eq!(
        parse_rx_log_packet_summary(trace_pt, 1, &uneven_hashes),
        RxLogPacketSummary {
            path_hash_size: 4,
            hop_count: 1,
            trace_hash_width: Some(TraceHashWidth::FourByte),
            ..Default::default()
        }
    );

    let trace_4b = [0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0xAA, 0xBB, 0xCC, 0xDD];
    for (path_len, expected_hops) in [
        (0u8, 0u8),
        (MAX_HOP_COUNT, MAX_HOP_COUNT),
        (MAX_HOP_COUNT + 1, 0),
        (0x41, 0),
        (0xFF, 0),
    ] {
        let summary = parse_rx_log_packet_summary(trace_pt, path_len, &trace_4b);
        assert_eq!(
            (summary.path_hash_size, summary.hop_count),
            (4, expected_hops)
        );
        assert_eq!(
            summary.trace_target_hashes,
            Some(vec![vec![0xAA, 0xBB, 0xCC, 0xDD]])
        );
    }

    let ctl_pt = PayloadType::Control.as_byte();
    let ctl_payload = [0x80, 1, 2, 3];
    assert_eq!(
        parse_rx_log_packet_summary(ctl_pt, 0x42, &ctl_payload),
        RxLogPacketSummary {
            path_hash_size: 2,
            hop_count: 2,
            ..Default::default()
        }
    );
    assert_eq!(
        parse_rx_log_packet_summary(ctl_pt, 0xFF, &ctl_payload),
        RxLogPacketSummary {
            path_hash_size: 1,
            hop_count: 0,
            ..Default::default()
        }
    );
}

#[test]
fn routing_hash_width_and_trace_hash_width_stay_disjoint() {
    assert_eq!(
        RoutingHashWidth::from_byte_len(1),
        Some(RoutingHashWidth::OneByte)
    );
    assert_eq!(
        RoutingHashWidth::from_byte_len(2),
        Some(RoutingHashWidth::TwoByte)
    );
    assert_eq!(
        RoutingHashWidth::from_byte_len(3),
        Some(RoutingHashWidth::ThreeByte)
    );
    assert_eq!(RoutingHashWidth::from_byte_len(0), None);
    assert_eq!(RoutingHashWidth::from_byte_len(4), None);
    assert_eq!(RoutingHashWidth::from_wire_mode(3), None);
    assert_eq!(
        (
            RoutingHashWidth::OneByte.wire_mode(),
            RoutingHashWidth::TwoByte.wire_mode(),
            RoutingHashWidth::ThreeByte.wire_mode(),
        ),
        (0, 1, 2)
    );
    assert_eq!(
        (
            RoutingHashWidth::OneByte.max_hops(),
            RoutingHashWidth::TwoByte.max_hops(),
            RoutingHashWidth::ThreeByte.max_hops(),
        ),
        (63, 32, 21)
    );

    assert_eq!(
        TraceHashWidth::from_byte_len(1),
        Some(TraceHashWidth::OneByte)
    );
    assert_eq!(
        TraceHashWidth::from_byte_len(2),
        Some(TraceHashWidth::TwoByte)
    );
    assert_eq!(TraceHashWidth::from_byte_len(3), None);
    assert_eq!(
        TraceHashWidth::from_byte_len(4),
        Some(TraceHashWidth::FourByte)
    );
    assert_eq!(
        TraceHashWidth::from_byte_len(8),
        Some(TraceHashWidth::EightByte)
    );
    assert_eq!(TraceHashWidth::from_byte_len(16), None);
    assert_eq!(TraceHashWidth::from_i64(8), Some(TraceHashWidth::EightByte));
    assert_eq!(
        TraceHashWidth::from_wire_flags(3),
        Some(TraceHashWidth::EightByte)
    );
    assert_eq!(TraceHashWidth::from_wire_flags(4), None);
    assert_eq!(
        TraceHashWidth::from_flags_byte(0x82),
        Some(TraceHashWidth::FourByte)
    );
    assert_eq!(
        TraceHashWidth::from_flags_byte(0x03),
        Some(TraceHashWidth::EightByte)
    );
    assert_eq!(
        TraceHashWidth::from_flags_byte(0xC3),
        Some(TraceHashWidth::EightByte)
    );
    assert_eq!(TraceHashWidth::EightByte.byte_len(), 8);
    assert_eq!(TraceHashWidth::EightByte.wire_flags(), 3);
    assert_eq!(TraceHashWidth::EightByte.as_wire_str(), "eightByte");

    let (cmd_3b, _) = encode_command(&Command::SetPathHashMode {
        width: RoutingHashWidth::ThreeByte,
    })
    .unwrap();
    assert_eq!(cmd_3b, vec![CommandCode::SetPathHashMode.as_byte(), 0, 2]);

    let (trace_4b, _) = encode_command(&Command::SendTrace {
        tag: 0x0102_0304,
        auth_code: 0x0506_0708,
        hash_width: TraceHashWidth::FourByte,
        path: vec![0xAA, 0xBB, 0xCC, 0xDD],
    })
    .unwrap();
    assert_eq!(trace_4b[0], CommandCode::SendTrace.as_byte());
    assert_eq!(trace_4b[9], 2);

    let (trace_8b, _) = encode_command(&Command::SendTrace {
        tag: 0x0102_0304,
        auth_code: 0x0506_0708,
        hash_width: TraceHashWidth::EightByte,
        path: vec![0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88],
    })
    .unwrap();
    assert_eq!(trace_8b[0], CommandCode::SendTrace.as_byte());
    assert_eq!(trace_8b[9], 3);
}

#[test]
fn trace_hop_entry_distinguishes_intermediate_zero_unknown_and_local_receiver() {
    let build_trace = |flags: u8, hashes: &[u8], snrs: &[i8], final_snr: i8| -> Vec<u8> {
        let mut frame = vec![
            ResponseCode::TraceData.as_byte(),
            0,
            hashes.len() as u8,
            flags,
        ];
        frame.extend_from_slice(&0x1122_3344u32.to_le_bytes());
        frame.extend_from_slice(&0x5566_7788u32.to_le_bytes());
        frame.extend_from_slice(hashes);
        frame.extend(snrs.iter().map(|&s| s as u8));
        frame.push(final_snr as u8);
        frame
    };

    let raw_1b = build_trace(0, &[0x00, 0xFF, 0x42], &[12, -8, 4], 20);
    let InboundPacket::TraceData(info_1b) = parse_packet(&raw_1b).unwrap() else {
        panic!("expected TraceData");
    };
    assert_eq!(info_1b.hash_width(), Some(TraceHashWidth::OneByte));
    assert_eq!(
        info_1b.path,
        vec![
            TraceHopEntry::Intermediate {
                hop_hash: Some(vec![0x00]),
                snr_quarter_db: 12,
            },
            TraceHopEntry::Intermediate {
                hop_hash: None,
                snr_quarter_db: -8,
            },
            TraceHopEntry::Intermediate {
                hop_hash: Some(vec![0x42]),
                snr_quarter_db: 4,
            },
            TraceHopEntry::LocalReceiverSnr { snr_quarter_db: 20 },
        ]
    );
    assert!(!info_1b.path[1].is_local_receiver());
    assert!(info_1b.path[3].is_local_receiver());
    assert_eq!(info_1b.local_receiver_snr_quarter_db(), Some(20));
    assert_eq!(info_1b.local_receiver_snr(), Some(5.0));
    assert_eq!(
        info_1b.intermediate_hops().collect::<Vec<_>>(),
        vec![
            (Some(&[0x00u8][..]), 12),
            (None, -8),
            (Some(&[0x42u8][..]), 4)
        ]
    );

    let raw_2b = build_trace(1, &[0x00, 0x00, 0xFF, 0xFF], &[8, -4], -12);
    let InboundPacket::TraceData(info_2b) = parse_packet(&raw_2b).unwrap() else {
        panic!("expected TraceData");
    };
    assert_eq!(info_2b.hash_width(), Some(TraceHashWidth::TwoByte));
    assert_eq!(
        info_2b.path,
        vec![
            TraceHopEntry::Intermediate {
                hop_hash: Some(vec![0x00, 0x00]),
                snr_quarter_db: 8,
            },
            TraceHopEntry::Intermediate {
                hop_hash: None,
                snr_quarter_db: -4,
            },
            TraceHopEntry::LocalReceiverSnr {
                snr_quarter_db: -12,
            },
        ]
    );

    let raw_4b = build_trace(
        2,
        &[0x01, 0x02, 0x03, 0x04, 0xFF, 0xFF, 0xFF, 0xFF],
        &[16, 0],
        6,
    );
    let InboundPacket::TraceData(info_4b) = parse_packet(&raw_4b).unwrap() else {
        panic!("expected TraceData");
    };
    assert_eq!(info_4b.hash_width(), Some(TraceHashWidth::FourByte));
    assert_eq!(
        info_4b.path,
        vec![
            TraceHopEntry::Intermediate {
                hop_hash: Some(vec![0x01, 0x02, 0x03, 0x04]),
                snr_quarter_db: 16,
            },
            TraceHopEntry::Intermediate {
                hop_hash: None,
                snr_quarter_db: 0,
            },
            TraceHopEntry::LocalReceiverSnr { snr_quarter_db: 6 },
        ]
    );

    let raw_8b = build_trace(
        3,
        &[
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF,
            0xFF, 0xFF,
        ],
        &[12, -4],
        8,
    );
    let InboundPacket::TraceData(info_8b) = parse_packet(&raw_8b).unwrap() else {
        panic!("expected TraceData");
    };
    assert_eq!(info_8b.hash_width(), Some(TraceHashWidth::EightByte));
    assert_eq!(
        info_8b.path,
        vec![
            TraceHopEntry::Intermediate {
                hop_hash: Some(vec![0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08]),
                snr_quarter_db: 12,
            },
            TraceHopEntry::Intermediate {
                hop_hash: None,
                snr_quarter_db: -4,
            },
            TraceHopEntry::LocalReceiverSnr { snr_quarter_db: 8 },
        ]
    );

    let raw_zero_hop = build_trace(0, &[], &[], 10);
    let InboundPacket::TraceData(info_zero) = parse_packet(&raw_zero_hop).unwrap() else {
        panic!("expected TraceData");
    };
    assert_eq!(
        info_zero.path,
        vec![TraceHopEntry::LocalReceiverSnr { snr_quarter_db: 10 }]
    );
    assert_eq!(info_zero.intermediate_hops().count(), 0);
    assert_eq!(info_zero.local_receiver_snr_quarter_db(), Some(10));
}

#[test]
fn packet_path_resolves_0xff_polarity_between_inbound_messages_and_outbound_contacts() {
    let inbound_direct =
        PacketPath::from_inbound_message_wire(INBOUND_DIRECT_PATH_LEN_SENTINEL, &[]).unwrap();
    assert_eq!(
        inbound_direct,
        PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        }
    );
    assert!(inbound_direct.is_direct_arrival());
    assert!(!inbound_direct.is_flood_outbound());

    assert_eq!(
        PacketPath::from_inbound_message_wire(0x00, &[]),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        })
    );
    assert_eq!(
        PacketPath::from_inbound_message_wire(0x42, &[0x11, 0x22, 0x33, 0x44]),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::TwoByte,
            hop_count: 2,
            hops: vec![vec![0x11, 0x22], vec![0x33, 0x44]],
        })
    );
    assert_eq!(
        PacketPath::from_inbound_message_wire(0x42, &[]),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::TwoByte,
            hop_count: 2,
            hops: Vec::new(),
        })
    );
    assert_eq!(PacketPath::from_inbound_message_wire(0xFE, &[]), None);

    let outbound_flood = PacketPath::from_outbound_wire(FLOOD_PATH_LEN_SENTINEL, &[]);
    assert_eq!(
        outbound_flood,
        PacketPath::OutboundRoute {
            route: OutboundRoute::Flood,
        }
    );
    assert!(outbound_flood.is_flood_outbound());
    assert_eq!(outbound_flood.hop_count(), None);

    let outbound_zero_hop_direct = PacketPath::from_outbound_wire(0x00, &[]);
    assert_eq!(
        outbound_zero_hop_direct,
        PacketPath::OutboundRoute {
            route: OutboundRoute::Direct {
                hash_width: RoutingHashWidth::OneByte,
                hops: Vec::new(),
            },
        }
    );
    assert!(!outbound_zero_hop_direct.is_flood_outbound());
    assert_eq!(outbound_zero_hop_direct.hop_count(), Some(0));

    let route_3b = OutboundRoute::from_wire_lossy(0x82, &[1, 2, 3, 4, 5, 6]);
    assert_eq!(
        route_3b,
        OutboundRoute::Direct {
            hash_width: RoutingHashWidth::ThreeByte,
            hops: vec![vec![1, 2, 3], vec![4, 5, 6]],
        }
    );
    assert_eq!(route_3b.encoded_len(), 0x82);
    assert_eq!(route_3b.raw_path_bytes(), vec![1, 2, 3, 4, 5, 6]);
    let mp = route_3b.to_mesh_path().unwrap();
    assert_eq!(mp.outbound_route(), route_3b);

    assert_eq!(
        PacketPath::from_rx_log_wire(
            RouteType::Flood,
            PayloadType::GroupText,
            0x41,
            &[0xAA, 0xBB]
        ),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::TwoByte,
            hop_count: 1,
            hops: vec![vec![0xAA, 0xBB]],
        })
    );
    let direct_advert =
        PacketPath::from_rx_log_wire(RouteType::Direct, PayloadType::Advert, 0x00, &[]).unwrap();
    assert_eq!(
        direct_advert,
        PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        }
    );
    assert!(!direct_advert.is_flood_arrival());
    assert!(direct_advert.is_direct_arrival());
    assert_eq!(
        PacketPath::from_rx_log_wire(RouteType::TcDirect, PayloadType::Advert, 0x00, &[]),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        })
    );
    let flood_advert =
        PacketPath::from_rx_log_wire(RouteType::Flood, PayloadType::Advert, 0x01, &[0xAB]).unwrap();
    assert_eq!(
        flood_advert,
        PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 1,
            hops: vec![vec![0xAB]],
        }
    );
    assert!(flood_advert.is_flood_arrival());

    let direct_advert_hdr = (PayloadType::Advert.as_byte() << 2) | RouteType::Direct.as_byte();
    let parsed_direct_advert =
        parse_rx_log(Some(8), Some(-70), &[direct_advert_hdr, 0x00, 0x01]).unwrap();
    assert_eq!(
        parsed_direct_advert.packet_path(),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        })
    );
    let flood_advert_hdr = (PayloadType::Advert.as_byte() << 2) | RouteType::Flood.as_byte();
    let parsed_flood_advert =
        parse_rx_log(Some(8), Some(-70), &[flood_advert_hdr, 0x01, 0xAB, 0x01]).unwrap();
    assert_eq!(
        parsed_flood_advert.packet_path(),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 1,
            hops: vec![vec![0xAB]],
        })
    );
    assert_eq!(
        PacketPath::from_rx_log_wire(RouteType::Direct, PayloadType::TextMessage, 0x01, &[0xCC]),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 1,
            hops: vec![vec![0xCC]],
        })
    );
    assert_eq!(
        PacketPath::from_rx_log_wire(RouteType::Direct, PayloadType::Trace, 0x02, &[10, 20]),
        None
    );

    let summary = parse_rx_log_packet_summary_for_entry(
        Some(RouteType::Direct),
        PayloadType::TextMessage.as_byte(),
        0x01,
        &[0xCC],
        &[0x11, 0x22],
    );
    assert_eq!(
        summary.packet_path,
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 1,
            hops: vec![vec![0xCC]],
        })
    );
}

#[test]
fn mesh_path_direct_rejects_malformed_inputs() {
    assert!(MeshPath::direct(0, vec![0x11]).is_err());
    assert!(MeshPath::direct(4, vec![0x11, 0x22, 0x33, 0x44]).is_err());
    assert!(MeshPath::direct(2, vec![0x11, 0x22, 0x33]).is_err());
    assert!(MeshPath::direct(1, vec![0xAA; 64]).is_err());
    assert!(MeshPath::direct(2, vec![0xAA; 66]).is_err());
    assert!(MeshPath::direct(1, vec![0xAA; 63]).is_ok());
}

#[test]
fn packet_path_from_message_wire_distinguishes_flood_sentinel_from_direct() {
    assert_eq!(
        PacketPath::from_message_wire(0xFF, &[], Some(RouteType::Flood)),
        None
    );
    assert_eq!(
        PacketPath::from_message_wire(0xFF, &[], Some(RouteType::TcFlood)),
        None
    );
    assert_eq!(
        PacketPath::from_message_wire(0xFF, &[], Some(RouteType::Direct)),
        Some(PacketPath::RemainingDirectHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 0,
            hops: Vec::new(),
        })
    );
    assert_eq!(
        PacketPath::from_message_wire(0x02, &[0xAA, 0xBB], Some(RouteType::Flood)),
        Some(PacketPath::TraversedFloodHops {
            hash_width: RoutingHashWidth::OneByte,
            hop_count: 2,
            hops: vec![vec![0xAA], vec![0xBB]],
        })
    );
}

#[test]
fn allowed_repeat_freq_unknown_push_and_sensor_avg_min_max_parity() {
    let (cmd_bytes, expected) = encode_command(&Command::GetAllowedRepeatFreq).unwrap();
    assert_eq!(cmd_bytes, vec![CommandCode::GetAllowedRepeatFreq.as_byte()]);
    assert_eq!(cmd_bytes, vec![60]);
    assert_eq!(
        expected,
        ExpectedReply::Response(ResponseCode::AllowedRepeatFreq)
    );

    let mut resp_bytes = vec![ResponseCode::AllowedRepeatFreq.as_byte()];
    for (lo, hi) in [
        (433_000u32, 433_000u32),
        (869_495, 869_495),
        (918_000, 918_000),
    ] {
        resp_bytes.extend_from_slice(&lo.to_le_bytes());
        resp_bytes.extend_from_slice(&hi.to_le_bytes());
    }
    let parsed_freq = parse_packet(&resp_bytes).unwrap();
    assert_eq!(
        response_code(&parsed_freq),
        Some(ResponseCode::AllowedRepeatFreq)
    );
    assert_eq!(
        match_local_reply(&expected, None, &parsed_freq),
        Some(LocalReplyMatch::Packet(InboundPacket::AllowedRepeatFreq(
            vec![
                AllowedRepeatFreqRange {
                    lower_freq_khz: 433_000,
                    upper_freq_khz: 433_000,
                },
                AllowedRepeatFreqRange {
                    lower_freq_khz: 869_495,
                    upper_freq_khz: 869_495,
                },
                AllowedRepeatFreqRange {
                    lower_freq_khz: 918_000,
                    upper_freq_khz: 918_000,
                },
            ]
        )))
    );
    assert!(matches!(
        parse_packet(&[ResponseCode::AllowedRepeatFreq.as_byte(), 1, 2, 3]),
        Err(WireError::InvalidPacketLength {
            context: "allowed_repeat_freq",
            expected: 0,
            actual: 3
        })
    ));

    for push_code in [0x91u8, 0xA5, 0xFF] {
        assert_eq!(
            ResponseCode::from_byte(push_code),
            Some(ResponseCode::UnknownPush(push_code))
        );
        let pkt = parse_packet(&[push_code, 0xDE, 0xAD]).unwrap();
        assert_eq!(
            pkt,
            InboundPacket::UnknownPush {
                code: push_code,
                payload: vec![0xDE, 0xAD],
            }
        );
        assert_eq!(match_local_reply(&expected, None, &pkt), None);
    }
    for unknown_resp in [0x1Eu8, 0x55, 0x7F] {
        assert_eq!(ResponseCode::from_byte(unknown_resp), None);
        assert_eq!(
            parse_packet(&[unknown_resp, 0x01]),
            Err(WireError::UnknownResponseCode(unknown_resp))
        );
    }

    let server_now = 1_700_123_456u32;
    let mut sensor_body = Vec::from(server_now.to_le_bytes());
    sensor_body.extend_from_slice(&[1, LppSensorType::Voltage as u8]);
    encode_lpp_data_float(3.52, LppSensorType::Voltage as u8, &mut sensor_body);
    encode_lpp_data_float(4.18, LppSensorType::Voltage as u8, &mut sensor_body);
    encode_lpp_data_float(3.85, LppSensorType::Voltage as u8, &mut sensor_body);
    sensor_body.extend_from_slice(&[2, LppSensorType::Temperature as u8]);
    encode_lpp_data_float(-5.4, LppSensorType::Temperature as u8, &mut sensor_body);
    encode_lpp_data_float(22.5, LppSensorType::Temperature as u8, &mut sensor_body);
    encode_lpp_data_float(11.0, LppSensorType::Temperature as u8, &mut sensor_body);
    sensor_body.extend_from_slice(&[3, LppSensorType::Humidity as u8]);
    encode_lpp_data_float(41.5, LppSensorType::Humidity as u8, &mut sensor_body);
    encode_lpp_data_float(88.2, LppSensorType::Humidity as u8, &mut sensor_body);
    encode_lpp_data_float(63.7, LppSensorType::Humidity as u8, &mut sensor_body);
    sensor_body.extend_from_slice(&[4, LppSensorType::Current as u8]);
    encode_lpp_data_float(1.250, LppSensorType::Current as u8, &mut sensor_body);
    encode_lpp_data_float(40.000, LppSensorType::Current as u8, &mut sensor_body);
    encode_lpp_data_float(12.500, LppSensorType::Current as u8, &mut sensor_body);
    let mut single_pad = sensor_body.clone();
    single_pad.push(0x00);
    let mut block_padded = sensor_body;
    block_padded.extend_from_slice(&[0x00; 7]);

    for payload in [&single_pad, &block_padded] {
        let decoded = parse_avg_min_max(payload).unwrap();
        assert_eq!(decoded.server_time_secs, server_now);
        assert_eq!(decoded.entries.len(), 4);
        assert_eq!(decoded.entries[0].channel, 1);
        assert_eq!(decoded.entries[0].sensor_type, Some(LppSensorType::Voltage));
        assert!(close(decoded.entries[0].min, 3.52));
        assert!(close(decoded.entries[0].max, 4.18));
        assert!(close(decoded.entries[0].avg, 3.85));

        assert_eq!(decoded.entries[1].channel, 2);
        assert_eq!(
            decoded.entries[1].sensor_type,
            Some(LppSensorType::Temperature)
        );
        assert!(close(decoded.entries[1].min, -5.4));
        assert!(close(decoded.entries[1].max, 22.5));
        assert!(close(decoded.entries[1].avg, 11.0));

        assert_eq!(decoded.entries[2].channel, 3);
        assert_eq!(
            decoded.entries[2].sensor_type,
            Some(LppSensorType::Humidity)
        );
        assert!(close(decoded.entries[2].min, 41.5));
        assert!(close(decoded.entries[2].max, 88.2));
        assert!(close(decoded.entries[2].avg, 63.7));

        assert_eq!(decoded.entries[3].channel, 4);
        assert_eq!(decoded.entries[3].sensor_type, Some(LppSensorType::Current));
        assert!(close(decoded.entries[3].min, 1.25));
        assert!(close(decoded.entries[3].max, 40.0));
        assert!(close(decoded.entries[3].avg, 12.5));
    }

    assert_eq!(parse_avg_min_max(&[1, 2, 3]), Err(WireError::Truncated));
    assert_eq!(
        parse_avg_min_max(&[1, 2, 3, 4, 0x01]),
        Err(WireError::Truncated)
    );
    assert_eq!(
        parse_avg_min_max(&[1, 2, 3, 4, 0x01, LppSensorType::Voltage as u8, 0x01, 0x60]),
        Err(WireError::Truncated)
    );
}

#[test]
fn tuning_params_wire_roundtrip_and_truncation() {
    let (get_bytes, get_expect) = encode_command(&Command::GetTuningParams).unwrap();
    assert_eq!(get_bytes, vec![CommandCode::GetTuningParams.as_byte()]);
    assert_eq!(get_bytes, vec![0x2B]);
    assert_eq!(
        get_expect,
        ExpectedReply::Response(ResponseCode::TuningParams)
    );

    let tp = TuningParams {
        rx_delay_base_milli: 500,
        airtime_factor_milli: 1_250,
    };
    let (set_bytes, set_expect) = encode_command(&Command::SetTuningParams(tp)).unwrap();
    let mut expected_set = vec![0x15];
    expected_set.extend_from_slice(&500u32.to_le_bytes());
    expected_set.extend_from_slice(&1_250u32.to_le_bytes());
    assert_eq!(set_bytes, expected_set);
    assert_eq!(set_expect, ExpectedReply::Ok);

    let mut resp = vec![0x17];
    resp.extend_from_slice(&500u32.to_le_bytes());
    resp.extend_from_slice(&1_250u32.to_le_bytes());
    let parsed = parse_packet(&resp).unwrap();
    assert_eq!(response_code(&parsed), Some(ResponseCode::TuningParams));
    assert_eq!(
        match_local_reply(&get_expect, None, &parsed),
        Some(LocalReplyMatch::Packet(InboundPacket::TuningParams(tp)))
    );

    assert!(matches!(
        parse_packet(&[0x17, 1, 2, 3]),
        Err(WireError::Truncated)
    ));
}

proptest! {
    #[test]
    fn parsers_never_panic(data in prop::collection::vec(any::<u8>(), 0..256)) {
        let _ = parse_packet(&data);
        let _ = parse_avg_min_max(&data);
        let _ = parse_rx_log(Some(0), Some(0), &data);
        let _ = parse_regions(&data);
        let _ = decode_lpp(&data);
        let prefix_len = usize::from(data.first().copied().unwrap_or(4)) % 10;
        let _ = parse_neighbours(&data, [0u8; 6], [0u8; 4], prefix_len);
        if let Some((&first, rest)) = data.split_first() {
            let chunk_len = usize::from(first % 32) + 1;
            let mut chunked_framer = StreamFramer::new();
            let chunked: Vec<Vec<u8>> = rest.chunks(chunk_len).flat_map(|c| chunked_framer.decode_chunk(c)).collect();
            prop_assert_eq!(chunked, StreamFramer::new().decode_chunk(rest));
        }
    }
}
