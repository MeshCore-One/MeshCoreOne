import Foundation
import UserNotifications

public extension NotificationService {
  @MainActor
  struct SystemOperations {
    private static var hasApplicationBundle: Bool {
      Bundle.main.bundleIdentifier != nil || Bundle.main.bundleURL.pathExtension == "app"
    }

    private static let liveAddNotificationRequest: @MainActor (UNNotificationRequest) async throws -> Void = { request in
      guard hasApplicationBundle else { return }
      try await UNUserNotificationCenter.current().add(request)
    }

    private static let liveAuthorizationStatus: @MainActor () async -> UNAuthorizationStatus = {
      guard hasApplicationBundle else { return .notDetermined }
      return await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    public let setBadgeCount: @MainActor (Int) async throws -> Void
    public let deliveredRequests: @MainActor () async -> [UNNotificationRequest]
    public let removeDeliveredNotifications: @MainActor ([String]) -> Void
    public let addNotificationRequest: @MainActor (UNNotificationRequest) async throws -> Void
    public let authorizationStatus: @MainActor () async -> UNAuthorizationStatus

    public init(
      setBadgeCount: @escaping @MainActor (Int) async throws -> Void,
      deliveredRequests: @escaping @MainActor () async -> [UNNotificationRequest],
      removeDeliveredNotifications: @escaping @MainActor ([String]) -> Void,
      addNotificationRequest: (@MainActor (UNNotificationRequest) async throws -> Void)? = nil,
      authorizationStatus: (@MainActor () async -> UNAuthorizationStatus)? = nil
    ) {
      self.setBadgeCount = setBadgeCount
      self.deliveredRequests = deliveredRequests
      self.removeDeliveredNotifications = removeDeliveredNotifications
      self.addNotificationRequest = addNotificationRequest ?? Self.liveAddNotificationRequest
      self.authorizationStatus = authorizationStatus ?? Self.liveAuthorizationStatus
    }

    public static let live = Self(
      setBadgeCount: {
        guard hasApplicationBundle else { return }
        try await UNUserNotificationCenter.current().setBadgeCount($0)
      },
      deliveredRequests: {
        guard hasApplicationBundle else { return [] }
        return await UNUserNotificationCenter.current().deliveredNotifications().map(\.request)
      },
      removeDeliveredNotifications: {
        guard hasApplicationBundle else { return }
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: $0)
      }
    )
  }
}
