import Foundation
@testable import MC1
@testable import MC1Services
import Testing

/// Verifies the trace listener targets the current connection's
/// `AdvertisementService`. The `ServiceContainer` is rebuilt on every
/// connection and finishes its event stream on teardown, so a listener
/// established once and never refreshed would keep iterating the torn-down
/// container's finished stream and silently drop every trace response.
@Suite("Trace Path Listener Resubscription")
@MainActor
struct TracePathListenerTests {
  private static let testTag: UInt32 = 0x00C0_FFEE
  private static let pollAttempts = 200
  private static let pollIntervalMs = 5

  @MainActor
  private struct ConnectedLink {
    let container: TestRustContainer
    let manager: ConnectionManager
    let transport: ConnectionTestRadioTransport
    let services: ServiceContainer
    let defaults: UserDefaults
    let suite: String

    func injectTrace(tag: UInt32) async {
      var frame = Data([ResponseCode.traceData.rawValue, 0x00, 0x01, 0x00])
      frame.append(contentsOf: withUnsafeBytes(of: tag.littleEndian) { Array($0) })
      frame.append(contentsOf: withUnsafeBytes(of: UInt32(0).littleEndian) { Array($0) })
      frame.append(contentsOf: [0xAB, 20, 12])
      await transport.inject(frame)
    }

    func close() async {
      await services.advertisementService.stopEventMonitoring()
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suite)
    }
  }

  private func makeConnectedLink() async throws -> ConnectedLink {
    let suite = "test.tracelistener.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    let container = try TestRustContainer()
    let transport = ConnectionTestRadioTransport()
    let pairing = MockAccessorySetupKitService(requiresActiveSession: false)
    pairing.isSessionActive = false
    let manager = ConnectionManager(
      modelContainer: container,
      defaults: defaults,
      stateMachine: MockBLEStateMachine(),
      transport: transport,
      pairing: pairing
    )
    do {
      _ = try await manager.connect(to: UUID())
      let services = try #require(manager.services)
      return ConnectedLink(
        container: container,
        manager: manager,
        transport: transport,
        services: services,
        defaults: defaults,
        suite: suite
      )
    } catch {
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suite)
      throw error
    }
  }

  private func waitForResult(on viewModel: TracePathViewModel) async -> Bool {
    for _ in 0..<Self.pollAttempts {
      if viewModel.result != nil { return true }
      try? await Task.sleep(for: .milliseconds(Self.pollIntervalMs))
    }
    return viewModel.result != nil
  }

  @Test
  func `Listener established after a late connect receives trace responses`() async throws {
    var currentServices: ServiceContainer?
    let viewModel = TracePathViewModel()
    viewModel.configure(dependencies: TracePathViewModel.Dependencies(
      dataStore: { nil },
      services: { nil },
      advertisementService: { currentServices?.advertisementService },
      connectedDevice: { nil },
      bestAvailableLocation: { nil }
    ))

    viewModel.startListening()

    let link = try await makeConnectedLink()
    currentServices = link.services
    viewModel.startListening()

    viewModel.setPendingTraceForTesting(Self.testTag)
    await link.injectTrace(tag: Self.testTag)

    #expect(await waitForResult(on: viewModel), "Trace response after a late connect should produce a result")
    viewModel.stopListening()
    await link.close()
  }

  @Test
  func `Listener re-established after a container rebuild receives trace responses`() async throws {
    let oldLink = try await makeConnectedLink()
    var newLink: ConnectedLink?
    do {
      var currentServices: ServiceContainer? = oldLink.services

      let viewModel = TracePathViewModel()
      viewModel.configure(dependencies: TracePathViewModel.Dependencies(
        dataStore: { nil },
        services: { nil },
        advertisementService: { currentServices?.advertisementService },
        connectedDevice: { nil },
        bestAvailableLocation: { nil }
      ))
      viewModel.startListening()

      await oldLink.services.advertisementService.stopEventMonitoring()
      let replacement = try await makeConnectedLink()
      newLink = replacement
      currentServices = replacement.services
      viewModel.startListening()

      viewModel.setPendingTraceForTesting(Self.testTag)
      await replacement.injectTrace(tag: Self.testTag)

      #expect(await waitForResult(on: viewModel), "Trace response after a rebuild should reach the re-subscribed listener")
      viewModel.stopListening()
      await replacement.close()
      await oldLink.close()
    } catch {
      await newLink?.close()
      await oldLink.close()
      throw error
    }
  }

  @Test
  func `Stream end during an active trace aborts immediately and surfaces disconnected error`() async throws {
    let link = try await makeConnectedLink()
    do {
      let viewModel = TracePathViewModel()
      viewModel.configure(dependencies: TracePathViewModel.Dependencies(
        dataStore: { nil },
        services: { link.services },
        advertisementService: { link.services.advertisementService },
        connectedDevice: { nil },
        bestAvailableLocation: { nil }
      ))
      let repeater = ContactDTO.testFixture(
        radioID: UUID(),
        publicKey: Data([0xAB] + Array(repeating: 0, count: 31)),
        name: "Tower",
        typeRawValue: ContactType.repeater.rawValue
      )
      viewModel.addNode(repeater)
      viewModel.startTrace()
      try await waitUntil(timeout: .seconds(1), "trace should be running") { viewModel.isRunning }

      await link.services.advertisementService.stopEventMonitoring()
      try await waitUntil(timeout: .seconds(1), "stream end should abort active trace") {
        !viewModel.isRunning && viewModel.errorMessage == MeshCoreError.notConnected.userFacingMessage
      }
      #expect(viewModel.result == nil)
      viewModel.stopListening()
      await link.close()
    } catch {
      await link.close()
      throw error
    }
  }
}
