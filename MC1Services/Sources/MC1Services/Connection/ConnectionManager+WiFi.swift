import Foundation

extension ConnectionManager {
  func handleBridgeLinkDropped(rustGeneration: UInt64) async {
    guard let link = installedLink,
          link.rustGeneration == rustGeneration,
          link.target.transportType == .wifi,
          !radioEraseBlocksReconnect else { return }
    await handleWiFiDisconnection(
      error: nil,
      remoteLossAt: CFAbsoluteTimeGetCurrent(),
      source: link.resource.wifi
    )
  }

  func handleWiFiDisconnection(
    error: Error?, remoteLossAt: CFAbsoluteTime?, source: (any WiFiMeshTransport)? = nil
  ) async {
    guard let link = installedLink, link.target.transportType == .wifi,
          let request = desiredRequest, request.id == link.requestID else { return }
    if let source, source !== link.resource.wifi { return }
    guard !radioEraseBlocksReconnect else { return }
    guard connectionIntent.wantsConnection else { return }
    let barrier = beginOwnedRetirement(previousRequest: request, phase: .connecting, closePhysical: true)
    wifiDisconnectionReceipt = barrier.receipt
    defer {
      if wifiDisconnectionReceipt?.id == barrier.receipt.id { wifiDisconnectionReceipt = nil }
    }
    await onAutoReconnectStarted?(barrier.receipt)
    await barrier.value
    guard owns(request), isCurrent(barrier.receipt), !radioEraseBlocksReconnect else { return }
    startWiFiReconnection()
  }

  func startWiFiReconnection() {
    guard !radioEraseBlocksReconnect, wifiReconnectTask == nil,
          let request = desiredRequest, case .wifi = request.target else { return }
    if let last = lastWiFiReconnectStartTime, Date().timeIntervalSince(last) < wifiReconnectCooldown {
      Task { @MainActor in await self.finishWiFiRecovery(request) }
      return
    }
    lastWiFiReconnectStartTime = Date()
    let slot = UUID()
    wifiRecoverySlotID = slot
    wifiReconnectAttempt = 0
    let predecessor = retirementTask
    wifiReconnectTask = Task { @MainActor in
      defer {
        if self.wifiRecoverySlotID == slot {
          self.wifiReconnectTask = nil
          self.wifiRecoverySlotID = nil
          self.wifiReconnectAttempt = 0
        }
      }
      guard self.owns(request), self.wifiRecoverySlotID == slot, !Task.isCancelled else { return }
      await predecessor?.value
      guard self.owns(request), self.wifiRecoverySlotID == slot, !Task.isCancelled else { return }
      let started = ContinuousClock.now
      let limit = Self.wifiMaxReconnectDuration
      while !Task.isCancelled, self.owns(request), self.wifiRecoverySlotID == slot,
            self.connectionIntent.wantsConnection, !self.radioEraseBlocksReconnect {
        if ContinuousClock.now - started > limit { break }
        self.wifiReconnectAttempt += 1
        let retirement = self.retirementTask
        await retirement?.value
        guard self.owns(request), self.wifiRecoverySlotID == slot, !Task.isCancelled,
              self.connectionIntent.wantsConnection, !self.radioEraseBlocksReconnect else { return }
        do {
          let result = try await self.establishAttempt(request, preservePhysicalBLE: false)
          if case .operational = result { return }
          guard self.owns(request) else { return }
        } catch {
          guard self.owns(request), !Task.isCancelled else { return }
          self.logger.warning("WiFi reconnect failed: \(RustErrorBridge.describeError(error))")
        }
        let delay = min(Self.wifiReconnectBaseDelay * pow(2, Double(self.wifiReconnectAttempt - 1)), Self.wifiReconnectMaxDelay)
        do { try await self.reconnectionClock.sleep(for: .seconds(delay)) } catch { return }
      }
      guard self.owns(request), !Task.isCancelled, !self.radioEraseBlocksReconnect else { return }
      Task { @MainActor in await self.finishWiFiRecovery(request) }
    }
  }

  static let wifiReconnectBaseDelay: TimeInterval = 0.5
  static let wifiReconnectMaxDelay: TimeInterval = 4

  private func finishWiFiRecovery(_ request: ConnectionRequest) async {
    guard owns(request), installedLink == nil else { return }
    let barrier = beginOwnedRetirement(previousRequest: request, phase: .disconnected, closePhysical: true)
    await barrier.value
    guard isCurrent(barrier.receipt) else { return }
    await onConnectionLost?(barrier.receipt)
  }

  public func checkWiFiConnectionHealth() async {
    if wifiReconnectTask != nil || shouldDeferOpportunisticReconnect { return }
    if let link = installedLink, let socket = link.resource.wifi {
      let connected = await socket.isConnected
      guard installedLink === link else { return }
      if !connected { await handleWiFiDisconnection(error: nil, remoteLossAt: nil, source: socket) }
      return
    }
    guard connectionState == .disconnected, connectionIntent.wantsConnection, connectionTeardownCount == 0 else { return }
    let observed = desiredRequest?.id
    let host: String
    let port: UInt16
    if let request = desiredRequest {
      guard case let .wifi(requestHost, requestPort) = request.target else { return }
      host = requestHost
      port = requestPort
    } else {
      let device: DeviceDTO? = if let radioID = lastConnectedRadioID,
                                  let byRadio = try? await persistenceStore.fetchDevice(radioID: radioID) {
        byRadio
      } else if let deviceID = lastConnectedDeviceID {
        try? await persistenceStore.fetchDevice(bluetoothPeripheralID: deviceID)
      } else {
        nil
      }
      guard let device,
            case let .wifi(savedHost, savedPort, _) = device.lastUsedConnectionMethod else { return }
      host = savedHost
      port = savedPort
    }
    guard desiredRequest?.id == observed, !shouldDeferOpportunisticReconnect,
          connectionTeardownCount == 0, connectionState == .disconnected, connectionIntent.wantsConnection else { return }
    do {
      _ = try await requestConnection(targets: [.wifi(host: host, port: port)], origin: .recovery, forceReconnect: false)
    } catch { logger.warning("WiFi foreground reconnect failed: \(RustErrorBridge.describeError(error))") }
  }
}
