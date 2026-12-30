import Foundation
import MC1Services

/// What an RX Log entry's path bytes mean, which decides how the detail sheet shows them.
enum RxLogPathFraming: Equatable {
  /// Hops already traversed, first repeater first: flood packets and adverts. The originator never adds itself.
  case traversed
  /// Hops still ahead: firmware strips each forwarder from a direct packet's path.
  case remaining
  /// Path bytes are per-hop SNR values; the route is the trace's target hashes.
  case trace

  private static let clipboardSeparator = ","

  init(entry: RxLogEntryDTO) {
    if entry.payloadType == .trace {
      self = .trace
    } else if entry.payloadType == .advert {
      self = .traversed
    } else if let packetPath = entry.packetPath {
      switch packetPath {
      case .traversedFloodHops:
        self = .traversed
      case .remainingDirectHops:
        self = .remaining
      case let .outboundRoute(route):
        self = route.isFlood ? .traversed : .remaining
      }
    } else if entry.isFlood {
      self = .traversed
    } else {
      self = .remaining
    }
  }

  func hopHashes(for entry: RxLogEntryDTO) -> [Data] {
    switch self {
    case .traversed, .remaining: entry.pathHopHashes
    case .trace: entry.traceTargetHashes ?? []
    }
  }

  func clipboardPath(for entry: RxLogEntryDTO) -> String? {
    let hops = hopHashes(for: entry)
    guard !hops.isEmpty else { return nil }
    return hops.map { $0.uppercaseHexString() }.joined(separator: Self.clipboardSeparator)
  }
}
