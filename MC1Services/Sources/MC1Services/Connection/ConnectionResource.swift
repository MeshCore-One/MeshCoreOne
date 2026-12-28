@MainActor
final class ConnectionResource {
  private(set) var isActive = true
  var rustGeneration: UInt64
  private weak var bridge: AppleRustEngineBridge?
  let wifi: (any WiFiMeshTransport)?
  private let ble: (any iOSMeshTransport)?
  private var disconnectedGeneration: UInt64?
  private var generationDisconnectTask: (generation: UInt64, task: Task<Void, Never>)?
  private var preDrainTask: Task<Void, Never>?
  private var postDrainTask: Task<Void, Never>?

  init(
    rustGeneration: UInt64,
    bridge: AppleRustEngineBridge?,
    wifi: (any WiFiMeshTransport)?,
    ble: (any iOSMeshTransport)?
  ) {
    self.rustGeneration = rustGeneration
    self.bridge = bridge
    self.wifi = wifi
    self.ble = ble
  }

  func revoke() {
    isActive = false
  }

  func cancelUnsubmittedWrites() async {
    await ble?.cancelUnsubmittedWrites()
  }

  func retire(closePhysical: Bool) async {
    revoke()
    let preDrain: Task<Void, Never>
    if let preDrainTask {
      preDrain = preDrainTask
    } else {
      let ble = self.ble
      preDrain = Task {
        await ble?.cancelUnsubmittedWrites()
        if closePhysical {
          await ble?.cancelPendingEstablishment()
        }
      }
      preDrainTask = preDrain
    }
    await preDrain.value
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
    if let postDrainTask {
      await postDrainTask.value
      return
    }
    if let wifi {
      let drain = Task {
        await wifi.disconnect()
      }
      postDrainTask = drain
      await drain.value
    } else if closePhysical, let ble {
      let close = Task {
        await ble.disconnect()
      }
      postDrainTask = close
      await close.value
    }
  }
}
