import Foundation
internal import MC1FFIBindings

public enum RFCalculator {
  public struct ProfileSampleQuad: Equatable, Sendable {
    public let x: Double
    public let yTerrain: Double
    public let yLOS: Double
    public let fresnelRadius: Double

    public init(x: Double, yTerrain: Double, yLOS: Double, fresnelRadius: Double) {
      self.x = x
      self.yTerrain = yTerrain
      self.yLOS = yLOS
      self.fresnelRadius = fresnelRadius
    }
  }

  public static let speedOfLight: Double = 299_792_458
  public static let earthRadiusKm: Double = 6371
  public static let clearClearanceThreshold: Double = 80
  public static let marginalClearanceThreshold: Double = 60

  private static let inputSampleBytes = 16
  private static let obstructionBytes = 24
  private static let profileSampleBytes = 32

  public static func wavelength(frequencyMHz: Double) -> Double {
    rfWavelength(frequencyMhz: frequencyMHz)
  }

  public static func fresnelRadius(
    frequencyMHz: Double,
    distanceToAMeters: Double,
    distanceToBMeters: Double
  ) -> Double {
    rfFresnelRadius(
      frequencyMhz: frequencyMHz,
      d1Meters: distanceToAMeters,
      d2Meters: distanceToBMeters
    )
  }

  public static func earthBulge(
    distanceToAMeters: Double,
    distanceToBMeters: Double,
    refractionK: Double
  ) -> Double {
    rfEarthBulge(
      d1Meters: distanceToAMeters,
      d2Meters: distanceToBMeters,
      refractionK: refractionK
    )
  }

  public static func pathLoss(distanceMeters: Double, frequencyMHz: Double) -> Double {
    rfPathLoss(distanceMeters: distanceMeters, frequencyMhz: frequencyMHz)
  }

  public static func diffractionLoss(
    obstructionHeightMeters: Double,
    distanceToAMeters: Double,
    distanceToBMeters: Double,
    frequencyMHz: Double
  ) -> Double {
    rfDiffractionLoss(
      obstructionHeightMeters: obstructionHeightMeters,
      d1Meters: distanceToAMeters,
      d2Meters: distanceToBMeters,
      frequencyMhz: frequencyMHz
    )
  }

  public static func analyzePath(
    elevationProfile: [ElevationSample],
    pointAHeightMeters: Double,
    pointBHeightMeters: Double,
    frequencyMHz: Double,
    refractionK: Double
  ) -> PathAnalysisResult {
    analyze(
      elevationProfile: elevationProfile[...],
      startHeightMeters: pointAHeightMeters,
      endHeightMeters: pointBHeightMeters,
      frequencyMHz: frequencyMHz,
      refractionK: refractionK,
      useFirstSampleAsOrigin: false
    )
  }

  public static func analyzePathSegment(
    elevationProfile: ArraySlice<ElevationSample>,
    startHeightMeters: Double,
    endHeightMeters: Double,
    frequencyMHz: Double,
    refractionK: Double
  ) -> PathAnalysisResult {
    analyze(
      elevationProfile: elevationProfile,
      startHeightMeters: startHeightMeters,
      endHeightMeters: endHeightMeters,
      frequencyMHz: frequencyMHz,
      refractionK: refractionK,
      useFirstSampleAsOrigin: true
    )
  }

  public static func profileSampleQuads(
    from elevationProfile: [ElevationSample],
    startHeightMeters: Double,
    endHeightMeters: Double,
    frequencyMHz: Double,
    refractionK: Double
  ) -> [ProfileSampleQuad] {
    guard !elevationProfile.isEmpty else { return [] }
    let packed = packSamples(elevationProfile[...])
    guard let raw = rfBuildProfileSamplesLe(
            samplesF64Le: packed,
            startHeightM: startHeightMeters,
            endHeightM: endHeightMeters,
            frequencyMhz: frequencyMHz,
            refractionK: refractionK
          ),
          raw.count.isMultiple(of: profileSampleBytes) else {
      return []
    }
    let count = raw.count / profileSampleBytes
    var quads: [ProfileSampleQuad] = []
    quads.reserveCapacity(count)
    raw.withUnsafeBytes { buffer in
      for index in 0..<count {
        let base = index * profileSampleBytes
        quads.append(ProfileSampleQuad(
          x: loadDoubleLE(from: buffer, offset: base),
          yTerrain: loadDoubleLE(from: buffer, offset: base + 8),
          yLOS: loadDoubleLE(from: buffer, offset: base + 16),
          fresnelRadius: loadDoubleLE(from: buffer, offset: base + 24)
        ))
      }
    }
    return quads
  }

  private static func analyze(
    elevationProfile: ArraySlice<ElevationSample>,
    startHeightMeters: Double,
    endHeightMeters: Double,
    frequencyMHz: Double,
    refractionK: Double,
    useFirstSampleAsOrigin: Bool
  ) -> PathAnalysisResult {
    let packed = packSamples(elevationProfile)
    guard let raw = rfAnalyzeProfileLe(
            samplesF64Le: packed,
            startHeightM: startHeightMeters,
            endHeightM: endHeightMeters,
            frequencyMhz: frequencyMHz,
            refractionK: refractionK,
            useFirstSampleAsOrigin: useFirstSampleAsOrigin
          ),
          raw.obstructionsF64Le.count.isMultiple(of: obstructionBytes) else {
      return emptyResult(frequencyMHz: frequencyMHz, refractionK: refractionK)
    }

    let count = raw.obstructionsF64Le.count / obstructionBytes
    var obstructionPoints: [ObstructionPoint] = []
    obstructionPoints.reserveCapacity(count)
    raw.obstructionsF64Le.withUnsafeBytes { buffer in
      for index in 0..<count {
        let base = index * obstructionBytes
        obstructionPoints.append(ObstructionPoint(
          distanceFromAMeters: loadDoubleLE(from: buffer, offset: base),
          obstructionHeightMeters: loadDoubleLE(from: buffer, offset: base + 8),
          fresnelClearancePercent: loadDoubleLE(from: buffer, offset: base + 16)
        ))
      }
    }

    return PathAnalysisResult(
      distanceMeters: raw.distanceMeters,
      freeSpacePathLoss: raw.freeSpacePathLoss,
      peakDiffractionLoss: raw.peakDiffractionLoss,
      totalPathLoss: raw.totalPathLoss,
      clearanceStatus: clearanceStatus(from: raw.clearanceStatus),
      worstClearancePercent: raw.worstClearancePercent,
      obstructionPoints: obstructionPoints,
      frequencyMHz: raw.frequencyMhz,
      refractionK: raw.refractionK
    )
  }

  private static func packSamples(_ elevationProfile: ArraySlice<ElevationSample>) -> Data {
    var data = Data()
    data.reserveCapacity(elevationProfile.count * inputSampleBytes)
    for sample in elevationProfile {
      appendLittleEndian(sample.distanceFromAMeters, to: &data)
      appendLittleEndian(sample.elevation, to: &data)
    }
    return data
  }

  private static func appendLittleEndian(_ value: Double, to data: inout Data) {
    var bits = value.bitPattern.littleEndian
    withUnsafeBytes(of: &bits) { data.append(contentsOf: $0) }
  }

  private static func loadDoubleLE(from buffer: UnsafeRawBufferPointer, offset: Int) -> Double {
    let bits = UInt64(littleEndian: buffer.loadUnaligned(fromByteOffset: offset, as: UInt64.self))
    return Double(bitPattern: bits)
  }

  private static func emptyResult(frequencyMHz: Double, refractionK: Double) -> PathAnalysisResult {
    PathAnalysisResult(
      distanceMeters: 0,
      freeSpacePathLoss: 0,
      peakDiffractionLoss: 0,
      totalPathLoss: 0,
      clearanceStatus: .blocked,
      worstClearancePercent: 0,
      obstructionPoints: [],
      frequencyMHz: frequencyMHz,
      refractionK: refractionK
    )
  }

  private static func clearanceStatus(from status: RfClearanceStatus) -> ClearanceStatus {
    switch status {
    case .clear: .clear
    case .marginal: .marginal
    case .partialObstruction: .partialObstruction
    case .blocked: .blocked
    }
  }
}
