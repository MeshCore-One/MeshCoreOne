import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Failed-send conversation keys")
struct FailedSendConversationKeysTests {
  @Test
  func `outgoing failed DM includes the contact id`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let contactPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactPK)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [.init(id: UUID(), radioID: rawRadioID, publicKey: contactPK)],
      messages: [.init(radioID: rawRadioID, contactID: contactID, status: .dmOutgoing(.failed))]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs == [contactID])
    #expect(keys.channelIDs.isEmpty)
    #expect(keys.roomMembershipIDs.isEmpty)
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
        .init(radioID: radioID, contactID: incomingID, direction: .incoming, status: .received),
        .init(radioID: radioID, contactID: sentID, status: .dmOutgoing(.sent)),
        .init(radioID: radioID, contactID: retryingID, status: .dmOutgoing(.pending)),
        .init(radioID: radioID, contactID: pendingID, status: .dmOutgoing(.pending)),
        .init(radioID: radioID, contactID: sendingID, status: .dmOutgoing(.pending)),
        .init(radioID: otherRadioID, contactID: otherRadioContactID, status: .dmOutgoing(.failed))
      ]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs.isEmpty)
    #expect(keys.channelIDs.isEmpty)
    #expect(keys.roomMembershipIDs.isEmpty)
  }

  @Test
  func `outgoing failed channel message includes that channel id`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let chSecret = Data(repeating: 0x33, count: 16)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let channelID = try TestRustSeed.canonicalChannelID(radioID: radioID, slotIndex: 3, name: "Channel", secret: chSecret)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      channels: [.init(id: UUID(), radioID: rawRadioID, index: 3, secret: chSecret)],
      messages: [.init(radioID: rawRadioID, channelIndex: 3, status: .channelOutgoing(.failed))]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.channelIDs == [channelID])
    #expect(keys.contactIDs.isEmpty)
    #expect(keys.roomMembershipIDs.isEmpty)
  }

  @Test
  func `failed channel on another radio with the same index is absent`() async throws {
    let rawRadioA = UUID()
    let rawRadioB = UUID()
    let pkA = Data(repeating: 0x11, count: 32)
    let pkB = Data(repeating: 0x12, count: 32)
    let chSecret = Data(repeating: 0x33, count: 16)
    let radioA = try TestRustSeed.canonicalRadioID(publicKey: pkA, legacyRadioID: rawRadioA)
    let radioB = try TestRustSeed.canonicalRadioID(publicKey: pkB, legacyRadioID: rawRadioB)
    let channelA = try TestRustSeed.canonicalChannelID(radioID: radioA, slotIndex: 0, name: "Channel", secret: chSecret)
    let channelB = try TestRustSeed.canonicalChannelID(radioID: radioB, slotIndex: 0, name: "Channel", secret: chSecret)
    let (runtime, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: rawRadioA, publicKey: pkA),
        .init(radioID: rawRadioB, publicKey: pkB, isActive: false)
      ],
      channels: [
        .init(id: UUID(), radioID: rawRadioA, index: 0, secret: chSecret),
        .init(id: UUID(), radioID: rawRadioB, index: 0, secret: chSecret)
      ],
      messages: [.init(radioID: rawRadioA, channelIndex: 0, status: .channelOutgoing(.failed))]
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
      messages: [.init(radioID: radioID, channelIndex: 3, status: .channelOutgoing(.failed))]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.channelIDs.isEmpty)
  }

  @Test
  func `failed self room message includes that session and excludes other radios`() async throws {
    let rawRadioID = UUID()
    let rawOtherRadioID = UUID()
    let pkA = Data(repeating: 0x11, count: 32)
    let pkB = Data(repeating: 0x12, count: 32)
    let roomPK = Data(repeating: 0xCC, count: 32)
    let otherRoomPK = Data(repeating: 0xDD, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: pkA, legacyRadioID: rawRadioID)
    let otherRadioID = try TestRustSeed.canonicalRadioID(publicKey: pkB, legacyRadioID: rawOtherRadioID)
    let sessionID = TestRustSeed.canonicalRoomID(radioID: radioID, publicKey: roomPK)
    let otherSessionID = TestRustSeed.canonicalRoomID(radioID: otherRadioID, publicKey: otherRoomPK)
    let (runtime, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: rawRadioID, publicKey: pkA),
        .init(radioID: rawOtherRadioID, publicKey: pkB, isActive: false)
      ],
      remoteNodeSessions: [
        .init(id: sessionID, radioID: rawRadioID, publicKey: roomPK),
        .init(id: otherSessionID, radioID: rawOtherRadioID, publicKey: otherRoomPK)
      ],
      roomMessages: [
        .init(sessionID: sessionID, text: "failed self send", isFromSelf: true, status: .outgoing(.failed)),
        .init(sessionID: otherSessionID, text: "other radio failed self send", isFromSelf: true, status: .outgoing(.failed)),
        .init(sessionID: sessionID, text: "incoming failed", isFromSelf: false, status: .received),
        .init(sessionID: sessionID, text: "self sent", isFromSelf: true, status: .outgoing(.sent))
      ]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)
    let otherKeys = try await store.fetchFailedSendConversationKeys(radioID: otherRadioID)

    #expect(keys.roomMembershipIDs == [sessionID])
    #expect(!keys.roomMembershipIDs.contains(otherSessionID))
    #expect(otherKeys.roomMembershipIDs == [otherSessionID])
    #expect(!otherKeys.roomMembershipIDs.contains(sessionID))
  }

  @Test
  func `outgoing failed reaction is included`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let contactPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactPK)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [.init(id: UUID(), radioID: rawRadioID, publicKey: contactPK)],
      messages: [.init(radioID: rawRadioID, contactID: contactID, text: "👍", status: .dmOutgoing(.failed))]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs == [contactID])
  }

  @Test
  func `multiple failed DMs for one contact collapse to one id`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let contactPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactPK)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [.init(id: UUID(), radioID: rawRadioID, publicKey: contactPK)],
      messages: [
        .init(radioID: rawRadioID, contactID: contactID, text: "one", status: .dmOutgoing(.failed)),
        .init(radioID: rawRadioID, contactID: contactID, text: "two", status: .dmOutgoing(.failed))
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
      messages: [.init(radioID: radioID, contactID: contactID, status: .dmOutgoing(.failed), failureSeen: true)]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs.isEmpty)
  }

  @Test
  func `markFailedSendsSeen drops only that contact`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let seenPK = Data(repeating: 0x21, count: 32)
    let otherPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let seenID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: seenPK)
    let otherID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: otherPK)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [
        .init(id: UUID(), radioID: rawRadioID, publicKey: seenPK),
        .init(id: UUID(), radioID: rawRadioID, publicKey: otherPK)
      ],
      messages: [
        .init(radioID: rawRadioID, contactID: seenID, status: .dmOutgoing(.failed)),
        .init(radioID: rawRadioID, contactID: otherID, status: .dmOutgoing(.failed))
      ]
    )
    defer { runtime.shutdown() }

    try await store.markFailedSendsSeen(contactID: seenID)
    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.contactIDs == [otherID])
  }

  @Test
  func `markFailedSendsSeen drops only that channel index on that radio`() async throws {
    let rawRadioA = UUID()
    let rawRadioB = UUID()
    let pkA = Data(repeating: 0x11, count: 32)
    let pkB = Data(repeating: 0x12, count: 32)
    let sA0 = Data(repeating: 0x31, count: 16)
    let sA1 = Data(repeating: 0x32, count: 16)
    let sB0 = Data(repeating: 0x33, count: 16)
    let radioA = try TestRustSeed.canonicalRadioID(publicKey: pkA, legacyRadioID: rawRadioA)
    let radioB = try TestRustSeed.canonicalRadioID(publicKey: pkB, legacyRadioID: rawRadioB)
    let channelA0 = try TestRustSeed.canonicalChannelID(radioID: radioA, slotIndex: 0, name: "A0", secret: sA0)
    let channelA1 = try TestRustSeed.canonicalChannelID(radioID: radioA, slotIndex: 1, name: "A1", secret: sA1)
    let channelB0 = try TestRustSeed.canonicalChannelID(radioID: radioB, slotIndex: 0, name: "B0", secret: sB0)
    let (runtime, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: rawRadioA, publicKey: pkA),
        .init(radioID: rawRadioB, publicKey: pkB, isActive: false)
      ],
      channels: [
        .init(id: UUID(), radioID: rawRadioA, index: 0, name: "A0", secret: sA0),
        .init(id: UUID(), radioID: rawRadioA, index: 1, name: "A1", secret: sA1),
        .init(id: UUID(), radioID: rawRadioB, index: 0, name: "B0", secret: sB0)
      ],
      messages: [
        .init(radioID: rawRadioA, channelIndex: 0, status: .channelOutgoing(.failed)),
        .init(radioID: rawRadioA, channelIndex: 1, status: .channelOutgoing(.failed)),
        .init(radioID: rawRadioB, channelIndex: 0, status: .channelOutgoing(.failed))
      ]
    )
    defer { runtime.shutdown() }

    try await store.markFailedSendsSeen(radioID: radioA, channelID: channelA0)
    let keysA = try await store.fetchFailedSendConversationKeys(radioID: radioA)
    let keysB = try await store.fetchFailedSendConversationKeys(radioID: radioB)

    #expect(keysA.channelIDs == [channelA1])
    #expect(keysB.channelIDs == [channelB0])
  }

  @Test
  func `markFailedSendsSeen drops only that room session`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let seenPK = Data(repeating: 0xCC, count: 32)
    let otherPK = Data(repeating: 0xDD, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let seenID = TestRustSeed.canonicalRoomID(radioID: radioID, publicKey: seenPK)
    let otherID = TestRustSeed.canonicalRoomID(radioID: radioID, publicKey: otherPK)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      remoteNodeSessions: [
        .init(id: seenID, radioID: rawRadioID, publicKey: seenPK, name: "Seen"),
        .init(id: otherID, radioID: rawRadioID, publicKey: otherPK, name: "OtherRoom")
      ],
      roomMessages: [
        .init(sessionID: seenID, isFromSelf: true, status: .outgoing(.failed)),
        .init(sessionID: otherID, isFromSelf: true, status: .outgoing(.failed))
      ]
    )
    defer { runtime.shutdown() }

    try await store.markFailedSendsSeen(roomMembershipID: seenID)
    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.roomMembershipIDs == [otherID])
  }

  @Test
  func `unseen failed DM summary is zero and nil when no failed DMs exist`() async throws {
    let rawRadioID = UUID()
    let rawOtherRadioID = UUID()
    let pkA = Data(repeating: 0x11, count: 32)
    let pkB = Data(repeating: 0x12, count: 32)
    let contactPK = Data(repeating: 0x21, count: 32)
    let otherContactPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: pkA, legacyRadioID: rawRadioID)
    let otherRadioID = try TestRustSeed.canonicalRadioID(publicKey: pkB, legacyRadioID: rawOtherRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactPK)
    let otherContactID = try TestRustSeed.canonicalContactID(radioID: otherRadioID, publicKey: otherContactPK)
    let channelID = UUID()
    let (runtime, store) = try TestRustSeed.open(
      devices: [
        .init(radioID: rawRadioID, publicKey: pkA),
        .init(radioID: rawOtherRadioID, publicKey: pkB, isActive: false)
      ],
      contacts: [
        .init(id: UUID(), radioID: rawRadioID, publicKey: contactPK),
        .init(id: UUID(), radioID: rawOtherRadioID, publicKey: otherContactPK)
      ],
      channels: [.init(id: channelID, radioID: rawRadioID, index: 1)],
      messages: [
        .init(radioID: rawRadioID, contactID: contactID, direction: .incoming, status: .received, heardRepeats: 3),
        .init(radioID: rawRadioID, contactID: contactID, status: .dmOutgoing(.pending), heardRepeats: 2),
        .init(radioID: rawRadioID, contactID: contactID, status: .dmOutgoing(.pending), heardRepeats: 2),
        .init(radioID: rawRadioID, contactID: contactID, status: .dmOutgoing(.pending), heardRepeats: 1),
        .init(radioID: rawRadioID, channelIndex: 1, status: .channelOutgoing(.failed), heardRepeats: 4),
        .init(radioID: rawOtherRadioID, contactID: otherContactID, status: .dmOutgoing(.failed), heardRepeats: 5)
      ]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)
    let otherKeys = try await store.fetchFailedSendConversationKeys(radioID: otherRadioID)

    #expect(keys.channelIDs.count == 1)
    #expect(otherKeys.unseenFailedDMCount == 1)
    #expect(keys.unseenFailedDMCount == 0)
    #expect(keys.newestFailedDMRepeatsHeard == 0)
    #expect(keys.newestFailedDMContactID == nil)
  }

  @Test
  func `unseen failed DM summary counts all unseen failed DMs and reports newest repeats and contact`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let olderPK = Data(repeating: 0x21, count: 32)
    let newestPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let olderContactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: olderPK)
    let newestContactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: newestPK)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [
        .init(id: UUID(), radioID: rawRadioID, publicKey: olderPK),
        .init(id: UUID(), radioID: rawRadioID, publicKey: newestPK)
      ],
      messages: [
        .init(
          radioID: rawRadioID,
          contactID: olderContactID,
          text: "first",
          timestamp: 1_700_000_100,
          status: .dmOutgoing(.failed),
          heardRepeats: 1
        ),
        .init(
          radioID: rawRadioID,
          contactID: olderContactID,
          text: "second",
          timestamp: 1_700_000_200,
          status: .dmOutgoing(.failed),
          heardRepeats: 0
        ),
        .init(
          radioID: rawRadioID,
          contactID: newestContactID,
          text: "newest",
          timestamp: 1_700_000_300,
          status: .dmOutgoing(.failed),
          heardRepeats: 4
        )
      ]
    )
    defer { runtime.shutdown() }

    let keys = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(keys.unseenFailedDMCount == 3)
    #expect(keys.newestFailedDMRepeatsHeard == 4)
    #expect(keys.newestFailedDMContactID == newestContactID)
  }

  @Test
  func `markFailedSendsSeen clears unseen failed DM summary`() async throws {
    let rawRadioID = UUID()
    let radioPK = Data(repeating: 0x11, count: 32)
    let contactPK = Data(repeating: 0x22, count: 32)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: radioPK, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactPK)
    let (runtime, store) = try TestRustSeed.open(
      devices: [.init(radioID: rawRadioID, publicKey: radioPK)],
      contacts: [.init(id: UUID(), radioID: rawRadioID, publicKey: contactPK)],
      messages: [
        .init(
          radioID: rawRadioID,
          contactID: contactID,
          timestamp: 1_700_000_100,
          status: .dmOutgoing(.failed),
          heardRepeats: 2
        )
      ]
    )
    defer { runtime.shutdown() }

    let before = try await store.fetchFailedSendConversationKeys(radioID: radioID)
    #expect(before.unseenFailedDMCount == 1)
    #expect(before.newestFailedDMRepeatsHeard == 2)
    #expect(before.newestFailedDMContactID == contactID)

    try await store.markFailedSendsSeen(contactID: contactID)
    let after = try await store.fetchFailedSendConversationKeys(radioID: radioID)

    #expect(after.unseenFailedDMCount == 0)
    #expect(after.newestFailedDMRepeatsHeard == 0)
    #expect(after.newestFailedDMContactID == nil)
  }
}
