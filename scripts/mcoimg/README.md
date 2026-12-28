# MCOimg compatibility checks

The codec target is HDDen/meshcore-open tag `9.5.1-mod-1.9.0`, commit
`fe375741226588440e268002b4975349b2e95ffe`. The Dart codec, palette tables,
model, MCOtxt generation-0 tables, and Flutter painter at that commit are the
normative sources. The upstream code is GPL-3.0, as is MeshCore One.

The Swift v3 decoder fixtures are copied from the upstream JavaScript fixture
exchange. The Swift encoder deliberately searches a smaller candidate set than
Dart; decoded pixels, rather than identical compressed bytes, establish
compatibility.

V4 has no published cross-runtime fixture exchange. Its canonical fixture JSON
lives at `fixtures/mcoimg/MCOimgV4Fixtures.json` (with MCOtxt vectors at
`fixtures/mcoimg/MCOTextFixtures.json`), verified by
`crates/mc1-codecs/tests/mcoimg.rs`. It records streams independently assembled
by the later upstream command tests, decoded by the tagged Dart codec.
`export_v4_reference.py` instruments those tests to export document dumps and
rejection classes into `fixtures/mcoimg/`. The assembly source revision and
export command must accompany regenerated fixture evidence. Text and raster
layers are compared as decoded values; platform fonts and antialiasing are
client choices.

From the tagged upstream Flutter package, run the independent v3 verifier
against an exported Swift fixture JSON under `tmp/`:

```sh
MCOIMG_FIXTURES=/absolute/worktree/tmp/mcoimg-v3-swift-encoded.json \
  flutter test --no-pub /absolute/worktree/scripts/mcoimg/verify-v3.dart
```

The verifier invokes the tagged Dart `MCOImageV3Codec` for body, app payload,
and text decoding and compares every pixel, palette profile, dimension, and
transparent color. It runs under Flutter because the original palette code
imports `dart:ui`. A minimal verification pubspec needs `flutter`, `crypto`,
and `flutter_test`; do not substitute codec or palette implementations.
`crates/mc1-codecs/tests/mcoimg.rs` additionally covers malformed dimensions,
unknown algorithm IDs, nonzero padding, every fixture truncation, trailing
bytes, invalid color references, nonce changes, and exact palette anchors.

## v4 mixed raster verification

From the tagged upstream Flutter package, run the v4 raster verifier against an
exported v4 fixture JSON under `tmp/`:

```sh
MCOIMG_FIXTURES=/absolute/worktree/tmp/mcoimg-v4-swift-raster.json \
  flutter test --no-pub /absolute/worktree/scripts/mcoimg/verify-v4-raster.dart
```

Dart compares every raster pixel, dimension, palette, transparency, origin, mixed
mode and nonce for both body and text decoding. Transparent rasters preserve a
nil document background. The seven white-raster dimension cases also reproduce
the tagged encoder's canonical bytes. These are locally generated
cross-runtime checks, not a published upstream v4 fixture exchange. The wrapper
retains Swift's selected v3 compression; it does not claim the Dart optimizer
would choose identical compressed bytes.
