import CoreLocation
import Foundation
internal import MC1FFIBindings

public struct ParsedMeshCoreChannelURL: Identifiable, Equatable, Sendable {
  public let name: String
  public let secret: Data
  public let regionScope: String?
  public let hasHashtagSecretMismatch: Bool

  public var id: String {
    secret.uppercaseHexString()
  }

  public init(
    name: String,
    secret: Data,
    regionScope: String? = nil,
    hasHashtagSecretMismatch: Bool = false
  ) {
    self.name = name
    self.secret = secret
    self.regionScope = regionScope
    self.hasHashtagSecretMismatch = hasHashtagSecretMismatch
  }
}

public struct ParsedMeshCoreMapCoordinate: Equatable, Sendable {
  public let latitude: Double
  public let longitude: Double

  public init(latitude: Double, longitude: Double) {
    self.latitude = latitude
    self.longitude = longitude
  }

  public var coordinate: CLLocationCoordinate2D {
    CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
  }
}

public enum ParsedMeshCoreLink: Sendable {
  case channel(ParsedMeshCoreChannelURL)
  case contact(ContactResult)
  case map(ParsedMeshCoreMapCoordinate)
}

public enum MeshCoreURLCodec {
  public static let scheme = "meshcore"
  private static let schemePrefix = "meshcore://".utf8

  public static func parse(_ input: String) -> ParsedMeshCoreLink? {
    guard input.utf8.starts(with: schemePrefix),
          let parsed = parseMeshcoreUrl(input: input) else {
      return nil
    }
    switch parsed {
    case let .channel(name, secret, regionScope, hasHashtagSecretMismatch):
      return .channel(
        ParsedMeshCoreChannelURL(
          name: name,
          secret: secret,
          regionScope: regionScope,
          hasHashtagSecretMismatch: hasHashtagSecretMismatch
        )
      )
    case let .contact(name, publicKey, contactType):
      return .contact(
        ContactResult(
          name: name,
          publicKey: publicKey,
          contactType: ContactType(rawValue: contactType) ?? .chat
        )
      )
    case let .map(latitude, longitude):
      return .map(ParsedMeshCoreMapCoordinate(latitude: latitude, longitude: longitude))
    default:
      return nil
    }
  }

  public static func parseChannelURL(_ input: String) -> ParsedMeshCoreChannelURL? {
    guard case let .channel(result)? = parse(input) else { return nil }
    return result
  }

  public static func parseContactURL(_ input: String) -> ContactResult? {
    guard case let .contact(result)? = parse(input) else { return nil }
    return result
  }

  public static func parseMapURL(_ input: String) -> CLLocationCoordinate2D? {
    guard case let .map(coordinate)? = parse(input) else { return nil }
    return coordinate.coordinate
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
