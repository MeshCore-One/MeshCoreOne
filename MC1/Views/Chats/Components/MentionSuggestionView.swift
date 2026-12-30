import MC1Services
import SwiftUI

/// Floating popup displaying mention suggestions
struct MentionSuggestionView: View {
  let suggestions: [MentionSuggestion]
  let onSelect: (MentionSuggestion) -> Void

  private let maxHeight: CGFloat = 200
  private let rowHeight: CGFloat = 48 // Avatar 32 + vertical padding 16
  private let maxSuggestions = 20

  private var visibleSuggestions: ArraySlice<MentionSuggestion> {
    suggestions.prefix(maxSuggestions)
  }

  private var contentHeight: CGFloat {
    let count = visibleSuggestions.count
    let dividerHeight: CGFloat = 1
    let totalHeight = CGFloat(count) * rowHeight + CGFloat(max(0, count - 1)) * dividerHeight
    return min(totalHeight, maxHeight)
  }

  var body: some View {
    ScrollView {
      LazyVStack(spacing: 0) {
        ForEach(visibleSuggestions) { suggestion in
          VStack(spacing: 0) {
            Button {
              onSelect(suggestion)
            } label: {
              MentionSuggestionRow(suggestion: suggestion)
            }
            .buttonStyle(.plain)

            if suggestion.id != visibleSuggestions.last?.id {
              Divider()
                .padding(.leading, 44)
            }
          }
        }
      }
    }
    .frame(height: contentHeight)
    .background(.regularMaterial)
    .clipShape(.rect(cornerRadius: 12))
    .shadow(color: .black.opacity(0.15), radius: 8, y: 2)
    .animation(.spring(response: 0.25, dampingFraction: 0.9), value: suggestions.count)
    .accessibilityLabel(L10n.Chats.Chats.Suggestions.accessibilityLabel)
  }
}
