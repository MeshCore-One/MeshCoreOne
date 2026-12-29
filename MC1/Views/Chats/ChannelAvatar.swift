import MC1Services
import SwiftUI

struct ChannelAvatar: View {
  @Environment(\.appTheme) private var theme
  @Environment(\.colorScheme) private var colorScheme
  @Environment(\.colorSchemeContrast) private var colorSchemeContrast
  let kind: ChannelKind
  let size: CGFloat

  init(channel: ChannelDTO, size: CGFloat) {
    kind = channel.kind
    self.size = size
  }

  init(kind: ChannelKind, size: CGFloat) {
    self.kind = kind
    self.size = size
  }

  var body: some View {
    ZStack {
      Circle()
        .fill(fill)

      Image(systemName: symbolName)
        .font(.system(size: size * 0.4, weight: .bold))
        .foregroundStyle(glyph)
    }
    .frame(width: size, height: size)
  }

  private var symbolName: String {
    switch kind {
    case .public: "globe"
    case .hashtag: "number"
    case .private: "lock"
    }
  }

  private var fill: Color {
    theme.categoryAvatarColor(.channel, colorScheme: colorScheme, contrast: colorSchemeContrast)
  }

  private var glyph: Color {
    theme.avatarGlyphColor(
      forFill: fill,
      usesCategoryOverride: theme.usesCategoryAvatarOverride,
      colorScheme: colorScheme,
      contrast: colorSchemeContrast
    )
  }
}
