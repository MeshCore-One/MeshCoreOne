#![forbid(unsafe_code)]

use meshcore::{
    CliResponse, cli_wire_prefix, contains_ascii_case_insensitive, is_plausible_response,
    is_read_only_query, split_cli_hex_prefix, split_cli_wire_prefix, split_echoed_prefix,
    strip_cli_error_prefix, strip_cli_prompt, strip_leading_cli_spaces, strip_prompt_prefix,
};

#[test]
fn cli_response_parse_respects_prompt_prefix_and_firmware_syntax() {
    assert_eq!(CliResponse::parse("OK", None), CliResponse::Ok);
    assert_eq!(CliResponse::parse("ok", None), CliResponse::Ok);
    assert_eq!(
        CliResponse::parse("OK - clock set: 12:00", None),
        CliResponse::Ok
    );
    assert_eq!(
        CliResponse::parse("(OK - stats reset)", None),
        CliResponse::Ok
    );
    assert_eq!(
        CliResponse::parse("OK, reboot to apply! New pubkey: AA", None),
        CliResponse::Ok
    );

    assert_eq!(
        CliResponse::parse("ERR: clock cannot go backwards", None),
        CliResponse::Error("ERR: clock cannot go backwards".into())
    );
    assert_eq!(
        CliResponse::parse("(ERR: clock cannot go backwards)", None),
        CliResponse::Error("ERR: clock cannot go backwards".into())
    );
    assert_eq!(
        CliResponse::parse("Err - unknown region", None),
        CliResponse::Error("Err - unknown region".into())
    );
    assert_eq!(
        CliResponse::parse("(Err - save failed)", None),
        CliResponse::Error("Err - save failed".into())
    );
    assert_eq!(
        CliResponse::parse("Err - ??", None),
        CliResponse::Error("Err - ??".into())
    );
    assert_eq!(
        CliResponse::parse("ERR empty message", None),
        CliResponse::Error("ERR empty message".into())
    );
    assert_eq!(
        CliResponse::parse("ERR - repeat now deprecated", None),
        CliResponse::Error("ERR - repeat now deprecated".into())
    );

    assert_eq!(
        CliResponse::parse("Unknown command", None),
        CliResponse::UnknownCommand("Unknown command".into())
    );
    assert_eq!(
        CliResponse::parse("??: flood.max", Some("get flood.max")),
        CliResponse::UnknownCommand("??: flood.max".into())
    );
    assert_eq!(
        CliResponse::parse("unknown config: bogus", None),
        CliResponse::UnknownCommand("unknown config: bogus".into())
    );
    assert_eq!(
        CliResponse::parse("Error: unknown command 'foo'", None),
        CliResponse::UnknownCommand("Error: unknown command 'foo'".into())
    );

    assert_eq!(
        CliResponse::parse("MeshCore v1.19.0 (2026-01-01)", Some("ver")),
        CliResponse::Version("MeshCore v1.19.0 (2026-01-01)".into())
    );
    assert_eq!(
        CliResponse::parse("v1.19.0 (Build: Dec 2026)", None),
        CliResponse::Version("v1.19.0 (Build: Dec 2026)".into())
    );
    assert_eq!(
        CliResponse::parse("custom-build", Some("ver")),
        CliResponse::Version("custom-build".into())
    );

    assert_eq!(
        CliResponse::parse("> OK", Some("get name")),
        CliResponse::Name("OK".into())
    );
    assert_eq!(
        CliResponse::parse("> Error", Some("get name")),
        CliResponse::Name("Error".into())
    );
    assert_eq!(
        CliResponse::parse("> v2 (North)", Some("get name")),
        CliResponse::Name("v2 (North)".into())
    );
    assert_eq!(
        CliResponse::parse("> OK", Some("get owner.info")),
        CliResponse::OwnerInfo("OK".into())
    );
    assert_eq!(
        CliResponse::parse("> ", Some("get guest.password")),
        CliResponse::Raw(String::new())
    );
    assert_eq!(
        CliResponse::parse("> ", None),
        CliResponse::Raw(String::new())
    );
    assert_eq!(
        CliResponse::parse("> OK", None),
        CliResponse::Raw("OK".into())
    );

    assert_eq!(
        CliResponse::parse("> 915.000,250.0,10,5", Some("get radio")),
        CliResponse::Radio {
            frequency: 915.0,
            bandwidth: 250.0,
            spreading_factor: 10,
            coding_rate: 5,
        }
    );
    assert_eq!(
        CliResponse::parse("> 915.000,250.0,10,5,extra", Some("get radio")),
        CliResponse::Raw("915.000,250.0,10,5,extra".into())
    );

    assert_eq!(
        CliResponse::parse("> 22", Some("get tx")),
        CliResponse::TxPower(22)
    );
    assert_eq!(
        CliResponse::parse("> -5", Some("get tx")),
        CliResponse::TxPower(-5)
    );
    assert_eq!(
        CliResponse::parse("> 22dBm (apc=off)", Some("get tx")),
        CliResponse::Raw("22dBm (apc=off)".into())
    );
    assert_eq!(
        CliResponse::parse("> 22 dBm", Some("get tx")),
        CliResponse::Raw("22 dBm".into())
    );

    assert_eq!(
        CliResponse::parse("> on", Some("get repeat")),
        CliResponse::RepeatMode(true)
    );
    assert_eq!(
        CliResponse::parse("> OFF", Some("get repeat")),
        CliResponse::RepeatMode(false)
    );
    assert_eq!(
        CliResponse::parse("> 120", Some("get advert.interval")),
        CliResponse::AdvertInterval(120)
    );
    assert_eq!(
        CliResponse::parse("> 24", Some("get flood.advert.interval")),
        CliResponse::FloodAdvertInterval(24)
    );
    assert_eq!(
        CliResponse::parse("> 8", Some("get flood.max")),
        CliResponse::FloodMax(8)
    );
    assert_eq!(
        CliResponse::parse("> 47.5", Some("get lat")),
        CliResponse::Latitude(47.5)
    );
    assert_eq!(
        CliResponse::parse("> -122.3", Some("get lon")),
        CliResponse::Longitude(-122.3)
    );
    assert_eq!(
        CliResponse::parse("NaN", Some("get lat")),
        CliResponse::Raw("NaN".into())
    );
    assert_eq!(
        CliResponse::parse("12:34 - 01/02/2025 UTC", Some("clock")),
        CliResponse::DeviceTime("12:34 - 01/02/2025 UTC".into())
    );
    assert_eq!(
        CliResponse::parse("06:40 - 18/4/2025 UTC", Some("get name")),
        CliResponse::Name("06:40 - 18/4/2025 UTC".into())
    );
}

#[test]
fn cli_read_only_plausibility_and_echo_prefix_rules() {
    for ro in [
        "powersaving",
        "region list allowed",
        "region list denied",
        "sensor list 12",
        "io",
        "get radio",
        "gps advert",
    ] {
        assert!(is_read_only_query(ro), "expected read-only: {ro}");
    }

    for rw in [
        "set name foo",
        "powersaving on",
        "region home north",
        "region list bogus",
        "sensor set temp 1",
        "io 1",
        "gps on",
        "gps advert none",
        "reboot",
    ] {
        assert!(!is_read_only_query(rw), "expected mutating: {rw}");
    }

    assert!(is_plausible_response("> 915,250,10,5", "get radio"));
    assert!(is_plausible_response("Unknown command", "get flood.max"));
    assert!(is_plausible_response("??: flood.max", "get flood.max"));
    assert!(!is_plausible_response("OK", "get radio"));
    assert!(!is_plausible_response("OK", "get name"));
    assert!(is_plausible_response("> OK", "get name"));
    assert!(is_plausible_response("> NodeA", "get name"));
    assert!(!is_plausible_response(
        "MeshCore v1.19.0 (2026-01-01)",
        "get name"
    ));
    assert!(!is_plausible_response("OK", "get owner.info"));
    assert!(is_plausible_response("> OK", "get owner.info"));
    assert!(is_plausible_response("> alice@example", "get owner.info"));
    assert!(!is_plausible_response(
        "MeshCore v1.19.0 (2026-01-01)",
        "get owner.info"
    ));
    assert!(!is_plausible_response("OK", "ver"));
    assert!(!is_plausible_response("> OK", "ver"));
    assert!(is_plausible_response(
        "MeshCore v1.19.0 (2026-01-01)",
        "ver"
    ));
    assert!(is_plausible_response("custom-build", "ver"));
    assert!(is_plausible_response("Error: bad param", "get radio"));
    assert!(!is_plausible_response(
        "MeshCore v1.19.0 (2026-01-01)",
        "get radio"
    ));
    assert!(is_plausible_response("OK", "set name foo"));

    assert_eq!(split_echoed_prefix("0F|OK"), Some(("0F|", "OK")));
    assert_eq!(split_echoed_prefix("0f|OK"), Some(("0f|", "OK")));
    assert_eq!(split_echoed_prefix("0A|"), Some(("0A|", "")));
    assert_eq!(split_echoed_prefix("0A"), None);
    assert_eq!(split_echoed_prefix("0G|OK"), None);
    assert_eq!(split_echoed_prefix(""), None);

    assert_eq!(
        split_cli_wire_prefix("  g1|set wifi.pwd secret"),
        (Some("g1|"), "set wifi.pwd secret")
    );
    assert_eq!(
        split_cli_wire_prefix("é|set wifi.pwd secret"),
        (Some("é|"), "set wifi.pwd secret")
    );
    assert_eq!(
        cli_wire_prefix("é|set wifi.pwd secret"),
        Some([0xC3, 0xA9, b'|'])
    );
    assert_eq!(
        split_cli_wire_prefix("\t0a|set wifi.pwd secret"),
        (None, "\t0a|set wifi.pwd secret")
    );
    assert_eq!(split_cli_wire_prefix("0A|x"), (None, "0A|x"));
    assert_eq!(
        split_cli_hex_prefix("  0a|set wifi.ssid Mesh"),
        (Some("0a|"), "set wifi.ssid Mesh")
    );
    assert_eq!(
        split_cli_hex_prefix("\t0a|set wifi.ssid Mesh"),
        (None, "\t0a|set wifi.ssid Mesh")
    );
    assert_eq!(
        split_cli_hex_prefix("ZZ|set wifi.ssid Mesh"),
        (None, "ZZ|set wifi.ssid Mesh")
    );
    assert_eq!(cli_wire_prefix("  zz|xy"), Some(*b"zz|"));
    assert_eq!(cli_wire_prefix("0A|x"), None);

    assert_eq!(strip_leading_cli_spaces("   get name"), "get name");
    assert_eq!(strip_leading_cli_spaces("\tget name"), "\tget name");
    assert_eq!(strip_prompt_prefix("> my ssid "), Some("my ssid "));
    assert_eq!(strip_prompt_prefix("> "), Some(""));
    assert_eq!(strip_prompt_prefix(">"), Some(""));
    assert_eq!(strip_prompt_prefix("OK"), None);
    assert_eq!(strip_cli_prompt("  > value  "), "value");
    assert_eq!(strip_cli_prompt(">"), "");
    assert_eq!(strip_cli_prompt("plain"), "plain");
    assert_eq!(strip_cli_error_prefix("ERR: denied"), "denied");
    assert_eq!(
        strip_cli_error_prefix("Err - unknown region"),
        "unknown region"
    );
    assert_eq!(strip_cli_error_prefix("Error, bad"), "bad");
    assert_eq!(strip_cli_error_prefix("ERR: "), "");
    assert!(contains_ascii_case_insensitive(
        "ERR: Clock Cannot Go Backwards",
        "clock cannot go backwards"
    ));
    assert!(contains_ascii_case_insensitive("abc", ""));
    assert!(!contains_ascii_case_insensitive("short", "longer"));
}
