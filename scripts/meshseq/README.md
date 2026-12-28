# MeshSeq upstream sync

MC1 decodes and synthesizes MeshSeq in Rust (`crates/mc1-codecs/src/meshseq/`). Codec revision 4 and the reference recipes are pinned in `upstream.json`. When meshseq publishes a new release, update that pin only after the checks below pass.

`upstream.json` records the repo, tag, immutable commit, and SHA-256 hashes of `SPEC.md`, `site/sq1-player.js`, and `test-vectors.json`. Tags can be renamed. The commit is the pin.

## Verify decoder and synth parity

Run the Rust conformance and audio-reference test suites in `mc1-codecs`:

```sh
cargo test -p mc1-codecs --test meshseq --test meshseq_synth
```

`crates/mc1-codecs/tests/meshseq_synth.rs` verifies all 128 GM instrument recipes, all 8 drums, and reference songs against the frozen WebKit measurement fixture (`meshseq-synth-reference.json`).

## Regenerate the audio fixture

`meshseq-synth-reference.json` stores loudness and spectrum measurements from `sq1-player.js` in WebKit. `crates/mc1-codecs/tests/meshseq_synth.rs` renders the same notes with `SynthStream` and compares those measurements without launching WebKit.

Download the pinned player, then compile and run the generator:

```sh
mkdir -p tmp/meshseq-upstream
gh api "repos/gurton-thego/meshseq/contents/site/sq1-player.js?ref=COMMIT" --jq .content \
  | base64 -d > tmp/meshseq-upstream/sq1-player.js

xcrun --sdk macosx swiftc -parse-as-library -framework AppKit -framework WebKit -framework CryptoKit \
  scripts/meshseq/generate_synth_reference.swift \
  -o tmp/meshseq-generate-synth-reference

tmp/meshseq-generate-synth-reference \
  --player tmp/meshseq-upstream/sq1-player.js \
  --vectors fixtures/meshseq/meshseq-test-vectors.json \
  --metrics scripts/meshseq/reference_metrics.js \
  --output fixtures/meshseq/meshseq-synth-reference.json \
  --commit COMMIT
```

The generator's default metrics path is next to the binary. Pass `--metrics` when the binary is in `tmp/`.

Regenerate the fixture when `sq1-player.js` synth output changes, or when `reference_metrics.js` changes what it measures. Bump `referenceFixtureVersion` when the measurement definition changes. Do not widen tolerances in `crates/mc1-codecs/tests/meshseq_synth.rs` to hide a synth difference. The bounds already cover three known gaps: saw and square RMS within 2 dB of Web Audio's Fourier oscillator, song headroom within 3 dB when a noise hat sets the peak, and 8 dB on windows quieter than -40 dB. A missing wavetable normalization or a wrong filter Q moves loudness by much more.

## What to do for a new release

1. Read `scripts/meshseq/upstream.json` and diff `PINNED...TARGET` with `gh api repos/gurton-thego/meshseq/compare/PINNED...TARGET`.
2. Docs, the web editor, or `meshseq.py` alone do not change bytes MC1 decodes or plays. Update the pin if you want the manifest to name the new tag, and stop.
3. If `test-vectors.json` or `SPEC.md` changed, copy the new vectors over the fixture, update `crates/mc1-codecs/src/meshseq/`, and run `cargo test -p mc1-codecs`.
4. If `site/sq1-player.js` changed the decoder, recipes, or synth constants, apply those changes in `crates/mc1-codecs/src/meshseq/`, regenerate `meshseq-synth-reference.json`, and run `cargo test -p mc1-codecs --test meshseq_synth`.
5. Update `scripts/meshseq/upstream.json` with the new tag, commit, and SHA-256 hashes only after the tests pass.
