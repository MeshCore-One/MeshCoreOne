import Foundation
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Trace Path Execution Lifecycle")
@MainActor
struct TracePathListenerTests {
  @MainActor
  private struct ConnectedLink {
    let container: TestRustContainer
    let manager: ConnectionManager
    let transport: TestRadioTransport
    let services: ServiceContainer
    let defaults: UserDefaults
    let suite: String

    func injectTraceResponseForLastSend() async throws {
      try await waitUntil(timeout: .seconds(1), "radio should receive sendTrace command") {
        await transport.sentCount(for: .sendTrace) >= 1
      }
      let sent = try #require(
        await transport.sentData.last { $0.first == CommandCode.sendTrace.rawValue }
      )
      let tag = sent.subdata(in: 1..<5).withUnsafeBytes { $0.loadUnaligned(as: UInt32.self) }
      var frame = Data([ResponseCode.traceData.rawValue, 0x00, 0x01, 0x00])
      frame.append(contentsOf: withUnsafeBytes(of: tag.littleEndian) { Array($0) })
      frame.append(contentsOf: withUnsafeBytes(of: UInt32(0).littleEndian) { Array($0) })
      frame.append(contentsOf: [0xAB, 20, 12])
      await transport.inject(frame)
    }

    func close() async {
      _ = await manager.disconnect(reason: .userInitiated)
      container.shutdown()
      defaults.removePersistentDomain(forName: suite)
    }
  }

  private func makeConnectedLink() async throws -> ConnectedLink {
    let suite = "test.tracelistener.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    let container = try TestRustContainer()
    let transport = TestRadioTransport()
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

  private func makeRepeater() -> ContactDTO {
    ContactDTO.testFixture(
      radioID: UUID(),
      publicKey: Data([0xAB] + Array(repeating: 0, count: 31)),
      name: "Tower",
      typeRawValue: ContactType.repeater.rawValue
    )
  }

  @Test
  func `Trace execution after late connect receives trace response`() async throws {
    var currentServices: ServiceContainer?
    let viewModel = TracePathViewModel()
    viewModel.configure(dependencies: TracePathViewModel.Dependencies(
      dataStore: { nil },
      services: { currentServices },
      connectedDevice: { nil },
      bestAvailableLocation: { nil }
    ))
    viewModel.addNode(makeRepeater())

    let link = try await makeConnectedLink()
    do {
      currentServices = link.services
      viewModel.startTrace()
      try await link.injectTraceResponseForLastSend()

      try await waitUntil(timeout: .seconds(1), "trace response after late connect should produce result") {
        viewModel.result?.success == true && !viewModel.isRunning
      }
      await link.close()
    } catch {
      await link.close()
      throw error
    }
  }

  @Test
  func `Trace execution uses replacement container after rebuild`() async throws {
    let oldLink = try await makeConnectedLink()
    var newLink: ConnectedLink?
    do {
      var currentServices: ServiceContainer? = oldLink.services

      let viewModel = TracePathViewModel()
      viewModel.configure(dependencies: TracePathViewModel.Dependencies(
        dataStore: { nil },
        services: { currentServices },
        connectedDevice: { nil },
        bestAvailableLocation: { nil }
      ))
      viewModel.addNode(makeRepeater())

      let replacement = try await makeConnectedLink()
      newLink = replacement
      currentServices = replacement.services

      viewModel.startTrace()
      try await replacement.injectTraceResponseForLastSend()

      try await waitUntil(timeout: .seconds(1), "trace response after container rebuild should succeed") {
        viewModel.result?.success == true && !viewModel.isRunning
      }
      await replacement.close()
      await oldLink.close()
    } catch {
      await newLink?.close()
      await oldLink.close()
      throw error
    }
  }

  @Test
  func `Disconnect during an active trace aborts immediately and surfaces disconnected error`() async throws {
    let link = try await makeConnectedLink()
    do {
      let viewModel = TracePathViewModel()
      viewModel.configure(dependencies: TracePathViewModel.Dependencies(
        dataStore: { nil },
        services: { link.services },
        connectedDevice: { nil },
        bestAvailableLocation: { nil }
      ))
      viewModel.addNode(makeRepeater())
      viewModel.startTrace()
      try await waitUntil(timeout: .seconds(1), "radio should receive sendTrace command") {
        await link.transport.sentCount(for: .sendTrace) >= 1
      }

      _ = await link.manager.disconnect(reason: .userInitiated)
      try await waitUntil(timeout: .seconds(1), "disconnect should abort active trace") {
        !viewModel.isRunning && viewModel.errorMessage == MeshCoreError.notConnected.userFacingMessage
      }
      #expect(viewModel.result == nil)
      await link.close()
    } catch {
      await link.close()
      throw error
    }
  }
}
