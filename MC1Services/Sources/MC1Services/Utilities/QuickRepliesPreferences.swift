import Foundation
internal import MC1FFIBindings

public struct QuickRepliesPreferences: Codable, Sendable, Equatable {
  public var templates: [QuickReplyTemplate]
  public var pathFormat: QuickReplyPathFormat

  private enum CodingKeys: String, CodingKey {
    case templates
    case pathFormat
  }

  private struct LossyTemplate: Decodable {
    let value: QuickReplyTemplate?

    init(from decoder: Decoder) throws {
      value = try? QuickReplyTemplate(from: decoder)
    }
  }

  var codecValue: MC1FFIBindings.QuickRepliesPreferences {
    MC1FFIBindings.QuickRepliesPreferences(
      templates: templates.map(\.codecValue),
      pathFormat: pathFormat.codecValue
    )
  }

  init(codec: MC1FFIBindings.QuickRepliesPreferences) {
    templates = codec.templates.map(QuickReplyTemplate.init(codec:))
    pathFormat = QuickReplyPathFormat(codec: codec.pathFormat)
  }

  public init(templates: [QuickReplyTemplate], pathFormat: QuickReplyPathFormat) {
    self.templates = templates
    self.pathFormat = pathFormat
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    pathFormat = (try? container.decodeIfPresent(QuickReplyPathFormat.self, forKey: .pathFormat)) ?? .default
    if let lossy = try? container.decodeIfPresent([LossyTemplate].self, forKey: .templates) {
      templates = lossy.compactMap(\.value)
    } else {
      templates = Self.defaultTemplates
    }
  }

  public static let `default` = QuickRepliesPreferences(
    codec: MC1FFIBindings.defaultQuickRepliesPreferences()
  )

  public static var defaultTemplates: [QuickReplyTemplate] {
    Self.default.templates
  }

  public func encodedJSON() -> String {
    MC1FFIBindings.encodeQuickRepliesPreferencesJson(prefs: codecValue)
  }

  public static func decodeJSON(_ raw: String) -> QuickRepliesPreferences? {
    MC1FFIBindings.decodeQuickRepliesPreferencesJson(raw: raw).map(QuickRepliesPreferences.init(codec:))
  }

  private static let ackSignalTemplateID = UUID(uuidString: "A1E0B4C2-1002-4D8E-9A11-000000000002")!

  private static let legacyAckSignalSegments: [QuickReplySegment] = [
    .text("ack "),
    .token(.path),
    .text(" ("),
    .token(.hops),
    .text(", "),
    .token(.snr),
    .text(")")
  ]

  public func replacingUnmodifiedAckSignalTemplate() -> QuickRepliesPreferences {
    guard let replacement = Self.defaultTemplates.first(where: { $0.id == Self.ackSignalTemplateID }),
          let index = templates.firstIndex(where: {
            $0.id == Self.ackSignalTemplateID && $0.segments == Self.legacyAckSignalSegments
          }) else {
      return self
    }
    var updated = self
    updated.templates[index] = replacement
    return updated
  }
}
