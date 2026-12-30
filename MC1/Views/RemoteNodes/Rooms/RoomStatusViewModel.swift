import MC1Services
import SwiftUI

/// ViewModel for room server status display
@Observable
@MainActor
final class RoomStatusViewModel {
  // MARK: - Shared Helper

  var helper = NodeStatusViewModel()
  private var statusEpoch = Epoch()

  func reset() {
    statusEpoch.bump()
    helper.status = nil
    helper.statusSectionError = nil
    helper.isLoadingStatus = false
  }

  // MARK: - Dependencies

  private var roomAdminServiceProvider: @MainActor () -> RoomAdminService? = { nil }
  var roomAdminService: RoomAdminService? {
    roomAdminServiceProvider()
  }

  // MARK: - Initialization

  init() {}

  /// Nil services mirror a disconnected state; requests then no-op.
  func configure(
    roomAdminService: @escaping @MainActor () -> RoomAdminService?,
    contactService: @escaping @MainActor () -> ContactService?,
    dataStore: @escaping @MainActor () -> PersistenceStore?
  ) {
    roomAdminServiceProvider = roomAdminService
    helper.configure(
      contactService: contactService,
      dataStore: dataStore
    )
  }

  // MARK: - Status

  func requestStatus(for session: RoomMembershipDTO) async {
    guard let roomAdminService else { return }
    if helper.session == nil { helper.session = .room(session) }

    statusEpoch.bump()
    let ticket = statusEpoch.ticket()
    await helper.runRetryingSectionRequest(
      operationName: "status",
      setLoading: { self.helper.isLoadingStatus = $0 },
      setError: { self.helper.statusSectionError = $0 },
      operation: { [roomAdminService] in
        try await roomAdminService.requestStatus(sessionID: session.id, priority: .interactive)
      },
      onSuccess: { [ticket] response in
        guard ticket.isCurrent(in: self.statusEpoch) else { return }
        await self.handleStatusResponse(response)
      }
    )
  }

  private func handleStatusResponse(_ response: RemoteNodeStatus) async {
    await helper.handleStatusResponse(
      response,
      postedCount: response.roomServerPostedCount,
      postPushCount: response.roomServerPostPushCount
    )
  }

  // MARK: - Telemetry

  func requestTelemetry(for session: RoomMembershipDTO) async {
    guard let roomAdminService else { return }
    if helper.session == nil { helper.session = .room(session) }

    await helper.runRetryingSectionRequest(
      operationName: "telemetry",
      setLoading: { self.helper.isLoadingTelemetry = $0 },
      setError: { self.helper.telemetrySectionError = $0 },
      operation: { [roomAdminService] in
        try await roomAdminService.requestTelemetry(sessionID: session.id, priority: .interactive)
      },
      onSuccess: { await self.helper.handleTelemetryResponse($0) }
    )
  }

  // MARK: - Room-Only Display

  var postsReceivedDisplay: String {
    guard let count = helper.status?.roomServerPostedCount else { return NodeStatusViewModel.emDash }
    return count.formatted()
  }

  var postsPushedDisplay: String {
    guard let count = helper.status?.roomServerPostPushCount else { return NodeStatusViewModel.emDash }
    return count.formatted()
  }
}
