import Foundation
internal import MC1FFIBindings

public struct MaidenheadGridBounds: Sendable, Equatable {
  public let south: Double
  public let north: Double
  public let west: Double
  public let east: Double
  public let centerLatitude: Double
  public let centerLongitude: Double
  public let precision: MaidenheadLocator.Precision
}

public struct MaidenheadGridLineData: Sendable, Equatable {
  public let startLatitude: Double
  public let startLongitude: Double
  public let endLatitude: Double
  public let endLongitude: Double
}

public struct MaidenheadGridLabelData: Sendable, Equatable {
  public let latitude: Double
  public let longitude: Double
  public let text: String
}

public struct MaidenheadLongitudeRangeData: Sendable, Equatable {
  public let west: Double
  public let east: Double
}

public struct MaidenheadLabelStrideData: Sendable, Equatable {
  public let column: Int
  public let row: Int
}

public struct MaidenheadGridData: Sendable, Equatable {
  public let precision: MaidenheadLocator.Precision
  public let lines: [MaidenheadGridLineData]
  public let labels: [MaidenheadGridLabelData]
  public let coveredSouth: Double
  public let coveredNorth: Double
  public let coveredLongitudeRanges: [MaidenheadLongitudeRangeData]
  public let labelStride: MaidenheadLabelStrideData?
}

public enum MaidenheadLocator {
  public enum Precision: Int, Sendable, Equatable, CaseIterable {
    case field = 2
    case square = 4
    case subsquare = 6
    case extendedSquare = 8

    var ffiValue: MaidenheadPrecision {
      switch self {
      case .field: .field
      case .square: .square
      case .subsquare: .subsquare
      case .extendedSquare: .extendedSquare
      }
    }

    init(ffi: MaidenheadPrecision) {
      switch ffi {
      case .field: self = .field
      case .square: self = .square
      case .subsquare: self = .subsquare
      case .extendedSquare: self = .extendedSquare
      }
    }
  }

  public static func encode(latitude: Double, longitude: Double, precision: Precision) -> String? {
    MC1FFIBindings.encodeMaidenhead(latitude: latitude, longitude: longitude, precision: precision.ffiValue)
  }

  public static func decode(_ locator: String) -> MaidenheadGridBounds? {
    MC1FFIBindings.decodeMaidenhead(locator: locator).map {
      MaidenheadGridBounds(
        south: $0.south,
        north: $0.north,
        west: $0.west,
        east: $0.east,
        centerLatitude: $0.centerLatitude,
        centerLongitude: $0.centerLongitude,
        precision: Precision(ffi: $0.precision)
      )
    }
  }

  public static func spelledOut(_ square: String) -> String {
    MC1FFIBindings.maidenheadSpelledOut(square: square)
  }

  public static func longitudeRanges(west: Double, east: Double) -> [MaidenheadLongitudeRangeData]? {
    MC1FFIBindings.maidenheadLongitudeRanges(west: west, east: east)?.map {
      MaidenheadLongitudeRangeData(west: $0.west, east: $0.east)
    }
  }

  public static func buildGrid(
    south: Double,
    north: Double,
    west: Double,
    east: Double,
    pointsPerLongitudeDegree: Double,
    pointsPerLatitudeDegree: Double
  ) -> MaidenheadGridData? {
    MC1FFIBindings.buildMaidenheadGrid(
      south: south,
      north: north,
      west: west,
      east: east,
      pointsPerLongitudeDegree: pointsPerLongitudeDegree,
      pointsPerLatitudeDegree: pointsPerLatitudeDegree
    ).map { grid in
      MaidenheadGridData(
        precision: Precision(ffi: grid.precision),
        lines: grid.lines.map {
          MaidenheadGridLineData(
            startLatitude: $0.startLatitude,
            startLongitude: $0.startLongitude,
            endLatitude: $0.endLatitude,
            endLongitude: $0.endLongitude
          )
        },
        labels: grid.labels.map {
          MaidenheadGridLabelData(latitude: $0.latitude, longitude: $0.longitude, text: $0.text)
        },
        coveredSouth: grid.coveredSouth,
        coveredNorth: grid.coveredNorth,
        coveredLongitudeRanges: grid.coveredLongitudeRanges.map {
          MaidenheadLongitudeRangeData(west: $0.west, east: $0.east)
        },
        labelStride: grid.labelStride.map {
          MaidenheadLabelStrideData(column: Int($0.column), row: Int($0.row))
        }
      )
    }
  }
}
