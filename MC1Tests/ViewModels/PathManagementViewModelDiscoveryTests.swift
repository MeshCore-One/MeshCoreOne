import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("PathManagementViewModel Discovery", .timeLimit(.minutes(1)))
struct PathManagementViewModelDiscoveryTests {
  @Test
  @MainActor
  func `Response with hops presents a success result and refreshes contact`() async throws {
    let key = Data(repeating: 0x11, count: 32)
    let fixture = try await DiscoveryFixture(contactKey: key)
    do {
      let contact = try #require(fixture.seededContact)
      var refreshed = false
      fixture.vm.onContactNeedsRefresh = { refreshed = true }

      await fixture.transport.enqueueResponsePackets(
        for: .pathDiscovery,
        packets: [makeMessageSentPacket(expectedAck: Data([0x01, 0x02, 0x03, 0x04]), suggestedTimeoutMs: 5000)]
      )
      let task = Task { @MainActor in
        await fixture.vm.discoverPath(for: contact)
      }

      try await waitUntil("discovery frame sent and timer parked") {
        let sent = await fixture.transport.sentCount(for: .pathDiscovery) == 1
        guard let remaining = fixture.clock.maxSleepRemainingMs else { return false }
        return sent && remaining != 8000
      }
      await fixture.transport.inject(makePathDiscoveryPacket(
        publicKeyPrefix: Data(key.prefix(6)),
        outPathLength: 2,
        outPath: Data([0xAA, 0xBB])
      ))
      await task.value

      #expect(fixture.vm.discoveryResult == .success(hopCount: 2))
      #expect(fixture.vm.showDiscoveryResult == true)
      #expect(fixture.vm.isDiscovering == false)
      #expect(refreshed)
      await fixture.stop()
    } catch {
      await fixture.stop()
      throw error
    }
  }

  @Test
  @MainActor
  func `Response without a decodable path presents no-path-found`() async throws {
    let key = Data(repeating: 0x22, count: 32)
    let fixture = try await DiscoveryFixture(contactKey: key)
    do {
      let contact = try #require(fixture.seededContact)
      var refreshed = false
      fixture.vm.onContactNeedsRefresh = { refreshed = true }

      await fixture.transport.enqueueResponsePackets(
        for: .pathDiscovery,
        packets: [makeMessageSentPacket(expectedAck: Data([0x11, 0x22, 0x33, 0x44]), suggestedTimeoutMs: 5000)]
      )
      let task = Task { @MainActor in
        await fixture.vm.discoverPath(for: contact)
      }

      try await waitUntil("discovery frame sent and timer parked") {
        let sent = await fixture.transport.sentCount(for: .pathDiscovery) == 1
        guard let remaining = fixture.clock.maxSleepRemainingMs else { return false }
        return sent && remaining != 8000
      }
      await fixture.transport.inject(makePathDiscoveryPacket(
        publicKeyPrefix: Data(key.prefix(6)),
        outPathLength: 0xC1,
        outPath: Data()
      ))
      for _ in 0..<5 {
        await Task.yield()
      }
      #expect(fixture.vm.isDiscovering == true)
      fixture.clock.advance(milliseconds: 60000)
      await task.value

      #expect(fixture.vm.discoveryResult == .noPathFound)
      #expect(fixture.vm.showDiscoveryResult == true)
      #expect(fixture.vm.isDiscovering == false)
      #expect(!refreshed)
      let stored = try #require(await fixture.store.fetchContact(radioID: fixture.radioID, publicKey: key))
      #expect(stored.outPathLength == contact.outPathLength)
      #expect(stored.outPath == contact.outPath)
      await fixture.stop()
    } catch {
      await fixture.stop()
      throw error
    }
  }

  @Test
  @MainActor
  func `Discovery timeout presents no-path-found`() async throws {
    let key = Data(repeating: 0x33, count: 32)
    let fixture = try await DiscoveryFixture(contactKey: key)
    do {
      let contact = try #require(fixture.seededContact)
      var refreshed = false
      fixture.vm.onContactNeedsRefresh = { refreshed = true }

      await fixture.transport.enqueueResponsePackets(
        for: .pathDiscovery,
        packets: [makeMessageSentPacket(expectedAck: Data([0x21, 0x22, 0x23, 0x24]), suggestedTimeoutMs: 5000)]
      )
      let task = Task { @MainActor in
        await fixture.vm.discoverPath(for: contact)
      }

      try await waitUntil("discovery frame sent and timer parked") {
        let sent = await fixture.transport.sentCount(for: .pathDiscovery) == 1
        guard let remaining = fixture.clock.maxSleepRemainingMs else { return false }
        return sent && remaining != 8000
      }
      fixture.clock.advance(milliseconds: 60000)
      await task.value

      #expect(fixture.vm.discoveryResult == .noPathFound)
      #expect(fixture.vm.showDiscoveryResult == true)
      #expect(fixture.vm.isDiscovering == false)
      #expect(!refreshed)
      await fixture.stop()
    } catch {
      await fixture.stop()
      throw error
    }
  }

  @Test
  @MainActor
  func `Cancel stops in-flight discovery without showing a result`() async throws {
    let key = Data(repeating: 0x44, count: 32)
    let fixture = try await DiscoveryFixture(contactKey: key)
    do {
      let contact = try #require(fixture.seededContact)
      var refreshed = false
      fixture.vm.onContactNeedsRefresh = { refreshed = true }

      await fixture.transport.enqueueResponsePackets(
        for: .pathDiscovery,
        packets: [makeMessageSentPacket(expectedAck: Data([0x41, 0x42, 0x43, 0x44]), suggestedTimeoutMs: 5000)]
      )
      let task = Task { @MainActor in
        await fixture.vm.discoverPath(for: contact)
      }

      try await waitUntil("discovery frame sent and timer parked") {
        let sent = await fixture.transport.sentCount(for: .pathDiscovery) == 1
        guard let remaining = fixture.clock.maxSleepRemainingMs else { return false }
        return sent && remaining != 8000
      }
      fixture.vm.cancelDiscovery()
      await task.value

      #expect(fixture.vm.isDiscovering == false)
      #expect(fixture.vm.discoveryResult == nil)
      #expect(fixture.vm.showDiscoveryResult == false)
      #expect(!refreshed)
      await fixture.stop()
    } catch {
      await fixture.stop()
      throw error
    }
  }

  @Test
  @MainActor
  func `Radio write failure presents the discovery alert and leaves errorMessage nil`() async throws {
    let fixture = try await DiscoveryFixture()
    let key = Data(repeating: 0x55, count: 32)
    let unseededContact = ContactDTO.fixture(
      name: "Missing",
      publicKey: key,
      type: .repeater,
      radioID: fixture.radioID
    )
    var refreshed = false
    fixture.vm.onContactNeedsRefresh = { refreshed = true }

    await fixture.vm.discoverPath(for: unseededContact)

    #expect(fixture.vm.discoveryResult == .failed(ContactServiceError.contactNotFound.userFacingMessage))
    #expect(fixture.vm.showDiscoveryResult == true)
    #expect(fixture.vm.isDiscovering == false)
    #expect(fixture.vm.errorMessage == nil)
    #expect(!refreshed)
    await fixture.stop()
  }
}

@MainActor
private final class DiscoveryFixture {
  let radioID: UUID
  let transport = TestRadioTransport()
  let clock = TestRustClock()
  let container: TestRustContainer
  let manager: ConnectionManager
  let store: PersistenceStore
  let services: ServiceContainer
  let vm: PathManagementViewModel
  let seededContact: ContactDTO?
  private let suiteName: String

  init(contactKey: Data? = nil) async throws {
    suiteName = "PathDiscoveryVMTests.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suiteName))
    defaults.removePersistentDomain(forName: suiteName)

    if let contactKey {
      await transport.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: contactKey,
        type: .repeater,
        flags: [],
        outPathLength: PacketBuilder.floodPathSentinel,
        outPath: Data(),
        advertisedName: "Node",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))
    }

    container = try TestRustContainer(clock: clock)
    let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
    pairing.isSessionActive = false
    manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: transport,
      pairing: pairing
    )
    do {
      _ = try await manager.connect(to: UUID())
      let liveServices = try #require(manager.services)
      let liveRadioID = try #require(manager.connectedDevice?.radioID)
      radioID = liveRadioID
      services = liveServices
      store = liveServices.dataStore
      if let contactKey {
        seededContact = try await store.fetchContact(radioID: liveRadioID, publicKey: contactKey)
      } else {
        seededContact = nil
      }
      vm = PathManagementViewModel(defaults: defaults)
      vm.configure(
        dataStore: { [store] in store },
        contactService: { [liveServices] in liveServices.contactService },
        connectedDevice: { nil },
        onContactNeedsRefresh: {}
      )
    } catch {
      await transport.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      UserDefaults(suiteName: suiteName)?.removePersistentDomain(forName: suiteName)
      throw error
    }
  }

  func stop() async {
    await transport.releaseAllGates()
    _ = await manager.disconnect(reason: .userInitiated)
    container.shutdown()
    UserDefaults(suiteName: suiteName)?.removePersistentDomain(forName: suiteName)
  }
}

private func makeMessageSentPacket(expectedAck: Data, suggestedTimeoutMs: UInt32) -> Data {
  var packet = Data([ResponseCode.messageSent.rawValue, 0])
  packet.append(expectedAck)
  packet.append(contentsOf: withUnsafeBytes(of: suggestedTimeoutMs.littleEndian) { Array($0) })
  return packet
}

private func makePathDiscoveryPacket(publicKeyPrefix: Data, outPathLength: UInt8, outPath: Data) -> Data {
  var packet = Data([ResponseCode.pathDiscoveryResponse.rawValue, 0x00])
  packet.append(publicKeyPrefix)
  packet.append(outPathLength)
  packet.append(outPath)
  packet.append(0x00)
  return packet
}
