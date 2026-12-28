import Foundation
import OSLog

// MARK: - Device Service Errors

public enum DeviceServiceError: Error, LocalizedError, Sendable {
  case deviceNotFound
  case persistenceFailed(String)

  public var errorDescription: String? {
    switch self {
    case .deviceNotFound:
      "Device not found"
    case let .persistenceFailed(reason):
      "Failed to save device settings: \(reason)"
    }
  }
}

// MARK: - Device Service

/// Service for managing device-level data and settings persistence.
/// Handles local device configuration that doesn't require MeshCore communication.
public actor DeviceService {
  private let dataStore: RustDataStore
  private let radioID: UUID?
  private let logger = PersistentLogger(subsystem: "com.mc1", category: "DeviceService")
  private var onDeviceUpdated: (@Sendable (DeviceDTO) async -> Void)?
  private var observationTask: Task<Void, Never>?

  public init(dataStore: RustDataStore, radioID: UUID? = nil) {
    self.dataStore = dataStore
    self.radioID = radioID
  }

  deinit {
    observationTask?.cancel()
  }

  public func setDeviceUpdateCallback(
    _ callback: @escaping @Sendable (DeviceDTO) async -> Void
  ) {
    onDeviceUpdated = callback
    startDeviceObservationIfNeeded()
  }

  public func stopMonitoring() {
    observationTask?.cancel()
    observationTask = nil
    onDeviceUpdated = nil
  }

  private func startDeviceObservationIfNeeded() {
    guard observationTask == nil else { return }
    let epochStream = dataStore.dirtyEpochUpdates()
    let initialEpoch = dataStore.dirtyEpochs.devices
    observationTask = Task { [weak self] in
      var lastObservedEpoch = initialEpoch
      for await epochs in epochStream {
        guard let self, !Task.isCancelled else { return }
        guard epochs.devices != lastObservedEpoch else { continue }
        lastObservedEpoch = epochs.devices
        await self.publishLatestDevice()
      }
    }
  }

  private func publishLatestDevice() async {
    guard let onDeviceUpdated else { return }
    let device: DeviceDTO? = if let radioID {
      try? await dataStore.fetchDevice(radioID: radioID)
    } else {
      try? await dataStore.fetchActiveDevice()
    }
    if let device {
      await onDeviceUpdated(device)
    }
  }

  // MARK: - OCV Settings

  /// Update OCV settings for the connected device.
  ///
  /// - Parameters:
  ///   - deviceID: The UUID of the device to update
  ///   - preset: The OCV preset name (e.g., "liIon", "liPo", "custom")
  ///   - customArray: Custom OCV array as comma-separated string (required if preset is "custom")
  /// - Throws: DeviceServiceError if device not found or persistence fails
  public func updateOCVSettings(
    deviceID: UUID,
    preset: String,
    customArray: String?
  ) async throws {
    logger.info("Updating OCV settings for device \(deviceID): preset=\(preset)")

    let device: DeviceDTO
    do {
      guard let updated = try await dataStore.updateDeviceOCVSettings(
        id: deviceID, preset: preset, customArray: customArray
      ) else { throw DeviceServiceError.deviceNotFound }
      device = updated
      logger.info("OCV settings saved successfully")
    } catch let error as DeviceServiceError {
      throw error
    } catch {
      logger.error("Failed to save OCV settings: \(error.localizedDescription)")
      throw DeviceServiceError.persistenceFailed(error.localizedDescription)
    }

    // Notify callback for UI refresh
    await onDeviceUpdated?(device)
  }
}
