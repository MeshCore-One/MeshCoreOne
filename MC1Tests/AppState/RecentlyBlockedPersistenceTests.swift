import Foundation
@testable import MC1Services
import Testing

@Suite("Recently Blocked persistence")
struct RecentlyBlockedPersistenceTests {
  @Test
  func `retained drops are capped across radios and survive host reopen without leaking into backups`() async throws {
    let directory = FileManager.default.temporaryDirectory
      .appendingPathComponent("mc1-recently-blocked-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: directory) }

    let radios = [UUID(), UUID()]
    let limit = PersistenceStore.recentlyBlockedRetentionLimit
    let drops = try (0...limit).map { index in
      try makeDrop(index: index, radioID: radios[index % radios.count])
    }

    do {
      let container = try TestRustContainer(rootDirectory: directory)
      defer { container.shutdown(removeDirectory: false) }
      let store = PersistenceStore(modelContainer: container)
      for (idx, radioID) in radios.enumerated() {
        try await store.saveDevice(DeviceDTO.testFixture(
          radioID: radioID,
          publicKey: Data(repeating: UInt8(0x10 + idx), count: ProtocolLimits.publicKeySize),
          nodeName: "Radio-\(idx)",
          isActive: idx == 0
        ))
      }
      for drop in drops {
        try await store.recordRecentlyBlockedMessage(drop)
      }
      let committed = try await store.recentlyBlockedMessages()
      #expect(committed == Array(drops[1...limit].reversed()))
    }

    do {
      let container = try TestRustContainer(rootDirectory: directory)
      defer { container.shutdown(removeDirectory: false) }
      let store = PersistenceStore(modelContainer: container)
      #expect(try await store.recentlyBlockedMessages() == Array(drops[1...limit].reversed()))
      let exported = try await RustBackupService(host: container.host).export()
      let envelope = try parseBackup(data: exported.data)
      #expect(envelope.messages.isEmpty)
      #expect(envelope.roomMessages.isEmpty)
      let encoded = try JSONEncoder().encode(envelope)
      #expect(!String(decoding: encoded, as: UTF8.self).contains("Archive-only body"))
    }
  }

  private func makeDrop(index: Int, radioID: UUID) throws -> RecentlyBlockedMessageDTO {
    let body = "Archive-only body \(index)"
    var preference = TextRulesPreference()
    preference.append(.init(phrase: "archive-only", lookIn: .message, match: .contains))
    return try RecentlyBlockedMessageDTO(
      identity: .init(
        radioID: radioID,
        conversationID: nil,
        senderPrefix: nil,
        senderTimestamp: UInt32(index + 1),
        textType: 0,
        wireText: Data(body.utf8)
      ),
      arrivedAt: Date(timeIntervalSince1970: TimeInterval(1_700_000_000 + index)),
      body: body,
      sender: nil,
      conversationName: nil,
      radioName: "Radio",
      match: #require(preference.firstMatch(body: body, sender: nil))
    )
  }
}
