import CoreLocation
import Foundation
import MC1Services

#if DEBUG
  enum LaunchRoute: Equatable, Sendable {
    enum ContactAction: Equatable, Sendable {
      case admin
      case telemetry
      case joinRoom
    }

    private enum LaunchFlag {
      static let flag = "--route"
      static let equalsPrefix = "--route="
      static let pathSeparator: Character = "/"
      static let coordinateSeparator: Character = ","
      static let hashtagPrefix = "#"
      static let latitudeRange = -90.0...90.0
      static let longitudeRange = -180.0...180.0
    }

    case tab(AppTab)
    case channel(String)
    case directMessage(String)
    case room(String)
    case discovery
    case watchlist
    case contact(query: String, typeFilter: ContactType?, action: ContactAction?)
    case mapCoordinate(latitude: Double, longitude: Double)
    case tool(ToolSelection)
    case setting(SettingsDetail)

    static func parse(arguments: [String]) -> LaunchRoute? {
      var rawValue: String?
      var index = arguments.startIndex
      while index < arguments.endIndex {
        let arg = arguments[index]
        if arg == LaunchFlag.flag {
          let next = arguments.index(after: index)
          guard next < arguments.endIndex else { return nil }
          rawValue = arguments[next]
          break
        }
        if arg.hasPrefix(LaunchFlag.equalsPrefix) {
          rawValue = String(arg.dropFirst(LaunchFlag.equalsPrefix.count))
          break
        }
        index = arguments.index(after: index)
      }

      guard let rawValue else { return nil }
      return parse(routeString: rawValue)
    }

    static func parse(routeString: String) -> LaunchRoute? {
      let trimmed = routeString
        .trimmingCharacters(in: .whitespacesAndNewlines)
        .trimmingCharacters(in: CharacterSet(charactersIn: String(LaunchFlag.pathSeparator)))
      guard !trimmed.isEmpty else { return nil }

      let segments = trimmed
        .split(separator: LaunchFlag.pathSeparator, omittingEmptySubsequences: true)
        .map { String($0).trimmingCharacters(in: .whitespacesAndNewlines) }
        .filter { !$0.isEmpty }
      guard let root = segments.first?.lowercased() else { return nil }

      switch root {
      case "chats":
        return parseChatsRoute(segments: segments)
      case "nodes", "contacts":
        return parseNodesRoute(segments: segments)
      case "repeater-admin":
        guard segments.count == 2 else { return nil }
        return .contact(query: segments[1], typeFilter: .repeater, action: .admin)
      case "map":
        return parseMapRoute(segments: segments)
      case "tools":
        return parseToolsRoute(segments: segments)
      case "settings":
        return parseSettingsRoute(segments: segments)
      default:
        return nil
      }
    }

    static func matchChannel(query: String, in channels: [ChannelDTO]) -> ChannelDTO? {
      let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !trimmed.isEmpty else { return nil }

      if let slotIndex = UInt8(trimmed),
         let match = channels.first(where: { $0.slotIndex == slotIndex }) {
        return match
      }

      let normalizedQuery = normalizeName(trimmed, stripLeadingHashtag: true)
      if let exact = channels.first(where: { normalizeName($0.name, stripLeadingHashtag: true) == normalizedQuery }) {
        return exact
      }
      if let prefix = channels.first(where: { normalizeName($0.name, stripLeadingHashtag: true).hasPrefix(normalizedQuery) }) {
        return prefix
      }
      return channels.first(where: { normalizeName($0.name, stripLeadingHashtag: true).contains(normalizedQuery) })
    }

    static func matchContact(
      query: String,
      typeFilter: ContactType?,
      in contacts: [ContactDTO]
    ) -> ContactDTO? {
      let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !trimmed.isEmpty else { return nil }

      let routable = contacts.filter { !$0.isVirtualLocalCli }
      let filtered = if let typeFilter {
        routable.filter { $0.type == typeFilter }
      } else {
        routable
      }
      let pool = filtered.isEmpty && typeFilter == nil ? routable : filtered
      guard !pool.isEmpty else { return nil }

      let normalizedQuery = normalizeName(trimmed, stripLeadingHashtag: false)
      let hexQuery = trimmed.lowercased()

      if let exact = pool.first(where: {
        normalizeName($0.displayName, stripLeadingHashtag: false) == normalizedQuery
          || normalizeName($0.name, stripLeadingHashtag: false) == normalizedQuery
      }) {
        return exact
      }
      if let prefix = pool.first(where: {
        normalizeName($0.displayName, stripLeadingHashtag: false).hasPrefix(normalizedQuery)
          || normalizeName($0.name, stripLeadingHashtag: false).hasPrefix(normalizedQuery)
      }) {
        return prefix
      }
      if let keyMatch = pool.first(where: { hexString($0.publicKey).hasPrefix(hexQuery) }) {
        return keyMatch
      }
      return pool.first(where: {
        normalizeName($0.displayName, stripLeadingHashtag: false).contains(normalizedQuery)
          || normalizeName($0.name, stripLeadingHashtag: false).contains(normalizedQuery)
      })
    }

    static func matchRoomSession(
      query: String,
      in sessions: [RemoteNodeSessionDTO]
    ) -> RemoteNodeSessionDTO? {
      let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !trimmed.isEmpty else { return nil }

      let rooms = sessions.filter { $0.role == .roomServer }
      guard !rooms.isEmpty else { return nil }

      let normalizedQuery = normalizeName(trimmed, stripLeadingHashtag: false)
      let hexQuery = trimmed.lowercased()

      if let exact = rooms.first(where: { normalizeName($0.name, stripLeadingHashtag: false) == normalizedQuery }) {
        return exact
      }
      if let prefix = rooms.first(where: { normalizeName($0.name, stripLeadingHashtag: false).hasPrefix(normalizedQuery) }) {
        return prefix
      }
      if let keyMatch = rooms.first(where: { hexString($0.publicKey).hasPrefix(hexQuery) }) {
        return keyMatch
      }
      return rooms.first(where: { normalizeName($0.name, stripLeadingHashtag: false).contains(normalizedQuery) })
    }

    private static func parseChatsRoute(segments: [String]) -> LaunchRoute? {
      guard segments.count > 1 else { return .tab(.chats) }
      guard segments.count == 3 else { return nil }
      switch segments[1].lowercased() {
      case "channel":
        return .channel(segments[2])
      case "dm", "direct":
        return .directMessage(segments[2])
      case "room":
        return .room(segments[2])
      default:
        return nil
      }
    }

    private static func parseNodesRoute(segments: [String]) -> LaunchRoute? {
      guard segments.count > 1 else { return .tab(.nodes) }
      let sub = segments[1].lowercased()
      if segments.count == 2 {
        switch sub {
        case "discovery":
          return .discovery
        case "watchlist":
          return .watchlist
        default:
          return nil
        }
      }
      guard segments.count == 3 || segments.count == 4 else { return nil }
      let typeFilter: ContactType?
      switch sub {
      case "contact":
        typeFilter = nil
      case "repeater":
        typeFilter = .repeater
      case "room":
        typeFilter = .room
      case "sensor":
        typeFilter = .sensor
      default:
        return nil
      }

      if segments.count == 3 {
        return .contact(query: segments[2], typeFilter: typeFilter, action: nil)
      }
      switch segments[3].lowercased() {
      case "admin":
        return .contact(query: segments[2], typeFilter: typeFilter, action: .admin)
      case "telemetry":
        return .contact(query: segments[2], typeFilter: typeFilter, action: .telemetry)
      case "join":
        return .contact(query: segments[2], typeFilter: typeFilter ?? .room, action: .joinRoom)
      default:
        return nil
      }
    }

    private static func parseMapRoute(segments: [String]) -> LaunchRoute? {
      guard segments.count > 1 else { return .tab(.map) }
      guard segments.count == 2 else { return nil }
      let parts = segments[1].split(separator: LaunchFlag.coordinateSeparator, omittingEmptySubsequences: false)
      guard parts.count == 2,
            let latitude = Double(parts[0].trimmingCharacters(in: .whitespaces)),
            let longitude = Double(parts[1].trimmingCharacters(in: .whitespaces)),
            LaunchFlag.latitudeRange.contains(latitude),
            LaunchFlag.longitudeRange.contains(longitude) else {
        return nil
      }
      return .mapCoordinate(latitude: latitude, longitude: longitude)
    }

    private static func parseToolsRoute(segments: [String]) -> LaunchRoute? {
      guard segments.count > 1 else { return .tab(.tools) }
      guard segments.count == 2 else { return nil }
      switch segments[1].lowercased() {
      case "trace-path", "trace":
        return .tool(.tracePath)
      case "line-of-sight", "los":
        return .tool(.lineOfSight)
      case "rx-log":
        return .tool(.rxLog)
      case "live-map":
        return .tool(.liveMap)
      case "noise-floor":
        return .tool(.noiseFloor)
      case "node-discovery":
        return .tool(.nodeDiscovery)
      case "cli":
        return .tool(.cli)
      default:
        return nil
      }
    }

    private static func parseSettingsRoute(segments: [String]) -> LaunchRoute? {
      guard segments.count > 1 else { return .tab(.settings) }
      guard segments.count == 2 else { return nil }
      switch segments[1].lowercased() {
      case "device-info":
        return .setting(.deviceInfo)
      case "radio":
        return .setting(.radio)
      case "location":
        return .setting(.location)
      case "connection":
        return .setting(.connection)
      case "advanced":
        return .setting(.advanced)
      case "notifications":
        return .setting(.notifications)
      case "chats":
        return .setting(.chats)
      case "blocks-and-filters", "blocks":
        return .setting(.blocksAndFilters)
      case "appearance":
        return .setting(.appearance)
      case "maps":
        return .setting(.maps)
      case "language":
        return .setting(.language)
      case "backup":
        return .setting(.backup)
      case "support":
        return .setting(.support)
      case "feedback":
        return .setting(.feedback)
      default:
        return nil
      }
    }

    private static func normalizeName(_ value: String, stripLeadingHashtag: Bool) -> String {
      var normalized = value.trimmingCharacters(in: .whitespacesAndNewlines)
      if stripLeadingHashtag, normalized.hasPrefix(LaunchFlag.hashtagPrefix) {
        normalized = String(normalized.dropFirst(LaunchFlag.hashtagPrefix.count))
      }
      return normalized.folding(options: [.caseInsensitive, .diacriticInsensitive], locale: .current)
    }

    private static func hexString(_ data: Data) -> String {
      data.map { String(format: "%02x", $0) }.joined()
    }
  }

  extension ProcessInfo {
    var launchRoute: LaunchRoute? {
      LaunchRoute.parse(arguments: arguments)
    }
  }
#endif
