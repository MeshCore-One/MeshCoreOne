import Foundation
internal import MC1FFIBindings

public enum MeshSeqTextCleaner: Sendable {
  public static let nameMaxCodePoints = 32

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
