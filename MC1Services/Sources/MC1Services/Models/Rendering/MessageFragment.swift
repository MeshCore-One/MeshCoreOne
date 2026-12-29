import Foundation

/// Closed enum: each variant describes one row of content inside a bubble.
/// Adding a case forces every consumer to update.
///
/// The payload type for `.text` is `MessageTextPayload` rather than
/// `MessageText` because module `MC1` already exports a SwiftUI view named
/// `MessageText`.
public enum MessageFragment: Sendable, Hashable {
  case text(MessageTextPayload)
  case inlineImage(InlineImage)
  case mcoImage(MCOImageContent)
  case meshSeq(MeshSeqContent)
  case linkPreview(LinkPreviewFragmentState)
  case mapPreview(MapPreviewFragmentState)
  case malwareWarning(URL)
  case reactionSummary([ReactionSummaryItem])
}
