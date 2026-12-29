import Foundation
@testable import MC1
import MC1LegacyMigration
@testable import MC1Services
@testable import MC1TestSupport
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
  func `runtime open failure while locked transitions to awaitingFirstUnlockForStorage instead of crashing and recovers on unlock`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    _ = machine.applyInitialProbe(.noLegacyStore, paths: paths, isProtectedDataAvailable: false)
    let deferredActions = machine.runtimeOpenFailedWhileLocked()
    #expect(machine.state == .awaitingFirstUnlockForStorage)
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
    #expect(machine.state == .awaitingFirstUnlockForStorage)
    #expect(initialActions == [.installProtectedDataObserver])

    let bleActionsWhileLocked = machine.requestBluetoothRestoration()
    #expect(bleActionsWhileLocked.isEmpty)
    #expect(machine.deferredBLERestorationUntilStorageReady)

    let unlockActions = machine.protectedDataDidBecomeAvailable()
    #expect(unlockActions == [.removeProtectedDataObserver, .runDeferredUnlockBootstrap])

    let openActions = machine.applyDeferredUnlockProbe(
      .upToDateFastPath(fingerprint: "one-way-v1"),
      paths: paths,
      isProtectedDataAvailable: true
    )
    #expect(openActions == [.openRuntimeOffMain(isProtectedDataAvailable: true)])
    #expect(machine.deferredBLERestorationUntilStorageReady)

    let readyActions = machine.runtimeOpened()
    #expect(machine.state == .ready)
    #expect(!machine.deferredBLERestorationUntilStorageReady)
    #expect(readyActions == [.removeProtectedDataObserver, .runBluetoothRestoration])

    #expect(machine.requestBluetoothRestoration() == [.runBluetoothRestoration])
  }

  @Test
  func `first-upgrade probe enters needsMigration immediately and suppresses BLE restoration`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    #expect(machine.requestBluetoothRestoration().isEmpty)
    #expect(machine.deferredBLERestorationUntilStorageReady)

    let actions = machine.applyInitialProbe(
      .needsMigrationNoRustStore,
      paths: paths,
      isProtectedDataAvailable: true
    )
    #expect(machine.state == .needsMigration(paths))
    #expect(actions == [.removeProtectedDataObserver])
    #expect(!machine.deferredBLERestorationUntilStorageReady)
    #expect(machine.requestBluetoothRestoration().isEmpty)
    #expect(!machine.deferredBLERestorationUntilStorageReady)
  }

  @Test
  func `unit test host suppresses BLE restoration and ignores lifecycle transitions`() {
    var machine = AppBootstrapStateMachine()
    #expect(machine.requestBluetoothRestoration().isEmpty)

    let actions = machine.configureForUnitTestHost()
    #expect(machine.state == .unitTestHost)
    #expect(actions == [.removeProtectedDataObserver])
    #expect(!machine.deferredBLERestorationUntilStorageReady)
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
  func `sceneBecameActive with protected data advances awaitingFirstUnlockForStorage once without duplicate deferred unlock`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    #expect(machine.sceneBecameActive(isProtectedDataAvailable: true).isEmpty)
    #expect(!machine.isDeferredUnlockBootstrapInFlight)

    let initialActions = machine.applyInitialProbe(
      .protectedDataInaccessible,
      paths: paths,
      isProtectedDataAvailable: false
    )
    #expect(machine.state == .awaitingFirstUnlockForStorage)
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
  func `sceneBecameActive without protected data stays in awaitingFirstUnlockForStorage and preserves pending BLE restoration`() {
    let paths = Self.makePaths()
    var machine = AppBootstrapStateMachine()

    _ = machine.applyInitialProbe(
      .protectedDataInaccessible,
      paths: paths,
      isProtectedDataAvailable: false
    )
    #expect(machine.requestBluetoothRestoration().isEmpty)
    #expect(machine.deferredBLERestorationUntilStorageReady)

    let actions = machine.sceneBecameActive(isProtectedDataAvailable: false)
    #expect(actions.isEmpty)
    #expect(machine.state == .awaitingFirstUnlockForStorage)
    #expect(!machine.isDeferredUnlockBootstrapInFlight)
    #expect(machine.deferredBLERestorationUntilStorageReady)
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
    #expect(machine.state == .awaitingFirstUnlockForStorage)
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
    #expect(!machine.deferredBLERestorationUntilStorageReady)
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
  func `LegacyMigrationError dispatches localized userFacingMessage`() {
    let storageError: any Error = LegacyMigrationError.insufficientDiskSpace(requiredBytes: 100, availableBytes: 10)
    #expect(storageError.userFacingMessage == L10n.Settings.Settings.Backup.Migration.Error.insufficientStorage)

    let cancelError: any Error = LegacyMigrationError.cancelled
    #expect(cancelError.userFacingMessage == L10n.Settings.Settings.Backup.Migration.Error.cancelled)

    let writerError: any Error = LegacyMigrationError.writerFailed("disk full")
    #expect(writerError.userFacingMessage == L10n.Settings.Settings.Backup.Migration.Error.failed("disk full"))
  }
}
