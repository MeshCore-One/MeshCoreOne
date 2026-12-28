import Foundation

/// Complete analysis result for a path
public struct PathAnalysisResult: Equatable, Sendable {
  public let distanceMeters: Double
  public let freeSpacePathLoss: Double
  /// Peak diffraction loss from the single worst knife-edge obstruction (not cumulative)
  public let peakDiffractionLoss: Double
  public let totalPathLoss: Double
  public let clearanceStatus: ClearanceStatus
  public let worstClearancePercent: Double
  public let obstructionPoints: [ObstructionPoint]
  public let peakObstructionPerRegion: [ObstructionPoint]
  public let frequencyMHz: Double
  public let refractionK: Double

  public init(
    distanceMeters: Double,
    freeSpacePathLoss: Double,
    peakDiffractionLoss: Double,
    totalPathLoss: Double,
    clearanceStatus: ClearanceStatus,
    worstClearancePercent: Double,
    obstructionPoints: [ObstructionPoint],
    peakObstructionPerRegion: [ObstructionPoint] = [],
    frequencyMHz: Double,
    refractionK: Double
  ) {
    self.distanceMeters = distanceMeters
    self.freeSpacePathLoss = freeSpacePathLoss
    self.peakDiffractionLoss = peakDiffractionLoss
    self.totalPathLoss = totalPathLoss
    self.clearanceStatus = clearanceStatus
    self.worstClearancePercent = worstClearancePercent
    self.obstructionPoints = obstructionPoints
    self.peakObstructionPerRegion = peakObstructionPerRegion
    self.frequencyMHz = frequencyMHz
    self.refractionK = refractionK
  }

  public var distanceKm: Double {
    distanceMeters / 1000
  }

  /// RFCalculator uses zero distance for unusable clearance data,
  /// allowing callers to distinguish missing data from an obstructed path.
  public var isValid: Bool {
    distanceMeters > 0
  }

  public var worstObstructionPoint: ObstructionPoint? {
    obstructionPoints.min(by: { $0.fresnelClearancePercent < $1.fresnelClearancePercent })
  }
}
