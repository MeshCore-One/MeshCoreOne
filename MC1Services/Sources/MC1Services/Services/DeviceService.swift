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
    let invalidationStream = dataStore.invalidationUpdates()
    observationTask = Task { [weak self] in
      for await batch in invalidationStream {
        guard let self, !Task.isCancelled else { return }
        guard let resolvedRadioID = self.radioID ?? self.dataStore.attachedHost?.connectionPhase.radioID else {
          continue
        }
        guard batch.dirtyScopes(for: resolvedRadioID).contains(.devices) else { continue }
        await self.publishLatestDevice()
      }
    }
  }

  private func publishLatestDevice() async {
    guard let onDeviceUpdated,
          let resolvedRadioID = radioID ?? dataStore.attachedHost?.connectionPhase.radioID else { return }
    if let device = try? await dataStore.fetchDevice(radioID: resolvedRadioID) {
      await onDeviceUpdated(device)
    }
  }

  // MARK: - OCV Settings

  /// Update OCV settings for the connected device.
  ///
  /// - Parameters:
  ///   - radioID: The radio ID of the device to update
  ///   - preset: The OCV preset name (e.g., "liIon", "liPo", "custom")
  ///   - customArray: Custom OCV array as comma-separated string (required if preset is "custom")
  /// - Throws: DeviceServiceError if device not found or persistence fails
  public func updateOCVSettings(
    radioID: UUID,
    preset: String,
    customArray: String?
  ) async throws {
    logger.info("Updating OCV settings for radio \(radioID): preset=\(preset)")

    do {
      guard try await dataStore.updateDeviceOCVSettings(
        radioID: radioID, preset: preset, customArray: customArray
      ) != nil else { throw DeviceServiceError.deviceNotFound }
      logger.info("OCV settings saved successfully")
    } catch let error as DeviceServiceError {
      throw error
    } catch {
      logger.error("Failed to save OCV settings: \(error.localizedDescription)")
      throw DeviceServiceError.persistenceFailed(error.localizedDescription)
    }
  }
}
