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
    classifyIpLiteral(address: address) == .privateOrReserved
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
