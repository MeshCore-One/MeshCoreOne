import Foundation
import MC1Services

extension ChatViewModel {
  func enqueueChannel(_ envelope: ChannelMessageEnvelope) async throws {
    guard let queue = chatSendQueueServiceProvider() else {
      throw ChatSendQueueServiceError.notConnected
    }
    try await queue.enqueueChannel(envelope)
  }
}
