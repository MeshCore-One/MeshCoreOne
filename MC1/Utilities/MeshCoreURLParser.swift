import CoreLocation
import Foundation
import MC1Services

enum MeshCoreURLParser {
  static let scheme = MeshCoreURLCodec.scheme

  struct ChannelResult: Identifiable {
    let name: String
    let secret: Data
    let regionScope: String?

    var id: String {
      secret.uppercaseHexString()
    }

    var hasHashtagSecretMismatch: Bool {
      MeshCoreURLParser.hasHashtagSecretMismatch(name: name, secret: secret)
    }

    init(name: String, secret: Data, regionScope: String? = nil) {
      self.name = name
      self.secret = secret
      self.regionScope = regionScope
    }
  }

  typealias ContactResult = MC1Services.ContactResult

  static func parseChannelURL(_ string: String) -> ChannelResult? {
    guard let parsed = MeshCoreURLCodec.parseChannelURL(string) else { return nil }
    return ChannelResult(
      name: parsed.name,
      secret: parsed.secret,
      regionScope: parsed.regionScope
    )
  }

  static func hasHashtagSecretMismatch(name: String, secret: Data) -> Bool {
    MeshCoreURLCodec.hasHashtagSecretMismatch(name: name, secret: secret)
  }

  static func parseContactURL(_ string: String) -> ContactResult? {
    MeshCoreURLCodec.parseContactURL(string)
  }

  static func parseMapURL(_ string: String) -> CLLocationCoordinate2D? {
    guard let coordinate = MeshCoreURLCodec.parseMapURL(string) else { return nil }
    return CLLocationCoordinate2D(latitude: coordinate.latitude, longitude: coordinate.longitude)
  }

  static func normalizedRegionScope(_ value: String?) -> String? {
    MeshCoreURLCodec.normalizedRegionScope(value)
  }
}
