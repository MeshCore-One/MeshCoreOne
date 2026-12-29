import MC1Services
import SwiftUI

/// Fragment-level view that renders the reactions slot of a message bubble.
/// Wraps `ReactionBadgesView` with the offset and bottom padding the bubble
/// applies inline so the call site stays a single typed input.
struct ReactionsFragmentView: View {
  let items: [ReactionSummaryItem]
  let onSelect: (String?) -> Void

  var body: some View {
    ReactionBadgesView(
      items: items,
      onSelect: onSelect
    )
    .offset(y: -6)
    .padding(.bottom, -6)
  }
}
