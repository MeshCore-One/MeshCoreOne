import Foundation
@testable import MC1
@testable import MC1Services
import Testing

@Suite("DeviceSelectionFilter Tests")
struct DeviceSelectionFilterTests {
  @Test
  func `WiFi-capable device is shown regardless of ASK registration`() {
    let device = makeDevice(connectionMethods: [
      .wifi(host: "10.0.0.2", port: 5000, displayName: "Home")
    ])

    #expect(DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: []))
  }

  @Test
  func `BLE device registered with AccessorySetupKit is shown`() {
    let peripheralID = UUID()
    let device = makeDevice(
      connectionMethods: [.bluetooth(peripheralUUID: peripheralID, displayName: "Radio")]
    )

    #expect(DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: [peripheralID]))
  }

  @Test
  func `BLE device missing from ASK is hidden (imported shadow)`() {
    let device = makeDevice(
      pairingState: .importedUnpaired,
      connectionMethods: [.bluetooth(peripheralUUID: UUID(), displayName: "Radio")]
    )

    #expect(!DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: [UUID()]))
  }

  @Test
  func `ghost device with stale BLE method is hidden even when ASK knows its peripheral id`() {
    let peripheralID = UUID()
    let device = makeDevice(
      pairingState: .ghost,
      connectionMethods: [.bluetooth(peripheralUUID: peripheralID, displayName: "Radio")]
    )

    #expect(!DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: [peripheralID]))
  }

  @Test
  func `Device with empty connection methods and no ASK entry is hidden`() {
    let device = makeDevice(connectionMethods: [])

    #expect(!DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: []))
  }

  @Test
  func `Device with empty connection methods is hidden even when ASK knows its radioID`() {
    let radioID = UUID()
    let device = makeDevice(radioID: radioID, connectionMethods: [])

    #expect(!DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: [radioID]))
  }

  @Test
  func `WiFi+BLE device is shown when its BLE id is missing from ASK`() {
    let device = makeDevice(connectionMethods: [
      .wifi(host: "10.0.0.2", port: 5000, displayName: "Home"),
      .bluetooth(peripheralUUID: UUID(), displayName: "Radio")
    ])

    #expect(DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: [UUID()]))
  }

  @Test
  func `macOS: paired BLE device with a stored bluetooth method is shown (no ASK registry)`() {
    let device = makeDevice(
      pairingState: .paired,
      connectionMethods: [.bluetooth(peripheralUUID: UUID(), displayName: "Radio")]
    )

    // On macOS pairedAccessoryIDs is always empty; pairingState + stored method are the signal.
    #expect(DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: [], hasSystemPairingRegistry: false))
  }

  @Test(arguments: [PairingState.ghost, PairingState.importedUnpaired])
  func `macOS: ghost or importedUnpaired device is hidden even if a bluetooth method remains`(
    pairingState: PairingState
  ) {
    let device = makeDevice(
      pairingState: pairingState,
      connectionMethods: [.bluetooth(peripheralUUID: UUID(), displayName: "Radio")]
    )

    #expect(!DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: [], hasSystemPairingRegistry: false))
  }

  @Test
  func `macOS: a method-less device is hidden even when its radioID is in the registry set`() {
    let radioID = UUID()
    let device = makeDevice(radioID: radioID, connectionMethods: [])

    #expect(!DeviceSelectionFilter.isConnectable(device, pairedAccessoryIDs: [radioID], hasSystemPairingRegistry: false))
  }

  @Test
  func `saved radio and unsaved ASK accessory both appear`() {
    let savedRadioID = UUID()
    let savedPeripheralID = UUID()
    let askID = UUID()
    let saved = makeDevice(
      radioID: savedRadioID,
      connectionMethods: [.bluetooth(peripheralUUID: savedPeripheralID, displayName: "Radio")]
    )

    let result = DeviceSelectionListBuilder.make(
      saved: [saved],
      accessories: [
        (id: savedPeripheralID, name: "Radio"),
        (id: askID, name: "Stray")
      ],
      needsSetup: [SystemPairedAccessory(id: askID, name: "Stray")],
      hasSystemPairingRegistry: true
    )

    #expect(result.connectable.map(\.id) == [savedRadioID])
    #expect(result.needsSetup.map(\.id) == [askID])
    #expect(result.needsSetup.map(\.name) == ["Stray"])
  }

  @Test
  func `macOS registry-less builder never reports needs-setup`() {
    let askID = UUID()
    let result = DeviceSelectionListBuilder.make(
      saved: [],
      accessories: [(id: askID, name: "Stray")],
      needsSetup: [SystemPairedAccessory(id: askID, name: "Stray")],
      hasSystemPairingRegistry: false
    )

    #expect(result.needsSetup.isEmpty)
  }

  @Test
  func `needs-setup row copy is Set Up VoiceOver and is not a Connect row`() {
    let name = "Radio B"
    let presentation = DeviceSelectionListBuilder.needsSetupPresentation(name: name)

    #expect(presentation.trailingTitle == L10n.Settings.DeviceSelection.setup)
    #expect(presentation.accessibilityLabel == L10n.Settings.DeviceSelection.Accessibility.setupLabel(name))
    #expect(presentation.accessibilityHint == L10n.Settings.DeviceSelection.Accessibility.setupHint)
    #expect(presentation.accessibilityHint != L10n.Settings.DeviceSelection.Accessibility.selectHint)
    #expect(presentation.accessibilityHint != L10n.Settings.DeviceSelection.Accessibility.outOfRangeHint)
  }
}

private func makeDevice(
  radioID: UUID = UUID(),
  pairingState: PairingState = .paired,
  connectionMethods: [ConnectionMethod]
) -> DeviceDTO {
  DeviceDTO(
    radioID: radioID,
    publicKey: Data(repeating: 0x01, count: 32),
    nodeName: "TestDevice",
    firmwareVersion: 9,
    firmwareVersionString: "v1.13.0",
    manufacturerName: "TestMfg",
    buildDate: "01 Jan 2025",
    maxContacts: 100,
    maxChannels: 8,
    frequency: 915_000,
    bandwidth: 250_000,
    spreadingFactor: 10,
    codingRate: 5,
    txPower: 20,
    maxTxPower: 20,
    latitude: 0,
    longitude: 0,
    blePin: 0,
    manualAddContacts: false,
    multiAcks: 2,
    telemetryModeBase: 2,
    telemetryModeLoc: 0,
    telemetryModeEnv: 0,
    advertLocationPolicy: 0,
    lastConnected: Date(),
    lastContactSync: 0,
    pairingState: pairingState,
    ocvPreset: nil,
    customOCVArrayString: nil,
    connectionMethods: connectionMethods
  )
}

@Suite("Device connection choice")
struct DeviceConnectionChoiceTests {
  @Test
  func `a radio with one link has no menu`() {
    let peripheralID = UUID()
    let bluetoothOnly = makeDevice(connectionMethods: [
      .bluetooth(peripheralUUID: peripheralID, displayName: nil)
    ])
    let wifiOnly = makeDevice(connectionMethods: [
      .wifi(host: "10.0.0.8", port: 5000, displayName: nil)
    ])
    let empty = makeDevice(connectionMethods: [])

    #expect(DeviceConnectionChoice.make(
      device: bluetoothOnly,
      bluetoothAdvertising: true,
      selected: bluetoothOnly.savedDeviceConnectTarget
    ) == .unavailable)
    #expect(DeviceConnectionChoice.make(
      device: wifiOnly,
      bluetoothAdvertising: true,
      selected: wifiOnly.savedDeviceConnectTarget
    ) == .unavailable)
    #expect(DeviceConnectionChoice.make(
      device: empty,
      bluetoothAdvertising: false,
      selected: empty.savedDeviceConnectTarget
    ) == .unavailable)
  }

  @Test
  func `the check follows the last used link and bluetooth uses the peripheral id`() {
    let deviceID = UUID()
    let peripheralID = UUID()
    let wifi = ConnectionMethod.wifi(host: "10.0.0.8", port: 5000, displayName: nil)
    let bluetooth = ConnectionMethod.bluetooth(peripheralUUID: peripheralID, displayName: nil)

    let bluetoothDevice = makeDevice(radioID: deviceID, connectionMethods: [wifi, bluetooth])
    let bluetoothLast = DeviceConnectionChoice.make(
      device: bluetoothDevice,
      bluetoothAdvertising: true,
      selected: bluetoothDevice.savedDeviceConnectTarget
    )

    guard case let .available(bluetoothLink, wifiLink) = bluetoothLast else {
      Issue.record("Expected a menu")
      return
    }
    #expect(bluetoothLink.target == .bluetooth(peripheralID: peripheralID))
    #expect(bluetoothLink.target != .bluetooth(peripheralID: deviceID))
    #expect(bluetoothLink.isCurrent)
    #expect(bluetoothLink.isEnabled)
    #expect(wifiLink.target == .wifi(host: "10.0.0.8", port: 5000))
    #expect(!wifiLink.isCurrent)
    #expect(wifiLink.isEnabled)
  }

  @Test
  func `wifi last checks wifi and disables bluetooth when it is not advertising`() {
    let peripheralID = UUID()
    let wifi = ConnectionMethod.wifi(host: "10.0.0.8", port: 4321, displayName: nil)
    let bluetooth = ConnectionMethod.bluetooth(peripheralUUID: peripheralID, displayName: nil)
    let device = makeDevice(connectionMethods: [bluetooth, wifi])
    let choice = DeviceConnectionChoice.make(
      device: device,
      bluetoothAdvertising: false,
      selected: device.savedDeviceConnectTarget
    )

    guard case let .available(bluetoothLink, wifiLink) = choice else {
      Issue.record("Expected a menu")
      return
    }
    #expect(wifiLink.isCurrent)
    #expect(wifiLink.isEnabled)
    #expect(wifiLink.target == .wifi(host: "10.0.0.8", port: 4321))
    #expect(!bluetoothLink.isCurrent)
    #expect(!bluetoothLink.isEnabled)
  }

  @Test
  func `out of range bluetooth stays checked and wifi stays enabled`() {
    let peripheralID = UUID()
    let wifi = ConnectionMethod.wifi(host: "10.0.0.8", port: 5000, displayName: nil)
    let bluetooth = ConnectionMethod.bluetooth(peripheralUUID: peripheralID, displayName: nil)
    let device = makeDevice(connectionMethods: [wifi, bluetooth])
    let choice = DeviceConnectionChoice.make(
      device: device,
      bluetoothAdvertising: false,
      selected: device.savedDeviceConnectTarget
    )

    guard case let .available(bluetoothLink, wifiLink) = choice else {
      Issue.record("Expected a menu")
      return
    }
    #expect(bluetoothLink.isCurrent)
    #expect(!bluetoothLink.isEnabled)
    #expect(!wifiLink.isCurrent)
    #expect(wifiLink.isEnabled)
  }
}
