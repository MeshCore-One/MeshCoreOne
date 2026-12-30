import Foundation
import MC1Services

/// Sensor, repeater, and room admin models, kept until the radio resets.
@MainActor
final class RemoteAdminWorkspaces {
  struct RepeaterModels {
    let settings: RepeaterSettingsViewModel
    let status: RepeaterStatusViewModel
    let cli: NodeCLIViewModel
    fileprivate let session: RemoteAdminTargetDTO
  }

  struct RoomModels {
    let settings: RoomSettingsViewModel
    let status: RoomStatusViewModel
    let cli: NodeCLIViewModel
    fileprivate let session: RoomMembershipDTO
  }

  struct SensorModels {
    let settings: SensorSettingsViewModel
    let cli: NodeCLIViewModel
    fileprivate let session: RemoteAdminTargetDTO
  }

  private struct Key: Hashable {
    var radioID: UUID
    var publicKey: Data
  }

  private var repeaters: [Key: RepeaterModels] = [:]
  private var sensors: [Key: SensorModels] = [:]
  private var rooms: [Key: RoomModels] = [:]

  func repeater(for session: RemoteAdminTargetDTO) -> RepeaterModels {
    let key = Key(radioID: session.radioID, publicKey: session.publicKey)
    if let existing = repeaters[key] {
      return existing
    }
    let created = RepeaterModels(
      settings: RepeaterSettingsViewModel(),
      status: RepeaterStatusViewModel(),
      cli: NodeCLIViewModel(),
      session: session
    )
    repeaters[key] = created
    return created
  }

  func room(for session: RoomMembershipDTO) -> RoomModels {
    let key = Key(radioID: session.radioID, publicKey: session.publicKey)
    if let existing = rooms[key] {
      return existing
    }
    let created = RoomModels(
      settings: RoomSettingsViewModel(),
      status: RoomStatusViewModel(),
      cli: NodeCLIViewModel(),
      session: session
    )
    rooms[key] = created
    return created
  }

  func sensor(for session: RemoteAdminTargetDTO) -> SensorModels {
    let key = Key(radioID: session.radioID, publicKey: session.publicKey)
    if let existing = sensors[key] { return existing }
    let created = SensorModels(settings: SensorSettingsViewModel(), cli: NodeCLIViewModel(), session: session)
    sensors[key] = created
    return created
  }

  @discardableResult
  func configureSensor(
    for session: RemoteAdminTargetDTO,
    remoteNodeService: @escaping @MainActor () -> RemoteNodeService?,
    dataStore: @escaping @MainActor () -> PersistenceStore?,
    connectionState: @escaping @MainActor () -> DeviceConnectionState
  ) -> SensorModels {
    let models = sensor(for: session)
    if !models.settings.isBound(to: remoteNodeService()) { models.cli.reset() }
    models.settings.configure(session: session, remoteNodeService: remoteNodeService,
                              dataStore: dataStore, connectionState: connectionState)
    models.cli.configure(sessionName: session.name, remoteTarget: .sensor) { [weak settings = models.settings] command, timeout in
      guard let settings else { throw RemoteNodeError.notConnected }
      return try await settings.sendRawCommand(command, timeout: timeout)
    }
    return models
  }

  func resetAllOnTerminalDisconnect() {
    for models in repeaters.values {
      models.settings.reset()
      models.status.reset()
      models.cli.reset()
    }
    for models in rooms.values {
      models.settings.reset()
      models.status.reset()
      models.cli.reset()
    }
    for models in sensors.values {
      models.settings.reset()
      models.cli.reset()
    }
    sensors.removeAll()
    repeaters.removeAll()
    rooms.removeAll()
  }
}
