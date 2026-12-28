import Foundation

public extension ConnectionManager {
  func updateDevice(from selfInfo: SelfInfo, appliedRadioPresetID: String?) {
    applyDeviceUpdate { device in
      var updated = device.updating(from: selfInfo)
      if let appliedRadioPresetID {
        updated.appliedRadioPresetID = appliedRadioPresetID
      } else if !device.clientRepeat {
        let matches = RadioPresets.matchingPresets(
          frequencyKHz: updated.frequency, bandwidthKHz: updated.bandwidth,
          spreadingFactor: updated.spreadingFactor, codingRate: updated.codingRate
        )
        if let current = updated.appliedRadioPresetID, !matches.contains(where: { $0.id == current }) {
          updated.appliedRadioPresetID = nil
        }
      }
      return updated
    }
  }

  func applyDeviceObservation(_ info: SelfInfo, from producer: ServiceContainer) async {
    guard services === producer, let device = connectedDevice else { return }
    let refreshed = try? await persistenceStore.fetchDevice(radioID: device.radioID)
    guard services === producer, let current = connectedDevice, current.radioID == device.radioID else { return }
    if let refreshed, current.id == refreshed.id {
      setPublishedDevice(refreshed)
      return
    }
    let radio = NodeConfigService.buildRadioSettings(from: info)
    var mapped = current.updating(from: info)
    mapped.frequency = radio.frequency
    mapped.bandwidth = radio.bandwidth
    mapped.spreadingFactor = radio.spreadingFactor
    mapped.codingRate = radio.codingRate
    mapped.txPower = radio.txPower
    mapped.appliedRadioPresetID = catalogID(for: .init(
      frequencyKHz: radio.frequency, bandwidthHz: radio.bandwidth,
      spreadingFactor: radio.spreadingFactor, codingRate: radio.codingRate, catalogStamp: .reconcile
    ), on: current)
    setPublishedDevice(current.applyingRefresh(mapped))
  }

  func applyNodeName(_ name: String) async {
    await applySettingsUpdate { $0.copy { $0.nodeName = name } }
  }

  func applyCoordinates(latitude: Double, longitude: Double) async {
    await applySettingsUpdate { $0.copy { $0.latitude = latitude; $0.longitude = longitude } }
  }

  func applyRadio(_ change: SettingsEvent.RadioChange) async {
    guard let device = connectedDevice else { return }
    let presetID = catalogID(for: change, on: device)
    await applySettingsUpdate { $0.copy {
      $0.frequency = change.frequencyKHz
      $0.bandwidth = change.bandwidthHz
      $0.spreadingFactor = change.spreadingFactor
      $0.codingRate = change.codingRate
      $0.appliedRadioPresetID = presetID
    } }
  }

  func applyTxPower(_ power: Int8) async {
    await applySettingsUpdate { $0.copy { $0.txPower = power } }
  }

  func applyOtherParams(_ intent: OtherParamsIntent) async {
    let normalized = intent.normalized()
    await applySettingsUpdate { $0.copy {
      if let value = normalized.manualAddContacts { $0.manualAddContacts = value }
      if let value = normalized.telemetryModeBase { $0.telemetryModeBase = value }
      if let value = normalized.telemetryModeLocation { $0.telemetryModeLoc = value }
      if let value = normalized.telemetryModeEnvironment { $0.telemetryModeEnv = value }
      if let value = normalized.advertisementLocationPolicy { $0.advertLocationPolicy = value }
      if let value = normalized.multiAcks { $0.multiAcks = value }
    } }
  }

  private func catalogID(for change: SettingsEvent.RadioChange, on device: DeviceDTO) -> String? {
    switch change.catalogStamp {
    case let .set(id): return id
    case .reconcile:
      if device.clientRepeat { return device.appliedRadioPresetID }
      let matches = RadioPresets.matchingPresets(
        frequencyKHz: change.frequencyKHz, bandwidthKHz: change.bandwidthHz,
        spreadingFactor: change.spreadingFactor, codingRate: change.codingRate
      )
      guard let current = device.appliedRadioPresetID, matches.contains(where: { $0.id == current }) else { return nil }
      return current
    }
  }

  func updateDevice(with device: DeviceDTO) {
    if let current = installedLink?.device {
      guard device.id == current.id, device.radioID == current.radioID,
            device.publicKey == current.publicKey else { return }
    }
    setPublishedDevice(device)
  }

  func updateAutoAddConfig(_ config: AutoAddConfig) {
    applyDeviceUpdate { device in device.copy {
      $0.autoAddConfig = config.bitmask
      $0.autoAddMaxHops = config.maxHops
    } }
  }

  func updateClientRepeat(_ enabled: Bool) {
    applyDeviceUpdate { $0.copy { $0.clientRepeat = enabled } }
  }

  func updatePathHashMode(_ mode: UInt8) {
    applyDeviceUpdate { $0.copy { $0.pathHashMode = mode } }
  }

  func updateDefaultFloodScopeName(_ name: String?) {
    applyDeviceUpdate { $0.copy { $0.defaultFloodScopeName = name } }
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

private extension ConnectionManager {
  func applySettingsUpdate(_ update: @escaping @Sendable (DeviceDTO) -> DeviceDTO) async {
    guard let device = connectedDevice else { return }
    setPublishedDevice(update(device))
  }

  func applyDeviceUpdate(_ update: @escaping @Sendable (DeviceDTO) -> DeviceDTO) {
    guard let device = connectedDevice else { return }
    setPublishedDevice(update(device))
  }
}
