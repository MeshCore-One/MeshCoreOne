import Foundation

public struct PendingRadioEraseDTO: Sendable, Identifiable, Equatable {
  public let radioID: UUID
  public let bluetoothPeripheralID: UUID?
  public let radioName: String
  public let isFactoryReset: Bool?

  public var id: UUID {
    radioID
  }

  public init(
    radioID: UUID,
    bluetoothPeripheralID: UUID?,
    radioName: String,
    isFactoryReset: Bool?
  ) {
    self.radioID = radioID
    self.bluetoothPeripheralID = bluetoothPeripheralID
    self.radioName = radioName
    self.isFactoryReset = isFactoryReset
  }
}
