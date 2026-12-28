import Foundation
internal import MC1FFIBindings

public enum URLSafetyDecision: Equatable, Sendable {
  case allowListed
  case rejected
  case publicIPLiteral(host: String)
  case needsDNS(host: String)
}

public enum URLSafetyCore {
  public static func evaluateURL(_ urlString: String) -> URLSafetyDecision {
    switch evaluateUrlSafety(url: urlString) {
    case .allowListed:
      .allowListed
    case .rejected:
      .rejected
    case let .publicIpLiteral(host):
      .publicIPLiteral(host: host)
    case let .needsDns(host):
      .needsDNS(host: host)
    }
  }

  public static func isPrivateOrReservedIPLiteral(_ address: String) -> Bool {
    let candidate: String
    if address.hasPrefix("["), address.hasSuffix("]"), address.count >= 2 {
      let inner = address.dropFirst().dropLast()
      if inner.contains(":"), let zoneIndex = inner.firstIndex(of: "%") {
        candidate = String(inner[..<zoneIndex])
      } else {
        candidate = address
      }
    } else if address.contains(":"), let zoneIndex = address.firstIndex(of: "%") {
      candidate = String(address[..<zoneIndex])
    } else {
      candidate = address
    }
    return classifyIpLiteral(address: candidate) == .privateOrReserved
  }

  public static func isPrivateOrReservedIPBytes(_ bytes: Data) -> Bool {
    isPrivateOrReservedIpBytes(bytes: bytes)
  }

  public static func normalizeHost(_ host: String) -> String {
    normalizeUrlHost(host: host)
  }

  public static func parseURLhausHosts(_ text: String) -> Set<String> {
    Set(parseUrlhausHosts(text: text))
  }
}
