#![allow(dead_code)]

use meshcore::{MeshContact, ResponseCode};

fn push_padded(d: &mut Vec<u8>, s: &str, len: usize) {
    let b = s.as_bytes();
    let take = b.len().min(len);
    d.extend_from_slice(&b[..take]);
    d.resize(d.len() + len - take, 0);
}

fn join(parts: &[&[u8]]) -> Vec<u8> {
    parts.concat()
}

pub struct FrameBuilder;

pub struct DeviceInfoSpec<'a> {
    pub fw: u8,
    pub max_contacts: u16,
    pub max_channels: u8,
    pub ble_pin: u32,
    pub build_date: &'a str,
    pub model: &'a str,
    pub version: &'a str,
    pub tail: &'a [u8],
}

impl<'a> DeviceInfoSpec<'a> {
    pub fn build(self) -> Vec<u8> {
        let half = u8::try_from((self.max_contacts / 2).min(255)).unwrap_or(255);
        let mut d = join(&[
            &[
                ResponseCode::DeviceInfo.as_byte(),
                self.fw,
                half,
                self.max_channels,
            ],
            &self.ble_pin.to_le_bytes(),
        ]);
        for (s, n) in [(self.build_date, 12), (self.model, 40), (self.version, 20)] {
            push_padded(&mut d, s, n);
        }
        d.extend_from_slice(self.tail);
        d
    }
}

pub struct SelfInfoSpec<'a> {
    pub public_key: [u8; 32],
    pub name: &'a str,
    pub lat_e6: i32,
    pub lon_e6: i32,
    pub freq_khz: u32,
    pub bw_hz: u32,
    pub sf: u8,
    pub cr: u8,
}

impl<'a> SelfInfoSpec<'a> {
    pub fn build(self) -> Vec<u8> {
        join(&[
            &[ResponseCode::SelfInfo.as_byte(), 0x01, 20, 22],
            &self.public_key,
            &self.lat_e6.to_le_bytes(),
            &self.lon_e6.to_le_bytes(),
            &[0; 4],
            &self.freq_khz.to_le_bytes(),
            &self.bw_hz.to_le_bytes(),
            &[self.sf, self.cr],
            self.name.as_bytes(),
        ])
    }
}

impl FrameBuilder {
    pub fn device_info(fw: u8, max_contacts: u16, max_channels: u8) -> DeviceInfoSpec<'static> {
        DeviceInfoSpec {
            fw,
            max_contacts,
            max_channels,
            ble_pin: 123_456,
            build_date: "2026-01-01",
            model: "TestRadio",
            version: "1.11.0",
            tail: &[],
        }
    }

    pub fn self_info(public_key: [u8; 32], name: &str) -> SelfInfoSpec<'_> {
        SelfInfoSpec {
            public_key,
            name,
            lat_e6: 0,
            lon_e6: 0,
            freq_khz: 915_000,
            bw_hz: 250_000,
            sf: 10,
            cr: 5,
        }
    }
}

pub fn self_info_frame(pk: [u8; 32], name: &str) -> Vec<u8> {
    FrameBuilder::self_info(pk, name).build()
}
pub fn device_info_frame(fw: u8, max_contacts: u16, max_channels: u8) -> Vec<u8> {
    FrameBuilder::device_info(fw, max_contacts, max_channels).build()
}
pub fn device_info_frame_with_model(fw: u8, mc: u16, mch: u8, model: &str) -> Vec<u8> {
    DeviceInfoSpec {
        model,
        ..FrameBuilder::device_info(fw, mc, mch)
    }
    .build()
}
pub fn contacts_start_frame(n: u32) -> Vec<u8> {
    join(&[&[ResponseCode::ContactStart.as_byte()], &n.to_le_bytes()])
}
pub fn contact_frame(c: &MeshContact) -> Vec<u8> {
    let mut d = join(&[
        &[ResponseCode::Contact.as_byte()],
        &c.public_key,
        &[
            c.contact_type.as_byte(),
            c.flags.0,
            c.out_path.encoded_len(),
        ],
    ]);
    let pb = c.out_path.bytes();
    let take = pb.len().min(64);
    d.extend_from_slice(&pb[..take]);
    d.resize(d.len() + 64 - take, 0);
    push_padded(&mut d, &c.advertised_name, 32);
    for v in [
        c.last_advertisement_secs,
        c.latitude_e6 as u32,
        c.longitude_e6 as u32,
        c.last_modified_secs,
    ] {
        d.extend_from_slice(&v.to_le_bytes());
    }
    d
}
pub fn contacts_end_frame(ts: Option<u32>) -> Vec<u8> {
    let code = ResponseCode::ContactEnd.as_byte();
    ts.map_or_else(|| vec![code], |t| join(&[&[code], &t.to_le_bytes()]))
}
pub fn channel_info_frame(index: u8, name: &str, secret: &[u8; 16]) -> Vec<u8> {
    let mut d = vec![ResponseCode::ChannelInfo.as_byte(), index];
    push_padded(&mut d, name, 32);
    d.extend_from_slice(secret);
    d
}
pub fn no_more_messages_frame() -> Vec<u8> {
    vec![ResponseCode::NoMoreMessages.as_byte()]
}
pub fn messages_waiting_frame() -> Vec<u8> {
    vec![ResponseCode::MessagesWaiting.as_byte()]
}
pub fn ok_frame() -> Vec<u8> {
    vec![ResponseCode::Ok.as_byte()]
}
pub fn err_frame(code: u8) -> Vec<u8> {
    vec![ResponseCode::Error.as_byte(), code]
}
pub fn disabled_frame() -> Vec<u8> {
    vec![ResponseCode::Disabled.as_byte()]
}
pub fn current_time_frame(ts: u32) -> Vec<u8> {
    join(&[&[ResponseCode::CurrentTime.as_byte()], &ts.to_le_bytes()])
}
pub fn battery_frame(mv: u16) -> Vec<u8> {
    join(&[&[ResponseCode::Battery.as_byte()], &mv.to_le_bytes()])
}
pub fn contact_message_frame(
    p: [u8; 6],
    pl: u8,
    tt: u8,
    ts: u32,
    sig: Option<[u8; 4]>,
    txt: &str,
) -> Vec<u8> {
    let mut d = join(&[
        &[ResponseCode::ContactMessageReceived.as_byte()],
        &p,
        &[pl, tt],
        &ts.to_le_bytes(),
    ]);
    if let Some(s) = sig {
        d.extend_from_slice(&s);
    }
    d.extend_from_slice(txt.as_bytes());
    d
}
pub fn contact_message_v3_frame(
    snr: i8,
    p: [u8; 6],
    pl: u8,
    tt: u8,
    ts: u32,
    sig: Option<[u8; 4]>,
    txt: &str,
) -> Vec<u8> {
    let mut d = join(&[
        &[
            ResponseCode::ContactMessageReceivedV3.as_byte(),
            snr.to_ne_bytes()[0],
            0,
            0,
        ],
        &p,
        &[pl, tt],
        &ts.to_le_bytes(),
    ]);
    if let Some(s) = sig {
        d.extend_from_slice(&s);
    }
    d.extend_from_slice(txt.as_bytes());
    d
}
pub fn channel_message_frame(ch: u8, pl: u8, tt: u8, ts: u32, txt: &str) -> Vec<u8> {
    join(&[
        &[ResponseCode::ChannelMessageReceived.as_byte(), ch, pl, tt],
        &ts.to_le_bytes(),
        txt.as_bytes(),
    ])
}
pub fn channel_data_frame(snr: i8, ch: u8, pl: u8, dt: u16, data: &[u8]) -> Vec<u8> {
    let len = [u8::try_from(data.len()).unwrap_or(255)];
    join(&[
        &[
            ResponseCode::ChannelDataReceived.as_byte(),
            snr.to_ne_bytes()[0],
            0,
            0,
            ch,
            pl,
        ],
        &dt.to_le_bytes(),
        &len,
        data,
    ])
}
pub fn advert_frame(pk: [u8; 32]) -> Vec<u8> {
    join(&[&[ResponseCode::Advertisement.as_byte()], &pk])
}
pub fn private_key_frame(k: [u8; 64]) -> Vec<u8> {
    join(&[&[ResponseCode::PrivateKey.as_byte()], &k])
}
pub fn rx_log_frame(snr: i8, rssi: i8, raw: &[u8]) -> Vec<u8> {
    join(&[
        &[
            ResponseCode::LogData.as_byte(),
            snr.to_ne_bytes()[0],
            rssi.to_ne_bytes()[0],
        ],
        raw,
    ])
}
pub fn message_sent_frame(r: u8, ack: [u8; 4], to: u32) -> Vec<u8> {
    join(&[
        &[ResponseCode::MessageSent.as_byte(), r],
        &ack,
        &to.to_le_bytes(),
    ])
}
pub fn ack_frame(code: [u8; 4], rtt_ms: Option<u32>) -> Vec<u8> {
    let mut d = join(&[&[ResponseCode::Ack.as_byte()], &code]);
    if let Some(rtt) = rtt_ms {
        d.extend_from_slice(&rtt.to_le_bytes());
    }
    d
}
pub fn status_payload_bytes(battery_mv: u16, uptime: u32, rx_airtime: u32) -> Vec<u8> {
    let mut d = Vec::with_capacity(56);
    for v in [battery_mv, 2, (-115i16) as u16, (-78i16) as u16] {
        d.extend_from_slice(&v.to_le_bytes());
    }
    for v in [100u32, 80, 50, uptime, 20, 60, 30, 70] {
        d.extend_from_slice(&v.to_le_bytes());
    }
    for v in [0u16, 24, 1, 2] {
        d.extend_from_slice(&v.to_le_bytes());
    }
    d.extend_from_slice(&rx_airtime.to_le_bytes());
    d.extend_from_slice(&0u32.to_le_bytes());
    d
}
pub fn login_success_frame_at(
    p6: [u8; 6],
    is_admin: bool,
    ts: u32,
    acl_perm: u8,
    fw_level: u8,
) -> Vec<u8> {
    join(&[
        &[ResponseCode::LoginSuccess.as_byte(), u8::from(is_admin)],
        &p6,
        &ts.to_le_bytes(),
        &[acl_perm, fw_level],
    ])
}
pub fn login_success_frame(p6: [u8; 6], is_admin: bool, acl_perm: u8, fw_level: u8) -> Vec<u8> {
    login_success_frame_at(p6, is_admin, 1_700_000_050, acl_perm, fw_level)
}
