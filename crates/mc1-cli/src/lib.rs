#![forbid(unsafe_code)]

use mc1_app::{EngineConnectionState as Conn, EngineEffect as Eff, EngineInput as In, *};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId, UnixSeconds};
use mc1_store::{backup::dto::*, codec::uuid_v4::new_uuid_v4, db::*};
use meshcore::{encode_hex_lower as hex, *};
use serde_json::{Value, json, to_string, to_string_pretty};
use std::io::{self, ErrorKind::*, Read, Write};
#[cfg(unix)]
use std::os::unix::net::UnixStream;
use std::sync::{Arc, atomic::*};
use std::{collections::*, net::*, time::*};
use zeroize::Zeroizing;

static DIR_SEQ: AtomicU64 = AtomicU64::new(1);
type Res<T> = Result<T, CliError>;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CliError {
    Io(String),
    Session(SessionError),
    Op(OpError),
    InvalidArgument(String),
    Protocol(String),
}
impl std::fmt::Display for CliError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Io(m) => write!(f, "transport error: {m}"),
            Self::Session(e) => write!(f, "session error: {e}"),
            Self::Op(e) => write!(f, "operation error: {e}"),
            Self::InvalidArgument(m) => write!(f, "invalid argument: {m}"),
            Self::Protocol(m) => write!(f, "protocol error: {m}"),
        }
    }
}
impl std::error::Error for CliError {}
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Subcommand {
    Connect,
    Contacts,
    Channels(Option<u8>),
    SendDm(String, String),
    SendChannel(u8, String),
    Login(String, Zeroizing<String>),
    RemoteCli(String, Option<Zeroizing<String>>, String, Option<u64>),
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CliArgs {
    pub addr: SocketAddr,
    pub json_compact: bool,
    pub command: Subcommand,
}
fn inv(m: impl Into<String>) -> CliError {
    CliError::InvalidArgument(m.into())
}
fn proto(e: impl std::fmt::Display) -> CliError {
    CliError::Protocol(e.to_string())
}
fn io_e(e: io::Error) -> CliError {
    CliError::Io(e.to_string())
}
fn num<T: std::str::FromStr>(v: &mut BTreeMap<String, String>, k: &str) -> Res<Option<T>> {
    v.remove(k)
        .map(|s| s.parse().map_err(|_| inv(format!("invalid {k}: {s}"))))
        .transpose()
}
macro_rules! req {
    ($v:expr, $k:literal) => {
        $v.remove($k).ok_or_else(|| inv(concat!("missing ", $k)))?
    };
}
macro_rules! step_wait {
    ($h:expr, $v:ident { $($f:tt)* } => $($arm:tt)*) => { $h.run(In::$v { $($f)* }, |e| match e { $($arm)* _ => None }) };
}
impl CliArgs {
    pub fn parse_from<I: IntoIterator<Item = S>, S: Into<String>>(iter: I) -> Res<Self> {
        use Subcommand as S;
        let mut it = iter.into_iter().map(Into::into);
        let (mut addr, mut json_compact) = (SocketAddr::from(([127, 0, 0, 1], 5000)), false);
        let (mut sub, mut v, mut pw) = (None, BTreeMap::new(), None);
        const OPTS: &str = "--count --to --text --channel --password --command --timeout-ms";
        while let Some(tok) = it.next() {
            match tok.as_str() {
                "--json" => json_compact = true,
                "--addr" => {
                    let s = it.next().ok_or_else(|| inv("--addr needs value"))?;
                    addr = s.parse().map_err(|_| inv(format!("invalid --addr: {s}")))?;
                }
                s if sub.is_none() && !s.starts_with('-') => sub = Some(tok),
                f if sub.is_some() && OPTS.split(' ').any(|x| x == f) => {
                    let val = it.next().ok_or_else(|| inv(format!("{f} needs value")))?;
                    match f {
                        "--password" => pw = Some(Zeroizing::new(val)),
                        _ => _ = v.insert(tok, val),
                    }
                }
                _ => return Err(inv(format!("unknown flag: {tok}"))),
            }
        }
        let sub = sub.ok_or_else(|| inv("missing subcommand"))?;
        let mp = || inv("missing --password");
        let req_to = |v: &mut BTreeMap<String, String>| -> Res<String> {
            let t = req!(v, "--to");
            if t.trim().is_empty() {
                return Err(inv("--to must not be empty"));
            }
            Ok(t)
        };
        let command = match sub.as_str() {
            "connect" => S::Connect,
            "contacts" => S::Contacts,
            "channels" => match num(&mut v, "--count")? {
                Some(0) => return Err(inv("--count must be >= 1")),
                c => S::Channels(c),
            },
            "send-dm" => S::SendDm(req_to(&mut v)?, req!(v, "--text")),
            "send-channel" => {
                let ch = num(&mut v, "--channel")?.ok_or_else(|| inv("missing --channel"))?;
                S::SendChannel(ch, req!(v, "--text"))
            }
            "login" => S::Login(req_to(&mut v)?, pw.take().ok_or_else(mp)?),
            "remote-cli" => {
                let ms = num(&mut v, "--timeout-ms")?;
                S::RemoteCli(req_to(&mut v)?, pw.take(), req!(v, "--command"), ms)
            }
            o => return Err(inv(format!("unknown subcommand: {o}"))),
        };
        if !v.is_empty() || pw.is_some() {
            return Err(inv("unexpected flag"));
        }
        Ok(Self {
            addr,
            json_compact,
            command,
        })
    }
}

pub trait CliStream: Read + Write {
    fn set_read_timeout(&self, t: Option<Duration>) -> io::Result<()>;
}
impl CliStream for TcpStream {
    fn set_read_timeout(&self, t: Option<Duration>) -> io::Result<()> {
        Self::set_read_timeout(self, t)
    }
}
#[cfg(unix)]
impl CliStream for UnixStream {
    fn set_read_timeout(&self, t: Option<Duration>) -> io::Result<()> {
        Self::set_read_timeout(self, t)
    }
}

struct Host<S>(AppEngine, S, StreamFramer, Instant, VecDeque<In>);
impl<S: CliStream> Host<S> {
    fn clk(&self) -> EngineClock {
        let monotonic = MonotonicMillis(self.3.elapsed().as_millis() as u64);
        let unix = UnixSeconds(UNIX_EPOCH.elapsed().unwrap_or_default().as_secs() as u32);
        EngineClock { monotonic, unix }
    }
    fn run<T>(&mut self, inp: In, mut on: impl FnMut(&Eff) -> Option<Res<T>>) -> Res<T> {
        use SessionError::ConnectionLost as Lost;
        self.4.push_back(inp);
        let mut buf = [0u8; 1024];
        loop {
            while let Some(next) = self.4.pop_front() {
                let mut hit = None;
                for eff in self.0.step(next, self.clk()).map_err(proto)? {
                    if let Eff::Transport(mc1_app::TransportDirective::SendFrame {
                        generation,
                        write_id,
                        bytes,
                    }) = &eff
                    {
                        let f = encode_outbound_frame(bytes)
                            .map_err(|e| CliError::Session(e.into()))?;
                        self.1.write_all(&Zeroizing::new(f)).map_err(io_e)?;
                        let (generation, write_id, outcome) =
                            (*generation, *write_id, WriteOutcome::Acked);
                        self.4.push_back(In::WriteCompleted {
                            generation,
                            write_id,
                            outcome,
                        });
                    }
                    hit = hit.or_else(|| on(&eff));
                }
                if let Some(done) = hit {
                    return done;
                }
            }
            let generation = self.0.active().ok_or(CliError::Session(Lost))?.generation();
            let (now, dl) = (self.clk().monotonic, self.0.next_deadline());
            if dl.is_some_and(|d| d <= now) {
                self.4.push_back(In::Tick);
                continue;
            }
            // Clamp >= 1 ms for macOS; ignore post-EOF InvalidInput so read drains cleanly.
            let ms = dl.map_or(200, |d| d.0.saturating_sub(now.0).max(1));
            if let Err(e) = self.1.set_read_timeout(Some(Duration::from_millis(ms)))
                && e.kind() != InvalidInput
            {
                return Err(io_e(e));
            }
            match self.1.read(&mut buf) {
                Ok(0) => return Err(CliError::Session(Lost)),
                Ok(n) => {
                    for bytes in self.2.decode_chunk(&buf[..n]) {
                        self.4.push_back(In::InboundFrame { generation, bytes });
                    }
                }
                Err(e) if matches!(e.kind(), WouldBlock | TimedOut | Interrupted) => {
                    self.4.push_back(In::Tick)
                }
                Err(e) => return Err(io_e(e)),
            }
        }
    }
    fn login(&mut self, c: &ContactDto, pw: &str, admin: bool) -> Res<RemoteLoginOutcome> {
        let pk = <[u8; 32]>::try_from(c.public_key.as_slice()).map_err(|_| proto("bad key"))?;
        step_wait!(self, LoginRemoteNode { op_id: RemoteOpId(1), public_key: PublicKey(pk), role: c.node_type.as_byte(), name: c.name.clone(), password: LoginPasswordSource::Explicit(SecretString::new(pw)), password_persistence: LoginPasswordPersistence::PreserveStored, require_admin: admin, priority: MeshRequestPriority::Interactive, use_flood_override: false } =>
            Eff::Op(mc1_app::OpCompletion::RemoteLoginCompleted { op_id: RemoteOpId(1), result, .. }) => Some(result.clone().map_err(CliError::Op)),
        )
    }
}

pub fn execute(args: CliArgs) -> Res<String> {
    let s = TcpStream::connect_timeout(&args.addr, Duration::from_secs(5)).map_err(io_e)?;
    s.set_nodelay(true).map_err(io_e)?;
    execute_on_stream(args, s)
}
pub fn execute_on_stream<S: CliStream>(args: CliArgs, s: S) -> Res<String> {
    let seq = DIR_SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("mc1-cli-{}-{seq}", std::process::id()));
    std::fs::create_dir_all(&dir).map_err(io_e)?;
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(&dir)).map_err(proto)?);
    let eng = AppEngine::new(Arc::clone(&store));
    let mut h = Host(eng, s, StreamFramer::new(), Instant::now(), VecDeque::new());
    let res = dispatch(&mut h, &store, &args);
    drop((h, store));
    let _ = std::fs::remove_dir_all(&dir);
    [to_string_pretty, to_string][usize::from(args.json_compact)](&res?).map_err(proto)
}
fn dispatch<S: CliStream>(h: &mut Host<S>, st: &SqliteStore, args: &CliArgs) -> Res<Value> {
    use Subcommand as S;
    let rid = step_wait!(h, TransportConnected { endpoint: None, utc_offset_secs: None } =>
        Eff::Push(mc1_app::PushEvent::SyncCompleted { result, .. }) if !result.is_connection_usable() => Some(Err(proto("initial sync failed"))),
        Eff::Push(mc1_app::PushEvent::ConnectionStateChanged(Conn::Ready { radio_id, .. })) => Some(Ok(*radio_id)),
    )?;
    let dev = st.fetch_device_by_radio_id(rid.0).map_err(proto)?;
    let dev = dev.ok_or_else(|| proto("no device"))?;
    let pfx = |k: &[u8]| hex(k.get(..6).unwrap_or(&[]));
    Ok(match &args.command {
        S::Connect => {
            let mv = step_wait!(h, SimpleRadioCommand { op_id: RemoteOpId(1), op: SimpleRadioOp::GetBattery } =>
                Eff::Op(mc1_app::OpCompletion::RadioCommandCompleted { op_id: RemoteOpId(1), result }) => Some(match result {
                    Ok(RadioCommandOutput::Battery(b)) => Ok(b.level_mv),
                    Ok(_) => Err(proto("expected battery")),
                    Err(e) => Err(CliError::Op(e.clone())),
                }),
            )?;
            json!({ "node_name": dev.node_name, "public_key_hex": hex(&dev.public_key), "radio_freq_khz": dev.frequency, "radio_bw_hz": dev.bandwidth, "radio_sf": dev.spreading_factor, "radio_cr": dev.coding_rate, "tx_power": dev.tx_power, "firmware_version": dev.firmware_version_string, "firmware_build": dev.build_date, "model": dev.manufacturer_name, "max_contacts": dev.max_contacts, "max_channels": dev.max_channels, "path_hash_mode": dev.path_hash_mode, "battery_mv": mv })
        }
        S::Contacts => {
            let cs: Vec<Value> = st.fetch_contacts_without_avatars(rid.0).map_err(proto)?.iter().map(|c| {
                let k = match c.node_type {
                    ContactNodeType::Chat => "chat",
                    ContactNodeType::Repeater => "repeater",
                    ContactNodeType::Room => "room",
                    ContactNodeType::Sensor => "sensor",
                    ContactNodeType::Unknown(_) => "unknown",
                };
                json!({ "public_key_hex": hex(&c.public_key), "prefix_hex": pfx(&c.public_key), "contact_type": k, "out_path_length": c.out_path_length, "out_path_hex": hex(&c.out_path), "name": c.name })
            }).collect();
            json!({ "count": cs.len(), "contacts": cs })
        }
        S::Channels(count) => {
            let req = count.unwrap_or(dev.max_channels);
            let mut rows = st.fetch_channels(rid.0).map_err(proto)?;
            rows.retain(|ch| ch.slot_index.is_some_and(|idx| idx < req));
            rows.sort_by_key(|ch| ch.slot_index);
            let row = |c: &ChannelDto| json!({ "index": c.slot_index.unwrap_or(0), "name": c.name, "secret_len": c.secret.len() });
            let chs: Vec<_> = rows.iter().map(row).collect();
            json!({ "requested_count": usize::from(req), "received_count": chs.len(), "channels": chs })
        }
        S::SendDm(to, text) => {
            let (c, mid) = (resolve(st, rid, to)?, new_uuid_v4().map_err(proto)?);
            let code = step_wait!(h, EnqueueDirectMessage { message_id: mid, contact_id: c.id, text: text.clone(), text_type: TextType::PlainText.as_byte(), reply_to_id: None, is_resend: false, is_single_attempt: true } =>
                Eff::Push(mc1_app::PushEvent::MessageStatusResolved { message_id, status: MessageStatus::DmOutgoing(DmDeliveryStatus::Failed), .. }) if *message_id == mid => Some(Err(proto("send failed"))),
                Eff::Push(mc1_app::PushEvent::MessageStatusResolved { message_id, status: MessageStatus::DmOutgoing(s @ (DmDeliveryStatus::Sent | DmDeliveryStatus::Delivered)), .. }) if *message_id == mid => Some(Ok(*s)),
            )?;
            let status = ["sent", "delivered"][usize::from(code == DmDeliveryStatus::Delivered)];
            json!({ "to_prefix_hex": pfx(&c.public_key), "sent": true, "status": status })
        }
        S::SendChannel(ch, text) => {
            let channel = (*ch < dev.max_channels)
                .then(|| st.fetch_channel_by_index(rid.0, *ch).map_err(proto))
                .transpose()?
                .flatten()
                .ok_or_else(|| inv(format!("channel {ch} is out of range or unconfigured")))?;
            let mid = new_uuid_v4().map_err(proto)?;
            step_wait!(h, EnqueueChannelMessage { message_id: mid, channel_id: channel.id, text: text.clone(), text_type: TextType::PlainText.as_byte(), is_resend: false, force_group_text: false } =>
                Eff::Push(mc1_app::PushEvent::MessageStatusResolved { message_id, status: MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed), .. }) if *message_id == mid => Some(Err(proto("send failed"))),
                Eff::Push(mc1_app::PushEvent::MessageStatusResolved { message_id, status: MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent), .. }) if *message_id == mid => Some(Ok(())),
            )?;
            json!({ "channel": ch, "sent": true })
        }
        S::Login(to, pw) => {
            let c = resolve(st, rid, to)?;
            let fl = u8::from(c.outbound_route().is_flood());
            let o = h.login(&c, pw, false)?;
            json!({ "to_prefix_hex": pfx(&c.public_key), "succeeded": true, "is_admin": o.is_admin, "permissions": o.permission_level, "budget_ms": login_timeout_ms(fl, 0) })
        }
        S::RemoteCli(to, pw, cmd, timeout_ms) => {
            let c = resolve(st, rid, to)?;
            let body = if let Some(p) = pw {
                let target_id = h.login(&c, p, true)?.id;
                step_wait!(h, SendRemoteCliCommand { op_id: RemoteOpId(2), target_id, command: SecretString::new(cmd.as_str()), timeout_ms: *timeout_ms, accepts_any_response: false } =>
                    Eff::Op(mc1_app::OpCompletion::RemoteCliCompleted { op_id: RemoteOpId(2), result, .. }) => Some(result.clone().map_err(CliError::Op)),
                )?
            } else {
                step_wait!(h, SendContactCliCommand { op_id: RemoteOpId(2), contact_id: c.id, command: SecretString::new(cmd.as_str()), timeout_ms: *timeout_ms } =>
                    Eff::Op(mc1_app::OpCompletion::RemoteCliCompleted { op_id: RemoteOpId(2), result, .. }) => Some(result.clone().map_err(CliError::Op)),
                )?
            };
            json!({ "to_prefix_hex": pfx(&c.public_key), "command": cmd.trim_start_matches(' '), "response": body })
        }
    })
}
fn resolve(st: &SqliteStore, rid: RadioId, raw: &str) -> Res<ContactDto> {
    let cs = st.fetch_contacts_without_avatars(rid.0).map_err(proto)?;
    let (t, lo) = (raw.trim(), raw.trim().to_ascii_lowercase());
    if t.is_empty() {
        return Err(inv("target selector must not be empty"));
    }
    let f = |p: &dyn Fn(&ContactDto) -> bool| cs.iter().filter(|c| p(c)).collect::<Vec<_>>();
    let hex = (t.len() >= 12).then(|| decode_hex(t).ok()).flatten();
    let hex_m = hex.map_or(vec![], |p| f(&|c| c.public_key.starts_with(&p)));
    for (strict, m) in [
        (true, hex_m),
        (false, f(&|c| c.name.eq_ignore_ascii_case(t))),
        (true, f(&|c| c.name.to_ascii_lowercase().contains(&lo))),
    ] {
        match m.as_slice() {
            [c] => return Ok((*c).clone()),
            [_, _, ..] if strict => return Err(inv(format!("ambiguous target '{t}'"))),
            _ => {}
        }
    }
    Err(inv(format!("no contact matches '{t}'")))
}
