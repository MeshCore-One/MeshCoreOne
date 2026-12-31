import CryptoKit
import Foundation
import MC1FFIBindings
@testable import MC1LegacyMigration
@testable import MC1Services
import os
import SQLite3
import SwiftData
import Testing

@Suite("LegacySwiftDataMigrator")
struct LegacySwiftDataMigratorTests {
  private final class NoopEventObserver: Mc1EventObserver, Sendable {
    func onEvents(batch _: FfiEventBatch) {}
  }

  private final class NoopSecretStore: FfiSecretStore, Sendable {
    func loadSecret(scope _: SecretScope, publicKey _: PublicKey) -> FfiSecretLoadResult { .notFound }
    func saveSecret(scope _: SecretScope, publicKey _: PublicKey, secretUtf8 _: Data) -> FfiSecretWriteResult { .ok }
    func deleteSecret(scope _: SecretScope, publicKey _: PublicKey) -> FfiSecretWriteResult { .ok }
  }

  private struct TestWorkspace {
    let rootURL: URL
    let appSupportURL: URL
    let paths: LegacyMigrationPaths
    let defaultsSuiteName: String
    let defaults: UserDefaults

    init() throws {
      rootURL = FileManager.default.temporaryDirectory
        .appendingPathComponent("mc1-legacy-migration-\(UUID().uuidString)", isDirectory: true)
      appSupportURL = rootURL.appendingPathComponent("ApplicationSupport", isDirectory: true)
      let rustRoot = appSupportURL.appendingPathComponent("mc1-rust", isDirectory: true)
      try FileManager.default.createDirectory(at: appSupportURL, withIntermediateDirectories: true)
      paths = LegacyMigrationPaths(
        legacyStoreURL: appSupportURL.appendingPathComponent("default.store", isDirectory: false),
        dbDirectory: rustRoot.appendingPathComponent("db", isDirectory: true),
        stagingDirectory: rustRoot.appendingPathComponent("staging", isDirectory: true),
        legacyTextRulesURL: appSupportURL.appendingPathComponent("TextRules.json", isDirectory: false)
      )
      defaultsSuiteName = "com.mc1.tests.legacy-migration.\(UUID().uuidString)"
      guard let suite = UserDefaults(suiteName: defaultsSuiteName) else {
        throw CocoaError(.fileNoSuchFile)
      }
      defaults = suite
    }

    func cleanup() {
      defaults.removePersistentDomain(forName: defaultsSuiteName)
      try? FileManager.default.removeItem(at: rootURL)
    }
  }

  private struct HistoricalFixtureIDs {
    let oldDeviceID: UUID
    let blePeripheralID: UUID
    let devicePublicKey: Data
    let canonicalContactID: UUID
    let duplicateContactID: UUID
    let contactPublicKey: Data
    let contactTextRulesID: UUID
    let duplicateContactTextRulesID: UUID
    let repeaterContactID: UUID
    let channelID: UUID
    let channelTextRulesID: UUID
    let dmMessageID: UUID
    let channelMessageID: UUID
    let validRepeatID: UUID
    let orphanRepeatID: UUID
    let validReactionID: UUID
    let orphanReactionID: UUID
    let canonicalSessionID: UUID
    let duplicateSessionID: UUID
    let sessionPublicKey: Data
    let sessionTextRulesID: UUID
    let repeaterSessionID: UUID
    let validRoomMessageID: UUID
    let orphanRoomMessageID: UUID
    let savedTracePathID: UUID
    let validTraceRunID: UUID
    let orphanTraceRunID: UUID
    let blockedSenderID: UUID
    let selfSnapshotID: UUID
    let discoveredNodeID: UUID
    let rxLogID: UUID
    let debugLogID: UUID
    let linkPreviewURL: String
    let pendingEraseRadioID: UUID
    let pendingErasePairingID: UUID
    let validPendingSendID: UUID
    let legacyPendingSendID: UUID
    let recentlyBlockedID: UUID
    let avatarBlob: Data
    let previewImageBlob: Data
    let previewIconBlob: Data
    let linkPreviewImageBlob: Data
    let dmCreatedAt: Date
    let dmStaleSortDate: Date
    let textRuleID: UUID
  }

  // MARK: - Entity Name Mapping

  @Test
  func `schema entity names match CoreData Z-table entity names across all 20 models`() {
    #expect(Schema.entityName(for: MC1LegacyMigration.Device.self) == "Device")
    #expect(Schema.entityName(for: MC1LegacyMigration.Contact.self) == "Contact")
    #expect(Schema.entityName(for: MC1LegacyMigration.ContactAvatarRecord.self) == "ContactAvatarRecord")
    #expect(Schema.entityName(for: MC1LegacyMigration.Channel.self) == "Channel")
    #expect(Schema.entityName(for: MC1LegacyMigration.Message.self) == "Message")
    #expect(Schema.entityName(for: MC1LegacyMigration.MessageRepeat.self) == "MessageRepeat")
    #expect(Schema.entityName(for: MC1LegacyMigration.Reaction.self) == "Reaction")
    #expect(Schema.entityName(for: MC1LegacyMigration.RemoteNodeSession.self) == "RemoteNodeSession")
    #expect(Schema.entityName(for: MC1LegacyMigration.RoomMessage.self) == "RoomMessage")
    #expect(Schema.entityName(for: MC1LegacyMigration.SavedTracePath.self) == "SavedTracePath")
    #expect(Schema.entityName(for: MC1LegacyMigration.TracePathRun.self) == "TracePathRun")
    #expect(Schema.entityName(for: MC1LegacyMigration.RxLogEntry.self) == "RxLogEntry")
    #expect(Schema.entityName(for: MC1LegacyMigration.DebugLogEntry.self) == "DebugLogEntry")
    #expect(Schema.entityName(for: MC1LegacyMigration.LinkPreviewData.self) == "LinkPreviewData")
    #expect(Schema.entityName(for: MC1LegacyMigration.DiscoveredNode.self) == "DiscoveredNode")
    #expect(Schema.entityName(for: MC1LegacyMigration.NodeStatusSnapshot.self) == "NodeStatusSnapshot")
    #expect(Schema.entityName(for: MC1LegacyMigration.BlockedChannelSender.self) == "BlockedChannelSender")
    #expect(Schema.entityName(for: MC1LegacyMigration.PendingRadioErase.self) == "PendingRadioErase")
    #expect(Schema.entityName(for: MC1LegacyMigration.PendingSend.self) == "PendingSend")
    #expect(Schema.entityName(for: MC1LegacyMigration.RecentlyBlockedMessage.self) == "RecentlyBlockedMessage")
    #expect(LegacySchema.modelTypes.count == 20)
  }

  // MARK: - Full Historical Corpus + Dirty WAL + External Storage + Backup Round-Trip

  @Test
  func `migrates real historical SwiftData store with uncheckpointed WAL, external blobs, dedup, text rules, and backup parity`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let fixture = try seedHistoricalStore(workspace: workspace)

    let supportDir = workspace.appSupportURL.appendingPathComponent(".default_SUPPORT", isDirectory: true)
    #expect(FileManager.default.fileExists(atPath: supportDir.path))
    let walURL = URL(fileURLWithPath: workspace.paths.legacyStoreURL.path + "-wal")
    let walSizeBefore = (try? FileManager.default.attributesOfItem(atPath: walURL.path)[.size] as? NSNumber)?.intValue ?? 0
    #expect(walSizeBefore > 0)

    let shmURL = URL(fileURLWithPath: workspace.paths.legacyStoreURL.path + "-shm")
    try? FileManager.default.removeItem(at: shmURL)

    let storeHashBefore = try sha256OfFile(workspace.paths.legacyStoreURL)
    let walHashBefore = try sha256OfFile(walURL)
    let legacyTextRulesBytesBefore = try Data(contentsOf: workspace.paths.legacyTextRulesURL)

    let preCheck = try SwiftDataFingerprint.check(
      legacyStoreURL: workspace.paths.legacyStoreURL,
      dbDirectory: workspace.paths.dbDirectory
    )
    guard case let .needsMigration(expectedFingerprint) = preCheck else {
      Issue.record("Expected needsMigration before migration, got \(preCheck)")
      return
    }

    let progressRecorder = ProgressRecorder()
    let migrator = LegacySwiftDataMigrator()
    let result = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_000),
      onProgress: { progress in
        progressRecorder.record(progress)
      }
    )

    #expect(result.fingerprint == expectedFingerprint)
    #expect(result.migratedTextRulesCount == 1)
    #expect(progressRecorder.phases.contains(.preflight))
    #expect(progressRecorder.phases.contains(.cloningStore))
    #expect(progressRecorder.phases.contains(.finalizing))
    #expect(progressRecorder.phases.last == .completed)

    #expect(try sha256OfFile(workspace.paths.legacyStoreURL) == storeHashBefore)
    #expect(try sha256OfFile(walURL) == walHashBefore)
    #expect(try Data(contentsOf: workspace.paths.legacyTextRulesURL) == legacyTextRulesBytesBefore)

    let stagingEntries = (try? FileManager.default.contentsOfDirectory(atPath: workspace.paths.stagingDirectory.path)) ?? []
    #expect(!stagingEntries.contains(where: { $0.hasPrefix("swiftdata-clone-") }))

    let expectedRadioID = try TestUUIDv5.radio(publicKey: fixture.devicePublicKey)
    let expectedCanonicalContactID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: fixture.contactPublicKey)
    let expectedSessionID = try TestUUIDv5.room(radioID: expectedRadioID, publicKey: fixture.sessionPublicKey)

    #expect(!workspace.defaults.bool(forKey: "hasPopulatedRadioIDs"))
    let newRadioIDString = try #require(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID))
    let migratedRadioID = try #require(UUID(uuidString: newRadioIDString))
    #expect(migratedRadioID == expectedRadioID)
    #expect(migratedRadioID != fixture.oldDeviceID)
    #expect(workspace.defaults.bool(forKey: "device.\(migratedRadioID.uuidString).autoUpdateLocation"))
    #expect(workspace.defaults.string(forKey: "device.\(migratedRadioID.uuidString).gpsSource") == "radio")
    #expect(workspace.defaults.object(forKey: "device.\(fixture.oldDeviceID.uuidString).autoUpdateLocation") == nil)
    #expect(workspace.defaults.object(forKey: "device.\(fixture.oldDeviceID.uuidString).gpsSource") == nil)

    let rustRootTextRulesURL = workspace.appSupportURL
      .appendingPathComponent("mc1-rust/TextRules.json", isDirectory: false)
    #expect(!FileManager.default.fileExists(atPath: rustRootTextRulesURL.path))

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let migratedTextRules = try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    #expect(migratedTextRules.rules.count == 1)
    let migratedRule = try #require(migratedTextRules.rules.first)
    #expect(migratedRule.id == fixture.textRuleID)
    #expect(migratedRule.phrase == "spam")
    #expect(migratedRule.lookIn == .message)
    #expect(migratedRule.match == .contains)
    #expect(migratedTextRules.selection(for: .publicChannel) == .all)
    #expect(migratedTextRules.selection(for: .privateChannel) == .off)
    #expect(migratedTextRules.selection(for: .hashtagChannel) == .fixed([]))
    #expect(migratedTextRules.selection(for: .directMessage) == .fixed([
      TextRulesPreference.Key(radioID: migratedRadioID, conversationID: expectedCanonicalContactID)
    ]))
    #expect(migratedTextRules.selection(for: .room) == .fixed([
      TextRulesPreference.Key(radioID: migratedRadioID, conversationID: expectedSessionID)
    ]))

    try assertMigratedRuntimeReadbacks(
      runtime: runtime,
      migratedRadioID: migratedRadioID,
      fixture: fixture
    )

    try assertPendingSendReadback(
      sqliteURL: workspace.paths.dbDirectory.appendingPathComponent("mc1.sqlite"),
      migratedRadioID: migratedRadioID,
      fixture: fixture
    )

    try assertBackupRoundTripParity(
      sourceRuntime: runtime,
      migratedRadioID: migratedRadioID,
      fixture: fixture,
      rootURL: workspace.rootURL
    )
  }

  // MARK: - One-Way Migration Guard

  @Test
  func `one-way migration check ignores post-migration legacy store mutations`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let absentStatus = try SwiftDataFingerprint.check(
      legacyStoreURL: workspace.paths.legacyStoreURL,
      dbDirectory: workspace.paths.dbDirectory
    )
    #expect(absentStatus == .noLegacyStore)
    #expect(!FileManager.default.fileExists(atPath: workspace.paths.legacyStoreURL.path))

    _ = try seedHistoricalStore(workspace: workspace)
    let migrator = LegacySwiftDataMigrator()
    let firstResult = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_000)
    )

    let upToDateStatus = try SwiftDataFingerprint.check(
      legacyStoreURL: workspace.paths.legacyStoreURL,
      dbDirectory: workspace.paths.dbDirectory
    )
    #expect(upToDateStatus == .upToDate(fingerprint: firstResult.fingerprint))

    try executeSQLite(
      at: workspace.paths.legacyStoreURL,
      sql: """
      INSERT INTO ZDEBUGLOGENTRY (Z_PK, Z_ENT, Z_OPT, ZLEVEL, ZTIMESTAMP, ZCATEGORY, ZMESSAGE, ZSUBSYSTEM, ZID)
      VALUES (999, (SELECT Z_ENT FROM Z_PRIMARYKEY WHERE Z_NAME = 'DebugLogEntry'), 1, 2, 760000000.0, 'Rollback', 'written after rollback', 'com.mc1', X'01020304050640078008090A0B0C0D0E');
      """
    )

    let postMutationStatus = try SwiftDataFingerprint.check(
      legacyStoreURL: workspace.paths.legacyStoreURL,
      dbDirectory: workspace.paths.dbDirectory
    )
    #expect(postMutationStatus == .upToDate(fingerprint: firstResult.fingerprint))
    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: true
      ) == .upToDateFastPath(fingerprint: firstResult.fingerprint)
    )
  }

  // MARK: - Disk Space Preflight & Cancellation

  @Test
  func `preflight rejects insufficient disk space and cancellation cleans up staging`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }
    _ = try seedHistoricalStore(workspace: workspace)

    let lowSpaceMigrator = LegacySwiftDataMigrator(availableDiskSpaceProvider: { _ in 16 })
    await #expect(throws: LegacyMigrationError.self) {
      _ = try await lowSpaceMigrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName
      )
    }
    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent("mc1.sqlite")
    #expect(!FileManager.default.fileExists(atPath: sqliteURL.path))

    let cancelHandle = LegacyMigrationCancelHandle()
    cancelHandle.cancel()
    let normalMigrator = LegacySwiftDataMigrator()
    do {
      _ = try await normalMigrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName,
        cancelHandle: cancelHandle
      )
      Issue.record("Expected cancellation error")
    } catch let error as LegacyMigrationError {
      #expect(error == .cancelled)
    }
    #expect(!FileManager.default.fileExists(atPath: sqliteURL.path))
    let stagingEntries = (try? FileManager.default.contentsOfDirectory(atPath: workspace.paths.stagingDirectory.path)) ?? []
    #expect(!stagingEntries.contains(where: { $0.hasPrefix("swiftdata-clone-") }))
  }

  @Test
  func `cancellation during finalize leaves TextRules.json and UserDefaults byte-for-byte untouched`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }
    let fixture = try seedHistoricalStore(workspace: workspace)
    let legacyTextRulesBytesBefore = try Data(contentsOf: workspace.paths.legacyTextRulesURL)

    let sentinelRadioID = UUID().uuidString
    workspace.defaults.set(sentinelRadioID, forKey: PersistenceKeys.lastConnectedRadioID)
    let hadPopulatedRadioIDsBefore = workspace.defaults.bool(forKey: "hasPopulatedRadioIDs")

    let cancelHandle = LegacyMigrationCancelHandle()
    let progressRecorder = ProgressRecorder()
    let migrator = LegacySwiftDataMigrator()

    do {
      _ = try await migrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName,
        now: Date(timeIntervalSince1970: 1_750_000_000),
        cancelHandle: cancelHandle,
        onProgress: { progress in
          progressRecorder.record(progress)
          if progress.phase == .finalizing {
            cancelHandle.cancel()
          }
        }
      )
      Issue.record("Expected cancellation during finalize to throw LegacyMigrationError.cancelled")
    } catch let error as LegacyMigrationError {
      #expect(error == .cancelled)
    }

    #expect(progressRecorder.phases.contains(.migratingTextRules))
    #expect(progressRecorder.phases.contains(.finalizing))
    #expect(!progressRecorder.phases.contains(.completed))

    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)
    #expect(!FileManager.default.fileExists(atPath: sqliteURL.path))
    #expect(try Data(contentsOf: workspace.paths.legacyTextRulesURL) == legacyTextRulesBytesBefore)
    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == sentinelRadioID)
    #expect(workspace.defaults.bool(forKey: "hasPopulatedRadioIDs") == hadPopulatedRadioIDsBefore)
    #expect(workspace.defaults.object(forKey: "device.\(fixture.oldDeviceID.uuidString).autoUpdateLocation") != nil)
  }

  @Test
  func `sweeps leftover swiftdata-clone staging directories before preflight`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }
    _ = try seedHistoricalStore(workspace: workspace)

    try FileManager.default.createDirectory(at: workspace.paths.stagingDirectory, withIntermediateDirectories: true)
    let staleCloneDir = workspace.paths.stagingDirectory.appendingPathComponent(
      "swiftdata-clone-orphaned-\(UUID().uuidString)",
      isDirectory: true
    )
    try FileManager.default.createDirectory(at: staleCloneDir, withIntermediateDirectories: true)
    try Data("stale".utf8).write(to: staleCloneDir.appendingPathComponent("default.store"))
    let siblingFile = workspace.paths.stagingDirectory.appendingPathComponent("keep-sibling.tmp")
    try Data("keep".utf8).write(to: siblingFile)
    #expect(FileManager.default.fileExists(atPath: staleCloneDir.path))

    let lowSpaceMigrator = LegacySwiftDataMigrator(availableDiskSpaceProvider: { _ in 16 })
    await #expect(throws: LegacyMigrationError.self) {
      _ = try await lowSpaceMigrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName
      )
    }

    #expect(!FileManager.default.fileExists(atPath: staleCloneDir.path))
    #expect(FileManager.default.fileExists(atPath: siblingFile.path))
  }

  @Test
  func `resolveAvailableDiskSpace falls back when important capacity is zero and preserves zero on full volumes`() {
    #expect(
      LegacySwiftDataMigrator.resolveAvailableDiskSpace(
        importantUsage: 0,
        standardCapacity: 128_000_000,
        systemFreeSize: nil
      ) == 128_000_000
    )
    #expect(
      LegacySwiftDataMigrator.resolveAvailableDiskSpace(
        importantUsage: 0,
        standardCapacity: nil,
        systemFreeSize: 64_000_000
      ) == 64_000_000
    )
    #expect(
      LegacySwiftDataMigrator.resolveAvailableDiskSpace(
        importantUsage: 0,
        standardCapacity: 0,
        systemFreeSize: 0
      ) == 0
    )
    #expect(
      LegacySwiftDataMigrator.resolveAvailableDiskSpace(
        importantUsage: 0,
        standardCapacity: nil,
        systemFreeSize: 0
      ) == 0
    )
    #expect(
      LegacySwiftDataMigrator.resolveAvailableDiskSpace(
        importantUsage: 500_000_000,
        standardCapacity: 100_000_000,
        systemFreeSize: nil
      ) == 500_000_000
    )
    #expect(
      LegacySwiftDataMigrator.resolveAvailableDiskSpace(
        importantUsage: 50_000_000,
        standardCapacity: 100_000_000,
        systemFreeSize: nil
      ) == 100_000_000
    )
    #expect(
      LegacySwiftDataMigrator.resolveAvailableDiskSpace(
        importantUsage: -1,
        standardCapacity: -1,
        systemFreeSize: 4096
      ) == 4096
    )
    #expect(
      LegacySwiftDataMigrator.resolveAvailableDiskSpace(
        importantUsage: nil,
        standardCapacity: nil,
        systemFreeSize: nil
      ) == 0
    )
  }

  @Test
  func `mid-clone ENOSPC maps to insufficientDiskSpace, cleans up cloneDir, and leaves source store untouched`() async throws {
    let cocoaOutOfSpace = CocoaError(.fileWriteOutOfSpace)
    let posixOutOfSpace = POSIXError(.ENOSPC)
    let wrappedPosixOutOfSpace = NSError(
      domain: NSCocoaErrorDomain,
      code: NSFileWriteUnknownError,
      userInfo: [NSUnderlyingErrorKey: NSError(domain: NSPOSIXErrorDomain, code: Int(ENOSPC))]
    )
    let deeplyWrappedOutOfSpace = NSError(
      domain: "com.mc1.tests",
      code: 1,
      userInfo: [NSUnderlyingErrorKey: wrappedPosixOutOfSpace]
    )

    #expect(LegacySwiftDataMigrator.isOutOfDiskSpaceError(cocoaOutOfSpace))
    #expect(LegacySwiftDataMigrator.isOutOfDiskSpaceError(posixOutOfSpace))
    #expect(LegacySwiftDataMigrator.isOutOfDiskSpaceError(wrappedPosixOutOfSpace))
    #expect(LegacySwiftDataMigrator.isOutOfDiskSpaceError(deeplyWrappedOutOfSpace))
    #expect(!LegacySwiftDataMigrator.isOutOfDiskSpaceError(CocoaError(.fileNoSuchFile)))
    #expect(!LegacySwiftDataMigrator.isOutOfDiskSpaceError(POSIXError(.EACCES)))

    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }
    _ = try seedHistoricalStore(workspace: workspace)

    let fileManager = FileManager.default
    let walURL = URL(fileURLWithPath: workspace.paths.legacyStoreURL.path + "-wal")
    #expect(fileManager.fileExists(atPath: walURL.path))
    let storeHashBefore = try sha256OfFile(workspace.paths.legacyStoreURL)
    let walHashBefore = try sha256OfFile(walURL)
    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)

    let injectedErrors: [any Error & Sendable] = [cocoaOutOfSpace, wrappedPosixOutOfSpace]
    for injectedError in injectedErrors {
      let copyCalls = OSAllocatedUnfairLock(initialState: 0)
      let diskSpaceQueries = OSAllocatedUnfairLock(initialState: 0)
      let migrator = LegacySwiftDataMigrator(
        availableDiskSpaceProvider: { _ in
          let callIndex = diskSpaceQueries.withLock { count -> Int in
            count += 1
            return count
          }
          return callIndex == 1 ? 100_000_000 : 1234
        },
        copyItem: { source, destination in
          let callIndex = copyCalls.withLock { count -> Int in
            count += 1
            return count
          }
          if callIndex == 2 {
            throw injectedError
          }
          try FileManager.default.copyItem(at: source, to: destination)
        }
      )

      do {
        _ = try await migrator.migrate(
          paths: workspace.paths,
          defaultsSuiteName: workspace.defaultsSuiteName
        )
        Issue.record("Expected insufficientDiskSpace for mid-clone ENOSPC")
      } catch let error as LegacyMigrationError {
        guard case let .insufficientDiskSpace(requiredBytes, availableBytes) = error else {
          Issue.record("Expected insufficientDiskSpace, got \(error)")
          return
        }
        #expect(requiredBytes > 0)
        #expect(availableBytes == 1234)
      }

      #expect(copyCalls.withLock { $0 } == 2)
      #expect(!fileManager.fileExists(atPath: sqliteURL.path))
      let stagingEntries = (try? fileManager.contentsOfDirectory(atPath: workspace.paths.stagingDirectory.path)) ?? []
      #expect(!stagingEntries.contains(where: { $0.hasPrefix("swiftdata-clone-") }))
      #expect(try sha256OfFile(workspace.paths.legacyStoreURL) == storeHashBefore)
      #expect(try sha256OfFile(walURL) == walHashBefore)
    }
  }

  @Test
  func `aborted finalize preserves UserDefaults and legacy TextRules.json until retry commits to SQLite`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }
    let fixture = try seedHistoricalStore(workspace: workspace)
    let legacyTextRulesBytesBefore = try Data(contentsOf: workspace.paths.legacyTextRulesURL)

    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == nil)
    let cancelHandle = LegacyMigrationCancelHandle()
    let migrator = LegacySwiftDataMigrator()

    do {
      _ = try await migrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName,
        now: Date(timeIntervalSince1970: 1_750_000_000),
        cancelHandle: cancelHandle,
        onProgress: { progress in
          if progress.phase == .finalizing {
            cancelHandle.cancel()
          }
        }
      )
      Issue.record("Expected cancellation during finalizing")
    } catch let error as LegacyMigrationError {
      #expect(error == .cancelled)
    }

    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent("mc1.sqlite")
    #expect(!FileManager.default.fileExists(atPath: sqliteURL.path))
    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == nil)
    #expect(try Data(contentsOf: workspace.paths.legacyTextRulesURL) == legacyTextRulesBytesBefore)
    let stagingAfterAbort = (try? FileManager.default.contentsOfDirectory(atPath: workspace.paths.stagingDirectory.path)) ?? []
    #expect(!stagingAfterAbort.contains(where: { $0.hasPrefix("swiftdata-clone-") || $0.hasPrefix("text-rules-") }))

    _ = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_100)
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let devices = try runtime.fetchDevices()
    #expect(devices.count == 1)
    let committedRadioID = try #require(UUID(ffiBytes: devices[0].radioId))
    let recordedRadioID = try #require(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID))
    #expect(UUID(uuidString: recordedRadioID) == committedRadioID)

    let committedTextRules = try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    #expect(committedTextRules.rules.first?.id == fixture.textRuleID)
    #expect(committedTextRules.rules.first?.phrase == "spam")
    #expect(committedTextRules.selection(for: .hashtagChannel) == .fixed([]))
    #expect(try Data(contentsOf: workspace.paths.legacyTextRulesURL) == legacyTextRulesBytesBefore)
  }

  // MARK: - Modern Store Flags & Duplicate Device Dedup

  @Test
  func `preserves radioID, unpinned favorites, custom sortDate, and deduplicates colliding devices when flags are set`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

    let sharedPublicKey = Data(repeating: 0xAA, count: 32)
    let activeRadioID = UUID()
    let duplicateRadioID = UUID()
    let bleUUID = UUID()
    let contactID = UUID()
    let messageID = UUID()
    let createdAt = Date(timeIntervalSince1970: 1_740_000_500)
    let customSortDate = Date(timeIntervalSince1970: 1_740_000_100)

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      let activeDevice = MC1LegacyMigration.Device(
        id: UUID(),
        radioID: activeRadioID,
        publicKey: sharedPublicKey,
        nodeName: "Primary",
        lastConnected: Date(timeIntervalSince1970: 1_740_001_000),
        isActive: true
      )
      activeDevice.connectionMethods = [.bluetooth(peripheralUUID: bleUUID, displayName: "Primary BLE")]
      activeDevice.knownRegions = ["US"]
      let duplicateDevice = MC1LegacyMigration.Device(
        id: UUID(),
        radioID: duplicateRadioID,
        publicKey: sharedPublicKey,
        nodeName: "Stale Duplicate",
        lastConnected: Date(timeIntervalSince1970: 1_739_000_000),
        isActive: false
      )
      duplicateDevice.connectionMethods = [.wifi(host: "10.0.0.5", port: 5000, displayName: "Duplicate WiFi")]
      duplicateDevice.knownRegions = ["EU"]
      context.insert(activeDevice)
      context.insert(duplicateDevice)

      let contact = MC1LegacyMigration.Contact(
        id: contactID,
        radioID: duplicateRadioID,
        publicKey: Data(repeating: 0xBB, count: 32),
        name: "Unpinned Favorite",
        isFavorite: true
      )
      contact.lastHeardTimestamp = 1_740_000_200
      contact.isPinned = false
      context.insert(contact)

      let message = MC1LegacyMigration.Message(
        id: messageID,
        radioID: duplicateRadioID,
        text: "Preserved sortDate",
        timestamp: 1_740_000_100,
        createdAt: createdAt,
        directionRawValue: MessageDirection.incoming.rawValue,
        statusRawValue: 3
      )
      message.contactID = contactID
      message.sortDate = customSortDate
      context.insert(message)
      try context.save()
    }

    let migrator = LegacySwiftDataMigrator()
    _ = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedRadioID = try TestUUIDv5.radio(publicKey: sharedPublicKey)
    let expectedContactID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: Data(repeating: 0xBB, count: 32))

    let devices = try runtime.fetchDevices()
    #expect(devices.count == 1)
    let survivingDevice = try #require(devices.first)
    #expect(survivingDevice.radioId == expectedRadioID.ffiBytes)
    #expect(survivingDevice.nodeName == "Primary")
    #expect(survivingDevice.knownRegions == ["US", "EU"])
    #expect(survivingDevice.endpoints.count == 2)

    let contacts = try runtime.fetchContacts(radioId: RadioId(expectedRadioID), filter: .all)
    #expect(contacts.count == 1)
    let migratedContact = try #require(contacts.first)
    #expect(migratedContact.id == expectedContactID.ffiBytes)
    #expect(migratedContact.isFavorite == true)
    #expect(migratedContact.isPinned == false)

    let contactMessages = try runtime.fetchMessageWindow(
      target: .direct(radioId: RadioId(expectedRadioID), contactId: expectedContactID.ffiBytes),
      anchorSortDate: nil,
      limit: 10
    ).messages.map(\.message)
    let migratedMessage = try #require(contactMessages.first)
    #expect(migratedMessage.radioId == expectedRadioID.ffiBytes)
    #expect(migratedMessage.text == "Preserved sortDate")
    #expect(abs(Double(migratedMessage.sortDateMs) / 1000.0 - customSortDate.timeIntervalSince1970) < 0.001)
  }

  @Test
  func `duplicate device collapse when hasPopulatedRadioIDs is true remaps UserDefaults write-if-missing and preserves rollback keys`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

    let sharedPublicKey = Data(repeating: 0xCC, count: 32)
    let canonicalRadioID = UUID()
    let recentDuplicateRadioID = UUID()
    let olderDuplicateRadioID = UUID()

    workspace.defaults.set("phone", forKey: "device.\(canonicalRadioID.uuidString).gpsSource")
    workspace.defaults.set(true, forKey: "device.\(recentDuplicateRadioID.uuidString).autoUpdateLocation")
    workspace.defaults.set("radio", forKey: "device.\(recentDuplicateRadioID.uuidString).gpsSource")
    workspace.defaults.set(false, forKey: "device.\(olderDuplicateRadioID.uuidString).autoUpdateLocation")
    workspace.defaults.set("radio", forKey: "device.\(olderDuplicateRadioID.uuidString).gpsSource")
    workspace.defaults.set(olderDuplicateRadioID.uuidString, forKey: PersistenceKeys.lastConnectedRadioID)

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(
        MC1LegacyMigration.Device(
          id: UUID(),
          radioID: canonicalRadioID,
          publicKey: sharedPublicKey,
          nodeName: "Canonical",
          lastConnected: Date(timeIntervalSince1970: 1_740_003_000),
          isActive: true
        )
      )
      context.insert(
        MC1LegacyMigration.Device(
          id: UUID(),
          radioID: recentDuplicateRadioID,
          publicKey: sharedPublicKey,
          nodeName: "Recent Duplicate",
          lastConnected: Date(timeIntervalSince1970: 1_740_002_000),
          isActive: false
        )
      )
      context.insert(
        MC1LegacyMigration.Device(
          id: UUID(),
          radioID: olderDuplicateRadioID,
          publicKey: sharedPublicKey,
          nodeName: "Older Duplicate",
          lastConnected: Date(timeIntervalSince1970: 1_740_001_000),
          isActive: false
        )
      )
      try context.save()
    }

    let migrator = LegacySwiftDataMigrator()
    _ = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName
    )

    let expectedCanonicalRadioID = try TestUUIDv5.radio(publicKey: sharedPublicKey)
    #expect(workspace.defaults.bool(forKey: "hasPopulatedRadioIDs") == true)
    #expect(workspace.defaults.object(forKey: "device.\(expectedCanonicalRadioID.uuidString).autoUpdateLocation") as? Bool == true)
    #expect(workspace.defaults.string(forKey: "device.\(expectedCanonicalRadioID.uuidString).gpsSource") == "phone")
    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == expectedCanonicalRadioID.uuidString)

    #expect(workspace.defaults.object(forKey: "device.\(canonicalRadioID.uuidString).gpsSource") == nil)
    #expect(workspace.defaults.object(forKey: "device.\(recentDuplicateRadioID.uuidString).autoUpdateLocation") == nil)
    #expect(workspace.defaults.object(forKey: "device.\(recentDuplicateRadioID.uuidString).gpsSource") == nil)
    #expect(workspace.defaults.object(forKey: "device.\(olderDuplicateRadioID.uuidString).autoUpdateLocation") == nil)
    #expect(workspace.defaults.object(forKey: "device.\(olderDuplicateRadioID.uuidString).gpsSource") == nil)
  }

  // MARK: - Bootstrap Probe & Finalization Atomicity

  @Test
  func `probeBootstrap distinguishes unlocked, Locked AFU, True BFU, and first-time upgrader states`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }
    let fileManager = FileManager.default
    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)

    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: true
      ) == .noLegacyStore
    )

    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: false
      ) == .protectedDataInaccessible
    )

    try fileManager.createDirectory(at: workspace.paths.dbDirectory, withIntermediateDirectories: true)
    try Data("stub".utf8).write(to: sqliteURL)
    let stubLockedAfuProbe = SwiftDataFingerprint.probeBootstrap(
      legacyStoreURL: workspace.paths.legacyStoreURL,
      dbDirectory: workspace.paths.dbDirectory,
      isProtectedDataAvailable: false
    )
    #expect(stubLockedAfuProbe == .protectedDataInaccessible)
    try fileManager.removeItem(at: sqliteURL)

    // A valid FreshRuntimeStore (with no legacy default.store) fast-paths even while Locked AFU.
    do {
      let freshRuntime = try Mc1Runtime.open(
        dbDir: workspace.paths.dbDirectory.path,
        stagingDir: workspace.paths.stagingDirectory.path,
        observer: NoopEventObserver(),
        secretStore: NoopSecretStore(),
        initialDeviceLocked: false
      )
      freshRuntime.shutdown()
    }
    let freshLockedAfuProbe = SwiftDataFingerprint.probeBootstrap(
      legacyStoreURL: workspace.paths.legacyStoreURL,
      dbDirectory: workspace.paths.dbDirectory,
      isProtectedDataAvailable: false
    )
    guard case .upToDateFastPath = freshLockedAfuProbe else {
      Issue.record("Expected upToDateFastPath for valid FreshRuntimeStore while Locked AFU, got \(freshLockedAfuProbe)")
      return
    }

    try fileManager.setAttributes([.posixPermissions: 0o000], ofItemAtPath: sqliteURL.path)
    defer { try? fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: sqliteURL.path) }
    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: false
      ) == .protectedDataInaccessible
    )
    try fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: sqliteURL.path)
    try fileManager.removeItem(at: workspace.paths.dbDirectory)
    try fileManager.createDirectory(at: workspace.paths.dbDirectory, withIntermediateDirectories: true)

    _ = try seedHistoricalStore(workspace: workspace)
    // A non-SQLite stub must not suppress 1.x migration when default.store exists.
    try Data("stub".utf8).write(to: sqliteURL)
    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: true
      ) == .needsMigrationNoRustStore
    )
    try fileManager.removeItem(at: sqliteURL)

    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: true
      ) == .needsMigrationNoRustStore
    )

    try Data().write(to: sqliteURL)
    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: true
      ) == .needsMigrationNoRustStore
    )
    try fileManager.removeItem(at: sqliteURL)

    let migrated = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_000)
    )

    let sqliteAttrs = try fileManager.attributesOfItem(atPath: sqliteURL.path)
    #expect(sqliteAttrs[.protectionKey] as? FileProtectionType == .completeUntilFirstUserAuthentication)
    let sqliteResources = try URL(fileURLWithPath: sqliteURL.path).resourceValues(forKeys: [.isExcludedFromBackupKey])
    #expect(sqliteResources.isExcludedFromBackup == true)

    try fileManager.setAttributes([.posixPermissions: 0o000], ofItemAtPath: workspace.paths.legacyStoreURL.path)
    defer { try? fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: workspace.paths.legacyStoreURL.path) }
    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: false
      ) == .upToDateFastPath(fingerprint: migrated.fingerprint)
    )
    try fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: workspace.paths.legacyStoreURL.path)

    try fileManager.setAttributes([.posixPermissions: 0o000], ofItemAtPath: sqliteURL.path)
    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: false
      ) == .protectedDataInaccessible
    )
    try fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: sqliteURL.path)
  }

  @Test
  func `TextRules migration failure aborts before finalizing mc1 sqlite and remains retryable`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }
    let fileManager = FileManager.default
    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)

    let fixture = try seedHistoricalStore(workspace: workspace)
    let originalTextRulesBytes = try Data(contentsOf: workspace.paths.legacyTextRulesURL)
    try fileManager.removeItem(at: workspace.paths.legacyTextRulesURL)
    try fileManager.createDirectory(at: workspace.paths.legacyTextRulesURL, withIntermediateDirectories: true)

    let migrator = LegacySwiftDataMigrator()
    do {
      _ = try await migrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName,
        now: Date(timeIntervalSince1970: 1_750_000_000)
      )
      Issue.record("Expected textRulesMigrationFailed error")
    } catch let error as LegacyMigrationError {
      guard case .textRulesMigrationFailed = error else {
        Issue.record("Expected textRulesMigrationFailed, got \(error)")
        return
      }
    }

    #expect(!fileManager.fileExists(atPath: sqliteURL.path))
    let stagingEntries = (try? fileManager.contentsOfDirectory(atPath: workspace.paths.stagingDirectory.path)) ?? []
    #expect(!stagingEntries.contains(where: { $0.hasPrefix("swiftdata-clone-") }))

    try fileManager.removeItem(at: workspace.paths.legacyTextRulesURL)
    try originalTextRulesBytes.write(to: workspace.paths.legacyTextRulesURL, options: .atomic)
    let recovered = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_000)
    )
    #expect(recovered.migratedTextRulesCount == 1)
    #expect(fileManager.fileExists(atPath: sqliteURL.path))

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }
    let migratedRules = try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    #expect(migratedRules.rules.map(\.id) == [fixture.textRuleID])
    #expect(try Data(contentsOf: workspace.paths.legacyTextRulesURL) == originalTextRulesBytes)
  }

  // MARK: - Edge-Case & Crash-Recovery Regressions

  @Test
  func `collapses duplicate empty-publicKey devices onto highest-ranked survivor and remaps children and UserDefaults`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

    let d1DeviceID = UUID()
    let d1RadioID = UUID()
    let d2DeviceID = UUID()
    let d2RadioID = UUID()
    let contact1ID = UUID()
    let contact2ID = UUID()
    let msg1ID = UUID()
    let msg2ID = UUID()

    workspace.defaults.set(d2DeviceID.uuidString, forKey: PersistenceKeys.lastConnectedDeviceID)
    workspace.defaults.set(d2RadioID.uuidString, forKey: PersistenceKeys.lastConnectedRadioID)

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: d1DeviceID,
        radioID: d1RadioID,
        publicKey: Data(),
        nodeName: "Active Empty-Key Radio",
        lastConnected: Date(timeIntervalSince1970: 1_750_002_000),
        isActive: true
      ))
      context.insert(MC1LegacyMigration.Device(
        id: d2DeviceID,
        radioID: d2RadioID,
        publicKey: Data(),
        nodeName: "Older Empty-Key Radio",
        lastConnected: Date(timeIntervalSince1970: 1_750_001_000),
        isActive: false
      ))

      context.insert(MC1LegacyMigration.Contact(
        id: contact1ID,
        radioID: d1RadioID,
        publicKey: Data(repeating: 0x11, count: 32),
        name: "Alice from D1",
        typeRawValue: 1
      ))
      context.insert(MC1LegacyMigration.Contact(
        id: contact2ID,
        radioID: d2RadioID,
        publicKey: Data(repeating: 0x22, count: 32),
        name: "Bob from D2",
        typeRawValue: 1
      ))

      let msg1 = MC1LegacyMigration.Message(
        id: msg1ID,
        radioID: d1RadioID,
        text: "From D1",
        timestamp: 1_750_001_500,
        createdAt: Date(timeIntervalSince1970: 1_750_001_500),
        directionRawValue: MessageDirection.incoming.rawValue,
        statusRawValue: 3
      )
      msg1.contactID = contact1ID
      context.insert(msg1)

      let msg2 = MC1LegacyMigration.Message(
        id: msg2ID,
        radioID: d2RadioID,
        text: "From D2",
        timestamp: 1_750_001_600,
        createdAt: Date(timeIntervalSince1970: 1_750_001_600),
        directionRawValue: MessageDirection.incoming.rawValue,
        statusRawValue: 3
      )
      msg2.contactID = contact2ID
      context.insert(msg2)

      try context.save()
    }

    _ = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_003_000)
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedSurvivorRadioID = TestUUIDv5.legacyKeylessRadio(legacyRadioID: d1RadioID)
    let expectedContact1ID = try TestUUIDv5.contact(radioID: expectedSurvivorRadioID, publicKey: Data(repeating: 0x11, count: 32))
    let expectedContact2ID = try TestUUIDv5.contact(radioID: expectedSurvivorRadioID, publicKey: Data(repeating: 0x22, count: 32))

    let devices = try runtime.fetchDevices()
    #expect(devices.count == 1)
    let survivor = try #require(devices.first)
    #expect(survivor.radioId == expectedSurvivorRadioID.ffiBytes)
    #expect(survivor.pairingState == .paired)

    let contacts = try runtime.fetchContacts(radioId: RadioId(expectedSurvivorRadioID), filter: .all)
    #expect(Set(contacts.map(\.id)) == Set([expectedContact1ID.ffiBytes, expectedContact2ID.ffiBytes]))

    let fetchedMsg1 = try #require(try runtime.fetchMessageWindow(
      target: .direct(radioId: RadioId(expectedSurvivorRadioID), contactId: expectedContact1ID.ffiBytes),
      anchorSortDate: nil,
      limit: 10
    ).messages.first?.message)
    let fetchedMsg2 = try #require(try runtime.fetchMessageWindow(
      target: .direct(radioId: RadioId(expectedSurvivorRadioID), contactId: expectedContact2ID.ffiBytes),
      anchorSortDate: nil,
      limit: 10
    ).messages.first?.message)
    #expect(fetchedMsg1.radioId == expectedSurvivorRadioID.ffiBytes)
    #expect(fetchedMsg1.text == "From D1")
    #expect(fetchedMsg2.radioId == expectedSurvivorRadioID.ffiBytes)
    #expect(fetchedMsg2.text == "From D2")

    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedDeviceID) == d1DeviceID.uuidString)
    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == expectedSurvivorRadioID.uuidString)
  }

  @Test
  func `strips 38-byte CoreData missing external-storage sentinels across avatars, messages, and link previews`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

    func makeExternalStorageSentinel() -> Data {
      var data = Data([0x02])
      data.append(Data(UUID().uuidString.utf8))
      data.append(0x00)
      return data
    }

    let valid38ByteNonSentinel = Data([0x89, 0x50, 0x4E, 0x47] + Array(repeating: UInt8(0xAA), count: 34))
    #expect(LegacySwiftDataMigrator.sanitizeExternalStorageBlob(makeExternalStorageSentinel()) == nil)
    #expect(LegacySwiftDataMigrator.sanitizeExternalStorageBlob(valid38ByteNonSentinel) == valid38ByteNonSentinel)

    let radioID = UUID()
    let fallbackContactID = UUID()
    let fallbackContactPK = Data(repeating: 0x31, count: 32)
    let fallbackInlineAvatar = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0xFE, 0xED])

    let sentinelOnlyContactID = UUID()
    let sentinelOnlyContactPK = Data(repeating: 0x32, count: 32)

    let inlineSentinelContactID = UUID()
    let inlineSentinelContactPK = Data(repeating: 0x33, count: 32)

    let sentinelMessageID = UUID()
    let validPreviewMessageID = UUID()
    let validImageBytes = Data([0x89, 0x50, 0x4E, 0x47, 0x01, 0x02, 0x03, 0x04])
    let validIconBytes = Data([0x00, 0x00, 0x01, 0x00, 0x05, 0x06])
    let previewURL = "https://meshcore.example/sentinel-preview"

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: UUID(),
        radioID: radioID,
        publicKey: Data(repeating: 0x44, count: 32),
        nodeName: "Sentinel Test Radio",
        isActive: true
      ))

      let fallbackHex = fallbackContactPK.map { String(format: "%02x", $0) }.joined()
      context.insert(MC1LegacyMigration.ContactAvatarRecord(
        publicKeyHex: fallbackHex,
        imageData: makeExternalStorageSentinel(),
        updatedAt: Date(timeIntervalSince1970: 1_750_000_100)
      ))
      let fallbackContact = MC1LegacyMigration.Contact(
        id: fallbackContactID,
        radioID: radioID,
        publicKey: fallbackContactPK,
        name: "Fallback Contact",
        typeRawValue: 1
      )
      fallbackContact.avatarImageData = fallbackInlineAvatar
      context.insert(fallbackContact)

      let sentinelOnlyHex = sentinelOnlyContactPK.map { String(format: "%02x", $0) }.joined()
      context.insert(MC1LegacyMigration.ContactAvatarRecord(
        publicKeyHex: sentinelOnlyHex,
        imageData: makeExternalStorageSentinel(),
        updatedAt: Date(timeIntervalSince1970: 1_750_000_100)
      ))
      context.insert(MC1LegacyMigration.Contact(
        id: sentinelOnlyContactID,
        radioID: radioID,
        publicKey: sentinelOnlyContactPK,
        name: "No Inline Contact",
        typeRawValue: 1
      ))

      let inlineSentinelContact = MC1LegacyMigration.Contact(
        id: inlineSentinelContactID,
        radioID: radioID,
        publicKey: inlineSentinelContactPK,
        name: "Inline Sentinel Contact",
        typeRawValue: 1
      )
      inlineSentinelContact.avatarImageData = makeExternalStorageSentinel()
      context.insert(inlineSentinelContact)

      let sentinelMsg = MC1LegacyMigration.Message(
        id: sentinelMessageID,
        radioID: radioID,
        text: "Preview blobs missing on disk",
        timestamp: 1_750_000_200,
        createdAt: Date(timeIntervalSince1970: 1_750_000_200),
        directionRawValue: MessageDirection.incoming.rawValue,
        statusRawValue: 3
      )
      sentinelMsg.contactID = fallbackContactID
      sentinelMsg.linkPreviewURL = previewURL
      sentinelMsg.linkPreviewTitle = "Sentinel Message"
      sentinelMsg.linkPreviewImageData = makeExternalStorageSentinel()
      sentinelMsg.linkPreviewIconData = makeExternalStorageSentinel()
      sentinelMsg.linkPreviewFetched = true
      context.insert(sentinelMsg)

      let validMsg = MC1LegacyMigration.Message(
        id: validPreviewMessageID,
        radioID: radioID,
        text: "Preview blobs intact",
        timestamp: 1_750_000_201,
        createdAt: Date(timeIntervalSince1970: 1_750_000_201),
        directionRawValue: MessageDirection.incoming.rawValue,
        statusRawValue: 3
      )
      validMsg.contactID = fallbackContactID
      validMsg.linkPreviewURL = "https://meshcore.example/valid"
      validMsg.linkPreviewImageData = validImageBytes
      validMsg.linkPreviewIconData = validIconBytes
      validMsg.linkPreviewFetched = true
      context.insert(validMsg)

      let linkPreview = MC1LegacyMigration.LinkPreviewData(
        url: previewURL,
        fetchedAt: Date(timeIntervalSince1970: 1_750_000_300)
      )
      linkPreview.title = "Preserved Title"
      linkPreview.imageData = makeExternalStorageSentinel()
      linkPreview.iconData = makeExternalStorageSentinel()
      linkPreview.imageWidth = 640
      linkPreview.imageHeight = 480
      context.insert(linkPreview)

      try context.save()
    }

    let result = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_400)
    )
    #expect(result.migratedTableCounts["contact_avatars"] == 0)

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedRadioID = try TestUUIDv5.radio(publicKey: Data(repeating: 0x44, count: 32))
    let expectedFallbackID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: fallbackContactPK)
    let expectedSentinelOnlyID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: sentinelOnlyContactPK)
    let expectedInlineSentinelID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: inlineSentinelContactPK)

    let contacts = try runtime.fetchContacts(radioId: RadioId(expectedRadioID), filter: .all)
    let fallbackMeta = try #require(contacts.first(where: { $0.id == expectedFallbackID.ffiBytes }))
    #expect(fallbackMeta.hasAvatar == true)
    let sentinelOnlyMeta = try #require(contacts.first(where: { $0.id == expectedSentinelOnlyID.ffiBytes }))
    #expect(sentinelOnlyMeta.hasAvatar == false)
    let inlineSentinelMeta = try #require(contacts.first(where: { $0.id == expectedInlineSentinelID.ffiBytes }))
    #expect(inlineSentinelMeta.hasAvatar == false)

    let avatars = try runtime.fetchContactAvatars(
      publicKeys: [fallbackContactPK, sentinelOnlyContactPK, inlineSentinelContactPK]
    )
    #expect(avatars.count == 1)
    #expect(avatars.first?.publicKey == fallbackContactPK)
    #expect(avatars.first?.imageData == fallbackInlineAvatar)

    let fallbackMessages = try runtime.fetchMessageWindow(
      target: .direct(radioId: RadioId(expectedRadioID), contactId: expectedFallbackID.ffiBytes),
      anchorSortDate: nil,
      limit: 10
    ).messages.map(\.message)
    let fetchedSentinelMsg = try #require(fallbackMessages.first { $0.text == "Preview blobs missing on disk" })
    #expect(fetchedSentinelMsg.linkPreviewImageData == nil)
    #expect(fetchedSentinelMsg.linkPreviewIconData == nil)

    let fetchedValidMsg = try #require(fallbackMessages.first { $0.text == "Preview blobs intact" })
    #expect(fetchedValidMsg.linkPreviewImageData == nil)
    #expect(fetchedValidMsg.linkPreviewIconData == nil)
    let migratedValidPreview = try #require(try runtime.fetchLinkPreview(url: "https://meshcore.example/valid"))
    #expect(migratedValidPreview.imageData == validImageBytes)
    #expect(migratedValidPreview.iconData == validIconBytes)

    let fetchedLinkPreview = try #require(try runtime.fetchLinkPreview(url: previewURL))
    #expect(fetchedLinkPreview.url == previewURL)
    #expect(fetchedLinkPreview.title == "Preserved Title")
    #expect(fetchedLinkPreview.imageData == nil)
    #expect(fetchedLinkPreview.iconData == nil)
  }

  @Test
  func `skips copying corrupt TextRules json during migration`() async throws {
    let fileManager = FileManager.default
    let migrator = LegacySwiftDataMigrator()
    let corruptWorkspace = try TestWorkspace()
    defer { corruptWorkspace.cleanup() }
    _ = try seedHistoricalStore(workspace: corruptWorkspace)
    try Data("{corrupt".utf8).write(to: corruptWorkspace.paths.legacyTextRulesURL, options: .atomic)

    let corruptResult = try await migrator.migrate(
      paths: corruptWorkspace.paths,
      defaultsSuiteName: corruptWorkspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_200)
    )
    #expect(corruptResult.migratedTextRulesCount == 0)
    #expect(try Data(contentsOf: corruptWorkspace.paths.legacyTextRulesURL) == Data("{corrupt".utf8))
    let corruptSqliteURL = corruptWorkspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)
    #expect(fileManager.fileExists(atPath: corruptSqliteURL.path))
    let corruptRuntime = try Mc1Runtime.open(
      dbDir: corruptWorkspace.paths.dbDirectory.path,
      stagingDir: corruptWorkspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { corruptRuntime.shutdown() }
    let corruptPref = try TextRulesPreference(ffi: corruptRuntime.fetchTextRulesPreference())
    #expect(corruptPref.rules.isEmpty)
  }

  @Test
  func `clears stale favorite bit in contact flags when isFavorite is false while preserving other flags`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

    let radioID = UUID()
    let unfavoritedContactID = UUID()
    let favoritedContactID = UUID()

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: UUID(),
        radioID: radioID,
        publicKey: Data(repeating: 0x61, count: 32),
        nodeName: "Flags Radio",
        isActive: true
      ))

      context.insert(MC1LegacyMigration.Contact(
        id: unfavoritedContactID,
        radioID: radioID,
        publicKey: Data(repeating: 0x62, count: 32),
        name: "Unfavorited With Stale Flag",
        typeRawValue: 1,
        flags: 0x11,
        isFavorite: false
      ))

      context.insert(MC1LegacyMigration.Contact(
        id: favoritedContactID,
        radioID: radioID,
        publicKey: Data(repeating: 0x63, count: 32),
        name: "Favorited Witness",
        typeRawValue: 1,
        flags: 0x10,
        isFavorite: true
      ))

      try context.save()
    }

    _ = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_500)
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedRadioID = try TestUUIDv5.radio(publicKey: Data(repeating: 0x61, count: 32))
    let expectedUnfavoritedID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: Data(repeating: 0x62, count: 32))
    let expectedFavoritedID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: Data(repeating: 0x63, count: 32))

    let contacts = try runtime.fetchContacts(radioId: RadioId(expectedRadioID), filter: .all)
    let unfavorited = try #require(contacts.first(where: { $0.id == expectedUnfavoritedID.ffiBytes }))
    #expect(unfavorited.isFavorite == false)
    #expect((unfavorited.flags & 0x01) == 0)
    #expect(unfavorited.flags == 0x10)

    let favorited = try #require(contacts.first(where: { $0.id == expectedFavoritedID.ffiBytes }))
    #expect(favorited.isFavorite == true)
    #expect((favorited.flags & 0x01) == 0x01)
    #expect(favorited.flags == 0x11)
  }

  @Test
  func `drops malformed pending send ackCodes during migration while retaining valid 4-byte codes`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

    let radioID = UUID()
    let contactID = UUID()
    let msg1ID = UUID()
    let msg2ID = UUID()
    let mixedPendingID = UUID()
    let allMalformedPendingID = UUID()

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: UUID(),
        radioID: radioID,
        publicKey: Data(repeating: 0x71, count: 32),
        nodeName: "PendingSend Radio",
        isActive: true
      ))
      context.insert(MC1LegacyMigration.Contact(
        id: contactID,
        radioID: radioID,
        publicKey: Data(repeating: 0x72, count: 32),
        name: "Peer",
        typeRawValue: 1
      ))

      let msg1 = MC1LegacyMigration.Message(
        id: msg1ID,
        radioID: radioID,
        text: "Mixed ack codes",
        timestamp: 1_750_000_600,
        createdAt: Date(timeIntervalSince1970: 1_750_000_600),
        directionRawValue: MessageDirection.outgoing.rawValue,
        statusRawValue: 1
      )
      msg1.contactID = contactID
      context.insert(msg1)

      let msg2 = MC1LegacyMigration.Message(
        id: msg2ID,
        radioID: radioID,
        text: "Only malformed ack codes",
        timestamp: 1_750_000_601,
        createdAt: Date(timeIntervalSince1970: 1_750_000_601),
        directionRawValue: MessageDirection.outgoing.rawValue,
        statusRawValue: 1
      )
      msg2.contactID = contactID
      context.insert(msg2)

      let mixedSend = MC1LegacyMigration.PendingSend(
        id: mixedPendingID,
        radioID: radioID,
        messageID: msg1ID,
        kindRawValue: 0,
        isResend: false,
        messageText: "Mixed ack codes",
        messageTimestamp: 1_750_000_600,
        sequence: 1,
        enqueuedAt: Date(timeIntervalSince1970: 1_750_000_600)
      )
      mixedSend.contactID = contactID
      mixedSend.attemptCount = 1
      mixedSend.nextWireAttempt = 1
      mixedSend.ackCodes = [
        Data([0xAA, 0xBB]),
        Data([0x11, 0x22, 0x33, 0x44]),
        Data([0xDE, 0xAD, 0xBE, 0xEF, 0x99]),
        Data([0x55, 0x66, 0x77, 0x88])
      ]
      context.insert(mixedSend)

      let malformedOnlySend = MC1LegacyMigration.PendingSend(
        id: allMalformedPendingID,
        radioID: radioID,
        messageID: msg2ID,
        kindRawValue: 0,
        isResend: false,
        messageText: "Only malformed ack codes",
        messageTimestamp: 1_750_000_601,
        sequence: 2,
        enqueuedAt: Date(timeIntervalSince1970: 1_750_000_601)
      )
      malformedOnlySend.contactID = contactID
      malformedOnlySend.attemptCount = 1
      malformedOnlySend.nextWireAttempt = 0
      malformedOnlySend.ackCodes = [Data([0x01, 0x02]), Data([0x03, 0x04, 0x05])]
      context.insert(malformedOnlySend)

      try context.save()
    }

    _ = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_700)
    )

    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)
    var db: OpaquePointer?
    guard sqlite3_open_v2(sqliteURL.path, &db, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX, nil) == SQLITE_OK,
          let handle = db else {
      if let handle = db { sqlite3_close_v2(handle) }
      Issue.record("Failed to open migrated SQLite database")
      return
    }
    defer { sqlite3_close_v2(handle) }

    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(handle, "SELECT id, ack_codes FROM local_pending_sends;", -1, &stmt, nil) == SQLITE_OK,
          let statement = stmt else {
      Issue.record("Failed to prepare local_pending_sends query")
      return
    }
    defer { sqlite3_finalize(statement) }

    var ackCodesByID: [Data: Data?] = [:]
    while sqlite3_step(statement) == SQLITE_ROW {
      let id = Data(bytes: sqlite3_column_blob(statement, 0), count: Int(sqlite3_column_bytes(statement, 0)))
      let ackBlob: Data? = sqlite3_column_type(statement, 1) == SQLITE_NULL
        ? nil
        : Data(bytes: sqlite3_column_blob(statement, 1), count: Int(sqlite3_column_bytes(statement, 1)))
      ackCodesByID[id] = ackBlob
    }

    #expect(ackCodesByID.count == 2)
    #expect(ackCodesByID[mixedPendingID.ffiBytes] == Data([0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88]))
    #expect(ackCodesByID[allMalformedPendingID.ffiBytes] == Data?.none)
  }

  @Test
  func `remaps lastConnectedDeviceID, derives deterministic pre-migration radioID with orphan healing, and guards True BFU fresh upgrade`() async throws {
    let migrator = LegacySwiftDataMigrator()

    do {
      let workspace = try TestWorkspace()
      defer { workspace.cleanup() }
      workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
      workspace.defaults.set(true, forKey: "hasSplitChatPins")
      workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

      let sharedRadioID = UUID()
      let sharedPK = Data(repeating: 0x81, count: 32)
      let survivorDeviceID = UUID()
      let duplicateDeviceID = UUID()
      let erasePairingID = UUID()
      workspace.defaults.set(duplicateDeviceID.uuidString, forKey: PersistenceKeys.lastConnectedDeviceID)
      workspace.defaults.set(sharedRadioID.uuidString, forKey: PersistenceKeys.lastConnectedRadioID)

      do {
        let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
        let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
        let context = ModelContext(container)
        context.insert(MC1LegacyMigration.Device(
          id: survivorDeviceID,
          radioID: sharedRadioID,
          publicKey: sharedPK,
          nodeName: "Survivor",
          lastConnected: Date(timeIntervalSince1970: 1_750_002_000),
          isActive: true
        ))
        context.insert(MC1LegacyMigration.Device(
          id: duplicateDeviceID,
          radioID: sharedRadioID,
          publicKey: sharedPK,
          nodeName: "Duplicate Same RadioID",
          lastConnected: Date(timeIntervalSince1970: 1_750_001_000),
          isActive: false
        ))
        context.insert(MC1LegacyMigration.PendingRadioErase(
          radioID: sharedRadioID,
          deviceID: duplicateDeviceID,
          pairingID: erasePairingID,
          radioName: "Duplicate Same RadioID",
          isFactoryReset: false
        ))
        try context.save()
      }

      _ = try await migrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName
      )
      let expectedCanonicalRadioID = try TestUUIDv5.radio(publicKey: sharedPK)
      #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedDeviceID) == survivorDeviceID.uuidString)
      #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == expectedCanonicalRadioID.uuidString)

      let runtime = try Mc1Runtime.open(
        dbDir: workspace.paths.dbDirectory.path,
        stagingDir: workspace.paths.stagingDirectory.path,
        observer: NoopEventObserver(),
        secretStore: NoopSecretStore(),
        initialDeviceLocked: false
      )
      defer { runtime.shutdown() }
      let devices = try runtime.fetchDevices()
      #expect(devices.count == 1)
      #expect(devices.first?.radioId == expectedCanonicalRadioID.ffiBytes)
      let erases = try runtime.fetchPendingRadioErases()
      #expect(erases.count == 1)
      let erase = try #require(erases.first)
      #expect(erase.radioId == expectedCanonicalRadioID.ffiBytes)
      #expect(erase.bluetoothAddress == .coreBluetoothUuid(erasePairingID.ffiBytes))
      #expect(erase.radioName == "Duplicate Same RadioID")
      #expect(erase.isFactoryReset == false)
    }

    do {
      let workspace = try TestWorkspace()
      defer { workspace.cleanup() }
      workspace.defaults.set(false, forKey: "hasPopulatedRadioIDs")
      workspace.defaults.set(true, forKey: "hasSplitChatPins")
      workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

      let legacyDeviceID = UUID()
      let orphanRadioID = UUID()
      let devicePK = Data(repeating: 0x82, count: 32)
      let expectedCanonicalRadioID = try TestUUIDv5.radio(publicKey: devicePK)
      workspace.defaults.set(legacyDeviceID.uuidString, forKey: PersistenceKeys.lastConnectedDeviceID)
      workspace.defaults.set(orphanRadioID.uuidString, forKey: PersistenceKeys.lastConnectedRadioID)

      do {
        let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
        let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
        let context = ModelContext(container)
        context.insert(MC1LegacyMigration.Device(
          id: legacyDeviceID,
          radioID: legacyDeviceID,
          publicKey: devicePK,
          nodeName: "Pre-RadioID Device",
          isActive: true
        ))
        try context.save()
      }

      _ = try await migrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName,
        now: Date(timeIntervalSince1970: 1_750_003_000)
      )
      #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == expectedCanonicalRadioID.uuidString)

      let firstRuntime = try Mc1Runtime.open(
        dbDir: workspace.paths.dbDirectory.path,
        stagingDir: workspace.paths.stagingDirectory.path,
        observer: NoopEventObserver(),
        secretStore: NoopSecretStore(),
        initialDeviceLocked: false
      )
      let firstRadioID = try #require(try firstRuntime.fetchDevices().first?.radioId)
      firstRuntime.shutdown()
      #expect(firstRadioID == expectedCanonicalRadioID.ffiBytes)

      workspace.defaults.set("not-a-valid-uuid", forKey: PersistenceKeys.lastConnectedRadioID)
      _ = try await migrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName,
        now: Date(timeIntervalSince1970: 1_750_003_100)
      )
      #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == expectedCanonicalRadioID.uuidString)

      let secondRuntime = try Mc1Runtime.open(
        dbDir: workspace.paths.dbDirectory.path,
        stagingDir: workspace.paths.stagingDirectory.path,
        observer: NoopEventObserver(),
        secretStore: NoopSecretStore(),
        initialDeviceLocked: false
      )
      let secondRadioID = try #require(try secondRuntime.fetchDevices().first?.radioId)
      secondRuntime.shutdown()
      #expect(secondRadioID == firstRadioID)
    }

    do {
      let workspace = try TestWorkspace()
      defer { workspace.cleanup() }
      let fileManager = FileManager.default
      let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)

      _ = try seedHistoricalStore(workspace: workspace)
      #expect(
        SwiftDataFingerprint.probeBootstrap(
          legacyStoreURL: workspace.paths.legacyStoreURL,
          dbDirectory: workspace.paths.dbDirectory,
          isProtectedDataAvailable: true
        ) == .needsMigrationNoRustStore
      )

      try fileManager.setAttributes([.posixPermissions: 0o000], ofItemAtPath: workspace.paths.legacyStoreURL.path)
      defer { try? fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: workspace.paths.legacyStoreURL.path) }

      #expect(
        SwiftDataFingerprint.probeBootstrap(
          legacyStoreURL: workspace.paths.legacyStoreURL,
          dbDirectory: workspace.paths.dbDirectory,
          isProtectedDataAvailable: false
        ) == .protectedDataInaccessible
      )

      try fileManager.createDirectory(at: workspace.paths.dbDirectory, withIntermediateDirectories: true)
      try Data().write(to: sqliteURL)
      #expect(
        SwiftDataFingerprint.probeBootstrap(
          legacyStoreURL: workspace.paths.legacyStoreURL,
          dbDirectory: workspace.paths.dbDirectory,
          isProtectedDataAvailable: false
        ) == .protectedDataInaccessible
      )
    }
  }

  private struct PopulatedV190FixtureIDs {
    let deviceID = UUID()
    let radioID = UUID()
    let devicePublicKey = Data((0..<32).map { UInt8($0 + 11) })
    let contactID = UUID()
    let contactTextRulesID = UUID()
    let channelID = UUID()
    let channelTextRulesID = UUID()
    let dmMessageID = UUID()
    let channelMessageID = UUID()
    let reactionID = UUID()
    let sessionID = UUID()
    let sessionTextRulesID = UUID()
    let roomMessageID = UUID()
    let tracePathID = UUID()
    let traceRunID = UUID()
    let blockedSenderID = UUID()
    let pendingSendID = UUID()
    let textRuleID = UUID()
  }

  private func seedPopulatedV190Store(workspace: TestWorkspace) throws -> PopulatedV190FixtureIDs {
    let fixture = PopulatedV190FixtureIDs()

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: fixture.deviceID,
        radioID: fixture.radioID,
        publicKey: fixture.devicePublicKey,
        nodeName: "V190 Radio",
        lastConnected: Date(timeIntervalSince1970: 1_750_010_000),
        isActive: true
      ))

      let contact = MC1LegacyMigration.Contact(
        id: fixture.contactID,
        radioID: fixture.radioID,
        publicKey: Data((0..<32).map { UInt8($0 + 51) }),
        name: "Alice",
        typeRawValue: 1
      )
      contact.textRulesID = fixture.contactTextRulesID
      context.insert(contact)

      let channel = MC1LegacyMigration.Channel(
        id: fixture.channelID,
        radioID: fixture.radioID,
        index: 1,
        name: "#mesh",
        secret: Data(SHA256.hash(data: Data("#mesh".utf8)).prefix(16))
      )
      channel.textRulesID = fixture.channelTextRulesID
      context.insert(channel)

      let dmMessage = MC1LegacyMigration.Message(
        id: fixture.dmMessageID,
        radioID: fixture.radioID,
        text: "hello v1.9.0",
        timestamp: 1_750_010_100,
        createdAt: Date(timeIntervalSince1970: 1_750_010_100),
        directionRawValue: MessageDirection.incoming.rawValue,
        statusRawValue: 3
      )
      dmMessage.contactID = fixture.contactID
      context.insert(dmMessage)

      let channelMessage = MC1LegacyMigration.Message(
        id: fixture.channelMessageID,
        radioID: fixture.radioID,
        text: "channel broadcast",
        timestamp: 1_750_010_120,
        createdAt: Date(timeIntervalSince1970: 1_750_010_120),
        directionRawValue: MessageDirection.incoming.rawValue,
        statusRawValue: 3
      )
      channelMessage.channelIndex = 1
      context.insert(channelMessage)

      let reaction = MC1LegacyMigration.Reaction(
        id: fixture.reactionID,
        messageID: fixture.dmMessageID,
        emoji: "🔥",
        senderName: "Alice",
        messageHash: "cafe1234",
        rawText: "r:cafe1234:🔥",
        receivedAt: Date(timeIntervalSince1970: 1_750_010_130),
        radioID: fixture.radioID
      )
      reaction.contactID = fixture.contactID
      context.insert(reaction)

      let session = MC1LegacyMigration.RemoteNodeSession(
        id: fixture.sessionID,
        radioID: fixture.radioID,
        publicKey: Data((0..<32).map { UInt8($0 + 91) }),
        name: "Room One",
        roleRawValue: RemoteNodeRole.roomServer.rawValue,
        isConnected: true,
        permissionLevelRawValue: RoomPermissionLevel.admin.rawValue
      )
      session.textRulesID = fixture.sessionTextRulesID
      context.insert(session)

      let roomMessage = MC1LegacyMigration.RoomMessage(
        id: fixture.roomMessageID,
        sessionID: fixture.sessionID,
        authorKeyPrefix: Data([0x01, 0x02, 0x03, 0x04]),
        text: "room hello",
        timestamp: 1_750_010_140,
        isFromSelf: false
      )
      roomMessage.authorName = "Alice"
      context.insert(roomMessage)

      let tracePath = MC1LegacyMigration.SavedTracePath(
        id: fixture.tracePathID,
        radioID: fixture.radioID,
        name: "Ridge Hop",
        pathBytes: Data([0x11, 0x22]),
        createdDate: Date(timeIntervalSince1970: 1_750_010_150)
      )
      tracePath.hashSize = 1
      let traceRun = try MC1LegacyMigration.TracePathRun(
        id: fixture.traceRunID,
        date: Date(timeIntervalSince1970: 1_750_010_160),
        success: true,
        roundTripMs: 142,
        hopsData: JSONEncoder().encode([3.5, -1.0])
      )
      traceRun.savedPath = tracePath
      tracePath.runs.append(traceRun)
      context.insert(tracePath)
      context.insert(traceRun)

      context.insert(MC1LegacyMigration.BlockedChannelSender(
        id: fixture.blockedSenderID,
        name: "NoiseMaker",
        radioID: fixture.radioID,
        dateBlocked: Date(timeIntervalSince1970: 1_750_010_170)
      ))

      let pendingSend = MC1LegacyMigration.PendingSend(
        id: fixture.pendingSendID,
        radioID: fixture.radioID,
        messageID: fixture.dmMessageID,
        kindRawValue: 0,
        isResend: false,
        messageText: "queued text",
        messageTimestamp: 1_750_010_180,
        sequence: 1,
        enqueuedAt: Date(timeIntervalSince1970: 1_750_010_180)
      )
      pendingSend.contactID = fixture.contactID
      pendingSend.attemptCount = 2
      pendingSend.nextWireAttempt = 1
      pendingSend.ackCodes = [Data([0xAA, 0xBB, 0xCC, 0xDD])]
      context.insert(pendingSend)

      try context.save()
    }

    var rulesPref = TextRulesPreference()
    rulesPref.append(TextRulesPreference.Rule(id: fixture.textRuleID, phrase: "alert", lookIn: .message, match: .contains))
    rulesPref.setSelection(.fixed([TextRulesPreference.Key(radioID: fixture.radioID, conversationID: fixture.contactTextRulesID)]), for: .directMessage)
    rulesPref.setSelection(.fixed([TextRulesPreference.Key(radioID: fixture.radioID, conversationID: fixture.channelTextRulesID)]), for: .hashtagChannel)
    rulesPref.setSelection(.fixed([TextRulesPreference.Key(radioID: fixture.radioID, conversationID: fixture.sessionTextRulesID)]), for: .room)
    try JSONEncoder().encode(rulesPref).write(to: workspace.paths.legacyTextRulesURL, options: .atomic)

    try executeSQLiteLeavingUncheckpointedWal(
      at: workspace.paths.legacyStoreURL,
      sql: "UPDATE ZDEVICE SET ZNODENAME = 'V190 Radio WAL';"
    )
    try? FileManager.default.removeItem(atPath: workspace.paths.legacyStoreURL.path + "-shm")
    return fixture
  }

  @Test
  func `preserves v1.9.0 radioID and all child rows when UserDefaults is completely empty`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    #expect(workspace.defaults.object(forKey: "hasPopulatedRadioIDs") == nil)
    #expect(workspace.defaults.object(forKey: PersistenceKeys.lastConnectedDeviceID) == nil)
    #expect(workspace.defaults.object(forKey: PersistenceKeys.lastConnectedRadioID) == nil)

    let fixture = try seedPopulatedV190Store(workspace: workspace)
    let result = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_010_500)
    )
    #expect(result.migratedTextRulesCount == 1)

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedRadioID = try TestUUIDv5.radio(publicKey: fixture.devicePublicKey)
    let expectedContactID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: Data((0..<32).map { UInt8($0 + 51) }))
    let expectedChannelID = try TestUUIDv5.channel(
      radioID: expectedRadioID,
      slotIndex: 1,
      name: "#mesh",
      secret: Data(SHA256.hash(data: Data("#mesh".utf8)).prefix(16))
    )
    let expectedSessionID = try TestUUIDv5.room(radioID: expectedRadioID, publicKey: Data((0..<32).map { UInt8($0 + 91) }))
    let expectedTracePathID = TestUUIDv5.tracePath(radioID: expectedRadioID, pathBytes: Data([0x11, 0x22]), hashWidth: 1)

    let derivedID = LegacySwiftDataMigrator.derivePreMigrationRadioID(forDeviceID: fixture.deviceID)
    let devices = try runtime.fetchDevices()
    #expect(devices.count == 1)
    let migratedDevice = try #require(devices.first)
    #expect(migratedDevice.radioId == expectedRadioID.ffiBytes)
    #expect(migratedDevice.radioId != derivedID.ffiBytes)
    #expect(migratedDevice.nodeName == "V190 Radio WAL")

    let contacts = try runtime.fetchContacts(radioId: RadioId(expectedRadioID), filter: .all)
    #expect(contacts.count == 1)
    #expect(contacts.first?.id == expectedContactID.ffiBytes)
    #expect(contacts.first?.name == "Alice")

    let channels = try runtime.fetchChannels(radioId: RadioId(expectedRadioID))
    #expect(channels.count == 1)
    #expect(channels.first?.id == expectedChannelID.ffiBytes)
    #expect(channels.first?.name == "#mesh")

    let dmRow = try #require(try runtime.fetchMessageWindow(
      target: .direct(radioId: RadioId(expectedRadioID), contactId: expectedContactID.ffiBytes),
      anchorSortDate: nil,
      limit: 10
    ).messages.first?.message)
    #expect(dmRow.radioId == expectedRadioID.ffiBytes)
    #expect(dmRow.contactId == expectedContactID.ffiBytes)
    #expect(dmRow.text == "hello v1.9.0")

    let chRow = try #require(try runtime.fetchMessageWindow(
      target: .channel(radioId: RadioId(expectedRadioID), channelId: ChannelId(expectedChannelID)),
      anchorSortDate: nil,
      limit: 10
    ).messages.first?.message)
    #expect(chRow.radioId == expectedRadioID.ffiBytes)
    #expect(chRow.text == "channel broadcast")

    let reactions = try runtime.fetchReactions(messageId: dmRow.id, limit: 50)
    #expect(reactions.count == 1)
    let expectedReactionID = try TestUUIDv5.reaction(
      messageID: #require(UUID(ffiBytes: dmRow.id)),
      senderName: "Alice",
      emoji: "🔥"
    )
    #expect(reactions.first?.id == expectedReactionID.ffiBytes)
    #expect(reactions.first?.emoji == "🔥")
    #expect(reactions.first?.contactId == expectedContactID.ffiBytes)

    let roomMemberships = try runtime.fetchRoomMemberships(
      query: .byRadio(radioId: RadioId(expectedRadioID), connectedOnly: false)
    )
    #expect(roomMemberships.count == 1)
    #expect(roomMemberships.first?.membership.id == expectedSessionID.ffiBytes)
    #expect(roomMemberships.first?.membership.name == "Room One")

    let roomMessages = try runtime.fetchRoomMessages(
      radioId: RadioId(expectedRadioID),
      roomMembershipId: expectedSessionID.ffiBytes,
      limit: 50,
      offset: 0
    )
    #expect(roomMessages.count == 1)
    #expect(roomMessages.first?.text == "room hello")

    let tracePaths = try runtime.fetchSavedTracePaths(query: .byRadio(radioId: RadioId(expectedRadioID)))
    #expect(tracePaths.count == 1)
    #expect(tracePaths.first?.id == expectedTracePathID.ffiBytes)
    #expect(tracePaths.first?.name == "Ridge Hop")
    #expect(tracePaths.first?.runs.count == 1)
    #expect(tracePaths.first?.runs.first?.id == fixture.traceRunID.ffiBytes)
    #expect(tracePaths.first?.runs.first?.roundTripMs == 142)
    #expect(tracePaths.first?.runs.first?.hopsSnr == [3.5, -1.0])

    let blockedSenders = try runtime.fetchBlockedChannelSenders(radioId: RadioId(expectedRadioID))
    #expect(blockedSenders.map(\.name) == ["NoiseMaker"])

    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent("mc1.sqlite")
    var db: OpaquePointer?
    guard sqlite3_open_v2(sqliteURL.path, &db, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX, nil) == SQLITE_OK,
          let handle = db else {
      if let handle = db { sqlite3_close_v2(handle) }
      Issue.record("Failed to open migrated mc1.sqlite")
      return
    }
    defer { sqlite3_close_v2(handle) }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(handle, "SELECT id, radio_id, contact_id, attempt_count, ack_codes FROM local_pending_sends;", -1, &stmt, nil) == SQLITE_OK,
          let statement = stmt else {
      Issue.record("Failed to query local_pending_sends")
      return
    }
    defer { sqlite3_finalize(statement) }
    #expect(sqlite3_step(statement) == SQLITE_ROW)
    #expect(Data(bytes: sqlite3_column_blob(statement, 0), count: Int(sqlite3_column_bytes(statement, 0))) == fixture.pendingSendID.ffiBytes)
    #expect(Data(bytes: sqlite3_column_blob(statement, 1), count: Int(sqlite3_column_bytes(statement, 1))) == expectedRadioID.ffiBytes)
    #expect(Data(bytes: sqlite3_column_blob(statement, 2), count: Int(sqlite3_column_bytes(statement, 2))) == expectedContactID.ffiBytes)
    #expect(sqlite3_column_int64(statement, 3) == 2)
    #expect(Data(bytes: sqlite3_column_blob(statement, 4), count: Int(sqlite3_column_bytes(statement, 4))) == Data([0xAA, 0xBB, 0xCC, 0xDD]))
    #expect(sqlite3_step(statement) == SQLITE_DONE)

    let migratedRules = try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    #expect(migratedRules.rules.map(\.id) == [fixture.textRuleID])
    #expect(migratedRules.selection(for: .directMessage) == .fixed([TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedContactID)]))
    #expect(migratedRules.selection(for: .hashtagChannel) == .fixed([TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedChannelID)]))
    #expect(migratedRules.selection(for: .room) == .fixed([TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedSessionID)]))
    #expect(!workspace.defaults.bool(forKey: "hasPopulatedRadioIDs"))
    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == nil)
  }

  @Test
  func `heals lastConnectedRadioID for v1.9.0 device and derives radioID for NULL ZRADIOID device in mixed store`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let v190DeviceID = UUID()
    let v190RadioID = UUID()
    let nullDeviceID = UUID()
    let v190ContactID = UUID()

    workspace.defaults.set(v190DeviceID.uuidString, forKey: PersistenceKeys.lastConnectedDeviceID)
    workspace.defaults.set("radio", forKey: "device.\(nullDeviceID.uuidString).gpsSource")
    workspace.defaults.set("phone", forKey: "device.\(v190DeviceID.uuidString).gpsSource")

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: v190DeviceID,
        radioID: v190RadioID,
        publicKey: Data(repeating: 0x41, count: 32),
        nodeName: "Populated V190",
        lastConnected: Date(timeIntervalSince1970: 1_750_020_000),
        isActive: true
      ))
      context.insert(MC1LegacyMigration.Device(
        id: nullDeviceID,
        radioID: UUID(),
        publicKey: Data(repeating: 0x42, count: 32),
        nodeName: "Legacy Null Radio",
        lastConnected: Date(timeIntervalSince1970: 1_750_019_000),
        isActive: false
      ))
      context.insert(MC1LegacyMigration.Contact(
        id: v190ContactID,
        radioID: v190RadioID,
        publicKey: Data(repeating: 0x43, count: 32),
        name: "Bob",
        typeRawValue: 1
      ))
      try context.save()
    }

    // Leave ZRADIOID = NULL in an uncheckpointed WAL with no -shm and zero children for nullDeviceID
    // so only the pre-open SQLite NULL inspection can identify it for deterministic derivation.
    try executeSQLiteLeavingUncheckpointedWal(
      at: workspace.paths.legacyStoreURL,
      sql: "UPDATE ZDEVICE SET ZRADIOID = NULL WHERE ZNODENAME = 'Legacy Null Radio';"
    )
    try? FileManager.default.removeItem(atPath: workspace.paths.legacyStoreURL.path + "-shm")

    _ = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_020_500)
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedV190RadioID = try TestUUIDv5.radio(publicKey: Data(repeating: 0x41, count: 32))
    let expectedNullRadioID = try TestUUIDv5.radio(publicKey: Data(repeating: 0x42, count: 32))
    let expectedV190ContactID = try TestUUIDv5.contact(radioID: expectedV190RadioID, publicKey: Data(repeating: 0x43, count: 32))

    let devices = try runtime.fetchDevices()
    #expect(devices.count == 2)
    let migratedV190 = try #require(devices.first(where: { $0.radioId == expectedV190RadioID.ffiBytes }))
    let migratedNull = try #require(devices.first(where: { $0.radioId == expectedNullRadioID.ffiBytes }))
    #expect(migratedV190.radioId == expectedV190RadioID.ffiBytes)
    #expect(migratedNull.radioId == expectedNullRadioID.ffiBytes)

    let contacts = try runtime.fetchContacts(radioId: RadioId(expectedV190RadioID), filter: .all)
    #expect(contacts.count == 1)
    #expect(contacts.first?.id == expectedV190ContactID.ffiBytes)

    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == expectedV190RadioID.uuidString)
    #expect(workspace.defaults.string(forKey: "device.\(expectedNullRadioID.uuidString).gpsSource") == "radio")
    #expect(workspace.defaults.string(forKey: "device.\(expectedV190RadioID.uuidString).gpsSource") == nil)
    #expect(workspace.defaults.string(forKey: "device.\(nullDeviceID.uuidString).gpsSource") == nil)
  }

  // MARK: - Fixture Seeding & Assertions

  private func seedHistoricalStore(workspace: TestWorkspace) throws -> HistoricalFixtureIDs {
    let fixture = HistoricalFixtureIDs(
      oldDeviceID: UUID(),
      blePeripheralID: UUID(),
      devicePublicKey: Data((0..<32).map { UInt8($0 + 1) }),
      canonicalContactID: UUID(),
      duplicateContactID: UUID(),
      contactPublicKey: Data((0..<32).map { UInt8($0 + 40) }),
      contactTextRulesID: UUID(),
      duplicateContactTextRulesID: UUID(),
      repeaterContactID: UUID(),
      channelID: UUID(),
      channelTextRulesID: UUID(),
      dmMessageID: UUID(),
      channelMessageID: UUID(),
      validRepeatID: UUID(),
      orphanRepeatID: UUID(),
      validReactionID: UUID(),
      orphanReactionID: UUID(),
      canonicalSessionID: UUID(),
      duplicateSessionID: UUID(),
      sessionPublicKey: Data((0..<32).map { UInt8($0 + 80) }),
      sessionTextRulesID: UUID(),
      repeaterSessionID: UUID(),
      validRoomMessageID: UUID(),
      orphanRoomMessageID: UUID(),
      savedTracePathID: UUID(),
      validTraceRunID: UUID(),
      orphanTraceRunID: UUID(),
      blockedSenderID: UUID(),
      selfSnapshotID: UUID(),
      discoveredNodeID: UUID(),
      rxLogID: UUID(),
      debugLogID: UUID(),
      linkPreviewURL: "https://meshcore.example/preview",
      pendingEraseRadioID: UUID(),
      pendingErasePairingID: UUID(),
      validPendingSendID: UUID(),
      legacyPendingSendID: UUID(),
      recentlyBlockedID: UUID(),
      avatarBlob: Data((0..<220_000).map { UInt8($0 & 0xFF) }),
      previewImageBlob: Data((0..<210_000).map { UInt8(($0 &+ 17) & 0xFF) }),
      previewIconBlob: Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]),
      linkPreviewImageBlob: Data((0..<205_000).map { UInt8(($0 &+ 53) & 0xFF) }),
      dmCreatedAt: Date(timeIntervalSince1970: 1_745_000_500),
      dmStaleSortDate: Date(timeIntervalSince1970: 1_740_000_000),
      textRuleID: UUID()
    )

    workspace.defaults.set(false, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(false, forKey: "hasSplitChatPins")
    workspace.defaults.set(false, forKey: "hasResetMessageSortDate")
    workspace.defaults.set(fixture.oldDeviceID.uuidString, forKey: PersistenceKeys.lastConnectedDeviceID)
    workspace.defaults.set(true, forKey: "device.\(fixture.oldDeviceID.uuidString).autoUpdateLocation")
    workspace.defaults.set("radio", forKey: "device.\(fixture.oldDeviceID.uuidString).gpsSource")

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      seedCoreHistoricalEntities(in: context, fixture: fixture)
      seedMessageAndRoomHistoricalEntities(in: context, fixture: fixture)
      try seedDiagnosticsAndLocalHistoricalEntities(in: context, workspace: workspace, fixture: fixture)
      try context.save()
    }

    try executeSQLiteLeavingUncheckpointedWal(
      at: workspace.paths.legacyStoreURL,
      sql: """
      UPDATE ZDEVICE SET ZTXPOWER = 253, ZMAXTXPOWER = 250;
      UPDATE ZCONTACT SET ZOUTPATHLENGTH = -1;
      UPDATE ZDISCOVEREDNODE SET ZOUTPATHLENGTH = -1;
      """
    )

    return fixture
  }

  private func seedCoreHistoricalEntities(in context: ModelContext, fixture: HistoricalFixtureIDs) {
    let device = MC1LegacyMigration.Device(
      id: fixture.oldDeviceID,
      radioID: UUID(),
      publicKey: fixture.devicePublicKey,
      nodeName: "Legacy T1000",
      firmwareVersion: 11,
      firmwareVersionString: "v1.11.0",
      manufacturerName: "Seeed",
      buildDate: "2026-01-01",
      maxContacts: 200,
      maxChannels: 16,
      frequency: 915_000,
      bandwidth: 250_000,
      spreadingFactor: 10,
      codingRate: 5,
      txPower: 20,
      maxTxPower: 22,
      latitude: 37.7749,
      longitude: -122.4194,
      blePin: 123_456,
      manualAddContacts: true,
      multiAcks: 2,
      telemetryModeBase: 2,
      telemetryModeLoc: 1,
      telemetryModeEnv: 1,
      advertLocationPolicy: 1,
      lastConnected: Date(timeIntervalSince1970: 1_745_001_000),
      lastContactSync: 1_745_000_900,
      isActive: true
    )
    device.clientRepeat = true
    device.pathHashMode = 1
    device.defaultFloodScopeName = "BayArea"
    device.preRepeatFrequency = 906_875
    device.preRepeatBandwidth = 125_000
    device.preRepeatSpreadingFactor = 11
    device.preRepeatCodingRate = 5
    device.autoAddConfig = 3
    device.autoAddMaxHops = 2
    device.ocvPreset = "custom"
    device.appliedRadioPresetID = "us-narrow"
    device.customOCVArrayString = "4200,4100,4000,3900,3800,3700,3600,3500,3400,3300,3200"
    device.connectionMethods = [
      .bluetooth(peripheralUUID: fixture.blePeripheralID, displayName: "T1000 BLE"),
      .wifi(host: "192.168.1.42", port: 5000, displayName: "T1000 WiFi")
    ]
    device.knownRegions = ["BayArea", "NorCal"]
    context.insert(device)

    let avatarHex = fixture.contactPublicKey.map { String(format: "%02x", $0) }.joined()
    context.insert(MC1LegacyMigration.ContactAvatarRecord(
      publicKeyHex: avatarHex,
      imageData: fixture.avatarBlob,
      updatedAt: Date(timeIntervalSince1970: 1_745_000_800)
    ))

    let canonicalContact = MC1LegacyMigration.Contact(
      id: fixture.canonicalContactID,
      radioID: fixture.oldDeviceID,
      publicKey: fixture.contactPublicKey,
      name: "Alice Canonical",
      typeRawValue: 1,
      flags: 0x01,
      outPathLength: 0xFF,
      outPath: Data([0x11, 0x22]),
      lastAdvertTimestamp: 1_745_000_100,
      latitude: 37.8,
      longitude: -122.4,
      lastModified: 1_745_000_400,
      isBlocked: false,
      isFavorite: true,
      unreadCount: 2
    )
    canonicalContact.lastHeardTimestamp = 1_745_000_450
    canonicalContact.nickname = nil
    canonicalContact.isMuted = false
    canonicalContact.isPinned = false
    canonicalContact.lastMessageDate = fixture.dmCreatedAt
    canonicalContact.unreadMentionCount = 1
    canonicalContact.ocvPreset = nil
    canonicalContact.customOCVArrayString = nil
    canonicalContact.avatarImageData = Data([0x01, 0x02])
    canonicalContact.isMyNode = false
    canonicalContact.myNodeFirmwareVersion = nil
    canonicalContact.textRulesID = fixture.contactTextRulesID
    canonicalContact.textRulesOverrideRawValue = "on"
    context.insert(canonicalContact)

    let duplicateContact = MC1LegacyMigration.Contact(
      id: fixture.duplicateContactID,
      radioID: fixture.oldDeviceID,
      publicKey: fixture.contactPublicKey,
      name: "Alice Duplicate",
      typeRawValue: 1,
      flags: 0,
      outPathLength: 2,
      outPath: Data([0x33]),
      lastAdvertTimestamp: 1_744_000_000,
      latitude: 0,
      longitude: 0,
      lastModified: 1_744_000_000,
      isBlocked: false,
      isFavorite: false,
      unreadCount: 5
    )
    duplicateContact.lastHeardTimestamp = 1_744_000_000
    duplicateContact.nickname = "Ally"
    duplicateContact.isMuted = true
    duplicateContact.isPinned = false
    duplicateContact.lastMessageDate = Date(timeIntervalSince1970: 1_744_000_000)
    duplicateContact.unreadMentionCount = 0
    duplicateContact.isMyNode = true
    duplicateContact.myNodeFirmwareVersion = "v1.12.0"
    duplicateContact.textRulesID = fixture.duplicateContactTextRulesID
    context.insert(duplicateContact)

    let repeaterContact = MC1LegacyMigration.Contact(
      id: fixture.repeaterContactID,
      radioID: fixture.oldDeviceID,
      publicKey: Data(repeating: 0x55, count: 32),
      name: "Ridge Repeater",
      typeRawValue: 2,
      unreadCount: 9
    )
    repeaterContact.lastHeardTimestamp = 1_745_000_000
    repeaterContact.unreadMentionCount = 3
    context.insert(repeaterContact)

    let channel = MC1LegacyMigration.Channel(
      id: fixture.channelID,
      radioID: fixture.oldDeviceID,
      index: 1,
      name: "#mesh",
      secret: Data(repeating: 0x77, count: 16),
      isEnabled: true,
      unreadCount: 4
    )
    channel.lastMessageDate = fixture.dmCreatedAt
    channel.unreadMentionCount = 1
    channel.isPinned = true
    channel.notificationLevelRawValue = -1
    channel.legacyIsMuted = true
    channel.regionScope = "BayArea"
    channel.floodScopeModeRawValue = "inherit"
    channel.textRulesID = fixture.channelTextRulesID
    channel.textRulesOverrideRawValue = "off"
    context.insert(channel)
  }

  private func seedMessageAndRoomHistoricalEntities(in context: ModelContext, fixture: HistoricalFixtureIDs) {
    let dmMessage = MC1LegacyMigration.Message(
      id: fixture.dmMessageID,
      radioID: fixture.oldDeviceID,
      text: "Hello Alice!",
      timestamp: 1_745_000_500,
      createdAt: fixture.dmCreatedAt,
      directionRawValue: MessageDirection.outgoing.rawValue,
      statusRawValue: 2,
      textTypeRawValue: 0,
      pathLength: 2,
      isRead: true
    )
    dmMessage.contactID = fixture.duplicateContactID
    dmMessage.channelIndex = nil
    dmMessage.sortDate = fixture.dmStaleSortDate
    dmMessage.ackCode = 0x1234_5678
    dmMessage.snr = 7.5
    dmMessage.rssi = -82
    dmMessage.pathNodes = Data([0xAA, 0xBB])
    dmMessage.roundTripTime = 350
    dmMessage.heardRepeats = 1
    dmMessage.sendCount = 2
    dmMessage.retryAttempt = 1
    dmMessage.maxRetryAttempts = 3
    dmMessage.deduplicationKey = nil
    dmMessage.linkPreviewURL = fixture.linkPreviewURL
    dmMessage.linkPreviewTitle = "MeshCore"
    dmMessage.linkPreviewImageData = fixture.previewImageBlob
    dmMessage.linkPreviewIconData = fixture.previewIconBlob
    dmMessage.linkPreviewFetched = true
    dmMessage.routeTypeRawValue = 1
    dmMessage.regionScope = "BayArea"
    dmMessage.regionScopeMatches = ["BayArea"]
    context.insert(dmMessage)

    let channelMessage = MC1LegacyMigration.Message(
      id: fixture.channelMessageID,
      radioID: fixture.oldDeviceID,
      text: "Channel ping",
      timestamp: 1_745_000_600,
      createdAt: Date(timeIntervalSince1970: 1_745_000_600),
      directionRawValue: MessageDirection.incoming.rawValue,
      statusRawValue: 3,
      isRead: false
    )
    channelMessage.contactID = nil
    channelMessage.channelIndex = 1
    channelMessage.sortDate = Date.distantPast
    channelMessage.senderNodeName = "Bob"
    channelMessage.containsSelfMention = true
    channelMessage.mentionSeen = false
    context.insert(channelMessage)

    let validRepeat = MC1LegacyMigration.MessageRepeat(
      id: fixture.validRepeatID,
      messageID: fixture.dmMessageID,
      receivedAt: Date(timeIntervalSince1970: 1_745_000_502),
      pathNodes: Data([0xCC, 0xDD])
    )
    validRepeat.message = dmMessage
    validRepeat.pathLength = 2
    validRepeat.snr = 5.25
    validRepeat.rssi = -91
    validRepeat.rxLogEntryID = fixture.rxLogID
    context.insert(validRepeat)
    context.insert(MC1LegacyMigration.MessageRepeat(
      id: fixture.orphanRepeatID,
      messageID: UUID(),
      receivedAt: Date(timeIntervalSince1970: 1_745_000_503),
      pathNodes: Data([0xEE])
    ))

    let validReaction = MC1LegacyMigration.Reaction(
      id: fixture.validReactionID,
      messageID: fixture.dmMessageID,
      emoji: "👍",
      senderName: "Alice",
      messageHash: "1234abcd",
      rawText: "r:1234abcd:👍",
      receivedAt: Date(timeIntervalSince1970: 1_745_000_510),
      radioID: fixture.oldDeviceID
    )
    validReaction.channelIndex = nil
    validReaction.contactID = fixture.duplicateContactID
    context.insert(validReaction)
    context.insert(MC1LegacyMigration.Reaction(
      id: fixture.orphanReactionID,
      messageID: UUID(),
      emoji: "🔥",
      senderName: "Ghost",
      messageHash: "deadbeef",
      rawText: "r:deadbeef:🔥",
      receivedAt: Date(timeIntervalSince1970: 1_745_000_511),
      radioID: fixture.oldDeviceID
    ))

    let canonicalSession = MC1LegacyMigration.RemoteNodeSession(
      id: fixture.canonicalSessionID,
      radioID: fixture.oldDeviceID,
      publicKey: fixture.sessionPublicKey,
      name: "Lobby Room",
      roleRawValue: RemoteNodeRole.roomServer.rawValue,
      latitude: 37.7,
      longitude: -122.4,
      isConnected: true,
      permissionLevelRawValue: RoomPermissionLevel.admin.rawValue,
      unreadCount: 1,
      neighborCount: 3,
      lastSyncTimestamp: 1_745_000_700
    )
    canonicalSession.lastConnectedDate = Date(timeIntervalSince1970: 1_745_000_700)
    canonicalSession.lastBatteryMillivolts = 4120
    canonicalSession.lastUptimeSeconds = 86400
    canonicalSession.lastNoiseFloor = -112
    canonicalSession.notificationLevelRawValue = NotificationLevel.mentionsOnly.rawValue
    canonicalSession.isPinned = false
    canonicalSession.lastMessageDate = Date(timeIntervalSince1970: 1_745_000_700)
    canonicalSession.textRulesID = fixture.sessionTextRulesID
    context.insert(canonicalSession)

    let duplicateSession = MC1LegacyMigration.RemoteNodeSession(
      id: fixture.duplicateSessionID,
      radioID: fixture.oldDeviceID,
      publicKey: fixture.sessionPublicKey,
      name: "Lobby Old",
      roleRawValue: RemoteNodeRole.roomServer.rawValue,
      unreadCount: 4,
      lastSyncTimestamp: 1_744_000_000
    )
    duplicateSession.isPinned = true
    duplicateSession.lastMessageDate = Date(timeIntervalSince1970: 1_744_000_000)
    context.insert(duplicateSession)

    context.insert(MC1LegacyMigration.RemoteNodeSession(
      id: fixture.repeaterSessionID,
      radioID: fixture.oldDeviceID,
      publicKey: Data(repeating: 0x99, count: 32),
      name: "Hilltop Repeater",
      roleRawValue: RemoteNodeRole.repeater.rawValue,
      unreadCount: 7
    ))

    let validRoomMessage = MC1LegacyMigration.RoomMessage(
      id: fixture.validRoomMessageID,
      sessionID: fixture.duplicateSessionID,
      authorKeyPrefix: Data([0x10, 0x20, 0x30, 0x40]),
      text: "Welcome to Lobby",
      timestamp: 1_745_000_705,
      isFromSelf: false
    )
    validRoomMessage.authorName = "Alice"
    validRoomMessage.statusRawValue = 3
    context.insert(validRoomMessage)
    context.insert(MC1LegacyMigration.RoomMessage(
      id: fixture.orphanRoomMessageID,
      sessionID: UUID(),
      authorKeyPrefix: Data([0x99, 0x99, 0x99, 0x99]),
      text: "Orphan room msg",
      timestamp: 1_745_000_706
    ))
  }

  private func seedDiagnosticsAndLocalHistoricalEntities(
    in context: ModelContext,
    workspace: TestWorkspace,
    fixture: HistoricalFixtureIDs
  ) throws {
    let savedPath = MC1LegacyMigration.SavedTracePath(
      id: fixture.savedTracePathID,
      radioID: fixture.oldDeviceID,
      name: "Ridge Loop",
      pathBytes: Data([0x01, 0x02, 0x03]),
      createdDate: Date(timeIntervalSince1970: 1_745_000_200)
    )
    savedPath.hashSize = 2
    let validRun = try MC1LegacyMigration.TracePathRun(
      id: fixture.validTraceRunID,
      date: Date(timeIntervalSince1970: 1_745_000_250),
      success: true,
      roundTripMs: 412,
      hopsData: JSONEncoder().encode([6.5, -2.25, 4.0])
    )
    validRun.savedPath = savedPath
    savedPath.runs.append(validRun)
    context.insert(savedPath)
    context.insert(validRun)
    context.insert(MC1LegacyMigration.TracePathRun(
      id: fixture.orphanTraceRunID,
      date: Date(timeIntervalSince1970: 1_745_000_260),
      success: false,
      roundTripMs: 0,
      hopsData: Data("[]".utf8)
    ))

    context.insert(MC1LegacyMigration.BlockedChannelSender(
      id: fixture.blockedSenderID,
      name: "SpamBot",
      radioID: fixture.oldDeviceID,
      dateBlocked: Date(timeIntervalSince1970: 1_745_000_300)
    ))

    let selfSnapshot = MC1LegacyMigration.NodeStatusSnapshot(
      id: fixture.selfSnapshotID,
      timestamp: Date(timeIntervalSince1970: 1_745_000_400),
      nodePublicKey: fixture.devicePublicKey
    )
    selfSnapshot.selfRadioID = fixture.oldDeviceID
    selfSnapshot.batteryMillivolts = 4050
    selfSnapshot.lastSNR = 8.25
    selfSnapshot.lastRSSI = -75
    selfSnapshot.noiseFloor = -115
    selfSnapshot.uptimeSeconds = 12345
    selfSnapshot.rxAirtimeSeconds = 678
    selfSnapshot.packetsSent = 100
    selfSnapshot.packetsReceived = 200
    selfSnapshot.receiveErrors = 2
    selfSnapshot.neighborSnapshots = [
      MC1LegacyMigration.NeighborSnapshotEntry(publicKeyPrefix: Data([0xAA, 0xBB, 0xCC, 0xDD]), snr: 3.5, secondsAgo: 42)
    ]
    selfSnapshot.telemetryEntries = [
      MC1LegacyMigration.TelemetrySnapshotEntry(channel: 1, type: "temperature", value: 21.5)
    ]
    selfSnapshot.latitude = 37.7749
    selfSnapshot.longitude = -122.4194
    selfSnapshot.altitude = 0.0
    context.insert(selfSnapshot)

    let discoveredNode = MC1LegacyMigration.DiscoveredNode(
      id: fixture.discoveredNodeID,
      radioID: fixture.oldDeviceID,
      publicKey: Data(repeating: 0x66, count: 32),
      name: "Scout",
      typeRawValue: 1,
      lastHeard: Date(timeIntervalSince1970: 1_745_000_350),
      lastAdvertTimestamp: 1_745_000_340,
      latitude: 37.5,
      longitude: -122.3,
      outPathLength: 0xFF,
      outPath: Data()
    )
    discoveredNode.inboundHopCount = 0
    discoveredNode.inboundHopAdvertTimestamp = 1_745_000_340
    context.insert(discoveredNode)

    let rxLog = MC1LegacyMigration.RxLogEntry(
      id: fixture.rxLogID,
      radioID: fixture.oldDeviceID,
      receivedAt: Date(timeIntervalSince1970: 1_745_000_501),
      routeType: 1,
      payloadType: 5,
      payloadVersion: 0,
      pathLength: 1,
      pathNodes: Data([0xAA]),
      packetPayload: Data([0xDE, 0xAD]),
      rawPayload: Data([0xDE, 0xAD, 0xBE, 0xEF]),
      packetHash: "aabbccdd",
      decryptStatus: 1
    )
    rxLog.snr = 6.0
    rxLog.rssi = -80
    rxLog.transportCode = Data([0x01, 0x02, 0x03, 0x04])
    rxLog.channelIndex = 1
    rxLog.channelName = "#mesh"
    rxLog.fromContactName = "Bob"
    rxLog.senderTimestamp = 1_745_000_500
    rxLog.regionScope = "BayArea"
    rxLog.regionScopeMatches = ["BayArea"]
    rxLog.payloadTypeBits = 5
    context.insert(rxLog)

    context.insert(MC1LegacyMigration.DebugLogEntry(
      id: fixture.debugLogID,
      timestamp: Date(timeIntervalSince1970: 1_745_000_111),
      level: 1,
      subsystem: "com.mc1",
      category: "Migration",
      message: "legacy log entry"
    ))

    let linkPreview = MC1LegacyMigration.LinkPreviewData(
      url: fixture.linkPreviewURL,
      fetchedAt: Date(timeIntervalSince1970: 1_745_000_520)
    )
    linkPreview.title = "MeshCore Site"
    linkPreview.imageData = fixture.linkPreviewImageBlob
    linkPreview.iconData = fixture.previewIconBlob
    linkPreview.imageWidth = 1200
    linkPreview.imageHeight = 630
    context.insert(linkPreview)

    context.insert(MC1LegacyMigration.PendingRadioErase(
      radioID: fixture.pendingEraseRadioID,
      deviceID: UUID(),
      pairingID: fixture.pendingErasePairingID,
      radioName: "Old Radio",
      isFactoryReset: nil
    ))

    try seedPendingAndTextRulesHistoricalEntities(in: context, workspace: workspace, fixture: fixture)
  }

  private func seedPendingAndTextRulesHistoricalEntities(
    in context: ModelContext,
    workspace: TestWorkspace,
    fixture: HistoricalFixtureIDs
  ) throws {
    let validPendingSend = MC1LegacyMigration.PendingSend(
      id: fixture.validPendingSendID,
      radioID: fixture.oldDeviceID,
      messageID: fixture.dmMessageID,
      kindRawValue: 0,
      isResend: false,
      messageText: "Hello Alice!",
      messageTimestamp: 1_745_000_500,
      sequence: 1,
      enqueuedAt: Date(timeIntervalSince1970: 1_745_000_500)
    )
    validPendingSend.contactID = fixture.duplicateContactID
    validPendingSend.channelIndex = nil
    validPendingSend.localNodeName = "Legacy T1000"
    validPendingSend.attemptCount = 1
    validPendingSend.nextWireAttempt = 1
    validPendingSend.ackCodes = [Data([0x11, 0x22, 0x33, 0x44])]
    validPendingSend.ackSentAt = Date(timeIntervalSince1970: 1_745_000_501)
    validPendingSend.ackDeadline = Date(timeIntervalSince1970: 1_745_000_520)
    validPendingSend.isSingleAttempt = false
    context.insert(validPendingSend)

    let legacyPendingSend = MC1LegacyMigration.PendingSend(
      id: fixture.legacyPendingSendID,
      radioID: fixture.oldDeviceID,
      messageID: fixture.dmMessageID,
      kindRawValue: 0,
      isResend: false,
      messageText: "Legacy ambiguous",
      messageTimestamp: 1_745_000_499,
      sequence: 0,
      enqueuedAt: Date(timeIntervalSince1970: 1_745_000_499)
    )
    legacyPendingSend.contactID = fixture.duplicateContactID
    legacyPendingSend.channelIndex = nil
    legacyPendingSend.localNodeName = nil
    legacyPendingSend.attemptCount = nil
    context.insert(legacyPendingSend)

    var rulesPref = TextRulesPreference()
    let rule = TextRulesPreference.Rule(id: fixture.textRuleID, phrase: "spam", lookIn: .message, match: .contains)
    rulesPref.append(rule)
    rulesPref.setSelection(.fixed([TextRulesPreference.Key(radioID: fixture.oldDeviceID, conversationID: fixture.channelTextRulesID)]), for: .hashtagChannel)
    rulesPref.setSelection(.fixed([TextRulesPreference.Key(radioID: fixture.oldDeviceID, conversationID: fixture.duplicateContactTextRulesID)]), for: .directMessage)
    rulesPref.setSelection(.fixed([TextRulesPreference.Key(radioID: fixture.oldDeviceID, conversationID: fixture.sessionTextRulesID)]), for: .room)
    let blockedBody = "🚨 spam alert"
    let ruleMatch = TextRulesPreference.RuleMatch(
      rule: rule,
      bodyHighlights: [.init((blockedBody as NSString).range(of: "spam"))],
      senderHighlights: []
    )
    let recentlyBlockedDTO = RecentlyBlockedMessageDTO(
      id: fixture.recentlyBlockedID,
      identity: RecentlyBlockedMessageDTO.Identity(
        radioID: fixture.oldDeviceID,
        conversationID: fixture.channelTextRulesID,
        senderPrefix: nil,
        senderTimestamp: 1_745_000_610,
        textType: 0,
        wireText: Data(blockedBody.utf8)
      ),
      arrivedAt: Date(timeIntervalSince1970: 1_745_000_611),
      body: blockedBody,
      sender: "Spammer",
      conversationName: "#mesh",
      radioName: "Legacy T1000",
      match: ruleMatch,
      contactID: nil
    )
    let matchData = try JSONEncoder().encode(recentlyBlockedDTO.match)
    let blockedRow = MC1LegacyMigration.RecentlyBlockedMessage(
      id: recentlyBlockedDTO.id,
      radioID: recentlyBlockedDTO.identity.radioID,
      senderTimestamp: recentlyBlockedDTO.identity.senderTimestamp,
      wireText: recentlyBlockedDTO.identity.wireText,
      arrivedAt: recentlyBlockedDTO.arrivedAt,
      body: recentlyBlockedDTO.body,
      matchData: matchData
    )
    blockedRow.conversationID = recentlyBlockedDTO.identity.conversationID
    blockedRow.senderPrefix = recentlyBlockedDTO.identity.senderPrefix
    blockedRow.textTypeRawValue = recentlyBlockedDTO.identity.textType
    blockedRow.sender = recentlyBlockedDTO.sender
    blockedRow.conversationName = recentlyBlockedDTO.conversationName
    blockedRow.radioName = recentlyBlockedDTO.radioName
    blockedRow.contactID = recentlyBlockedDTO.contactID
    context.insert(blockedRow)

    let textRulesData = try JSONEncoder().encode(rulesPref)
    try textRulesData.write(to: workspace.paths.legacyTextRulesURL, options: .atomic)
  }

  private func assertMigratedRuntimeReadbacks(
    runtime: Mc1Runtime,
    migratedRadioID: UUID,
    fixture: HistoricalFixtureIDs
  ) throws {
    let radioBytes = migratedRadioID.ffiBytes
    let ffiRadioID = RadioId(migratedRadioID)

    // 1. Device (including 253 -> -3 dBm and 250 -> -6 dBm sign truncation + connection methods).
    let devices = try runtime.fetchDevices()
    #expect(devices.count == 1)
    let device = try #require(devices.first)
    #expect(device.radioId == radioBytes)
    #expect(device.publicKey == fixture.devicePublicKey)
    #expect(device.txPower == -3)
    #expect(device.maxTxPower == -6)
    #expect(device.defaultFloodScopeName == "BayArea")
    #expect(device.preRepeatFrequency == 906_875)
    #expect(device.appliedRadioPresetId == "us-narrow")
    #expect(device.knownRegions == ["BayArea", "NorCal"])
    #expect(device.endpoints.contains(.bluetooth(address: .coreBluetoothUuid(fixture.blePeripheralID.ffiBytes), displayName: "T1000 BLE")))
    #expect(device.endpoints.contains(.wifi(WifiEndpoint(displayName: "T1000 WiFi", host: "192.168.1.42", port: 5000))))

    // 2. Contacts (deduplicated survivor, -1 -> 255 outPathLength, isPinned promoted from isFavorite, repeater unread zeroed).
    let expectedAliceID = try TestUUIDv5.contact(radioID: migratedRadioID, publicKey: fixture.contactPublicKey)
    let expectedRepeaterContactID = try TestUUIDv5.contact(radioID: migratedRadioID, publicKey: Data(repeating: 0x55, count: 32))
    let expectedChannelID = try TestUUIDv5.channel(
      radioID: migratedRadioID,
      slotIndex: 1,
      name: "#mesh",
      secret: Data(repeating: 0x77, count: 16)
    )
    let expectedRoomID = try TestUUIDv5.room(radioID: migratedRadioID, publicKey: fixture.sessionPublicKey)
    let expectedRepeaterTargetID = try TestUUIDv5.admin(radioID: migratedRadioID, publicKey: Data(repeating: 0x99, count: 32))
    let expectedTracePathID = TestUUIDv5.tracePath(radioID: migratedRadioID, pathBytes: Data([0x01, 0x02, 0x03]), hashWidth: 2)

    let contacts = try runtime.fetchContacts(radioId: ffiRadioID, filter: .all)
    #expect(contacts.count == 2)
    let alice = try #require(contacts.first(where: { $0.id == expectedAliceID.ffiBytes }))
    #expect(alice.hasAvatar == true)
    #expect(alice.outPathLength == 255)
    #expect(alice.isFavorite == true)
    #expect(alice.isPinned == true)
    #expect(alice.nickname == "Ally")
    #expect(alice.isMuted == true)
    #expect(alice.isMyNode == true)
    #expect(alice.myNodeFirmwareVersion == "v1.12.0")
    #expect(alice.unreadCount == 5)

    let repeater = try #require(contacts.first(where: { $0.id == expectedRepeaterContactID.ffiBytes }))
    #expect(repeater.unreadCount == 0)
    #expect(repeater.unreadMentionCount == 0)

    // 3. ContactAvatarRecord external-storage blob wins over legacy Contact.avatarImageData.
    let avatars = try runtime.fetchContactAvatars(publicKeys: [fixture.contactPublicKey])
    #expect(avatars.count == 1)
    #expect(avatars.first?.imageData == fixture.avatarBlob)

    // 4. Channel (notificationLevel normalized from -1 + legacyIsMuted=true -> muted(0), floodScope promoted to specific).
    let channels = try runtime.fetchChannels(radioId: ffiRadioID)
    #expect(channels.count == 1)
    let ch = try #require(channels.first)
    #expect(ch.id == expectedChannelID.ffiBytes)
    #expect(ch.notificationLevel == 0)
    #expect(ch.floodScope == .named("BayArea"))
    #expect(ch.isPinned == true)

    // 5. Messages (contact_id remapped to canonical survivor, sortDate reset to createdAt, incoming nil dedup key backfilled).
    let dmRow = try #require(try runtime.fetchMessageWindow(
      target: .direct(radioId: ffiRadioID, contactId: expectedAliceID.ffiBytes),
      anchorSortDate: nil,
      limit: 10
    ).messages.first?.message)
    #expect(dmRow.radioId == radioBytes)
    #expect(dmRow.contactId == expectedAliceID.ffiBytes)
    #expect(dmRow.text == "Hello Alice!")
    #expect(abs(Double(dmRow.sortDateMs) / 1000.0 - fixture.dmCreatedAt.timeIntervalSince1970) < 0.001)
    #expect(dmRow.deduplicationKey?.isEmpty == false)
    #expect(dmRow.linkPreviewImageData == nil)
    #expect(dmRow.linkPreviewIconData == nil)

    let chMsgRow = try #require(try runtime.fetchMessageWindow(
      target: .channel(radioId: ffiRadioID, channelId: ChannelId(expectedChannelID)),
      anchorSortDate: nil,
      limit: 10
    ).messages.first?.message)
    #expect(abs(chMsgRow.sortDateMs - chMsgRow.createdAtMs) <= 1)
    #expect(chMsgRow.deduplicationKey != nil)
    #expect(chMsgRow.deduplicationKey?.isEmpty == false)

    // 6. MessageRepeats (valid kept, orphan pruned).
    let repeats = try runtime.fetchMessageRepeats(messageId: dmRow.id)
    #expect(repeats.count == 1)
    #expect(repeats.first?.pathNodes == Data([0xCC, 0xDD]))
    #expect(repeats.first?.snr == 5.25)

    // 7. Reactions (valid kept with remapped contactId, orphan pruned).
    let reactions = try runtime.fetchReactions(messageId: dmRow.id, limit: 50)
    #expect(reactions.count == 1)
    let expectedReactionID = try TestUUIDv5.reaction(
      messageID: #require(UUID(ffiBytes: dmRow.id)),
      senderName: "Alice",
      emoji: "👍"
    )
    #expect(reactions.first?.id == expectedReactionID.ffiBytes)
    #expect(reactions.first?.contactId == expectedAliceID.ffiBytes)

    // 8. RemoteNodeSessions (deduplicated survivor, repeater unread zeroed) + RoomMessages (session remapped, orphan pruned).
    let roomMemberships = try runtime.fetchRoomMemberships(query: .byRadio(radioId: ffiRadioID, connectedOnly: false))
    #expect(roomMemberships.count == 1)
    let lobby = try #require(roomMemberships.first(where: { $0.membership.id == expectedRoomID.ffiBytes }))
    #expect(lobby.membership.isPinned == true)
    #expect(lobby.membership.unreadCount == 4)

    let adminTargets = try runtime.fetchRemoteAdminTargets(query: .byRadio(radioId: ffiRadioID, connectedOnly: false))
    #expect(adminTargets.count == 2)
    #expect(adminTargets.contains(where: { $0.target.id == expectedRepeaterTargetID.ffiBytes }))
    #expect(adminTargets.contains(where: { $0.target.publicKey == fixture.sessionPublicKey && $0.target.role == RemoteNodeRole.roomServer.rawValue }))

    let roomMessages = try runtime.fetchRoomMessages(
      radioId: ffiRadioID,
      roomMembershipId: expectedRoomID.ffiBytes,
      limit: 50,
      offset: 0
    )
    #expect(roomMessages.count == 1)
    #expect(roomMessages.first?.roomMembershipId == expectedRoomID.ffiBytes)
    #expect(roomMessages.first?.text == "Welcome to Lobby")
    #expect(try runtime.fetchRoomMessageById(messageId: fixture.orphanRoomMessageID.ffiBytes) == nil)

    // 9. SavedTracePaths & TracePathRuns (orphan run pruned).
    let tracePaths = try runtime.fetchSavedTracePaths(query: .byRadio(radioId: ffiRadioID))
    #expect(tracePaths.count == 1)
    let tracePath = try #require(tracePaths.first)
    #expect(tracePath.id == expectedTracePathID.ffiBytes)
    #expect(tracePath.hashWidth == .twoByte)
    #expect(tracePath.runs.count == 1)
    #expect(tracePath.runs.first?.id == fixture.validTraceRunID.ffiBytes)
    #expect(tracePath.runs.first?.hopsSnr == [6.5, -2.25, 4.0])

    // 10. BlockedChannelSenders, NodeStatusSnapshots, DiscoveredNodes, RxLogEntries, DebugLogEntries, LinkPreviewData, PendingRadioErases, RecentlyBlockedMessages.
    let blockedSenders = try runtime.fetchBlockedChannelSenders(radioId: ffiRadioID)
    #expect(blockedSenders.map(\.name) == ["SpamBot"])

    let snapshots = try runtime.fetchNodeStatusSnapshots(query: .selfTelemetry(radioId: ffiRadioID, publicKey: fixture.devicePublicKey))
    #expect(snapshots.count == 4)
    let statusSnap = try #require(snapshots.first { $0.sampleKind == .status })
    #expect(statusSnap.id == fixture.selfSnapshotID.ffiBytes)
    let locationSnap = try #require(snapshots.first { $0.sampleKind == .locationFix })
    #expect(locationSnap.altitude == 0.0)
    let neighborsSnap = try #require(snapshots.first { $0.sampleKind == .neighbors })
    #expect(neighborsSnap.neighborSnapshots?.count == 1)
    #expect(neighborsSnap.neighborSnapshots?.first?.secondsAgo == 42)
    let telemetrySnap = try #require(snapshots.first { $0.sampleKind == .telemetry })
    #expect(telemetrySnap.telemetryEntries?.count == 1)
    #expect(telemetrySnap.telemetryEntries?.first?.sensorType == .temperature)
    #expect(telemetrySnap.telemetryEntries?.first?.value == 21.5)

    let discoveredNodes = try runtime.fetchDiscoveredNodes(radioId: ffiRadioID)
    #expect(discoveredNodes.count == 1)
    #expect(discoveredNodes.first?.outPathLength == 255)
    #expect(discoveredNodes.first?.inboundHopCount == 0)

    let rxLogs = try runtime.fetchRxLogEntries(radioId: ffiRadioID, limit: 50, offset: 0)
    #expect(rxLogs.isEmpty)

    let debugLogs = try runtime.fetchDebugLogEntries(sinceSecs: 0, limit: 50)
    #expect(debugLogs.isEmpty)

    let linkPreview = try #require(try runtime.fetchLinkPreview(url: fixture.linkPreviewURL))
    #expect(linkPreview.imageData == fixture.linkPreviewImageBlob)
    #expect(linkPreview.iconData == fixture.previewIconBlob)
    #expect(linkPreview.imageWidth == 1200)
    #expect(linkPreview.imageHeight == 630)

    // Keyless 1.x PendingRadioErase (no Device row) preserves legacy radioID verbatim + 16-byte pairingID.
    let pendingErases = try runtime.fetchPendingRadioErases()
    #expect(pendingErases.count == 1)
    let erase = try #require(pendingErases.first)
    #expect(erase.radioId == fixture.pendingEraseRadioID.ffiBytes)
    #expect(erase.bluetoothAddress == .coreBluetoothUuid(fixture.pendingErasePairingID.ffiBytes))
    #expect(erase.radioName == "Old Radio")
    #expect(erase.isFactoryReset == nil)

    let recentlyBlocked = try runtime.fetchRecentlyBlockedMessages()
    #expect(recentlyBlocked.isEmpty)
  }

  private func assertBackupRoundTripParity(
    sourceRuntime: Mc1Runtime,
    migratedRadioID: UUID,
    fixture: HistoricalFixtureIDs,
    rootURL: URL
  ) throws {
    let backupFileURL = rootURL.appendingPathComponent("migrated.mc1backup", isDirectory: false)
    // Migrated keyless PendingRadioErase must block backup export until cleared.
    #expect(throws: FfiError.RadioErasePending) {
      _ = try sourceRuntime.exportBackupToPath(
        outputPath: backupFileURL.path,
        exportDate: 1_750_000_100,
        appVersion: "2.0.0",
        appBuild: "1",
        userDefaults: nil,
        cancel: FfiCancelToken()
      )
    }
    let sourceDBURL = rootURL
      .appendingPathComponent("ApplicationSupport/mc1-rust/db", isDirectory: true)
      .appendingPathComponent(SwiftDataFingerprint.sqliteFileName)
    try executeSQLite(
      at: sourceDBURL,
      sql: "DELETE FROM local_pending_radio_erases;"
    )
    let exportManifest = try sourceRuntime.exportBackupToPath(
      outputPath: backupFileURL.path,
      exportDate: 1_750_000_100,
      appVersion: "2.0.0",
      appBuild: "1",
      userDefaults: nil,
      cancel: FfiCancelToken()
    )
    let manifest = exportManifest.manifest
    #expect(manifest.deviceCount == 1)
    #expect(manifest.contactCount == 2)
    #expect(manifest.channelCount == 1)
    #expect(manifest.messageCount == 2)
    #expect(manifest.messageRepeatCount == 1)
    #expect(manifest.reactionCount == 1)
    #expect(manifest.roomMembershipCount == 1)
    #expect(manifest.remoteAdminTargetCount == 2)
    #expect(manifest.roomMessageCount == 1)
    #expect(manifest.savedTracePathCount == 1)
    #expect(manifest.blockedChannelSenderCount == 1)
    #expect(manifest.nodeStatusSnapshotCount == 4)
    #expect(manifest.discoveredNodeCount == 1)

    let restoredRoot = rootURL.appendingPathComponent("restored-runtime", isDirectory: true)
    let restoredDB = restoredRoot.appendingPathComponent("db", isDirectory: true)
    let restoredStaging = restoredRoot.appendingPathComponent("staging", isDirectory: true)
    let restoredRuntime = try Mc1Runtime.open(
      dbDir: restoredDB.path,
      stagingDir: restoredStaging.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { restoredRuntime.shutdown() }

    let staged = try restoredRuntime.stageBackupFromPath(path: backupFileURL.path, cancel: FfiCancelToken())
    let importResult = try restoredRuntime.commitStagedBackup(
      staged: staged,
      nowUnix: 1_750_000_200,
      localUserDefaults: nil,
      cancel: FfiCancelToken()
    )
    #expect(importResult.countsByModel[.devices]?.inserted == 1)
    #expect(importResult.countsByModel[.contacts]?.inserted == 2)
    #expect(importResult.countsByModel[.messages]?.inserted == 2)

    let restoredDevice = try #require(try restoredRuntime.fetchDevices().first)
    #expect(restoredDevice.publicKey == fixture.devicePublicKey)
    let restoredContacts = try restoredRuntime.fetchContacts(radioId: RadioId(data: restoredDevice.radioId), filter: .all)
    #expect(restoredContacts.count == 2)
    let restoredAvatars = try restoredRuntime.fetchContactAvatars(publicKeys: [fixture.contactPublicKey])
    #expect(restoredAvatars.first?.imageData == fixture.avatarBlob)
    let restoredContactID = try TestUUIDv5.contact(radioID: #require(UUID(ffiBytes: restoredDevice.radioId)), publicKey: fixture.contactPublicKey)
    let restoredDM = try #require(try restoredRuntime.fetchMessageWindow(
      target: .direct(radioId: RadioId(data: restoredDevice.radioId), contactId: restoredContactID.ffiBytes),
      anchorSortDate: nil,
      limit: 10
    ).messages.first?.message)
    #expect(restoredDM.text == "Hello Alice!")
    _ = migratedRadioID
  }

  private enum TestSQLiteError: Error {
    case openFailed(code: Int32, message: String)
    case queryFailed(code: Int32, message: String)
  }

  private func assertPendingSendReadback(
    sqliteURL: URL,
    migratedRadioID: UUID,
    fixture: HistoricalFixtureIDs
  ) throws {
    var db: OpaquePointer?
    let rc = sqlite3_open_v2(sqliteURL.path, &db, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX, nil)
    guard rc == SQLITE_OK, let handle = db else {
      if let handle = db { sqlite3_close_v2(handle) }
      throw TestSQLiteError.openFailed(code: rc, message: "pending_sends readback open failed")
    }
    defer { sqlite3_close_v2(handle) }
    sqlite3_busy_timeout(handle, 5000)

    var stmt: OpaquePointer?
    let sql = "SELECT id, radio_id, contact_id, attempt_count, next_wire_attempt, ack_codes FROM local_pending_sends;"
    guard sqlite3_prepare_v2(handle, sql, -1, &stmt, nil) == SQLITE_OK, let statement = stmt else {
      throw TestSQLiteError.queryFailed(code: -1, message: "local_pending_sends prepare failed")
    }
    defer { sqlite3_finalize(statement) }

    struct PendingSendRow {
      let id: Data
      let radioID: Data
      let contactID: Data?
      let attemptCount: Int64
      let nextWireAttempt: Int64
      let ackCodes: Data?
    }

    var rows: [PendingSendRow] = []
    while sqlite3_step(statement) == SQLITE_ROW {
      let id = Data(bytes: sqlite3_column_blob(statement, 0), count: Int(sqlite3_column_bytes(statement, 0)))
      let radioID = Data(bytes: sqlite3_column_blob(statement, 1), count: Int(sqlite3_column_bytes(statement, 1)))
      let contactID: Data? = sqlite3_column_type(statement, 2) == SQLITE_NULL
        ? nil
        : Data(bytes: sqlite3_column_blob(statement, 2), count: Int(sqlite3_column_bytes(statement, 2)))
      let attemptCount = sqlite3_column_int64(statement, 3)
      let nextWireAttempt = sqlite3_column_int64(statement, 4)
      let ackCodes: Data? = sqlite3_column_type(statement, 5) == SQLITE_NULL
        ? nil
        : Data(bytes: sqlite3_column_blob(statement, 5), count: Int(sqlite3_column_bytes(statement, 5)))
      rows.append(PendingSendRow(
        id: id,
        radioID: radioID,
        contactID: contactID,
        attemptCount: attemptCount,
        nextWireAttempt: nextWireAttempt,
        ackCodes: ackCodes
      ))
    }

    let expectedAliceID = try TestUUIDv5.contact(radioID: migratedRadioID, publicKey: fixture.contactPublicKey)
    #expect(rows.count == 1)
    let kept = try #require(rows.first)
    #expect(kept.id == fixture.validPendingSendID.ffiBytes)
    #expect(kept.radioID == migratedRadioID.ffiBytes)
    #expect(kept.contactID == expectedAliceID.ffiBytes)
    #expect(kept.attemptCount == 1)
    #expect(kept.nextWireAttempt == 1)
    #expect(kept.ackCodes == Data([0x11, 0x22, 0x33, 0x44]))
  }

  private func executeSQLiteLeavingUncheckpointedWal(at url: URL, sql: String) throws {
    // Hold a read-only transaction while the read-write writer commits and closes so -wal remains uncheckpointed.
    try executeSQLite(at: url, sql: "PRAGMA journal_mode = WAL;")

    var reader: OpaquePointer?
    let roRC = sqlite3_open_v2(url.path, &reader, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX, nil)
    guard roRC == SQLITE_OK, let readerHandle = reader else {
      if let readerHandle = reader { sqlite3_close_v2(readerHandle) }
      throw TestSQLiteError.openFailed(code: roRC, message: "test readonly sqlite open failed")
    }
    defer { sqlite3_close_v2(readerHandle) }
    sqlite3_busy_timeout(readerHandle, 5000)

    var readerStmt: OpaquePointer?
    guard sqlite3_prepare_v2(readerHandle, "BEGIN DEFERRED;", -1, &readerStmt, nil) == SQLITE_OK else {
      throw TestSQLiteError.queryFailed(code: -1, message: "begin failed")
    }
    sqlite3_step(readerStmt)
    sqlite3_finalize(readerStmt)

    var selectStmt: OpaquePointer?
    guard sqlite3_prepare_v2(readerHandle, "SELECT COUNT(*) FROM ZDEVICE;", -1, &selectStmt, nil) == SQLITE_OK else {
      throw TestSQLiteError.queryFailed(code: -1, message: "select failed")
    }
    sqlite3_step(selectStmt)
    sqlite3_finalize(selectStmt)

    try executeSQLite(at: url, sql: "PRAGMA wal_autocheckpoint = 0;\n\(sql)")
  }

  private func executeSQLite(at url: URL, sql: String) throws {
    var db: OpaquePointer?
    let openRC = sqlite3_open_v2(url.path, &db, SQLITE_OPEN_READWRITE, nil)
    guard openRC == SQLITE_OK, let handle = db else {
      if let handle = db { sqlite3_close_v2(handle) }
      throw TestSQLiteError.openFailed(code: openRC, message: "test sqlite open failed")
    }
    defer { sqlite3_close_v2(handle) }
    sqlite3_busy_timeout(handle, 5000)
    var errMsg: UnsafeMutablePointer<CChar>?
    let execRC = sqlite3_exec(handle, sql, nil, nil, &errMsg)
    if execRC != SQLITE_OK {
      let msg = errMsg.map { String(cString: $0) } ?? "test sqlite exec failed"
      sqlite3_free(errMsg)
      throw TestSQLiteError.queryFailed(code: execRC, message: msg)
    }
  }

  @Test
  func `folds legacy 1.x textRulesOverride values into TextRules.json selections`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let radioID = UUID()
    let deviceID = UUID()
    let dmOnID = UUID()
    let dmInheritID = UUID()
    let keptChannelID = UUID()
    let excludedChannelID = UUID()
    let roomFixedKeptID = UUID()
    let roomFixedRemovedID = UUID()
    let roomFixedAddedID = UUID()
    let roomFixedKeptTextRulesID = UUID()
    let roomFixedRemovedTextRulesID = UUID()
    let ruleID = UUID()

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: deviceID,
        radioID: radioID,
        publicKey: Data(repeating: 0x11, count: 32),
        nodeName: "Override Radio"
      ))

      let dmOn = MC1LegacyMigration.Contact(
        id: dmOnID,
        radioID: radioID,
        publicKey: Data(repeating: 0x21, count: 32),
        name: "Alice",
        typeRawValue: 1
      )
      dmOn.textRulesOverrideRawValue = "on"
      context.insert(dmOn)

      let dmInherit = MC1LegacyMigration.Contact(
        id: dmInheritID,
        radioID: radioID,
        publicKey: Data(repeating: 0x22, count: 32),
        name: "Bob",
        typeRawValue: 1
      )
      context.insert(dmInherit)

      let keptChannel = MC1LegacyMigration.Channel(
        id: keptChannelID,
        radioID: radioID,
        index: 1,
        name: "#general",
        secret: Data(SHA256.hash(data: Data("#general".utf8)).prefix(16))
      )
      context.insert(keptChannel)

      let excludedChannel = MC1LegacyMigration.Channel(
        id: excludedChannelID,
        radioID: radioID,
        index: 2,
        name: "#noisy",
        secret: Data(SHA256.hash(data: Data("#noisy".utf8)).prefix(16))
      )
      excludedChannel.textRulesOverrideRawValue = "off"
      context.insert(excludedChannel)

      let roomKept = MC1LegacyMigration.RemoteNodeSession(
        id: roomFixedKeptID,
        radioID: radioID,
        publicKey: Data(repeating: 0x41, count: 32),
        name: "Room Kept",
        roleRawValue: RemoteNodeRole.roomServer.rawValue
      )
      roomKept.textRulesID = roomFixedKeptTextRulesID
      context.insert(roomKept)

      let roomRemoved = MC1LegacyMigration.RemoteNodeSession(
        id: roomFixedRemovedID,
        radioID: radioID,
        publicKey: Data(repeating: 0x42, count: 32),
        name: "Room Removed",
        roleRawValue: RemoteNodeRole.roomServer.rawValue
      )
      roomRemoved.textRulesID = roomFixedRemovedTextRulesID
      roomRemoved.textRulesOverrideRawValue = "off"
      context.insert(roomRemoved)

      let roomAdded = MC1LegacyMigration.RemoteNodeSession(
        id: roomFixedAddedID,
        radioID: radioID,
        publicKey: Data(repeating: 0x43, count: 32),
        name: "Room Added",
        roleRawValue: RemoteNodeRole.roomServer.rawValue
      )
      roomAdded.textRulesOverrideRawValue = "on"
      context.insert(roomAdded)

      try context.save()
    }

    var rulesPref = TextRulesPreference()
    rulesPref.append(TextRulesPreference.Rule(id: ruleID, phrase: "mute", lookIn: .message, match: .contains))
    rulesPref.setSelection(.off, for: .directMessage)
    rulesPref.setSelection(.all, for: .hashtagChannel)
    rulesPref.setSelection(.fixed([
      TextRulesPreference.Key(radioID: radioID, conversationID: roomFixedKeptTextRulesID),
      TextRulesPreference.Key(radioID: radioID, conversationID: roomFixedRemovedTextRulesID)
    ]), for: .room)
    try JSONEncoder().encode(rulesPref).write(to: workspace.paths.legacyTextRulesURL, options: .atomic)

    let legacyTextRulesBytesBefore = try Data(contentsOf: workspace.paths.legacyTextRulesURL)
    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    let migrator = LegacySwiftDataMigrator()
    _ = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_000)
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedRadioID = try TestUUIDv5.radio(publicKey: Data(repeating: 0x11, count: 32))
    let expectedDmOnID = try TestUUIDv5.contact(radioID: expectedRadioID, publicKey: Data(repeating: 0x21, count: 32))
    let expectedKeptChannelID = try TestUUIDv5.channel(
      radioID: expectedRadioID,
      slotIndex: 1,
      name: "#general",
      secret: Data(SHA256.hash(data: Data("#general".utf8)).prefix(16))
    )
    let expectedRoomKeptID = try TestUUIDv5.room(radioID: expectedRadioID, publicKey: Data(repeating: 0x41, count: 32))
    let expectedRoomAddedID = try TestUUIDv5.room(radioID: expectedRadioID, publicKey: Data(repeating: 0x43, count: 32))

    let migratedRules = try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    #expect(migratedRules.selection(for: .directMessage) == .fixed([
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedDmOnID)
    ]))
    #expect(migratedRules.selection(for: .hashtagChannel) == .fixed([
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedKeptChannelID)
    ]))
    #expect(migratedRules.selection(for: .room) == .fixed([
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedRoomKeptID),
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedRoomAddedID)
    ]))
    #expect(try Data(contentsOf: workspace.paths.legacyTextRulesURL) == legacyTextRulesBytesBefore)
  }

  @Test
  func `prunes empty zero-secret slots, canonicalizes slot-0 Public, preserves custom zero-secret, and trims 32-byte padded secrets`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let radioID = UUID()
    let deviceID = UUID()
    let publicID = UUID()
    let publicTextRulesID = UUID()
    let customZeroID = UUID()
    let paddedID = UUID()
    let prunedEmptyID = UUID()
    let prunedEmptyTextRulesID = UUID()
    let prunedBlankID = UUID()
    let prunedNulID = UUID()
    let ruleID = UUID()
    let paddedSecret16 = Data(repeating: 0xAB, count: 16)
    let paddedSecret32 = paddedSecret16 + Data(repeating: 0, count: 16)
    let zeroSecret16 = Data(repeating: 0, count: 16)
    let zeroSecret32 = Data(repeating: 0, count: 32)

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: deviceID,
        radioID: radioID,
        publicKey: Data(repeating: 0x19, count: 32),
        nodeName: "Channel Norm Radio",
        maxChannels: 8
      ))

      let publicCh = MC1LegacyMigration.Channel(
        id: publicID,
        radioID: radioID,
        index: 0,
        name: "  public  ",
        secret: zeroSecret32
      )
      publicCh.textRulesID = publicTextRulesID
      context.insert(publicCh)

      let prunedEmpty = MC1LegacyMigration.Channel(
        id: prunedEmptyID,
        radioID: radioID,
        index: 1,
        name: "",
        secret: zeroSecret16
      )
      prunedEmpty.textRulesID = prunedEmptyTextRulesID
      context.insert(prunedEmpty)

      context.insert(MC1LegacyMigration.Channel(
        id: prunedBlankID,
        radioID: radioID,
        index: 2,
        name: "   \n\t ",
        secret: zeroSecret32
      ))

      context.insert(MC1LegacyMigration.Channel(
        id: prunedNulID,
        radioID: radioID,
        index: 3,
        name: "\0Public",
        secret: Data()
      ))

      context.insert(MC1LegacyMigration.Channel(
        id: customZeroID,
        radioID: radioID,
        index: 4,
        name: "ZeroCustom",
        secret: zeroSecret32
      ))

      context.insert(MC1LegacyMigration.Channel(
        id: paddedID,
        radioID: radioID,
        index: 5,
        name: "PaddedSecret",
        secret: paddedSecret32
      ))

      try context.save()
    }

    var rulesPref = TextRulesPreference()
    rulesPref.append(TextRulesPreference.Rule(id: ruleID, phrase: "spam", lookIn: .message, match: .contains))
    rulesPref.setSelection(.fixed([
      TextRulesPreference.Key(radioID: radioID, conversationID: publicTextRulesID)
    ]), for: .publicChannel)
    rulesPref.setSelection(.fixed([
      TextRulesPreference.Key(radioID: radioID, conversationID: prunedEmptyTextRulesID),
      TextRulesPreference.Key(radioID: radioID, conversationID: prunedBlankID),
      TextRulesPreference.Key(radioID: radioID, conversationID: prunedNulID),
      TextRulesPreference.Key(radioID: radioID, conversationID: customZeroID),
      TextRulesPreference.Key(radioID: radioID, conversationID: paddedID)
    ]), for: .privateChannel)
    try JSONEncoder().encode(rulesPref).write(to: workspace.paths.legacyTextRulesURL, options: .atomic)

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    let migrator = LegacySwiftDataMigrator()
    _ = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_000)
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedRadioID = try TestUUIDv5.radio(publicKey: Data(repeating: 0x19, count: 32))
    let expectedPublicID = try TestUUIDv5.channel(
      radioID: expectedRadioID,
      slotIndex: 0,
      name: "  public  ",
      secret: zeroSecret32
    )
    let expectedCustomZeroID = try TestUUIDv5.channel(
      radioID: expectedRadioID,
      slotIndex: 4,
      name: "ZeroCustom",
      secret: zeroSecret32
    )
    let expectedPaddedID = try TestUUIDv5.channel(
      radioID: expectedRadioID,
      slotIndex: 5,
      name: "PaddedSecret",
      secret: paddedSecret32
    )

    let ffiRadioID = RadioId(expectedRadioID)
    let channels = try runtime.fetchChannels(radioId: ffiRadioID)
    #expect(channels.count == 3)

    let gotPublic = try #require(channels.first { $0.id == expectedPublicID.ffiBytes })
    #expect(gotPublic.secret == LegacySwiftDataMigrator.publicChannelSecret)
    #expect(gotPublic.kind == .public)
    #expect(gotPublic.slotIndex == 0)

    let gotCustomZero = try #require(channels.first { $0.id == expectedCustomZeroID.ffiBytes })
    #expect(gotCustomZero.secret == zeroSecret16)
    #expect(gotCustomZero.kind == .private)
    #expect(gotCustomZero.slotIndex == 4)

    let gotPadded = try #require(channels.first { $0.id == expectedPaddedID.ffiBytes })
    #expect(gotPadded.secret == paddedSecret16)
    #expect(gotPadded.kind == .private)
    #expect(gotPadded.slotIndex == 5)

    let slots = try Dictionary(uniqueKeysWithValues: runtime.fetchRadioChannelSlots(radioId: ffiRadioID).map {
      ($0.slotIndex, $0.channelId)
    })
    #expect(slots == [
      0: expectedPublicID.ffiBytes,
      4: expectedCustomZeroID.ffiBytes,
      5: expectedPaddedID.ffiBytes
    ])

    let migratedRules = try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    #expect(migratedRules.selection(for: .publicChannel) == .fixed([
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedPublicID)
    ]))
    #expect(migratedRules.selection(for: .privateChannel) == .fixed([
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedCustomZeroID),
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedPaddedID)
    ]))
  }

  @Test
  func `folds duplicate-secret channels across collapsed Ghost and multi-slot radios with slot bindings, messages, and TextRules remap`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let sharedPublicKey = Data(repeating: 0x24, count: 32)
    let activeRadioID = UUID()
    let ghostRadioID = UUID()
    let activePublicID = UUID()
    let ghostPublicTextRulesID = UUID()
    let opsSecret16 = Data(repeating: 0x6D, count: 16)
    let survivorOpsID = UUID()
    let mirrorOpsTextRulesID = UUID()
    let ghostOpsID = UUID()
    let msgSlot1ID = UUID()
    let msgSlot3ID = UUID()
    let msgSlot5ID = UUID()
    let t0 = Date(timeIntervalSince1970: 1_740_000_000)
    let t1 = Date(timeIntervalSince1970: 1_741_000_000)
    let t2 = Date(timeIntervalSince1970: 1_742_000_000)

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: UUID(), radioID: activeRadioID, publicKey: sharedPublicKey,
        nodeName: "Active Radio", maxChannels: 8, lastConnected: t2, isActive: true
      ))
      context.insert(MC1LegacyMigration.Device(
        id: UUID(), radioID: ghostRadioID, publicKey: sharedPublicKey,
        nodeName: "Ghost Radio", maxChannels: 8, lastConnected: t0, isActive: false
      ))

      let activePublic = MC1LegacyMigration.Channel(
        id: activePublicID, radioID: activeRadioID, index: 0,
        name: "Public", secret: LegacySwiftDataMigrator.publicChannelSecret, unreadCount: 1
      )
      activePublic.lastMessageDate = t2
      activePublic.textRulesID = UUID()
      context.insert(activePublic)

      let ghostPublic = MC1LegacyMigration.Channel(
        id: UUID(), radioID: ghostRadioID, index: 0,
        name: "Public", secret: Data(repeating: 0, count: 16), unreadCount: 3
      )
      ghostPublic.lastMessageDate = t0
      ghostPublic.isPinned = true
      ghostPublic.textRulesID = ghostPublicTextRulesID
      context.insert(ghostPublic)

      let survivorOps = MC1LegacyMigration.Channel(
        id: survivorOpsID, radioID: activeRadioID, index: 1,
        name: "Ops", secret: opsSecret16, unreadCount: 2
      )
      survivorOps.lastMessageDate = t2
      survivorOps.notificationLevelRawValue = 2
      survivorOps.textRulesID = UUID()
      context.insert(survivorOps)

      let mirrorOps = MC1LegacyMigration.Channel(
        id: UUID(), radioID: activeRadioID, index: 3,
        name: "Ops Mirror", secret: opsSecret16 + Data(repeating: 0, count: 16), unreadCount: 7
      )
      mirrorOps.lastMessageDate = t1
      mirrorOps.isPinned = true
      mirrorOps.unreadMentionCount = 4
      mirrorOps.notificationLevelRawValue = -1
      mirrorOps.legacyIsMuted = true
      mirrorOps.regionScope = "NorCal"
      mirrorOps.floodScopeModeRawValue = "inherit"
      mirrorOps.textRulesID = mirrorOpsTextRulesID
      context.insert(mirrorOps)

      let ghostOps = MC1LegacyMigration.Channel(
        id: ghostOpsID, radioID: ghostRadioID, index: 5,
        name: "Ops Ghost", secret: opsSecret16, unreadCount: 1
      )
      ghostOps.lastMessageDate = t0
      context.insert(ghostOps)

      for (id, radioID, slot, text, ts, createdAt, sender) in [
        (msgSlot1ID, activeRadioID, UInt8(1), "from slot 1", UInt32(1_742_000_001), t2, "Alice"),
        (msgSlot3ID, activeRadioID, UInt8(3), "from slot 3", UInt32(1_741_000_001), t1, "Bob"),
        (msgSlot5ID, ghostRadioID, UInt8(5), "from ghost slot 5", UInt32(1_740_000_001), t0, "Carol")
      ] {
        let msg = MC1LegacyMigration.Message(
          id: id, radioID: radioID, text: text, timestamp: ts,
          createdAt: createdAt, directionRawValue: 0, statusRawValue: 1, textTypeRawValue: 0
        )
        msg.channelIndex = slot
        msg.senderNodeName = sender
        context.insert(msg)
      }
      try context.save()
    }

    var rulesPref = TextRulesPreference()
    rulesPref.append(TextRulesPreference.Rule(id: UUID(), phrase: "alert", lookIn: .message, match: .contains))
    rulesPref.setSelection(.fixed([
      TextRulesPreference.Key(radioID: ghostRadioID, conversationID: ghostPublicTextRulesID)
    ]), for: .publicChannel)
    rulesPref.setSelection(.fixed([
      TextRulesPreference.Key(radioID: activeRadioID, conversationID: mirrorOpsTextRulesID),
      TextRulesPreference.Key(radioID: ghostRadioID, conversationID: ghostOpsID)
    ]), for: .privateChannel)
    try JSONEncoder().encode(rulesPref).write(to: workspace.paths.legacyTextRulesURL, options: .atomic)

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    _ = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_000_000)
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedRadioID = try TestUUIDv5.radio(publicKey: sharedPublicKey)
    let expectedPublicID = try TestUUIDv5.channel(
      radioID: expectedRadioID,
      slotIndex: 0,
      name: "Public",
      secret: LegacySwiftDataMigrator.publicChannelSecret
    )
    let expectedOpsID = try TestUUIDv5.channel(
      radioID: expectedRadioID,
      slotIndex: 1,
      name: "Ops",
      secret: opsSecret16
    )

    let ffiRadioID = RadioId(expectedRadioID)
    let channels = try runtime.fetchChannels(radioId: ffiRadioID)
    #expect(channels.count == 2)

    let gotPublic = try #require(channels.first { $0.id == expectedPublicID.ffiBytes })
    #expect(gotPublic.secret == LegacySwiftDataMigrator.publicChannelSecret)
    #expect(gotPublic.kind == .public)
    #expect(gotPublic.isPinned == true)
    #expect(gotPublic.unreadCount == 3)

    let gotOps = try #require(channels.first { $0.id == expectedOpsID.ffiBytes })
    #expect(gotOps.name == "Ops")
    #expect(gotOps.secret == opsSecret16)
    #expect(gotOps.kind == .private)
    #expect(gotOps.isPinned == true)
    #expect(gotOps.unreadCount == 7)
    #expect(gotOps.unreadMentionCount == 4)
    #expect(gotOps.notificationLevel == 0)
    #expect(gotOps.floodScope == .named("NorCal"))

    let slots = try Dictionary(uniqueKeysWithValues: runtime.fetchRadioChannelSlots(radioId: ffiRadioID).map {
      ($0.slotIndex, $0.channelId)
    })
    #expect(slots == [
      0: expectedPublicID.ffiBytes,
      1: expectedOpsID.ffiBytes,
      3: expectedOpsID.ffiBytes,
      5: expectedOpsID.ffiBytes
    ])

    let opsMessages = try runtime.fetchMessageWindow(
      target: .channel(radioId: ffiRadioID, channelId: ChannelId(expectedOpsID)),
      anchorSortDate: nil,
      limit: 20
    ).messages.map(\.message)
    #expect(Set(opsMessages.map(\.text)) == Set(["from slot 1", "from slot 3", "from ghost slot 5"]))
    #expect(opsMessages.allSatisfy { $0.radioId == expectedRadioID.ffiBytes && $0.channelId == expectedOpsID.ffiBytes })

    let migratedRules = try TextRulesPreference(ffi: runtime.fetchTextRulesPreference())
    #expect(migratedRules.selection(for: .publicChannel) == .fixed([
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedPublicID)
    ]))
    #expect(migratedRules.selection(for: .privateChannel) == .fixed([
      TextRulesPreference.Key(radioID: expectedRadioID, conversationID: expectedOpsID)
    ]))
  }

  // MARK: - Canonicalization & Migration Regression Tests

  @Test
  @MainActor
  func `isolates pre-collapse duplicate-device messages, reactions, pending sends, and drafts by original channel slot`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let sharedPK = Data(repeating: 0x3A, count: 32)
    let rA = UUID()
    let rB = UUID()
    let generalSecret = Data(repeating: 0x11, count: 16)
    let opsSecret = Data(repeating: 0x22, count: 16)
    let highSecret = Data(repeating: 0x33, count: 16)
    let generalMsgID = UUID()
    let opsMsgID = UUID()
    let opsPendingSendID = UUID()
    let opsDraftKey = ChatConversationID.legacyChannelDraftStorageKey(radioID: rB, channelIndex: 1)
    let generalDraftKey = ChatConversationID.legacyChannelDraftStorageKey(radioID: rA, channelIndex: 1)

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")
    workspace.defaults.set(
      [
        generalDraftKey: "public-general-draft",
        opsDraftKey: "private-ops-draft"
      ],
      forKey: DraftStore.storageKey
    )

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      context.insert(MC1LegacyMigration.Device(
        id: UUID(), radioID: rA, publicKey: sharedPK,
        nodeName: "Active 8ch", maxChannels: 8,
        lastConnected: Date(timeIntervalSince1970: 1_750_002_000), isActive: true
      ))
      context.insert(MC1LegacyMigration.Device(
        id: UUID(), radioID: rB, publicKey: sharedPK,
        nodeName: "Inactive 16ch", maxChannels: 16,
        lastConnected: Date(timeIntervalSince1970: 1_750_001_000), isActive: false
      ))

      context.insert(MC1LegacyMigration.Channel(
        id: UUID(), radioID: rA, index: 1, name: "#general", secret: generalSecret
      ))
      context.insert(MC1LegacyMigration.Channel(
        id: UUID(), radioID: rB, index: 1, name: "#ops", secret: opsSecret
      ))
      context.insert(MC1LegacyMigration.Channel(
        id: UUID(), radioID: rB, index: 12, name: "#high", secret: highSecret
      ))

      let generalMsg = MC1LegacyMigration.Message(
        id: generalMsgID, radioID: rA, text: "general msg",
        timestamp: 1_750_001_100, createdAt: Date(timeIntervalSince1970: 1_750_001_100),
        directionRawValue: MessageDirection.incoming.rawValue, statusRawValue: 3
      )
      generalMsg.channelIndex = 1
      generalMsg.senderNodeName = "Alice"
      context.insert(generalMsg)

      let opsMsg = MC1LegacyMigration.Message(
        id: opsMsgID, radioID: rB, text: "secret ops msg",
        timestamp: 1_750_001_200, createdAt: Date(timeIntervalSince1970: 1_750_001_200),
        directionRawValue: MessageDirection.incoming.rawValue, statusRawValue: 3
      )
      opsMsg.channelIndex = 1
      opsMsg.senderNodeName = "Bob"
      context.insert(opsMsg)

      let opsReaction = MC1LegacyMigration.Reaction(
        id: UUID(), messageID: opsMsgID, emoji: "🔒", senderName: "Carol",
        messageHash: "deadbeef", rawText: "r:deadbeef:🔒",
        receivedAt: Date(timeIntervalSince1970: 1_750_001_210), radioID: rB
      )
      opsReaction.channelIndex = 1
      context.insert(opsReaction)

      let opsSend = MC1LegacyMigration.PendingSend(
        id: opsPendingSendID, radioID: rB, messageID: opsMsgID,
        kindRawValue: 1, isResend: false, messageText: "classified send",
        messageTimestamp: 1_750_001_220, sequence: 1,
        enqueuedAt: Date(timeIntervalSince1970: 1_750_001_220)
      )
      opsSend.channelIndex = 1
      opsSend.attemptCount = 1
      context.insert(opsSend)

      try context.save()
    }

    _ = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_003_000)
    )

    let canonicalRadioID = try TestUUIDv5.radio(publicKey: sharedPK)
    let generalID = try TestUUIDv5.channel(radioID: canonicalRadioID, slotIndex: 1, name: "#general", secret: generalSecret)
    let opsID = try TestUUIDv5.channel(radioID: canonicalRadioID, slotIndex: 1, name: "#ops", secret: opsSecret)
    let highID = try TestUUIDv5.channel(radioID: canonicalRadioID, slotIndex: 12, name: "#high", secret: highSecret)
    #expect(Set([generalID, opsID, highID]).count == 3)

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let device = try #require(try runtime.fetchDevices().first)
    #expect(device.radioId == canonicalRadioID.ffiBytes)
    #expect(device.maxChannels == 16)

    let channels = try runtime.fetchChannels(radioId: RadioId(canonicalRadioID))
    #expect(channels.count == 3)
    #expect(try #require(channels.first { $0.id == generalID.ffiBytes }).slotIndex == 1)
    #expect(try #require(channels.first { $0.id == highID.ffiBytes }).slotIndex == 12)
    #expect(try #require(channels.first { $0.id == opsID.ffiBytes }).slotIndex == nil)

    let generalMessages = try runtime.fetchMessageWindow(
      target: .channel(radioId: RadioId(canonicalRadioID), channelId: ChannelId(generalID)),
      anchorSortDate: nil,
      limit: 20
    ).messages.map(\.message)
    let opsMessages = try runtime.fetchMessageWindow(
      target: .channel(radioId: RadioId(canonicalRadioID), channelId: ChannelId(opsID)),
      anchorSortDate: nil,
      limit: 20
    ).messages.map(\.message)
    #expect(generalMessages.map(\.text) == ["general msg"])
    #expect(opsMessages.map(\.text) == ["secret ops msg"])

    let migratedOpsMsg = try #require(opsMessages.first)
    let opsReactions = try runtime.fetchReactions(messageId: migratedOpsMsg.id, limit: 10)
    #expect(opsReactions.count == 1)
    #expect(opsReactions.first?.emoji == "🔒")
    #expect(try runtime.fetchReactions(messageId: #require(generalMessages.first).id, limit: 10).isEmpty)

    // Verify local_pending_sends bound strictly to #ops (never #general).
    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)
    var db: OpaquePointer?
    guard sqlite3_open_v2(sqliteURL.path, &db, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX, nil) == SQLITE_OK,
          let handle = db else {
      if let handle = db { sqlite3_close_v2(handle) }
      Issue.record("Failed to open mc1.sqlite")
      return
    }
    defer { sqlite3_close_v2(handle) }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(handle, "SELECT id, radio_id, channel_id FROM local_pending_sends;", -1, &stmt, nil) == SQLITE_OK,
          let statement = stmt else {
      Issue.record("Failed to prepare local_pending_sends query")
      return
    }
    defer { sqlite3_finalize(statement) }
    #expect(sqlite3_step(statement) == SQLITE_ROW)
    #expect(Data(bytes: sqlite3_column_blob(statement, 0), count: Int(sqlite3_column_bytes(statement, 0))) == opsPendingSendID.ffiBytes)
    #expect(Data(bytes: sqlite3_column_blob(statement, 1), count: Int(sqlite3_column_bytes(statement, 1))) == canonicalRadioID.ffiBytes)
    #expect(Data(bytes: sqlite3_column_blob(statement, 2), count: Int(sqlite3_column_bytes(statement, 2))) == opsID.ffiBytes)
    #expect(sqlite3_step(statement) == SQLITE_DONE)

    let drafts = try #require(workspace.defaults.dictionary(forKey: DraftStore.storageKey) as? [String: String])
    #expect(drafts[ChatConversationID.channel(radioID: canonicalRadioID, channelID: generalID).draftStorageKey] == "public-general-draft")
    #expect(drafts[ChatConversationID.channel(radioID: canonicalRadioID, channelID: opsID).draftStorageKey] == "private-ops-draft")
    #expect(drafts[opsDraftKey] == nil)
    #expect(drafts[generalDraftKey] == nil)
  }

  @Test
  @MainActor
  func `remaps single-device UserDefaults and DraftStore keys canonically without duplicate collapse`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let devicePK = Data(repeating: 0x51, count: 32)
    let contactPK = Data(repeating: 0x52, count: 32)
    let channelSecret = Data(repeating: 0x53, count: 16)
    let oldRadioID = UUID()
    let oldContactID = UUID()

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")
    workspace.defaults.set(oldRadioID.uuidString, forKey: PersistenceKeys.lastConnectedRadioID)
    workspace.defaults.set(true, forKey: "device.\(oldRadioID.uuidString).autoUpdateLocation")
    workspace.defaults.set("phone", forKey: "device.\(oldRadioID.uuidString).gpsSource")
    let oldDmDraftKey = ChatConversationID.dm(radioID: oldRadioID, contactID: oldContactID).draftStorageKey
    let oldChDraftKey = ChatConversationID.legacyChannelDraftStorageKey(radioID: oldRadioID, channelIndex: 2)
    workspace.defaults.set(
      [oldDmDraftKey: "hello dm draft", oldChDraftKey: "hello ch draft"],
      forKey: DraftStore.storageKey
    )

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)
      context.insert(MC1LegacyMigration.Device(
        id: UUID(), radioID: oldRadioID, publicKey: devicePK, nodeName: "Solo Radio", isActive: true
      ))
      context.insert(MC1LegacyMigration.Contact(
        id: oldContactID, radioID: oldRadioID, publicKey: contactPK, name: "Solo Contact"
      ))
      context.insert(MC1LegacyMigration.Channel(
        id: UUID(), radioID: oldRadioID, index: 2, name: "#solo", secret: channelSecret
      ))
      try context.save()
    }

    _ = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_004_000)
    )

    let canonicalRadioID = try TestUUIDv5.radio(publicKey: devicePK)
    let canonicalContactID = try TestUUIDv5.contact(radioID: canonicalRadioID, publicKey: contactPK)
    let canonicalChannelID = try TestUUIDv5.channel(radioID: canonicalRadioID, slotIndex: 2, name: "#solo", secret: channelSecret)

    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == canonicalRadioID.uuidString)
    #expect(workspace.defaults.bool(forKey: "device.\(canonicalRadioID.uuidString).autoUpdateLocation"))
    #expect(workspace.defaults.string(forKey: "device.\(canonicalRadioID.uuidString).gpsSource") == "phone")
    #expect(workspace.defaults.object(forKey: "device.\(oldRadioID.uuidString).autoUpdateLocation") == nil)
    #expect(workspace.defaults.object(forKey: "device.\(oldRadioID.uuidString).gpsSource") == nil)

    let draftStore = DraftStore(defaults: workspace.defaults)
    #expect(draftStore.draft(for: .dm(radioID: canonicalRadioID, contactID: canonicalContactID)) == "hello dm draft")
    #expect(draftStore.draft(for: .channel(radioID: canonicalRadioID, channelID: canonicalChannelID)) == "hello ch draft")
    #expect(draftStore.draft(for: .dm(radioID: oldRadioID, contactID: oldContactID)) == nil)
  }

  @Test
  @MainActor
  func `recovers idempotently from post-rename crash via store_meta.migration_user_defaults_remap without default.store`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let devicePK = Data(repeating: 0x61, count: 32)
    let contactPK = Data(repeating: 0x62, count: 32)
    let channelSecret = Data(repeating: 0x63, count: 16)
    let oldRadioID = UUID()
    let oldContactID = UUID()
    let oldDmDraftKey = ChatConversationID.dm(radioID: oldRadioID, contactID: oldContactID).draftStorageKey
    let oldChDraftKey = ChatConversationID.legacyChannelDraftStorageKey(radioID: oldRadioID, channelIndex: 3)

    workspace.defaults.set(true, forKey: "hasPopulatedRadioIDs")
    workspace.defaults.set(true, forKey: "hasSplitChatPins")
    workspace.defaults.set(true, forKey: "hasResetMessageSortDate")

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)
      context.insert(MC1LegacyMigration.Device(
        id: UUID(), radioID: oldRadioID, publicKey: devicePK, nodeName: "Crash Recovery Radio", isActive: true
      ))
      context.insert(MC1LegacyMigration.Contact(
        id: oldContactID, radioID: oldRadioID, publicKey: contactPK, name: "Peer"
      ))
      context.insert(MC1LegacyMigration.Channel(
        id: UUID(), radioID: oldRadioID, index: 3, name: "#recover", secret: channelSecret
      ))
      try context.save()
    }

    let firstResult = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_005_000)
    )

    let canonicalRadioID = try TestUUIDv5.radio(publicKey: devicePK)
    let canonicalContactID = try TestUUIDv5.contact(radioID: canonicalRadioID, publicKey: contactPK)
    let canonicalChannelID = try TestUUIDv5.channel(radioID: canonicalRadioID, slotIndex: 3, name: "#recover", secret: channelSecret)

    // Simulate a crash after fs::rename by restoring pending remap JSON into store_meta, resetting defaults, and deleting default.store.
    let remapPayloadJSON = """
    {
      "version": 1,
      "hasPopulatedRadioIDs": true,
      "orderedSourceRadioIDs": ["\(oldRadioID.uuidString)"],
      "radioIDRemap": {"\(oldRadioID.uuidString)": "\(canonicalRadioID.uuidString)"},
      "deviceIDToCanonicalRadioID": {},
      "deviceIDRemap": {},
      "survivingRadioIDs": ["\(canonicalRadioID.uuidString)"],
      "contactIDRemap": {"\(oldContactID.uuidString)": "\(canonicalContactID.uuidString)"},
      "perRadioContactIDRemap": [{"radioID": "\(oldRadioID.uuidString)", "contactID": "\(oldContactID.uuidString)", "canonicalContactID": "\(canonicalContactID.uuidString)"}],
      "channelSlotRemap": [{"radioID": "\(oldRadioID.uuidString)", "slotIndex": 3, "channelID": "\(canonicalChannelID.uuidString)"}],
      "channelIDRemap": {},
      "migratedTableCounts": {},
      "migratedTextRulesCount": 0
    }
    """
    let escapedJSON = remapPayloadJSON.replacingOccurrences(of: "'", with: "''")
    let sqliteURL = workspace.paths.dbDirectory.appendingPathComponent(SwiftDataFingerprint.sqliteFileName)
    try executeSQLite(
      at: sqliteURL,
      sql: "INSERT OR REPLACE INTO store_meta (key, value) VALUES ('migration_user_defaults_remap', '\(escapedJSON)');"
    )
    try? FileManager.default.removeItem(at: workspace.paths.legacyStoreURL)

    workspace.defaults.set(oldRadioID.uuidString, forKey: PersistenceKeys.lastConnectedRadioID)
    workspace.defaults.set(true, forKey: "device.\(oldRadioID.uuidString).autoUpdateLocation")
    workspace.defaults.set("radio", forKey: "device.\(oldRadioID.uuidString).gpsSource")
    workspace.defaults.set([oldDmDraftKey: "recover-dm", oldChDraftKey: "recover-ch"], forKey: DraftStore.storageKey)
    workspace.defaults.set(false, forKey: DraftStore.channelIDMigrationKey)

    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: true
      ) == .needsMigrationNoRustStore
    )
    #expect(
      try SwiftDataFingerprint.check(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory
      ) == .needsMigration(fingerprint: firstResult.fingerprint)
    )

    let recovered = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_005_100)
    )
    #expect(recovered.fingerprint == firstResult.fingerprint)
    #expect(workspace.defaults.string(forKey: PersistenceKeys.lastConnectedRadioID) == canonicalRadioID.uuidString)
    #expect(workspace.defaults.bool(forKey: "device.\(canonicalRadioID.uuidString).autoUpdateLocation"))
    #expect(workspace.defaults.string(forKey: "device.\(canonicalRadioID.uuidString).gpsSource") == "radio")
    #expect(workspace.defaults.object(forKey: "device.\(oldRadioID.uuidString).autoUpdateLocation") == nil)

    let draftStore = DraftStore(defaults: workspace.defaults)
    #expect(draftStore.draft(for: .dm(radioID: canonicalRadioID, contactID: canonicalContactID)) == "recover-dm")
    #expect(draftStore.draft(for: .channel(radioID: canonicalRadioID, channelID: canonicalChannelID)) == "recover-ch")

    #expect(
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: workspace.paths.legacyStoreURL,
        dbDirectory: workspace.paths.dbDirectory,
        isProtectedDataAvailable: true
      ) == .upToDateFastPath(fingerprint: firstResult.fingerprint)
    )
  }

  @Test
  func `preflightDiskSpace excludes unmigrated RxLog and DebugLog bloat while enforcing minimum floor`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let devicePK = Data(repeating: 0x71, count: 32)
    let radioID = UUID()
    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)
      context.insert(MC1LegacyMigration.Device(
        id: UUID(), radioID: radioID, publicKey: devicePK, nodeName: "Log Bloated Radio", isActive: true
      ))
      let bigPayload = Data(repeating: 0xAB, count: 4096)
      for idx in 0..<5500 {
        context.insert(MC1LegacyMigration.RxLogEntry(
          id: UUID(),
          radioID: radioID,
          receivedAt: Date(timeIntervalSince1970: 1_750_000_000 + Double(idx)),
          routeType: 1,
          payloadType: 5,
          payloadVersion: 0,
          pathLength: 1,
          pathNodes: Data([0xAA]),
          packetPayload: bigPayload,
          rawPayload: bigPayload,
          packetHash: "hash\(idx)",
          decryptStatus: 0
        ))
      }
      try context.save()
    }

    let storeSize = try (FileManager.default.attributesOfItem(atPath: workspace.paths.legacyStoreURL.path)[.size] as? NSNumber)?.uint64Value ?? 0
    #expect(storeSize > 22_000_000)

    let availableBytes: UInt64 = 20_000_000
    #expect(availableBytes < storeSize)

    // Must succeed when available space exceeds the migrated non-log payload + 16 MiB floor, even though storeSize > availableBytes.
    let migrator = LegacySwiftDataMigrator(availableDiskSpaceProvider: { _ in availableBytes })
    _ = try await migrator.migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName,
      now: Date(timeIntervalSince1970: 1_750_006_000)
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }
    #expect(try runtime.fetchDevices().count == 1)

    // Must still throw insufficientDiskSpace below the 16 MiB floor.
    let tooSmallMigrator = LegacySwiftDataMigrator(availableDiskSpaceProvider: { _ in 16 })
    await #expect(throws: LegacyMigrationError.self) {
      _ = try await tooSmallMigrator.migrate(
        paths: workspace.paths,
        defaultsSuiteName: workspace.defaultsSuiteName,
        now: Date(timeIntervalSince1970: 1_750_006_100)
      )
    }
  }

  @Test
  func `mid-erase PendingRadioErase falls back to Device Bluetooth peripheral UUID when pairingID is all-zero`() async throws {
    let workspace = try TestWorkspace()
    defer { workspace.cleanup() }

    let devicePK = Data(repeating: 0x91, count: 32)
    let legacyRadioID = UUID()
    let deviceID = UUID()
    let blePeripheralID = UUID()
    let zeroUUID = try #require(UUID(uuidString: "00000000-0000-0000-0000-000000000000"))

    do {
      let config = ModelConfiguration(schema: LegacySchema.schema, url: workspace.paths.legacyStoreURL, allowsSave: true)
      let container = try ModelContainer(for: LegacySchema.schema, configurations: [config])
      let context = ModelContext(container)

      let device = MC1LegacyMigration.Device(
        id: deviceID,
        radioID: legacyRadioID,
        publicKey: devicePK,
        nodeName: "Mid-Erase Fallback",
        isActive: true
      )
      device.connectionMethods = [.bluetooth(peripheralUUID: blePeripheralID, displayName: "Fallback BLE")]
      context.insert(device)
      context.insert(MC1LegacyMigration.PendingRadioErase(
        radioID: legacyRadioID,
        deviceID: deviceID,
        pairingID: zeroUUID,
        radioName: "Mid-Erase Fallback",
        isFactoryReset: true
      ))
      try context.save()
    }

    _ = try await LegacySwiftDataMigrator().migrate(
      paths: workspace.paths,
      defaultsSuiteName: workspace.defaultsSuiteName
    )

    let runtime = try Mc1Runtime.open(
      dbDir: workspace.paths.dbDirectory.path,
      stagingDir: workspace.paths.stagingDirectory.path,
      observer: NoopEventObserver(),
      secretStore: NoopSecretStore(),
      initialDeviceLocked: false
    )
    defer { runtime.shutdown() }

    let expectedRadioID = try TestUUIDv5.radio(publicKey: devicePK)
    let erases = try runtime.fetchPendingRadioErases()
    #expect(erases.count == 1)
    let erase = try #require(erases.first)
    #expect(erase.radioId == expectedRadioID.ffiBytes)
    #expect(erase.bluetoothAddress == .coreBluetoothUuid(blePeripheralID.ffiBytes))
    #expect(erase.radioName == "Mid-Erase Fallback")
    #expect(erase.isFactoryReset == true)
  }

  private func sha256OfFile(_ url: URL) throws -> String {
    let data = try Data(contentsOf: url)
    return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }
}

private enum TestUUIDv5 {
  private static let nsURL = UUID(uuidString: "6BA7B811-9DAD-11D1-80B4-00C04FD430C8")!
  private static let nsLegacyKeylessRadio = derive(namespace: nsURL, parts: [Data("https://meshcoreone.com/ns/v1/legacy-keyless-radio".utf8)])
  private static let nsRoom = derive(namespace: nsURL, parts: [Data("https://meshcoreone.com/ns/v1/room".utf8)])
  private static let nsAdmin = derive(namespace: nsURL, parts: [Data("https://meshcoreone.com/ns/v1/admin".utf8)])
  private static let nsReaction = derive(namespace: nsURL, parts: [Data("https://meshcoreone.com/ns/v1/reaction".utf8)])
  private static let nsTracePath = derive(namespace: nsURL, parts: [Data("https://meshcoreone.com/ns/v1/trace-path".utf8)])

  static func radio(publicKey: Data, legacyRadioID: UUID = UUID()) throws -> UUID {
    let bytes = try migrationDeriveRadioId(publicKey: publicKey, legacyRadioId: legacyRadioID.ffiBytes)
    return UUID(ffiBytes: bytes)!
  }

  static func legacyKeylessRadio(legacyRadioID: UUID) -> UUID {
    derive(namespace: nsLegacyKeylessRadio, parts: [legacyRadioID.ffiBytes])
  }

  static func contact(radioID: UUID, publicKey: Data) throws -> UUID {
    let bytes = try migrationDeriveContactId(canonicalRadioId: radioID.ffiBytes, contactPublicKey: publicKey)
    return UUID(ffiBytes: bytes)!
  }

  static func channel(radioID: UUID, slotIndex: UInt8, name: String, secret: Data) throws -> UUID {
    guard let bytes = try migrationDeriveChannelId(
      canonicalRadioId: radioID.ffiBytes,
      slotIndex: slotIndex,
      name: name,
      rawSecret: secret
    ) else {
      throw LegacyMigrationError.writerFailed("Channel \(name) unexpectedly pruned")
    }
    return UUID(ffiBytes: bytes)!
  }

  static func room(radioID: UUID, publicKey: Data) throws -> UUID {
    derive(namespace: nsRoom, parts: [radioID.ffiBytes, publicKey])
  }

  static func admin(radioID: UUID, publicKey: Data) throws -> UUID {
    derive(namespace: nsAdmin, parts: [radioID.ffiBytes, publicKey])
  }

  static func reaction(messageID: UUID, senderName: String, emoji: String) -> UUID {
    let senderBytes = Data(senderName.utf8)
    var senderLen = UInt32(senderBytes.count).bigEndian
    let lenBytes = Data(bytes: &senderLen, count: 4)
    return derive(namespace: nsReaction, parts: [messageID.ffiBytes, lenBytes, senderBytes, Data(emoji.utf8)])
  }

  static func tracePath(radioID: UUID, pathBytes: Data, hashWidth: UInt8) -> UUID {
    derive(namespace: nsTracePath, parts: [radioID.ffiBytes, Data([hashWidth]), pathBytes])
  }

  private static func derive(namespace: UUID, parts: [Data]) -> UUID {
    var hasher = Insecure.SHA1()
    hasher.update(data: namespace.ffiBytes)
    for part in parts {
      hasher.update(data: part)
    }
    var bytes = Array(hasher.finalize().prefix(16))
    bytes[6] = (bytes[6] & 0x0F) | 0x50
    bytes[8] = (bytes[8] & 0x3F) | 0x80
    return UUID(ffiBytes: Data(bytes))!
  }
}

private final class ProgressRecorder: @unchecked Sendable {
  private let lock = NSLock()
  private var recordedPhases: [LegacyMigrationPhase] = []

  var phases: [LegacyMigrationPhase] {
    lock.withLock { recordedPhases }
  }

  func record(_ progress: LegacyMigrationProgress) {
    lock.withLock {
      recordedPhases.append(progress.phase)
    }
  }
}
