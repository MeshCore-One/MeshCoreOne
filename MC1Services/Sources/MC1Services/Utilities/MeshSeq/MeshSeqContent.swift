import Foundation

public struct MeshSeqSummary: Sendable, Hashable {
  public static let waveformBarCount = 48

  public let canonicalText: String
  public let payloadBytes: Data?
  public let payloadByteCount: Int
  public let durationSeconds: Double
  public let isPlayable: Bool
  public let bpm: Int
  public let meterLabel: String
  public let voiceCount: Int
  public let hasDrums: Bool
  public let loopByDefault: Bool
  public let message: String?
  public let waveformBars: [Float]

  public init(
    canonicalText: String,
    payloadByteCount: Int,
    durationSeconds: Double,
    isPlayable: Bool,
    bpm: Int,
    meterLabel: String,
    voiceCount: Int,
    hasDrums: Bool,
    loopByDefault: Bool,
    message: String?,
    waveformBars: [Float],
    payloadBytes: Data? = nil
  ) {
    self.canonicalText = canonicalText
    self.payloadBytes = payloadBytes
    self.payloadByteCount = payloadByteCount
    self.durationSeconds = durationSeconds
    self.isPlayable = isPlayable
    self.bpm = bpm
    self.meterLabel = meterLabel
    self.voiceCount = voiceCount
    self.hasDrums = hasDrums
    self.loopByDefault = loopByDefault
    self.message = message
    self.waveformBars = waveformBars
  }
}

public enum MeshSeqContent: Sendable, Hashable {
  case sequence(MeshSeqSummary)
}
