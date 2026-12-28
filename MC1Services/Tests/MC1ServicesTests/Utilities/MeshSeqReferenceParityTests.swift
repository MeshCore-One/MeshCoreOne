import Foundation
@testable import MC1Services
import Testing

@Suite("MeshSeq reference parity")
struct MeshSeqReferenceParityTests {
  @Test
  func `pickup and swing passes start at zero and do not drift across loops`() async throws {
    let aligned = MeshSeqCodec.text(fromPayload: Data([0x44, 0x50, 0x15, 60, 0, 1, 0x0B, 0x01, 0x01, 0x00, 5, 1, 2, 8, 1, 50]))
    let shortened = MeshSeqCodec.text(fromPayload: Data([0x44, 0x50, 0x1D, 5, 60, 0, 1, 0x0A, 0x01, 0x01, 5, 1, 2, 8, 1, 50]))
    try await assertPassAndLoop(aligned, expectStraightSpan: true)
    try await assertPassAndLoop(shortened, expectStraightSpan: false)
  }

  @Test(.timeLimit(.minutes(2)))
  func `rendered songs match the frozen WebKit reference`() async throws {
    let fixture = try SynthReferenceFile.load()
    #expect(!fixture.songs.isEmpty)
    let misses = try await songMisses(fixture)
    let worst = misses.sorted { $0.excess > $1.excess }.prefix(ParityLimits.reportedMisses)
    let summary = worst.map(\.message).joined(separator: "\n")
    #expect(misses.isEmpty, Comment(rawValue: "\(misses.count) mismatches\n\(summary)"))
  }
}

private func assertPassAndLoop(_ text: String, expectStraightSpan: Bool) async throws {
  guard case let .sequence(summary) = MeshSeqCodec.content(from: text) else {
    Issue.record("Expected sequence summary for pickup/swing test")
    return
  }
  let plan = try #require(await MeshSeqSynth.prepare(canonicalText: text))
  if expectStraightSpan {
    #expect(abs(plan.passDurationSeconds - summary.durationSeconds) < ParityLimits.passEqualitySeconds)
  } else {
    #expect(abs(plan.passDurationSeconds - summary.durationSeconds) > ParityLimits.passSeparationSeconds)
  }

  let sampleRate = MeshSeqSynth.defaultSampleRate
  let rendered = ReferenceRender.render(
    plan: plan,
    sampleRate: sampleRate,
    seconds: plan.passDurationSeconds * ParityLimits.loopPassCount,
    loop: true
  )
  let onset = ReferenceSpectrum.onsetSeconds(
    samples: rendered,
    sampleRate: sampleRate,
    threshold: Double(ParityLimits.loopOnsetAmplitude)
  )
  let firstPeak = ReferenceSpectrum.peakTime(samples: rendered, sampleRate: sampleRate, start: 0, duration: ParityLimits.loopPeakWindowSeconds)
  let secondPeak = ReferenceSpectrum.peakTime(
    samples: rendered,
    sampleRate: sampleRate,
    start: plan.passDurationSeconds,
    duration: ParityLimits.loopPeakWindowSeconds
  )
  #expect((onset ?? 1) < ParityLimits.loopFirstOnsetSeconds)
  guard let firstPeak, let secondPeak else {
    #expect(firstPeak != nil)
    #expect(secondPeak != nil)
    return
  }
  #expect(abs((secondPeak - firstPeak) - plan.passDurationSeconds) < ParityLimits.loopDriftSeconds)
}

private func songMisses(_ fixture: SynthReferenceFile) async throws -> [ParityMiss] {
  var misses: [ParityMiss] = []
  for entry in fixture.songs {
    guard let plan = await MeshSeqSynth.prepare(canonicalText: entry.text) else {
      misses.append(ParityMiss(excess: 1, message: "\(entry.name) failed to prepare"))
      continue
    }
    let passDelta = abs(plan.passDurationSeconds - entry.passSeconds)
    if passDelta > ParityLimits.songPassSeconds {
      misses.append(ParityMiss(excess: passDelta, message: "\(entry.name) pass \(plan.passDurationSeconds) vs \(entry.passSeconds)"))
    }
    let rendered = ReferenceRender.render(
      plan: plan,
      sampleRate: fixture.songSampleRate,
      seconds: fixture.songCaptureSeconds,
      loop: false
    )
    let headroomShiftDB = 20 * log10(max(entry.headroom, ParityLimits.amplitudeFloor))
    if let onset = ReferenceSpectrum.onsetSeconds(
      samples: rendered,
      sampleRate: fixture.songSampleRate,
      threshold: fixture.onsetThreshold * entry.headroom
    ) {
      let onsetDelta = abs(onset - entry.onsetSeconds)
      if onsetDelta > ParityLimits.songOnsetSeconds {
        misses.append(ParityMiss(excess: onsetDelta, message: "\(entry.name) onset \(onset) vs \(entry.onsetSeconds)"))
      }
    } else {
      misses.append(ParityMiss(excess: 1, message: "\(entry.name) produced no onset"))
    }
    let windows = ReferenceSpectrum.windowRMSDB(samples: rendered, sampleRate: fixture.songSampleRate, windowSeconds: fixture.songWindowSeconds)
    if windows.count != entry.windowRMSDB.count {
      misses.append(ParityMiss(excess: Double(abs(windows.count - entry.windowRMSDB.count)), message: "\(entry.name) windows \(windows.count) vs \(entry.windowRMSDB.count)"))
    }
    for (index, pair) in zip(windows, entry.windowRMSDB).enumerated() {
      let expectedDB = pair.1 + headroomShiftDB
      if pair.0 < ParityLimits.skippedWindowDB, expectedDB < ParityLimits.skippedWindowDB { continue }
      let limit = min(pair.0, expectedDB) < ParityLimits.quietComparisonDB
        ? ParityLimits.quietSongWindowDB
        : ParityLimits.songWindowDB
      let delta = abs(pair.0 - expectedDB)
      if delta > limit {
        misses.append(ParityMiss(excess: delta - limit, message: "\(entry.name) window \(index) \(pair.0) vs \(expectedDB)"))
      }
    }
  }
  return misses
}

private struct ParityMiss: Sendable {
  let excess: Double
  let message: String
}

private enum ParityLimits {
  static let passEqualitySeconds = 0.000_001
  static let passSeparationSeconds = 0.01
  static let loopPassCount = 2.25
  static let loopOnsetAmplitude: Float = 0.02
  static let loopFirstOnsetSeconds = 0.005
  static let loopDriftSeconds = 0.002
  static let loopPeakWindowSeconds = 0.02
  static let songPassSeconds = 0.001
  static let songOnsetSeconds = 0.02
  static let songWindowDB = 3.5
  static let quietComparisonDB = -40.0
  static let quietSongWindowDB = 8.0
  static let skippedWindowDB = -55.0
  static let reportedMisses = 12
  static let amplitudeFloor = 1e-12
}

private enum ReferenceRender {
  static func render(plan: MeshSeqSynth.Plan, sampleRate: Double, seconds: Double, loop: Bool) -> [Float] {
    let stream = plan.makeStream(sampleRate: sampleRate, looping: loop)
    let target = Int((seconds * sampleRate).rounded(.up))
    var output: [Float] = []
    output.reserveCapacity(target)
    while output.count < target, !stream.isFinished {
      let frames = min(8192, target - output.count)
      guard let chunk = stream.renderChunk(frameCount: frames, looping: loop) else { break }
      output.append(contentsOf: chunk)
    }
    if output.count < target {
      output.append(contentsOf: repeatElement(0, count: target - output.count))
    }
    return output
  }
}

private enum ReferenceSpectrum {
  static func onsetSeconds(samples: [Float], sampleRate: Double, threshold: Double) -> Double? {
    let limit = Float(threshold)
    for (index, sample) in samples.enumerated() where abs(sample) >= limit {
      return Double(index) / sampleRate
    }
    return nil
  }

  static func peakTime(samples: [Float], sampleRate: Double, start: Double, duration: Double) -> Double? {
    let begin = max(0, Int((start * sampleRate).rounded()))
    let end = min(samples.count, begin + max(1, Int((duration * sampleRate).rounded())))
    guard begin < end else { return nil }
    var best = begin
    var bestMagnitude: Float = 0
    for index in begin..<end {
      let magnitude = abs(samples[index])
      if magnitude > bestMagnitude {
        bestMagnitude = magnitude
        best = index
      }
    }
    guard bestMagnitude >= ParityLimits.loopOnsetAmplitude else { return nil }
    return Double(best) / sampleRate
  }

  static func windowRMSDB(samples: [Float], sampleRate: Double, windowSeconds: Double) -> [Double] {
    let width = max(1, Int((windowSeconds * sampleRate).rounded()))
    var windows: [Double] = []
    var start = 0
    while start + width <= samples.count {
      var sum = 0.0
      for sample in samples[start..<(start + width)] {
        let value = Double(sample)
        sum += value * value
      }
      windows.append(20 * log10(max(sqrt(sum / Double(width)), ParityLimits.amplitudeFloor)))
      start += width
    }
    return windows
  }
}

private struct SynthReferenceFile: Decodable, Sendable {
  let onsetThreshold: Double
  let songSampleRate: Double
  let songCaptureSeconds: Double
  let songWindowSeconds: Double
  let songs: [SongMetric]

  struct SongMetric: Decodable, Sendable {
    let name: String
    let text: String
    let headroom: Double
    let passSeconds: Double
    let onsetSeconds: Double
    let windowRMSDB: [Double]
  }

  static func load() throws -> SynthReferenceFile {
    let url = try #require(Bundle.module.url(
      forResource: "meshseq-synth-reference",
      withExtension: "json",
      subdirectory: "Fixtures"
    ))
    return try JSONDecoder().decode(SynthReferenceFile.self, from: Data(contentsOf: url))
  }
}
