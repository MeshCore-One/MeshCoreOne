import Foundation

/// Gate for `SKTestSession` suites affected by StoreKit product-loading failures on iOS 26.
/// Other runtimes execute the suites; `make test-store` pins iOS 18.x explicitly.
enum StoreKitTestAvailability {
  static let brokenMajorVersion = 26

  static var servesProducts: Bool {
    ProcessInfo.processInfo.operatingSystemVersion.majorVersion != brokenMajorVersion
  }

  /// iOS 27 simulators commit `product.purchase()` without listing it on `Transaction.unfinished`.
  static var surfacesUnfinishedTransactions: Bool {
    ProcessInfo.processInfo.operatingSystemVersion.majorVersion < 27
  }
}
