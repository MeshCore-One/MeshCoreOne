import Foundation

public struct ProfileSample: Equatable, Sendable {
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

  public var yTop: Double {
    yLOS + fresnelRadius
  }

  public var yBottom: Double {
    yLOS - fresnelRadius
  }

  public var yTop60: Double {
    yLOS + fresnelRadius * 0.6
  }

  public var yBottom60: Double {
    yLOS - fresnelRadius * 0.6
  }

  public var yVisibleBottom60: Double {
    min(max(yTerrain, yBottom60), yTop60)
  }

  public var isObstructed: Bool {
    yTerrain > yBottom60
  }

  public var yVisibleBottom: Double {
    min(max(yTerrain, yBottom), yTop)
  }
}
