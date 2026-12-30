import Accessibility
import Foundation
import MC1Services
import os

@MainActor
enum PingHelper {
  private static let logger = Logger(subsystem: "com.mc1", category: "Ping")

  static func zeroHopPing(contact: ContactDTO, appState: AppState) async -> PingResult {
    do {
      guard let services = appState.services else {
        throw MeshCoreError.notConnected
      }

      let device = appState.connectedDevice
      let traceWidth: TraceHashWidth = switch device.flatMap({ RoutingHashWidth(pathHashMode: $0.pathHashMode) }) {
      case .oneByte: .oneByte
      case .twoByte: .twoByte
      case .threeByte, nil: .oneByte
      }
      let pathData = Data(contact.publicKey.prefix(traceWidth.byteCount))
      let output = try await services.executeTrace(
        hashWidth: traceWidth,
        path: pathData,
        mode: .zeroHopPing
      )

      let latencyMs: Int
      let snrThere: Double
      let snrBack: Double
      switch output {
      case let .snrObserved(_, localSnr, remoteSnr, roundTripMs):
        latencyMs = roundTripMs
        snrThere = remoteSnr ?? 0
        snrBack = localSnr
      case let .traceData(trace, roundTripMs):
        latencyMs = roundTripMs
        snrThere = trace.path.first?.snr ?? 0
        snrBack = trace.path.last?.snr ?? 0
      }

      if let radioID = appState.connectedDevice?.radioID {
        do {
          _ = try await services.dataStore.touchContactHeard(
            radioID: radioID,
            publicKey: contact.publicKey,
            at: Date()
          )
        } catch {
          logger.error("Ping lastHeard stamp failed: \(error.localizedDescription)")
        }
      }

      let announcement = L10n.Contacts.Contacts.Detail.pingSuccessAnnouncement(latencyMs)
      AccessibilityNotification.Announcement(announcement).post()
      return .success(latencyMs: latencyMs, snrThere: snrThere, snrBack: snrBack)
    } catch {
      logger.error("Ping failed: \(error.localizedDescription)")
      let announcement = L10n.Contacts.Contacts.Detail.pingFailureAnnouncement
      AccessibilityNotification.Announcement(announcement).post()
      return .error(L10n.Contacts.Contacts.Detail.pingNoResponse)
    }
  }
}
