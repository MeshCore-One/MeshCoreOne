import Foundation
@testable import MC1
@testable import MC1Services
import Testing

/// `IntentBridge` is the stable holder that survives the before-first-unlock
/// `AppState` swap in `MC1App`. These tests pin its adopt semantics so a future
/// refactor that adds another `AppState` creation path without calling `adopt`
/// is caught: the bridge must always point at the most recently adopted state.
@MainActor
struct IntentBridgeTests {
  @Test func `adopt stores the adopted app state`() {
    let bridge = IntentBridge()
    #expect(bridge.appState == nil)

    let appState = AppState()
    bridge.adopt(appState)

    #expect(bridge.appState === appState)
  }

  @Test func `re adopt replaces the previous app state`() {
    let bridge = IntentBridge()
    let first = AppState()
    let second = AppState()

    bridge.adopt(first)
    bridge.adopt(second)

    #expect(bridge.appState === second)
    #expect(bridge.appState !== first)
  }

  @Test func `waitForAppState returns immediately when already ready`() async {
    let bridge = IntentBridge()
    let appState = AppState()
    bridge.adopt(appState)

    let resolved = await bridge.waitForAppState(timeout: .seconds(5))
    #expect(resolved === appState)
  }

  @Test func `waitForAppState returns nil immediately when already unavailable`() async {
    let bridge = IntentBridge()
    bridge.markUnavailable()

    let resolved = await bridge.waitForAppState(timeout: .seconds(5))
    #expect(resolved == nil)
  }

  @Test func `waitForAppState wakes up on adopt`() async {
    let bridge = IntentBridge()
    let appState = AppState()

    let waiter = Task { @MainActor in
      await bridge.waitForAppState(timeout: .seconds(5))
    }
    await Task.yield()

    bridge.adopt(appState)
    let resolved = await waiter.value
    #expect(resolved === appState)
  }

  @Test func `waitForAppState wakes up with nil on markUnavailable`() async {
    let bridge = IntentBridge()

    let waiter = Task { @MainActor in
      await bridge.waitForAppState(timeout: .seconds(5))
    }
    await Task.yield()

    bridge.markUnavailable()
    let resolved = await waiter.value
    #expect(resolved == nil)
  }

  @Test func `waitForAppState returns nil on timeout`() async {
    let bridge = IntentBridge()

    let resolved = await bridge.waitForAppState(timeout: .milliseconds(25))
    #expect(resolved == nil)
  }

  @Test func `markPending re-arms waiting after markUnavailable`() async {
    let bridge = IntentBridge()
    bridge.markUnavailable()
    #expect(await bridge.waitForAppState(timeout: .seconds(5)) == nil)

    bridge.markPending()
    let appState = AppState()
    let waiter = Task { @MainActor in
      await bridge.waitForAppState(timeout: .seconds(5))
    }
    await Task.yield()

    bridge.adopt(appState)
    #expect(await waiter.value === appState)
  }
}
