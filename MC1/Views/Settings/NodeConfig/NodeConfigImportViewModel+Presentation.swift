import MC1Services
import SwiftUI

extension NodeConfigImportViewModel {
  var importedConfig: MeshCoreNodeConfig? {
    state.input?.config
  }

  var inputID: UUID? {
    state.input?.id
  }

  var inputSource: ImportSource? {
    state.input?.source
  }

  var isParsing: Bool {
    currentParseID != nil
  }

  var isPreparingConfirmation: Bool {
    if case .preparing = state { return true }
    return false
  }

  var isApplying: Bool {
    if case .applying = state { return true }
    return false
  }

  var importComplete: Bool {
    if case .completed = state { return true }
    return false
  }

  var confirmation: NodeConfigImportState.Confirmation? {
    guard case let .confirming(confirmation) = state else { return nil }
    return confirmation
  }

  var didApplyAnyWrite: Bool {
    state.application?.progress != nil
  }

  var applyProgress: Double {
    guard let progress = state.application?.progress else { return 0 }
    return Double(progress.current) / Double(max(1, progress.total))
  }

  var applyStepDescription: String {
    state.application?.progress.map { Self.description(for: $0.step) } ?? ""
  }

  private var hasOverwriteSections: Bool {
    let selectedSections: ConfigSections = if case let .config(preview) = confirmation {
      preview.sections
    } else {
      sections
    }
    return selectedSections.radioSettings || selectedSections.nodeIdentity || selectedSections.positionSettings
      || selectedSections.otherSettings || (selectedSections.channels && state.input?.channelsWouldOverwrite == true)
  }

  private var hasAdditiveSections: Bool {
    if case let .config(preview) = confirmation {
      return preview.sections.channels || preview.sections.contacts
    }
    return sections.channels || sections.contacts
  }

  var confirmTitle: String {
    switch (hasOverwriteSections, hasAdditiveSections) {
    case (false, true): L10n.Settings.ConfigImport.confirmTitleAdd
    case (true, false): L10n.Settings.ConfigImport.confirmTitleOverwrite
    default: L10n.Settings.ConfigImport.confirmTitle
    }
  }

  var confirmButtonRole: ButtonRole? {
    nil
  }

  var applyButtonLabel: String {
    switch (hasOverwriteSections, hasAdditiveSections) {
    case (false, true): L10n.Settings.ConfigImport.applyButtonAdd
    case (true, false): L10n.Settings.ConfigImport.applyButtonOverwrite
    default: L10n.Settings.ConfigImport.applyButton
    }
  }

  var confirmMessage: String {
    guard case let .config(preview) = confirmation else { return "" }
    switch (hasOverwriteSections, hasAdditiveSections) {
    case (false, true): return L10n.Settings.ConfigImport.confirmMessageAdd(preview.source.name)
    case (true, false): return L10n.Settings.ConfigImport.confirmMessageOverwrite(preview.source.name)
    case (true, true): return L10n.Settings.ConfigImport.confirmMessageMixed(preview.source.name)
    default: return L10n.Settings.ConfigImport.confirmMessage(preview.source.name)
    }
  }

  static func description(for step: ImportStep) -> String {
    switch step {
    case .position: L10n.Settings.ConfigImport.stepPosition
    case .otherParameters: L10n.Settings.ConfigImport.stepOtherParameters
    case .privateKey: L10n.Settings.ConfigImport.stepPrivateKey
    case .nodeName: L10n.Settings.ConfigImport.stepNodeName
    case .radioParameters: L10n.Settings.ConfigImport.stepRadioParameters
    case .txPower: L10n.Settings.ConfigImport.stepTxPower
    case let .channel(name): L10n.Settings.ConfigImport.stepChannel(name)
    case let .contact(name): L10n.Settings.ConfigImport.stepContact(name)
    }
  }

  static func cancellationMessage(didApplyAnyWrite: Bool) -> String {
    didApplyAnyWrite ? L10n.Settings.ConfigImport.cancelledPartial : L10n.Settings.ConfigImport.cancelled
  }

  static func failureMessage(for error: Error, didApplyAnyWrite: Bool) -> String {
    didApplyAnyWrite ? L10n.Settings.ConfigImport.failedPartial(error.userFacingMessage) : error.userFacingMessage
  }
}
