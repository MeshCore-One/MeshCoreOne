import MC1Services
import os

private let logger = Logger(subsystem: "com.mc1", category: "DeviceSelection")

extension AppState {
  func handleDeviceSelectionSheetDismissed() {
    handleDeviceSelectionSheetDismissed(connect: { [self] target in
      switch target {
      case let .wifi(host, port):
        try await connectViaWiFi(host: host, port: port)
      case let .bluetooth(peripheralID):
        if connectionManager.currentTransportType == .wifi {
          try await connectViaBluetooth(peripheralID: peripheralID)
        } else {
          try await connectionManager.connect(to: peripheralID, forceReconnect: true)
        }
      }
    })
  }

  func handleDeviceSelectionSheetDismissed(
    connect: @escaping @MainActor (SavedDeviceConnectTarget) async throws -> Void
  ) {
    if let queued = connectionUI.queuedSavedDeviceConnection {
      // Consume before scheduling so repeated dismissal callbacks cannot dial twice.
      connectionUI.queuedSavedDeviceConnection = nil
      reconcilePairingFlowActive()
      Task {
        logger.info("Connecting to saved device: \(queued.device.id.uuidString.prefix(8)), name: \(queued.device.nodeName)")
        do {
          try await connect(queued.target)
        } catch {
          guard let failure = currentConnectionFailure(error) else { return }
          connectionUI.presentSavedDeviceConnectFailure(deviceID: queued.device.id, error: failure)
        }
      }
      return
    }
    if connectionUI.queuedDeviceScanAfterSelectionDismiss {
      connectionUI.queuedDeviceScanAfterSelectionDismiss = false
      connectionUI.queuedSystemPairingSetup = nil
      connectionManager.isPairingFlowActive = true
      Task {
        defer { reconcilePairingFlowActive() }
        await connectionManager.stopBLEScanning()
        guard !Task.isCancelled else { return }
        startDeviceScan()
      }
      return
    }
    guard let queued = connectionUI.queuedSystemPairingSetup else {
      reconcilePairingFlowActive()
      return
    }
    connectionUI.queuedSystemPairingSetup = nil
    if connectionUI.pendingSystemPairingSetup == nil {
      connectionUI.pendingSystemPairingSetup = queued
    }
    reconcilePairingFlowActive()
  }
}
