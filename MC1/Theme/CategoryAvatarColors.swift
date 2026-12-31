import SwiftUI

/// Per-category avatar color overrides for the default theme; other themes derive
/// these from `IdentityGamut` to preserve WCAG AA contrast against theme surfaces.
struct CategoryAvatarColors: Equatable {
  let channel: Color
  let repeaterNode: Color
  let room: Color

  func color(for category: AvatarCategory) -> Color {
    switch category {
    case .channel: channel
    case .repeater: repeaterNode
    case .room: room
    }
  }
}
