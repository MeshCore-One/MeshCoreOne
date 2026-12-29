import Foundation
import MC1Services

extension ChatViewModel {
  func enqueueChannel(_ envelope: ChannelMessageEnvelope) async throws {
    guard let messageService else {
      throw MessageServiceError.notConnected
    }
    try await messageService.enqueueChannel(envelope)
  }
}
