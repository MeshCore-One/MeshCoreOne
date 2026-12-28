import Foundation
internal import MC1FFIBindings

public enum RFCalculator {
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

  public static func profileSamples(
    from elevationProfile: [ElevationSample],
    startHeightMeters: Double,
    endHeightMeters: Double,
    frequencyMHz: Double,
    refractionK: Double
  ) -> [ProfileSample] {
    guard !elevationProfile.isEmpty else { return [] }
    let points = elevationPoints(elevationProfile[...])
    return rfBuildProfileSamples(
      samples: points,
      startHeightM: startHeightMeters,
      endHeightM: endHeightMeters,
      frequencyMhz: frequencyMHz,
      refractionK: refractionK
    ).map { sample in
      ProfileSample(
        x: sample.x,
        yTerrain: sample.yTerrain,
        yLOS: sample.yLos,
        fresnelRadius: sample.fresnelRadius
      )
    }
  }

  private static func analyze(
    elevationProfile: ArraySlice<ElevationSample>,
    startHeightMeters: Double,
    endHeightMeters: Double,
    frequencyMHz: Double,
    refractionK: Double,
    useFirstSampleAsOrigin: Bool
  ) -> PathAnalysisResult {
    let raw = rfAnalyzeProfile(
      samples: elevationPoints(elevationProfile),
      startHeightM: startHeightMeters,
      endHeightM: endHeightMeters,
      frequencyMhz: frequencyMHz,
      refractionK: refractionK,
      useFirstSampleAsOrigin: useFirstSampleAsOrigin
    )

    return PathAnalysisResult(
      distanceMeters: raw.distanceMeters,
      freeSpacePathLoss: raw.freeSpacePathLoss,
      peakDiffractionLoss: raw.peakDiffractionLoss,
      totalPathLoss: raw.totalPathLoss,
      clearanceStatus: clearanceStatus(from: raw.clearanceStatus),
      worstClearancePercent: raw.worstClearancePercent,
      obstructionPoints: raw.obstructionPoints.map(obstructionPoint(from:)),
      peakObstructionPerRegion: raw.peakObstructionPerRegion.map(obstructionPoint(from:)),
      frequencyMHz: raw.frequencyMhz,
      refractionK: raw.refractionK
    )
  }

  private static func elevationPoints(_ elevationProfile: ArraySlice<ElevationSample>) -> [RfElevationPoint] {
    elevationProfile.map { sample in
      RfElevationPoint(
        distanceFromAMeters: sample.distanceFromAMeters,
        elevationMeters: sample.elevation
      )
    }
  }

  private static func obstructionPoint(from point: RfObstructionPoint) -> ObstructionPoint {
    ObstructionPoint(
      distanceFromAMeters: point.distanceFromAMeters,
      obstructionHeightMeters: point.obstructionHeightMeters,
      fresnelClearancePercent: point.fresnelClearancePercent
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
