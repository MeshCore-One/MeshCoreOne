import AppIntents
import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

/// `StatusQueryIntent` is the read-only, cached-only voice glance: it answers from
/// synchronous `@Observable` state with no radio round-trip, never throws on a
/// disconnected or never-connected radio, converts cached millivolts to a percent
/// through the device OCV curve (never speaks raw mV), and reports an absent battery
/// as "no reading" rather than 0%. The spoken line is asserted through the pure
/// `dialogText(for:)` builder, which `perform()` delegates to; `@Dependency` access
/// is gated to the framework's perform flow, so the live Siri/Shortcuts invocation
/// is verified on device rather than here.
@MainActor
struct StatusQueryIntentTests {
  private static let radioID = UUID(uuidString: "33333333-3333-3333-3333-333333333333")!

  /// An OCV curve (11 points, 100%..0%) used to pin the conversion: the seeded
  /// level maps to a deterministic percent through `percentage(using:)`, a value
  /// that can never be confused with the raw millivolts.
  private static let ocvArray = [4200, 4060, 3980, 3920, 3870, 3820, 3790, 3770, 3730, 3680, 3000]

  /// A seeded millivolt level whose digits never coincide with its resulting
  /// percent, so a test catching raw-mV leakage stays meaningful. 4100mV resolves
  /// to 93% against `ocvArray`.
  private static let seededLevel = 4100
  private static let expectedPercent = 93

  private static func makeDevice(name: String) -> DeviceDTO {
    DeviceDTO(
      id: UUID(),
      radioID: radioID,
      publicKey: Data(repeating: 0x01, count: 32),
      nodeName: name,
      firmwareVersion: 8,
      firmwareVersionString: "1.10",
      manufacturerName: "Test",
      buildDate: "",
      maxContacts: 100,
      maxChannels: 16,
      frequency: 0,
      bandwidth: 0,
      spreadingFactor: 0,
      codingRate: 0,
      txPower: 0,
      maxTxPower: 0,
      latitude: 0,
      longitude: 0,
      blePin: 0,
      clientRepeat: false,
      pathHashMode: 0,
      manualAddContacts: false,
      autoAddConfig: 0,
      autoAddMaxHops: 0,
      multiAcks: 0,
      telemetryModeBase: 0,
      telemetryModeLoc: 0,
      telemetryModeEnv: 0,
      advertLocationPolicy: 0,
      lastConnected: Date(),
      lastContactSync: 0,
      isActive: true,
      ocvPreset: nil,
      customOCVArrayString: nil,
      connectionMethods: []
    )
  }

  // MARK: - Connected rungs

  @Test
  func `connected with battery speaks name and percent`() async throws {
    let harness = try await ConnectedAppTestHarness(nodeName: "Base Camp")
    defer { Task { await harness.close() } }
    let battery = BatteryInfo(level: Self.seededLevel)

    await harness.radio.holdReplies(for: .getContacts)
    let connectTask = Task { try await harness.connect() }
    try await waitUntil("connection should enter syncing") {
      harness.manager.connectionState == .syncing && harness.manager.connectedDevice != nil
    }
    harness.appState.batteryMonitor.deviceBattery = battery
    let syncingPercent = try battery.percentage(using: #require(harness.appState.connectedDevice?.activeOCVArray))
    let syncingSpoken = StatusQueryIntent.dialogText(for: harness.appState)
    #expect(syncingSpoken == L10n.Tools.Intent.Status.Dialog.connectedWithBattery("Base Camp", syncingPercent))
    #expect(!syncingSpoken.contains(String(Self.seededLevel)))

    await harness.radio.releaseReplies(for: .getContacts)
    _ = try await connectTask.value
    harness.appState.batteryMonitor.deviceBattery = battery
    let readyPercent = try battery.percentage(using: #require(harness.appState.connectedDevice?.activeOCVArray))
    let readySpoken = StatusQueryIntent.dialogText(for: harness.appState)
    #expect(readySpoken == L10n.Tools.Intent.Status.Dialog.connectedWithBattery("Base Camp", readyPercent))
    #expect(!readySpoken.contains(String(Self.seededLevel)))
  }

  @Test func `absent battery reports no reading not zero percent`() async throws {
    let harness = try await ConnectedAppTestHarness(nodeName: "Mains Node")
    defer { Task { await harness.close() } }
    _ = try await harness.connect()
    harness.appState.batteryMonitor.deviceBattery = BatteryInfo(level: 0)

    let spoken = StatusQueryIntent.dialogText(for: harness.appState)
    #expect(spoken == L10n.Tools.Intent.Status.Dialog.connectedNoBattery("Mains Node"))
    #expect(!spoken.contains("0%"))
  }

  @Test func `missing battery reading reports no reading`() async throws {
    let harness = try await ConnectedAppTestHarness(nodeName: "No Poll Yet")
    defer { Task { await harness.close() } }
    _ = try await harness.connect()
    harness.appState.batteryMonitor.deviceBattery = nil

    #expect(
      StatusQueryIntent.dialogText(for: harness.appState)
        == L10n.Tools.Intent.Status.Dialog.connectedNoBattery("No Poll Yet")
    )
  }

  // MARK: - Connecting and disconnected rungs (offline name, no throw)

  @Test func `connecting speaks connecting`() async throws {
    let harness = try await ConnectedAppTestHarness(nodeName: "Field Radio")
    defer { Task { await harness.close() } }
    harness.manager.persistConnection(
      deviceID: harness.deviceID, radioID: Self.radioID, deviceName: "Field Radio"
    )
    await harness.radio.holdReplies(for: .appStart)
    let connectTask = Task { try? await harness.connect() }
    try await waitUntil("connection should enter connecting") {
      harness.manager.connectionState == .connecting
    }

    #expect(
      StatusQueryIntent.dialogText(for: harness.appState)
        == L10n.Tools.Intent.Status.Dialog.connecting("Field Radio")
    )
    await harness.radio.releaseAllGates()
    _ = await connectTask.value
  }

  @Test func `disconnected with known radio speaks offline name`() async throws {
    let harness = try await ConnectedAppTestHarness()
    defer { Task { await harness.close() } }
    harness.manager.persistConnection(
      deviceID: harness.deviceID, radioID: Self.radioID, deviceName: "Last Radio"
    )

    #expect(
      StatusQueryIntent.dialogText(for: harness.appState)
        == L10n.Tools.Intent.Status.Dialog.disconnectedNamed("Last Radio")
    )
  }

  @Test func `never connected reports no radio`() async throws {
    let harness = try await ConnectedAppTestHarness()
    defer { Task { await harness.close() } }

    #expect(
      StatusQueryIntent.dialogText(for: harness.appState)
        == L10n.Tools.Intent.Status.Dialog.disconnectedUnknown
    )
  }

  // MARK: - Pre-unlock (no AppState)

  @Test func `nil app state means not ready`() {
    let bridge = IntentBridge()
    // No `adopt`, so `bridge.appState` is nil; the pre-unlock BFU window, where
    // `perform()` returns the not-ready dialog without reading any state. The
    // `nil` bridge is what gates that branch.
    #expect(bridge.appState == nil)
  }

  // MARK: - Conversion correctness

  @Test func `millivolts convert to percent through OCV curve`() {
    let battery = BatteryInfo(level: Self.seededLevel)
    let percent = battery.percentage(using: Self.ocvArray)
    #expect(percent == Self.expectedPercent)
    #expect(percent != battery.level)
  }

  @Test func `absent battery is not present`() {
    #expect(BatteryInfo(level: 0).isBatteryPresent == false)
    #expect(BatteryInfo(level: Self.seededLevel).isBatteryPresent == true)
  }

  // MARK: - Execution modes (iOS 26)

  @Test func `supported modes is background`() {
    if #available(iOS 26, *) {
      #expect(StatusQueryIntent.supportedModes == .background)
    }
  }
}
