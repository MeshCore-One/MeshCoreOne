import Foundation
import UserNotifications

public extension NotificationService {
  static func deliveredNotificationIdentifiers(
    forContactID contactID: UUID, systemOperations: SystemOperations = .live
  ) async -> [String] {
    await deliveredNotificationIdentifiers(forContactIDs: [contactID], systemOperations: systemOperations)
  }

  static func deliveredNotificationIdentifiers(
    forContactIDs contactIDs: Set<UUID>, systemOperations: SystemOperations = .live
  ) async -> [String] {
    guard !contactIDs.isEmpty else { return [] }
    let ids = Set(contactIDs.map(\.uuidString))
    return await deliveredNotificationIdentifiers(systemOperations: systemOperations) { request in
      guard let contactID = request.content.userInfo["contactID"] as? String else { return false }
      return ids.contains(contactID)
    }
  }

  static func deliveredNotificationIdentifiers(
    forChannelID channelID: UUID,
    radioID: UUID,
    legacyChannelIndex: UInt8? = nil,
    systemOperations: SystemOperations = .live
  ) async -> [String] {
    await deliveredNotificationIdentifiers(
      forChannelIDs: [channelID],
      radioID: radioID,
      legacyChannelIndices: legacyChannelIndex.map { [$0] } ?? [],
      systemOperations: systemOperations
    )
  }

  static func deliveredNotificationIdentifiers(
    forChannelIDs channelIDs: Set<UUID>,
    radioID: UUID,
    legacyChannelIndices: Set<UInt8> = [],
    systemOperations: SystemOperations = .live
  ) async -> [String] {
    guard !channelIDs.isEmpty || !legacyChannelIndices.isEmpty else { return [] }
    let targetIDs = Set(channelIDs.map(\.uuidString))
    let legacyTargets = Set(legacyChannelIndices.map(Int.init))
    let radioIDString = radioID.uuidString
    return await deliveredNotificationIdentifiers(systemOperations: systemOperations) { request in
      let userInfo = request.content.userInfo
      guard userInfo["radioID"] as? String == radioIDString else { return false }
      if let channelID = userInfo["channelID"] as? String {
        return targetIDs.contains(channelID)
      }
      if !legacyTargets.isEmpty, let index = userInfo["channelIndex"] as? Int {
        return legacyTargets.contains(index)
      }
      return false
    }
  }

  static func deliveredNotificationIdentifiers(
    forRoomSessionID sessionID: UUID, systemOperations: SystemOperations = .live
  ) async -> [String] {
    await deliveredNotificationIdentifiers(systemOperations: systemOperations) { request in
      request.content.userInfo["sessionID"] as? String == sessionID.uuidString
    }
  }

  private static func deliveredNotificationIdentifiers(
    systemOperations: SystemOperations, matching: (UNNotificationRequest) -> Bool
  ) async -> [String] {
    let requests = await systemOperations.deliveredRequests()
    return requests.filter(matching).map(\.identifier)
  }
}
