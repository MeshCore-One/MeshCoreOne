import Foundation
internal import MC1FFIBindings

public enum MeshSeqCodec: Sendable {
  public static let textPrefix = "sq1:"
  public static let formatByte: UInt8 = 0x44
  public static let maximumInspectableBodyChars = 240

  enum PastedParse: Sendable {
    case decoded(canonicalText: String, rawPayload: Data, summary: MeshSeqSummary)
    case oversized(cleanedBodyCount: Int)
  }

  public static func isMeshSeqText(_ text: String) -> Bool {
    if case .decoded = parsePasted(text) {
      return true
    }
    return false
  }

  public static func content(from text: String) -> MeshSeqContent? {
    guard let parsed = parseChatMessage(text),
          parsed.isPureSequenceMessage,
          parsed.matches.count == 1 else {
      return nil
    }
    return .sequence(parsed.matches[0].makeSummary())
  }

  /// Fast O(payload bytes) extraction of the optional Type 7 message without LZ decompression.
  public static func extractTitleMessage(from text: String) -> String? {
    guard text.contains(textPrefix),
          let rawPayload = try? rawPayload(fromText: text) else { return nil }
    return extractMeshSeqTitle(payload: rawPayload)
  }

  public static func text(fromPayload payload: Data) -> String {
    textPrefix + encodeBase91(data: payload)
  }

  public static func canonicalText(from text: String) throws -> String {
    let raw = try validatedRawPayload(fromText: text)
    return Self.text(fromPayload: raw)
  }

  /// Returns `nil` for non-`sq1:` text; otherwise whether the canonical `sq1:` string fits `maxBytes`.
  public static func unicastDraftCanSend(_ text: String, maxBytes: Int) -> Bool? {
    switch parsePasted(text) {
    case nil:
      nil
    case .oversized:
      false
    case let .decoded(canonical, _, _):
      canonical.utf8.count <= maxBytes
    }
  }

  /// Base91-only extraction of raw `sq1` bytes (no `MeshSeqV4Decoder` invocation).
  public static func rawPayload(fromText text: String) throws -> Data {
    try strictPastedRawPayload(fromText: text)
  }

  public static func decodeSong(from text: String) throws -> MeshSeqSong {
    let raw = try strictPastedRawPayload(fromText: text)
    return try MeshSeqV4Decoder.decode(payload: raw)
  }

  public static func decodeSong(fromPayload payload: Data) throws -> MeshSeqSong {
    try MeshSeqV4Decoder.decode(payload: payload)
  }

  public static func validatedRawPayload(fromText text: String) throws -> Data {
    guard text.contains(textPrefix) else {
      throw MeshSeqCodecError.damaged
    }
    do {
      return try validateMeshSeqPayload(text: text)
    } catch let error as MC1FFIBindings.MeshSeqCodecError {
      throw mapCodecError(error)
    } catch {
      throw MeshSeqCodecError.damaged
    }
  }

  static func parsePasted(_ text: String) -> PastedParse? {
    guard text.contains(textPrefix),
          let parsed = parseMeshSeqPasted(
            text: text,
            maxBodyBytes: UInt32(clamping: maximumInspectableBodyChars)
          ) else {
      return nil
    }
    switch parsed {
    case let .valid(canonicalText, rawPayload, summary):
      return .decoded(
        canonicalText: canonicalText,
        rawPayload: rawPayload,
        summary: makeSummary(from: summary)
      )
    case let .oversized(cleanedBodyBytes):
      return .oversized(cleanedBodyCount: Int(cleanedBodyBytes))
    }
  }

  static func makeSummary(from record: MeshSeqSummaryRecord) -> MeshSeqSummary {
    MeshSeqSummary(
      canonicalText: record.canonicalText,
      payloadByteCount: Int(record.payloadByteCount),
      durationSeconds: record.durationSeconds,
      isPlayable: record.isPlayable,
      bpm: Int(record.bpm),
      meterLabel: record.meterLabel,
      voiceCount: Int(record.voiceCount),
      hasDrums: record.hasDrums,
      loopByDefault: record.loopByDefault,
      message: record.message,
      waveformBars: decodeWaveformBars(from: record.waveformBarsF32Le)
    )
  }

  static func decodeWaveformBars(from data: Data) -> [Float] {
    let floatSize = MemoryLayout<UInt32>.stride
    let barCount = data.count / floatSize
    guard barCount > 0 else { return [] }
    var bars: [Float] = []
    bars.reserveCapacity(barCount)
    data.withUnsafeBytes { raw in
      for index in 0..<barCount {
        let bits = UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: index * floatSize, as: UInt32.self))
        bars.append(Float(bitPattern: bits))
      }
    }
    return bars
  }

  static func mapCodecError(_ error: MC1FFIBindings.MeshSeqCodecError) -> MeshSeqCodecError {
    switch error {
    case .Unsupported:
      .unsupported
    case .Damaged:
      .damaged
    }
  }

  private static func strictPastedRawPayload(fromText text: String) throws -> Data {
    guard text.contains(textPrefix),
          let rawPayload = meshSeqRawPayload(text: text) else {
      throw MeshSeqCodecError.damaged
    }
    return rawPayload
  }
}
