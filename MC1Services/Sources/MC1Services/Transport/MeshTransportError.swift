import Foundation

public enum MeshTransportError: Error, Sendable, Equatable {
  case notConnected
  case connectionFailed(String)
  case sendFailed(String)
  case cancelledBeforeSubmission
  case deviceNotFound
  case serviceNotFound
  case characteristicNotFound
}
