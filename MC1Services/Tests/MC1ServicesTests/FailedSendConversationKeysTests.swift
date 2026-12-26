import Foundation
@testable import MC1Services
import Testing

@Suite("Failed-send conversation keys")
struct FailedSendConversationKeysTests {
  @Test
  func `outgoing failed DM includes the contact id`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [.init(radioID: radioID, contactID: contactID, status: .failed)]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs == [contactID])
    #expect(keys.channelIDs.isEmpty)
    #expect(keys.roomSessionIDs.isEmpty)
  }

  @Test
  func `incoming sent retrying pending sending and other radio DMs are absent`() async throws {
    let radioID = UUID()
    let otherRadioID = UUID()
    let incomingID = UUID()
    let sentID = UUID()
    let retryingID = UUID()
    let pendingID = UUID()
    let sendingID = UUID()
    let otherRadioContactID = UUID()

    let (runtime, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: radioID, publicKey: Data(repeating: 0x11, count: 32)),
        .init(radioID: otherRadioID, publicKey: Data(repeating: 0x12, count: 32), isActive: false)
      ],
      contacts: [
        .init(id: incomingID, radioID: radioID, publicKey: Data(repeating: 0x21, count: 32)),
        .init(id: sentID, radioID: radioID, publicKey: Data(repeating: 0x22, count: 32)),
        .init(id: retryingID, radioID: radioID, publicKey: Data(repeating: 0x23, count: 32)),
        .init(id: pendingID, radioID: radioID, publicKey: Data(repeating: 0x24, count: 32)),
        .init(id: sendingID, radioID: radioID, publicKey: Data(repeating: 0x25, count: 32)),
        .init(id: otherRadioContactID, radioID: otherRadioID, publicKey: Data(repeating: 0x26, count: 32))
      ],
      messages: [
        .init(radioID: radioID, contactID: incomingID, direction: .incoming, status: .failed),
        .init(radioID: radioID, contactID: sentID, status: .sent),
        .init(radioID: radioID, contactID: retryingID, status: .retrying),
        .init(radioID: radioID, contactID: pendingID, status: .pending),
        .init(radioID: radioID, contactID: sendingID, status: .sending),
        .init(radioID: otherRadioID, contactID: otherRadioContactID, status: .failed)
      ]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs.isEmpty)
    #expect(keys.channelIDs.isEmpty)
    #expect(keys.roomSessionIDs.isEmpty)
  }

  @Test
  func `outgoing failed channel message includes that channel id`() async throws {
    let radioID = UUID()
    let channelID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      channels: [.init(id: channelID, radioID: radioID, index: 3)],
      messages: [.init(radioID: radioID, channelIndex: 3, status: .failed)]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.channelIDs == [channelID])
    #expect(keys.contactIDs.isEmpty)
    #expect(keys.roomSessionIDs.isEmpty)
  }

  @Test
  func `failed channel on another radio with the same index is absent`() async throws {
    let radioA = UUID()
    let radioB = UUID()
    let channelA = UUID()
    let channelB = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: radioA, publicKey: Data(repeating: 0x11, count: 32)),
        .init(radioID: radioB, publicKey: Data(repeating: 0x12, count: 32), isActive: false)
      ],
      channels: [
        .init(id: channelA, radioID: radioA, index: 0),
        .init(id: channelB, radioID: radioB, index: 0)
      ],
      messages: [.init(radioID: radioA, channelIndex: 0, status: .failed)]
    )
    defer { runtime.shutdown() }

    let keysA = try await store.fetchFailedSendConversationKeys(radioID: radioA)
    let keysB = try await store.fetchFailedSendConversationKeys(radioID: radioB)

    #expect(keysA.channelIDs == [channelA])
    #expect(!keysA.channelIDs.contains(channelB))
    #expect(keysB.channelIDs.isEmpty)
  }

  @Test
  func `failed channel message with no Channel row yields no channel id`() async throws {
    let radioID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      messages: [.init(radioID: radioID, channelIndex: 3, status: .failed)]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.channelIDs.isEmpty)
  }

  @Test
  func `failed self room message includes that session and excludes other radios`() async throws {
    let radioID = UUID()
    let otherRadioID = UUID()
    let sessionID = UUID()
    let otherSessionID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: radioID, publicKey: Data(repeating: 0x11, count: 32)),
        .init(radioID: otherRadioID, publicKey: Data(repeating: 0x12, count: 32), isActive: false)
      ],
      remoteNodeSessions: [
        .init(id: sessionID, radioID: radioID, publicKey: Data(repeating: 0xCC, count: 32)),
        .init(id: otherSessionID, radioID: otherRadioID, publicKey: Data(repeating: 0xDD, count: 32))
      ],
      roomMessages: [
        .init(sessionID: sessionID, text: "failed self send", isFromSelf: true, status: .failed),
        .init(sessionID: otherSessionID, text: "other radio failed self send", isFromSelf: true, status: .failed),
        .init(sessionID: sessionID, text: "incoming failed", isFromSelf: false, status: .failed),
        .init(sessionID: sessionID, text: "self sent", isFromSelf: true, status: .sent)
      ]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)
    let otherKeys = try await store.fetchFailedSendConversationKeys(radioID: otherRadioID)

    #expect(keys.roomSessionIDs == [sessionID])
    #expect(!keys.roomSessionIDs.contains(otherSessionID))
    #expect(otherKeys.roomSessionIDs == [otherSessionID])
    #expect(!otherKeys.roomSessionIDs.contains(sessionID))
  }

  @Test
  func `outgoing failed reaction is included`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [.init(radioID: radioID, contactID: contactID, text: "👍", status: .failed)]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs == [contactID])
  }

  @Test
  func `multiple failed DMs for one contact collapse to one id`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [
        .init(radioID: radioID, contactID: contactID, text: "one", status: .failed),
        .init(radioID: radioID, contactID: contactID, text: "two", status: .failed)
      ]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs == [contactID])
  }

  @Test
  func `empty store returns empty keys`() async throws {
    let (runtime, store) = try TestRustSeed.open()
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: UUID())

    #expect(keys == .empty)
  }

  @Test
  func `seen outgoing failed DM is absent`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [.init(radioID: radioID, contactID: contactID, status: .failed, failureSeen: true)]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs.isEmpty)
  }

  @Test
  func `markFailedSendsSeen drops only that contact`() async throws {
    let radioID = UUID()
    let seenID = UUID()
    let otherID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [
        .init(id: seenID, radioID: radioID, publicKey: Data(repeating: 0x21, count: 32)),
        .init(id: otherID, radioID: radioID, publicKey: Data(repeating: 0x22, count: 32))
      ],
      messages: [
        .init(radioID: radioID, contactID: seenID, status: .failed),
        .init(radioID: radioID, contactID: otherID, status: .failed)
      ]
    )
    defer { runtime.shutdown() }

    try await store.markFailedSendsSeen(contactID: seenID)
    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs == [otherID])
  }

  @Test
  func `markFailedSendsSeen drops only that channel index on that radio`() async throws {
    let radioA = UUID()
    let radioB = UUID()
    let channelA0 = UUID()
    let channelA1 = UUID()
    let channelB0 = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: radioA, publicKey: Data(repeating: 0x11, count: 32)),
        .init(radioID: radioB, publicKey: Data(repeating: 0x12, count: 32), isActive: false)
      ],
      channels: [
        .init(id: channelA0, radioID: radioA, index: 0, name: "A0"),
        .init(id: channelA1, radioID: radioA, index: 1, name: "A1"),
        .init(id: channelB0, radioID: radioB, index: 0, name: "B0")
      ],
      messages: [
        .init(radioID: radioA, channelIndex: 0, status: .failed),
        .init(radioID: radioA, channelIndex: 1, status: .failed),
        .init(radioID: radioB, channelIndex: 0, status: .failed)
      ]
    )
    defer { runtime.shutdown() }

    try await store.markFailedSendsSeen(radioID: radioA, channelIndex: 0)
    let keysA = try await store.fetchFailedSendConversationKeys(radioID: radioA)
    let keysB = try await store.fetchFailedSendConversationKeys(radioID: radioB)

    #expect(keysA.channelIDs == [channelA1])
    #expect(keysB.channelIDs == [channelB0])
  }

  @Test
  func `markFailedSendsSeen drops only that room session`() async throws {
    let radioID = UUID()
    let seenID = UUID()
    let otherID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      remoteNodeSessions: [
        .init(id: seenID, radioID: radioID, publicKey: Data(repeating: 0xCC, count: 32), name: "Seen"),
        .init(id: otherID, radioID: radioID, publicKey: Data(repeating: 0xDD, count: 32), name: "OtherRoom")
      ],
      roomMessages: [
        .init(sessionID: seenID, isFromSelf: true, status: .failed),
        .init(sessionID: otherID, isFromSelf: true, status: .failed)
      ]
    )
    defer { runtime.shutdown() }

    try await store.markFailedSendsSeen(roomSessionID: seenID)
    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.roomSessionIDs == [otherID])
  }

  @Test
  func `transition to failed from sent clears failureSeen`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let messageID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [
        .init(id: messageID, radioID: radioID, contactID: contactID, status: .sent, failureSeen: true)
      ]
    )
    defer { runtime.shutdown() }

    _ = try await store.markMessageFailedUnlessDelivered(id: messageID)
    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs == [contactID])
  }

  @Test
  func `idempotent failed write does not clear failureSeen`() async throws {
    let radioID = UUID()
    let contactID = UUID()
    let messageID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: radioID)],
      contacts: [.init(id: contactID, radioID: radioID)],
      messages: [
        .init(id: messageID, radioID: radioID, contactID: contactID, status: .failed)
      ]
    )
    defer { runtime.shutdown() }
    try await store.markFailedSendsSeen(contactID: contactID)

    _ = try await store.markMessageFailedUnlessDelivered(id: messageID)
    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs.isEmpty)
  }
}
