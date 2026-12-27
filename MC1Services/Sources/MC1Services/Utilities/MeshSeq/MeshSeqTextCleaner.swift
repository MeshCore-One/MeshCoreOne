import Foundation
internal import MC1FFIBindings

public enum MeshSeqTextCleaner: Sendable {
  public static let nameMaxCodePoints = 32

  static let tokenWhitespaceScalars: Set<UInt32> = {
    var set: Set<UInt32> = [
      0x0020, 0x0085, 0x00A0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000
    ]
    for scalar in 0x0009...0x000D {
      set.insert(UInt32(scalar))
    }
    for scalar in 0x2000...0x200A {
      set.insert(UInt32(scalar))
    }
    return set
  }()

  static let invisibleDroppedScalars: Set<UInt32> = {
    var set: Set<UInt32> = [0x200B, 0x200C, 0x200D, 0x2060, 0xFEFF]
    for scalar in 0x001C...0x001F {
      set.insert(UInt32(scalar))
    }
    return set
  }()

  static let droppedTextScalars: Set<UInt32> = tokenWhitespaceScalars.union(invisibleDroppedScalars)

  public static func cleanText(_ text: String) -> String {
    cleanMeshSeqText(text: text)
  }

  public static func cleanMessage(_ bytes: Data) -> String? {
    cleanMeshSeqMessage(bytes: bytes)
  }

  public static func cleanName(_ name: String) -> String {
    cleanMeshSeqName(name: name)
  }
}
