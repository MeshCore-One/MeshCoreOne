import Foundation
internal import MC1FFIBindings

public enum QuickReplyMeasurementSystem: Sendable, Equatable, Hashable {
  case metric
  case imperial

  var ffiValue: MC1FFIBindings.MeasurementSystem {
    switch self {
    case .metric: .metric
    case .imperial: .imperial
    }
  }

  public static func forLocale(_ locale: Locale) -> QuickReplyMeasurementSystem {
    switch MC1FFIBindings.measurementSystemForLocale(localeTag: locale.identifier) {
    case .metric: .metric
    case .imperial: .imperial
    }
  }
}

// swiftformat:disable redundantRawValues
public enum QuickReplyTemplateKind: String, Codable, Sendable, CaseIterable, Hashable {
  // swiftlint:disable redundant_string_enum_value
  case messageReply = "messageReply"
  case quickMessage = "quickMessage"
  // swiftlint:enable redundant_string_enum_value

  var codecValue: QuickReplyCodecTemplateKind {
    switch self {
    case .messageReply: .messageReply
    case .quickMessage: .quickMessage
    }
  }

  init(codec: QuickReplyCodecTemplateKind) {
    switch codec {
    case .messageReply: self = .messageReply
    case .quickMessage: self = .quickMessage
    }
  }
}

public enum QuickReplyPathSeparator: String, Codable, Sendable, CaseIterable, Hashable {
  // swiftlint:disable redundant_string_enum_value
  case comma = "comma"
  case arrow = "arrow"
  case space = "space"
  // swiftlint:enable redundant_string_enum_value

  var codecValue: QuickReplyCodecPathSeparator {
    switch self {
    case .comma: .comma
    case .arrow: .arrow
    case .space: .space
    }
  }

  init(codec: QuickReplyCodecPathSeparator) {
    switch codec {
    case .comma: self = .comma
    case .arrow: self = .arrow
    case .space: self = .space
    }
  }

  public var string: String {
    switch self {
    case .comma: ","
    case .arrow: " → "
    case .space: " "
    }
  }
}

public enum QuickReplyZeroHopStyle: String, Codable, Sendable, CaseIterable, Hashable {
  // swiftlint:disable redundant_string_enum_value
  case direct = "direct"
  case zeroHop = "zeroHop"
  // swiftlint:enable redundant_string_enum_value

  var codecValue: QuickReplyCodecZeroHopStyle {
    switch self {
    case .direct: .direct
    case .zeroHop: .zeroHop
    }
  }

  init(codec: QuickReplyCodecZeroHopStyle) {
    switch codec {
    case .direct: self = .direct
    case .zeroHop: self = .zeroHop
    }
  }

  public var wireText: String {
    switch self {
    case .direct: "direct"
    case .zeroHop: "0-hop"
    }
  }
}

public enum QuickReplyToken: String, Codable, Sendable, CaseIterable, Hashable {
  // swiftlint:disable redundant_string_enum_value
  case path = "path"
  case sender = "sender"
  case hops = "hops"
  case snr = "snr"
  case rssi = "rssi"
  case lastHop = "lastHop"
  case lastHopName = "lastHopName"
  case firstHop = "firstHop"
  case firstHopName = "firstHopName"
  case msgTime = "msgTime"
  case arrivals = "arrivals"
  case time = "time"
  case utc = "utc"
  case date = "date"
  case battery = "battery"
  case voltage = "voltage"
  case region = "region"
  case grid = "grid"
  case coords = "coords"
  case altitude = "altitude"
  // swiftlint:enable redundant_string_enum_value

  var codecValue: QuickReplyCodecToken {
    switch self {
    case .path: .path
    case .sender: .sender
    case .hops: .hops
    case .snr: .snr
    case .rssi: .rssi
    case .lastHop: .lastHop
    case .lastHopName: .lastHopName
    case .firstHop: .firstHop
    case .firstHopName: .firstHopName
    case .msgTime: .msgTime
    case .arrivals: .arrivals
    case .time: .time
    case .utc: .utc
    case .date: .date
    case .battery: .battery
    case .voltage: .voltage
    case .region: .region
    case .grid: .grid
    case .coords: .coords
    case .altitude: .altitude
    }
  }

  init(codec: QuickReplyCodecToken) {
    switch codec {
    case .path: self = .path
    case .sender: self = .sender
    case .hops: self = .hops
    case .snr: self = .snr
    case .rssi: self = .rssi
    case .lastHop: self = .lastHop
    case .lastHopName: self = .lastHopName
    case .firstHop: self = .firstHop
    case .firstHopName: self = .firstHopName
    case .msgTime: self = .msgTime
    case .arrivals: self = .arrivals
    case .time: self = .time
    case .utc: self = .utc
    case .date: self = .date
    case .battery: self = .battery
    case .voltage: self = .voltage
    case .region: self = .region
    case .grid: self = .grid
    case .coords: self = .coords
    case .altitude: self = .altitude
    }
  }

  private var metadata: QuickReplyTokenMetadata {
    MC1FFIBindings.quickReplyTokenMetadata(token: codecValue)
  }

  public var requiresPath: Bool {
    metadata.requiresPath
  }

  public var requiresMessageContext: Bool {
    metadata.requiresMessageContext
  }

  public var requiresLocation: Bool {
    metadata.requiresLocation
  }

  public var requiresBattery: Bool {
    metadata.requiresBattery
  }

  public var usesCurrentTime: Bool {
    metadata.usesCurrentTime
  }

  public var placeholder: String {
    metadata.placeholder
  }

  public static var orderedTokens: [QuickReplyToken] {
    MC1FFIBindings.allQuickReplyTokens().map(QuickReplyToken.init(codec:))
  }

  public static func availableTokens(for kind: QuickReplyTemplateKind) -> [QuickReplyToken] {
    MC1FFIBindings.availableQuickReplyTokens(kind: kind.codecValue).map(QuickReplyToken.init(codec:))
  }
}

// swiftformat:enable redundantRawValues

public enum QuickReplySegment: Codable, Sendable, Equatable, Hashable {
  case text(String)
  case token(QuickReplyToken)

  private enum CodingKeys: String, CodingKey {
    case type
    case value
  }

  // swiftformat:disable redundantRawValues
  private enum SegmentKind: String, Codable {
    // swiftlint:disable redundant_string_enum_value
    case text = "text"
    case token = "token"
    // swiftlint:enable redundant_string_enum_value
  }

  // swiftformat:enable redundantRawValues

  var codecValue: MC1FFIBindings.QuickReplySegment {
    switch self {
    case let .text(text): .text(value: text)
    case let .token(token): .token(value: token.codecValue)
    }
  }

  init(codec: MC1FFIBindings.QuickReplySegment) {
    switch codec {
    case let .text(value): self = .text(value)
    case let .token(value): self = .token(QuickReplyToken(codec: value))
    }
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    let kind = try container.decode(SegmentKind.self, forKey: .type)
    switch kind {
    case .text:
      self = try .text(container.decode(String.self, forKey: .value))
    case .token:
      let rawToken = try container.decode(String.self, forKey: .value)
      guard let token = QuickReplyToken(rawValue: rawToken) else {
        throw DecodingError.dataCorruptedError(
          forKey: .value,
          in: container,
          debugDescription: "Unknown QuickReplyToken raw value: \(rawToken)"
        )
      }
      self = .token(token)
    }
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    switch self {
    case let .text(text):
      try container.encode(SegmentKind.text, forKey: .type)
      try container.encode(text, forKey: .value)
    case let .token(token):
      try container.encode(SegmentKind.token, forKey: .type)
      try container.encode(token.rawValue, forKey: .value)
    }
  }
}

public struct QuickReplyPathFormat: Codable, Sendable, Equatable, Hashable {
  public var separator: QuickReplyPathSeparator
  public var uppercaseHex: Bool
  public var zeroHopStyle: QuickReplyZeroHopStyle

  public static let `default` = QuickReplyPathFormat(
    codec: MC1FFIBindings.defaultQuickRepliesPreferences().pathFormat
  )

  private enum CodingKeys: String, CodingKey {
    case separator
    case uppercaseHex
    case zeroHopStyle
  }

  var codecValue: MC1FFIBindings.QuickReplyPathFormat {
    MC1FFIBindings.QuickReplyPathFormat(
      separator: separator.codecValue,
      uppercaseHex: uppercaseHex,
      zeroHopStyle: zeroHopStyle.codecValue
    )
  }

  init(codec: MC1FFIBindings.QuickReplyPathFormat) {
    separator = QuickReplyPathSeparator(codec: codec.separator)
    uppercaseHex = codec.uppercaseHex
    zeroHopStyle = QuickReplyZeroHopStyle(codec: codec.zeroHopStyle)
  }

  public init(
    separator: QuickReplyPathSeparator = .comma,
    uppercaseHex: Bool = true,
    zeroHopStyle: QuickReplyZeroHopStyle = .direct
  ) {
    self.separator = separator
    self.uppercaseHex = uppercaseHex
    self.zeroHopStyle = zeroHopStyle
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    separator = (try? container.decodeIfPresent(String.self, forKey: .separator))
      .flatMap(QuickReplyPathSeparator.init(rawValue:)) ?? Self.default.separator
    uppercaseHex = (try? container.decodeIfPresent(Bool.self, forKey: .uppercaseHex))
      ?? Self.default.uppercaseHex
    zeroHopStyle = (try? container.decodeIfPresent(String.self, forKey: .zeroHopStyle))
      .flatMap(QuickReplyZeroHopStyle.init(rawValue:)) ?? Self.default.zeroHopStyle
  }
}

public struct QuickReplyTemplate: Identifiable, Codable, Sendable, Equatable, Hashable {
  public let id: UUID
  public var kind: QuickReplyTemplateKind
  public var segments: [QuickReplySegment]

  private enum CodingKeys: String, CodingKey {
    case id
    case kind
    case segments
  }

  var codecValue: MC1FFIBindings.QuickReplyTemplate {
    MC1FFIBindings.QuickReplyTemplate(
      id: id.uuidString,
      kind: kind.codecValue,
      segments: segments.map(\.codecValue)
    )
  }

  init(codec: MC1FFIBindings.QuickReplyTemplate) {
    id = UUID(uuidString: codec.id) ?? UUID()
    kind = QuickReplyTemplateKind(codec: codec.kind)
    segments = codec.segments.map(QuickReplySegment.init(codec:))
  }

  public init(
    id: UUID = UUID(),
    kind: QuickReplyTemplateKind? = nil,
    segments: [QuickReplySegment]
  ) {
    self.id = id
    self.kind = kind ?? (Self.containsMessageContextToken(segments) ? .messageReply : .quickMessage)
    self.segments = segments
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    id = try container.decode(UUID.self, forKey: .id)
    segments = try container.decode([QuickReplySegment].self, forKey: .segments)
    if let rawKind = try container.decodeIfPresent(String.self, forKey: .kind) {
      guard let decodedKind = QuickReplyTemplateKind(rawValue: rawKind) else {
        throw DecodingError.dataCorruptedError(
          forKey: .kind,
          in: container,
          debugDescription: "Unknown QuickReplyTemplateKind raw value: \(rawKind)"
        )
      }
      kind = decodedKind
    } else {
      kind = Self.containsMessageContextToken(segments) ? .messageReply : .quickMessage
    }
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    try container.encode(id, forKey: .id)
    try container.encode(kind.rawValue, forKey: .kind)
    try container.encode(segments, forKey: .segments)
  }

  public func encodedJSON() -> String {
    MC1FFIBindings.encodeQuickReplyTemplateJson(template: codecValue)
  }

  public static func decodeJSON(_ raw: String) -> QuickReplyTemplate? {
    MC1FFIBindings.decodeQuickReplyTemplateJson(raw: raw).map(QuickReplyTemplate.init(codec:))
  }

  public var hasContextTokens: Bool {
    segments.contains { segment in
      if case .token = segment { return true }
      return false
    }
  }

  public var tokens: Set<QuickReplyToken> {
    Set(segments.compactMap { segment in
      if case let .token(token) = segment { return token }
      return nil
    })
  }

  public var requiresPath: Bool {
    segments.contains { segment in
      if case let .token(token) = segment { return token.requiresPath }
      return false
    }
  }

  public var requiresLocation: Bool {
    segments.contains { segment in
      if case let .token(token) = segment { return token.requiresLocation }
      return false
    }
  }

  public var requiresBattery: Bool {
    segments.contains { segment in
      if case let .token(token) = segment { return token.requiresBattery }
      return false
    }
  }

  public var usesCurrentTime: Bool {
    segments.contains { segment in
      if case let .token(token) = segment { return token.usesCurrentTime }
      return false
    }
  }

  public var isEmpty: Bool {
    for segment in segments {
      switch segment {
      case .token:
        return false
      case let .text(text):
        if !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
          return false
        }
      }
    }
    return true
  }

  public var plainText: String {
    segments.compactMap { segment in
      if case let .text(text) = segment { return text }
      return nil
    }.joined()
  }

  private static func containsMessageContextToken(_ segments: [QuickReplySegment]) -> Bool {
    segments.contains { segment in
      if case let .token(token) = segment { return token.requiresMessageContext }
      return false
    }
  }
}

public struct QuickReplyContext: Sendable, Equatable {
  let ffiValue: MC1FFIBindings.QuickReplyContext

  init(ffi: MC1FFIBindings.QuickReplyContext) {
    ffiValue = ffi
  }

  public var hasMessageContext: Bool { ffiValue.hasMessageContext }
  public var senderName: String? { ffiValue.senderName }
  public var pathHops: [String] { ffiValue.pathHops }
  public var isZeroHop: Bool { ffiValue.isZeroHop }
  public var isPathUnavailable: Bool { ffiValue.isPathUnavailable }
  public var snr: Double? { ffiValue.snr }
  public var rssi: Int? { ffiValue.rssi.map(Int.init) }
  public var arrivalCount: Int? { ffiValue.arrivalCount.map(Int.init) }
  public var firstHopName: String? { ffiValue.firstHopName }
  public var lastHopName: String? { ffiValue.lastHopName }
  public var hasConnectedRadio: Bool { ffiValue.hasConnectedRadio }
  public var batteryPercent: Int? { ffiValue.batteryPercent.map(Int.init) }
  public var batteryVoltage: Double? { ffiValue.batteryVoltage }
  public var region: String? { ffiValue.region }
  public var latitude: Double? { ffiValue.latitude }
  public var longitude: Double? { ffiValue.longitude }
  public var altitudeMeters: Double? { ffiValue.altitudeMeters }

  public init(
    senderName: String?,
    pathHops: [String],
    isZeroHop: Bool,
    isPathUnavailable: Bool,
    snr: Double?,
    hasMessageContext: Bool = true,
    rssi: Int? = nil,
    messageReceivedAt: Date? = nil,
    arrivalCount: Int? = nil,
    firstHopName: String? = nil,
    lastHopName: String? = nil,
    hasConnectedRadio: Bool = false,
    batteryPercent: Int? = nil,
    batteryVoltage: Double? = nil,
    region: String? = nil,
    latitude: Double? = nil,
    longitude: Double? = nil,
    altitudeMeters: Double? = nil,
    now: Date = Date(),
    timeZone: TimeZone = .current,
    locale: Locale = .current
  ) {
    let measurementSystem = QuickReplyMeasurementSystem.forLocale(locale).ffiValue
    let nowUnix = Int64(now.timeIntervalSince1970.rounded(.down))
    let nowOffset = Int32(timeZone.secondsFromGMT(for: now))
    let msgUnix = messageReceivedAt.map { Int64($0.timeIntervalSince1970.rounded(.down)) }
    let msgOffset = messageReceivedAt.map { Int32(timeZone.secondsFromGMT(for: $0)) }
    ffiValue = MC1FFIBindings.QuickReplyContext(
      hasMessageContext: hasMessageContext,
      senderName: senderName,
      pathHops: pathHops,
      isZeroHop: isZeroHop,
      isPathUnavailable: isPathUnavailable,
      snr: snr,
      rssi: rssi.map { Int32(clamping: $0) },
      messageReceivedAtUnixSeconds: msgUnix,
      messageReceivedAtUtcOffsetSeconds: msgOffset,
      arrivalCount: arrivalCount.map { Int32(clamping: $0) },
      firstHopName: firstHopName,
      lastHopName: lastHopName,
      hasConnectedRadio: hasConnectedRadio,
      batteryPercent: batteryPercent.map { Int32(clamping: $0) },
      batteryVoltage: batteryVoltage,
      region: region,
      latitude: latitude,
      longitude: longitude,
      altitudeMeters: altitudeMeters,
      nowUnixSeconds: nowUnix,
      nowUtcOffsetSeconds: nowOffset,
      measurementSystem: measurementSystem
    )
  }

  public init(
    senderName: String?,
    isFloodRouted: Bool,
    pathHops: [String],
    isZeroHop: Bool,
    isPathUnavailable: Bool,
    snr: Double?,
    rssi: Int? = nil,
    messageReceivedAt: Date? = nil,
    arrivalCount: Int? = nil,
    firstHopName: String? = nil,
    lastHopName: String? = nil,
    hasConnectedRadio: Bool = false,
    batteryPercent: Int? = nil,
    batteryVoltage: Double? = nil,
    region: String? = nil,
    latitude: Double? = nil,
    longitude: Double? = nil,
    altitudeMeters: Double? = nil,
    now: Date = Date(),
    timeZone: TimeZone = .current,
    locale: Locale = .current
  ) {
    let measurementSystem = QuickReplyMeasurementSystem.forLocale(locale).ffiValue
    let nowUnix = Int64(now.timeIntervalSince1970.rounded(.down))
    let nowOffset = Int32(timeZone.secondsFromGMT(for: now))
    let msgUnix = messageReceivedAt.map { Int64($0.timeIntervalSince1970.rounded(.down)) }
    let msgOffset = messageReceivedAt.map { Int32(timeZone.secondsFromGMT(for: $0)) }
    let routing = QuickReplyRoutingInput(
      senderName: senderName,
      isFloodRouted: isFloodRouted,
      pathHops: pathHops,
      isZeroHop: isZeroHop,
      isPathUnavailable: isPathUnavailable,
      snr: snr,
      rssi: rssi.map { Int32(clamping: $0) },
      messageReceivedAtUnixSeconds: msgUnix,
      messageReceivedAtUtcOffsetSeconds: msgOffset,
      arrivalCount: arrivalCount.map { Int32(clamping: $0) },
      firstHopName: firstHopName,
      lastHopName: lastHopName
    )
    let environment = QuickReplyEnvironmentInput(
      hasConnectedRadio: hasConnectedRadio,
      batteryPercent: batteryPercent.map { Int32(clamping: $0) },
      batteryVoltage: batteryVoltage,
      region: region,
      latitude: latitude,
      longitude: longitude,
      altitudeMeters: altitudeMeters,
      nowUnixSeconds: nowUnix,
      nowUtcOffsetSeconds: nowOffset,
      measurementSystem: measurementSystem
    )
    ffiValue = MC1FFIBindings.makeQuickReplyContextFromRouting(routing: routing, environment: environment)
  }

  public static func standalone(
    hasConnectedRadio: Bool = false,
    batteryPercent: Int? = nil,
    batteryVoltage: Double? = nil,
    region: String? = nil,
    latitude: Double? = nil,
    longitude: Double? = nil,
    altitudeMeters: Double? = nil,
    now: Date = Date(),
    timeZone: TimeZone = .current,
    locale: Locale = .current
  ) -> QuickReplyContext {
    let measurementSystem = QuickReplyMeasurementSystem.forLocale(locale).ffiValue
    let nowUnix = Int64(now.timeIntervalSince1970.rounded(.down))
    let nowOffset = Int32(timeZone.secondsFromGMT(for: now))
    let environment = QuickReplyEnvironmentInput(
      hasConnectedRadio: hasConnectedRadio,
      batteryPercent: batteryPercent.map { Int32(clamping: $0) },
      batteryVoltage: batteryVoltage,
      region: region,
      latitude: latitude,
      longitude: longitude,
      altitudeMeters: altitudeMeters,
      nowUnixSeconds: nowUnix,
      nowUtcOffsetSeconds: nowOffset,
      measurementSystem: measurementSystem
    )
    return QuickReplyContext(
      ffi: MC1FFIBindings.makeStandaloneQuickReplyContext(environment: environment)
    )
  }

  public static func sample(
    for kind: QuickReplyTemplateKind,
    timeZone: TimeZone = .current,
    locale: Locale = .current
  ) -> QuickReplyContext {
    let offset = Int32(timeZone.secondsFromGMT(for: Date()))
    let measurementSystem = QuickReplyMeasurementSystem.forLocale(locale).ffiValue
    return QuickReplyContext(
      ffi: MC1FFIBindings.sampleQuickReplyContext(
        kind: kind.codecValue,
        utcOffsetSeconds: offset,
        measurementSystem: measurementSystem
      )
    )
  }
}

public enum QuickReplyTextCodec {
  public static func formatForEditor(_ segments: [QuickReplySegment]) -> String {
    MC1FFIBindings.formatQuickReplyForEditor(segments: segments.map(\.codecValue))
  }

  public static func parse(
    _ text: String,
    allowedTokens: [QuickReplyToken] = QuickReplyToken.allCases
  ) -> [QuickReplySegment] {
    let allowed: [QuickReplyCodecToken]? = Set(allowedTokens).count == QuickReplyToken.allCases.count
      ? nil
      : allowedTokens.map(\.codecValue)
    return MC1FFIBindings.parseQuickReplyText(text: text, allowedTokens: allowed)
      .map(QuickReplySegment.init(codec:))
  }
}

public enum QuickReplyResolver {
  public enum Resolution: Sendable, Equatable {
    case resolved(String)
    case unavailable(QuickReplyToken?)

    init(ffi: MC1FFIBindings.QuickReplyResolution) {
      switch ffi {
      case let .resolved(text):
        self = .resolved(text)
      case let .unavailable(missingToken):
        self = .unavailable(missingToken.map(QuickReplyToken.init(codec:)))
      }
    }

    public var text: String? {
      guard case let .resolved(value) = self else { return nil }
      return value
    }
  }

  public static func resolve(
    _ template: QuickReplyTemplate,
    context: QuickReplyContext,
    format: QuickReplyPathFormat
  ) -> String? {
    MC1FFIBindings.resolveQuickReply(
      template: template.codecValue,
      context: context.ffiValue,
      format: format.codecValue
    )
  }

  public static func resolveDetailed(
    _ template: QuickReplyTemplate,
    context: QuickReplyContext,
    format: QuickReplyPathFormat
  ) -> Resolution {
    Resolution(
      ffi: MC1FFIBindings.resolveQuickReplyDetailed(
        template: template.codecValue,
        context: context.ffiValue,
        format: format.codecValue
      )
    )
  }

  public static func resolveSegmentsDetailed(
    _ segments: [QuickReplySegment],
    context: QuickReplyContext,
    format: QuickReplyPathFormat
  ) -> Resolution {
    Resolution(
      ffi: MC1FFIBindings.resolveQuickReplySegmentsDetailed(
        segments: segments.map(\.codecValue),
        context: context.ffiValue,
        format: format.codecValue
      )
    )
  }
}
