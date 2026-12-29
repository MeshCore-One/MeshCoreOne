import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Sensor settings workspace", .timeLimit(.minutes(1)))
@MainActor
struct SensorSettingsViewModelTests {
  @MainActor
  private final class Harness {
    let clock = TestRustClock()
    let container: TestRustContainer
    let transport = TestRadioTransport()
    let manager: ConnectionManager
    let store: PersistenceStore
    let remote: RemoteNodeService
    let descriptor: RemoteNodeSessionDTO
    let workspaces = RemoteAdminWorkspaces()
    let defaults: UserDefaults
    let suite: String
    var currentRemote: RemoteNodeService?
    var model: SensorSettingsViewModel {
      workspaces.sensor(for: descriptor).settings
    }

    init() async throws {
      suite = "test.sensorsettings.\(UUID().uuidString)"
      let defaults = try #require(UserDefaults(suiteName: suite))
      defaults.removePersistentDomain(forName: suite)
      self.defaults = defaults

      let sensorKey = Data(repeating: 0xA4, count: 32)
      await transport.setContact(MeshContact(
        id: UUID().uuidString,
        publicKey: sensorKey,
        type: .sensor,
        flags: [],
        outPathLength: 0,
        outPath: Data(),
        advertisedName: "Sensor",
        lastAdvertisement: Date(timeIntervalSince1970: 0),
        latitude: 0,
        longitude: 0,
        lastModified: Date(timeIntervalSince1970: 0)
      ))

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
        let services = try #require(manager.services)
        let radioID = try #require(manager.connectedDevice?.radioID)
        store = services.dataStore
        remote = services.remoteNodeService
        currentRemote = remote
        let sensorContact: ContactDTO
        if let existing = try await store.fetchContact(radioID: radioID, publicKey: sensorKey) {
          sensorContact = existing
        } else {
          let seeded = ContactDTO(
            id: UUID(),
            radioID: radioID,
            publicKey: sensorKey,
            name: "Sensor",
            typeRawValue: ContactType.sensor.rawValue,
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
          try await store.saveContact(seeded)
          sensorContact = seeded
        }
        var loginSent = Data([ResponseCode.messageSent.rawValue, 0])
        loginSent.append(contentsOf: [0x11, 0x12, 0x13, 0x14])
        loginSent.append(contentsOf: withUnsafeBytes(of: UInt32(5000).littleEndian) { Array($0) })
        var loginOK = Data([ResponseCode.loginSuccess.rawValue, 0x01])
        loginOK.append(sensorKey.prefix(6))
        loginOK.append(contentsOf: [0, 0, 0, 0, 0x00, 0x02])
        await transport.enqueueResponsePackets(for: .sendLogin, packets: [loginSent, loginOK])
        descriptor = try await remote.connectSensor(
          radioID: radioID,
          contact: sensorContact,
          password: "admin",
          rememberPassword: false,
          requireAdmin: true
        )
        await transport.holdReplies(for: .sendMessage)
        configure()
        try await waitUntil("live sensor authorization should load") { self.model.isAuthorized }
      } catch {
        await transport.releaseAllGates()
        _ = await manager.disconnect(reason: .userInitiated)
        container.shutdown()
        defaults.removePersistentDomain(forName: suite)
        throw error
      }
    }

    func configure() {
      workspaces.configureSensor(
        for: descriptor,
        remoteNodeService: { [weak self] in self?.currentRemote },
        dataStore: { [weak self] in self?.store },
        connectionState: { .ready }
      )
    }

    var commands: [Data] {
      get async { await transport.sentData.filter { $0.first == CommandCode.sendMessage.rawValue } }
    }

    func reply(_ text: String, index: Int, hostFirst: Bool = true) async throws {
      try await waitUntil("CLI command should send") { await self.commands.count > index }
      let frame = await commands[index]
      let headerSize = 13
      let command = String(decoding: frame.dropFirst(headerSize), as: UTF8.self)
      let prefixIndex = try #require(command.firstIndex(of: "|"))
      let prefix = String(command[...prefixIndex])
      var contactMsg = Data([ResponseCode.contactMessageReceived.rawValue])
      contactMsg.append(descriptor.publicKey.prefix(6))
      contactMsg.append(0)
      contactMsg.append(1)
      contactMsg.append(contentsOf: withUnsafeBytes(of: UInt32(clock.unixSeconds()).littleEndian) { Array($0) })
      contactMsg.append(contentsOf: (prefix + text).utf8)
      await transport.enqueueResponsePackets(for: .getMessage, packets: [contactMsg])
      if hostFirst {
        await acceptHost()
        await transport.inject(Data([ResponseCode.messagesWaiting.rawValue]))
      } else {
        await transport.inject(Data([ResponseCode.messagesWaiting.rawValue]))
        await acceptHost()
      }
    }

    func acceptHost() async {
      await transport.releaseNextHeldReply(for: .sendMessage)
    }

    func load(_ text: String = "1 vars\ngps=0") async throws {
      let count = await commands.count
      let task = Task { await model.reload() }
      try await reply(text, index: count)
      await task.value
      #expect(model.hasLoaded)
    }

    func close() async {
      workspaces.resetAllOnTerminalDisconnect()
      await transport.releaseAllGates()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suite)
    }
  }

  @Test(arguments: [true, false])
  func `settings load in either reply order and empty is complete`(hostFirst: Bool) async throws {
    let h = try await Harness()
    do {
      let load = Task { await h.model.reload() }
      try await h.reply("no custom var", index: 0, hostFirst: hostFirst)
      await load.value
      #expect(h.model.hasLoaded)
      #expect(h.model.settings.isEmpty)
      #expect(h.model.errorMessage == nil)
      #expect(h.model.canSend)
      await h.close()
    } catch {
      await h.close()
      throw error
    }
  }

  @Test
  func `accepted save survives reopening and preserves A newer draft`() async throws {
    let h = try await Harness()
    do {
      try await h.load()
      h.model[draft: "gps"] = "1"
      h.model.save("gps")
      h.model.save("gps")
      try await waitUntil("one setter should send") { await h.commands.count == 2 }
      let reopened = h.workspaces.sensor(for: h.descriptor).settings
      #expect(reopened === h.model)
      #expect(reopened.isMutating)
      h.configure()
      h.model[draft: "gps"] = "2"
      try await h.reply("ok", index: 1)
      try await h.reply("> 1", index: 2)
      try await waitUntil("verification should finish") { !h.model.isMutating }
      #expect(h.model.settings.first?.value == "1")
      #expect(h.model[draft: "gps"] == "2")
      #expect(h.model.canSave("gps"))
      #expect(h.model.statusMessage == L10n.RemoteNodes.RemoteNodes.Sensor.saved)
      #expect(await h.commands.count == 3)
      await h.close()
    } catch {
      await h.close()
      throw error
    }
  }

  @Test
  func `verification mismatch requires reload without discarding draft`() async throws {
    let h = try await Harness()
    do {
      try await h.load()
      h.model[draft: "gps"] = "1"
      h.model.save("gps")
      try await h.reply("ok", index: 1)
      try await h.reply("> 0", index: 2)
      try await waitUntil("unknown outcome should be published") { h.model.requiresReload && !h.model.isMutating }
      #expect(h.model[draft: "gps"] == "1")
      #expect(h.model.errorMessage != nil)
      #expect(!h.model.canSave("gps"))
      h.model.save("gps")
      #expect(await h.commands.count == 3)
      try await h.load()
      #expect(!h.model.requiresReload)
      #expect(h.model[draft: "gps"] == "1")
      #expect(h.model.canSave("gps"))
      await h.close()
    } catch {
      await h.close()
      throw error
    }
  }

  @Test
  func `reload keeps A draft edited while the read was pending`() async throws {
    let h = try await Harness()
    do {
      try await h.load()
      let task = Task { await h.model.reload() }
      try await waitUntil("reload should send") { await h.commands.count == 2 }
      h.model[draft: "gps"] = "draft"
      try await h.reply("1 vars\ngps=1", index: 1)
      await task.value
      #expect(h.model.settings.first?.value == "1")
      #expect(h.model[draft: "gps"] == "draft")
      await h.close()
    } catch {
      await h.close()
      throw error
    }
  }

  @Test
  func `provider replacement cancels mutation and cannot replay it`() async throws {
    let h = try await Harness()
    do {
      try await h.load()
      h.model[draft: "gps"] = "1"
      h.model.save("gps")
      try await waitUntil("setter should send") { await h.commands.count == 2 }
      let replacement = RemoteNodeService(host: h.container.host, dataStore: h.store)
      h.currentRemote = replacement
      h.configure()
      #expect(!h.model.isMutating)
      #expect(h.model.requiresReload)
      try await h.reply("ok", index: 1)
      #expect(h.model.settings.first?.value == "0")
      #expect(h.model.statusMessage == nil)
      #expect(h.model[draft: "gps"] == "1")
      #expect(await h.commands.count == 2)
      await h.close()
    } catch {
      await h.close()
      throw error
    }
  }

  @Test
  func `rebind ignores a foreign radio and an obsolete connection`() async throws {
    let h = try await Harness()
    let replacement = RemoteNodeService(host: h.container.host, dataStore: h.store)
    for (radioID, isCurrent) in [(UUID(), true), (h.descriptor.radioID, false)] {
      await h.workspaces.rebindLiveModelsAfterInPlaceReconnect(
        radioID: radioID,
        repeaterAdminService: { nil },
        roomAdminService: { nil },
        contactService: { nil },
        snapshotDataStore: { nil },
        deviceHashSize: { nil },
        remoteNodeService: { replacement },
        dataStore: { h.store },
        connectionState: { .ready },
        isCurrent: { isCurrent }
      )
      #expect(h.model.isBound(to: h.remote))
      #expect(h.model.isAuthorized)
    }
    await h.close()
  }

  @Test
  func `reboot waits for host acceptance then disables further commands`() async throws {
    let h = try await Harness()
    do {
      h.model.reboot()
      h.model.reboot()
      try await waitUntil("one reboot should send") { await h.commands.count == 1 }
      #expect(h.model.isMutating)
      #expect(h.model.statusMessage == nil)
      await h.acceptHost()
      try await waitUntil("accepted reboot should finish") {
        if h.clock.sleeperCount > 0 { h.clock.advance(milliseconds: 5000) }
        return !h.model.isMutating
      }
      #expect(!h.model.isAuthorized)
      #expect(h.model.statusMessage == L10n.RemoteNodes.RemoteNodes.Sensor.rebootSent)
      h.model.reboot()
      #expect(await h.commands.count == 1)
      await h.close()
    } catch {
      await h.close()
      throw error
    }
  }

  @Test
  func `session events disable controls without erasing outcomes`() async throws {
    let h = try await Harness()
    do {
      try await h.load()
      await h.remote.disconnect(sessionID: h.descriptor.id)
      try await waitUntil("session event should revoke controls") { !h.model.isAuthorized }
      #expect(h.model.settings.first?.value == "0")
      #expect(!h.model.canSave("gps"))
      await h.close()
    } catch {
      await h.close()
      throw error
    }
  }
}
