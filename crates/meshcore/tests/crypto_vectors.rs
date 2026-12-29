use aes::{
    Aes128,
    cipher::{Array, BlockCipherEncrypt, KeyInit},
};
use hmac::{Hmac, Mac};
use sha2::Sha256;

use meshcore::{
    ChannelPlaintext, ChannelSecret, CryptoError, DmPlaintext, ExpandedPrivateKey, TextType,
    X25519PublicKey, X25519SecretKey, calc_transport_code, calculate_packet_hash,
    channel_hash_bytes, decode_hex, decrypt_channel, decrypt_channel_plaintext, decrypt_dm,
    derive_scope_key, ed25519_public_to_x25519, encode_hex_lower, hashtag_channel_secret,
    x25519_diffie_hellman,
};
use serde_json::Value;

const FIRMWARE_TEST_CLIENT_PRV: [u8; 64] = [
    0x70, 0x65, 0xe1, 0x8f, 0xd9, 0xfa, 0xbb, 0x70, 0xc1, 0xed, 0x90, 0xdc, 0xa1, 0x99, 0x07, 0xde,
    0x69, 0x8c, 0x88, 0xb7, 0x09, 0xea, 0x14, 0x6e, 0xaf, 0xd9, 0x3d, 0x9b, 0x83, 0x0c, 0x7b, 0x60,
    0xc4, 0x68, 0x11, 0x93, 0xc7, 0x9b, 0xbc, 0x39, 0x94, 0x5b, 0xa8, 0x06, 0x41, 0x04, 0xbb, 0x61,
    0x8f, 0x8f, 0xd7, 0xa8, 0x4a, 0x0a, 0xf6, 0xf5, 0x70, 0x33, 0xd6, 0xe8, 0xdd, 0xcd, 0x64, 0x71,
];
const FIRMWARE_TEST_CLIENT_PUB: [u8; 32] = [
    0x1e, 0xc7, 0x71, 0x75, 0xb0, 0x91, 0x8e, 0xd2, 0x06, 0xf9, 0xae, 0x04, 0xec, 0x13, 0x6d, 0x6d,
    0x5d, 0x43, 0x15, 0xbb, 0x26, 0x30, 0x54, 0x27, 0xf6, 0x45, 0xb4, 0x92, 0xe9, 0x35, 0x0c, 0x10,
];

fn s<'a>(v: &'a Value, k: &str) -> &'a str {
    v[k].as_str().unwrap()
}
fn h(v: &Value, k: &str) -> Vec<u8> {
    decode_hex(s(v, k)).unwrap()
}
fn ha<const N: usize>(v: &Value, k: &str) -> [u8; N] {
    h(v, k).try_into().unwrap()
}
fn hex_arr<const N: usize>(raw: &str) -> [u8; N] {
    decode_hex(raw).unwrap().try_into().unwrap()
}

fn encrypt_mac_payload(secret: &[u8], ts: u32, flags_byte: u8, body: &[u8]) -> Vec<u8> {
    let mut pt = Vec::with_capacity(5 + body.len() + 16);
    pt.extend_from_slice(&ts.to_le_bytes());
    pt.push(flags_byte);
    pt.extend_from_slice(body);
    let rem = pt.len() % 16;
    if rem != 0 {
        pt.resize(pt.len() + (16 - rem), 0);
    }
    let cipher = Aes128::new(&Array::from(<[u8; 16]>::try_from(&secret[..16]).unwrap()));
    for chunk in pt.as_chunks_mut::<16>().0 {
        cipher.encrypt_block(chunk.into());
    }
    let mut mac = Hmac::<Sha256>::new_from_slice(secret).unwrap();
    mac.update(&pt);
    [&mac.finalize().into_bytes()[..2], pt.as_slice()].concat()
}

#[test]
fn protocol_vectors_channel_dm_and_transport_codes() {
    let root: Value = serde_json::from_str(include_str!(
        "../../../fixtures/protocol/protocol_vectors.json"
    ))
    .unwrap();
    for entry in root["channelCrypto"].as_array().unwrap() {
        let name = s(entry, "name");
        let secret = ChannelSecret::from_slice(&h(entry, "secretHex")).unwrap();
        let got = decrypt_channel(&h(entry, "payloadHex"), &secret);
        match s(entry, "status") {
            "success" => {
                let ChannelPlaintext {
                    timestamp_secs,
                    text,
                } = got.unwrap();
                assert_eq!(
                    (u64::from(timestamp_secs), text.as_str()),
                    (entry["timestamp"].as_u64().unwrap(), s(entry, "text")),
                    "{name}"
                );
            }
            "hmacFailed" => assert_eq!(got, Err(CryptoError::MacMismatch), "{name}"),
            "payloadTooShort" => assert_eq!(got, Err(CryptoError::PayloadTooShort), "{name}"),
            other => panic!("unexpected status {other}"),
        }
    }
    for entry in root["directMessageCrypto"].as_array().unwrap() {
        let name = s(entry, "name");
        let (my_priv, sender_pub) = (h(entry, "myPrivateKeyHex"), h(entry, "senderPublicKeyHex"));
        if my_priv.len() != 32 || sender_pub.len() != 32 {
            continue;
        }
        let got = decrypt_dm(
            &h(entry, "payloadHex"),
            &X25519SecretKey::from_bytes(my_priv.try_into().unwrap()),
            &X25519PublicKey(sender_pub.try_into().unwrap()),
        );
        match s(entry, "status") {
            "success" => {
                let DmPlaintext {
                    timestamp_secs,
                    text,
                    ..
                } = got.unwrap();
                assert_eq!(
                    (u64::from(timestamp_secs), text.as_str()),
                    (entry["timestamp"].as_u64().unwrap(), s(entry, "text")),
                    "{name}"
                );
            }
            "macMismatch" => assert_eq!(got, Err(CryptoError::MacMismatch), "{name}"),
            "invalidPayload" => assert_eq!(got, Err(CryptoError::PayloadTooShort), "{name}"),
            "keyError" => assert!(
                matches!(
                    got,
                    Err(CryptoError::InvalidPublicKey
                        | CryptoError::SmallOrderPoint
                        | CryptoError::NonContributorySharedSecret)
                ),
                "{name}"
            ),
            other => panic!("unexpected status {other}"),
        }
    }
    let rr = &root["regionResolver"];
    let sk = derive_scope_key("#seattle").unwrap();
    assert_eq!(sk, derive_scope_key("seattle").unwrap());
    assert!(derive_scope_key("region").is_some());
    assert_eq!(derive_scope_key("$local"), None);
    assert_eq!(derive_scope_key("*"), None);
    assert_eq!(derive_scope_key(" * "), None);
    assert_eq!(encode_hex_lower(&sk), s(rr, "hashSeattleScopeKeyHex"));
    let code = calc_transport_code(
        &ha(rr, "seattleScopeKeyHex"),
        rr["payloadTypeBits"].as_u64().unwrap() as u8,
        &h(rr, "payloadHex"),
    );
    assert_eq!(u64::from(code), rr["transportCode"].as_u64().unwrap());
}

#[test]
fn canonical_firmware_keypair_clamping_and_dm_text_types() {
    let fw_prv = ExpandedPrivateKey::from_slice(&FIRMWARE_TEST_CLIENT_PRV).unwrap();
    let fw_pub_x = ed25519_public_to_x25519(&FIRMWARE_TEST_CLIENT_PUB).unwrap();
    let shared = x25519_diffie_hellman(&fw_prv.x25519_secret(), &fw_pub_x).unwrap();
    assert!(shared.iter().any(|&b| b != 0));
    assert_eq!(format!("{fw_prv:?}"), "ExpandedPrivateKey([REDACTED])");
    assert_eq!(
        format!("{:?}", fw_prv.x25519_secret()),
        "X25519SecretKey([REDACTED])"
    );
    assert_eq!(format!("{shared:?}"), "[REDACTED]");

    let mut unclamped_lo = FIRMWARE_TEST_CLIENT_PRV;
    unclamped_lo[0] |= 0x07;
    assert_eq!(
        ExpandedPrivateKey::from_slice(&unclamped_lo).unwrap_err(),
        CryptoError::InvalidPrivateKey
    );
    let mut unclamped_hi = FIRMWARE_TEST_CLIENT_PRV;
    unclamped_hi[31] = (unclamped_hi[31] & !0x40) | 0x80;
    assert_eq!(
        ExpandedPrivateKey::from_slice(&unclamped_hi).unwrap_err(),
        CryptoError::InvalidPrivateKey
    );
    assert_eq!(
        ExpandedPrivateKey::from_slice(&[0u8; 63]).unwrap_err(),
        CryptoError::InvalidKeyLength
    );

    let dm_signed = [
        &[0x01, 0x02][..],
        &encrypt_mac_payload(
            &*shared,
            1_700_000_001,
            TextType::Signed.as_byte() << 2,
            b"\xAA\xBB\xCC\xDDhi",
        ),
    ]
    .concat();
    let signed = decrypt_dm(&dm_signed, &fw_prv.x25519_secret(), &fw_pub_x).unwrap();
    assert_eq!(
        (signed.text_type, signed.sender_prefix, signed.text.as_str()),
        (TextType::Signed, Some([0xAA, 0xBB, 0xCC, 0xDD]), "hi")
    );
    let dm_bad = [
        &[0x01, 0x02][..],
        &encrypt_mac_payload(&*shared, 1_700_000_001, 0x10, b"bad"),
    ]
    .concat();
    assert_eq!(
        decrypt_dm(&dm_bad, &fw_prv.x25519_secret(), &fw_pub_x),
        Err(CryptoError::InvalidCiphertext)
    );
    assert_ne!(
        calculate_packet_hash(0x05, 0, b"abc"),
        calculate_packet_hash(0x02, 0, b"abc")
    );
    assert_ne!(
        calculate_packet_hash(0x09, 1, b"abc"),
        calculate_packet_hash(0x09, 2, b"abc")
    );
}

#[test]
fn ed25519_x25519_hashtag_adversarial_and_channel_text_type() {
    for (ed, x) in [
        (
            "0101010101010101010101010101010101010101010101010101010101010101",
            "4560d37eb20436ed274b60d37eb20436ed274b60d37eb20436ed274b60d37e32",
        ),
        (
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            "d85e07ec22b0ad881537c2f44d662d1a143cf830c57aca4305d85c7a90f6b62e",
        ),
    ] {
        assert_eq!(
            encode_hex_lower(ed25519_public_to_x25519(&hex_arr(ed)).unwrap().as_bytes()),
            x
        );
    }
    for (name, expected) in [
        ("mesh-testing", "fd5bffbf2ddb9f85d0999c5036d7785b"),
        ("#general", "4c49f3f24629f5ee4ad5b3965db47985"),
        ("北京-town", "ff95f1d37a3dae4314962981bda32ca3"),
    ] {
        assert_eq!(encode_hex_lower(&hashtag_channel_secret(name)), expected);
    }

    let root: Value = serde_json::from_str(include_str!(
        "../../../fixtures/crypto/crypto_edge_vectors.json"
    ))
    .unwrap();
    for v in root["channelHash"].as_array().unwrap() {
        assert_eq!(
            u64::from(channel_hash_bytes(&h(v, "secretHex"))),
            v["expectedHash"].as_u64().unwrap()
        );
    }
    let div = &root["invalidUtf8AndEmptyDivergence"];
    let ch_sec = ChannelSecret::from_slice(&h(div, "channelSecretHex")).unwrap();
    let sk = X25519SecretKey::from_bytes(ha(div, "myPrivateKeyHex"));
    let pk = X25519PublicKey(ha(div, "senderPublicKeyHex"));
    assert_eq!(
        decrypt_channel(&h(div, "invalidUtf8ChannelPayloadHex"), &ch_sec),
        Err(CryptoError::InvalidUtf8)
    );
    assert_eq!(
        decrypt_dm(&h(div, "invalidUtf8DmPayloadHex"), &sk, &pk),
        Err(CryptoError::InvalidUtf8)
    );
    assert_eq!(
        decrypt_channel(&h(div, "emptyBodyChannelPayloadHex"), &ch_sec)
            .unwrap()
            .text,
        ""
    );
    assert_eq!(
        decrypt_dm(&h(div, "emptyBodyDmPayloadHex"), &sk, &pk)
            .unwrap()
            .text,
        ""
    );

    let adv = &root["adversarialCurvePoints"];
    for (field, expected) in [
        ("ed25519SmallOrderHex", CryptoError::SmallOrderPoint),
        ("ed25519TwistNonCurveHex", CryptoError::InvalidPublicKey),
    ] {
        for item in adv[field].as_array().unwrap() {
            assert_eq!(
                ed25519_public_to_x25519(&hex_arr(item.as_str().unwrap())),
                Err(expected)
            );
        }
    }
    for item in adv["x25519LowOrderHex"].as_array().unwrap() {
        assert_eq!(
            x25519_diffie_hellman(&sk, &X25519PublicKey(hex_arr(item.as_str().unwrap()))),
            Err(CryptoError::NonContributorySharedSecret)
        );
    }

    let raw_secret = [0x5Au8; 16];
    let secret = ChannelSecret::from_slice(&raw_secret).unwrap();
    for flags_byte in [0x00u8, 0x03u8] {
        let payload = encrypt_mac_payload(&raw_secret, 1_700_000_042, flags_byte, b"hello mesh");
        let got = decrypt_channel(&payload, &secret).unwrap();
        assert_eq!(
            (got.timestamp_secs, got.text.as_str()),
            (1_700_000_042, "hello mesh")
        );
    }
    for flags_byte in [0x04u8, 0x08u8, 0x0Cu8, 0xFCu8] {
        let payload = encrypt_mac_payload(&raw_secret, 1_700_000_042, flags_byte, b"not plain");
        assert!(decrypt_channel_plaintext(&payload, &secret).is_ok());
        assert_eq!(
            decrypt_channel(&payload, &secret),
            Err(CryptoError::InvalidCiphertext)
        );
    }

    let mut zero_padded = [0u8; 32];
    zero_padded[..16].copy_from_slice(&raw_secret);
    let from_padded = ChannelSecret::from_slice(&zero_padded).unwrap();
    let from_16 = ChannelSecret::from_16(raw_secret);
    assert_eq!(from_padded, secret);
    assert_eq!(from_padded, from_16);
    assert_eq!(from_padded.as_slice(), &raw_secret);
    assert_eq!(
        channel_hash_bytes(from_padded.as_slice()),
        channel_hash_bytes(from_16.as_slice())
    );

    let mut full_32 = zero_padded;
    full_32[31] = 1;
    let from_full_32 = ChannelSecret::from_slice(&full_32).unwrap();
    assert_ne!(from_full_32, from_16);
    assert_eq!(from_full_32.as_slice(), &full_32);
}
