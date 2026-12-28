import Foundation

public extension RegionScopeSemantics {
  static func isUnscoped(_ transportCode: Data) -> Bool {
    guard transportCode.count >= 2 else { return false }
    return transportCode.readUInt16LE(at: 0) == 0
  }
}
