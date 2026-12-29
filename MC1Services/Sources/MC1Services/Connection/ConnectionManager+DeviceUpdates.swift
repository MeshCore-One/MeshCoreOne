import Foundation

public extension ConnectionManager {
  func refreshPublishedDevice(from producer: ServiceContainer) async {
    guard services === producer, let device = connectedDevice else { return }
    guard let refreshed = try? await persistenceStore.fetchDevice(radioID: device.radioID) else { return }
    guard services === producer, let current = connectedDevice,
          current.radioID == refreshed.radioID, current.id == refreshed.id else { return }
    setPublishedDevice(refreshed)
  }

  func updateDevice(with device: DeviceDTO) {
    if let current = installedLink?.device {
      guard device.id == current.id, device.radioID == current.radioID,
            device.publicKey == current.publicKey else { return }
    }
    setPublishedDevice(device)
  }

  func addKnownRegion(_ region: String) {
    guard let device = connectedDevice, !device.knownRegions.contains(region), services != nil else { return }
    let updated = device.copy { $0.knownRegions.append(region) }
    setPublishedDevice(updated)
    _ = enqueueMetadata { store in
      try await store.addDeviceKnownRegion(radioID: updated.radioID, region: region)
    }
  }

  func removeKnownRegion(_ region: String) {
    guard let device = connectedDevice, let services else { return }
    let source = installedLink
    let wasDefault = device.defaultFloodScopeName == region
    let updated = device.copy {
      $0.knownRegions.removeAll { $0 == region }
      if wasDefault { $0.defaultFloodScopeName = nil }
    }
    setPublishedDevice(updated)
    let work = enqueueMetadata { store in
      try await store.removeDeviceKnownRegion(radioID: updated.radioID, region: region)
    }
    Task {
      _ = await work.result
      guard let source, self.owns(source), wasDefault else { return }
      do {
        _ = try await services.settingsService.setDefaultFloodScopeVerified(name: nil)
      } catch {
        self.logger.error("Failed to clear default flood scope after region removal: \(error)")
      }
    }
  }

  func savePreRepeatSettings() {
    guard let device = connectedDevice else { return }
    let updated = device.savingPreRepeatSettings()
    setPublishedDevice(updated)
    _ = enqueueMetadata { store in
      try await store.updateDevicePreRepeatParams(
        id: updated.id,
        frequency: updated.preRepeatFrequency,
        bandwidth: updated.preRepeatBandwidth,
        spreadingFactor: updated.preRepeatSpreadingFactor,
        codingRate: updated.preRepeatCodingRate
      )
    }
  }

  func clearPreRepeatSettings() {
    guard let device = connectedDevice else { return }
    let updated = device.clearingPreRepeatSettings()
    setPublishedDevice(updated)
    _ = enqueueMetadata { store in
      try await store.updateDevicePreRepeatParams(
        id: updated.id,
        frequency: nil,
        bandwidth: nil,
        spreadingFactor: nil,
        codingRate: nil
      )
    }
  }
}
