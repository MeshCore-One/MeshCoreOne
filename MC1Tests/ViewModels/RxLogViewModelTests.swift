import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@MainActor
struct RxLogViewModelTests {
  // MARK: - buildNodeNameMap

  @Test
  func `Empty contacts produces empty map`() {
    let map = RxLogViewModel.buildNodeNameMap(from: [])
    #expect(map.isEmpty)
  }

  @Test
  func `Single contact generates entries for 1, 2, and 3-byte prefixes`() {
    let key = Data([0xAA, 0xBB, 0xCC, 0xDD])
    let contact = makeContact(name: "Alice", publicKey: key)
    let map = RxLogViewModel.buildNodeNameMap(from: [contact])

    #expect(map[Data([0xAA])] == "Alice")
    #expect(map[Data([0xAA, 0xBB])] == "Alice")
    #expect(map[Data([0xAA, 0xBB, 0xCC])] == "Alice")
  }

  @Test
  func `Two contacts with different first bytes resolve at all prefix lengths`() {
    let contacts = [
      makeContact(name: "Alice", publicKey: Data([0xAA, 0xBB, 0xCC, 0xDD])),
      makeContact(name: "Bob", publicKey: Data([0x11, 0x22, 0x33, 0x44]))
    ]
    let map = RxLogViewModel.buildNodeNameMap(from: contacts)

    #expect(map[Data([0xAA])] == "Alice")
    #expect(map[Data([0x11])] == "Bob")
    #expect(map[Data([0xAA, 0xBB])] == "Alice")
    #expect(map[Data([0x11, 0x22])] == "Bob")
    #expect(map[Data([0xAA, 0xBB, 0xCC])] == "Alice")
    #expect(map[Data([0x11, 0x22, 0x33])] == "Bob")
  }

  @Test
  func `Two contacts sharing first byte omit 1-byte entry but resolve at 2 and 3 bytes`() {
    let contacts = [
      makeContact(name: "Alice", publicKey: Data([0xAA, 0xBB, 0xCC, 0xDD])),
      makeContact(name: "Bob", publicKey: Data([0xAA, 0x22, 0x33, 0x44]))
    ]
    let map = RxLogViewModel.buildNodeNameMap(from: contacts)

    // 1-byte prefix is ambiguous — should not be in the map
    #expect(map[Data([0xAA])] == nil)

    // 2-byte prefixes are unique
    #expect(map[Data([0xAA, 0xBB])] == "Alice")
    #expect(map[Data([0xAA, 0x22])] == "Bob")

    // 3-byte prefixes are unique
    #expect(map[Data([0xAA, 0xBB, 0xCC])] == "Alice")
    #expect(map[Data([0xAA, 0x22, 0x33])] == "Bob")
  }

  @Test
  func `Two contacts sharing first two bytes omit 1 and 2-byte entries but resolve at 3 bytes`() {
    let contacts = [
      makeContact(name: "Alice", publicKey: Data([0xAA, 0xBB, 0xCC, 0xDD])),
      makeContact(name: "Bob", publicKey: Data([0xAA, 0xBB, 0x33, 0x44]))
    ]
    let map = RxLogViewModel.buildNodeNameMap(from: contacts)

    #expect(map[Data([0xAA])] == nil)
    #expect(map[Data([0xAA, 0xBB])] == nil)
    #expect(map[Data([0xAA, 0xBB, 0xCC])] == "Alice")
    #expect(map[Data([0xAA, 0xBB, 0x33])] == "Bob")
  }

  @Test
  func `Contact with short public key only generates entries for available lengths`() {
    let contacts = [
      makeContact(name: "Short", publicKey: Data([0xAA, 0xBB]))
    ]
    let map = RxLogViewModel.buildNodeNameMap(from: contacts)

    #expect(map[Data([0xAA])] == "Short")
    #expect(map[Data([0xAA, 0xBB])] == "Short")
    // 3-byte prefix not generated since key only has 2 bytes
    #expect(map[Data([0xAA, 0xBB])] == "Short")
    #expect(map.count == 2)
  }

  @Test
  func `Nickname takes precedence over name via displayName`() {
    let contact = makeContact(name: "Alice Jones", publicKey: Data([0xAA, 0xBB, 0xCC, 0xDD]), nickname: "AJ")
    let map = RxLogViewModel.buildNodeNameMap(from: [contact])

    #expect(map[Data([0xAA])] == "AJ")
  }

  @Test
  func `subscribe stores stream entries and unsubscribe drops later ones`() async throws {
    try await withListeningHarness { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      #expect(viewModel.isSubscribed)

      let first = Data([0x11])
      await harness.inject(payload: first)
      try await waitUntil(timeout: .seconds(2), "first stream entry should append") {
        viewModel.entries.contains { $0.packetPayload == first }
      }

      viewModel.unsubscribe()
      #expect(!viewModel.isSubscribed)

      let dropped = Data([0x22])
      await harness.inject(payload: dropped)
      try await Task.sleep(for: .milliseconds(100))
      #expect(viewModel.entries.contains { $0.packetPayload == dropped } == false)

      await viewModel.subscribe()
      let later = Data([0x33])
      await harness.inject(payload: later)
      try await waitUntil(timeout: .seconds(2), "later stream entry should append") {
        viewModel.entries.contains { $0.packetPayload == later }
      }
      viewModel.unsubscribe()
    }
  }

  @Test
  func `unsubscribe during loadExistingEntries does not install a stream`() async throws {
    let hang = HangingEntryLoad()
    try await withListeningHarness(entryLoader: { _ in await hang.load() }) { harness in
      let viewModel = harness.viewModel

      let subscribeTask = Task { await viewModel.subscribe() }
      try await waitUntil(timeout: .seconds(1), "load should start") { hang.started }

      viewModel.unsubscribe()
      #expect(!viewModel.isSubscribed)

      hang.complete()
      await subscribeTask.value
      #expect(!viewModel.isSubscribed)

      let dropped = Data([0x44])
      await harness.inject(payload: dropped)
      try await Task.sleep(for: .milliseconds(100))
      #expect(viewModel.entries.contains { $0.packetPayload == dropped } == false)
    }
  }

  @Test
  func `cancelling the subscribe task during initial load immediately terminates the subscription`() async throws {
    let hang = HangingEntryLoad()
    try await withListeningHarness(entryLoader: { _ in await hang.load() }) { harness in
      let viewModel = harness.viewModel

      let subscribeTask = Task { await viewModel.subscribe() }
      try await waitUntil(timeout: .seconds(1), "load should start") { hang.started }
      #expect(viewModel.isSubscribed)

      subscribeTask.cancel()
      await subscribeTask.value
      #expect(!viewModel.isSubscribed)

      let dropped = Data([0x45])
      await harness.inject(payload: dropped)
      try await waitUntil(timeout: .seconds(2), "dropped packet should persist while cancelled load is suspended") {
        let persisted = await harness.service.loadExistingEntries()
        return persisted.contains { $0.packetPayload == dropped }
      }
      hang.complete()
      try await waitUntil(timeout: .seconds(2), "suspended load should resume and finish") { hang.finished }
      await Task.yield()
      #expect(!viewModel.isSubscribed)
      #expect(viewModel.entries.contains { $0.packetPayload == dropped } == false)
    }
  }

  @Test
  func `a second subscribe does not append twice`() async throws {
    try await withListeningHarness { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      await viewModel.subscribe()

      let payload = Data([0x66])
      await harness.inject(payload: payload)
      try await waitUntil(timeout: .seconds(2), "one subscriber should append") {
        viewModel.entries.contains { $0.packetPayload == payload }
      }
      #expect(viewModel.entries.filter { $0.packetPayload == payload }.count == 1)
      viewModel.unsubscribe()
    }
  }

  // MARK: - Pause buffer

  @Test
  func `scrolled away arrivals stay pending and flush newest first`() async throws {
    try await withListeningHarness { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      viewModel.setScrolledAway(true)

      let older = Data([0x31])
      let newer = Data([0x32])
      await harness.inject(payload: older)
      await harness.inject(payload: newer)
      try await waitUntil(timeout: .seconds(2), "both arrivals should be held") {
        viewModel.pendingEntries.count == 2
      }

      #expect(viewModel.entries.isEmpty)
      #expect(viewModel.groupCounts.isEmpty)

      viewModel.setScrolledAway(false)
      #expect(viewModel.pendingEntries.isEmpty)
      #expect(viewModel.entries.map(\.packetPayload) == [newer, older])
      #expect(viewModel.groupCounts == rebuiltGroupCounts(viewModel.entries))
      viewModel.unsubscribe()
    }
  }

  @Test
  func `user pause holds arrivals at the top and resume flushes them`() async throws {
    try await withListeningHarness { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      viewModel.toggleUserPause()
      #expect(viewModel.isPaused)
      #expect(!viewModel.isScrolledAway)

      let payload = Data([0x21])
      await harness.inject(payload: payload)
      try await waitUntil(timeout: .seconds(2), "paused arrival should be held") {
        viewModel.pendingEntries.contains { $0.packetPayload == payload }
      }
      #expect(viewModel.entries.isEmpty)

      viewModel.toggleUserPause()
      #expect(viewModel.entries.first?.packetPayload == payload)
      #expect(viewModel.pendingEntries.isEmpty)
      viewModel.unsubscribe()
    }
  }

  @Test
  func `resume after the cap keeps maxEntries and rebuilt group counts`() async throws {
    let seed = (0..<RxLogViewModel.maxEntries).map { index in
      makeDTO(packetPayload: Data([UInt8(index & 0xFF), UInt8((index >> 8) & 0xFF)]))
    }
    try await withListeningHarness(entryLoader: { _ in seed }) { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      #expect(viewModel.entries.count == RxLogViewModel.maxEntries)

      viewModel.setScrolledAway(true)
      let countsWhilePaused = viewModel.groupCounts
      for raw in [UInt8(0xA1), 0xA2, 0xA3] {
        await harness.inject(payload: Data([raw]))
      }
      try await waitUntil(timeout: .seconds(2), "paused arrivals should be held") {
        viewModel.pendingEntries.count == 3
      }
      #expect(viewModel.entries.count == RxLogViewModel.maxEntries)
      #expect(viewModel.groupCounts == countsWhilePaused)

      viewModel.setScrolledAway(false)
      #expect(viewModel.entries.count == RxLogViewModel.maxEntries)
      #expect(viewModel.pendingEntries.isEmpty)
      #expect(viewModel.groupCounts == rebuiltGroupCounts(viewModel.entries))
      #expect(viewModel.entries.first?.packetPayload == Data([0xA3]))
      viewModel.unsubscribe()
    }
  }

  @Test
  func `clearLog drops a pause and lets the next packet into entries`() async throws {
    try await withListeningHarness { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      viewModel.toggleUserPause()
      viewModel.setScrolledAway(true)

      let held = Data([0x40])
      await harness.inject(payload: held)
      try await waitUntil(timeout: .seconds(2), "paused arrival should be held") {
        viewModel.pendingEntries.contains { $0.packetPayload == held }
      }

      await viewModel.clearLog()
      #expect(!viewModel.isPaused)
      #expect(viewModel.pendingEntries.isEmpty)
      #expect(viewModel.entries.isEmpty)

      let payload = Data([0x41])
      await harness.inject(payload: payload)
      try await waitUntil(timeout: .seconds(2), "packet after clearLog should append") {
        viewModel.entries.contains { $0.packetPayload == payload }
      }
      viewModel.unsubscribe()
    }
  }

  @Test
  func `a cancelled load after a service swap leaves the pause buffer empty`() async throws {
    try await withListeningHarness { harnessA in
      let servicesB = try ServiceContainer.forTesting()
      let (defaults, suiteName) = isolatedDefaults()
      defer { defaults.removePersistentDomain(forName: suiteName) }
      let hang = HangingEntryLoad()
      var shouldHang = false
      var current = harnessA.service
      let viewModel = RxLogViewModel(defaults: defaults, entryLoader: { service in
        if shouldHang {
          return await hang.load()
        }
        return await service.loadExistingEntries()
      })
      viewModel.configure(
        rxLogService: { current },
        dataStore: { nil },
        radioID: { nil }
      )
      await viewModel.subscribe()
      viewModel.setScrolledAway(true)
      await harnessA.inject(payload: Data([0x71]))
      try await waitUntil(timeout: .seconds(2), "arrival should be held before the swap") {
        !viewModel.pendingEntries.isEmpty
      }
      viewModel.selectedEntry = viewModel.pendingEntries[0]

      current = servicesB.rxLogService
      shouldHang = true
      let subscribeTask = Task { await viewModel.subscribe() }
      try await waitUntil(timeout: .seconds(1), "replacement load should start") { hang.started }
      #expect(viewModel.pendingEntries.isEmpty)
      #expect(viewModel.selectedEntry == nil)

      viewModel.unsubscribe()
      let cancelled = makeDTO(packetPayload: Data([0x99]))
      hang.complete(with: [cancelled])
      await subscribeTask.value
      #expect(viewModel.pendingEntries.isEmpty)
      #expect(viewModel.selectedEntry == nil)
      #expect(viewModel.entries.contains { $0.id == cancelled.id } == false)
    }
  }

  @Test
  func `subscribe captures 0x88 packet arriving while load is suspended without drops or duplicates`() async throws {
    let hang = HangingEntryLoad()
    let inFlightPayload = Data([0xE1])
    let overlapPayload = Data([0xE2])
    let seed = makeDTO(packetPayload: Data([0xE0]))

    try await withListeningHarness(entryLoader: { _ in await hang.load() }) { harness in
      let viewModel = harness.viewModel
      let subscribeTask = Task { await viewModel.subscribe() }
      try await waitUntil(timeout: .seconds(1), "load should suspend after stream subscription") {
        hang.started
      }

      await harness.inject(payload: inFlightPayload)
      await harness.inject(payload: overlapPayload)
      var persisted: [RxLogEntryDTO] = []
      try await waitUntil(timeout: .seconds(2), "0x88 packets should persist while load is suspended") {
        persisted = await harness.service.loadExistingEntries()
        return persisted.contains { $0.packetPayload == inFlightPayload }
          && persisted.contains { $0.packetPayload == overlapPayload }
      }

      let overlappingEntry = try #require(persisted.first { $0.packetPayload == overlapPayload })
      hang.complete(with: [overlappingEntry, seed])
      await subscribeTask.value

      try await waitUntil(timeout: .seconds(2), "buffered in-flight packet should drain after load") {
        viewModel.entries.contains { $0.packetPayload == inFlightPayload }
      }

      #expect(viewModel.entries.count { $0.packetPayload == inFlightPayload } == 1)
      #expect(viewModel.entries.count { $0.packetPayload == overlapPayload } == 1)
      #expect(viewModel.entries.count { $0.id == seed.id } == 1)
      #expect(viewModel.entries.count == 3)
      #expect(Set(viewModel.entries.map(\.id)).count == 3)
      viewModel.unsubscribe()
    }
  }

  @Test
  func `clearLog clears the selected packet and resubscribing keeps it`() async throws {
    try await withListeningHarness { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      viewModel.selectedEntry = makeDTO(packetPayload: Data([0x55]))
      await viewModel.clearLog()
      #expect(viewModel.selectedEntry == nil)

      let kept = makeDTO(packetPayload: Data([0x56]))
      viewModel.selectedEntry = kept
      await viewModel.subscribe()
      #expect(viewModel.selectedEntry == kept)
      viewModel.unsubscribe()
    }
  }

  @Test
  func `paused resubscribe keeps entries and holds newly loaded rows`() async throws {
    let seed = [
      makeDTO(packetPayload: Data([0x01])),
      makeDTO(packetPayload: Data([0x02]))
    ]
    var loaded = seed
    try await withListeningHarness(entryLoader: { _ in loaded }) { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      let seededIDs = viewModel.entries.map(\.id)
      viewModel.setScrolledAway(true)
      viewModel.unsubscribe()

      let extra = [
        makeDTO(packetPayload: Data([0x03])),
        makeDTO(packetPayload: Data([0x04])),
        makeDTO(packetPayload: Data([0x05]))
      ]
      loaded = extra + seed
      await viewModel.subscribe()
      #expect(viewModel.entries.map(\.id) == seededIDs)
      #expect(viewModel.pendingEntries.count == extra.count)
      viewModel.unsubscribe()
    }
  }

  // MARK: - Filters and search

  @Test
  func `hidden types grouping and clearFilters`() async throws {
    let advert = makeDTO(payloadType: .advert, packetPayload: Data([0x11]))
    let ack = makeDTO(payloadType: .ack, packetPayload: Data([0x12]))
    try await withListeningHarness(entryLoader: { _ in [advert, ack] }) { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()

      viewModel.filter.setHidden(true, for: .advert)
      viewModel.filter.groupsArrivals = true
      #expect(viewModel.hasActiveFilters)
      #expect(viewModel.visibleEntries.map(\.id) == [ack.id])

      viewModel.clearFilters()
      #expect(!viewModel.hasActiveFilters)
      #expect(viewModel.filter.groupsArrivals)
      #expect(viewModel.visibleEntries.map(\.id) == [advert.id, ack.id])
      viewModel.unsubscribe()
    }
  }

  @Test
  func `pendingVisibleCount respects filters while the list stays put`() async throws {
    var loaded: [RxLogEntryDTO] = []
    try await withListeningHarness(entryLoader: { _ in loaded }) { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()
      viewModel.setScrolledAway(true)

      let advert = makeDTO(payloadType: .advert, packetPayload: Data([0x21]), decodedText: "alpha beacon")
      let ack = makeDTO(payloadType: .ack, packetPayload: Data([0x22]), decodedText: "bravo")
      loaded = [advert, ack]
      await viewModel.subscribe()
      viewModel.filter.setHidden(true, for: .advert)
      viewModel.searchText = "bravo"

      #expect(viewModel.pendingVisibleCount == 1)
      #expect(viewModel.entries.isEmpty)
      #expect(viewModel.visibleEntries.isEmpty)
      viewModel.unsubscribe()
    }
  }

  @Test
  func `search matches text channel hash and contact name`() async throws {
    let text = makeDTO(packetPayload: Data([0x31]), decodedText: "weather report")
    let channel = makeDTO(packetPayload: Data([0x32]), channelName: "Ops")
    let named = makeDTO(packetPayload: Data([0x33]), fromContactName: "Casey")
    let hashed = makeDTO(packetPayload: Data([0x34, 0x56]))
    let other = makeDTO(packetPayload: Data([0x35]), decodedText: "unrelated")
    try await withListeningHarness(entryLoader: { _ in [text, channel, named, hashed, other] }) { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()

      viewModel.searchText = "weather"
      #expect(viewModel.visibleEntries.map(\.id) == [text.id])

      viewModel.searchText = "ops"
      #expect(viewModel.visibleEntries.map(\.id) == [channel.id])

      viewModel.searchText = "casey"
      #expect(viewModel.visibleEntries.map(\.id) == [named.id])

      let prefix = String(hashed.packetHash.prefix(6))
      #expect(text.packetHash.hasPrefix(prefix) == false)
      #expect(channel.packetHash.hasPrefix(prefix) == false)
      #expect(named.packetHash.hasPrefix(prefix) == false)
      #expect(other.packetHash.hasPrefix(prefix) == false)
      viewModel.searchText = prefix
      #expect(viewModel.visibleEntries.map(\.id) == [hashed.id])
      viewModel.unsubscribe()
    }
  }

  @Test
  func `search matches hop and direct-message names from saved contacts`() async throws {
    let radioID = UUID()
    let services = try ServiceContainer.forTesting(radioID: radioID)
    let alphaKey = Data([0xAA, 0x11]) + Data(repeating: 0x01, count: 30)
    let bravoKey = Data([0xBB, 0x22]) + Data(repeating: 0x02, count: 30)
    let alpha = makeContact(name: "Alpha", publicKey: alphaKey, radioID: radioID)
    let bravo = makeContact(name: "Bravo", publicKey: bravoKey, radioID: radioID)
    try await services.dataStore.saveContact(alpha)
    try await services.dataStore.saveContact(bravo)

    let hopAA = makeDTO(pathLength: 0x01, pathNodes: [0xAA], packetPayload: Data([0x01]))
    let hopBB = makeDTO(pathLength: 0x41, pathNodes: [0xBB, 0x22], packetPayload: Data([0x02]))
    let hopCC = makeDTO(pathLength: 0x01, pathNodes: [0xCC], packetPayload: Data([0x03]))
    let direct = makeDTO(
      routeType: .direct,
      payloadType: .textMessage,
      packetPayload: Data([0xAA, 0x99, 0x00, 0x00])
    )
    let (defaults, suiteName) = isolatedDefaults()
    defer { defaults.removePersistentDomain(forName: suiteName) }
    let viewModel = RxLogViewModel(defaults: defaults, entryLoader: { _ in [hopAA, hopBB, hopCC, direct] })
    viewModel.configure(
      rxLogService: { services.rxLogService },
      dataStore: { services.dataStore },
      radioID: { radioID }
    )
    await viewModel.subscribe()
    await viewModel.loadNodeNames()

    viewModel.searchText = "alp"
    #expect(Set(viewModel.visibleEntries.map(\.id)) == Set([hopAA.id, direct.id]))

    viewModel.searchText = "bra"
    #expect(viewModel.visibleEntries.map(\.id) == [hopBB.id])

    try await services.dataStore.deleteContact(id: alpha.id)
    await viewModel.loadNodeNames()
    viewModel.searchText = "alp"
    #expect(viewModel.visibleEntries.isEmpty)

    viewModel.searchText = "   \n"
    #expect(!viewModel.hasActiveFilters)
    #expect(viewModel.visibleEntries.count == 4)

    viewModel.searchText = "cc"
    #expect(viewModel.visibleEntries.map(\.id) == [hopCC.id])
    viewModel.unsubscribe()
  }

  @Test
  func `selectedEntryArrivals tracks the selected packet and ignores unrelated arrivals`() async throws {
    let shared = Data([0xB0])
    let first = makeDTO(payloadType: .rawCustom, packetPayload: shared)
    let second = makeDTO(payloadType: .rawCustom, packetPayload: shared)
    let other = makeDTO(payloadType: .rawCustom, packetPayload: Data([0xB1]))
    try await withListeningHarness(entryLoader: { _ in [first, second, other] }) { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()

      viewModel.selectedEntry = first
      #expect(viewModel.selectedEntryArrivals.map(\.id) == [first.id, second.id])

      await harness.inject(payload: Data([0xB2]))
      try await waitUntil("Unrelated packet did not enter log") {
        viewModel.entries.count == 4
      }
      #expect(viewModel.selectedEntryArrivals.map(\.id) == [first.id, second.id])

      await harness.inject(payload: shared)
      try await waitUntil("Matching arrival did not update selectedEntryArrivals") {
        viewModel.selectedEntryArrivals.count == 3
      }

      viewModel.unsubscribe()
    }
  }

  @Test
  func `pruning the tapped entry keeps surviving sibling arrivals in selectedEntryArrivals`() async throws {
    let shared = Data([0xC0])
    let tapped = makeDTO(payloadType: .rawCustom, packetPayload: shared)
    let sibling = makeDTO(payloadType: .rawCustom, packetPayload: shared)
    let filler = (0..<(RxLogViewModel.maxEntries - 2)).map { index in
      makeDTO(packetPayload: Data([UInt8(index & 0xFF), UInt8((index >> 8) & 0xFF), 0x01]))
    }
    try await withListeningHarness(entryLoader: { _ in [sibling] + filler + [tapped] }) { harness in
      let viewModel = harness.viewModel
      await viewModel.subscribe()

      viewModel.selectedEntry = tapped
      #expect(Set(viewModel.selectedEntryArrivals.map(\.id)) == Set([sibling.id, tapped.id]))

      await harness.inject(payload: Data([0xEE]))
      try await waitUntil("Tapped entry was not pruned") {
        !viewModel.entries.contains { $0.id == tapped.id }
      }
      #expect(viewModel.selectedEntryArrivals.map(\.id) == [sibling.id])
      viewModel.unsubscribe()
    }
  }

  @Test
  func `RxLogFilter round-trips and falls back when storage is unusable`() {
    let (defaults, suiteName) = isolatedDefaults()
    defer { defaults.removePersistentDomain(forName: suiteName) }
    let viewModel = RxLogViewModel(defaults: defaults)
    viewModel.filter.route = .floodOnly
    viewModel.filter.decrypt = .failed
    viewModel.filter.setHidden(true, for: .ack)
    viewModel.filter.groupsArrivals = true

    let reloaded = RxLogViewModel(defaults: defaults)
    #expect(reloaded.filter.route == .floodOnly)
    #expect(reloaded.filter.decrypt == .failed)
    #expect(reloaded.filter.isHidden(.ack))
    #expect(reloaded.filter.groupsArrivals)

    defaults.set("", forKey: AppStorageKey.rxLogFilter.rawValue)
    #expect(RxLogViewModel(defaults: defaults).filter == RxLogFilter())

    defaults.set("{not-json", forKey: AppStorageKey.rxLogFilter.rawValue)
    #expect(RxLogViewModel(defaults: defaults).filter == RxLogFilter())

    let partial = #"{"route":"floodOnly"}"#
    let decoded = RxLogFilter(storageString: partial)
    #expect(decoded?.route == .floodOnly)
    #expect(decoded?.decrypt == .all)
    #expect(decoded?.groupsArrivals == false)
    #expect(decoded?.hiddenPayloadTypeRawValues.isEmpty == true)

    let unknownRoute = #"{"route":"sideways"}"#
    #expect(RxLogFilter(storageString: unknownRoute)?.route == .all)

    let unknownType = #"{"hiddenPayloadTypeRawValues":[4,250]}"#
    let kept = RxLogFilter(storageString: unknownType)
    #expect(kept?.hiddenPayloadTypeRawValues.contains(250) == true)
    #expect(kept?.hiddenPayloadTypes == [.advert])
  }

  // MARK: - Helpers

  @MainActor
  private final class HangingEntryLoad {
    private(set) var started = false
    private(set) var finished = false
    private var continuation: CheckedContinuation<[RxLogEntryDTO], Never>?

    func load() async -> [RxLogEntryDTO] {
      started = true
      let entries = await withCheckedContinuation { continuation = $0 }
      finished = true
      return entries
    }

    func complete(with entries: [RxLogEntryDTO] = []) {
      continuation?.resume(returning: entries)
      continuation = nil
    }
  }

  @MainActor
  private struct ListeningHarness {
    let container: TestRustContainer
    let manager: ConnectionManager
    let radio: TestRadioTransport
    let service: RxLogService
    let viewModel: RxLogViewModel
    let defaults: UserDefaults
    let suiteName: String

    func inject(payload: Data) async {
      let frame = Data([ResponseCode.logData.rawValue, 20, UInt8(bitPattern: Int8(-70)), 0x3D, 0x00]) + payload
      await radio.inject(frame)
    }

    func close() async {
      viewModel.unsubscribe()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
    }
  }

  private func withListeningHarness(
    entryLoader: (@MainActor (RxLogService) async -> [RxLogEntryDTO])? = nil,
    _ body: (ListeningHarness) async throws -> Void
  ) async throws {
    let (defaults, suiteName) = isolatedDefaults()
    let container = try TestRustContainer()
    let radio = TestRadioTransport()
    let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
    pairing.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: radio,
      pairing: pairing
    )
    do {
      _ = try await manager.connect(to: UUID())
      let services = try #require(manager.services)
      let service = services.rxLogService
      let viewModel = RxLogViewModel(defaults: defaults, entryLoader: entryLoader)
      viewModel.configure(
        rxLogService: { service },
        dataStore: { services.dataStore },
        radioID: { nil }
      )
      let harness = ListeningHarness(
        container: container,
        manager: manager,
        radio: radio,
        service: service,
        viewModel: viewModel,
        defaults: defaults,
        suiteName: suiteName
      )
      do {
        try await body(harness)
        await harness.close()
      } catch {
        await harness.close()
        throw error
      }
    } catch {
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suiteName)
      throw error
    }
  }

  private func isolatedDefaults() -> (UserDefaults, String) {
    let suiteName = "RxLog-\(UUID().uuidString)"
    guard let defaults = UserDefaults(suiteName: suiteName) else {
      preconditionFailure("Could not create UserDefaults suite \(suiteName)")
    }
    defaults.removePersistentDomain(forName: suiteName)
    return (defaults, suiteName)
  }

  private func rebuiltGroupCounts(_ entries: [RxLogEntryDTO]) -> [String: Int] {
    Dictionary(grouping: entries, by: \.packetHash).mapValues(\.count)
  }

  private func makeDTO(
    routeType: RouteType = .flood,
    payloadType: PayloadType = .unknown,
    pathLength: UInt8 = 0,
    pathNodes: [UInt8] = [],
    packetPayload: Data = Data(),
    channelName: String? = nil,
    fromContactName: String? = nil,
    decodedText: String? = nil
  ) -> RxLogEntryDTO {
    let parsed = ParsedRxLogData(
      snr: nil,
      rssi: nil,
      rawPayload: packetPayload,
      routeType: routeType,
      payloadType: payloadType,
      payloadVersion: 0,
      payloadTypeBits: payloadType.rawValue & 0x0F,
      transportCode: nil,
      pathLength: pathLength,
      pathNodes: pathNodes,
      packetPayload: packetPayload
    )
    return RxLogEntryDTO(
      radioID: UUID(),
      from: parsed,
      channelName: channelName,
      fromContactName: fromContactName,
      decodedText: decodedText
    )
  }

  private func makeContact(
    name: String,
    publicKey: Data,
    nickname: String? = nil,
    radioID: UUID = UUID()
  ) -> ContactDTO {
    ContactDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: publicKey,
      name: name,
      nodeType: .unknown(0),
      flags: 0,
      outPathLength: 0,
      outPath: Data(),
      lastAdvertTimestamp: 0,
      latitude: 0,
      longitude: 0,
      lastModified: 0,
      lastHeardTimestamp: nil,
      nickname: nickname,
      isBlocked: false,
      isMuted: false,
      isFavorite: false,
      lastMessageDate: nil,
      unreadCount: 0,
      ocvPreset: nil,
      customOCVArrayString: nil
    )
  }
}
