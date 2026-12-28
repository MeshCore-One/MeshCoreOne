import Foundation
import MC1Services

/// The resolved, validated send target carried across isolation boundaries as a
/// Sendable DTO returned by `RustDataStore`.
enum MessageRecipient {
  case contact(ContactDTO)
  case channel(ChannelDTO)

  /// The radio the recipient was resolved against, used to confirm the live
  /// radio still owns it before enqueuing.
  var radioID: UUID {
    switch self {
    case let .contact(dto): dto.radioID
    case let .channel(dto): dto.radioID
    }
  }
}
