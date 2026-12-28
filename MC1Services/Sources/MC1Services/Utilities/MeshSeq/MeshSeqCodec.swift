import Foundation
internal import MC1FFIBindings

public enum MeshSeqCodec: Sendable {
  public static let textPrefix = "sq1:"
  public static let formatByte: UInt8 = 0x44
  public static let maximumInspectableBodyChars = 240

  enum PastedParse: Sendable {
    case decoded(canonicalText: String, rawPayload: Data, song: MeshSeqSong)
    case oversized(cleanedBodyCount: Int)
  }

  enum CanonicalBase91Body: Sendable {
    case valid(cleanedBody: String, rawPayload: Data)
    case oversized(cleanedBodyCount: Int)
    case invalid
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
    guard let rawPayload = try? rawPayload(fromText: text) else { return nil }
    return MeshSeqV4Decoder.extractTitleMessage(from: rawPayload)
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
    let raw = try strictPastedRawPayload(fromText: text)
    _ = try MeshSeqV4Decoder.decode(
      payload: raw,
      maxTotalExpandedEvents: MeshSeqV4Decoder.defaultSynchronousEventCap
    )
    return raw
  }

  static func parsePasted(_ text: String) -> PastedParse? {
    guard text.contains(textPrefix) else { return nil }
    switch extractCanonicalPastedBody(from: text, maximumBodyChars: maximumInspectableBodyChars) {
    case let .oversized(count):
      return .oversized(cleanedBodyCount: count)
    case .invalid:
      return nil
    case let .valid(cleanedBody, raw):
      guard let song = decodeSynchronousSong(from: raw) else {
        return nil
      }
      return .decoded(canonicalText: textPrefix + cleanedBody, rawPayload: raw, song: song)
    }
  }

  static func decodeSynchronousSong(from rawPayload: Data) -> MeshSeqSong? {
    try? MeshSeqV4Decoder.decode(
      payload: rawPayload,
      maxTotalExpandedEvents: MeshSeqV4Decoder.defaultSynchronousEventCap
    )
  }

  private static func strictPastedRawPayload(fromText text: String) throws -> Data {
    switch extractCanonicalPastedBody(from: text, maximumBodyChars: nil) {
    case let .valid(_, rawPayload):
      rawPayload
    case .oversized, .invalid:
      throw MeshSeqCodecError.damaged
    }
  }

  private static func extractCanonicalPastedBody(
    from text: String,
    maximumBodyChars: Int?
  ) -> CanonicalBase91Body {
    guard let parsed = parseMeshSeqPasted(
      text: text,
      maxBodyBytes: maximumBodyChars.map { UInt32(clamping: max(0, $0)) }
    ) else {
      return .invalid
    }
    switch parsed {
    case let .valid(canonicalText, rawPayload):
      return .valid(
        cleanedBody: String(canonicalText.dropFirst(textPrefix.count)),
        rawPayload: rawPayload
      )
    case let .oversized(cleanedBodyBytes):
      return .oversized(cleanedBodyCount: Int(cleanedBodyBytes))
    }
  }
}
