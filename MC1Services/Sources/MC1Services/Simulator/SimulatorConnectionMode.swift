import Foundation
import OSLog

/// Connection mode for simulator and demo mode on device.
/// Provides mock data and simulated connections without requiring real hardware.
@MainActor
final class SimulatorConnectionMode {
  private let logger = PersistentLogger(subsystem: "com.mc1", category: "SimulatorConnectionMode")

  /// Whether simulator is "connected"
  private(set) var isConnected = false

  /// The simulated device
  var device: DeviceDTO? {
    isConnected ? MockDataProvider.simulatorDevice : nil
  }

  init() {}

  /// Simulates connecting to the simulator device
  func connect() async {
    logger.info("Simulator: connecting to mock device")
    try? await Task.sleep(for: .milliseconds(200)) // Brief delay
    isConnected = true
    logger.info("Simulator: connected")
  }

  /// Simulates disconnecting
  func disconnect() async {
    logger.info("Simulator: disconnecting")
    isConnected = false
  }

  /// Seeds the Rust runtime database via `.mc1backup` staging and commit.
  /// Assigns deterministic `deduplicationKey` values so re-seeding across
  /// different timestamps stays idempotent without duplicating incoming rows.
  @discardableResult
  func seedRuntime(_ host: RustRuntimeHost, now: Date = .now) async throws -> ImportResult {
    let dataStore = RustDataStore(host: host)
    let backupService = RustBackupService(host: host)
    let includeSnapshots = try await dataStore.fetchLatestNodeStatusSnapshot(
      nodePublicKey: MockDataProvider.locationHistoryNodePublicKey
    ) == nil

    let envelope = buildDemoBackupEnvelope(exportDate: now, includeSnapshots: includeSnapshots)
    let encoder = JSONEncoder()
    encoder.dateEncodingStrategy = .secondsSince1970
    encoder.outputFormatting = .sortedKeys
    let jsonData = try encoder.encode(envelope)
    let compressed = try (jsonData as NSData).compressed(using: .zlib) as Data
    let staged = try await backupService.stageImport(data: compressed)
    let (result, _) = try await backupService.commitImport(staged)

    for seed in MockDataProvider.linkPreviewSeeds {
      try await dataStore.saveLinkPreview(
        LinkPreviewDataDTO(
          url: seed.url,
          title: seed.title,
          imageData: seed.imageData,
          fetchedAt: now
        )
      )
    }

    logger.info(
      "Simulator: seeded Rust runtime via .mc1backup " +
        "(\(result.totalInserted) inserted, \(result.totalSkipped) skipped)"
    )
    return result
  }

  private func buildDemoBackupEnvelope(exportDate: Date, includeSnapshots: Bool) -> AppBackupEnvelope {
    let contacts = MockDataProvider.contacts
    let channels = MockDataProvider.channels
    var messages: [MessageDTO] = []
    for contact in contacts {
      messages.append(contentsOf: MockDataProvider.messages(for: contact.id))
    }
    for channel in channels {
      messages.append(contentsOf: MockDataProvider.channelMessages(for: channel.index))
    }

    let previewByMessageID = Dictionary(
      uniqueKeysWithValues: MockDataProvider.linkPreviewSeeds.map { ($0.messageID, $0) }
    )
    let summaryByMessageID = Dictionary(
      uniqueKeysWithValues: MockDataProvider.reactedMessages.map { ($0.messageID, $0.summary) }
    )
    for index in messages.indices {
      let id = messages[index].id
      if messages[index].direction == .incoming, messages[index].deduplicationKey == nil {
        messages[index].deduplicationKey = "demo:\(id.uuidString)"
      }
      if let preview = previewByMessageID[id] {
        messages[index].linkPreviewURL = preview.url
        messages[index].linkPreviewTitle = preview.title
        messages[index].linkPreviewImageData = preview.imageData
        messages[index].linkPreviewFetched = true
      }
      if let summary = summaryByMessageID[id] {
        messages[index].reactionSummary = summary
      }
    }

    let messageRepeats = MockDataProvider.messagesWithRepeats.flatMap {
      MockDataProvider.messageRepeats(for: $0)
    }
    let reactions = MockDataProvider.reactedMessages.flatMap {
      MockDataProvider.reactions(for: $0.messageID)
    }
    let snapshots = includeSnapshots ? MockDataProvider.nodeStatusSnapshots : []

    var envelope = AppBackupEnvelope(
      version: AppBackupEnvelope.currentVersion,
      exportDate: exportDate,
      appVersion: Bundle.main.appVersion,
      appBuild: Bundle.main.appBuild,
      devices: [MockDataProvider.simulatorDevice],
      contacts: contacts,
      channels: channels,
      messages: messages,
      messageRepeats: messageRepeats,
      reactions: reactions,
      nodeStatusSnapshots: snapshots
    )
    envelope.manifest = BackupManifest(from: envelope)
    return envelope
  }
}
