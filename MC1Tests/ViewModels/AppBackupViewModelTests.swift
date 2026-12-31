import Darwin
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import os
import Testing
import UIKit

@Suite("AppBackupViewModel — export success handling")
@MainActor
struct AppBackupViewModelExportTests {
  private func makeViewModel() throws -> AppBackupViewModel {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let manager = ConnectionManager(modelContainer: container)
    return AppBackupViewModel(connectionManager: manager)
  }

  private func sampleManifest(messages: Int = 3, contacts: Int = 2) -> BackupManifest {
    BackupManifest(contactCount: contacts, messageCount: messages)
  }

  @Test
  func `handleExportResult(.success) promotes pending to success`() throws {
    let vm = try makeViewModel()
    let manifest = sampleManifest()
    vm.exportState = .pending(AppBackupViewModel.PendingExport(
      data: Data(repeating: 0xAB, count: 128),
      manifest: manifest
    ))

    let saveURL = URL(fileURLWithPath: "/tmp/MC1-backup-2026-04-19.mc1backup")
    vm.handleExportResult(.success(saveURL))

    #expect(vm.pendingExport == nil)
    #expect(vm.exportSummary != nil)
    #expect(vm.exportSummary?.filename == "MC1-backup-2026-04-19.mc1backup")
    #expect(vm.exportSummary?.byteCount == 128)
    #expect(vm.exportSummary?.manifest.messageCount == 3)
    #expect(vm.exportSummary?.manifest.contactCount == 2)
    #expect(vm.errorMessage == nil)
  }

  @Test
  func `handleExportResult(.failure(userCancelled)) returns to idle without errorMessage`() throws {
    let vm = try makeViewModel()
    vm.exportState = .pending(AppBackupViewModel.PendingExport(
      data: Data([0x01]),
      manifest: sampleManifest()
    ))
    vm.handleExportResult(.failure(CocoaError(.userCancelled)))

    #expect(vm.pendingExport == nil)
    #expect(vm.exportSummary == nil)
    #expect(vm.errorMessage == nil)
  }

  @Test
  func `handleExportResult(.failure(other)) surfaces errorMessage`() throws {
    let vm = try makeViewModel()
    vm.exportState = .pending(AppBackupViewModel.PendingExport(
      data: Data([0x01]),
      manifest: sampleManifest()
    ))
    let saveError = NSError(domain: NSPOSIXErrorDomain, code: 28) // ENOSPC

    vm.handleExportResult(.failure(saveError))

    #expect(vm.pendingExport == nil)
    #expect(vm.exportSummary == nil)
    #expect(vm.errorMessage != nil)
  }

  @Test
  func `handleExportResult(.success) with no pending export is a no-op`() throws {
    let vm = try makeViewModel()
    #expect(vm.pendingExport == nil)

    vm.handleExportResult(.success(URL(fileURLWithPath: "/tmp/x.mc1backup")))

    #expect(vm.exportSummary == nil)
    #expect(vm.errorMessage == nil)
  }

  @Test
  func `dismissExportSuccess clears the summary`() throws {
    let vm = try makeViewModel()
    vm.exportState = .success(AppBackupViewModel.ExportSuccessSummary(
      filename: "x.mc1backup",
      byteCount: 1,
      manifest: sampleManifest()
    ))

    vm.dismissExportSuccess()

    #expect(vm.exportSummary == nil)
  }
}

@Suite("App Backup")
@MainActor
struct AppBackupViewModelTests {
  @Test
  func `Import picker cancellation does not surface an error`() throws {
    let viewModel = try makeViewModel()

    viewModel.handleFileSelected(result: .failure(CocoaError(.userCancelled)))

    #expect(viewModel.errorMessage == nil)
  }

  @Test
  func `Readable backup URLs load even when no security scope is granted`() async throws {
    let viewModel = try makeViewModel()
    let backupURL = try writeBackupFile()
    defer { try? FileManager.default.removeItem(at: backupURL) }

    viewModel.loadAndParseBackup(from: backupURL)

    try await waitUntil("Backup preview never loaded") {
      viewModel.backupPreview != nil || viewModel.errorMessage != nil
    }

    let backupPreview = try #require(viewModel.backupPreview)
    #expect(viewModel.errorMessage == nil)
    #expect(backupPreview.manifest == BackupManifest())
    viewModel.dismissImportSheet()
  }

  @Test
  func `Export uses the active services store when one is available`() async throws {
    let radioID = UUID()
    let harness = try await ConnectedAppTestHarness(preSeededRadioID: radioID)
    defer { Task { await harness.close() } }
    let contact = ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data(repeating: 0xAB, count: 32),
      name: "Backed Up Contact",
      nodeType: .chat,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nil,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0
    )
    try await harness.manager.persistenceStore.saveContact(contact)
    await harness.radio.setContact(MeshContact(
      id: contact.id.uuidString,
      publicKey: contact.publicKey,
      type: contact.type,
      flags: ContactFlags(rawValue: contact.flags),
      outPathLength: contact.outPathLength,
      outPath: contact.outPath,
      advertisedName: contact.name,
      lastAdvertisement: Date(timeIntervalSince1970: 0),
      latitude: 0,
      longitude: 0,
      lastModified: Date(timeIntervalSince1970: 0)
    ))
    _ = try await harness.connect()

    let viewModel = AppBackupViewModel(connectionManager: harness.manager)
    viewModel.performExport()

    try await waitUntil("Backup export never completed") {
      viewModel.pendingExport != nil || viewModel.errorMessage != nil
    }

    let pending = try #require(viewModel.pendingExport)
    let decompressed = try (pending.data as NSData).decompressed(using: .zlib) as Data
    let root = try #require(JSONSerialization.jsonObject(with: decompressed) as? [String: Any])
    let contacts = try #require(root["contacts"] as? [[String: Any]])
    #expect(viewModel.errorMessage == nil)
    #expect(contacts.count == 1)
    #expect(contacts.first?["name"] as? String == "Backed Up Contact")
  }

  @Test
  func `performImport aborts and dismisses when the radio is connected`() async throws {
    let harness = try await ConnectedAppTestHarness()
    defer { Task { await harness.close() } }
    let backupURL = try writeBackupFile()
    defer { try? FileManager.default.removeItem(at: backupURL) }

    let vm = AppBackupViewModel(connectionManager: harness.manager)
    vm.loadAndParseBackup(from: backupURL)
    try await waitUntil("Backup preview never loaded") {
      vm.stagedBackup != nil || vm.errorMessage != nil
    }
    let staged = try #require(vm.stagedBackup)
    #expect(!staged.isConsumed)

    _ = try await harness.connect()
    vm.performImport()
    // Aborted: no import ran, staged file was discarded, and the sheet was dismissed back to idle.
    #expect(vm.backupPreview == nil)
    #expect(staged.isConsumed)
    if case .importing = vm.importState { Issue.record("import ran while connected") }
  }

  @Test
  func `performImport writes through the process persistence store`() async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let manager = ConnectionManager(modelContainer: container)
    let radioID = UUID()
    let publicKey = Data(repeating: 0x51, count: 32)
    try await manager.persistenceStore.saveContact(
      makeContact(
        radioID: radioID,
        publicKey: publicKey,
        nickname: nil,
        isBlocked: false,
        unreadCount: 0
      )
    )

    let backupURL = try writeBackupFile(
      contacts: [
        contactJSON(
          radioID: radioID,
          publicKey: publicKey,
          nickname: "Field Ops",
          isBlocked: true,
          unreadCount: 7
        )
      ]
    )
    defer { try? FileManager.default.removeItem(at: backupURL) }

    let vm = AppBackupViewModel(connectionManager: manager)
    vm.loadAndParseBackup(from: backupURL)
    try await waitUntil("Backup preview never loaded") {
      vm.backupPreview != nil || vm.errorMessage != nil
    }
    vm.performImport()

    try await waitUntil("Import never completed") {
      switch vm.importState {
      case .success, .failed, .cancelled: true
      default: false
      }
    }

    guard case .success = vm.importState else {
      Issue.record("import did not succeed: \(String(describing: vm.importState))")
      return
    }

    let after = try #require(
      await manager.persistenceStore.fetchContact(radioID: radioID, publicKey: publicKey)
    )
    #expect(after.nickname == "Field Ops")
    #expect(after.isBlocked == true)
    #expect(after.unreadCount == 0)
  }

  @Test
  func `AppBackupViewModel preserves cross-platform transportRawValue and endSNR and imports legacy DTOs omitting newer keys`() async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let manager = ConnectionManager(modelContainer: container)
    let radioID = UUID()
    let devicePublicKey = Data(repeating: 0x33, count: 32)
    let sessionPublicKey = Data(repeating: 0x44, count: 32)
    let messageID = UUID()
    let tracePathID = UUID()
    let traceRunID = UUID()

    let deviceJSON: [String: Any] = [
      "id": UUID().uuidString,
      "radioID": radioID.uuidString,
      "publicKey": devicePublicKey.base64EncodedString(),
      "nodeName": "Legacy Backup Radio",
      "firmwareVersion": 8,
      "firmwareVersionString": "v1.10.0",
      "manufacturerName": "MeshCore",
      "buildDate": "01 Jan 2025",
      "maxContacts": 100,
      "maxChannels": 8,
      "frequency": 915_000,
      "bandwidth": 250_000,
      "spreadingFactor": 10,
      "codingRate": 5,
      "txPower": 20,
      "maxTxPower": 20,
      "latitude": 0.0,
      "longitude": 0.0,
      "blePin": 0,
      "manualAddContacts": false,
      "multiAcks": 2,
      "telemetryModeBase": 2,
      "telemetryModeLoc": 0,
      "telemetryModeEnv": 0,
      "advertLocationPolicy": 0,
      "lastConnected": 1_700_000_000.0,
      "lastContactSync": 0,
      "isActive": false
    ]
    let channelJSON: [String: Any] = [
      "id": UUID().uuidString,
      "radioID": radioID.uuidString,
      "index": 0,
      "name": "Public",
      "secret": Data(repeating: 0x11, count: 16).base64EncodedString(),
      "isEnabled": true,
      "unreadCount": 0,
      "unreadMentionCount": 0,
      "notificationLevel": 0,
      "isPinned": false,
      "floodScopeModeRawValue": "inherit"
    ]
    let messageJSON: [String: Any] = [
      "id": messageID.uuidString,
      "radioID": radioID.uuidString,
      "channelIndex": 0,
      "text": "Cross-platform image frame",
      "timestamp": 1_700_000_100,
      "createdAt": 1_700_000_100.0,
      "sortDate": 1_700_000_100.0,
      "direction": MessageDirection.incoming.rawValue,
      "status": 2,
      "textType": TextType.plain.rawValue,
      "pathLength": 1,
      "snr": 5.5,
      "senderNodeName": "AndroidPeer",
      "isRead": true,
      "heardRepeats": 0,
      "sendCount": 1,
      "retryAttempt": 0,
      "maxRetryAttempts": 0,
      "linkPreviewFetched": false,
      "containsSelfMention": false,
      "mentionSeen": false,
      "failureSeen": false,
      "timestampCorrected": false,
      "regionScopeMatches": [],
      "transportRawValue": 1
    ]
    let tracePathJSON: [String: Any] = [
      "id": tracePathID.uuidString,
      "radioID": radioID.uuidString,
      "name": "Ridge Hop",
      "pathBytes": Data([0xAA, 0xBB]).base64EncodedString(),
      "hashSize": 1,
      "createdDate": 1_700_000_050.0,
      "runs": [
        [
          "id": traceRunID.uuidString,
          "date": 1_700_000_060.0,
          "success": true,
          "roundTripMs": 180,
          "hopsSNR": [6.0, 2.5],
          "endSNR": -4.25
        ]
      ]
    ]
    let sessionJSON: [String: Any] = [
      "id": UUID().uuidString,
      "radioID": radioID.uuidString,
      "publicKey": sessionPublicKey.base64EncodedString(),
      "name": "Summit Room",
      "role": RemoteNodeRole.roomServer.rawValue,
      "latitude": 0.0,
      "longitude": 0.0,
      "isConnected": false,
      "permissionLevel": RoomPermissionLevel.guest.rawValue,
      "unreadCount": 0,
      "isPinned": false,
      "neighborCount": 0,
      "lastSyncTimestamp": 0
    ]

    let backupURL = try writeBackupFile(
      exportDate: Date(timeIntervalSince1970: 1_700_000_200),
      appVersion: "android-1.10.0",
      appBuild: "99",
      devices: [deviceJSON],
      channels: [channelJSON],
      messages: [messageJSON],
      remoteNodeSessions: [sessionJSON],
      savedTracePaths: [tracePathJSON]
    )
    defer { try? FileManager.default.removeItem(at: backupURL) }

    let vm = AppBackupViewModel(connectionManager: manager)
    vm.loadAndParseBackup(from: backupURL)

    try await waitUntil("Cross-platform backup preview never staged") {
      vm.backupPreview != nil || vm.errorMessage != nil
    }
    let preview = try #require(vm.backupPreview)
    #expect(vm.errorMessage == nil)
    #expect(preview.appVersion == "android-1.10.0")
    #expect(preview.manifest.deviceCount == 1)
    #expect(preview.manifest.messageCount == 1)
    #expect(preview.manifest.savedTracePathCount == 1)
    #expect(preview.manifest.roomMembershipCount == 1)
    #expect(preview.manifest.remoteAdminTargetCount == 0)

    vm.performImport()
    try await waitUntil("Cross-platform backup import never completed") {
      switch vm.importState {
      case .success, .failed, .cancelled: true
      default: false
      }
    }
    guard case .success = vm.importState else {
      Issue.record("Cross-platform import failed: \(String(describing: vm.importState))")
      return
    }

    let exported = try await manager.persistenceStore.backupService().export()
    let exportedDecompressed = try (exported.data as NSData).decompressed(using: .zlib) as Data
    let exportedRoot = try #require(
      JSONSerialization.jsonObject(with: exportedDecompressed) as? [String: Any]
    )
    let exportedMessages = try #require(exportedRoot["messages"] as? [[String: Any]])
    #expect(exportedMessages.count == 1)
    #expect(exportedMessages[0]["transportRawValue"] as? Int == 1)

    let exportedTraces = try #require(exportedRoot["savedTracePaths"] as? [[String: Any]])
    let exportedRuns = try #require(exportedTraces.first?["runs"] as? [[String: Any]])
    #expect(exportedRuns.count == 1)
    #expect(exportedRuns[0]["endSNR"] as? Double == -4.25)

    let restoredDevices = try await manager.persistenceStore.fetchDevices()
    #expect(restoredDevices.count == 1)
    #expect(restoredDevices.first?.clientRepeat == false)
    #expect(restoredDevices.first?.pathHashMode == 0)
    #expect(restoredDevices.first?.autoAddConfig == 0)
    #expect(restoredDevices.first?.autoAddMaxHops == 0)

    let restoredRadioID = try #require(restoredDevices.first?.radioID)
    let restoredSessions = try await manager.persistenceStore.fetchRoomMemberships(radioID: restoredRadioID)
    #expect(restoredSessions.count == 1)
    #expect(restoredSessions.first?.name == "Summit Room")
  }

  @Test
  func `Cancelling or superseding preview discards staged backups and removes staging SQLite files`() async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let manager = ConnectionManager(modelContainer: container)
    let host = try manager.persistenceStore.requireHost()
    let stagingDir = host.paths.stagingDirectory

    let firstURL = try writeBackupFile(appVersion: "first")
    let secondURL = try writeBackupFile(appVersion: "second")
    defer {
      try? FileManager.default.removeItem(at: firstURL)
      try? FileManager.default.removeItem(at: secondURL)
    }

    let vm = AppBackupViewModel(connectionManager: manager)
    vm.loadAndParseBackup(from: firstURL)
    try await waitUntil("First preview never staged") {
      vm.stagedBackup != nil || vm.errorMessage != nil
    }
    let firstStaged = try #require(vm.stagedBackup)
    #expect(!firstStaged.isConsumed)
    let filesDuringFirstPreview = try FileManager.default.contentsOfDirectory(atPath: stagingDir.path)
    #expect(!filesDuringFirstPreview.isEmpty)

    vm.loadAndParseBackup(from: secondURL)
    try await waitUntil("Second preview never staged") {
      vm.backupPreview?.appVersion == "second" || vm.errorMessage != nil
    }
    let secondStaged = try #require(vm.stagedBackup)
    #expect(firstStaged.isConsumed)
    #expect(!secondStaged.isConsumed)

    vm.dismissImportSheet()
    #expect(secondStaged.isConsumed)
    #expect(vm.backupPreview == nil)
    let filesAfterDismiss = try FileManager.default.contentsOfDirectory(atPath: stagingDir.path)
      .filter { $0 != ".mc1-staging.lock" }
    #expect(filesAfterDismiss.isEmpty)
  }

  @Test
  func `External CancellationError during parse resets parsing state to idle`() async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let manager = ConnectionManager(modelContainer: container)
    let host = try manager.persistenceStore.requireHost()

    let fifoURL = FileManager.default.temporaryDirectory
      .appendingPathComponent("cancel-parse-\(UUID().uuidString).mc1backup")
    #expect(Darwin.mkfifo(fifoURL.path, 0o600) == 0)
    defer { try? FileManager.default.removeItem(at: fifoURL) }

    let writerOpened = OSAllocatedUnfairLock(initialState: false)
    let releaseWriter = DispatchSemaphore(value: 0)
    let writerQueue = DispatchQueue(label: "com.mc1.tests.fifo-writer")
    writerQueue.async {
      let fd = Darwin.open(fifoURL.path, O_WRONLY)
      guard fd >= 0 else { return }
      writerOpened.withLock { $0 = true }
      var byte: UInt8 = 0x78
      _ = Darwin.write(fd, &byte, 1)
      releaseWriter.wait()
      _ = Darwin.write(fd, &byte, 1)
      _ = Darwin.close(fd)
    }
    defer { releaseWriter.signal() }

    let vm = AppBackupViewModel(connectionManager: manager)
    vm.loadAndParseBackup(from: fifoURL)
    #expect(vm.isParsing)

    try await waitUntil("FIFO reader never opened pipe") {
      writerOpened.withLock { $0 }
    }
    host.cancelBackgroundWork()
    releaseWriter.signal()

    try await waitUntil("External CancellationError left importState wedged in parsing") {
      !vm.isParsing
    }
    if case .idle = vm.importState {
    } else {
      Issue.record("Expected .idle after external CancellationError, got \(String(describing: vm.importState))")
    }
    #expect(vm.errorMessage == nil)
  }

  @Test
  func `Background task expiration during import calls cancelImport and releases assertion`() async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let manager = ConnectionManager(modelContainer: container)
    let host = try #require(manager.persistenceStore.attachedHost)
    let workToken = host.beginBackgroundWork()
    defer { workToken.finish() }
    let radioID = UUID()
    let publicKey = Data(repeating: 0x33, count: ProtocolLimits.publicKeySize)
    let backupURL = try writeBackupFile(
      contacts: [
        contactJSON(
          radioID: radioID,
          publicKey: publicKey,
          nickname: nil,
          isBlocked: false,
          unreadCount: 0
        )
      ]
    )
    defer { try? FileManager.default.removeItem(at: backupURL) }

    var beganNames: [String] = []
    var endedIDs: [UIBackgroundTaskIdentifier] = []
    var tokenCancelledAtEnd: [Bool] = []
    let runner = BackgroundTaskRunner(
      begin: { name, onExpiration in
        beganNames.append(name)
        onExpiration()
        return UIBackgroundTaskIdentifier(rawValue: 7)
      },
      end: { id in
        tokenCancelledAtEnd.append(workToken.isCancelled)
        endedIDs.append(id)
      }
    )

    let vm = AppBackupViewModel(connectionManager: manager, backgroundTaskRunner: runner)
    vm.loadAndParseBackup(from: backupURL)
    try await waitUntil("Backup preview never staged") {
      vm.stagedBackup != nil || vm.errorMessage != nil
    }

    vm.performImport()
    try await waitUntil("Import background task never released") {
      endedIDs == [UIBackgroundTaskIdentifier(rawValue: 7)]
    }
    try await waitUntil("Import never settled after expiration") {
      if case .cancelled = vm.importState { return true }
      return false
    }
    #expect(beganNames == ["CommitAppBackupImport"])
    #expect(tokenCancelledAtEnd == [true])
    #expect(vm.isCancellingImport)
    #expect(workToken.isCancelled)
    #expect(try await manager.persistenceStore.fetchContacts(radioID: radioID).isEmpty)
  }

  @Test
  func `performExport runs inside ExportAppBackup background task`() async throws {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let manager = ConnectionManager(modelContainer: container)

    var beganNames: [String] = []
    var endedIDs: [UIBackgroundTaskIdentifier] = []
    let runner = BackgroundTaskRunner(
      begin: { name, _ in
        beganNames.append(name)
        return UIBackgroundTaskIdentifier(rawValue: 11)
      },
      end: { id in
        endedIDs.append(id)
      }
    )

    let vm = AppBackupViewModel(connectionManager: manager, backgroundTaskRunner: runner)
    vm.performExport()

    try await waitUntil("Export never settled") {
      vm.pendingExport != nil || vm.errorMessage != nil
    }
    #expect(vm.errorMessage == nil)
    #expect(beganNames == ["ExportAppBackup"])
    #expect(endedIDs == [UIBackgroundTaskIdentifier(rawValue: 11)])
  }

  private func makeViewModel() throws -> AppBackupViewModel {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let manager = ConnectionManager(modelContainer: container)
    return AppBackupViewModel(connectionManager: manager)
  }

  private func makeContact(
    radioID: UUID,
    publicKey: Data,
    nickname: String?,
    isBlocked: Bool,
    unreadCount: Int
  ) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: publicKey,
      name: "Alice",
      nodeType: .chat,
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nickname,
      isBlocked: isBlocked,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: unreadCount
    )
  }

  private func contactJSON(
    radioID: UUID,
    publicKey: Data,
    nickname: String?,
    isBlocked: Bool,
    unreadCount: Int
  ) -> [String: Any] {
    var dict: [String: Any] = [
      "id": UUID().uuidString,
      "radioID": radioID.uuidString,
      "publicKey": publicKey.base64EncodedString(),
      "name": "Alice",
      "typeRawValue": ContactType.chat.rawValue,
      "flags": 0,
      "outPathLength": 0,
      "outPath": Data().base64EncodedString(),
      "lastAdvertTimestamp": 0,
      "latitude": 0.0,
      "longitude": 0.0,
      "lastModified": 0,
      "isBlocked": isBlocked,
      "isMuted": false,
      "isFavorite": false,
      "isPinned": false,
      "unreadCount": unreadCount,
      "unreadMentionCount": 0,
      "isMyNode": false
    ]
    if let nickname {
      dict["nickname"] = nickname
    }
    return dict
  }

  private func writeBackupFile(
    exportDate: Date = .now,
    appVersion: String = "test",
    appBuild: String = "1",
    devices: [[String: Any]] = [],
    contacts: [[String: Any]] = [],
    channels: [[String: Any]] = [],
    messages: [[String: Any]] = [],
    remoteNodeSessions: [[String: Any]] = [],
    savedTracePaths: [[String: Any]] = []
  ) throws -> URL {
    let payload: [String: Any] = [
      "version": 2,
      "exportDate": exportDate.timeIntervalSince1970,
      "appVersion": appVersion,
      "appBuild": appBuild,
      "manifest": [
        "deviceCount": devices.count,
        "contactCount": contacts.count,
        "channelCount": channels.count,
        "messageCount": messages.count,
        "messageRepeatCount": 0,
        "reactionCount": 0,
        "roomMessageCount": 0,
        "remoteNodeSessionCount": remoteNodeSessions.count,
        "savedTracePathCount": savedTracePaths.count,
        "blockedChannelSenderCount": 0,
        "nodeStatusSnapshotCount": 0,
        "discoveredNodeCount": 0
      ],
      "devices": devices,
      "contacts": contacts,
      "channels": channels,
      "messages": messages,
      "messageRepeats": [],
      "reactions": [],
      "roomMessages": [],
      "remoteNodeSessions": remoteNodeSessions,
      "savedTracePaths": savedTracePaths,
      "blockedChannelSenders": [],
      "nodeStatusSnapshots": [],
      "discoveredNodes": []
    ]
    let jsonData = try JSONSerialization.data(withJSONObject: payload, options: [.sortedKeys])
    let compressed = try (jsonData as NSData).compressed(using: .zlib) as Data
    let url = FileManager.default.temporaryDirectory
      .appendingPathComponent("test-backup-\(UUID().uuidString).mc1backup")
    try compressed.write(to: url, options: .atomic)
    return url
  }
}
