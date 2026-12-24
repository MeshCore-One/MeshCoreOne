#![forbid(unsafe_code)]

#[path = "../../meshcore/tests/common/frames.rs"]
mod frames;

use frames::{
    DeviceInfoSpec, FrameBuilder, SelfInfoSpec, battery_frame, channel_info_frame, contact_frame,
    contact_message_v3_frame, contacts_end_frame, contacts_start_frame, current_time_frame,
    disabled_frame, err_frame, login_success_frame_at, message_sent_frame, messages_waiting_frame,
    no_more_messages_frame, ok_frame,
};
use std::collections::VecDeque;
use std::io::{ErrorKind, Read, Write};
use std::net::{Shutdown, TcpListener, TcpStream};
#[cfg(unix)]
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use mc1_app::SessionError;
use mc1_cli::{CliArgs, CliError, Subcommand, execute, execute_on_stream};
use meshcore::{CommandCode as C, ContactFlags, ContactType, MeshContact, MeshPath, TextType};
use serde_json::Value;
use zeroize::Zeroizing;

const TS: u32 = 1_700_000_000;
const TOWER_KEY: [u8; 32] = [0x21u8; 32];
const TOWER_PFX: [u8; 6] = [0x21u8; 6];
const ALICE_KEY: [u8; 32] = [0x11u8; 32];

fn frame(payload: &[u8]) -> Vec<u8> {
    let len = (payload.len() as u16).to_le_bytes();
    [&[b'>', len[0], len[1]][..], payload].concat()
}

fn tx_frame<W: Write>(w: &mut W, payload: &[u8]) {
    let _ = w.write_all(&frame(payload)).and_then(|()| w.flush());
}

fn drain_out_frames(buf: &mut Vec<u8>) -> Vec<Vec<u8>> {
    let (mut out, mut i) = (Vec::new(), 0);
    while i < buf.len() {
        if buf[i] != b'<' {
            i += 1;
            continue;
        }
        if i + 3 > buf.len() {
            break;
        }
        let n = usize::from(u16::from_le_bytes([buf[i + 1], buf[i + 2]]));
        if i + 3 + n > buf.len() {
            break;
        }
        out.push(buf[i + 3..i + 3 + n].to_vec());
        i += 3 + n;
    }
    if i > 0 {
        buf.drain(..i);
    }
    out
}

fn mock_contact(key: [u8; 32], kind: ContactType, name: &str) -> MeshContact {
    let path = if kind == ContactType::Repeater {
        MeshPath::direct(1, vec![0x44]).unwrap()
    } else {
        MeshPath::flood()
    };
    MeshContact {
        public_key: key,
        contact_type: kind,
        flags: ContactFlags::default(),
        out_path: path,
        advertised_name: name.into(),
        last_advertisement_secs: TS,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: TS,
    }
}

#[derive(Clone)]
struct MockConfig {
    max_channels: u8,
    configured_channels: u8,
    fail_contacts_sync: bool,
    eof_on_send_message: bool,
    spoof_cli_exchange: bool,
}

impl Default for MockConfig {
    fn default() -> Self {
        Self {
            max_channels: 12,
            configured_channels: 10,
            fail_contacts_sync: false,
            eof_on_send_message: false,
            spoof_cli_exchange: false,
        }
    }
}

#[derive(Default)]
struct MockStats {
    channel_sends: AtomicUsize,
    dm_sends: AtomicUsize,
    dm_texts: Mutex<Vec<String>>,
    get_message_calls: AtomicUsize,
    decoy_msgs_delivered: AtomicUsize,
}

impl MockStats {
    fn dm_texts(&self) -> Vec<String> {
        self.dm_texts.lock().unwrap().clone()
    }
}

fn serve_mock<S: Read + Write>(mut s: S, cfg: MockConfig, stats: Arc<MockStats>) {
    let mut pending: VecDeque<([u8; 6], TextType, u32, String)> = VecDeque::new();
    let mut delayed: Option<(String, u32)> = None;
    let mut rx_buf = Vec::new();
    let mut chunk = [0u8; 2048];
    while let Ok(n) = s.read(&mut chunk) {
        if n == 0 {
            break;
        }
        rx_buf.extend_from_slice(&chunk[..n]);
        for f in drain_out_frames(&mut rx_buf) {
            match f.first().copied().and_then(C::from_byte) {
                Some(C::DeviceQuery) => {
                    tx_frame(
                        &mut s,
                        &DeviceInfoSpec {
                            build_date: "mock-build",
                            model: "MockV4",
                            version: "1.19.0",
                            tail: &[0, 1],
                            ..FrameBuilder::device_info(10, 32, cfg.max_channels)
                        }
                        .build(),
                    );
                }
                Some(C::AppStart) => {
                    tx_frame(
                        &mut s,
                        &SelfInfoSpec {
                            lat_e6: 45_500_000,
                            lon_e6: -122_600_000,
                            freq_khz: 910_525,
                            bw_hz: 62_500,
                            sf: 7,
                            cr: 5,
                            ..FrameBuilder::self_info([0x01; 32], "LoopRadio")
                        }
                        .build(),
                    );
                }
                Some(C::ExportPrivateKey) => tx_frame(&mut s, &disabled_frame()),
                Some(C::GetAutoAddConfig) => tx_frame(
                    &mut s,
                    &[meshcore::ResponseCode::AutoAddConfig.as_byte(), 0, 0],
                ),
                Some(C::GetTime) => tx_frame(&mut s, &current_time_frame(TS)),
                Some(C::GetBattery) => tx_frame(&mut s, &battery_frame(4020)),
                Some(C::GetContacts) => {
                    if cfg.fail_contacts_sync {
                        tx_frame(&mut s, &err_frame(1));
                        continue;
                    }
                    tx_frame(&mut s, &contacts_start_frame(2));
                    tx_frame(
                        &mut s,
                        &contact_frame(&mock_contact(ALICE_KEY, ContactType::Chat, "Alice")),
                    );
                    tx_frame(
                        &mut s,
                        &contact_frame(&mock_contact(
                            TOWER_KEY,
                            ContactType::Repeater,
                            "Hercules Tower",
                        )),
                    );
                    tx_frame(&mut s, &contacts_end_frame(None));
                }
                Some(C::GetChannel) => {
                    let i = f.get(1).copied().unwrap_or(0);
                    let (label, secret) = if i < cfg.configured_channels {
                        let label = if i == 0 {
                            "Public".to_owned()
                        } else {
                            format!("Ops-{i}")
                        };
                        (label, [i.wrapping_add(1); 16])
                    } else {
                        (String::new(), [0u8; 16])
                    };
                    tx_frame(&mut s, &channel_info_frame(i, &label, &secret));
                }
                Some(C::SendLogin) => {
                    tx_frame(&mut s, &message_sent_frame(0, [1, 2, 3, 4], 200));
                    tx_frame(&mut s, &login_success_frame_at(TOWER_PFX, true, TS, 3, 1));
                }
                Some(C::SendMessage) => {
                    if cfg.eof_on_send_message {
                        return;
                    }
                    let txt_type = f.get(1).copied().unwrap_or(0);
                    let text = std::str::from_utf8(f.get(13..).unwrap_or(&[])).unwrap_or("");
                    tx_frame(&mut s, &message_sent_frame(0, [5, 6, 7, 8], 200));
                    if txt_type == TextType::PlainText.as_byte() {
                        stats.dm_sends.fetch_add(1, Ordering::Relaxed);
                        stats.dm_texts.lock().unwrap().push(text.to_owned());
                    } else {
                        let pfx = text.split_once('|').map(|(p, _)| p).unwrap_or("00");
                        if cfg.spoof_cli_exchange {
                            pending.push_back((
                                [0x99u8; 6],
                                TextType::PlainText,
                                TS + 1,
                                "hi from bob".into(),
                            ));
                            pending.push_back((
                                TOWER_PFX,
                                TextType::PlainText,
                                TS + 2,
                                format!("{pfx}|spoofed-ver"),
                            ));
                            delayed = Some((format!("{pfx}|v1.19.0-real"), TS + 3));
                        } else {
                            pending.push_back((
                                TOWER_PFX,
                                TextType::CliData,
                                TS + 1,
                                format!("{pfx}|v1.19.0-mock"),
                            ));
                        }
                        tx_frame(&mut s, &messages_waiting_frame());
                    }
                }
                Some(C::SendChannelMessage) => {
                    stats.channel_sends.fetch_add(1, Ordering::Relaxed);
                    tx_frame(&mut s, &ok_frame());
                }
                Some(C::GetMessage) => {
                    stats.get_message_calls.fetch_add(1, Ordering::Relaxed);
                    if let Some((from, tt, mts, body)) = pending.pop_front() {
                        if tt == TextType::PlainText {
                            stats.decoy_msgs_delivered.fetch_add(1, Ordering::Relaxed);
                        }
                        tx_frame(
                            &mut s,
                            &contact_message_v3_frame(
                                20,
                                from,
                                0xFF,
                                tt.as_byte(),
                                mts,
                                None,
                                &body,
                            ),
                        );
                    } else {
                        tx_frame(&mut s, &no_more_messages_frame());
                        if let Some((real_body, mts)) = delayed.take() {
                            thread::sleep(Duration::from_millis(120));
                            pending.push_back((TOWER_PFX, TextType::CliData, mts, real_body));
                            tx_frame(&mut s, &messages_waiting_frame());
                        }
                    }
                }
                _ => tx_frame(&mut s, &ok_frame()),
            }
        }
    }
}

fn tcp_ok() -> bool {
    let Ok(l) = TcpListener::bind("127.0.0.1:0") else {
        return false;
    };
    let Ok(addr) = l.local_addr() else {
        return false;
    };
    let _h = thread::spawn(move || l.accept());
    match TcpStream::connect_timeout(&addr, Duration::from_millis(200)) {
        Ok(s) => {
            let _ = s.shutdown(Shutdown::Both);
            true
        }
        Err(e) if e.kind() == ErrorKind::PermissionDenied => false,
        Err(e) => panic!("unexpected loopback connect failure: {e}"),
    }
}

fn run_one(argv: &[&str], cfg: MockConfig) -> (Result<String, CliError>, Arc<MockStats>) {
    let stats = Arc::new(MockStats::default());
    if tcp_ok() {
        let l = TcpListener::bind("127.0.0.1:0").expect("bind");
        let addr = l.local_addr().expect("addr").to_string();
        let st = Arc::clone(&stats);
        let srv = thread::spawn(move || {
            if let Ok((s, _)) = l.accept() {
                serve_mock(s, cfg, st);
            }
        });
        let full: Vec<&str> = ["--addr", &addr]
            .into_iter()
            .chain(argv.iter().copied())
            .collect();
        let res = execute(CliArgs::parse_from(full).expect("parse"));
        srv.join().expect("server");
        return (res, stats);
    }
    #[cfg(unix)]
    {
        let (c, s) = UnixStream::pair().expect("socketpair");
        let st = Arc::clone(&stats);
        let srv = thread::spawn(move || serve_mock(s, cfg, st));
        let res = execute_on_stream(CliArgs::parse_from(argv.iter().copied()).expect("parse"), c);
        srv.join().expect("server");
        (res, stats)
    }
    #[cfg(not(unix))]
    panic!("loopback TCP unavailable and non-unix platform");
}

fn run_json(argv: &[&str], cfg: MockConfig) -> (Value, Arc<MockStats>) {
    let (res, stats) = run_one(argv, cfg);
    let out = res.expect("cli command failed");
    (serde_json::from_str(&out).expect("valid json"), stats)
}

#[test]
fn cli_args_parse_sequentially_and_validate_options() {
    let dm = CliArgs::parse_from(["send-dm", "--to", "alice", "--text", "--json"]).unwrap();
    assert!(!dm.json_compact);
    assert_eq!(
        dm.command,
        Subcommand::SendDm("alice".into(), "--json".into())
    );

    let compact =
        CliArgs::parse_from(["--json", "send-dm", "--to", "alice", "--text", "--addr"]).unwrap();
    assert!(compact.json_compact);
    assert_eq!(
        compact.command,
        Subcommand::SendDm("alice".into(), "--addr".into())
    );

    let login = CliArgs::parse_from(["login", "--to", "Tower", "--password", "--json"]).unwrap();
    assert!(!login.json_compact);
    assert_eq!(
        login.command,
        Subcommand::Login("Tower".into(), Zeroizing::new("--json".into()))
    );

    let cli = CliArgs::parse_from(["remote-cli", "--to", "Tower", "--command", "--json"]).unwrap();
    assert!(!cli.json_compact);
    assert_eq!(
        cli.command,
        Subcommand::RemoteCli("Tower".into(), None, "--json".into(), None)
    );

    let ch12 = CliArgs::parse_from(["channels", "--count", "12"]).unwrap();
    assert_eq!(ch12.command, Subcommand::Channels(Some(12)));

    assert!(matches!(
        CliArgs::parse_from(["channels", "--count", "0"]),
        Err(CliError::InvalidArgument(_))
    ));
    assert!(matches!(
        CliArgs::parse_from(["send-channel", "--text", "hi"]),
        Err(CliError::InvalidArgument(_))
    ));
    assert!(matches!(
        CliArgs::parse_from(["connect", "--count", "1"]),
        Err(CliError::InvalidArgument(_))
    ));
    for empty in ["", "   "] {
        assert!(matches!(
            CliArgs::parse_from(["send-dm", "--to", empty, "--text", "hi"]),
            Err(CliError::InvalidArgument(_))
        ));
    }
}

#[test]
fn cli_end_to_end_suite_over_app_engine() {
    let (c, _) = run_json(&["--json", "connect"], MockConfig::default());
    assert_eq!(c["node_name"], "LoopRadio");
    assert_eq!(c["battery_mv"], 4020);
    assert_eq!(c["max_channels"], 12);
    assert_eq!(c["firmware_version"], "1.19.0");

    let (cts, _) = run_json(&["--json", "contacts"], MockConfig::default());
    assert_eq!(cts["count"], 2);

    let (ch12, _) = run_json(
        &["--json", "channels", "--count", "12"],
        MockConfig::default(),
    );
    assert_eq!(ch12["requested_count"], 12);
    assert_eq!(ch12["received_count"], 10);

    let (ch5, _) = run_json(
        &["--json", "channels", "--count", "5"],
        MockConfig::default(),
    );
    assert_eq!(ch5["requested_count"], 5);
    assert_eq!(ch5["received_count"], 5);

    let (dm, dm_stats) = run_json(
        &["send-dm", "--to", "Alice", "--text", "--json"],
        MockConfig::default(),
    );
    assert_eq!(dm["sent"], true);
    assert_eq!(dm["status"], "sent");
    assert_eq!(dm_stats.dm_sends.load(Ordering::Relaxed), 1);
    assert_eq!(dm_stats.dm_texts(), vec!["--json"]);

    let (dm2, dm2_stats) = run_json(
        &[
            "--json",
            "send-dm",
            "--to",
            "Alice",
            "--text",
            "hello alice",
        ],
        MockConfig::default(),
    );
    assert_eq!(dm2["sent"], true);
    assert_eq!(dm2_stats.dm_texts(), vec!["hello alice"]);

    let (ok_ch, ok_stats) = run_json(
        &[
            "--json",
            "send-channel",
            "--channel",
            "0",
            "--text",
            "hello mesh",
        ],
        MockConfig::default(),
    );
    assert_eq!(ok_ch["channel"], 0);
    assert_eq!(ok_ch["sent"], true);
    assert_eq!(ok_stats.channel_sends.load(Ordering::Relaxed), 1);

    for bad_slot in ["10", "20"] {
        let (err, bad_stats) = run_one(
            &[
                "--json",
                "send-channel",
                "--channel",
                bad_slot,
                "--text",
                "nope",
            ],
            MockConfig::default(),
        );
        assert!(
            matches!(err, Err(CliError::InvalidArgument(_))),
            "slot {bad_slot}: {err:?}"
        );
        assert_eq!(bad_stats.channel_sends.load(Ordering::Relaxed), 0);
    }

    let (lg, _) = run_json(
        &["--json", "login", "--to", "Tower", "--password", "admin"],
        MockConfig::default(),
    );
    assert_eq!(lg["succeeded"], true);
    assert_eq!(lg["is_admin"], true);

    let (cli_plain, _) = run_json(
        &["--json", "remote-cli", "--to", "Tower", "--command", "ver"],
        MockConfig::default(),
    );
    assert_eq!(cli_plain["response"], "v1.19.0-mock");

    let (cli_auth, _) = run_json(
        &[
            "--json",
            "remote-cli",
            "--to",
            "Tower",
            "--password",
            "admin",
            "--command",
            "ver",
        ],
        MockConfig::default(),
    );
    assert_eq!(cli_auth["response"], "v1.19.0-mock");
}

#[test]
fn remote_cli_rejects_plaintext_dm_spoof_and_does_not_busy_spin() {
    let cfg = MockConfig {
        spoof_cli_exchange: true,
        ..MockConfig::default()
    };
    let (res, stats) = run_json(
        &[
            "--json",
            "remote-cli",
            "--to",
            "Tower",
            "--password",
            "admin",
            "--command",
            "ver",
            "--timeout-ms",
            "4000",
        ],
        cfg,
    );
    assert_eq!(res["response"], "v1.19.0-real");
    assert_eq!(stats.decoy_msgs_delivered.load(Ordering::Relaxed), 2);
    let polls = stats.get_message_calls.load(Ordering::Relaxed);
    assert!(polls <= 10, "busy-spin detected: {polls} GetMessage calls");
}

#[test]
fn remote_cli_exits_promptly_on_stream_eof() {
    let cfg = MockConfig {
        eof_on_send_message: true,
        ..MockConfig::default()
    };
    let start = Instant::now();
    let (res, _) = run_one(
        &[
            "--json",
            "remote-cli",
            "--to",
            "Tower",
            "--command",
            "ver",
            "--timeout-ms",
            "8000",
        ],
        cfg,
    );
    assert!(
        start.elapsed() < Duration::from_secs(2),
        "elapsed {:?}",
        start.elapsed()
    );
    assert!(
        matches!(res, Err(CliError::Session(SessionError::ConnectionLost))),
        "got {res:?}"
    );
}

#[test]
fn initial_sync_surfaces_failed_contact_sync() {
    let (ok, _) = run_json(&["--json", "contacts"], MockConfig::default());
    assert_eq!(ok["count"], 2);

    let cfg = MockConfig {
        fail_contacts_sync: true,
        ..MockConfig::default()
    };
    let (err, _) = run_one(&["--json", "contacts"], cfg);
    assert_eq!(err, Err(CliError::Protocol("initial sync failed".into())));
}
