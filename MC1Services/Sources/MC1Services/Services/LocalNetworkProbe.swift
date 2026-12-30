import Darwin
import Foundation

public enum LocalNetworkProbe {
  private static let discardPort: UInt16 = 9
  private static let hostPartByteCount = 8
  private static let linkLocalPrefixByte: UInt8 = 0xFE
  private static let linkLocalMask: UInt8 = 0xC0
  private static let linkLocalMaskedValue: UInt8 = 0x80

  /// Connects UDP sockets to randomized link-local IPv6 addresses on broadcast-capable
  /// interfaces to trigger the local network privacy prompt without sending traffic (TN3179).
  public static func triggerPrivacyPrompt() async {
    await Task.detached(priority: .utility) {
      triggerSynchronously()
    }.value
  }

  private static func triggerSynchronously() {
    let addresses = selectedLinkLocalIPv6Addresses()
    for address in addresses {
      let sock6 = socket(AF_INET6, SOCK_DGRAM, 0)
      guard sock6 >= 0 else { return }
      defer { close(sock6) }

      withUnsafePointer(to: address) { sa6 in
        sa6.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
          _ = connect(sock6, sa, socklen_t(sa.pointee.sa_len)) >= 0
        }
      }
    }
  }

  private static func selectedLinkLocalIPv6Addresses() -> [sockaddr_in6] {
    let r1 = (0..<hostPartByteCount).map { _ in UInt8.random(in: 0...255) }
    let r2 = (0..<hostPartByteCount).map { _ in UInt8.random(in: 0...255) }
    return Array(ipv6AddressesOfBroadcastCapableInterfaces()
      .filter { isIPv6AddressLinkLocal($0) }
      .map {
        var addr = $0
        addr.sin6_port = discardPort.bigEndian
        return addr
      }
      .map { [setIPv6LinkLocalAddressHostPart(of: $0, to: r1), setIPv6LinkLocalAddressHostPart(of: $0, to: r2)] }
      .joined())
  }

  private static func setIPv6LinkLocalAddressHostPart(of address: sockaddr_in6, to hostPart: [UInt8]) -> sockaddr_in6 {
    precondition(hostPart.count == hostPartByteCount)
    var result = address
    withUnsafeMutableBytes(of: &result.sin6_addr) { buf in
      buf[hostPartByteCount...].copyBytes(from: hostPart)
    }
    return result
  }

  private static func isIPv6AddressLinkLocal(_ address: sockaddr_in6) -> Bool {
    address.sin6_addr.__u6_addr.__u6_addr8.0 == linkLocalPrefixByte
      && (address.sin6_addr.__u6_addr.__u6_addr8.1 & linkLocalMask) == linkLocalMaskedValue
  }

  private static func ipv6AddressesOfBroadcastCapableInterfaces() -> [sockaddr_in6] {
    var addrList: UnsafeMutablePointer<ifaddrs>?
    let err = getifaddrs(&addrList)
    guard err == 0, let start = addrList else { return [] }
    defer { freeifaddrs(start) }
    return sequence(first: start, next: { $0.pointee.ifa_next })
      .compactMap { interface -> sockaddr_in6? in
        guard
          (interface.pointee.ifa_flags & UInt32(bitPattern: IFF_BROADCAST)) != 0,
          let sa = interface.pointee.ifa_addr,
          sa.pointee.sa_family == AF_INET6,
          sa.pointee.sa_len >= MemoryLayout<sockaddr_in6>.size
        else { return nil }
        return UnsafeRawPointer(sa).load(as: sockaddr_in6.self)
      }
  }
}
