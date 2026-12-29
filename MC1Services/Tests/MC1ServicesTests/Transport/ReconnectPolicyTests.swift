import CoreBluetooth
import Foundation
@testable import MC1Services
import Testing

// MARK: - Error matchers

private func isAuthenticationFailed(_ error: BLEError?) -> Bool {
  if case .authenticationFailed = error { return true }
  return false
}

private func isConnectionTimeout(_ error: BLEError?) -> Bool {
  if case .connectionTimeout = error { return true }
  return false
}

private func isConnectionFailed(_ error: BLEError?) -> Bool {
  if case .connectionFailed = error { return true }
  return false
}

// MARK: - Error mapping

@Suite("ReconnectPolicy.makeConnectionError")
struct ReconnectPolicyErrorMappingTests {
  @Test
  func `CBATT auth/encryption codes map to BLEError.authenticationFailed`() {
    let authCodes = [
      CBATTError.insufficientAuthentication.rawValue,
      CBATTError.insufficientAuthorization.rawValue,
      CBATTError.insufficientEncryption.rawValue,
      CBATTError.insufficientEncryptionKeySize.rawValue
    ]

    for code in authCodes {
      let nsError = NSError(domain: CBATTErrorDomain, code: code)
      let result = ReconnectPolicy.makeConnectionError(nsError)
      guard case BLEError.authenticationFailed = result else {
        Issue.record("Expected .authenticationFailed for CBATTError code \(code), got \(result)")
        continue
      }
    }
  }

  @Test
  func `CBError.encryptionTimedOut maps to .connectionFailed, not authenticationFailed`() {
    // A single encryption timeout is transient (a backgrounded auto-reconnect
    // races iOS re-establishing the bond); only a definitive auth code, or a
    // majority of an exhausted retry budget, means a truly invalidated bond.
    let nsError = NSError(domain: CBErrorDomain, code: CBError.encryptionTimedOut.rawValue)
    let result = ReconnectPolicy.makeConnectionError(nsError)
    guard case BLEError.connectionFailed = result else {
      Issue.record("Expected .connectionFailed, got \(result)")
      return
    }
  }

  @Test
  func `CBError.peerRemovedPairingInformation maps to BLEError.authenticationFailed`() {
    let nsError = NSError(domain: CBErrorDomain, code: CBError.peerRemovedPairingInformation.rawValue)
    let result = ReconnectPolicy.makeConnectionError(nsError)
    guard case BLEError.authenticationFailed = result else {
      Issue.record("Expected .authenticationFailed, got \(result)")
      return
    }
  }

  @Test
  func `Non-auth CBATT codes fall through to .connectionFailed`() {
    let nsError = NSError(
      domain: CBATTErrorDomain,
      code: CBATTError.requestNotSupported.rawValue,
      userInfo: [NSLocalizedDescriptionKey: "Request not supported"]
    )
    let result = ReconnectPolicy.makeConnectionError(nsError)
    guard case let BLEError.connectionFailed(msg) = result else {
      Issue.record("Expected .connectionFailed, got \(result)")
      return
    }
    #expect(msg == "Request not supported")
  }

  @Test
  func `Detection survives a localized description`() {
    // Simulate iOS localizing the auth-failure description into German.
    let nsError = NSError(
      domain: CBATTErrorDomain,
      code: CBATTError.insufficientAuthentication.rawValue,
      userInfo: [NSLocalizedDescriptionKey: "Authentifizierung ist unzureichend."]
    )
    let result = ReconnectPolicy.makeConnectionError(nsError)
    guard case BLEError.authenticationFailed = result else {
      Issue.record("Expected .authenticationFailed for localized German auth error, got \(result)")
      return
    }
  }

  @Test
  func `nil error uses fallback message`() {
    let result = ReconnectPolicy.makeConnectionError(nil, fallback: "Disconnected during setup")
    guard case let BLEError.connectionFailed(msg) = result else {
      Issue.record("Expected .connectionFailed, got \(result)")
      return
    }
    #expect(msg == "Disconnected during setup")
  }
}

// MARK: - Discovery stalls

/// Truth table for the discovery watchdogs. A peripheral that is not connected
/// during auto-reconnect is backed by an OS pending connect that never
/// expires, so that watchdog waits (regardless of the extension budget); only
/// a connected-but-wedged discovery consumes extensions and eventually tears
/// down as a silently invalidated bond.
@Suite("ReconnectPolicy discovery stalls")
struct ReconnectPolicyDiscoveryStallTests {
  @Test
  func `auto-reconnect with the link down waits for the pending connect`() {
    var policy = ReconnectPolicy()
    guard case .waitForPendingConnect = policy.resolveAutoReconnectStall(peripheralConnected: false) else {
      Issue.record("Expected .waitForPendingConnect")
      return
    }
  }

  @Test
  func `waiting never exhausts into teardown while the link is down`() {
    var policy = ReconnectPolicy()
    policy.discoveryTimeoutExtensions = ReconnectPolicy.maxDiscoveryTimeoutExtensions
    guard case .waitForPendingConnect = policy.resolveAutoReconnectStall(peripheralConnected: false) else {
      Issue.record("Expected .waitForPendingConnect with a spent budget")
      return
    }
  }

  @Test
  func `connected peripheral with budget extends the auto-reconnect window and consumes it`() {
    var policy = ReconnectPolicy()
    for expected in 1...ReconnectPolicy.maxDiscoveryTimeoutExtensions {
      guard case let .extendDiscoveryWindow(count, _) = policy.resolveAutoReconnectStall(peripheralConnected: true) else {
        Issue.record("Expected .extendDiscoveryWindow at extension \(expected)")
        return
      }
      #expect(count == expected)
    }
    #expect(policy.discoveryTimeoutExtensions == ReconnectPolicy.maxDiscoveryTimeoutExtensions)
  }

  @Test
  func `connected peripheral with exhausted budget escalates to an auth failure`() {
    var policy = ReconnectPolicy()
    policy.discoveryTimeoutExtensions = ReconnectPolicy.maxDiscoveryTimeoutExtensions
    guard case let .tearDown(error, reason) = policy.resolveAutoReconnectStall(peripheralConnected: true) else {
      Issue.record("Expected .tearDown")
      return
    }
    #expect(isAuthenticationFailed(error))
    #expect(reason == .exhaustedDiscoveryOnConnectedLinkSuspectedStaleBond)
  }

  @Test
  func `service discovery stall on a link that never reached connected is a plain timeout`() {
    var policy = ReconnectPolicy()
    policy.discoveryTimeoutExtensions = ReconnectPolicy.maxDiscoveryTimeoutExtensions
    guard case let .tearDown(error, reason) = policy.resolveServiceDiscoveryStall(peripheralConnected: false) else {
      Issue.record("Expected .tearDown")
      return
    }
    #expect(isConnectionTimeout(error))
    #expect(reason == .neverReachedConnectedLink)
  }

  @Test
  func `service discovery stall on a connected peripheral extends until the budget is spent, then escalates`() {
    var policy = ReconnectPolicy()
    for expected in 1...ReconnectPolicy.maxDiscoveryTimeoutExtensions {
      guard case let .extendDiscoveryWindow(count, _) = policy.resolveServiceDiscoveryStall(peripheralConnected: true) else {
        Issue.record("Expected .extendDiscoveryWindow at extension \(expected)")
        return
      }
      #expect(count == expected)
    }
    guard case let .tearDown(error, reason) = policy.resolveServiceDiscoveryStall(peripheralConnected: true) else {
      Issue.record("Expected .tearDown once the budget is spent")
      return
    }
    #expect(isAuthenticationFailed(error))
    #expect(reason == .exhaustedDiscoveryOnConnectedLinkSuspectedStaleBond)
  }

  @Test
  func `a new generation resets the extension budget`() {
    var policy = ReconnectPolicy()
    policy.discoveryTimeoutExtensions = ReconnectPolicy.maxDiscoveryTimeoutExtensions
    policy.generationAdvanced()
    #expect(policy.discoveryTimeoutExtensions == 0)
    guard case .extendDiscoveryWindow(extensionCount: 1, _) = policy.resolveServiceDiscoveryStall(peripheralConnected: true) else {
      Issue.record("Expected a fresh first extension after generation advance")
      return
    }
  }
}

// MARK: - Connect-failure episodes

/// `didFailToConnect` in one auto-reconnect episode: retry below budget,
/// tear down immediately on a definitive bond error, hold after budget when
/// inactive, else escalate.
@Suite("ReconnectPolicy connect failures")
struct ReconnectPolicyConnectFailureTests {
  private var encryptionTimedOut: NSError {
    NSError(domain: CBErrorDomain, code: CBError.encryptionTimedOut.rawValue)
  }

  private var genericTimeout: NSError {
    NSError(domain: CBErrorDomain, code: CBError.connectionTimeout.rawValue)
  }

  private func exhaustBudget(
    _ policy: inout ReconnectPolicy,
    error: NSError,
    appActive: Bool = true
  ) -> ReconnectPolicy.ConnectFailureDecision {
    var last = policy.resolveConnectFailure(error: error, appActive: appActive)
    for _ in 1..<ReconnectPolicy.maxAutoReconnectConnectFailures {
      last = policy.resolveConnectFailure(error: error, appActive: appActive)
    }
    return last
  }

  @Test
  func `failures below the budget retry the pending connect`() {
    var policy = ReconnectPolicy()
    for expected in 1..<ReconnectPolicy.maxAutoReconnectConnectFailures {
      let decision = policy.resolveConnectFailure(error: encryptionTimedOut, appActive: true)
      guard case let .retryPendingConnect(count, _) = decision else {
        Issue.record("Expected .retryPendingConnect at failure \(expected), got \(decision)")
        return
      }
      #expect(count == expected)
    }
  }

  @Test
  func `a definitive bond error escalates immediately`() {
    var policy = ReconnectPolicy()
    let definitive = NSError(domain: CBErrorDomain, code: CBError.peerRemovedPairingInformation.rawValue)

    let decision = policy.resolveConnectFailure(error: definitive, appActive: true)

    guard case let .tearDown(error, .definitiveBondFailure) = decision else {
      Issue.record("Expected definitive-bond teardown, got \(decision)")
      return
    }
    #expect(isAuthenticationFailed(error))
    #expect(policy.autoReconnectConnectFailures == 0)
  }

  @Test
  func `a mixed majority of encryption timeouts while active escalates to bond-suspect`() {
    var policy = ReconnectPolicy()

    var last: ReconnectPolicy.ConnectFailureDecision?
    for error in [encryptionTimedOut, genericTimeout, encryptionTimedOut, genericTimeout, encryptionTimedOut] {
      last = policy.resolveConnectFailure(error: error, appActive: true)
    }

    guard case let .tearDown(error, .bondSuspect) = last else {
      Issue.record("Expected bond-suspect teardown, got \(String(describing: last))")
      return
    }
    #expect(isAuthenticationFailed(error))
    #expect(policy.autoReconnectConnectFailures == 0)
  }

  @Test
  func `exhausted encryption-timeout budget while active escalates to bond-suspect`() {
    var policy = ReconnectPolicy()

    let last = exhaustBudget(&policy, error: encryptionTimedOut, appActive: true)

    guard case let .tearDown(error, .bondSuspect) = last else {
      Issue.record("Expected bond-suspect teardown, got \(last)")
      return
    }
    #expect(isAuthenticationFailed(error))
  }

  @Test
  func `an exhausted budget without an encryption-timeout majority surfaces the mapped error`() {
    var policy = ReconnectPolicy()

    let last = exhaustBudget(&policy, error: genericTimeout)

    guard case let .tearDown(error, .retryBudgetExhausted) = last else {
      Issue.record("Expected budget-exhausted teardown, got \(last)")
      return
    }
    #expect(isConnectionFailed(error))
  }

  @Test(arguments: [false, true])
  func `exhausted budget while inactive keeps the pending connect`(isEncryptionTimeout: Bool) {
    var policy = ReconnectPolicy()
    let error = isEncryptionTimeout ? encryptionTimedOut : genericTimeout

    let last = exhaustBudget(&policy, error: error, appActive: false)

    guard case .continueEpisodeAfterBudget = last else {
      Issue.record("Expected background hold, got \(last)")
      return
    }
    #expect(policy.autoReconnectConnectFailures == 0)
  }

  @Test
  func `a definitive bond error escalates immediately while inactive`() {
    var policy = ReconnectPolicy()
    let definitive = NSError(domain: CBErrorDomain, code: CBError.peerRemovedPairingInformation.rawValue)

    let decision = policy.resolveConnectFailure(error: definitive, appActive: false)

    guard case let .tearDown(error, .definitiveBondFailure) = decision else {
      Issue.record("Expected definitive-bond teardown while inactive, got \(decision)")
      return
    }
    #expect(isAuthenticationFailed(error))
  }

  @Test
  func `a re-established link clears the failure tally mid-episode`() {
    var policy = ReconnectPolicy()
    for _ in 1..<ReconnectPolicy.maxAutoReconnectConnectFailures {
      _ = policy.resolveConnectFailure(error: encryptionTimedOut, appActive: true)
    }
    #expect(policy.autoReconnectConnectFailures == ReconnectPolicy.maxAutoReconnectConnectFailures - 1)

    policy.linkReestablished()

    #expect(policy.autoReconnectConnectFailures == 0)
    #expect(policy.encryptionTimedOutConnectFailures == 0)
  }

  @Test
  func `a teardown resets the tallies so the next episode starts fresh`() {
    var policy = ReconnectPolicy()
    _ = exhaustBudget(&policy, error: encryptionTimedOut)

    #expect(policy.autoReconnectConnectFailures == 0)
    #expect(policy.encryptionTimedOutConnectFailures == 0)
  }
}
