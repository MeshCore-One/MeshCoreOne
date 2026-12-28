import Foundation

public struct MeshSeqTokenMatch: Sendable {
  public let range: Range<String.Index>
  public let canonicalText: String
  public let rawPayload: Data
  public let summary: MeshSeqSummary

  public init(
    range: Range<String.Index>,
    canonicalText: String,
    rawPayload: Data,
    summary: MeshSeqSummary
  ) {
    self.range = range
    self.canonicalText = canonicalText
    self.rawPayload = rawPayload
    self.summary = summary
  }

  public func makeSummary() -> MeshSeqSummary {
    summary
  }
}
