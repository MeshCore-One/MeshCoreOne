import Foundation

public struct PendingRadioEraseDTO: Sendable, Identifiable, Equatable {
  public let radioID: UUID
  public let deviceID: UUID
  public let pairingID: UUID
  public let radioName: String
  public let isFactoryReset: Bool?

  public var id: UUID {
    radioID
  }
}
