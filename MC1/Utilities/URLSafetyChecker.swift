import Foundation
import MC1Services
import os
import OSLog

/// Validates URLs before fetching to prevent SSRF attacks via private network access.
/// Rejects non-HTTP(S) schemes, malware-listed domains, and private/reserved IPs.
enum URLSafetyChecker {
  private static let logger = Logger(subsystem: "com.mc1", category: "URLSafetyChecker")

  private static let dnsTimeoutSeconds: Duration = .seconds(5)
  private static let dnsQueueName = "com.mc1.url-safety.dns"
  private static let maxConcurrentDNSLookups = 4

  private static let dnsQueue: OperationQueue = {
    let queue = OperationQueue()
    queue.name = dnsQueueName
    queue.qualityOfService = .utility
    queue.maxConcurrentOperationCount = maxConcurrentDNSLookups
    return queue
  }()

  private enum DNSResolutionState: Sendable {
    case pending
    case waiting(CheckedContinuation<Bool, Never>)
    case completed(Bool)
  }

  // MARK: - Public API

  /// Returns `true` if the URL is safe to fetch, `false` otherwise.
  /// Fails closed: DNS failure or timeout returns `false`.
  static func isSafe(
    _ url: URL,
    isBlockedHost: @escaping @Sendable (String) async -> Bool = { await MalwareDomainFilter.shared.isBlocked($0) }
  ) async -> Bool {
    switch URLSafetyCore.evaluateURL(url.absoluteURL.absoluteString) {
    case .allowListed:
      return true
    case .rejected:
      logger.warning("Rejected unsafe URL")
      return false
    case let .publicIPLiteral(host):
      if await isBlockedHost(host) {
        logger.warning("Rejected malware-listed host: \(host)")
        return false
      }
      return true
    case let .needsDNS(host):
      if await isBlockedHost(host) {
        logger.warning("Rejected malware-listed host: \(host)")
        return false
      }
      return await resolveAndCheck(host: host)
    }
  }

  /// Checks whether an IP address string falls within private or reserved ranges.
  static func isPrivateOrReserved(_ address: String) -> Bool {
    URLSafetyCore.isPrivateOrReservedIPLiteral(address)
  }

  // MARK: - DNS Resolution

  /// Resolves the host via DNS on a bounded GCD queue so blocking `getaddrinfo`
  /// never starves Swift's cooperative pool and timeout/cancellation return promptly.
  static func resolveAndCheck(
    host: String,
    timeout: Duration = dnsTimeoutSeconds,
    resolver: @escaping @Sendable (String) -> Bool = resolveDNS
  ) async -> Bool {
    guard !Task.isCancelled else { return false }

    let state = OSAllocatedUnfairLock(initialState: DNSResolutionState.pending)
    let finish: @Sendable (Bool) -> Void = { result in
      let continuation = state.withLock { current -> CheckedContinuation<Bool, Never>? in
        switch current {
        case .pending:
          current = .completed(result)
          return nil
        case let .waiting(continuation):
          current = .completed(result)
          return continuation
        case .completed:
          return nil
        }
      }
      continuation?.resume(returning: result)
    }

    let timeoutTask = Task {
      do {
        try await Task.sleep(for: timeout)
        logger.warning("DNS resolution timed out for \(host)")
        finish(false)
      } catch {}
    }
    defer { timeoutTask.cancel() }

    dnsQueue.addOperation {
      let alreadySettled = state.withLock { current in
        if case .completed = current { return true }
        return false
      }
      guard !alreadySettled else { return }
      finish(resolver(host))
    }

    return await withTaskCancellationHandler {
      await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
        let completedResult = state.withLock { current -> Bool? in
          switch current {
          case .pending:
            current = .waiting(continuation)
            return nil
          case let .completed(result):
            return result
          case .waiting:
            return false
          }
        }
        if let completedResult {
          continuation.resume(returning: completedResult)
        }
      }
    } onCancel: {
      finish(false)
    }
  }

  /// Synchronous DNS resolution + private IP check (runs on bounded queue).
  private static func resolveDNS(host: String) -> Bool {
    var hints = addrinfo()
    hints.ai_family = AF_UNSPEC
    hints.ai_socktype = SOCK_STREAM

    var result: UnsafeMutablePointer<addrinfo>?
    let status = getaddrinfo(host, nil, &hints, &result)
    guard status == 0, let addrList = result else {
      return false
    }
    defer { freeaddrinfo(addrList) }

    var sawRecognizedAddress = false
    var current: UnsafeMutablePointer<addrinfo>? = addrList
    while let info = current {
      guard let aiAddr = info.pointee.ai_addr else {
        return false
      }

      switch info.pointee.ai_family {
      case AF_INET:
        var addr = aiAddr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
        let bytes = withUnsafeBytes(of: &addr.sin_addr.s_addr) { Data($0) }
        if URLSafetyCore.isPrivateOrReservedIPBytes(bytes) {
          return false
        }
        sawRecognizedAddress = true

      case AF_INET6:
        var addr6 = aiAddr.withMemoryRebound(to: sockaddr_in6.self, capacity: 1) { $0.pointee }
        let bytes = withUnsafeBytes(of: &addr6.sin6_addr.__u6_addr.__u6_addr8) { Data($0) }
        if URLSafetyCore.isPrivateOrReservedIPBytes(bytes) {
          return false
        }
        sawRecognizedAddress = true

      default:
        return false
      }

      current = info.pointee.ai_next
    }

    return sawRecognizedAddress
  }
}
