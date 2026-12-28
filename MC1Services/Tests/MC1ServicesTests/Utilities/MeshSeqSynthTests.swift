import Foundation
import MC1FFIBindings
@testable import MC1Services
import Testing

@Suite("MeshSeq DSP Synthesizer Tests")
struct MeshSeqSynthTests {
  @Test
  func `ringtone demo renders finite non-silent audio within clipping ceiling`() async throws {
    let plan = try #require(await MeshSeqSynth.prepare(canonicalText: "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""))
    #expect(plan.isPlayable == true)
    #expect(plan.passDurationSeconds > 0)

    let stream = plan.makeStream(looping: false)
    var chunkCount = 0
    var maxAbs: Float = 0
    var sumSquares: Double = 0

    var allFinite = true
    while let chunk = stream.renderChunk(frameCount: 44100) {
      chunkCount += 1
      for sample in chunk {
        if !sample.isFinite { allFinite = false }
        let mag = abs(sample)
        if mag > maxAbs { maxAbs = mag }
        sumSquares += Double(sample) * Double(sample)
      }
      if chunkCount > 20 { break }
    }

    #expect(allFinite)
    #expect(chunkCount > 0)
    #expect(sumSquares > 0.01)
    #expect(maxAbs <= 0.9201)
    #expect(stream.isFinished == true)
  }

  @Test
  func `chunked streaming matches single pass across chunk and loop boundaries`() async throws {
    let echoDropsPayload = Data([0x44, 0x50, 0x01, 48, 102, 1, 0x6D])
    let text = MeshSeqCodec.text(fromPayload: echoDropsPayload)
    let plan = try #require(await MeshSeqSynth.prepare(canonicalText: text))

    let oneShotStream = plan.makeStream(looping: true)
    let continuous = oneShotStream.renderChunk(frameCount: 88200) ?? []

    let chunkedStream = plan.makeStream(looping: true)
    let partA = chunkedStream.renderChunk(frameCount: 44100) ?? []
    let partB = chunkedStream.renderChunk(frameCount: 44100) ?? []
    let combined = partA + partB

    #expect(continuous.count == 88200)
    #expect(continuous.count == combined.count)
    var maxDiff: Float = 0
    for i in 0..<continuous.count {
      maxDiff = max(maxDiff, abs(continuous[i] - combined[i]))
    }
    #expect(maxDiff < 1e-6)
  }

  @Test
  func `looping stream honors maxOutputSeconds and startTimeSeconds`() async throws {
    let plan = try #require(await MeshSeqSynth.prepare(canonicalText: "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""))
    let sampleRate = 16000.0
    let maxSeconds = 1.5
    let expectedFrames = Int((maxSeconds * sampleRate).rounded())

    let stream = plan.makeStream(
      sampleRate: sampleRate,
      looping: true,
      startTimeSeconds: 0.5,
      maxOutputSeconds: maxSeconds
    )
    var renderedFrames = 0
    while let data = stream.renderChunkF32LE(frameCount: 8000) {
      #expect(data.count.isMultiple(of: MemoryLayout<Float>.stride))
      let samples = MeshSeqSynth.decodeSamples(fromF32LE: data)
      #expect(samples.count == data.count / MemoryLayout<Float>.stride)
      #expect(samples.allSatisfy { $0.isFinite && abs($0) <= 0.9201 })
      renderedFrames += samples.count
    }

    #expect(renderedFrames == expectedFrames)
    #expect(stream.isFinished == true)
    #expect(stream.renderChunk(frameCount: 1024) == nil)
  }

  @Test
  func `setLooping false allows looping stream to finish cleanly`() async throws {
    let plan = try #require(await MeshSeqSynth.prepare(canonicalText: "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""))
    let stream = plan.makeStream(sampleRate: 16000.0, looping: true)
    let firstChunk = try #require(stream.renderChunk(frameCount: 4096))
    #expect(firstChunk.count == 4096)

    stream.setLooping(false)
    var chunks = 0
    while let chunk = stream.renderChunk(frameCount: 16000) {
      #expect(chunk.allSatisfy { $0.isFinite })
      chunks += 1
      if chunks > 20 { break }
    }
    #expect(chunks > 0)
    #expect(stream.isFinished == true)
    #expect(stream.renderChunk(frameCount: 1024) == nil)
  }

  @Test
  func `cancelled task and FfiCancelToken abort prepare cleanly`() async {
    let text = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    #expect(prepareMeshSeqPlan(canonicalText: text, cancel: FfiCancelToken()) != nil)

    let cancelledToken = FfiCancelToken()
    cancelledToken.cancel()
    #expect(prepareMeshSeqPlan(canonicalText: text, cancel: cancelledToken) == nil)

    let gate = AsyncStream<Void>.makeStream()
    let ready = AsyncStream<Void>.makeStream()
    let task = Task { () -> MeshSeqSynth.Plan? in
      ready.continuation.yield()
      for await _ in gate.stream {
        break
      }
      return await MeshSeqSynth.prepare(canonicalText: text)
    }
    for await _ in ready.stream {
      break
    }
    task.cancel()
    gate.continuation.finish()
    let cancelledPlan = await task.value
    #expect(cancelledPlan == nil)
  }

  @Test
  func `zero-duration or invalid sequence returns nil without NaN or hang`() async throws {
    let zeroDuration = MeshSeqCodec.text(fromPayload: Data([0x44, 0x50, 0x80]))
    #expect(await MeshSeqSynth.prepare(canonicalText: zeroDuration) == nil)
    #expect(await MeshSeqSynth.prepare(canonicalText: "sq1:invalid!") == nil)

    let plan = try #require(await MeshSeqSynth.prepare(canonicalText: "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""))
    let cappedStream = plan.makeStream(maxOutputSeconds: 0)
    #expect(cappedStream.isFinished == true)
    #expect(cappedStream.renderChunk(frameCount: 44100) == nil)
  }

  @Test
  func `extension 10 fast arp renders finite non-silent audio`() async throws {
    let fastArpText = "sq1:*t#BM5X/?*YhdzTc*TsaYJu_itcEuC?B=O,+<VPB{t!#)@^K#FVBDH9FvD"
    let plan = try #require(await MeshSeqSynth.prepare(canonicalText: fastArpText))
    #expect(plan.isPlayable == true)

    let stream = plan.makeStream(looping: false)
    let chunk = stream.renderChunk(frameCount: 22050) ?? []
    #expect(chunk.count == 22050)
    #expect(chunk.contains { abs($0) > 1e-4 })
    #expect(chunk.allSatisfy { $0.isFinite && abs($0) <= 0.9201 })
  }
}
