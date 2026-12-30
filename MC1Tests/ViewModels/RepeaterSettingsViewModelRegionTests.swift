import Foundation
@testable import MC1
@testable import MC1Services
import Testing

/// A successful `region put` stores `floodAllowed: true`. Firmware sets flags to 0 on put.
@Suite("RepeaterSettingsViewModel add region")
@MainActor
struct RepeaterSettingsRegionTests {
  @MainActor
  final class CommandRecorder {
    private(set) var commands: [String] = []
    var regionsResult: [RemoteRegionEntry] = [
      RemoteRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false)
    ]
    var defaultScopeResult: Result<RemoteDefaultScope, Error> = .success(.cleared)
    var putResult: Result<RemoteRegionMutationOutcome, Error> = .success(RemoteRegionMutationOutcome(savedToFlash: false))
    var floodResult: Result<RemoteRegionMutationOutcome, Error> = .success(RemoteRegionMutationOutcome(savedToFlash: false))
    var setDefaultResult: Result<RemoteDefaultScope, Error> = .success(.cleared)
    var removeResult: Result<RemoteRegionRemoveOutcome, Error> = .success(.removed(savedToFlash: false))
    var saveResult: Result<RemoteRegionMutationOutcome, Error> = .success(RemoteRegionMutationOutcome(savedToFlash: true))
    var regionsError: Error?
    var onSend: ((String) -> Void)?

    var regionOperations: RepeaterSettingsViewModel.RegionOperations {
      .init(
        fetchRegions: { _ in
          self.commands.append("region")
          self.onSend?("region")
          if let error = self.regionsError { throw error }
          return self.regionsResult
        },
        fetchDefaultScope: { _ in
          self.commands.append("region default")
          self.onSend?("region default")
          return try self.defaultScopeResult.get()
        },
        setRegionFlood: { _, name, allowFlood in
          let command = allowFlood ? "region allowf \(name)" : "region denyf \(name)"
          self.commands.append(command)
          self.onSend?(command)
          return try self.floodResult.get()
        },
        setRegionDefaultScope: { _, name in
          let command = "region default \(name ?? "<null>")"
          self.commands.append(command)
          self.onSend?(command)
          _ = try self.setDefaultResult.get()
          return name.map(RemoteDefaultScope.named) ?? .cleared
        },
        putRegion: { _, name, parentName in
          let command = parentName.map { "region put \(name) \($0)" } ?? "region put \(name)"
          self.commands.append(command)
          self.onSend?(command)
          return try self.putResult.get()
        },
        removeRegion: { _, name, _ in
          let command = "region remove \(name)"
          self.commands.append(command)
          self.onSend?(command)
          return try self.removeResult.get()
        },
        saveRegions: { _ in
          self.commands.append("region save")
          self.onSend?("region save")
          return try self.saveResult.get()
        }
      )
    }

    func resetCommands() {
      commands.removeAll()
    }
  }

  static let rootEntry = RemoteRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false)
  static func entry(_ name: String, parent: String? = "*", depth: Int = 1, floodAllowed: Bool = true) -> RemoteRegionEntry {
    RemoteRegionEntry(name: name, parentName: parent, depth: depth, floodAllowed: floodAllowed, isHome: false)
  }

  static func makeViewModel(
    recorder: CommandRecorder,
    firmwareVersion: String? = "v1.15.0"
  ) -> RepeaterSettingsViewModel {
    let viewModel = RepeaterSettingsViewModel()
    viewModel.regionOperations = recorder.regionOperations
    viewModel.helper.configure(
      session: .adminTarget(RemoteAdminTargetDTO(
        radioID: UUID(),
        publicKey: Data(repeating: 0x42, count: 32),
        name: "Test Repeater",
        role: .repeater,
        isConnected: true,
        permissionLevel: .admin
      )),
      sendCommand: { _, _, _ in "" },
      sendRawCommand: { _, _, _ in "" },
      typedOperations: nil
    )
    viewModel.helper.setNodeInfo(
      firmwareVersion: firmwareVersion,
      name: "Test Repeater",
      ownerInfo: nil
    )
    return viewModel
  }

  @Test
  func `firmware flood-allow put reply adds the region as flood allowed`() async throws {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()

    try await viewModel.addRegion(name: "Europe", parent: .unscoped)

    #expect(recorder.commands == ["region", "region put Europe"])
    #expect(viewModel.helper.errorMessage == nil)
    #expect(viewModel.regions.count == 2)
    #expect(viewModel.regions.last?.name == "Europe")
    #expect(viewModel.regions.last?.parentName == "*")
    #expect(viewModel.regions.last?.depth == 1)
    #expect(viewModel.regions.last?.floodAllowed == true)
    #expect(viewModel.hasUnsavedRegionChanges)

    await #expect(throws: RepeaterSettingsViewModel.AddRegionError.rejected) {
      try await viewModel.addRegion(name: "Europe", parent: .unscoped)
    }
  }

  @Test
  func `legacy OK put reply still adds the region as flood allowed`() async throws {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()

    try await viewModel.addRegion(name: "UK", parent: .unscoped)

    #expect(viewModel.regions.last?.name == "UK")
    #expect(viewModel.regions.last?.floodAllowed == true)
  }

  @Test
  func `empty name throws rejected`() async {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()

    await #expect(throws: RepeaterSettingsViewModel.AddRegionError.rejected) {
      try await viewModel.addRegion(name: "   ", parent: .unscoped)
    }
    #expect(recorder.commands == ["region"])
    #expect(viewModel.regions.map(\.name) == ["*"])
    #expect(viewModel.helper.errorMessage == nil)
    #expect(!viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `invalid name sets addFailed and does not send`() async {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()

    await #expect(throws: RepeaterSettingsViewModel.AddRegionError.rejected) {
      try await viewModel.addRegion(name: "my region", parent: .unscoped)
    }
    #expect(recorder.commands == ["region"])
    #expect(viewModel.regions.map(\.name) == ["*"])
    #expect(viewModel.helper.errorMessage == L10n.RemoteNodes.RemoteNodes.Settings.Regions.addFailed)
  }

  @Test
  func `non-OK put reply sets addFailed and does not append`() async {
    let recorder = CommandRecorder()
    recorder.putResult = .failure(RemoteNodeError.invalidResponse)
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()

    await #expect(throws: RepeaterSettingsViewModel.AddRegionError.rejected) {
      try await viewModel.addRegion(name: "Europe", parent: .unscoped)
    }
    #expect(recorder.commands == ["region", "region put Europe"])
    #expect(viewModel.regions.map(\.name) == ["*"])
    #expect(viewModel.helper.errorMessage == L10n.RemoteNodes.RemoteNodes.Settings.Regions.addFailed)
    #expect(!viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `addRegion with named parent sends put name parent`() async throws {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    viewModel.regions = [
      RepeaterRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "on", parentName: "*", depth: 1, floodAllowed: true, isHome: false)
    ]

    try await viewModel.addRegion(name: "gta", parent: .named("on"))

    #expect(recorder.commands.last == "region put gta on")
    #expect(viewModel.regions.last?.parentName == "on")
    #expect(viewModel.regions.last?.depth == 2)
    #expect(viewModel.regions.last?.floodAllowed == true)
    #expect(viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `named parent missing from tree throws rejected and does not send`() async {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    viewModel.regions = [
      RepeaterRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "on", parentName: "*", depth: 1, floodAllowed: true, isHome: false)
    ]

    await #expect(throws: RepeaterSettingsViewModel.AddRegionError.rejected) {
      try await viewModel.addRegion(name: "gta", parent: .named("nope"))
    }
    #expect(recorder.commands == ["region"])
    #expect(viewModel.regions.map(\.name) == ["*", "on"])
    #expect(viewModel.helper.errorMessage == L10n.RemoteNodes.RemoteNodes.Settings.Regions.addFailed)
    #expect(!viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `addRegion under Unscoped with no star row still appends`() async throws {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    viewModel.regions = []

    try await viewModel.addRegion(name: "Europe", parent: .unscoped)

    #expect(recorder.commands.last == "region put Europe")
    #expect(viewModel.regions.last?.parentName == "*")
    #expect(viewModel.regions.last?.depth == 1)
  }

  @Test
  func `addRegion inserts after grandchildren of the parent`() async throws {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    viewModel.regions = [
      RepeaterRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "on", parentName: "*", depth: 1, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "gta", parentName: "on", depth: 2, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "downtown", parentName: "gta", depth: 3, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "can", parentName: "*", depth: 1, floodAllowed: true, isHome: false)
    ]

    try await viewModel.addRegion(name: "ottawa", parent: .named("on"))

    #expect(viewModel.regions.map(\.name) == ["*", "on", "gta", "downtown", "ottawa", "can"])
  }

  @Test
  func `addRegion re-finds the parent after the put reply`() async throws {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    viewModel.regions = [
      RepeaterRegionEntry(name: "west", parentName: "*", depth: 1, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "on", parentName: "*", depth: 1, floodAllowed: true, isHome: false)
    ]

    try await viewModel.addRegion(name: "gta", parent: .named("on"))

    #expect(viewModel.regions.map(\.name) == ["west", "*", "on", "gta"])
    #expect(viewModel.regions.last?.parentName == "on")
    #expect(viewModel.regions.last?.depth == 2)
  }

  @Test
  func `addRegion uses live parent depth after the put reply`() async throws {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    viewModel.regions = [
      RepeaterRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "on", parentName: "*", depth: 1, floodAllowed: true, isHome: false)
    ]

    recorder.onSend = { command in
      guard command == "region put gta on" else { return }
      viewModel.regions = [
        RepeaterRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false),
        RepeaterRegionEntry(name: "can", parentName: "*", depth: 1, floodAllowed: true, isHome: false),
        RepeaterRegionEntry(name: "on", parentName: "can", depth: 2, floodAllowed: true, isHome: false)
      ]
    }

    try await viewModel.addRegion(name: "gta", parent: .named("on"))

    #expect(viewModel.regions.last?.name == "gta")
    #expect(viewModel.regions.last?.parentName == "on")
    #expect(viewModel.regions.last?.depth == 3)
  }

  @Test
  func `saveRegions after a truncated refetch still persists unsaved edits`() async throws {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()

    try await viewModel.addRegion(name: "Europe", parent: .unscoped)
    #expect(viewModel.hasUnsavedRegionChanges)
    #expect(viewModel.regionsLoaded)

    recorder.regionsResult = []
    await viewModel.fetchRegions()

    #expect(!viewModel.regionsLoaded)
    #expect(viewModel.regionsError)
    #expect(viewModel.hasUnsavedRegionChanges)
    #expect(viewModel.regions.map(\.name).contains("Europe"))

    recorder.resetCommands()
    await viewModel.saveRegions()

    #expect(recorder.commands == ["region save"])
    #expect(!viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `addRegion sends nothing when not loaded`() async {
    let recorder = CommandRecorder()
    let viewModel = Self.makeViewModel(recorder: recorder)

    await #expect(throws: RepeaterSettingsViewModel.AddRegionError.rejected) {
      try await viewModel.addRegion(name: "Europe", parent: .unscoped)
    }
    #expect(recorder.commands.isEmpty)
  }
}

@Suite("RepeaterSettingsViewModel region load guards")
@MainActor
struct RepeaterSettingsRegionLoadGuardTests {
  @Test
  func `fetchRegions does not mark loaded on empty parse`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = []
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)

    await viewModel.fetchRegions()

    #expect(!viewModel.regionsLoaded)
    #expect(viewModel.regionsError)
  }

  @Test
  func `fetchRegions empty parse after a successful load unloads and does not wipe`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)

    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    #expect(viewModel.regionsLoaded)
    #expect(viewModel.regions.map(\.name) == ["*", "duckburg"])
    #expect(viewModel.defaultScopeName == "duckburg")

    recorder.regionsResult = []
    await viewModel.fetchRegions()

    #expect(!viewModel.regionsLoaded)
    #expect(viewModel.regionsError)
    #expect(viewModel.regions.map(\.name) == ["*", "duckburg"])
    #expect(viewModel.defaultScopeLoaded)
    #expect(viewModel.defaultScopeName == "duckburg")

    recorder.resetCommands()
    await #expect(throws: RepeaterSettingsViewModel.AddRegionError.rejected) {
      try await viewModel.addRegion(name: "gta", parent: .unscoped)
    }
    await viewModel.setDefaultScope(name: nil)
    await viewModel.removeRegion(name: "duckburg")
    await viewModel.toggleRegionFlood(name: "duckburg")

    #expect(recorder.commands.isEmpty)
    #expect(viewModel.regions.map(\.name) == ["*", "duckburg"])
    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(viewModel.regions.first { $0.name == "duckburg" }?.floodAllowed == true)
  }
}

@Suite("RepeaterSettingsViewModel default scope")
@MainActor
struct RepeaterSettingsDefaultScopeTests {
  @Test
  func `fetchRegions does not send region default`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)

    await viewModel.fetchRegions()

    #expect(recorder.commands == ["region"])
    #expect(viewModel.regions.map(\.name) == ["*", "duckburg"])
    #expect(viewModel.defaultScopeName == nil)
    #expect(!viewModel.defaultScopeLoaded)
    #expect(!viewModel.regionsError)
  }

  @Test
  func `fetchDefaultScope reads the firmware default`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    recorder.resetCommands()

    await viewModel.fetchDefaultScope()

    #expect(recorder.commands == ["region default"])
    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(viewModel.defaultScopeLoaded)
    #expect(!viewModel.regionsError)
  }

  @Test
  func `fetchDefaultScope sends nothing before repeater v1_15`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(
      recorder: recorder,
      firmwareVersion: "v1.14.1"
    )
    await viewModel.fetchRegions()
    recorder.resetCommands()

    await viewModel.fetchDefaultScope()

    #expect(recorder.commands.isEmpty)
    #expect(!viewModel.supportsRegionDefaultScope)
    #expect(!viewModel.defaultScopeLoaded)
    #expect(viewModel.defaultScopeName == nil)
  }

  @Test
  func `fetchDefaultScope sends region default for CLI ver banner at v1_15`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(
      recorder: recorder,
      firmwareVersion: "MeshCore v1.15.0 (2025-04-18)"
    )
    await viewModel.fetchRegions()
    recorder.resetCommands()

    await viewModel.fetchDefaultScope()

    #expect(recorder.commands == ["region default"])
    #expect(viewModel.supportsRegionDefaultScope)
    #expect(viewModel.defaultScopeLoaded)
    #expect(viewModel.defaultScopeName == "duckburg")
  }

  @Test
  func `fetchDefaultScope sends nothing when firmware version is unknown`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(
      recorder: recorder,
      firmwareVersion: nil
    )
    await viewModel.fetchRegions()
    recorder.resetCommands()

    await viewModel.fetchDefaultScope()

    #expect(recorder.commands.isEmpty)
    #expect(!viewModel.supportsRegionDefaultScope)
    #expect(!viewModel.defaultScopeLoaded)
  }

  @Test
  func `setDefaultScope sends nothing before repeater v1_15`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(
      recorder: recorder,
      firmwareVersion: "v1.14.1"
    )
    await viewModel.fetchRegions()
    recorder.resetCommands()

    await viewModel.setDefaultScope(name: "duckburg")

    #expect(recorder.commands.isEmpty)
    #expect(viewModel.defaultScopeName == nil)
  }

  @Test
  func `removeRegion of current default skips clear before repeater v1_15`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(
      recorder: recorder,
      firmwareVersion: "v1.14.1"
    )
    await viewModel.fetchRegions()
    viewModel.defaultScopeName = "duckburg"
    recorder.resetCommands()

    await viewModel.removeRegion(name: "duckburg")

    #expect(recorder.commands == ["region remove duckburg"])
    #expect(viewModel.defaultScopeName == "duckburg")
  }

  @Test
  func `fetchDefaultScope treats firmware null as no default scope`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.defaultScopeResult = .success(.cleared)
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()

    await viewModel.fetchDefaultScope()

    #expect(viewModel.defaultScopeName == nil)
    #expect(viewModel.defaultScopeLoaded)
    #expect(!viewModel.regionsError)
  }

  @Test
  func `unparsed default reply does not fail the regions section`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.defaultScopeResult = .failure(RemoteNodeError.invalidResponse)
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)

    await viewModel.fetchRegions()

    #expect(viewModel.regions.map(\.name) == ["*"])
    #expect(viewModel.defaultScopeName == nil)
    #expect(!viewModel.defaultScopeLoaded)
    #expect(!viewModel.regionsError)

    await viewModel.fetchDefaultScope()

    #expect(viewModel.defaultScopeName == nil)
    #expect(!viewModel.defaultScopeLoaded)
    #expect(!viewModel.regionsError)
  }

  @Test
  func `unparsed default reply keeps the previous default scope`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()

    recorder.defaultScopeResult = .failure(RemoteNodeError.invalidResponse)
    await viewModel.fetchDefaultScope()

    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(viewModel.defaultScopeLoaded)
    #expect(!viewModel.regionsError)
  }

  @Test
  func `default-scope timeout keeps the previous value and does not fail regions`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()

    recorder.defaultScopeResult = .failure(RemoteNodeError.timeout)
    await viewModel.fetchDefaultScope()

    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(viewModel.defaultScopeLoaded)
    #expect(!viewModel.regionsError)
  }

  @Test
  func `setDefaultScope sends nothing when not loaded`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)

    await viewModel.setDefaultScope(name: "duckburg")

    #expect(recorder.commands.isEmpty)
    #expect(viewModel.defaultScopeName == nil)
  }

  @Test
  func `setDefaultScope sends region default and does not mark unsaved`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg", floodAllowed: false)
    ]
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.setDefaultScope(name: "duckburg")

    #expect(recorder.commands == ["region default duckburg"])
    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(!viewModel.hasUnsavedRegionChanges)
    #expect(viewModel.regions.first { $0.name == "duckburg" }?.floodAllowed == true)
    #expect(viewModel.helper.errorMessage == nil)
  }

  @Test
  func `setDefaultScope nil sends firmware null token`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.setDefaultScope(name: nil)

    #expect(recorder.commands == ["region default <null>"])
    #expect(viewModel.defaultScopeName == nil)
    #expect(!viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `setDefaultScope non-matching reply leaves the current value`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    recorder.setDefaultResult = .failure(RemoteNodeError.invalidResponse)
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.setDefaultScope(name: "nope")

    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(viewModel.helper.errorMessage == L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion)
  }

  @Test
  func `setDefaultScope does not send wildcard`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.setDefaultScope(name: RepeaterRegionEntry.unscopedName)

    #expect(recorder.commands.isEmpty)
    #expect(viewModel.defaultScopeName == "duckburg")
  }

  @Test
  func `setDefaultScope same value is a no-op`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.setDefaultScope(name: "duckburg")

    #expect(recorder.commands.isEmpty)
  }

  @Test
  func `removeRegion sends nothing when not loaded`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    viewModel.regions = [
      RepeaterRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "duckburg", parentName: "*", depth: 1, floodAllowed: true, isHome: false)
    ]

    await viewModel.removeRegion(name: "duckburg")

    #expect(recorder.commands.isEmpty)
    #expect(viewModel.regions.map(\.name) == ["*", "duckburg"])
  }

  @Test
  func `toggleRegionFlood re-finds by name after the reply`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    recorder.resetCommands()

    recorder.onSend = { command in
      guard command == "region denyf duckburg" else { return }
      viewModel.regions = [
        RepeaterRegionEntry(
          name: "duckburg", parentName: "*", depth: 1, floodAllowed: true, isHome: false
        ),
        RepeaterRegionEntry(
          name: "other", parentName: "*", depth: 1, floodAllowed: true, isHome: false
        )
      ]
    }

    await viewModel.toggleRegionFlood(name: "duckburg")

    #expect(viewModel.regions.first { $0.name == "duckburg" }?.floodAllowed == false)
    #expect(viewModel.regions.first { $0.name == "other" }?.floodAllowed == true)
    #expect(viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `toggleRegionFlood does not trap when the row is gone after await`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()

    recorder.onSend = { command in
      guard command.hasPrefix("region denyf") else { return }
      viewModel.regions = [
        RepeaterRegionEntry(
          name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false
        )
      ]
    }

    await viewModel.toggleRegionFlood(name: "duckburg")

    #expect(viewModel.regions.map(\.name) == ["*"])
    #expect(viewModel.helper.errorMessage == nil)
    #expect(!viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `toggleRegionFlood sends nothing when not loaded`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    viewModel.regions = [
      RepeaterRegionEntry(name: "*", parentName: nil, depth: 0, floodAllowed: true, isHome: false),
      RepeaterRegionEntry(name: "duckburg", parentName: "*", depth: 1, floodAllowed: true, isHome: false)
    ]

    await viewModel.toggleRegionFlood(name: "duckburg")

    #expect(recorder.commands.isEmpty)
    #expect(viewModel.regions.first { $0.name == "duckburg" }?.floodAllowed == true)
    #expect(!viewModel.hasUnsavedRegionChanges)
  }

  @Test
  func `removeRegion of current default sends remove then default clear`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.removeRegion(name: "duckburg")

    #expect(recorder.commands == ["region remove duckburg", "region default <null>"])
    #expect(viewModel.regions.map(\.name) == ["*"])
    #expect(viewModel.defaultScopeName == nil)
    #expect(viewModel.hasUnsavedRegionChanges)
    #expect(viewModel.helper.errorMessage == nil)
    #expect(!viewModel.helper.isApplying)
  }

  @Test
  func `removeRegion of current default keeps the name when trailing clear fails`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    recorder.setDefaultResult = .failure(RemoteNodeError.invalidResponse)
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.removeRegion(name: "duckburg")

    #expect(recorder.commands == ["region remove duckburg", "region default <null>"])
    #expect(viewModel.regions.map(\.name) == ["*"])
    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(viewModel.defaultScopeLoaded)
    #expect(viewModel.hasUnsavedRegionChanges)
    #expect(viewModel.helper.errorMessage == L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion)
    #expect(!viewModel.helper.isApplying)
  }

  @Test
  func `removeRegion of current default does not send default clear when remove is rejected`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    recorder.removeResult = .success(.notEmpty)
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.removeRegion(name: "duckburg")

    #expect(recorder.commands == ["region remove duckburg"])
    #expect(viewModel.regions.map(\.name) == ["*", "duckburg"])
    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(!viewModel.hasUnsavedRegionChanges)
    #expect(viewModel.helper.errorMessage == L10n.RemoteNodes.RemoteNodes.Settings.Regions.notEmpty)
  }

  @Test
  func `removeRegion of a different region does not send region default`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("duckburg"),
      RepeaterSettingsRegionTests.entry("goosetown")
    ]
    recorder.defaultScopeResult = .success(.named("duckburg"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.removeRegion(name: "goosetown")

    #expect(recorder.commands == ["region remove goosetown"])
    #expect(viewModel.defaultScopeName == "duckburg")
    #expect(viewModel.regions.map(\.name) == ["*", "duckburg"])
  }

  @Test
  func `removeRegion of a parent maps not empty and does not drop the row`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("on"),
      RepeaterSettingsRegionTests.entry("gta", parent: "on", depth: 2)
    ]
    recorder.removeResult = .success(.notEmpty)
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    recorder.resetCommands()

    await viewModel.removeRegion(name: "on")

    #expect(recorder.commands == ["region remove on"])
    #expect(viewModel.regions.map(\.name) == ["*", "on", "gta"])
    #expect(viewModel.helper.errorMessage == L10n.RemoteNodes.RemoteNodes.Settings.Regions.notEmpty)
  }

  @Test
  func `removeRegion of nested non-default does not send region default`() async {
    let recorder = RepeaterSettingsRegionTests.CommandRecorder()
    recorder.regionsResult = [
      RepeaterSettingsRegionTests.rootEntry,
      RepeaterSettingsRegionTests.entry("on"),
      RepeaterSettingsRegionTests.entry("gta", parent: "on", depth: 2)
    ]
    recorder.defaultScopeResult = .success(.named("on"))
    let viewModel = RepeaterSettingsRegionTests.makeViewModel(recorder: recorder)
    await viewModel.fetchRegions()
    await viewModel.fetchDefaultScope()
    recorder.resetCommands()

    await viewModel.removeRegion(name: "gta")

    #expect(recorder.commands == ["region remove gta"])
    #expect(viewModel.defaultScopeName == "on")
  }
}
