import Foundation
import MC1Services

enum MaidenheadGridBuilder {
  enum Update: Equatable, Sendable {
    case unchanged
    case replace(MaidenheadGrid)
    case invalid
  }

  static let maxLabelCount = 400
  static let subsquareSlotWidth = 48.0
  static let squareSlotWidth = 32.0
  static let fieldSlotWidth = 20.0
  static let slotHeight = 18.0

  static func longitudeRanges(west: Double, east: Double) -> [MaidenheadGrid.LongitudeRange]? {
    MaidenheadLocator.longitudeRanges(west: west, east: east)?.map {
      MaidenheadGrid.LongitudeRange(west: $0.west, east: $0.east)
    }
  }

  static func build(
    south: Double,
    north: Double,
    west: Double,
    east: Double,
    pointsPerLongitudeDegree: Double,
    pointsPerLatitudeDegree: Double
  ) -> MaidenheadGrid? {
    MaidenheadLocator.buildGrid(
      south: south,
      north: north,
      west: west,
      east: east,
      pointsPerLongitudeDegree: pointsPerLongitudeDegree,
      pointsPerLatitudeDegree: pointsPerLatitudeDegree
    ).map { grid in
      MaidenheadGrid(
        precision: grid.precision,
        lines: grid.lines.map {
          MaidenheadGrid.Line(
            startLatitude: $0.startLatitude,
            startLongitude: $0.startLongitude,
            endLatitude: $0.endLatitude,
            endLongitude: $0.endLongitude
          )
        },
        labels: grid.labels.map {
          MaidenheadGrid.Label(latitude: $0.latitude, longitude: $0.longitude, text: $0.text)
        },
        coveredSouth: grid.coveredSouth,
        coveredNorth: grid.coveredNorth,
        coveredLongitudeRanges: grid.coveredLongitudeRanges.map {
          MaidenheadGrid.LongitudeRange(west: $0.west, east: $0.east)
        },
        labelStride: grid.labelStride.map {
          MaidenheadGrid.LabelStride(column: $0.column, row: $0.row)
        }
      )
    }
  }

  static func update(
    previous: MaidenheadGrid?,
    south: Double,
    north: Double,
    west: Double,
    east: Double,
    pointsPerLongitudeDegree: Double,
    pointsPerLatitudeDegree: Double
  ) -> Update {
    guard let visibleRanges = longitudeRanges(west: west, east: east),
          let next = build(
            south: south,
            north: north,
            west: west,
            east: east,
            pointsPerLongitudeDegree: pointsPerLongitudeDegree,
            pointsPerLatitudeDegree: pointsPerLatitudeDegree
          ) else {
      return .invalid
    }
    if let previous,
       previous.precision == next.precision,
       previous.labelStride == next.labelStride,
       previous.covers(south: south, north: north, longitudeRanges: visibleRanges) {
      return .unchanged
    }
    return .replace(next)
  }
}
