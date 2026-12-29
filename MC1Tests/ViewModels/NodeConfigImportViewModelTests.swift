import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("NodeConfigImportViewModel error localization")
@MainActor
struct NodeConfigImportViewModelTests {
  @Test
  func `A radio-out-of-range error maps to the localized field label and template`() {
    let message = NodeConfigServiceError.invalidRadioSettings(field: .frequency).userFacingMessage
    #expect(message == L10n.Settings.ConfigImport.Error.radioOutOfRange(
      L10n.Settings.ConfigImport.Field.frequency
    ))
  }

  @Test
  func `A position-coordinate error maps to the localized position template`() {
    let message = NodeConfigServiceError.invalidCoordinate(field: .positionLatitude).userFacingMessage
    #expect(message == L10n.Settings.ConfigImport.Error.positionInvalid(
      L10n.Settings.ConfigImport.Field.latitude
    ))
  }

  @Test
  func `A contact-coordinate error maps to the localized contact template with the contact name`() {
    let message = NodeConfigServiceError.invalidCoordinate(field: .contactLongitude(name: "C1")).userFacingMessage
    #expect(message == L10n.Settings.ConfigImport.Error.contactCoordinateInvalid(
      "C1", L10n.Settings.ConfigImport.Field.longitude
    ))
  }

  @Test
  func `A non-NodeConfigServiceError falls through to its localizedDescription`() {
    let error: any Error = URLError(.timedOut)
    #expect(error.userFacingMessage == error.localizedDescription)
  }

  @Test
  func `An invalid-out-path error maps to the localized template with the contact name`() {
    let message = NodeConfigServiceError.invalidOutPath(name: "X").userFacingMessage
    #expect(message == L10n.Settings.ConfigImport.Error.invalidOutPath("X"))
    #expect(message.contains("X"))
  }

  @Test
  func `A contact-capacity error maps to the localized template with the needed and available counts`() {
    let message = NodeConfigServiceError.contactCapacityExceeded(needed: 3, available: 1).userFacingMessage
    #expect(message == L10n.Settings.ConfigImport.Error.contactCapacityExceeded(3, 1))
  }

  @Test
  func `A cancellation message distinguishes a partial cancel from a clean one`() {
    #expect(NodeConfigImportViewModel.cancellationMessage(didApplyAnyWrite: true)
      == L10n.Settings.ConfigImport.cancelledPartial)
    #expect(NodeConfigImportViewModel.cancellationMessage(didApplyAnyWrite: false)
      == L10n.Settings.ConfigImport.cancelled)
  }

  @Test
  func `A failure message wraps the localized description only when a write already landed`() {
    let error = DummyError()
    let clean = error.userFacingMessage
    #expect(NodeConfigImportViewModel.failureMessage(for: error, didApplyAnyWrite: true)
      == L10n.Settings.ConfigImport.failedPartial(clean))
    #expect(NodeConfigImportViewModel.failureMessage(for: error, didApplyAnyWrite: false) == clean)
  }

  @Test
  func `a dismissed import and a preset leave live and stored RF on the final operation`() async throws {
    let eu = try #require(RadioPresets.all.first { $0.id == "eu-narrow" })
    let usa = try #require(RadioPresets.all.first { $0.id == "us-ca" })
    try await ConnectionLinkSwitchHarness.withHarness { env in
      let services = try #require(env.manager.services)
      let store = env.manager.persistenceStore
      let radioID = env.device.radioID

      _ = try await services.settingsService.applyRadioPresetVerified(usa)
      try await waitUntil("the preset event should reach the live device before import continues") {
        env.appState.connectedDevice?.frequency == usa.frequencyKHz
          && env.appState.connectedDevice?.appliedRadioPresetID == usa.id
      }

      await env.bluetooth.holdReplies(for: .setCoordinates)
      let viewModel = NodeConfigImportViewModel()
      viewModel.acceptInput(MeshCoreNodeConfig(
        radioSettings: .init(
          frequency: eu.frequencyKHz,
          bandwidth: eu.bandwidthHz,
          spreadingFactor: eu.spreadingFactor,
          codingRate: eu.codingRate,
          txPower: 20
        ),
        positionSettings: .init(latitude: "37.5", longitude: "-122.5")
      ), source: env.manager.currentConnection.map { NodeConfigImportViewModel.ImportSource($0) })
      viewModel.sections.positionSettings = true
      viewModel.sections.radioSettings = true

      viewModel.configure(
        nodeConfigService: { env.manager.services?.nodeConfigService },
        settingsService: { env.manager.services?.settingsService },
        connectedDevice: { env.appState.connectedDevice },
        connectionManager: env.manager
      )
      viewModel.prepareConfirmation()
      try await waitUntil("the import preview should be ready") {
        viewModel.showConfirmation || viewModel.errorMessage != nil
      }
      viewModel.applyConfig()
      try await waitUntil("import should park on its held coordinates write") {
        let held = await env.bluetooth.heldReplyCount(for: .setCoordinates) == 1
        return held && viewModel.isApplying
      }
      viewModel.handleDismissal()
      #expect(viewModel.isApplying)
      #expect(viewModel.importedConfig != nil)

      await env.bluetooth.releaseReplies(for: .setCoordinates)

      try await waitUntil("the import's radio observation should replace the preset") {
        if viewModel.errorMessage != nil { return true }
        return env.appState.connectedDevice?.frequency == eu.frequencyKHz
          && env.appState.connectedDevice?.appliedRadioPresetID == nil
          && !viewModel.isApplying
      }
      #expect(viewModel.errorMessage == nil)
      let stored = try #require(try await store.fetchDevice(radioID: radioID))
      #expect(stored.frequency == eu.frequencyKHz)
      #expect(stored.bandwidth == eu.bandwidthHz)
      #expect(stored.spreadingFactor == eu.spreadingFactor)
      #expect(stored.codingRate == eu.codingRate)
      #expect(stored.appliedRadioPresetID == nil)
      let liveInfo = try await services.settingsService.getSelfInfo()
      #expect(UInt32((liveInfo.radioFrequency * 1000).rounded()) == eu.frequencyKHz)
    }
  }
}

private struct DummyError: Error {}
