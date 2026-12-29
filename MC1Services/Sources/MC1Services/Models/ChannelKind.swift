import Foundation

public enum ChannelKind: String, Sendable, Equatable, Hashable, Codable, CaseIterable {
  case `public`
  case hashtag
  case `private`

  public static func classify(name: String, secret: Data) -> ChannelKind {
    if secret == ChannelService.publicChannelSecret {
      return .public
    }
    if name.hasPrefix("#"), name.count > 1 {
      if secret == ChannelService.hashSecret(name) {
        return .hashtag
      }
      let lower = name.lowercased()
      if lower != name, secret == ChannelService.hashSecret(lower) {
        return .hashtag
      }
    }
    return .private
  }
}
