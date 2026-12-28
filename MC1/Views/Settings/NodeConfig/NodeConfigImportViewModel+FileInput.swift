import Foundation
import MC1Services
import OSLog

extension NodeConfigImportViewModel {
  func beginImport() {
    guard !isApplying else { return }
    let source = connectionManager?.currentConnection.map { ImportSource($0) }
    if inputSource != source {
      resetToFileSelection()
    }
  }

  /// File reads can wait on iCloud Drive, so decoding stays off the main actor.
  func parseFile(at url: URL) {
    guard !isApplying else { return }
    retireInputWork()
    state = state.editable
    errorMessage = nil
    let taskID = UUID()
    currentParseID = taskID
    let source = connectionManager?.currentConnection.map { ImportSource($0) }
    let didAccessSecurityScope = url.startAccessingSecurityScopedResource()
    parseTask = Task.detached(priority: .userInitiated) { [weak self, url, didAccessSecurityScope] in
      defer {
        if didAccessSecurityScope { url.stopAccessingSecurityScopedResource() }
      }
      do {
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        try Task.checkCancellation()
        let config = try JSONDecoder().decode(MeshCoreNodeConfig.self, from: data)
        try Task.checkCancellation()
        await self?.applyParseSuccess(config, for: taskID, source: source)
      } catch is CancellationError {
        return
      } catch {
        await self?.applyParseFailure(error, for: taskID)
      }
    }
  }

  private func applyParseSuccess(
    _ config: MeshCoreNodeConfig, for taskID: UUID, source: ImportSource?
  ) {
    guard currentParseID == taskID else { return }
    currentParseID = nil
    acceptInput(config, source: source)
  }

  func acceptInput(_ config: MeshCoreNodeConfig, source: ImportSource?) {
    guard !isApplying else { return }
    retireInputWork()
    let input = NodeConfigImportState.Input(id: UUID(), config: config, source: source)
    state = .preview(input)
    errorMessage = nil
    sections.nodeIdentity = config.name != nil || config.publicKey != nil || config.privateKey != nil
    sections.radioSettings = config.radioSettings != nil
    sections.positionSettings = config.positionSettings != nil && !(config.positionSettings?.isZero ?? true)
    sections.otherSettings = config.otherSettings != nil
    sections.channels = config.channels != nil
    sections.contacts = config.contacts != nil
  }

  private func applyParseFailure(_ error: Error, for taskID: UUID) {
    guard currentParseID == taskID else { return }
    currentParseID = nil
    errorMessage = error.userFacingMessage
    logger.error("Failed to parse config: \(error.localizedDescription)")
  }

  func loadCurrentDeviceState() async {
    guard let settingsService,
          let source = connectionManager?.currentConnection else { return }
    do {
      let info = try await settingsService.getSelfInfo()
      guard connectionManager?.isCurrent(source) == true else { return }
      currentName = info.name
      currentRadio = NodeConfigService.buildRadioSettings(from: info)
      currentPosition = MeshCoreNodeConfig.PositionSettings(latitude: String(info.latitude), longitude: String(info.longitude))
    } catch {
      logger.error("Failed to load device state: \(error.localizedDescription)")
    }
  }

  func handleDismissal() {
    retireInputWork()
    showFilePicker = false
    guard !isApplying else { return }
    resetToFileSelection()
  }

  func retireInputWork() {
    currentParseID = nil
    parseTask?.cancel()
    if case .preparing = state { state = state.editable }
    previewTask?.cancel()
    cancelConfirmation()
  }

  func resetToFileSelection() {
    guard !isApplying else { return }
    retireInputWork()
    state = .selectingFile
    errorMessage = nil
    sections = ConfigSections()
    currentName = nil
    currentRadio = nil
    currentPosition = nil
  }
}
