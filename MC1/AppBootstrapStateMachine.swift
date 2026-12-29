import Foundation
import MC1LegacyMigration

enum AppBootstrapState: Equatable, Sendable {
  case unitTestHost
  case awaitingFirstUnlockForStorage
  case needsMigration(LegacyMigrationPaths)
  case migrationFailed(paths: LegacyMigrationPaths, message: String)
  case storageInaccessible
  case ready
}

enum AppBootstrapAction: Equatable, Sendable {
  case installProtectedDataObserver
  case removeProtectedDataObserver
  case openRuntimeSynchronously(isProtectedDataAvailable: Bool)
  case openRuntimeOffMain(isProtectedDataAvailable: Bool)
  case runDeferredUnlockBootstrap
  case runBluetoothRestoration
}

struct AppBootstrapStateMachine: Equatable, Sendable {
  private(set) var state: AppBootstrapState = .awaitingFirstUnlockForStorage
  private(set) var deferredBLERestorationUntilStorageReady = false
  private(set) var resumeOnNextActive = false
  private(set) var hasEnteredActiveScene = false
  private(set) var isSceneActive = false
  private(set) var migrationAttempt: UInt64 = 0
  private(set) var isDeferredUnlockBootstrapInFlight = false
  private(set) var hasAttemptedUnlockedProbe = false
  private(set) var hasStartedInitialBootstrap = false

  mutating func configureForUnitTestHost() -> [AppBootstrapAction] {
    state = .unitTestHost
    deferredBLERestorationUntilStorageReady = false
    resumeOnNextActive = false
    isDeferredUnlockBootstrapInFlight = false
    hasAttemptedUnlockedProbe = false
    hasStartedInitialBootstrap = true
    return [.removeProtectedDataObserver]
  }

  mutating func applyInitialProbe(
    _ probe: SwiftDataBootstrapProbe,
    paths: LegacyMigrationPaths?,
    isProtectedDataAvailable: Bool
  ) -> [AppBootstrapAction] {
    guard state != .unitTestHost, !hasStartedInitialBootstrap else { return [] }
    hasStartedInitialBootstrap = true
    return applyProbe(
      probe,
      paths: paths,
      isProtectedDataAvailable: isProtectedDataAvailable,
      openAction: .openRuntimeSynchronously(isProtectedDataAvailable: isProtectedDataAvailable),
      clearDeferredFlag: false
    )
  }

  mutating func applyDeferredUnlockProbe(
    _ probe: SwiftDataBootstrapProbe,
    paths: LegacyMigrationPaths?,
    isProtectedDataAvailable: Bool
  ) -> [AppBootstrapAction] {
    guard state != .unitTestHost else { return [] }
    return applyProbe(
      probe,
      paths: paths,
      isProtectedDataAvailable: isProtectedDataAvailable,
      openAction: .openRuntimeOffMain(isProtectedDataAvailable: isProtectedDataAvailable),
      clearDeferredFlag: true
    )
  }

  private mutating func applyProbe(
    _ probe: SwiftDataBootstrapProbe,
    paths: LegacyMigrationPaths?,
    isProtectedDataAvailable: Bool,
    openAction: AppBootstrapAction,
    clearDeferredFlag: Bool
  ) -> [AppBootstrapAction] {
    switch probe {
    case .noLegacyStore, .upToDateFastPath:
      return [openAction]

    case .needsMigrationNoRustStore:
      guard let paths else {
        return [openAction]
      }
      if clearDeferredFlag { isDeferredUnlockBootstrapInFlight = false }
      state = .needsMigration(paths)
      deferredBLERestorationUntilStorageReady = false
      return [.removeProtectedDataObserver]

    case .protectedDataInaccessible:
      if clearDeferredFlag { isDeferredUnlockBootstrapInFlight = false }
      if isProtectedDataAvailable {
        if hasAttemptedUnlockedProbe {
          deferredBLERestorationUntilStorageReady = false
          resumeOnNextActive = false
          state = .storageInaccessible
          return [.removeProtectedDataObserver]
        }
        hasAttemptedUnlockedProbe = true
      }
      state = .awaitingFirstUnlockForStorage
      return [.installProtectedDataObserver]
    }
  }

  mutating func runtimeOpened() -> [AppBootstrapAction] {
    guard state != .unitTestHost else { return [] }
    isDeferredUnlockBootstrapInFlight = false
    hasAttemptedUnlockedProbe = false
    resumeOnNextActive = false
    state = .ready
    var actions: [AppBootstrapAction] = [.removeProtectedDataObserver]
    if deferredBLERestorationUntilStorageReady {
      deferredBLERestorationUntilStorageReady = false
      actions.append(.runBluetoothRestoration)
    }
    return actions
  }

  mutating func runtimeOpenFailedWhileLocked() -> [AppBootstrapAction] {
    guard state != .unitTestHost else { return [] }
    isDeferredUnlockBootstrapInFlight = false
    state = .awaitingFirstUnlockForStorage
    return [.installProtectedDataObserver]
  }

  mutating func protectedDataDidBecomeAvailable() -> [AppBootstrapAction] {
    guard hasStartedInitialBootstrap,
          state == .awaitingFirstUnlockForStorage,
          !isDeferredUnlockBootstrapInFlight else { return [] }
    isDeferredUnlockBootstrapInFlight = true
    return [.removeProtectedDataObserver, .runDeferredUnlockBootstrap]
  }

  mutating func requestBluetoothRestoration() -> [AppBootstrapAction] {
    switch state {
    case .ready:
      return [.runBluetoothRestoration]
    case .awaitingFirstUnlockForStorage:
      deferredBLERestorationUntilStorageReady = true
      return []
    case .needsMigration, .migrationFailed, .storageInaccessible, .unitTestHost:
      deferredBLERestorationUntilStorageReady = false
      return []
    }
  }

  mutating func migrationCancelled(
    paths: LegacyMigrationPaths,
    isSceneActive: Bool,
    message: String
  ) -> [AppBootstrapAction] {
    guard state != .unitTestHost else { return [] }
    resumeOnNextActive = !isSceneActive
    deferredBLERestorationUntilStorageReady = false
    state = .migrationFailed(paths: paths, message: message)
    return [.removeProtectedDataObserver]
  }

  mutating func migrationFailed(paths: LegacyMigrationPaths, message: String) -> [AppBootstrapAction] {
    guard state != .unitTestHost else { return [] }
    resumeOnNextActive = false
    deferredBLERestorationUntilStorageReady = false
    state = .migrationFailed(paths: paths, message: message)
    return [.removeProtectedDataObserver]
  }

  mutating func retryMigration(isSceneActive: Bool) -> [AppBootstrapAction] {
    guard case let .migrationFailed(paths, _) = state else { return [] }
    self.isSceneActive = isSceneActive
    hasEnteredActiveScene = isSceneActive
    resumeOnNextActive = false
    migrationAttempt &+= 1
    state = .needsMigration(paths)
    return []
  }

  mutating func sceneBecameActive(isProtectedDataAvailable: Bool) -> [AppBootstrapAction] {
    guard state != .unitTestHost else { return [] }
    isSceneActive = true
    hasEnteredActiveScene = true
    if resumeOnNextActive, case let .migrationFailed(paths, _) = state {
      resumeOnNextActive = false
      migrationAttempt &+= 1
      state = .needsMigration(paths)
      return []
    }
    if hasStartedInitialBootstrap,
       state == .awaitingFirstUnlockForStorage,
       isProtectedDataAvailable,
       !isDeferredUnlockBootstrapInFlight {
      isDeferredUnlockBootstrapInFlight = true
      return [.removeProtectedDataObserver, .runDeferredUnlockBootstrap]
    }
    return []
  }

  mutating func sceneLeftActive() {
    guard state != .unitTestHost else { return }
    isSceneActive = false
  }
}
