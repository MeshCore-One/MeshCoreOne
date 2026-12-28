import Foundation
internal import MC1FFIBindings

public struct ParsedMeshCoreChannelURL: Equatable, Sendable {
  public let name: String
  public let secret: Data
  public let regionScope: String?

  public init(name: String, secret: Data, regionScope: String? = nil) {
    self.name = name
    self.secret = secret
    self.regionScope = regionScope
  }
}

public struct ParsedMeshCoreMapCoordinate: Equatable, Sendable {
  public let latitude: Double
  public let longitude: Double

  public init(latitude: Double, longitude: Double) {
    self.latitude = latitude
    self.longitude = longitude
  }
}

public enum MeshCoreURLCodec {
  public static let scheme = "meshcore"
  private static let schemePrefix = "meshcore://".utf8

  public static func parseChannelURL(_ input: String) -> ParsedMeshCoreChannelURL? {
    guard input.utf8.starts(with: schemePrefix),
          let parsed = parseMeshcoreChannelUrl(input: input) else {
      return nil
    }
    return ParsedMeshCoreChannelURL(
      name: parsed.name,
      secret: parsed.secret,
      regionScope: parsed.regionScope
    )
  }

  public static func parseContactURL(_ input: String) -> ContactResult? {
    guard input.utf8.starts(with: schemePrefix),
          let parsed = parseMeshcoreContactUrl(input: input) else {
      return nil
    }
    let contactType = ContactType(rawValue: parsed.contactType) ?? .chat
    return ContactResult(
      name: parsed.name,
      publicKey: parsed.publicKey,
      contactType: contactType
    )
  }

  public static func parseMapURL(_ input: String) -> ParsedMeshCoreMapCoordinate? {
    guard input.utf8.starts(with: schemePrefix),
          let parsed = parseMeshcoreMapUrl(input: input) else {
      return nil
    }
    return ParsedMeshCoreMapCoordinate(
      latitude: parsed.latitude,
      longitude: parsed.longitude
    )
  }

  public static func hasHashtagSecretMismatch(name: String, secret: Data) -> Bool {
    MC1FFIBindings.hasHashtagSecretMismatch(name: name, secret: secret)
  }

  public static func normalizedRegionScope(_ value: String?) -> String? {
    normalizeMeshcoreRegionScope(value: value)
  }

  public static func exportContactURI(
    name: String,
    publicKey: Data,
    contactType: ContactType
  ) -> String {
    exportMeshcoreContactUri(
      name: name,
      publicKey: publicKey,
      contactType: contactType.rawValue
    )
  }

  public static func exportChannelURI(
    name: String,
    secret: Data,
    floodScope: ChannelFloodScope = .inherit
  ) -> String {
    let regionScope: String? = switch floodScope {
    case let .region(regionName):
      regionName.isEmpty ? nil : regionName
    case .inherit, .allRegions:
      nil
    }
    return exportMeshcoreChannelUri(
      name: name,
      secret: secret,
      regionScope: regionScope
    )
  }
}
