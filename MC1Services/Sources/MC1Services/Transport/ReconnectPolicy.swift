// ReconnectPolicy.swift
@preconcurrency import CoreBluetooth
import Foundation

/// The reconnect policy: classifies BLE link failures as transient (retry,
/// extend, wait) or escalating (tear down toward guided re-pair). Owns every
/// classification input — failure tallies, the discovery-extension budget,
/// and bond-verification recency — while `BLEStateMachine` keeps the
/// CoreBluetooth choreography that executes the decisions.
///
/// A plain value type: inputs carry their own timestamps and the policy never
/// reads the clock, so every decision is reproducible from its inputs. Each
/// resolve method returns only the decisions its call site can act on.
struct ReconnectPolicy {
  // MARK: - Budgets

  /// Max times a discovery watchdog defers teardown while the peripheral is
  /// already connected, before forcing a reconnect. Bounds recovery so a
  /// genuinely wedged-but-connected link still tears down eventually.
  static let maxDiscoveryTimeoutExtensions = 2

  /// Consecutive `didFailToConnect` callbacks in one auto-reconnect episode
  /// before `resolveConnectFailure` classifies hold versus tear-down.
  static let maxAutoReconnectConnectFailures = 5

  // MARK: - State

  /// Consecutive `didFailToConnect` callbacks in the current auto-reconnect
  /// episode. Reset when a link is re-established and when the episode ends.
  var autoReconnectConnectFailures = 0

  /// How many of `autoReconnectConnectFailures` carried `CBError.encryptionTimedOut`.
  /// A majority is the ambiguous dead-bond signature used at budget exhaust.
  var encryptionTimedOutConnectFailures = 0

  /// Number of times a discovery watchdog has deferred teardown within the
  /// current generation because the peripheral was already connected.
  /// Reset by `generationAdvanced()`.
  var discoveryTimeoutExtensions = 0

  // MARK: - Bookkeeping

  /// The link re-established mid-episode, breaking the failure streak.
  mutating func linkReestablished() {
    resetFailureTallies()
  }

  /// A new auto-reconnect episode started (disconnect, restoration).
  mutating func episodeBegan() {
    resetFailureTallies()
  }

  /// A new connection generation started; the extension budget resets.
  mutating func generationAdvanced() {
    discoveryTimeoutExtensions = 0
  }

  // MARK: - Connect-failure classification

  enum ConnectFailureDecision {
    /// Re-issue the pending connect; the episode continues.
    case retryPendingConnect(failureCount: Int, budget: Int)
    /// Budget spent while inactive: re-issue `connect` and keep the episode.
    case continueEpisodeAfterBudget
    /// End the episode, surfacing `error` through `BLELifecycleEvent.disconnected`.
    case tearDown(error: BLEError, reason: TeardownReason)
  }

  /// Why a connect-failure `.tearDown` was chosen; drives the diagnostic log line.
  enum TeardownReason {
    case definitiveBondFailure
    case bondSuspect
    case retryBudgetExhausted
  }

  /// `didFailToConnect` while auto-reconnecting. A definitive bond failure
  /// tears down at once; otherwise re-issue until the budget, then hold
  /// while inactive or tear down while active.
  mutating func resolveConnectFailure(
    error: Error?,
    appActive: Bool
  ) -> ConnectFailureDecision {
    if Self.isDefinitiveAuthFailure(error) {
      resetFailureTallies()
      return .tearDown(error: .authenticationFailed, reason: .definitiveBondFailure)
    }

    autoReconnectConnectFailures += 1
    if Self.isEncryptionTimedOut(error) {
      encryptionTimedOutConnectFailures += 1
    }

    if autoReconnectConnectFailures < Self.maxAutoReconnectConnectFailures {
      return .retryPendingConnect(
        failureCount: autoReconnectConnectFailures,
        budget: Self.maxAutoReconnectConnectFailures
      )
    }

    let majorityEncryptionTimeouts = encryptionTimedOutConnectFailures * 2 > autoReconnectConnectFailures
    resetFailureTallies()

    if !appActive {
      return .continueEpisodeAfterBudget
    }
    if majorityEncryptionTimeouts {
      return .tearDown(error: .authenticationFailed, reason: .bondSuspect)
    }
    return .tearDown(error: Self.makeConnectionError(error), reason: .retryBudgetExhausted)
  }

  // MARK: - Discovery-stall classification

  enum ServiceDiscoveryStallDecision {
    /// Give discovery another window instead of tearing down a live link.
    case extendDiscoveryWindow(extensionCount: Int, budget: Int)
    /// Cancel the connection and fail the in-flight connect with `error`.
    case tearDown(error: BLEError)
  }

  enum AutoReconnectStallDecision {
    /// Keep the OS pending connect armed and re-arm the watchdog.
    case waitForPendingConnect
    /// Give discovery another window instead of tearing down a live link.
    case extendDiscoveryWindow(extensionCount: Int, budget: Int)
    /// End the episode, surfacing `error` through `BLELifecycleEvent.disconnected`.
    case tearDown(error: BLEError)
  }

  /// The service-discovery watchdog elapsed on an established link. When the
  /// peripheral is already connected, the BLE link is up and a discovery
  /// callback is in flight or merely slow; tearing it down kills a working
  /// connection, so the window extends a bounded number of times. A link that
  /// reached `.connected` yet never completed discovery across the full budget
  /// is the strongest in-app signal of a silently invalidated bond —
  /// CoreBluetooth delivers no error — so it surfaces as
  /// `.authenticationFailed` and routes into guided re-pair instead of a
  /// generic timeout retry loop. A link that never reached `.connected` is a
  /// plain connection timeout.
  mutating func resolveServiceDiscoveryStall(peripheralConnected: Bool) -> ServiceDiscoveryStallDecision {
    guard peripheralConnected else {
      return .tearDown(error: .connectionTimeout)
    }
    if let extended = consumeDiscoveryExtension() {
      return .extendDiscoveryWindow(extensionCount: extended, budget: Self.maxDiscoveryTimeoutExtensions)
    }
    return .tearDown(error: .authenticationFailed)
  }

  /// The auto-reconnect discovery watchdog elapsed. Same connected-stall
  /// handling as service discovery, except a link that is not `.connected`
  /// here is backed by an OS pending connect that never expires; cancelling it
  /// abandons a reconnection iOS would complete once the radio is back in
  /// range, so the watchdog waits without consuming extension budget.
  mutating func resolveAutoReconnectStall(peripheralConnected: Bool) -> AutoReconnectStallDecision {
    guard peripheralConnected else {
      return .waitForPendingConnect
    }
    if let extended = consumeDiscoveryExtension() {
      return .extendDiscoveryWindow(extensionCount: extended, budget: Self.maxDiscoveryTimeoutExtensions)
    }
    return .tearDown(error: .authenticationFailed)
  }

  /// Consumes one discovery-window extension, or returns nil when the budget
  /// is spent. Returns the new extension count for the watchdog's log line.
  private mutating func consumeDiscoveryExtension() -> Int? {
    guard discoveryTimeoutExtensions < Self.maxDiscoveryTimeoutExtensions else { return nil }
    discoveryTimeoutExtensions += 1
    return discoveryTimeoutExtensions
  }

  private mutating func resetFailureTallies() {
    autoReconnectConnectFailures = 0
    encryptionTimedOutConnectFailures = 0
  }

  // MARK: - Error classification

  /// Maps a CoreBluetooth error to a typed BLEError. The CBATTError auth/encryption
  /// family and `CBError.peerRemovedPairingInformation` are definitive bond failures
  /// mapped to `.authenticationFailed`, so detection survives iOS localizing the
  /// description. A lone `CBError.encryptionTimedOut` stays `.connectionFailed`;
  /// `resolveConnectFailure` holds or escalates it from the exhausted budget.
  static func makeConnectionError(_ error: Error?, fallback: String = "Unknown error") -> BLEError {
    if let nsError = error as NSError? {
      if nsError.domain == CBATTErrorDomain {
        switch nsError.code {
        case CBATTError.insufficientAuthentication.rawValue,
             CBATTError.insufficientAuthorization.rawValue,
             CBATTError.insufficientEncryption.rawValue,
             CBATTError.insufficientEncryptionKeySize.rawValue:
          return .authenticationFailed
        default:
          break
        }
      }
      if nsError.domain == CBErrorDomain,
         nsError.code == CBError.peerRemovedPairingInformation.rawValue {
        return .authenticationFailed
      }
    }
    return .connectionFailed(error?.localizedDescription ?? fallback)
  }

  /// Whether an error is a definitive bond failure that must not be retried:
  /// any error `makeConnectionError` classifies as `.authenticationFailed`.
  static func isDefinitiveAuthFailure(_ error: Error?) -> Bool {
    if case .authenticationFailed = makeConnectionError(error) { return true }
    return false
  }

  /// Whether an error is `CBError.encryptionTimedOut` — transient on its own, but
  /// the ambiguous signature of an invalidated bond when it recurs.
  static func isEncryptionTimedOut(_ error: Error?) -> Bool {
    guard let nsError = error as NSError? else { return false }
    return nsError.domain == CBErrorDomain && nsError.code == CBError.encryptionTimedOut.rawValue
  }
}
