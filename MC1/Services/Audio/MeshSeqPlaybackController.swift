import AVFoundation
import Foundation
import MC1Services
import OSLog

@Observable
@MainActor
final class MeshSeqPlaybackController {
  enum PlaybackSource: Hashable, Sendable {
    case payload(Data)
    case canonicalText(String)

    init(summary: MeshSeqSummary) {
      if let payload = summary.payloadBytes, !payload.isEmpty {
        self = .payload(payload)
      } else {
        self = .canonicalText(summary.canonicalText)
      }
    }
  }

  private static let lookaheadSeconds: Double = 1.5
  private static let chunkSeconds: Double = 1.0
  private static let pollInterval: Duration = .milliseconds(100)
  private static let defaultMaxLoopDurationSeconds: Double = MeshSeqSynth.defaultMaxLoopDurationSeconds

  private(set) var activeTarget: MeshSeqPlaybackTarget?
  private(set) var isPlaying = false
  private(set) var isLooping = false
  private(set) var durationSeconds: Double = 0
  private var loopOverrides: [MeshSeqPlaybackTarget: Bool] = [:]
  var errorMessage: String?

  @ObservationIgnored private let backend: any MeshSeqAudioBackend
  @ObservationIgnored private let notificationCenter: NotificationCenter
  @ObservationIgnored private let maxLoopDurationSeconds: Double
  @ObservationIgnored private let logger = Logger(subsystem: "com.mc1", category: "MeshSeqPlayback")

  @ObservationIgnored private var playbackGeneration: UInt64 = 0
  @ObservationIgnored private var playbackTask: Task<Void, Never>?
  @ObservationIgnored private var playbackStartOffsetSeconds: Double = 0
  @ObservationIgnored private var playbackWallStart: ContinuousClock.Instant?
  @ObservationIgnored private var activeSource: PlaybackSource?
  @ObservationIgnored private var cachedPlan: (source: PlaybackSource, plan: MeshSeqSynth.Plan)?
  @ObservationIgnored var observerTokens: [NSObjectProtocol] = []

  init(
    backend: any MeshSeqAudioBackend = AVAudioMeshSeqBackend(),
    notificationCenter: NotificationCenter = .default,
    maxLoopDurationSeconds: Double = MeshSeqPlaybackController.defaultMaxLoopDurationSeconds
  ) {
    self.backend = backend
    self.notificationCenter = notificationCenter
    self.maxLoopDurationSeconds = maxLoopDurationSeconds
    installAudioObservers(on: notificationCenter)
  }

  isolated deinit {
    let center = notificationCenter
    for token in observerTokens {
      center.removeObserver(token)
    }
  }

  func resolvedLoop(for target: MeshSeqPlaybackTarget, defaultLoop: Bool) -> Bool {
    if activeTarget == target, isPlaying {
      return isLooping
    }
    return loopOverrides[target] ?? defaultLoop
  }

  func togglePlay(target: MeshSeqPlaybackTarget, summary: MeshSeqSummary) {
    togglePlay(
      target: target,
      source: PlaybackSource(summary: summary),
      defaultLoop: summary.loopByDefault
    )
  }

  func togglePlay(target: MeshSeqPlaybackTarget, payload: Data, defaultLoop: Bool) {
    togglePlay(target: target, source: .payload(payload), defaultLoop: defaultLoop)
  }

  func togglePlay(target: MeshSeqPlaybackTarget, canonicalText: String, defaultLoop: Bool) {
    togglePlay(target: target, source: .canonicalText(canonicalText), defaultLoop: defaultLoop)
  }

  private func togglePlay(target: MeshSeqPlaybackTarget, source: PlaybackSource, defaultLoop: Bool) {
    if activeTarget == target, isPlaying {
      stop()
    } else {
      play(target: target, source: source, loop: resolvedLoop(for: target, defaultLoop: defaultLoop))
    }
  }

  func play(target: MeshSeqPlaybackTarget, summary: MeshSeqSummary, loop: Bool, initialFraction: Double = 0) {
    play(
      target: target,
      source: PlaybackSource(summary: summary),
      loop: loop,
      initialFraction: initialFraction
    )
  }

  func play(target: MeshSeqPlaybackTarget, payload: Data, loop: Bool, initialFraction: Double = 0) {
    play(target: target, source: .payload(payload), loop: loop, initialFraction: initialFraction)
  }

  func play(target: MeshSeqPlaybackTarget, canonicalText: String, loop: Bool, initialFraction: Double = 0) {
    play(target: target, source: .canonicalText(canonicalText), loop: loop, initialFraction: initialFraction)
  }

  private func play(target: MeshSeqPlaybackTarget, source: PlaybackSource, loop: Bool, initialFraction: Double = 0) {
    let clamped = min(max(initialFraction, 0), 1)
    startPlayback(
      target: target,
      source: source,
      loop: loop,
      startOffsetSeconds: nil,
      initialFraction: clamped
    )
  }

  func toggleLoop(target: MeshSeqPlaybackTarget, summary: MeshSeqSummary) {
    toggleLoop(
      target: target,
      source: PlaybackSource(summary: summary),
      defaultLoop: summary.loopByDefault
    )
  }

  func toggleLoop(target: MeshSeqPlaybackTarget, payload: Data, defaultLoop: Bool) {
    toggleLoop(target: target, source: .payload(payload), defaultLoop: defaultLoop)
  }

  func toggleLoop(target: MeshSeqPlaybackTarget, canonicalText: String, defaultLoop: Bool) {
    toggleLoop(target: target, source: .canonicalText(canonicalText), defaultLoop: defaultLoop)
  }

  private func toggleLoop(target: MeshSeqPlaybackTarget, source: PlaybackSource, defaultLoop: Bool) {
    if target == activeTarget, isPlaying {
      let updatedLoop = !isLooping
      loopOverrides[target] = updatedLoop
      let offset = currentPlaybackTime()
      startPlayback(
        target: target,
        source: source,
        loop: updatedLoop,
        startOffsetSeconds: offset,
        initialFraction: 0
      )
    } else {
      let currentLoop = loopOverrides[target] ?? defaultLoop
      loopOverrides[target] = !currentLoop
    }
  }

  func seek(to fraction: Double, for target: MeshSeqPlaybackTarget) {
    guard target == activeTarget, let source = activeSource else { return }
    let clamped = min(max(fraction, 0), 1)
    let targetOffset: Double? = durationSeconds > 0 ? clamped * durationSeconds : nil
    startPlayback(
      target: target,
      source: source,
      loop: isLooping,
      startOffsetSeconds: targetOffset,
      initialFraction: clamped
    )
  }

  func stop() {
    playbackGeneration &+= 1
    let previousTask = playbackTask
    previousTask?.cancel()
    resetIdleState()
    let backendToStop = backend
    playbackTask = Task { @MainActor in
      await previousTask?.value
      await backendToStop.stopAndDeactivate()
    }
  }

  func stop(ifScopeMatches scope: MeshSeqPlaybackScope) {
    loopOverrides = loopOverrides.filter { $0.key.scope != scope }
    guard activeTarget?.scope == scope else { return }
    stop()
  }

  func stop(ifMessageMatches messageID: UUID) {
    loopOverrides = loopOverrides.filter { $0.key.messageID != messageID }
    guard activeTarget?.messageID == messageID else { return }
    stop()
  }

  func stop(ifTargetMatches target: MeshSeqPlaybackTarget) {
    loopOverrides.removeValue(forKey: target)
    guard activeTarget == target else { return }
    stop()
  }

  func currentPlaybackTime() -> Double {
    guard isPlaying else { return 0 }
    let elapsed: Double = if let wallStart = playbackWallStart {
      durationIntervalSeconds(ContinuousClock.now - wallStart)
    } else {
      0
    }
    let raw = playbackStartOffsetSeconds + elapsed
    guard durationSeconds > 0 else { return 0 }
    if isLooping {
      return raw.truncatingRemainder(dividingBy: durationSeconds)
    }
    return min(raw, durationSeconds)
  }

  func progressFraction() -> Double {
    guard isPlaying, durationSeconds > 0 else { return 0 }
    return min(max(currentPlaybackTime() / durationSeconds, 0), 1)
  }

  private func startPlayback(
    target: MeshSeqPlaybackTarget,
    source: PlaybackSource,
    loop: Bool,
    startOffsetSeconds: Double?,
    initialFraction: Double
  ) {
    playbackGeneration &+= 1
    let generation = playbackGeneration
    let previousTask = playbackTask
    previousTask?.cancel()

    let isSameSequence = activeSource == source
    activeTarget = target
    activeSource = source
    isLooping = loop
    isPlaying = true
    if !isSameSequence {
      durationSeconds = 0
    }
    playbackStartOffsetSeconds = startOffsetSeconds ?? 0
    playbackWallStart = nil

    let capSeconds = loop ? max(1.0, maxLoopDurationSeconds) : nil
    playbackTask = Task { @MainActor [weak self] in
      await previousTask?.value
      guard let self, !Task.isCancelled, playbackGeneration == generation else { return }
      await runPlayback(
        generation: generation,
        source: source,
        loop: loop,
        startOffsetSeconds: startOffsetSeconds,
        initialFraction: initialFraction,
        maxOutputSeconds: capSeconds
      )
    }
  }

  private func runPlayback(
    generation: UInt64,
    source: PlaybackSource,
    loop: Bool,
    startOffsetSeconds: Double?,
    initialFraction: Double,
    maxOutputSeconds: Double?
  ) async {
    let prepared: MeshSeqSynth.Plan?
    if let cached = cachedPlan, cached.source == source {
      prepared = cached.plan
    } else {
      await backend.stopPlayback()
      guard !Task.isCancelled, playbackGeneration == generation else { return }
      let decoded: MeshSeqSynth.Plan? = switch source {
      case let .payload(payload):
        await MeshSeqSynth.prepare(payload: payload)
      case let .canonicalText(canonicalText):
        await MeshSeqSynth.prepare(canonicalText: canonicalText)
      }
      guard !Task.isCancelled, playbackGeneration == generation else { return }
      if let decoded {
        cachedPlan = (source, decoded)
      }
      prepared = decoded
    }

    guard let prepared, prepared.isPlayable else {
      if playbackGeneration == generation {
        await backend.stopAndDeactivate()
        if !Task.isCancelled, playbackGeneration == generation {
          resetIdleState()
        }
      }
      return
    }

    durationSeconds = prepared.passDurationSeconds
    let resolvedOffset = startOffsetSeconds ?? (initialFraction * durationSeconds)
    playbackStartOffsetSeconds = min(max(0, resolvedOffset), max(0, durationSeconds))

    do {
      try await backend.start(sampleRate: MeshSeqSynth.defaultSampleRate)
    } catch {
      if !Task.isCancelled, playbackGeneration == generation {
        await backend.stopAndDeactivate()
        guard !Task.isCancelled, playbackGeneration == generation else { return }
        logger.error("Failed to start MeshSeq audio backend: \(error.localizedDescription)")
        errorMessage = L10n.Chats.Chats.Meshseq.playbackFailed
        resetIdleState()
      }
      return
    }

    guard !Task.isCancelled, playbackGeneration == generation else {
      await backend.stopAndDeactivate()
      return
    }

    await streamChunks(
      generation: generation,
      plan: prepared,
      loop: loop,
      startOffsetSeconds: playbackStartOffsetSeconds,
      maxOutputSeconds: maxOutputSeconds
    )
  }

  private func streamChunks(
    generation: UInt64,
    plan: MeshSeqSynth.Plan,
    loop: Bool,
    startOffsetSeconds: Double,
    maxOutputSeconds: Double?
  ) async {
    let sampleRate = MeshSeqSynth.defaultSampleRate
    let chunkFrames = max(1, Int((Self.chunkSeconds * sampleRate).rounded()))
    let stream = plan.makeStream(
      sampleRate: sampleRate,
      looping: loop,
      startTimeSeconds: startOffsetSeconds,
      maxOutputSeconds: maxOutputSeconds
    )
    var scheduledSamples: Int64 = 0
    var scheduledAny = false

    while !Task.isCancelled, playbackGeneration == generation, !stream.isFinished {
      let playedSamples = await estimatedPlayedSamples(sampleRate: sampleRate, generation: generation)
      let bufferedSeconds = Double(max(Int64(0), scheduledSamples - playedSamples)) / sampleRate
      if bufferedSeconds >= Self.lookaheadSeconds {
        try? await Task.sleep(for: Self.pollInterval)
        continue
      }

      let samples = await Self.renderNextChunkOffMain(stream: stream, frameCount: chunkFrames)
      guard !Task.isCancelled, playbackGeneration == generation else { break }
      guard let samples, !samples.isEmpty else { break }

      do {
        try await backend.scheduleChunk(samples)
        if !scheduledAny {
          playbackWallStart = ContinuousClock.now
        }
        scheduledSamples += Int64(samples.count)
        scheduledAny = true
      } catch {
        logger.error("Failed to schedule MeshSeq audio chunk: \(error.localizedDescription)")
        errorMessage = L10n.Chats.Chats.Meshseq.playbackFailed
        break
      }
    }

    if scheduledAny, !Task.isCancelled, playbackGeneration == generation {
      while !Task.isCancelled, playbackGeneration == generation {
        let played = await estimatedPlayedSamples(sampleRate: sampleRate, generation: generation)
        if played >= scheduledSamples { break }
        let remaining = Double(scheduledSamples - played) / sampleRate
        if remaining <= 0.01 { break }
        try? await Task.sleep(for: Self.pollInterval)
      }
    }

    if playbackGeneration == generation {
      await backend.stopAndDeactivate()
      if playbackGeneration == generation {
        resetIdleState()
      }
    }
  }

  private func estimatedPlayedSamples(sampleRate: Double, generation: UInt64) async -> Int64 {
    if let backendSample = await backend.currentPlaybackSampleTime() {
      if backendSample > 0, playbackGeneration == generation {
        playbackWallStart = ContinuousClock.now - .seconds(Double(backendSample) / sampleRate)
      }
      return backendSample
    }
    guard let wallStart = playbackWallStart else { return 0 }
    let elapsed = durationIntervalSeconds(ContinuousClock.now - wallStart)
    return max(0, Int64((elapsed * sampleRate).rounded()))
  }

  private func resetIdleState() {
    activeTarget = nil
    activeSource = nil
    isPlaying = false
    isLooping = false
    durationSeconds = 0
    playbackStartOffsetSeconds = 0
    playbackWallStart = nil
    playbackTask = nil
  }

  @concurrent
  private static func renderNextChunkOffMain(
    stream: MeshSeqSynth.Stream,
    frameCount: Int
  ) async -> [Float]? {
    stream.renderChunk(frameCount: frameCount)
  }

  private func durationIntervalSeconds(_ duration: Duration) -> Double {
    let (seconds, attoseconds) = duration.components
    return Double(seconds) + Double(attoseconds) * 1e-18
  }
}
