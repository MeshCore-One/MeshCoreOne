import Foundation
internal import MC1FFIBindings

public enum OCVPresetCategory: Sendable, Equatable, Hashable {
  case batteryChemistry
  case deviceSpecific

  init(ffi: OcvPresetCategory) {
    switch ffi {
    case .batteryChemistry: self = .batteryChemistry
    case .deviceSpecific: self = .deviceSpecific
    }
  }
}

public enum OCVCurveValidationError: Sendable, Equatable, Hashable {
  case outOfRange(percent: Int)
  case notDescending

  init(ffi: OcvCurveValidationError) {
    switch ffi {
    case let .outOfRange(percent): self = .outOfRange(percent: Int(percent))
    case .notDescending: self = .notDescending
    }
  }
}

public enum BatteryLevelTier: Sendable, Equatable, Hashable {
  case critical
  case low
  case medium
  case full

  init(ffi: BatteryTier) {
    switch ffi {
    case .critical: self = .critical
    case .low: self = .low
    case .medium: self = .medium
    case .full: self = .full
    }
  }
}

public enum OCVPreset: String, CaseIterable, Codable, Sendable {
  case liIon
  case liFePO4
  case leadAcid
  case alkaline
  case niMH
  case lto
  case trackerT1000E
  case heltecPocket5000
  case heltecPocket10000
  case seeedWioTracker
  case seeedSolarNode
  case r1Neo
  case wisMeshTag
  case lilyGoTBeam1W
  case thinkNodeM6
  case thinkNodeM1
  case thinkNodeM5
  case thinkNodeM9
  case muziBase
  case meshTrackerX1
  case custom

  public static let validMillivoltRange: ClosedRange<Int> = 1000...99999

  var ffiValue: OcvPreset {
    switch self {
    case .liIon: .liIon
    case .liFePO4: .liFePo4
    case .leadAcid: .leadAcid
    case .alkaline: .alkaline
    case .niMH: .niMh
    case .lto: .lto
    case .trackerT1000E: .trackerT1000e
    case .heltecPocket5000: .heltecPocket5000
    case .heltecPocket10000: .heltecPocket10000
    case .seeedWioTracker: .seeedWioTracker
    case .seeedSolarNode: .seeedSolarNode
    case .r1Neo: .r1Neo
    case .wisMeshTag: .wisMeshTag
    case .lilyGoTBeam1W: .lilyGoTBeam1W
    case .thinkNodeM6: .thinkNodeM6
    case .thinkNodeM1: .thinkNodeM1
    case .thinkNodeM5: .thinkNodeM5
    case .thinkNodeM9: .thinkNodeM9
    case .muziBase: .muziBase
    case .meshTrackerX1: .meshTrackerX1
    case .custom: .custom
    }
  }

  init(ffi: OcvPreset) {
    switch ffi {
    case .liIon: self = .liIon
    case .liFePo4: self = .liFePO4
    case .leadAcid: self = .leadAcid
    case .alkaline: self = .alkaline
    case .niMh: self = .niMH
    case .lto: self = .lto
    case .trackerT1000e: self = .trackerT1000E
    case .heltecPocket5000: self = .heltecPocket5000
    case .heltecPocket10000: self = .heltecPocket10000
    case .seeedWioTracker: self = .seeedWioTracker
    case .seeedSolarNode: self = .seeedSolarNode
    case .r1Neo: self = .r1Neo
    case .wisMeshTag: self = .wisMeshTag
    case .lilyGoTBeam1W: self = .lilyGoTBeam1W
    case .thinkNodeM6: self = .thinkNodeM6
    case .thinkNodeM1: self = .thinkNodeM1
    case .thinkNodeM5: self = .thinkNodeM5
    case .thinkNodeM9: self = .thinkNodeM9
    case .muziBase: self = .muziBase
    case .meshTrackerX1: self = .meshTrackerX1
    case .custom: self = .custom
    }
  }

  private var info: OcvPresetInfo {
    MC1FFIBindings.ocvPresetInfo(preset: ffiValue)
  }

  public var ocvArray: [Int] {
    info.ocvMillivolts.map(Int.init)
  }

  public var displayName: String {
    info.displayName
  }

  public var category: OCVPresetCategory {
    OCVPresetCategory(ffi: info.category)
  }

  public static var selectablePresets: [OCVPreset] {
    MC1FFIBindings.allOcvPresetInfos()
      .filter { $0.preset != .custom }
      .map { OCVPreset(ffi: $0.preset) }
  }

  public static var batteryChemistryPresets: [OCVPreset] {
    MC1FFIBindings.allOcvPresetInfos()
      .filter { $0.category == .batteryChemistry }
      .map { OCVPreset(ffi: $0.preset) }
  }

  public static var nodePresets: [OCVPreset] {
    var presets = batteryChemistryPresets
    presets.append(.seeedSolarNode)
    return presets
  }

  public static func preset(forManufacturer name: String) -> OCVPreset? {
    MC1FFIBindings.ocvPresetForManufacturer(name: name).map(OCVPreset.init(ffi:))
  }
}

public enum BatteryCodec {
  public static func activeOCVArray(presetRaw: String?, customArray: String?) -> [Int] {
    MC1FFIBindings.activeOcvArray(presetRaw: presetRaw, customArray: customArray).map(Int.init)
  }

  public static func parseCustomOCVArray(_ raw: String) -> [Int]? {
    MC1FFIBindings.parseCustomOcvArray(raw: raw)?.map(Int.init)
  }

  public static func encodeCustomOCVArray(_ values: [Int]) -> String {
    MC1FFIBindings.encodeCustomOcvArray(values: values.map { UInt32(clamping: max(0, $0)) })
  }

  public static func validateCurve(_ values: [Int]) -> OCVCurveValidationError? {
    MC1FFIBindings.validateOcvCurve(
      values: values.map { UInt32(clamping: max(0, $0)) }
    ).map(OCVCurveValidationError.init(ffi:))
  }

  public static func fieldHasError(at index: Int, values: [Int]) -> Bool {
    guard index >= 0 else { return true }
    return MC1FFIBindings.ocvFieldHasError(
      index: UInt32(index),
      values: values.map { UInt32(clamping: max(0, $0)) }
    )
  }

  public static func percent(atIndex index: Int) -> Int? {
    guard index >= 0 else { return nil }
    return MC1FFIBindings.ocvPercentAtIndex(index: UInt32(index)).map(Int.init)
  }

  public static func loadEditorState(
    presetRaw: String?,
    customArray: String?
  ) -> (preset: OCVPreset, values: [Int]) {
    let state = MC1FFIBindings.loadOcvEditorState(presetRaw: presetRaw, customArray: customArray)
    return (OCVPreset(ffi: state.preset), state.values.map(Int.init))
  }

  public static func linearPercent(millivolts: Int) -> Int {
    Int(MC1FFIBindings.linearBatteryPercent(millivolts: UInt32(clamping: max(0, millivolts))))
  }

  public static func ocvPercent(millivolts: Int, ocvArray: [Int]) -> Int {
    Int(
      MC1FFIBindings.ocvVoltageToPercent(
        millivolts: UInt32(clamping: max(0, millivolts)),
        ocvMillivolts: ocvArray.map { UInt32(clamping: max(0, $0)) }
      )
    )
  }

  public static func estimatePercent(millivolts: Int, ocvArray: [Int]) -> Int {
    Int(
      MC1FFIBindings.estimateBatteryPercent(
        millivolts: UInt32(clamping: max(0, millivolts)),
        ocvMillivolts: ocvArray.map { UInt32(clamping: max(0, $0)) }
      )
    )
  }

  public static func tier(forPercent percent: Int) -> BatteryLevelTier {
    BatteryLevelTier(ffi: MC1FFIBindings.batteryTier(percent: UInt8(clamping: max(0, min(100, percent)))))
  }
}
