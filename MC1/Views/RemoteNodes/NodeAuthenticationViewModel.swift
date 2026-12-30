import CoreLocation
import MC1Services
import OSLog
import SwiftUI

private let logger = Logger(subsystem: "com.mc1", category: "NodeAuthenticationViewModel")

@Observable
@MainActor
final class NodeAuthenticationViewModel {
  struct Dependencies {
    let roomServerService: @MainActor () -> RoomServerService?
    let remoteNodeService: @MainActor () -> RemoteNodeService?
    let repeaterAdminService: @MainActor () -> RepeaterAdminService?
    let contactService: @MainActor () -> ContactService?
    let dataStore: @MainActor () -> PersistenceStore?
    let connectionGeneration: @MainActor () -> UUID?
    let bestAvailableLocation: @MainActor () -> CLLocation?
  }

  private static let maxPasswordBytes = ProtocolLimits.maxRemotePasswordBytes

  let role: RemoteNodeRole
  let requireAdmin: Bool

  var currentContact: ContactDTO
  var password: String = ""
  var rememberPassword = true
  var useFloodRouting: Bool
  var didManualReset = false
  var isRetryingViaFlood = false
  var isAuthenticating = false
  var errorMessage: String?
  var pathViewModel = NodeAuthPathViewModel()

  private(set) var authenticationTask: Task<Void, Never>?
  private var authEpoch = Epoch()

  private var roomServerServiceProvider: @MainActor () -> RoomServerService? = { nil }
  private var remoteNodeServiceProvider: @MainActor () -> RemoteNodeService? = { nil }
  private var repeaterAdminServiceProvider: @MainActor () -> RepeaterAdminService? = { nil }
  private var contactServiceProvider: @MainActor () -> ContactService? = { nil }
  private var dataStoreProvider: @MainActor () -> PersistenceStore? = { nil }
  private var connectionGenerationProvider: @MainActor () -> UUID? = { nil }
  private var bestAvailableLocationProvider: @MainActor () -> CLLocation? = { nil }

  private var roomServerService: RoomServerService? {
    roomServerServiceProvider()
  }

  private var remoteNodeService: RemoteNodeService? {
    remoteNodeServiceProvider()
  }

  private var repeaterAdminService: RepeaterAdminService? {
    repeaterAdminServiceProvider()
  }

  private var contactService: ContactService? {
    contactServiceProvider()
  }

  private var dataStore: PersistenceStore? {
    dataStoreProvider()
  }

  private var connectionGeneration: UUID? {
    connectionGenerationProvider()
  }

  private var bestAvailableLocation: CLLocation? {
    bestAvailableLocationProvider()
  }

  init(contact: ContactDTO, role: RemoteNodeRole, requireAdmin: Bool) {
    currentContact = contact
    self.role = role
    self.requireAdmin = requireAdmin
    useFloodRouting = contact.isFloodRouted
  }

  func configure(_ dependencies: Dependencies) {
    roomServerServiceProvider = dependencies.roomServerService
    remoteNodeServiceProvider = dependencies.remoteNodeService
    repeaterAdminServiceProvider = dependencies.repeaterAdminService
    contactServiceProvider = dependencies.contactService
    dataStoreProvider = dependencies.dataStore
    connectionGenerationProvider = dependencies.connectionGeneration
    bestAvailableLocationProvider = dependencies.bestAvailableLocation
  }

  static func shouldShowWaitingForRadio(
    isAuthenticating: Bool,
    isRetryingViaFlood: Bool
  ) -> Bool {
    isAuthenticating && !isRetryingViaFlood
  }

  var isWaitingForRadio: Bool {
    Self.shouldShowWaitingForRadio(
      isAuthenticating: isAuthenticating,
      isRetryingViaFlood: isRetryingViaFlood
    )
  }

  var secretScope: RemoteSecretScope {
    role == .roomServer ? .roomMember : .remoteAdmin
  }

  func loadSavedCredentials() async {
    guard let generation = connectionGeneration, let remoteNodeService else { return }
    if let saved = await remoteNodeService.retrievePassword(
      forContact: currentContact,
      scope: secretScope
    ) {
      guard accepts(generation: generation), password.isEmpty, !isAuthenticating else { return }
      password = saved
    }
  }

  func loadResolvedPath() async {
    guard !currentContact.isFloodRouted, currentContact.pathHopCount > 0,
          let generation = connectionGeneration else { return }
    await pathViewModel.load(
      contact: currentContact,
      dataStore: dataStore,
      radioID: currentContact.radioID,
      userLocation: bestAvailableLocation,
      isCurrent: { [self] in accepts(generation: generation) }
    )
  }

  func cancelAuthentication() {
    authEpoch.bump()
    authenticationTask?.cancel()
    authenticationTask = nil
    isAuthenticating = false
    isRetryingViaFlood = false
  }

  func authenticate(onSuccess: @escaping @MainActor (AuthenticatedRemoteNode) -> Void) {
    guard password.utf8.count <= Self.maxPasswordBytes else {
      errorMessage = RemoteNodeError.invalidPasswordLength.userFacingMessage
      return
    }
    guard let generation = connectionGeneration else {
      errorMessage = RemoteNodeError.notConnected.userFacingMessage
      return
    }
    let submittedPassword = password
    let submittedRememberPassword = rememberPassword
    cancelAuthentication()
    let ticket = authEpoch.ticket()
    errorMessage = nil
    isAuthenticating = true

    authenticationTask = Task {
      await runAuthentication(
        generation: generation,
        submittedPassword: submittedPassword,
        submittedRememberPassword: submittedRememberPassword,
        ticket: ticket,
        onSuccess: onSuccess
      )
    }
  }

  private func runAuthentication(
    generation: UUID,
    submittedPassword: String,
    submittedRememberPassword: Bool,
    ticket: Epoch.Ticket,
    onSuccess: @MainActor (AuthenticatedRemoteNode) -> Void
  ) async {
    do {
      guard accepts(generation: generation, ticket: ticket) else { return }

      let pathLength: UInt8
      if useFloodRouting, !currentContact.isFloodRouted, !didManualReset {
        guard let contactService else { throw RemoteNodeError.notConnected }
        try await contactService.resetPath(
          radioID: currentContact.radioID,
          publicKey: currentContact.publicKey
        )
        didManualReset = true
        if accepts(generation: generation, ticket: ticket),
           let liveContactService = self.contactService,
           let fresh = try? await liveContactService.getContact(
             radioID: currentContact.radioID,
             publicKey: currentContact.publicKey
           ),
           accepts(generation: generation, ticket: ticket) {
          currentContact = fresh
        }
        guard accepts(generation: generation, ticket: ticket) else { return }
        pathLength = ProtocolLimits.floodPathSentinel
      } else if useFloodRouting || didManualReset {
        pathLength = ProtocolLimits.floodPathSentinel
      } else {
        pathLength = currentContact.outPathLength
      }

      let session: AuthenticatedRemoteNode
      do {
        session = try await performLogin(
          generation: generation,
          password: submittedPassword,
          rememberPassword: submittedRememberPassword,
          ticket: ticket,
          pathLength: pathLength
        )
      } catch {
        if !(error is CancellationError),
           pathLength != ProtocolLimits.floodPathSentinel,
           accepts(generation: generation, ticket: ticket),
           let liveContactService = contactService,
           let fresh = try? await liveContactService.getContact(
             radioID: currentContact.radioID,
             publicKey: currentContact.publicKey
           ),
           accepts(generation: generation, ticket: ticket) {
          currentContact = fresh
          await pathViewModel.load(
            contact: fresh,
            dataStore: dataStore,
            radioID: fresh.radioID,
            userLocation: bestAvailableLocation,
            isCurrent: { [self] in accepts(generation: generation, ticket: ticket) }
          )
        }
        throw error
      }

      guard accepts(generation: generation, ticket: ticket) else { return }
      authenticationTask = nil
      isAuthenticating = false
      isRetryingViaFlood = false
      onSuccess(session)
    } catch is CancellationError {
      guard accepts(generation: generation, ticket: ticket) else { return }
      cancelAuthentication()
    } catch RemoteNodeError.timeout {
      guard accepts(generation: generation, ticket: ticket) else { return }
      cancelAuthentication()
      errorMessage = L10n.RemoteNodes.RemoteNodes.Auth.noReply
    } catch {
      guard accepts(generation: generation, ticket: ticket) else { return }
      cancelAuthentication()
      if role == .sensor, requireAdmin, case RemoteNodeError.permissionDenied = error {
        errorMessage = L10n.RemoteNodes.RemoteNodes.Sensor.adminRequired
      } else {
        errorMessage = error.userFacingMessage
      }
    }
  }

  private func performLogin(
    generation: UUID,
    password: String,
    rememberPassword: Bool,
    ticket: Epoch.Ticket,
    pathLength: UInt8
  ) async throws -> AuthenticatedRemoteNode {
    guard accepts(generation: generation, ticket: ticket) else { throw CancellationError() }
    let onRetryingViaFlood: @Sendable () -> Void = { [weak self] in
      Task { @MainActor in
        guard let self, self.accepts(generation: generation, ticket: ticket) else { return }
        self.isRetryingViaFlood = true
      }
    }
    switch role {
    case .roomServer:
      guard let roomServerService else { throw RemoteNodeError.notConnected }
      return try await .room(roomServerService.joinRoom(
        radioID: currentContact.radioID,
        contact: currentContact,
        password: password,
        rememberPassword: rememberPassword,
        pathLength: pathLength,
        onRetryingViaFlood: onRetryingViaFlood
      ))
    case .sensor:
      guard let remoteNodeService else { throw RemoteNodeError.notConnected }
      return try await .adminTarget(remoteNodeService.connectSensor(
        radioID: currentContact.radioID,
        contact: currentContact,
        password: password,
        rememberPassword: rememberPassword,
        requireAdmin: requireAdmin,
        pathLength: pathLength,
        onRetryingViaFlood: onRetryingViaFlood
      ))
    case .repeater:
      guard let repeaterAdminService else { throw RemoteNodeError.notConnected }
      return try await .adminTarget(repeaterAdminService.connectAsAdmin(
        radioID: currentContact.radioID,
        contact: currentContact,
        password: password,
        rememberPassword: rememberPassword,
        pathLength: pathLength,
        onRetryingViaFlood: onRetryingViaFlood
      ))
    }
  }

  private func accepts(generation: UUID, ticket: Epoch.Ticket? = nil) -> Bool {
    !Task.isCancelled && connectionGeneration == generation && (ticket?.isCurrent(in: authEpoch) ?? true)
  }
}
