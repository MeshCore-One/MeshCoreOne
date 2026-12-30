import Foundation

public struct OCVPatchValue: Sendable, Equatable, Hashable {
  public let preset: String?
  public let customArray: String?

  public init(preset: String?, customArray: String?) {
    self.preset = preset
    self.customArray = customArray
  }
}

public enum FieldPatch<Value: Sendable>: Sendable {
  case unchanged
  case clear
  case set(Value)
}

extension FieldPatch: Equatable where Value: Equatable {}
extension FieldPatch: Hashable where Value: Hashable {}
