import Foundation
@testable import MC1Services
import os
import Security
import Testing
import UserNotifications

@Suite("KeychainService locked-device classification and update-first persistence")
struct KeychainServiceTests {
  private final class FakeKeychainStore: @unchecked Sendable {
    private struct State {
      var entries: [String: Data] = [:]
      var sleepCalls = 0
      var deleteCalls = 0
      var updateCalls = 0
      var addCalls = 0
      var nextUpdateStatus: OSStatus?
      var nextAddStatus: OSStatus?
      var nextCopyStatus: OSStatus?
      var nextDeleteStatus: OSStatus?
    }

    private let lock = OSAllocatedUnfairLock(initialState: State())

    func client() -> KeychainService.Client {
      KeychainService.Client(
        copyMatching: { service, account, returnData in
          let key = "\(service)|\(account)"
          return self.lock.withLock { state in
            if let overrideStatus = state.nextCopyStatus {
              state.nextCopyStatus = nil
              return (overrideStatus, nil)
            }
            guard let data = state.entries[key] else {
              return (errSecItemNotFound, nil)
            }
            return (errSecSuccess, returnData ? data : nil)
          }
        },
        add: { service, account, data in
          let key = "\(service)|\(account)"
          return self.lock.withLock { state in
            state.addCalls += 1
            if let overrideStatus = state.nextAddStatus {
              state.nextAddStatus = nil
              return overrideStatus
            }
            if state.entries[key] != nil {
              return errSecDuplicateItem
            }
            state.entries[key] = data
            return errSecSuccess
          }
        },
        update: { service, account, data in
          let key = "\(service)|\(account)"
          return self.lock.withLock { state in
            state.updateCalls += 1
            if let overrideStatus = state.nextUpdateStatus {
              state.nextUpdateStatus = nil
              return overrideStatus
            }
            guard state.entries[key] != nil else {
              return errSecItemNotFound
            }
            state.entries[key] = data
            return errSecSuccess
          }
        },
        delete: { service, account in
          let key = "\(service)|\(account)"
          return self.lock.withLock { state in
            state.deleteCalls += 1
            if let overrideStatus = state.nextDeleteStatus {
              state.nextDeleteStatus = nil
              return overrideStatus
            }
            guard state.entries.removeValue(forKey: key) != nil else {
              return errSecItemNotFound
            }
            return errSecSuccess
          }
        }
      )
    }

    func sleep(_ duration: Duration) async throws {
      lock.withLock { $0.sleepCalls += 1 }
    }

    func seed(password: String, forNodeKey key: Data) {
      let account = key.base64EncodedString()
      lock.withLock { $0.entries["com.pocketmesh.nodepasswords|\(account)"] = Data(password.utf8) }
    }

    func storedPassword(forNodeKey key: Data) -> String? {
      let account = key.base64EncodedString()
      return lock.withLock { $0.entries["com.pocketmesh.nodepasswords|\(account)"] }.flatMap {
        String(data: $0, encoding: .utf8)
      }
    }

    func setOverrides(
      update: OSStatus? = nil,
      add: OSStatus? = nil,
      copy: OSStatus? = nil,
      delete: OSStatus? = nil
    ) {
      lock.withLock {
        $0.nextUpdateStatus = update
        $0.nextAddStatus = add
        $0.nextCopyStatus = copy
        $0.nextDeleteStatus = delete
      }
    }

    var counts: (sleeps: Int, deletes: Int, updates: Int, adds: Int) {
      lock.withLock { ($0.sleepCalls, $0.deleteCalls, $0.updateCalls, $0.addCalls) }
    }
  }

  private let nodeKey = Data(repeating: 0x42, count: 32)

  @Test
  func `storePassword updates existing item without deleting first`() async throws {
    let fake = FakeKeychainStore()
    fake.seed(password: "initial", forNodeKey: nodeKey)
    let service = KeychainService(client: fake.client(), sleep: fake.sleep)

    try await service.storePassword("rotated", forNodeKey: nodeKey)

    #expect(fake.storedPassword(forNodeKey: nodeKey) == "rotated")
    #expect(try await service.retrievePassword(forNodeKey: nodeKey) == "rotated")
    #expect(try await service.hasPassword(forNodeKey: nodeKey))
    let counts = fake.counts
    #expect(counts.deletes == 0)
    #expect(counts.sleeps == 0)
    #expect(counts.updates == 1)
    #expect(counts.adds == 0)
  }

  @Test
  func `storePassword while locked throws deviceLocked without sleeping, deleting, or clobbering`() async {
    let fake = FakeKeychainStore()
    fake.seed(password: "existing-secret", forNodeKey: nodeKey)
    fake.setOverrides(update: errSecInteractionNotAllowed)
    let service = KeychainService(client: fake.client(), sleep: fake.sleep)

    await #expect(throws: KeychainError.deviceLocked(.store)) {
      try await service.storePassword("new-secret", forNodeKey: nodeKey)
    }

    #expect(fake.storedPassword(forNodeKey: nodeKey) == "existing-secret")
    let counts = fake.counts
    #expect(counts.deletes == 0)
    #expect(counts.sleeps == 0)
    #expect(counts.adds == 0)

    fake.setOverrides(update: errSecItemNotFound, add: errSecInteractionNotAllowed)
    await #expect(throws: KeychainError.deviceLocked(.store)) {
      try await service.storePassword("another-secret", forNodeKey: nodeKey)
    }
    let afterAddLock = fake.counts
    #expect(afterAddLock.deletes == 0)
    #expect(afterAddLock.sleeps == 0)
  }

  @Test
  func `retrieve and delete map errSecInteractionNotAllowed to deviceLocked`() async throws {
    let fake = FakeKeychainStore()
    fake.seed(password: "secret", forNodeKey: nodeKey)
    let service = KeychainService(client: fake.client(), sleep: fake.sleep)

    fake.setOverrides(copy: errSecInteractionNotAllowed)
    await #expect(throws: KeychainError.deviceLocked(.retrieve)) {
      _ = try await service.retrievePassword(forNodeKey: nodeKey)
    }

    fake.setOverrides(delete: errSecInteractionNotAllowed)
    await #expect(throws: KeychainError.deviceLocked(.delete)) {
      try await service.deletePassword(forNodeKey: nodeKey)
    }

    #expect(fake.storedPassword(forNodeKey: nodeKey) == "secret")
    try await service.deletePassword(forNodeKey: nodeKey)
    #expect(try await service.hasPassword(forNodeKey: nodeKey) == false)
  }

  @Test
  func `hasPassword maps errSecInteractionNotAllowed to deviceLocked instead of false`() async throws {
    let fake = FakeKeychainStore()
    fake.seed(password: "secret", forNodeKey: nodeKey)
    let service = KeychainService(client: fake.client(), sleep: fake.sleep)

    #expect(try await service.hasPassword(forNodeKey: nodeKey) == true)

    fake.setOverrides(copy: errSecInteractionNotAllowed)
    await #expect(throws: KeychainError.deviceLocked(.retrieve)) {
      _ = try await service.hasPassword(forNodeKey: nodeKey)
    }
  }

  @Test
  func `notification reply action requires device authentication`() throws {
    let categories = NotificationService.notificationCategories()
    let replyCategories = [
      NotificationCategory.directMessage.rawValue,
      NotificationCategory.channelMessage.rawValue
    ]

    for categoryID in replyCategories {
      let category = try #require(categories.first { $0.identifier == categoryID })
      let replyAction = try #require(
        category.actions.first { $0.identifier == NotificationAction.reply.rawValue }
      )
      #expect(replyAction.options.contains(.authenticationRequired))
    }
  }
}
