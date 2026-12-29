import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing
import UserNotifications

@Suite("AppState Lifecycle Transition Tests", .timeLimit(.minutes(1)))
@MainActor
struct LifecycleTransitionTests {
  @Test
  func `BLE foreground waits for queued background transition`() async throws {
    let harness = try await ConnectedAppTestHarness()
    let appState = harness.appState
    let recorder = TransitionRecorder()
    let backgroundGate = TransitionGate()
    defer {
      backgroundGate.release()
      Task { await harness.close() }
    }

    await harness.stateMachine.setLifecycleHandlers(
      enterBackground: {
        await recorder.record("background-start")
        await backgroundGate.wait()
        await recorder.record("background-end")
      },
      becomeActive: {
        await recorder.record("foreground-start")
        await recorder.record("foreground-end")
      }
    )

    appState.handleEnterBackground()
    let background = try #require(appState.bleLifecycleTransitionTask)
    try await waitUntil("background transition should reach its gate") { backgroundGate.entered }
    let foreground = Task { await appState.handleReturnToForeground() }
    defer { foreground.cancel() }
    try await waitUntil("foreground transition should be queued") {
      appState.bleLifecycleTransitionTask != background
    }
    #expect(await recorder.events == ["background-start"])

    backgroundGate.release()
    await background.value
    await foreground.value

    let events = await recorder.events
    #expect(events == [
      "background-start",
      "background-end",
      "foreground-start",
      "foreground-end"
    ])
  }

  @Test
  func `Explicit disconnect runs the per-session teardown the loss path performs`() async {
    let appState = AppState()
    appState.settingsEventsTask = Task {
      while !Task.isCancelled {
        try? await Task.sleep(for: .seconds(60))
      }
    }
    appState.navigation.nodesSelection = .discovery
    await appState.disconnect()

    #expect(appState.settingsEventsTask == nil)
    #expect(appState.navigation.nodesSelection != .discovery)
  }

  @Test
  func `rapid background-active bounces keep BLE transitions ordered`() async throws {
    let harness = try await ConnectedAppTestHarness()
    let appState = harness.appState
    let recorder = TransitionRecorder()
    let backgroundGates = (0..<5).map { _ in TransitionGate() }
    let counter = CounterBox()
    defer {
      for gate in backgroundGates {
        gate.release()
      }
      Task { await harness.close() }
    }

    await harness.stateMachine.setLifecycleHandlers(
      enterBackground: {
        let index = await counter.next()
        await backgroundGates[index].wait()
        await recorder.record("background")
      },
      becomeActive: {
        await recorder.record("foreground")
      }
    )

    for (index, gate) in backgroundGates.enumerated() {
      appState.handleEnterBackground()
      let background = try #require(appState.bleLifecycleTransitionTask)
      try await waitUntil("background transition should reach its gate") { gate.entered }
      let foreground = Task { await appState.handleReturnToForeground() }
      defer { foreground.cancel() }
      try await waitUntil("foreground transition should be queued") {
        appState.bleLifecycleTransitionTask != background
      }
      #expect(await recorder.events.count == index * 2)
      gate.release()
      await background.value
      await foreground.value
    }

    let events = await recorder.events
    #expect(events.count == 10)

    for index in stride(from: 0, to: events.count, by: 2) {
      #expect(events[index] == "background")
      #expect(events[index + 1] == "foreground")
    }
  }

  @Test
  func `handleReturnToForeground refreshes notification authorization cache`() async throws {
    let statusBox = AuthorizationStatusBox(status: .denied)
    let harness = try await ConnectedAppTestHarness(
      notificationSystemOperations: NotificationService.SystemOperations(
        setBadgeCount: { _ in },
        deliveredRequests: { [] },
        removeDeliveredNotifications: { _ in },
        authorizationStatus: { statusBox.status }
      )
    )
    let snapshot = try await harness.connect()
    await harness.stateMachine.setStubbedIsConnected(true)
    await harness.stateMachine.setStubbedConnectedDeviceID(harness.deviceID)
    let appState = harness.appState
    let notificationService = snapshot.services.notificationService

    await appState.handleReturnToForeground()
    #expect(notificationService.authorizationStatus == .denied)
    #expect(!notificationService.isAuthorized)

    statusBox.status = .authorized
    await appState.handleReturnToForeground()
    #expect(notificationService.authorizationStatus == .authorized)
    #expect(notificationService.isAuthorized)

    statusBox.status = .denied
    await appState.handleReturnToForeground()
    #expect(notificationService.authorizationStatus == .denied)
    #expect(!notificationService.isAuthorized)

    await harness.close()
  }

  private actor CounterBox {
    private var value = 0
    func next() -> Int {
      let current = value
      value += 1
      return current
    }
  }

  @MainActor
  private final class TransitionGate {
    private(set) var entered = false
    private var released = false
    private var continuation: CheckedContinuation<Void, Never>?

    func wait() async {
      entered = true
      guard !released else { return }
      await withCheckedContinuation { continuation = $0 }
    }

    func release() {
      guard !released else { return }
      released = true
      continuation?.resume()
      continuation = nil
    }
  }
}

private actor TransitionRecorder {
  private(set) var events: [String] = []

  func record(_ event: String) {
    events.append(event)
  }
}

@MainActor
private final class AuthorizationStatusBox {
  var status: UNAuthorizationStatus

  init(status: UNAuthorizationStatus) {
    self.status = status
  }
}
