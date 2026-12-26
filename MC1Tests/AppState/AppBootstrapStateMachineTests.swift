import Foundation
@testable import MC1
import MC1LegacyMigration
@testable import MC1Services
import Testing
import UIKit

@Suite("AppBootstrapStateMachine")
struct AppBootstrapStateMachineTests {
  private static func makePaths() -> LegacyMigrationPaths {
    let root = URL(fileURLWithPath: "/tmp/mc1-bootstrap-tests", isDirectory: true)
    return LegacyMigrationPaths(
      legacyStoreURL: root.appendingPathComponent("default.store"),
      dbDirectory: root.appendingPathComponent("mc1-rust/db", isDirectory: true),
      stagingDirectory: root.appendingPathComponent("mc1-rust/staging", isDirectory: true),
      legacyTextRulesURL: root.appendingPathComponent("TextRules.json"),
      rustTextRulesURL: root.appendingPathComponent("mc1-rust/TextRules.json")
    )
  }

  @Test(arguments: [
    (SwiftDataBootstrapProbe.noLegacyStore, true),
    (SwiftDataBootstrapProbe.noLegacyStore, false),
    (SwiftDataBootstrapProbe.upToDateFastPath(fingerprint: String(repeating: "a", count: 64)), true),
    (SwiftDataBootstrapProbe.upToDateFastPath(fingerprint: String(repeating: "b", count: 64)), false),
  ])
  func `steady-state unlocked and Locked-AFU probes open runtime synchronously and transition to ready`(
    probe: SwiftDataBootstrapProbe,
    isProtected: Bool
  ) {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    let initialActions = machine.applyInitialProbe(probe, paths: paths, isProtectedDataAvailable: isProtected)
    #expect(initialActions == [.openRuntimeSynchronously(isProtectedDataAvailable: isProtected)])

    let readyActions = machine.runtimeOpened()
    #expect(machine.state == .ready)
    #expect(readyActions == [.removeProtectedDataObserver])
  }

  @Test
  func `runtime open failure while locked transitions to awaitingProtectedData instead of crashing and recovers on unlock`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    _ = machine.applyInitialProbe(.noLegacyStore, paths: paths, isProtectedDataAvailable: false)
    let deferredActions = machine.runtimeOpenFailedWhileLocked()
    #expect(machine.state == .awaitingProtectedData)
    #expect(deferredActions == [.installProtectedDataObserver])

    let unlockActions = machine.protectedDataDidBecomeAvailable()
    #expect(unlockActions == [.removeProtectedDataObserver, .runDeferredUnlockBootstrap])
    #expect(machine.protectedDataDidBecomeAvailable().isEmpty)

    let probeActions = machine.applyDeferredUnlockProbe(.noLegacyStore, paths: paths, isProtectedDataAvailable: true)
    #expect(probeActions == [.openRuntimeOffMain(isProtectedDataAvailable: true)])

    let readyActions = machine.runtimeOpened()
    #expect(machine.state == .ready)
    #expect(readyActions == [.removeProtectedDataObserver])
    #expect(!machine.isDeferredUnlockBootstrapInFlight)
  }

  @Test
  func `True-BFU probe buffers BLE restoration across unlock and slow verification then runs it once ready`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    let initialActions = machine.applyInitialProbe(
      .protectedDataInaccessible,
      paths: paths,
      isProtectedDataAvailable: false
    )
    #expect(machine.state == .awaitingProtectedData)
    #expect(initialActions == [.installProtectedDataObserver])

    let bleActionsWhileLocked = machine.requestBluetoothRestoration()
    #expect(bleActionsWhileLocked.isEmpty)
    #expect(machine.pendingBluetoothRestoration)

    let unlockActions = machine.protectedDataDidBecomeAvailable()
    #expect(unlockActions == [.removeProtectedDataObserver, .runDeferredUnlockBootstrap])

    let verifyActions = machine.applyDeferredUnlockProbe(
      .requiresSlowVerification,
      paths: paths,
      isProtectedDataAvailable: true
    )
    #expect(machine.state == .verifyingMigration(paths))
    #expect(verifyActions == [.removeProtectedDataObserver, .runSlowVerification(paths)])
    #expect(machine.pendingBluetoothRestoration)

    let openActions = machine.applySlowVerificationOutcome(
      .readyForRuntime(isProtectedDataAvailable: true),
      paths: paths
    )
    #expect(openActions == [.openRuntimeOffMain(isProtectedDataAvailable: true)])

    let readyActions = machine.runtimeOpened()
    #expect(machine.state == .ready)
    #expect(!machine.pendingBluetoothRestoration)
    #expect(readyActions == [.removeProtectedDataObserver, .runBluetoothRestoration])

    #expect(machine.requestBluetoothRestoration() == [.runBluetoothRestoration])
  }

  @Test
  func `first-upgrade probe enters needsMigration immediately and suppresses BLE restoration`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    #expect(machine.requestBluetoothRestoration().isEmpty)
    #expect(machine.pendingBluetoothRestoration)

    let actions = machine.applyInitialProbe(
      .needsMigrationNoRustStore,
      paths: paths,
      isProtectedDataAvailable: true
    )
    #expect(machine.state == .needsMigration(paths))
    #expect(actions == [.removeProtectedDataObserver])
    #expect(!machine.pendingBluetoothRestoration)
    #expect(machine.requestBluetoothRestoration().isEmpty)
    #expect(!machine.pendingBluetoothRestoration)
  }

  @Test
  func `slow verification fail-closed branches defer when locked and fail when store exists unlocked`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    let initialActions = machine.applyInitialProbe(
      .requiresSlowVerification,
      paths: paths,
      isProtectedDataAvailable: false
    )
    #expect(machine.state == .verifyingMigration(paths))
    #expect(initialActions == [.removeProtectedDataObserver, .runSlowVerification(paths)])
    #expect(machine.requestBluetoothRestoration().isEmpty)
    #expect(machine.pendingBluetoothRestoration)

    let lockedActions = machine.applySlowVerificationOutcome(.deferredUntilUnlock, paths: paths)
    #expect(machine.state == .awaitingProtectedData)
    #expect(lockedActions == [.installProtectedDataObserver])
    #expect(machine.pendingBluetoothRestoration)

    let failedActions = machine.applySlowVerificationOutcome(.failed(message: "corrupt store"), paths: paths)
    #expect(machine.state == .migrationFailed(paths: paths, message: "corrupt store"))
    #expect(failedActions == [.removeProtectedDataObserver])
    #expect(!machine.pendingBluetoothRestoration)
    #expect(machine.requestBluetoothRestoration().isEmpty)
  }

  @Test
  func `unit test host suppresses BLE restoration and ignores lifecycle transitions`() {
    var machine = AppBootstrapStateMachine()
    #expect(machine.requestBluetoothRestoration().isEmpty)

    let actions = machine.configureForUnitTestHost()
    #expect(machine.state == .unitTestHost)
    #expect(actions == [.removeProtectedDataObserver])
    #expect(!machine.pendingBluetoothRestoration)
    #expect(machine.requestBluetoothRestoration().isEmpty)
    #expect(machine.protectedDataDidBecomeAvailable().isEmpty)
    #expect(machine.sceneBecameActive(isProtectedDataAvailable: true).isEmpty)
  }

  @Test
  func `migration expiry while backgrounded arms resumeOnNextActive and auto-resumes on sceneBecameActive`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    _ = machine.applyInitialProbe(.needsMigrationNoRustStore, paths: paths, isProtectedDataAvailable: true)
    _ = machine.sceneBecameActive(isProtectedDataAvailable: true)
    #expect(machine.hasEnteredActiveScene)
    #expect(machine.isSceneActive)

    machine.sceneLeftActive()
    #expect(!machine.isSceneActive)
    #expect(machine.hasEnteredActiveScene)

    let cancelActions = machine.migrationCancelled(
      paths: paths,
      isSceneActive: machine.isSceneActive,
      message: LegacyMigrationError.cancelled.userFacingMessage
    )
    #expect(cancelActions == [.removeProtectedDataObserver])
    #expect(machine.resumeOnNextActive)
    #expect(machine.state == .migrationFailed(paths: paths, message: LegacyMigrationError.cancelled.userFacingMessage))
    #expect(machine.migrationAttempt == 0)

    _ = machine.sceneBecameActive(isProtectedDataAvailable: true)
    #expect(!machine.resumeOnNextActive)
    #expect(machine.state == .needsMigration(paths))
    #expect(machine.migrationAttempt == 1)

    _ = machine.migrationCancelled(
      paths: paths,
      isSceneActive: true,
      message: LegacyMigrationError.cancelled.userFacingMessage
    )
    #expect(!machine.resumeOnNextActive)
    _ = machine.sceneBecameActive(isProtectedDataAvailable: true)
    #expect(machine.state == .migrationFailed(paths: paths, message: LegacyMigrationError.cancelled.userFacingMessage))

    _ = machine.retryMigration(isSceneActive: true)
    #expect(machine.state == .needsMigration(paths))
    #expect(machine.migrationAttempt == 2)
  }

  @Test
  func `sceneBecameActive with protected data advances awaitingProtectedData once without duplicate deferred unlock`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    #expect(machine.sceneBecameActive(isProtectedDataAvailable: true).isEmpty)
    #expect(!machine.isDeferredUnlockBootstrapInFlight)

    let initialActions = machine.applyInitialProbe(
      .protectedDataInaccessible,
      paths: paths,
      isProtectedDataAvailable: false
    )
    #expect(machine.state == .awaitingProtectedData)
    #expect(initialActions == [.installProtectedDataObserver])
    #expect(machine.applyInitialProbe(.noLegacyStore, paths: paths, isProtectedDataAvailable: true).isEmpty)

    let activeActions = machine.sceneBecameActive(isProtectedDataAvailable: true)
    #expect(activeActions == [.removeProtectedDataObserver, .runDeferredUnlockBootstrap])
    #expect(machine.isDeferredUnlockBootstrapInFlight)
    #expect(machine.sceneBecameActive(isProtectedDataAvailable: true).isEmpty)
    #expect(machine.protectedDataDidBecomeAvailable().isEmpty)

    let probeActions = machine.applyDeferredUnlockProbe(.noLegacyStore, paths: paths, isProtectedDataAvailable: true)
    #expect(probeActions == [.openRuntimeOffMain(isProtectedDataAvailable: true)])
    _ = machine.runtimeOpened()
    #expect(machine.state == .ready)
    #expect(!machine.isDeferredUnlockBootstrapInFlight)
  }

  @Test
  func `sceneBecameActive without protected data stays in awaitingProtectedData and preserves pending BLE restoration`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    _ = machine.applyInitialProbe(
      .protectedDataInaccessible,
      paths: paths,
      isProtectedDataAvailable: false
    )
    #expect(machine.requestBluetoothRestoration().isEmpty)
    #expect(machine.pendingBluetoothRestoration)

    let actions = machine.sceneBecameActive(isProtectedDataAvailable: false)
    #expect(actions.isEmpty)
    #expect(machine.state == .awaitingProtectedData)
    #expect(!machine.isDeferredUnlockBootstrapInFlight)
    #expect(machine.pendingBluetoothRestoration)
  }

  @Test
  func `unlocked protectedDataInaccessible stops retrying after one attempt and transitions to storageInaccessible`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    let initialActions = machine.applyInitialProbe(
      .protectedDataInaccessible,
      paths: paths,
      isProtectedDataAvailable: true
    )
    #expect(machine.state == .awaitingProtectedData)
    #expect(machine.hasAttemptedUnlockedProbe)
    #expect(initialActions == [.installProtectedDataObserver])

    let unlockActions = machine.protectedDataDidBecomeAvailable()
    #expect(unlockActions == [.removeProtectedDataObserver, .runDeferredUnlockBootstrap])

    let terminalActions = machine.applyDeferredUnlockProbe(
      .protectedDataInaccessible,
      paths: paths,
      isProtectedDataAvailable: true
    )
    #expect(machine.state == .storageInaccessible)
    #expect(terminalActions == [.removeProtectedDataObserver])
    #expect(!machine.isDeferredUnlockBootstrapInFlight)
    #expect(!machine.pendingBluetoothRestoration)
    #expect(machine.protectedDataDidBecomeAvailable().isEmpty)
  }

  @Test
  @MainActor
  func `BackgroundTaskRunner ends task synchronously on expiration, thrown errors, and forwards host cancellation`() async throws {
    let taskID = UIBackgroundTaskIdentifier(rawValue: 42)
    var events: [String] = []
    var capturedExpiration: (@MainActor () -> Void)?
    let container = try TestRustContainer(rootDirectory: nil)
    defer { container.shutdown() }
    let workToken = container.host.beginBackgroundWork()
    defer { workToken.finish() }

    let runner = BackgroundTaskRunner(
      begin: { name, onExpiration in
        events.append("begin:\(name)")
        capturedExpiration = onExpiration
        return taskID
      },
      end: { endedID in
        events.append("end:\(endedID.rawValue):tokenCancelled=\(workToken.isCancelled)")
      }
    )

    let cancelHandle = LegacyMigrationCancelHandle()
    do {
      let _: Int = try await runner.run(
        named: "LegacySwiftDataMigration",
        host: container.host,
        onExpiration: {
          events.append("cancel:\(workToken.isCancelled)")
          cancelHandle.cancel()
        }
      ) {
        capturedExpiration?()
        #expect(cancelHandle.isCancelled)
        #expect(workToken.isCancelled)
        #expect(events == ["begin:LegacySwiftDataMigration", "cancel:true", "end:42:tokenCancelled=true"])
        throw LegacyMigrationError.cancelled
      }
      Issue.record("Expected LegacyMigrationError.cancelled")
    } catch LegacyMigrationError.cancelled {
      #expect(events == ["begin:LegacySwiftDataMigration", "cancel:true", "end:42:tokenCancelled=true"])
    } catch {
      Issue.record("Unexpected error: \(error)")
    }

    var thrownEvents: [String] = []
    let thrownRunner = BackgroundTaskRunner(
      begin: { name, _ in
        thrownEvents.append("begin:\(name)")
        return UIBackgroundTaskIdentifier(rawValue: 43)
      },
      end: { endedID in
        thrownEvents.append("end:\(endedID.rawValue)")
      }
    )
    do {
      let _: Int = try await thrownRunner.run(named: "ThrownWithoutExpiry") {
        throw LegacyMigrationError.writerFailed("boom")
      }
      Issue.record("Expected writerFailed")
    } catch LegacyMigrationError.writerFailed("boom") {
      #expect(thrownEvents == ["begin:ThrownWithoutExpiry", "end:43"])
    } catch {
      Issue.record("Unexpected error: \(error)")
    }

    var syncEvents: [String] = []
    let syncContainer = try TestRustContainer(rootDirectory: nil)
    defer { syncContainer.shutdown() }
    let syncToken = syncContainer.host.beginBackgroundWork()
    defer { syncToken.finish() }
    let syncRunner = BackgroundTaskRunner(
      begin: { name, onExpiration in
        syncEvents.append("begin:\(name)")
        onExpiration()
        return UIBackgroundTaskIdentifier(rawValue: 44)
      },
      end: { endedID in
        syncEvents.append("end:\(endedID.rawValue):tokenCancelled=\(syncToken.isCancelled)")
      }
    )
    let syncResult = await syncRunner.run(
      named: "SyncExpire",
      host: syncContainer.host,
      onExpiration: {
        syncEvents.append("cancel:\(syncToken.isCancelled)")
      }
    ) {
      syncEvents.append("body")
      return 7
    }
    #expect(syncResult == 7)
    #expect(syncToken.isCancelled)
    #expect(syncEvents == ["begin:SyncExpire", "cancel:true", "end:44:tokenCancelled=true", "body"])
  }

  @Test
  func `LegacyMigrationError and SwiftDataFingerprintError dispatch localized userFacingMessage`() {
    let storageError: any Error = LegacyMigrationError.insufficientDiskSpace(requiredBytes: 100, availableBytes: 10)
    #expect(storageError.userFacingMessage == L10n.Settings.Settings.Backup.Migration.Error.insufficientStorage)

    let cancelError: any Error = LegacyMigrationError.cancelled
    #expect(cancelError.userFacingMessage == L10n.Settings.Settings.Backup.Migration.Error.cancelled)

    let writerError: any Error = LegacyMigrationError.writerFailed("disk full")
    #expect(writerError.userFacingMessage == L10n.Settings.Settings.Backup.Migration.Error.failed("disk full"))

    let fpError: any Error = SwiftDataFingerprintError.sqliteOpenFailed(code: 14, message: "unable to open")
    #expect(fpError.userFacingMessage == L10n.Settings.Settings.Backup.Migration.Error.failed("unable to open"))
  }
}
