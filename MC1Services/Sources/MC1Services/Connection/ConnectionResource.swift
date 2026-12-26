@MainActor
final class ConnectionResource {
  let binding: SessionTransportBinding
  var rustGeneration: UInt64
  private weak var bridge: AppleRustEngineBridge?
  let wifi: (any WiFiMeshTransport)?
  private let ble: (any iOSMeshTransport)?
  private var disconnectedGeneration: UInt64?
  private var generationDisconnectTask: (generation: UInt64, task: Task<Void, Never>)?
  private var retirement: Task<Void, Never>?
  private var physicalClose: Task<Void, Never>?

  init(
    binding: SessionTransportBinding,
    rustGeneration: UInt64,
    bridge: AppleRustEngineBridge?,
    wifi: (any WiFiMeshTransport)?,
    ble: (any iOSMeshTransport)?
  ) {
    self.binding = binding
    self.rustGeneration = rustGeneration
    self.bridge = bridge
    self.wifi = wifi
    self.ble = ble
  }

  func revoke() {
    binding.revoke()
  }

  func cancelUnsubmittedWrites() async {
    await ble?.cancelUnsubmittedWrites(sessionBinding: binding)
  }

  func retire(closePhysical: Bool) async {
    revoke()
    await cancelUnsubmittedWrites()
    if closePhysical {
      await ble?.cancelPendingEstablishment(sessionBinding: binding)
    }
    let currentGeneration = rustGeneration
    if currentGeneration != 0, disconnectedGeneration != currentGeneration {
      let disconnectTask: Task<Void, Never>
      if let existing = generationDisconnectTask, existing.generation == currentGeneration {
        disconnectTask = existing.task
      } else {
        let capturedBridge = bridge
        let closesBLEAfterDrain = wifi == nil && ble != nil
        let task = Task<Void, Never> {
          if let capturedBridge {
            await capturedBridge.disconnectGeneration(
              currentGeneration,
              closePhysical: closesBLEAfterDrain ? false : closePhysical
            )
          }
        }
        generationDisconnectTask = (currentGeneration, task)
        disconnectTask = task
      }
      await disconnectTask.value
      disconnectedGeneration = currentGeneration
      if generationDisconnectTask?.generation == currentGeneration {
        generationDisconnectTask = nil
      }
    }
    let drain: Task<Void, Never>
    if let retirement {
      drain = retirement
    } else {
      drain = Task { [binding, wifi] in
        if let wifi {
          await wifi.disconnect()
        }
        await binding.waitForQuiescence()
      }
      retirement = drain
    }
    await drain.value
    guard closePhysical, wifi == nil, let ble else { return }
    let close: Task<Void, Never>
    if let physicalClose {
      close = physicalClose
    } else {
      close = Task { [binding] in
        await ble.disconnect(sessionBinding: binding)
      }
      physicalClose = close
    }
    await close.value
  }
}
