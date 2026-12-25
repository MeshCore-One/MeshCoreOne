import AppIntents
import MC1Services

/// Voice/Shortcuts intent to reset a contact's out path to flood, the same as the
/// contact detail's Reset Path button. The radio always takes the reset command,
/// even when the phone's copy already says flood: the radio can learn a route
/// while the app is in the background, before the phone's copy catches up, so
/// skipping the write would leave that learned route in place.
struct ResetRouteIntent: AppIntent {
  static let title = LocalizedStringResource("intent.resetRoute.title", table: "Tools")
  static let description = IntentDescription(
    LocalizedStringResource("intent.resetRoute.description", table: "Tools")
  )

  @available(iOS 26, *)
  static var supportedModes: IntentModes {
    .background
  }

  /// Changing how the radio routes to a contact is a write on the user's radio,
  /// so it must not run from a locked device.
  static let authenticationPolicy: IntentAuthenticationPolicy = .requiresAuthentication

  @Parameter(title: LocalizedStringResource("intent.resetRoute.param.contact", table: "Tools"))
  var contact: ContactTargetEntity

  @Dependency var bridge: IntentBridge

  static var parameterSummary: some ParameterSummary {
    Summary("Reset the route for \(\.$contact)", table: "Tools")
  }

  @MainActor
  func perform() async throws -> some IntentResult & ProvidesDialog {
    guard let appState = bridge.appState,
          appState.connectionManager.connectionState == .ready,
          let services = appState.services,
          let radioID = appState.currentRadioID else {
      throw IntentError.notConnected
    }
    let contacts = try await appState.connectionManager.persistenceStore.fetchContacts(radioID: radioID)
    guard let dto = resolveContactTargets(matching: [contact.id], radioID: radioID, in: contacts).first else {
      throw IntentError.invalidRecipient
    }
    do {
      try await services.contactService.resetPath(radioID: radioID, publicKey: dto.publicKey)
    } catch {
      throw Self.mapToIntentError(error)
    }
    // The reset writes the store without the in-app button's view refresh, so tell an open
    // chat (header route) and the contact lists, the same way a DM's flood fallback does.
    appState.messageEventStream.send(.routingChanged(contactID: dto.id, isFlood: true))
    appState.noteContactsChanged()
    return .result(dialog: IntentDialog(stringLiteral: Self.successDialog(contactName: dto.displayName)))
  }

  /// The spoken confirmation. Pure so it is unit-assertable without the framework's perform machinery.
  static func successDialog(contactName: String) -> String {
    L10n.Tools.Intent.ResetRoute.Dialog.reset(contactName)
  }

  /// Maps any error from the reset onto the localized `IntentError` surface so Siri never speaks a raw error.
  static func mapToIntentError(_ error: Error) -> IntentError {
    switch error {
    case let intentError as IntentError: intentError
    case let contactError as ContactServiceError: mapToIntentError(contactError)
    case let meshError as MeshCoreError: .sessionError(meshError)
    default: .resetRouteFailed
    }
  }

  /// Typed and exhaustive so a new contact service error cannot silently collapse to the wrong message.
  static func mapToIntentError(_ error: ContactServiceError) -> IntentError {
    switch error {
    case .notConnected, .syncInterrupted: .notConnected
    case .contactNotFound: .invalidRecipient
    case let .sessionError(meshError): .sessionError(meshError)
    case .sendFailed, .invalidResponse, .contactTableFull, .shareContactUnavailable,
         .removeFromWatchlistBeforeUnfavorite:
      .resetRouteFailed
    }
  }
}
