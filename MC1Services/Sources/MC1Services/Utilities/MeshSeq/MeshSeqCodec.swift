import Foundation
internal import MC1FFIBindings

public enum MeshSeqCodec: Sendable {
  public static let textPrefix = "sq1:"
  static let textPrefixUTF8: [UInt8] = [0x73, 0x71, 0x31, 0x3A]
  public static let formatByte: UInt8 = 0x44
  public static let maximumInspectableBodyChars = 240

  public static func containsTextPrefix(_ text: String) -> Bool {
    var matched = 0
    for byte in text.utf8 {
      switch (matched, byte) {
      case (3, 0x3A): return true
      case (2, 0x31): matched = 3
      case (1, 0x71): matched = 2
      case (_, 0x73): matched = 1
      default: matched = 0
      }
    }
    return false
  }

  public static func isMeshSeqText(_ text: String) -> Bool {
    if case .valid = inspectPasted(text) {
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
    return .sequence(parsed.matches[0].summary)
  }

  public static func parse(bytes: Data) -> MeshSeqSummary? {
    guard let record = parseMeshSeqBytes(bytes: bytes) else { return nil }
    return makeSummary(from: record, payloadBytes: bytes)
  }

  public static func content(fromBytes bytes: Data) -> MeshSeqContent? {
    parse(bytes: bytes).map(MeshSeqContent.sequence)
  }

  public static func fastSummary(bytes: Data, fallbackTitle: String) -> String? {
    fastMeshSeqSummaryBytes(bytes: bytes, fallbackTitle: fallbackTitle)
  }

  public static func text(fromPayload payload: Data) -> String {
    textPrefix + encodeBase91(data: payload)
  }

  /// Returns `nil` for non-`sq1:` text; otherwise whether the canonical `sq1:` string fits `maxBytes`.
  public static func unicastDraftCanSend(_ text: String, maxBytes: Int) -> Bool? {
    switch inspectPasted(text) {
    case nil:
      nil
    case .oversized:
      false
    case let .valid(canonical, _):
      canonical.utf8.count <= maxBytes
    }
  }

  /// Base91-only extraction of validated `sq1` bytes.
  public static func rawPayload(fromText text: String) throws -> Data {
    guard case let .valid(_, rawPayload) = inspectPasted(text) else {
      throw MeshSeqCodecError.damaged
    }
    return rawPayload
  }

  static func inspectPasted(_ text: String) -> MeshSeqPastedBody? {
    guard containsTextPrefix(text) else {
      return nil
    }
    return inspectMeshSeqPasted(
      text: text,
      maxBodyBytes: UInt32(clamping: maximumInspectableBodyChars)
    )
  }

  static func makeSummary(from record: MeshSeqSummaryRecord, payloadBytes: Data? = nil) -> MeshSeqSummary {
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
      waveformBars: decodeWaveformBars(from: record.waveformBarsF32Le),
      payloadBytes: payloadBytes
    )
  }

  static func decodeWaveformBars(from data: Data) -> [Float] {
    MeshSeqSynth.decodeSamples(fromF32LE: data)
  }
}
