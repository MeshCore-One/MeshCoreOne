import Foundation
import MC1Services

struct HashtagJoinRequest: Identifiable, Hashable {
  let id: String
}

enum HashtagDeeplinkSupport {
  static let scheme = "meshcoreone"
  static let host = "hashtag"

  static func channelNameFromURL(_ url: URL) -> String? {
    guard url.scheme == scheme, url.host == host else { return nil }
    let path = url.pathComponents.dropFirst() // drop leading "/"
    return path.first
  }

  static func fullChannelName(from rawName: String) -> String? {
    let normalizedName = HashtagUtilities.normalizeHashtagName(rawName)
    guard HashtagUtilities.isValidHashtagName(normalizedName) else { return nil }
    return "#\(normalizedName)"
  }

  static func derivedSecret(for fullChannelName: String) -> Data {
    ChannelService.hashSecret(fullChannelName)
  }

  static func findChannel(
    forHashtag fullChannelName: String,
    radioID: UUID,
    fetchBySecret: @Sendable (UUID, Data) async throws -> ChannelDTO?
  ) async throws -> ChannelDTO? {
    try await fetchBySecret(radioID, derivedSecret(for: fullChannelName))
  }
}
