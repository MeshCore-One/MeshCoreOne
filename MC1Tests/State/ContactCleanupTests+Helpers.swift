import Foundation
@testable import MC1Services
@testable import MC1TestSupport
import Testing

extension ContactCleanupTests {
  @MainActor
  final class Environment {
    let container: TestRustContainer
    let manager: ConnectionManager
    let services: ServiceContainer
    let radio: TestRadioTransport
    let radioID: UUID
    let contactIDs: [UUID]
    private(set) var contactsChangedCount = 0
    private(set) var conversationsChangedCount = 0
    private var eventTask: Task<Void, Never>?

    init(
      container: TestRustContainer,
      manager: ConnectionManager,
      services: ServiceContainer,
      radio: TestRadioTransport,
      radioID: UUID,
      contactIDs: [UUID]
    ) {
      self.container = container
      self.manager = manager
      self.services = services
      self.radio = radio
      self.radioID = radioID
      self.contactIDs = contactIDs
      let events = services.syncCoordinator.dataEvents()
      eventTask = Task { @MainActor [weak self] in
        for await event in events {
          guard let self, !Task.isCancelled else { return }
          switch event {
          case .contactsChanged:
            self.contactsChangedCount += 1
          case .conversationsChanged:
            self.conversationsChangedCount += 1
          default:
            break
          }
        }
      }
    }

    func stop() {
      eventTask?.cancel()
      eventTask = nil
      manager.stopReconnectionWatchdog()
      let radio = radio
      let manager = manager
      let container = container
      Task { @MainActor in
        await radio.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        container.shutdown()
      }
    }
  }

  func makeEnvironment() async throws -> Environment {
    let container = try PersistenceStore.createContainer(inMemory: true)
    let selfKey = Data(repeating: 1, count: ProtocolLimits.publicKeySize)
    let radioID = UUID()
    let deviceID = UUID()
    let radio = TestRadioTransport(publicKey: selfKey)
    let picker = MockAccessorySetupKitService(requiresActiveSession: false)
    picker.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: picker
    )
    let store = manager.persistenceStore
    try await store.saveDevice(
      DeviceDTO.testFixture(
        radioID: radioID,
        publicKey: selfKey,
        nodeName: "TestRadio",
        connectionMethods: [.bluetooth(peripheralUUID: deviceID, displayName: "TestRadio")]
      )
    )
    var ids: [UUID] = []
    for byte: UInt8 in [2, 3, 4] {
      let contactFrame = ContactFrame(
        publicKey: Data(repeating: byte, count: ProtocolLimits.publicKeySize),
        type: .chat, flags: 0, outPathLength: 0, outPath: Data(),
        name: "Contact \(byte)", lastAdvertTimestamp: 0,
        latitude: 0, longitude: 0, lastModified: 0
      )
      let saved = try await store.saveContact(radioID: radioID, from: contactFrame)
      ids.append(saved.id)
      await radio.setContact(MeshContact(
        id: saved.id.uuidString,
        publicKey: contactFrame.publicKey,
        type: contactFrame.type,
        flags: ContactFlags(rawValue: contactFrame.flags),
        outPathLength: contactFrame.outPathLength,
        outPath: contactFrame.outPath,
        advertisedName: contactFrame.name,
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
      try await store.saveMessage(MessageDTO(
        id: UUID(),
        radioID: radioID,
        contactID: saved.id,
        channelID: nil,
        text: "History",
        timestamp: 0,
        createdAt: Date(timeIntervalSince1970: 0),
        direction: .incoming,
        status: .delivered,
        textType: .plain,
        ackCode: nil,
        pathLength: 0,
        snr: nil,
        senderKeyPrefix: nil,
        senderNodeName: nil,
        isRead: true,
        replyToID: nil,
        roundTripTime: nil,
        heardRepeats: 0,
        retryAttempt: 0,
        maxRetryAttempts: 0
      ))
    }
    _ = try await manager.connect(to: deviceID)
    let services = try #require(manager.services)
    await radio.holdReplies(for: .removeContact)
    return Environment(
      container: container,
      manager: manager,
      services: services,
      radio: radio,
      radioID: radioID,
      contactIDs: ids
    )
  }

  func waitForRemoveCommands(_ count: Int, radio: TestRadioTransport) async throws {
    try await waitUntil(timeout: .seconds(5), "Remove contact command did not arrive") {
      await radio.sentCount(for: .removeContact) >= count
    }
  }

  func replyOK(on radio: TestRadioTransport) async {
    await radio.discardHeldReplies(for: .removeContact)
    await radio.inject(Data([ResponseCode.ok.rawValue]))
  }

  func replyError(code: UInt8, on radio: TestRadioTransport) async {
    await radio.discardHeldReplies(for: .removeContact)
    await radio.inject(Data([ResponseCode.error.rawValue, code]))
  }
}
