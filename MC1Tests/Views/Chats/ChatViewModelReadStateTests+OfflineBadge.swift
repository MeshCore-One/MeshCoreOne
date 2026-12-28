import Foundation
@testable import MC1
@testable import MC1Services
import Testing

extension ChatViewModelReadStateTests {
  @Test(arguments: [
    AppStorageKey.notificationBadgeEnabled.rawValue, AppStorageKey.notifyContactMessages.rawValue,
    AppStorageKey.notifyChannelMessages.rawValue, AppStorageKey.notifyRoomMessages.rawValue
  ])
  func `offline row badge uses the view model preference suite`(disabledKey: String) async throws {
    let environment = try await makeEnvironment()
    defer { environment.cleanup() }
    environment.defaults.set(false, forKey: disabledKey)

    await environment.viewModel.setReadState(.room(environment.room), isRead: false)

    #expect(environment.recorder.badges == (disabledKey == AppStorageKey.notificationBadgeEnabled.rawValue ? [0] : [8]))
  }
}
