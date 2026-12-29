import ActivityKit
import Foundation

struct MeshStatusAttributes: ActivityAttributes {
  let deviceName: String

  /// Stable per-radio identity used to match a same-device reconnect (deviceName is a
  /// user-editable display value, not an identity axis). Optional so an activity persisted
  /// by an older build, whose attributes had no radioID, still decodes after an app update.
  let radioID: UUID?

  struct ContentState: Codable, Hashable {
    enum PrimaryMetric: Equatable, Sendable {
      case unread(Int)
      case failedSend(FailedSendSummary)
      case packetRate
      case disconnected
    }

    enum SecondaryMetric: Equatable, Sendable {
      case failedSend(FailedSendSummary)
      case packetRate
    }

    private static let statusURL = URL(string: "meshcoreone://status")!
    private static let chatsURL = URL(string: "meshcoreone://chats")!

    var isConnected: Bool
    var batteryPercent: Int?
    /// `nil` pauses the packet rate display while the device is locked.
    var packetsPerMinute: Int?
    var unreadCount: Int
    var disconnectedDate: Date?
    /// Optional so persisted activity state without this field still decodes.
    var failedSends: FailedSendSummary?

    var showsBattery: Bool {
      isConnected && batteryPercent != nil
    }

    var showsUnread: Bool {
      isConnected && unreadCount > 0
    }

    var showsFailedSend: Bool {
      isConnected && (failedSends?.count ?? 0) > 0
    }

    var primaryMetric: PrimaryMetric {
      if showsUnread {
        return .unread(unreadCount)
      }
      if showsFailedSend, let failedSends {
        return .failedSend(failedSends)
      }
      return isConnected ? .packetRate : .disconnected
    }

    var secondaryMetric: SecondaryMetric? {
      if showsUnread, showsFailedSend, let failedSends {
        return .failedSend(failedSends)
      }
      if showsUnread || showsFailedSend {
        return .packetRate
      }
      return nil
    }

    var widgetURL: URL {
      if showsFailedSend, !showsUnread,
         let failedSends, failedSends.count == 1,
         let contactID = failedSends.newestContactID,
         let directURL = URL(string: "meshcoreone://chats/direct/\(contactID.uuidString)") {
        return directURL
      }
      if showsFailedSend || showsUnread {
        return Self.chatsURL
      }
      return Self.statusURL
    }

    var antennaIconName: String {
      isConnected
        ? "antenna.radiowaves.left.and.right"
        : "antenna.radiowaves.left.and.right.slash"
    }
  }
}

struct FailedSendSummary: Codable, Hashable, Sendable {
  var count: Int
  var repeatsHeard: Int
  var newestContactID: UUID?
}
