#![forbid(unsafe_code)]

use mc1_codecs::mcoimg::{
    McoDrawOp, McoImageChannelDraft, McoImageContent, McoImageError, McoImageRaster,
    McoImageV4Point, McoImageV4Style, McoRasterTransport, V3_SUBTYPE, V4_SUBTYPE,
    bits::LsbBitWriter,
    channel_app_payload, decode_text, decode_v3_body, decode_v3_body_without_nonce, decode_v4_body,
    encode_channel_data, encode_raster, encode_v3, evaluate_channel_draft,
    mco_image_app_payload_from_text, palette, palettes, refresh_nonce, text, text_from_app_payload,
    v4::{V4AstPoint, V4Figure, decode_body_ast},
    wrap_v3_body,
};
use mc1_codecs::media::{MAXIMUM_CHANNEL_DATA_BYTES, max_composed_channel_text_bytes};
use serde_json::{Value, json};

fn decode_base64(input: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(input.len() * 3 / 4);
    let mut buf = 0u32;
    let mut bits = 0u32;
    for byte in input.bytes() {
        let val = match byte {
            b'A'..=b'Z' => byte - b'A',
            b'a'..=b'z' => byte - b'a' + 26,
            b'0'..=b'9' => byte - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            b'=' | b'\n' | b'\r' | b' ' | b'\t' => continue,
            other => panic!("unexpected base64 byte {other}"),
        };
        buf = (buf << 6) | u32::from(val);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xFF) as u8);
        }
    }
    out
}

const PROFILE_NAMES: [&str; 16] = [
    "mono",
    "master4",
    "master8",
    "master16",
    "master32",
    "master64",
    "grayscale16",
    "grayscale32",
    "grayscale8",
    "dynamicGlobal8",
    "dynamicGlobal16",
    "dynamicGlobal32",
    "dynamicGlobal64",
    "dynamicGlobal128",
    "dynamicGlobal256",
    "dynamicGlobal512",
];

#[test]
fn v3_golden_fixtures_decode_truncate_and_trailing_reject() {
    let raw = include_str!("../../../scripts/mcoimg/fixtures/v3-upstream-decoder.json");
    let root: Value = serde_json::from_str(raw).unwrap();
    let fixtures = root["fixtures"].as_array().unwrap();
    assert_eq!(fixtures.len(), 39);

    for fixture in fixtures {
        let name = fixture["name"].as_str().unwrap();
        let body = decode_base64(fixture["bodyBase64"].as_str().unwrap());
        let text_str = fixture["text"].as_str().unwrap();
        let width = fixture["width"].as_u64().unwrap() as u16;
        let height = fixture["height"].as_u64().unwrap() as u16;
        let profile_name = fixture["paletteProfile"].as_str().unwrap();
        let profile = PROFILE_NAMES
            .iter()
            .position(|&p| p == profile_name)
            .unwrap() as u8;
        let pixels: Vec<u16> = fixture["pixels"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_u64().unwrap() as u16)
            .collect();
        let transparent_color = fixture["transparentColor"].as_u64().map(|v| v as u16);
        let expected =
            McoImageRaster::from_pixels(width, height, profile, &pixels, transparent_color);

        assert_eq!(decode_v3_body(&body).unwrap(), expected, "{name}");
        assert_eq!(
            decode_v3_body_without_nonce(&body[1..]).unwrap(),
            expected,
            "{name} (without nonce)"
        );

        let mut expected_payload = vec![V3_SUBTYPE];
        expected_payload.extend_from_slice(&body);
        assert_eq!(
            mco_image_app_payload_from_text(text_str).unwrap(),
            expected_payload,
            "{name} app_payload"
        );
        assert_eq!(
            decode_text(text_str),
            Some(McoImageContent::Raster {
                image: expected.clone()
            }),
            "{name} decode_text"
        );

        let wrapped = wrap_v3_body(&body).unwrap();
        let wrapped_doc = decode_v4_body(&wrapped).unwrap();
        assert_eq!(wrapped_doc.width, width, "{name} wrapped width");
        assert_eq!(wrapped_doc.height, height, "{name} wrapped height");
        assert_eq!(wrapped_doc.profile, profile, "{name} wrapped profile");
        assert_eq!(wrapped_doc.ops.len(), 1, "{name} wrapped op count");
        match &wrapped_doc.ops[0] {
            McoDrawOp::Raster { origin, image } => {
                assert_eq!((origin.x, origin.y), (0, 0), "{name} wrapped origin");
                assert_eq!(image, &expected, "{name} wrapped raster");
            }
            other => panic!("{name}: expected raster op, got {other:?}"),
        }

        for prefix_len in 0..body.len() {
            assert!(
                decode_v3_body(&body[..prefix_len]).is_err(),
                "{name} truncated at {prefix_len}"
            );
        }
        let mut with_trailing = body.clone();
        with_trailing.push(0);
        assert_eq!(
            decode_v3_body(&with_trailing),
            Err(McoImageError::Damaged),
            "{name} trailing byte"
        );
    }
}

#[test]
fn v3_encode_roundtrips_all_profiles_and_rejects_invalid_inputs() {
    for profile in 0..palette::PROFILE_COUNT {
        let refs = palette::profile_references(profile);
        let pixels: Vec<u16> = (0..256)
            .map(|i| refs[((i % 16) + (i / 16)) % refs.len()])
            .collect();
        let image = McoImageRaster::from_pixels(16, 16, profile, &pixels, refs.first().copied());
        let first = encode_v3(&image, 0).unwrap();
        let second = encode_v3(&image, 255).unwrap();
        assert_eq!(first[0], 0);
        assert_eq!(second[0], 255);
        assert_eq!(decode_v3_body(&first).unwrap(), image);
        assert_eq!(decode_v3_body(&second).unwrap(), image);

        let solid_pixels = vec![refs[refs.len() - 1]; 16];
        let solid = McoImageRaster::from_pixels(4, 4, profile, &solid_pixels, None);
        let encoded_solid = encode_v3(&solid, 42).unwrap();
        assert_eq!(decode_v3_body(&encoded_solid).unwrap(), solid);
    }

    assert_eq!(
        decode_v3_body(&[0, 0, 0, 31]),
        Err(McoImageError::Unsupported)
    );

    let mut noncanonical = LsbBitWriter::default();
    noncanonical.write(0, 8);
    noncanonical.write(0, 8);
    noncanonical.write(1, 2);
    noncanonical.write(3, 5);
    noncanonical.write(3, 5);
    noncanonical.write(192, 8);
    assert_eq!(
        decode_v3_body(&noncanonical.into_bytes()),
        Err(McoImageError::Damaged)
    );

    let solid = McoImageRaster::from_pixels(1, 1, 15, &[511], None);
    let mut corrupt_padding = encode_v3(&solid, 0).unwrap();
    let last = corrupt_padding.len() - 1;
    corrupt_padding[last] |= 128;
    assert_eq!(
        decode_v3_body(&corrupt_padding),
        Err(McoImageError::Damaged)
    );

    for invalid in [
        McoImageRaster::from_pixels(0, 1, 0, &[], None),
        McoImageRaster::from_pixels(257, 1, 0, &vec![0u16; 257], None),
        McoImageRaster::from_pixels(1, 1, 16, &[0], None),
        McoImageRaster::from_pixels(1, 1, 9, &[1], None),
        McoImageRaster::from_pixels(2, 2, 0, &[0], None),
    ] {
        assert_eq!(encode_v3(&invalid, 0), Err(McoImageError::Damaged));
    }
    assert_eq!(mco_image_app_payload_from_text("im3:A\\"), None);
}

fn dump_style(style: McoImageV4Style) -> Value {
    json!({
        "fillColor": style.fill_color,
        "strokeColor": style.stroke_color,
        "strokeWidth": style.stroke_width,
    })
}

fn dump_ast_point(pt: V4AstPoint) -> Value {
    json!([pt.x, pt.y])
}

fn dump_ast_figure(figure: &V4Figure, canvas_width: u16) -> Value {
    match figure {
        V4Figure::Dot { point, style } => json!({
            "kind": "dot",
            "point": dump_ast_point(*point),
            "style": dump_style(*style),
        }),
        V4Figure::Line { start, end, style } => json!({
            "kind": "line",
            "start": dump_ast_point(*start),
            "end": dump_ast_point(*end),
            "style": dump_style(*style),
        }),
        V4Figure::Rectangle {
            first,
            second,
            third,
            style,
        } => json!({
            "kind": "rectangle",
            "first": dump_ast_point(*first),
            "second": dump_ast_point(*second),
            "third": dump_ast_point(*third),
            "style": dump_style(*style),
        }),
        V4Figure::Ellipse {
            first,
            second,
            third,
            style,
        } => json!({
            "kind": "ellipse",
            "first": dump_ast_point(*first),
            "second": dump_ast_point(*second),
            "third": dump_ast_point(*third),
            "style": dump_style(*style),
        }),
        V4Figure::Path {
            points,
            closed,
            style,
        } => json!({
            "kind": "path",
            "points": points.iter().copied().map(dump_ast_point).collect::<Vec<_>>(),
            "closed": closed,
            "style": dump_style(*style),
        }),
        V4Figure::Wave {
            start,
            end,
            depth,
            closed,
            style,
        } => json!({
            "kind": "wave",
            "start": dump_ast_point(*start),
            "end": dump_ast_point(*end),
            "depth": depth,
            "closed": closed,
            "style": dump_style(*style),
        }),
        V4Figure::Text {
            origin,
            width,
            alignment,
            font_size,
            text,
            style,
        } => {
            let cw = i32::from(canvas_width);
            let resolved_width = width
                .map(i32::from)
                .unwrap_or_else(|| (cw - origin.x).min(cw).max(1));
            json!({
                "kind": "text",
                "origin": dump_ast_point(*origin),
                "width": resolved_width,
                "alignment": alignment,
                "fontSize": font_size,
                "text": text,
                "style": dump_style(*style),
            })
        }
        V4Figure::Group { figures, style } => json!({
            "kind": "group",
            "figures": figures.iter().map(|f| dump_ast_figure(f, canvas_width)).collect::<Vec<_>>(),
            "style": dump_style(*style),
        }),
        V4Figure::Raster { origin, image } => json!({
            "kind": "raster",
            "origin": dump_ast_point(*origin),
            "width": image.width,
            "height": image.height,
            "profile": image.profile,
            "pixels": image.unpack_pixels().unwrap(),
            "transparentColor": image.transparent_color,
            "style": dump_style(McoImageV4Style {
                fill_color: None,
                stroke_color: None,
                stroke_width: 1,
            }),
        }),
    }
}

fn dump_draw_op(op: &McoDrawOp, canvas_width: u16) -> Value {
    match op {
        McoDrawOp::Dot { point, style } => json!({
            "kind": "dot",
            "point": [point.x, point.y],
            "style": dump_style(*style),
        }),
        McoDrawOp::Line { start, end, style } => json!({
            "kind": "line",
            "start": [start.x, start.y],
            "end": [end.x, end.y],
            "style": dump_style(*style),
        }),
        McoDrawOp::Rectangle {
            first,
            second,
            third,
            style,
        } => json!({
            "kind": "rectangle",
            "first": [first.x, first.y],
            "second": [second.x, second.y],
            "third": [third.x, third.y],
            "style": dump_style(*style),
        }),
        McoDrawOp::Ellipse {
            first,
            second,
            third,
            style,
        } => json!({
            "kind": "ellipse",
            "first": [first.x, first.y],
            "second": [second.x, second.y],
            "third": [third.x, third.y],
            "style": dump_style(*style),
        }),
        McoDrawOp::Path {
            points_i16_le,
            closed,
            style,
        } => {
            let (chunks, remainder) = points_i16_le.as_chunks::<4>();
            assert!(remainder.is_empty());
            let pts: Vec<Value> = chunks
                .iter()
                .map(|chunk| {
                    let x = i16::from_le_bytes([chunk[0], chunk[1]]);
                    let y = i16::from_le_bytes([chunk[2], chunk[3]]);
                    json!([x, y])
                })
                .collect();
            json!({
                "kind": "path",
                "points": pts,
                "closed": closed,
                "style": dump_style(*style),
            })
        }
        McoDrawOp::Wave {
            start,
            end,
            depth,
            closed,
            style,
        } => json!({
            "kind": "wave",
            "start": [start.x, start.y],
            "end": [end.x, end.y],
            "depth": depth,
            "closed": closed,
            "style": dump_style(*style),
        }),
        McoDrawOp::Text {
            origin,
            width,
            alignment,
            font_size,
            text,
            style,
        } => {
            let cw = i32::from(canvas_width);
            let resolved_width = width
                .map(i32::from)
                .unwrap_or_else(|| (cw - i32::from(origin.x)).min(cw).max(1));
            json!({
                "kind": "text",
                "origin": [origin.x, origin.y],
                "width": resolved_width,
                "alignment": alignment,
                "fontSize": font_size,
                "text": text,
                "style": dump_style(*style),
            })
        }
        McoDrawOp::Raster { origin, image } => json!({
            "kind": "raster",
            "origin": [origin.x, origin.y],
            "width": image.width,
            "height": image.height,
            "profile": image.profile,
            "pixels": image.unpack_pixels().unwrap(),
            "transparentColor": image.transparent_color,
            "style": dump_style(McoImageV4Style {
                fill_color: None,
                stroke_color: None,
                stroke_width: 1,
            }),
        }),
    }
}

fn flatten_expected_figures(figures: &[Value], out: &mut Vec<Value>) -> bool {
    let mut saw_group = false;
    for fig in figures {
        if fig["kind"].as_str() == Some("group") {
            saw_group = true;
            flatten_expected_figures(fig["figures"].as_array().unwrap(), out);
        } else {
            out.push(fig.clone());
        }
    }
    saw_group
}

#[test]
fn v4_golden_fixtures_match_both_nested_ast_and_flattened_ops() {
    let raw = include_str!("../../../fixtures/mcoimg/MCOimgV4Fixtures.json");
    let root: Value = serde_json::from_str(raw).unwrap();
    let fixtures = root["fixtures"].as_array().unwrap();
    assert_eq!(fixtures.len(), 126);

    let mut group_fixture_count = 0usize;
    let mut error_fixture_count = 0usize;

    for fixture in fixtures {
        let encoded = fixture["bodyBase64"].as_str().unwrap();
        let body = decode_base64(encoded);
        if let Some(err_str) = fixture["error"].as_str() {
            error_fixture_count += 1;
            let expected_err = if err_str == "unsupported" {
                McoImageError::Unsupported
            } else {
                McoImageError::Damaged
            };
            assert_eq!(decode_body_ast(&body), Err(expected_err), "AST {encoded}");
            assert_eq!(decode_v4_body(&body), Err(expected_err), "flat {encoded}");
        } else {
            let expected = &fixture["document"];
            let ast = decode_body_ast(&body).unwrap_or_else(|e| panic!("AST {encoded}: {e:?}"));
            let actual_ast = json!({
                "width": ast.width,
                "height": ast.height,
                "profile": ast.profile,
                "backgroundColor": ast.background_color,
                "figures": ast.figures.iter().map(|f| dump_ast_figure(f, ast.width)).collect::<Vec<_>>(),
                "targetName": ast.target_name,
                "replyTimestamp": ast.reply_timestamp,
            });
            assert_eq!(actual_ast, *expected, "AST mismatch for {encoded}");

            let flat = decode_v4_body(&body).unwrap_or_else(|e| panic!("flat {encoded}: {e:?}"));
            let mut expected_flat_ops = Vec::new();
            if flatten_expected_figures(
                expected["figures"].as_array().unwrap(),
                &mut expected_flat_ops,
            ) {
                group_fixture_count += 1;
            }
            let actual_flat_ops: Vec<Value> = flat
                .ops
                .iter()
                .map(|op| dump_draw_op(op, flat.width))
                .collect();
            assert_eq!(flat.width, ast.width);
            assert_eq!(flat.height, ast.height);
            assert_eq!(flat.profile, ast.profile);
            assert_eq!(flat.background_color, ast.background_color);
            assert_eq!(
                actual_flat_ops, expected_flat_ops,
                "flattened ops mismatch for {encoded}"
            );
        }
    }

    assert_eq!(group_fixture_count, 7);
    assert!(error_fixture_count > 0);
}

struct V4FixtureBits {
    writer: LsbBitWriter,
}

impl V4FixtureBits {
    fn new() -> Self {
        let mut writer = LsbBitWriter::default();
        writer.write(0, 15);
        Self { writer }
    }

    fn dot(&mut self) {
        self.writer.write(4, 4);
        self.writer.write(1, 2);
        self.writer.write(1, 2);
    }

    fn text(&mut self, value: &str) {
        self.writer.write(15, 4);
        self.writer.write(15, 4);
        self.writer.write(0, 4);
        self.writer.write(1, 2);
        self.writer.write(1, 2);
        self.writer.write(0, 3);
        let mut payload = vec![0x23u8, 0x90u8];
        payload.extend_from_slice(value.as_bytes());
        let bit_length = payload.len() * 8;
        self.writer.compact(bit_length);
        for index in 0..bit_length {
            let bit = (payload[index / 8] >> (7 - (index % 8))) & 1;
            self.writer.write(u32::from(bit), 1);
        }
    }

    fn finish(mut self) -> Vec<u8> {
        self.writer.write(0, 4);
        let payload = self.writer.into_bytes();
        let mut out = vec![0u8];
        out.extend_from_slice(&payload);
        out
    }
}

fn repeated_dots_body(repeat_count: usize) -> Vec<u8> {
    let mut b = V4FixtureBits::new();
    b.dot();
    b.writer.write(15, 4);
    b.writer.write(12, 4);
    b.writer.write(1, 1);
    b.writer.write(1, 1);
    b.writer.write(0, 2);
    b.writer.write(0, 3);
    b.writer.write(0, 3);
    b.writer.compact(repeat_count - 2);
    b.writer.write(0, 1);
    b.finish()
}

fn nested_groups_body(depth: usize) -> Vec<u8> {
    let mut b = V4FixtureBits::new();
    for _ in 0..depth {
        b.writer.write(15, 4);
        b.writer.write(13, 4);
        b.writer.compact(0);
    }
    b.dot();
    b.finish()
}

fn repeated_text_body(s: &str, total_count: usize) -> Vec<u8> {
    let mut b = V4FixtureBits::new();
    b.text(s);
    let repeat_count = total_count - 1;
    if repeat_count >= 2 {
        b.writer.write(15, 4);
        b.writer.write(12, 4);
        b.writer.write(1, 1);
        b.writer.write(1, 1);
        b.writer.write(0, 2);
        b.writer.write(0, 3);
        b.writer.write(0, 3);
        b.writer.compact(repeat_count - 2);
        b.writer.write(0, 1);
    }
    b.finish()
}

#[test]
fn v4_anti_amplification_and_edge_cases() {
    let empty = decode_v4_body(&[0, 0, 0, 0]).unwrap();
    assert_eq!((empty.width, empty.height, empty.profile), (1, 1, 0));
    assert!(empty.ops.is_empty());

    assert_eq!(decode_v4_body(&[0, 2, 0]), Err(McoImageError::Unsupported));
    assert_eq!(decode_v4_body(&[0]), Err(McoImageError::Damaged));
    assert_eq!(decode_v4_body(&[]), Err(McoImageError::Damaged));

    let ok_dots = decode_v4_body(&repeated_dots_body(4095)).unwrap();
    assert_eq!(ok_dots.ops.len(), 4096);
    let amplified = repeated_dots_body(1 << 30);
    assert!(amplified.len() < 20);
    assert_eq!(decode_v4_body(&amplified), Err(McoImageError::Unsupported));

    let ok_groups = decode_v4_body(&nested_groups_body(64)).unwrap();
    assert_eq!(ok_groups.ops.len(), 1);
    assert_eq!(
        decode_v4_body(&nested_groups_body(65)),
        Err(McoImageError::Unsupported)
    );

    let ok_text = decode_v4_body(&repeated_text_body("x", 64)).unwrap();
    assert_eq!(ok_text.ops.len(), 64);
    assert_eq!(
        decode_v4_body(&repeated_text_body("x", 65)),
        Err(McoImageError::Unsupported)
    );
    assert_eq!(
        decode_v4_body(&repeated_text_body(&"a".repeat(18), 58)),
        Err(McoImageError::Unsupported)
    );
    let ok_empty_text = decode_v4_body(&repeated_text_body("", 4)).unwrap();
    assert_eq!(ok_empty_text.ops.len(), 4);

    let ok_path_points = decode_v4_body(&repeated_path_body(32, 1024)).unwrap();
    assert_eq!(ok_path_points.ops.len(), 1024);
    assert_eq!(
        decode_v4_body(&repeated_path_body(32, 1025)),
        Err(McoImageError::Unsupported)
    );
    assert_eq!(
        decode_v4_body(&repeated_grouped_path_body(32, 1025)),
        Err(McoImageError::Unsupported)
    );
}

fn repeated_path_body(points_per_path: usize, total_copies: usize) -> Vec<u8> {
    let mut b = V4FixtureBits::new();
    b.writer.write(9, 4);
    b.writer.write(0, 1);
    b.writer.compact(points_per_path - 2);
    for _ in 0..points_per_path {
        b.writer.write(1, 2);
        b.writer.write(1, 2);
    }
    let repeat_count = total_copies - 1;
    if repeat_count >= 2 {
        b.writer.write(15, 4);
        b.writer.write(12, 4);
        b.writer.write(1, 1);
        b.writer.write(1, 1);
        b.writer.write(0, 2);
        b.writer.write(0, 3);
        b.writer.write(0, 3);
        b.writer.compact(repeat_count - 2);
        b.writer.write(0, 1);
    }
    b.finish()
}

fn repeated_grouped_path_body(points_per_path: usize, total_copies: usize) -> Vec<u8> {
    let mut b = V4FixtureBits::new();
    b.writer.write(15, 4);
    b.writer.write(13, 4);
    b.writer.compact(0);
    b.writer.write(9, 4);
    b.writer.write(0, 1);
    b.writer.compact(points_per_path - 2);
    for _ in 0..points_per_path {
        b.writer.write(1, 2);
        b.writer.write(1, 2);
    }
    let repeat_count = total_copies - 1;
    if repeat_count >= 2 {
        b.writer.write(15, 4);
        b.writer.write(12, 4);
        b.writer.write(1, 1);
        b.writer.write(1, 1);
        b.writer.write(0, 2);
        b.writer.write(0, 3);
        b.writer.write(0, 3);
        b.writer.compact(repeat_count - 2);
        b.writer.write(0, 1);
    }
    b.finish()
}

#[test]
fn v4_history_ring_buffer_wraps_across_more_than_eight_figures() {
    let mut writer = LsbBitWriter::default();
    writer.write(0, 2);
    writer.write(0, 4);
    writer.write(0, 2);
    writer.write(15, 6);
    writer.write(0, 1);

    for x in 0u32..10 {
        writer.write(4, 4);
        writer.write(x + 2, 5);
        writer.write(2, 5);
    }

    writer.write(15, 4);
    writer.write(9, 4);
    writer.write(7, 3);
    writer.write(1, 1);
    writer.write(0, 2);
    writer.write(0, 3);
    writer.write(2, 3);

    writer.write(15, 4);
    writer.write(9, 4);
    writer.write(7, 3);
    writer.write(1, 1);
    writer.write(0, 2);
    writer.write(0, 3);
    writer.write(4, 3);

    writer.write(14, 4);
    writer.write(0, 2);
    writer.write(2, 3);
    writer.write(0, 3);

    writer.write(0, 4);
    let mut body = vec![0u8];
    body.extend_from_slice(&writer.into_bytes());

    let doc = decode_v4_body(&body).unwrap();
    assert_eq!(doc.ops.len(), 13);
    let points: Vec<McoImageV4Point> = doc
        .ops
        .iter()
        .map(|op| match *op {
            McoDrawOp::Dot { point, .. } => point,
            ref other => panic!("expected Dot, got {other:?}"),
        })
        .collect();
    for x in 0i16..10 {
        assert_eq!(points[x as usize], McoImageV4Point { x, y: 0 });
    }
    assert_eq!(points[10], McoImageV4Point { x: 2, y: 1 });
    assert_eq!(points[11], McoImageV4Point { x: 3, y: 2 });
    assert_eq!(points[12], McoImageV4Point { x: 4, y: 2 });
}

fn pack_msb_bits(bits: &[u8]) -> Vec<u8> {
    let mut bytes = vec![0u8; bits.len().div_ceil(8)];
    for (idx, &bit) in bits.iter().enumerate() {
        if bit != 0 {
            bytes[idx / 8] |= 1u8 << (7 - (idx % 8));
        }
    }
    bytes
}

#[test]
fn mcotext_golden_fixtures_and_error_cases() {
    let raw = include_str!("../../../fixtures/mcoimg/MCOTextFixtures.json");
    let root: Value = serde_json::from_str(raw).unwrap();
    let fixtures = root["fixtures"].as_array().unwrap();
    assert_eq!(fixtures.len(), 17);

    for fixture in fixtures {
        let name = fixture["name"].as_str().unwrap();
        let data = decode_base64(fixture["dataBase64"].as_str().unwrap());
        let bit_length = fixture["bitLength"].as_u64().unwrap() as usize;
        let expected = fixture["text"].as_str().unwrap();
        assert_eq!(text::decode(&data, bit_length).unwrap(), expected, "{name}");
    }

    let raw_header = pack_msb_bits(&[0, 0, 1, 0, 0, 1, 1, 1, 1, 0, 0, 1, 0, 0, 0, 0]);
    let mut raw_msg = raw_header;
    raw_msg.extend_from_slice(b"Help");
    assert_eq!(text::decode(&raw_msg, 48).unwrap(), "Help");

    let pending_shift = [0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0];
    assert_eq!(
        text::decode(&pack_msb_bits(&pending_shift), pending_shift.len()),
        Err(McoImageError::Damaged)
    );
    assert_eq!(
        text::decode(&[0x23, 0x90, 0xFF], 24),
        Err(McoImageError::Damaged)
    );
    let bad_version = [0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1];
    assert_eq!(
        text::decode(&pack_msb_bits(&bad_version), bad_version.len()),
        Err(McoImageError::Unsupported)
    );
    let bad_generation = [0, 0, 1, 0, 0, 1, 0, 0, 0, 1, 1, 1];
    assert_eq!(
        text::decode(&pack_msb_bits(&bad_generation), bad_generation.len()),
        Err(McoImageError::Unsupported)
    );
}

#[test]
fn palette_tables_all_16_profiles_match_invariants() {
    let packed = palettes();
    assert_eq!(packed.fixed_rgb24.len(), palette::FIXED_PALETTES.len());
    assert_eq!(packed.global_512_rgb24.len(), palette::GLOBAL_512.len() * 3);

    for (profile, colors) in palette::FIXED_PALETTES.iter().enumerate() {
        let rgb24 = &packed.fixed_rgb24[profile];
        assert_eq!(rgb24.len(), colors.len() * 3);
        for (idx, &rgb) in colors.iter().enumerate() {
            assert_eq!(rgb24[idx * 3], ((rgb >> 16) & 0xFF) as u8);
            assert_eq!(rgb24[idx * 3 + 1], ((rgb >> 8) & 0xFF) as u8);
            assert_eq!(rgb24[idx * 3 + 2], (rgb & 0xFF) as u8);
        }
    }

    for (idx, &rgb) in palette::GLOBAL_512.iter().enumerate() {
        assert_eq!(packed.global_512_rgb24[idx * 3], ((rgb >> 16) & 0xFF) as u8);
        assert_eq!(
            packed.global_512_rgb24[idx * 3 + 1],
            ((rgb >> 8) & 0xFF) as u8
        );
        assert_eq!(packed.global_512_rgb24[idx * 3 + 2], (rgb & 0xFF) as u8);
    }

    for profile in 0..palette::PROFILE_COUNT {
        let refs = palette::profile_references(profile);
        for (stored, &expected_ref) in refs.iter().enumerate() {
            assert_eq!(
                palette::ref_from_stored(stored, profile).unwrap(),
                expected_ref
            );
            assert_eq!(
                palette::stored_from_ref(expected_ref, profile).unwrap(),
                stored
            );
        }

        assert_eq!(
            palette::color_rgb(palette::white_ref(profile), profile),
            0xFFFFFF
        );
        assert_eq!(
            palette::color_rgb(palette::black_ref(profile), profile),
            0x000000
        );
    }

    for (dyn_p, fixed_p) in [(9u8, 2u8), (10, 3), (11, 4), (12, 5)] {
        let dyn_colors: Vec<u32> = palette::profile_references(dyn_p)
            .iter()
            .map(|&r| palette::color_rgb(r, dyn_p))
            .collect();
        let fixed_colors: Vec<u32> = palette::profile_references(fixed_p)
            .iter()
            .map(|&r| palette::color_rgb(r, fixed_p))
            .collect();
        assert_eq!(dyn_colors, fixed_colors);
    }
}

#[test]
fn encode_raster_covers_all_transports_and_rejects_invalid_rasters() {
    let mut pixels = vec![0u16; 16 * 16];
    pixels[0] = 2;
    pixels[17] = 3;
    pixels[255] = 7;
    let image = McoImageRaster::from_pixels(16, 16, 2, &pixels, None);
    let sender = "救援隊";
    let sender_len = sender.len() as u32;

    let direct = encode_raster(&image, McoRasterTransport::Direct, sender_len, 0x2A).unwrap();
    assert!(direct.text.starts_with("im3:"));
    assert_eq!(direct.wire_byte_count, direct.text.len() as u32);
    assert_eq!(
        decode_text(&direct.text),
        Some(McoImageContent::Raster {
            image: image.clone(),
        })
    );

    let channel_text =
        encode_raster(&image, McoRasterTransport::ChannelText, sender_len, 0x2A).unwrap();
    assert_eq!(channel_text.text, direct.text);
    assert_eq!(
        channel_text.wire_byte_count,
        sender_len + 2 + channel_text.text.len() as u32
    );

    let channel_data =
        encode_raster(&image, McoRasterTransport::ChannelData, sender_len, 0x2A).unwrap();
    assert!(channel_data.text.starts_with("im4:"));
    assert_eq!(
        channel_data.wire_byte_count,
        encode_channel_data(&channel_data.text, sender)
            .unwrap()
            .len() as u32
    );
    match decode_text(&channel_data.text) {
        Some(McoImageContent::Document { document }) => {
            assert_eq!(
                (document.width, document.height, document.profile),
                (16, 16, 2)
            );
            assert_eq!(document.ops.len(), 1);
            match &document.ops[0] {
                McoDrawOp::Raster { image: decoded, .. } => assert_eq!(decoded, &image),
                other => panic!("expected Raster op, got {other:?}"),
            }
        }
        other => panic!("expected Document, got {other:?}"),
    }

    let invalid = McoImageRaster::from_pixels(0, 1, 0, &[], None);
    assert_eq!(
        encode_raster(&invalid, McoRasterTransport::Direct, 5, 0),
        Err(McoImageError::Damaged)
    );
}

fn v4_text_with_wire_size(target_size: usize, sender_name: &str) -> String {
    let base_payload = channel_app_payload("im3:g/5WjAL`NA").unwrap();
    for count in 1..=200usize {
        let mut len_writer = LsbBitWriter::default();
        len_writer.var_uint(count);
        let mut payload = base_payload.clone();
        payload.push(1);
        payload.extend_from_slice(&len_writer.into_bytes());
        payload.extend(std::iter::repeat_n(0x74u8, count));
        let text = text_from_app_payload(&payload).unwrap();
        if encode_channel_data(&text, sender_name).unwrap().len() == target_size {
            return text;
        }
    }
    panic!("could not construct v4 payload of exact wire size {target_size}");
}

#[test]
fn channel_draft_evaluation_owns_165_datagram_and_139_text_budgets() {
    let sample_v4 = r#" im4:S[wr7*}F]C)qzB$geYLC[N;DH"~MdZ4^Vt6D=N7y49>]XBco_wR|x(YYqbUgg4B[^yTy3+T|eLd(wioM?ttPFlwJS,<:BIP#671iF,s/H:SK`ICjcEfRTD5I#i|b&>%uXeKNrp8U~$fCAA"#;
    let sample_v3 = "im3:g/5WjAL`NA";
    let max_data_bytes = MAXIMUM_CHANNEL_DATA_BYTES as u32;
    assert_eq!(max_data_bytes, 165);

    let sender = "TestNode";
    let expected_wire = encode_channel_data(sample_v4, sender).unwrap().len() as u32;
    assert!(expected_wire <= max_data_bytes);

    let draft = evaluate_channel_draft(sample_v4, sender.len() as u32, Some(true)).unwrap();
    match &draft {
        McoImageChannelDraft::Datagram {
            content: McoImageContent::Document { .. },
            byte_count,
            max_bytes,
        } => {
            assert_eq!(*byte_count, expected_wire);
            assert_eq!(*max_bytes, max_data_bytes);
        }
        other => panic!("expected datagram document, got {other:?}"),
    }
    assert!(draft.is_sendable());
    assert!(!draft.is_over_limit());

    let utf8_sender = "救援隊";
    let exact_text = v4_text_with_wire_size(max_data_bytes as usize, utf8_sender);
    let exact_draft =
        evaluate_channel_draft(&exact_text, utf8_sender.len() as u32, Some(true)).unwrap();
    assert!(exact_draft.is_sendable());
    assert!(!exact_draft.is_over_limit());

    let over_text = v4_text_with_wire_size((max_data_bytes + 1) as usize, utf8_sender);
    let over_draft =
        evaluate_channel_draft(&over_text, utf8_sender.len() as u32, Some(true)).unwrap();
    assert!(!over_draft.is_sendable());
    assert!(over_draft.is_over_limit());

    let legacy_v4 = evaluate_channel_draft(sample_v4, 8, Some(false)).unwrap();
    assert!(matches!(
        legacy_v4,
        McoImageChannelDraft::RequiresChannelDataFirmware { content: Some(_) }
    ));
    assert!(!legacy_v4.is_sendable());
    assert!(legacy_v4.preview_content().is_some());

    let disconnected_v4 = evaluate_channel_draft(sample_v4, 0, None).unwrap();
    assert!(matches!(
        disconnected_v4,
        McoImageChannelDraft::Datagram { max_bytes: 165, .. }
    ));

    let peer = "Peer";
    let expected_v3_wire = encode_channel_data(sample_v3, peer).unwrap().len() as u32;
    let upgraded_v3 = evaluate_channel_draft(sample_v3, peer.len() as u32, Some(true)).unwrap();
    assert!(matches!(
        upgraded_v3,
        McoImageChannelDraft::Datagram {
            byte_count,
            max_bytes: 165,
            ..
        } if byte_count == expected_v3_wire
    ));

    let expected_peer_text_budget = max_composed_channel_text_bytes(peer.len()) as u32;
    assert_eq!(expected_peer_text_budget, 133);
    for support in [Some(false), None] {
        let text_v3 = evaluate_channel_draft(sample_v3, peer.len() as u32, support).unwrap();
        assert!(matches!(
            text_v3,
            McoImageChannelDraft::GroupText {
                byte_count,
                max_bytes,
                ..
            } if byte_count == sample_v3.len() as u32 && max_bytes == expected_peer_text_budget
        ));
    }

    let clamped_v3 = evaluate_channel_draft(sample_v3, 40, Some(false)).unwrap();
    assert!(matches!(
        clamped_v3,
        McoImageChannelDraft::GroupText { max_bytes: 106, .. }
    ));

    for damaged in ["im4:!", "im3:!", "im4:A"] {
        assert_eq!(
            evaluate_channel_draft(damaged, 5, Some(true)),
            Some(McoImageChannelDraft::Damaged)
        );
    }

    for unsupported in ["im5:AA", "im12:AB"] {
        assert_eq!(
            evaluate_channel_draft(unsupported, 5, Some(true)),
            Some(McoImageChannelDraft::Unsupported)
        );
    }

    let unsupported_mode = text_from_app_payload(&[V4_SUBTYPE, 0x00, 0x02]).unwrap();
    assert_eq!(
        evaluate_channel_draft(&unsupported_mode, 5, Some(true)),
        Some(McoImageChannelDraft::Unsupported)
    );

    let huge_v4 = format!("im4:{}", "A".repeat(4000));
    let oversized_v4 = evaluate_channel_draft(&huge_v4, 10, Some(true)).unwrap();
    assert!(matches!(
        oversized_v4,
        McoImageChannelDraft::Oversized {
            byte_count,
            max_bytes: 165,
        } if byte_count > 165
    ));
    assert!(oversized_v4.is_over_limit());
    assert!(oversized_v4.preview_content().is_none());

    assert_eq!(
        evaluate_channel_draft(&huge_v4, 10, Some(false)),
        Some(McoImageChannelDraft::RequiresChannelDataFirmware { content: None })
    );

    let huge_v3 = format!("im3:{}", "A".repeat(4000));
    let expected_10b_text_budget = max_composed_channel_text_bytes(10) as u32;
    assert_eq!(expected_10b_text_budget, 127);
    for support in [Some(false), None] {
        assert_eq!(
            evaluate_channel_draft(&huge_v3, 10, support),
            Some(McoImageChannelDraft::Oversized {
                byte_count: huge_v3.len() as u32,
                max_bytes: expected_10b_text_budget,
            })
        );
    }
    let oversized_v3_data = evaluate_channel_draft(&huge_v3, 10, Some(true)).unwrap();
    assert!(matches!(
        oversized_v3_data,
        McoImageChannelDraft::Oversized {
            byte_count,
            max_bytes: 165,
        } if byte_count > 165
    ));

    for ordinary in [
        "hello",
        "im4:",
        "im4: hello",
        "im on my way",
        "important:https://example.com",
    ] {
        assert_eq!(evaluate_channel_draft(ordinary, 8, Some(true)), None);
    }
}

#[test]
fn refresh_nonce_changes_nonce_and_preserves_decoded_content() {
    let sample_v3 = "im3:g/5WjAL`NA";
    let orig_payload = mco_image_app_payload_from_text(sample_v3).unwrap();
    let orig_nonce = orig_payload[1];

    let same_candidate = refresh_nonce(sample_v3, orig_nonce).unwrap();
    let refreshed_payload = mco_image_app_payload_from_text(&same_candidate).unwrap();
    assert_eq!(refreshed_payload[1], orig_nonce.wrapping_add(1));
    assert_eq!(decode_text(&same_candidate), decode_text(sample_v3));

    let v4_with_ff = text_from_app_payload(&[V4_SUBTYPE, 0xFF, 0x00, 0x00, 0x00]).unwrap();
    let wrapped_ff = refresh_nonce(&v4_with_ff, 0xFF).unwrap();
    assert_eq!(
        mco_image_app_payload_from_text(&wrapped_ff).unwrap()[1],
        0x00
    );
    assert_eq!(decode_text(&wrapped_ff), decode_text(&v4_with_ff));

    let explicit = refresh_nonce(&v4_with_ff, 0x42).unwrap();
    assert_eq!(mco_image_app_payload_from_text(&explicit).unwrap()[1], 0x42);

    assert_eq!(refresh_nonce("im3:!", 1), Err(McoImageError::Damaged));
    let single_v3 = text_from_app_payload(&[V3_SUBTYPE]).unwrap();
    assert_eq!(refresh_nonce(&single_v3, 1), Err(McoImageError::Damaged));
    let single_v4 = text_from_app_payload(&[V4_SUBTYPE]).unwrap();
    assert_eq!(refresh_nonce(&single_v4, 1), Err(McoImageError::Damaged));
}
