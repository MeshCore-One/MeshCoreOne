import Foundation
internal import MC1FFIBindings

public enum MeshSeqSynth: Sendable {
  public static let defaultSampleRate: Double = 44100
  public static let defaultMaxLoopDurationSeconds: Double = 300

  public struct Plan: Sendable {
    private let inner: MC1FFIBindings.MeshSeqPreparedPlan

    init(inner: MC1FFIBindings.MeshSeqPreparedPlan) {
      self.inner = inner
    }

    public var isPlayable: Bool {
      inner.isPlayable()
    }

    public var passDurationSeconds: Double {
      inner.passDurationSeconds()
    }

    public func makeStream(
      sampleRate: Double = MeshSeqSynth.defaultSampleRate,
      looping: Bool = false,
      startTimeSeconds: Double = 0,
      maxOutputSeconds: Double? = nil
    ) -> Stream {
      let handle = inner.createStream(
        sampleRate: sampleRate,
        looping: looping,
        startTimeSeconds: startTimeSeconds,
        maxOutputSeconds: maxOutputSeconds
      )
      return Stream(handle: handle)
    }
  }

  public struct Stream: Sendable {
    private let handle: MC1FFIBindings.MeshSeqSynthHandle

    fileprivate init(handle: MC1FFIBindings.MeshSeqSynthHandle) {
      self.handle = handle
    }

    public var isFinished: Bool {
      handle.isFinished()
    }

    public func setLooping(_ looping: Bool) {
      handle.setLooping(looping: looping)
    }

    public func renderChunkF32LE(frameCount: Int) -> Data? {
      guard frameCount > 0 else { return nil }
      return handle.renderChunkF32Le(frameCount: UInt32(clamping: frameCount))
    }

    public func renderChunk(frameCount: Int) -> [Float]? {
      guard let data = renderChunkF32LE(frameCount: frameCount) else {
        return nil
      }
      return MeshSeqSynth.decodeSamples(fromF32LE: data)
    }
  }

  public static func prepare(canonicalText: String) async -> Plan? {
    if Task.isCancelled { return nil }
    let cancelToken = FfiCancelToken()
    return await withTaskCancellationHandler {
      await prepareOffActor(canonicalText: canonicalText, cancelToken: cancelToken)
    } onCancel: {
      cancelToken.cancel()
    }
  }

  public static func prepare(payload: Data) async -> Plan? {
    if Task.isCancelled { return nil }
    let cancelToken = FfiCancelToken()
    return await withTaskCancellationHandler {
      await prepareOffActor(payload: payload, cancelToken: cancelToken)
    } onCancel: {
      cancelToken.cancel()
    }
  }

  public static func decodeSamples(fromF32LE data: Data) -> [Float] {
    let floatSize = MemoryLayout<Float>.stride
    let sampleCount = data.count / floatSize
    guard sampleCount > 0 else { return [] }
    let byteCount = sampleCount * floatSize
    return [Float](unsafeUninitializedCapacity: sampleCount) { buffer, initializedCount in
      data.withUnsafeBytes { raw in
        guard let source = raw.baseAddress, let destination = buffer.baseAddress else {
          initializedCount = 0
          return
        }
        #if _endian(little)
          memcpy(destination, source, byteCount)
        #else
          for index in 0..<sampleCount {
            let bits = UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: index * floatSize, as: UInt32.self))
            destination[index] = Float(bitPattern: bits)
          }
        #endif
        initializedCount = sampleCount
      }
    }
  }

  @concurrent
  private static func prepareOffActor(
    canonicalText: String,
    cancelToken: FfiCancelToken
  ) async -> Plan? {
    if Task.isCancelled {
      cancelToken.cancel()
      return nil
    }
    guard let plan = prepareMeshSeqPlan(canonicalText: canonicalText, cancel: cancelToken) else {
      return nil
    }
    return Plan(inner: plan)
  }

  @concurrent
  private static func prepareOffActor(
    payload: Data,
    cancelToken: FfiCancelToken
  ) async -> Plan? {
    if Task.isCancelled {
      cancelToken.cancel()
      return nil
    }
    guard let plan = prepareMeshSeqPlanBytes(bytes: payload, cancel: cancelToken) else {
      return nil
    }
    return Plan(inner: plan)
  }
}
