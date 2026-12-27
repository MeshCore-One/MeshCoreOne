import AppIntents
import MC1LegacyMigration
import MC1Services
import os
import SwiftUI
import TipKit
import UIKit
import UserNotifications

private let logger = Logger(subsystem: "com.mc1", category: "MC1App")

private struct MigrationRunKey: Equatable {
  let paths: LegacyMigrationPaths
  let attempt: UInt64
}

@MainActor
private final class MC1LaunchDelegate: NSObject, UIApplicationDelegate {
  private struct PendingLaunch {
    let isProtectedDataAvailable: Bool
    let requestsBluetoothRestoration: Bool
  }

  private weak static var controller: AppBootstrapController?
  private static var pendingLaunchBeforeAttach: PendingLaunch?

  static func attach(_ controller: AppBootstrapController) {
    self.controller = controller
    guard let pending = pendingLaunchBeforeAttach else { return }
    pendingLaunchBeforeAttach = nil
    controller.startInitialBootstrap(isProtectedDataAvailable: pending.isProtectedDataAvailable)
    if pending.requestsBluetoothRestoration {
      controller.requestBluetoothRestoration()
    }
  }

  func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
  ) -> Bool {
    guard ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil else {
      return true
    }
    let isProtected = application.isProtectedDataAvailable
    let requestsBLE = (launchOptions?[.bluetoothCentrals] as? [String])?
      .contains(ConnectionManager.bleCentralRestorationIdentifier) == true
    if let controller = Self.controller {
      controller.startInitialBootstrap(isProtectedDataAvailable: isProtected)
      if requestsBLE {
        controller.requestBluetoothRestoration()
      }
    } else {
      Self.pendingLaunchBeforeAttach = PendingLaunch(
        isProtectedDataAvailable: isProtected,
        requestsBluetoothRestoration: requestsBLE
      )
    }
    return true
  }
}

@Observable
@MainActor
private final class AppBootstrapController {
  private enum PostMigrationOpenResult: Sendable {
    case ready(RustRuntimeHost, openedWithProtectedData: Bool)
    case deferredUntilUnlock
  }

  private static let bootstrapQueue = DispatchQueue(
    label: "com.mc1.bootstrap",
    qos: .userInitiated
  )

  private(set) var machine = AppBootstrapStateMachine()
  private var latestScenePhase: ScenePhase?
  private var hasStartedReadyLaunch = false
  var migrationProgress: LegacyMigrationProgress?
  let appState: AppState
  private let intentBridge: IntentBridge
  private let notificationRouter: NotificationCenterRouter
  @ObservationIgnored private var protectedDataObserver: (any NSObjectProtocol)?

  init(
    appState: AppState,
    intentBridge: IntentBridge,
    notificationRouter: NotificationCenterRouter
  ) {
    self.appState = appState
    self.intentBridge = intentBridge
    self.notificationRouter = notificationRouter
  }

  func configureForUnitTestHost() {
    execute(machine.configureForUnitTestHost())
  }

  func claimReadyLaunchStartup() -> Bool {
    guard !hasStartedReadyLaunch else { return false }
    hasStartedReadyLaunch = true
    return true
  }

  func startInitialBootstrap(isProtectedDataAvailable: Bool) {
    guard machine.state != .unitTestHost, !machine.hasStartedInitialBootstrap else { return }

    let paths: LegacyMigrationPaths?
    do {
      paths = try LegacyMigrationPaths.defaultApplicationSupport()
    } catch {
      logger.error("Failed to resolve Application Support paths: \(error.localizedDescription)")
      paths = nil
    }

    let probe: SwiftDataBootstrapProbe = if let paths {
      SwiftDataFingerprint.probeBootstrap(
        legacyStoreURL: paths.legacyStoreURL,
        dbDirectory: paths.dbDirectory,
        isProtectedDataAvailable: isProtectedDataAvailable
      )
    } else {
      isProtectedDataAvailable ? .noLegacyStore : .protectedDataInaccessible
    }

    execute(
      machine.applyInitialProbe(
        probe,
        paths: paths,
        isProtectedDataAvailable: isProtectedDataAvailable
      )
    )
  }

  func requestBluetoothRestoration() {
    execute(machine.requestBluetoothRestoration())
  }

  func sceneBecameActive() {
    let isProtected = UIApplication.shared.isProtectedDataAvailable
    execute(machine.sceneBecameActive(isProtectedDataAvailable: isProtected))
    if isProtected, machine.state == .ready {
      appState.connectionManager.rustHost?.enqueueProtectedDataAvailableNotification()
    }
  }

  func sceneLeftActive() {
    machine.sceneLeftActive()
  }

  func updateScenePhase(_ phase: ScenePhase) {
    latestScenePhase = phase
  }

  func enterBackground(host: RustRuntimeHost?) {
    appState.handleEnterBackground()
    // Flush the shared buffer, not services?.debugLogBuffer: while disconnected
    // services is nil, and unflushed entries die if iOS terminates the suspended app.
    Task {
      await BackgroundTaskRunner.live.run(named: "FlushBackgroundStores", host: host) {
        await DebugLogBuffer.shared?.flush()
        guard let host else { return }
        do {
          _ = try await host.prepareForBackground()
        } catch {
          logger.error("Background WAL drain failed: \(String(describing: error))")
        }
      }
    }
  }

  func retryMigration(isSceneActive: Bool) {
    migrationProgress = nil
    execute(machine.retryMigration(isSceneActive: isSceneActive))
  }

  func performForegroundMigration(paths: LegacyMigrationPaths) async {
    // Yield once so SwiftUI commits the progress view's first foreground frame before cloning/reading.
    await Task.yield()
    guard !Task.isCancelled else { return }

    if !UIApplication.shared.isProtectedDataAvailable {
      await waitForProtectedDataAvailable()
      guard !Task.isCancelled else { return }
    }

    let priorIdleTimerDisabled = UIApplication.shared.isIdleTimerDisabled
    UIApplication.shared.isIdleTimerDisabled = true
    defer {
      UIApplication.shared.isIdleTimerDisabled = priorIdleTimerDisabled
    }

    let cancelHandle = LegacyMigrationCancelHandle()

    do {
      let openResult = try await BackgroundTaskRunner.live.run(
        named: "LegacySwiftDataMigration",
        onExpiration: {
          cancelHandle.cancel()
        }
      ) { () async throws -> PostMigrationOpenResult in
        _ = try await LegacySwiftDataMigrator().migrate(
          paths: paths,
          cancelHandle: cancelHandle
        ) { [weak self] progress in
          Task { @MainActor [weak self] in
            self?.migrationProgress = progress
          }
        }
        return await self.openRuntimeHostOffMainForMigration()
      }

      switch openResult {
      case let .ready(host, openedWithProtectedData):
        adoptReadyRuntime(host, openedWithProtectedData: openedWithProtectedData)
        if !machine.isSceneActive,
           latestScenePhase == .background || UIApplication.shared.applicationState == .background {
          enterBackground(host: host)
        }
      case .deferredUntilUnlock:
        migrationProgress = nil
        execute(machine.runtimeOpenFailedWhileLocked())
      }
    } catch LegacyMigrationError.cancelled {
      if Task.isCancelled { return }
      logger.warning("Legacy SwiftData migration cancelled on background expiry")
      migrationProgress = nil
      execute(
        machine.migrationCancelled(
          paths: paths,
          isSceneActive: machine.isSceneActive,
          message: LegacyMigrationError.cancelled.userFacingMessage
        )
      )
    } catch {
      if Task.isCancelled { return }
      logger.error("Legacy SwiftData migration failed: \(error.localizedDescription)")
      migrationProgress = nil
      execute(
        machine.migrationFailed(
          paths: paths,
          message: error.userFacingMessage
        )
      )
    }
  }

  private func execute(_ actions: [AppBootstrapAction]) {
    for action in actions {
      switch action {
      case .installProtectedDataObserver:
        installProtectedDataObserver()
      case .removeProtectedDataObserver:
        removeProtectedDataObserver()
      case let .openRuntimeSynchronously(isProtected):
        openRuntimeSynchronously(isProtectedDataAvailable: isProtected)
      case let .openRuntimeOffMain(isProtected):
        Task { @MainActor [weak self] in
          await self?.openRuntimeOffMain(isProtectedDataAvailable: isProtected)
        }
      case let .runSlowVerification(paths):
        Task { @MainActor [weak self] in
          await self?.runSlowVerification(paths: paths)
        }
      case .runDeferredUnlockBootstrap:
        Task { @MainActor [weak self] in
          await self?.runDeferredUnlockBootstrap()
        }
      case .runBluetoothRestoration:
        runBluetoothRestoration()
      }
    }
    syncIntentBridgeReadiness()
  }

  private func syncIntentBridgeReadiness() {
    switch machine.state {
    case .ready:
      break
    case .verifyingMigration:
      intentBridge.markPending()
    case .awaitingProtectedData:
      if machine.hasStartedInitialBootstrap, !machine.isDeferredUnlockBootstrapInFlight {
        intentBridge.markUnavailable()
      } else {
        intentBridge.markPending()
      }
    case .needsMigration, .migrationFailed, .storageInaccessible, .unitTestHost:
      intentBridge.markUnavailable()
    }
  }

  private func installProtectedDataObserver() {
    guard protectedDataObserver == nil else { return }
    protectedDataObserver = NotificationCenter.default.addObserver(
      forName: UIApplication.protectedDataDidBecomeAvailableNotification,
      object: nil,
      queue: .main
    ) { [weak self] _ in
      MainActor.assumeIsolated {
        self?.handleProtectedDataDidBecomeAvailable()
      }
    }
    if UIApplication.shared.isProtectedDataAvailable {
      handleProtectedDataDidBecomeAvailable()
    }
  }

  private func removeProtectedDataObserver() {
    guard let token = protectedDataObserver else { return }
    NotificationCenter.default.removeObserver(token)
    protectedDataObserver = nil
  }

  private func handleProtectedDataDidBecomeAvailable() {
    execute(machine.protectedDataDidBecomeAvailable())
  }

  private func adoptReadyRuntime(_ host: RustRuntimeHost, openedWithProtectedData: Bool) {
    appState.attachRuntime(host)
    let isProtectedNow = UIApplication.shared.isProtectedDataAvailable
    if isProtectedNow, !openedWithProtectedData {
      host.enqueueProtectedDataAvailableNotification()
    } else if !isProtectedNow, openedWithProtectedData {
      host.enqueueDeviceLockedNotification()
    }
    intentBridge.adopt(appState)
    notificationRouter.adopt(appState)
    migrationProgress = nil
    execute(machine.runtimeOpened())
  }

  private func openRuntimeSynchronously(isProtectedDataAvailable: Bool) {
    do {
      let host = try Self.openRuntimeHost(isProtectedDataAvailable: isProtectedDataAvailable)
      adoptReadyRuntime(host, openedWithProtectedData: isProtectedDataAvailable)
    } catch {
      if Self.shouldDeferRuntimeOpen(error, isProtectedDataAvailable: isProtectedDataAvailable) {
        logger.warning("RustRuntimeHost open failed while locked; deferring until unlock: \(error.localizedDescription)")
        execute(machine.runtimeOpenFailedWhileLocked())
      } else {
        Self.fatalRuntimeOpenError(error)
      }
    }
  }

  private func openRuntimeOffMain(isProtectedDataAvailable: Bool) async {
    do {
      let host = try await Self.runOnBootstrapQueue {
        try Self.openRuntimeHost(isProtectedDataAvailable: isProtectedDataAvailable)
      }
      adoptReadyRuntime(host, openedWithProtectedData: isProtectedDataAvailable)
    } catch {
      if Self.shouldDeferRuntimeOpen(error, isProtectedDataAvailable: isProtectedDataAvailable) {
        logger.warning("RustRuntimeHost open failed while locked; deferring until unlock: \(error.localizedDescription)")
        execute(machine.runtimeOpenFailedWhileLocked())
      } else {
        Self.fatalRuntimeOpenError(error)
      }
    }
  }

  private func openRuntimeHostOffMainForMigration() async -> PostMigrationOpenResult {
    let isProtected = UIApplication.shared.isProtectedDataAvailable
    do {
      let host = try await Self.runOnBootstrapQueue {
        try Self.openRuntimeHost(isProtectedDataAvailable: isProtected)
      }
      return .ready(host, openedWithProtectedData: isProtected)
    } catch {
      if Self.shouldDeferRuntimeOpen(error, isProtectedDataAvailable: isProtected) {
        logger.warning("RustRuntimeHost open failed while locked after migration; deferring until unlock: \(error.localizedDescription)")
        return .deferredUntilUnlock
      }
      Self.fatalRuntimeOpenError(error)
    }
  }

  private func runSlowVerification(paths: LegacyMigrationPaths) async {
    do {
      let status = try await BackgroundTaskRunner.live.run(named: "VerifyLegacyMigration") {
        try await Self.runOnBootstrapQueue {
          try SwiftDataFingerprint.check(
            legacyStoreURL: paths.legacyStoreURL,
            dbDirectory: paths.dbDirectory,
            stagingDirectory: paths.stagingDirectory
          )
        }
      }
      switch status {
      case .noLegacyStore, .upToDate:
        execute(
          machine.applySlowVerificationOutcome(
            .readyForRuntime(isProtectedDataAvailable: UIApplication.shared.isProtectedDataAvailable),
            paths: paths
          )
        )
      case .needsMigration:
        execute(machine.applySlowVerificationOutcome(.needsMigration, paths: paths))
      }
    } catch {
      logger.error("Legacy fingerprint check failed: \(error.localizedDescription)")
      if !UIApplication.shared.isProtectedDataAvailable {
        execute(machine.applySlowVerificationOutcome(.deferredUntilUnlock, paths: paths))
      } else if FileManager.default.fileExists(atPath: paths.legacyStoreURL.path) {
        execute(machine.applySlowVerificationOutcome(.failed(message: error.userFacingMessage), paths: paths))
      } else {
        execute(
          machine.applySlowVerificationOutcome(
            .readyForRuntime(isProtectedDataAvailable: UIApplication.shared.isProtectedDataAvailable),
            paths: paths
          )
        )
      }
    }
  }

  private func runDeferredUnlockBootstrap() async {
    guard UIApplication.shared.isProtectedDataAvailable else {
      execute(machine.runtimeOpenFailedWhileLocked())
      return
    }
    let paths: LegacyMigrationPaths?
    do {
      paths = try LegacyMigrationPaths.defaultApplicationSupport()
    } catch {
      logger.error("Failed to resolve Application Support paths: \(error.localizedDescription)")
      paths = nil
    }

    let isProtected = UIApplication.shared.isProtectedDataAvailable
    let probe: SwiftDataBootstrapProbe = if let paths {
      await Self.runOnBootstrapQueue {
        SwiftDataFingerprint.probeBootstrap(
          legacyStoreURL: paths.legacyStoreURL,
          dbDirectory: paths.dbDirectory,
          isProtectedDataAvailable: isProtected
        )
      }
    } else {
      isProtected ? .noLegacyStore : .protectedDataInaccessible
    }

    execute(machine.applyDeferredUnlockProbe(probe, paths: paths, isProtectedDataAvailable: isProtected))
  }

  private func runBluetoothRestoration() {
    let appState = appState
    Task { @MainActor in
      await BackgroundTaskRunner.live.run(
        named: "BluetoothStateRestoration",
        host: appState.connectionManager.rustHost
      ) {
        await appState.activateForBluetoothRestoration()
      }
    }
  }

  private func waitForProtectedDataAvailable() async {
    guard !UIApplication.shared.isProtectedDataAvailable else { return }
    final class Waiter: @unchecked Sendable {
      var token: (any NSObjectProtocol)?
      var continuation: CheckedContinuation<Void, Never>?

      @MainActor
      func resumeIfNeeded() {
        if let token {
          NotificationCenter.default.removeObserver(token)
          self.token = nil
        }
        if let continuation {
          self.continuation = nil
          continuation.resume()
        }
      }
    }
    let waiter = Waiter()
    await withTaskCancellationHandler {
      await withCheckedContinuation { continuation in
        waiter.continuation = continuation
        waiter.token = NotificationCenter.default.addObserver(
          forName: UIApplication.protectedDataDidBecomeAvailableNotification,
          object: nil,
          queue: .main
        ) { _ in
          MainActor.assumeIsolated {
            waiter.resumeIfNeeded()
          }
        }
        if UIApplication.shared.isProtectedDataAvailable {
          waiter.resumeIfNeeded()
        }
      }
    } onCancel: {
      Task { @MainActor in
        waiter.resumeIfNeeded()
      }
    }
  }

  private static func runOnBootstrapQueue<T: Sendable>(
    _ work: @escaping @Sendable () -> T
  ) async -> T {
    await withCheckedContinuation { continuation in
      bootstrapQueue.async {
        continuation.resume(returning: work())
      }
    }
  }

  private static func runOnBootstrapQueue<T: Sendable>(
    _ work: @escaping @Sendable () throws -> T
  ) async throws -> T {
    try await withCheckedThrowingContinuation { continuation in
      bootstrapQueue.async {
        do {
          try continuation.resume(returning: work())
        } catch {
          continuation.resume(throwing: error)
        }
      }
    }
  }

  private nonisolated static func isDeviceLockedError(_ error: any Error) -> Bool {
    if case RustRuntimeError.deviceLocked = error {
      return true
    }
    return false
  }

  private static func shouldDeferRuntimeOpen(
    _ error: any Error,
    isProtectedDataAvailable: Bool
  ) -> Bool {
    isDeviceLockedError(error)
      || !isProtectedDataAvailable
      || !UIApplication.shared.isProtectedDataAvailable
  }

  private nonisolated static func openRuntimeHost(isProtectedDataAvailable: Bool) throws -> RustRuntimeHost {
    do {
      return try RustRuntimeHost.openDefault(isProtectedDataAvailable: isProtectedDataAvailable)
    } catch {
      guard isProtectedDataAvailable, !isDeviceLockedError(error) else {
        throw error
      }
      logger.error("RustRuntimeHost open failed: \(error.localizedDescription); retrying once")
      return try RustRuntimeHost.openDefault(isProtectedDataAvailable: isProtectedDataAvailable)
    }
  }

  private static func fatalRuntimeOpenError(_ error: any Error) -> Never {
    let nsError = error as NSError
    logger.fault("""
    RustRuntimeHost open failed after retry: \
    domain=\(nsError.domain, privacy: .public) \
    code=\(nsError.code, privacy: .public) \
    desc=\(nsError.localizedDescription, privacy: .public)
    """)
    fatalError("RustRuntimeHost creation failed after retry: \(nsError.domain) \(nsError.code)")
  }
}

@main
struct MC1App: App {
  @UIApplicationDelegateAdaptor(MC1LaunchDelegate.self) private var launchDelegate
  private let bootstrap: AppBootstrapController
  @Environment(\.scenePhase) private var scenePhase

  /// Stable holder that App Intents read through `AppDependencyManager`.
  private let intentBridge = IntentBridge()

  /// Process-lifetime notification delegate that outlives per-connection services.
  private let notificationRouter = NotificationCenterRouter()

  /// Stages externally opened URLs across launch; see `PendingExternalURL`.
  private let pendingExternalURL = PendingExternalURL()

  init() {
    let intentBridge = intentBridge
    let notificationRouter = notificationRouter
    AppDependencyManager.shared.add(dependency: intentBridge)

    let isUnitTestHost = ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil
    let appState = AppState(host: nil, isPlaceholder: isUnitTestHost)
    let controller = AppBootstrapController(
      appState: appState,
      intentBridge: intentBridge,
      notificationRouter: notificationRouter
    )
    bootstrap = controller

    if isUnitTestHost {
      controller.configureForUnitTestHost()
    } else {
      MacSuspendLockMarker.markIfNeeded()
      UNUserNotificationCenter.current().delegate = notificationRouter
      NotificationService.registerCategories(stringProvider: NotificationStringProviderImpl())
    }

    MC1LaunchDelegate.attach(controller)
  }

  var body: some Scene {
    WindowGroup {
      rootContent
        .environment(\.appState, bootstrap.appState)
        .environment(\.appTheme, bootstrap.appState.themeService.current)
        .tint(bootstrap.appState.themeService.current.chromeTint)
        .preferredColorScheme(bootstrap.appState.themeService.effectiveColorScheme)
        .propagatingMapColorSchemePreference()
        .onOpenURL { url in
          guard bootstrap.machine.state != .unitTestHost else { return }
          pendingExternalURL.submit(url, appState: bootstrap.appState)
        }
        .onChange(of: scenePhase) { oldPhase, newPhase in
          handleScenePhaseChange(from: oldPhase, to: newPhase)
        }
    }
    .backgroundTask(.appRefresh(BatteryRefreshScheduler.taskIdentifier)) {
      guard await MainActor.run(body: { bootstrap.machine.state == .ready }) else { return }
      await bootstrap.appState.handleBackgroundBatteryRefresh()
    }
  }

  @ViewBuilder
  private var rootContent: some View {
    switch bootstrap.machine.state {
    case .unitTestHost:
      Color.clear

    case .awaitingProtectedData:
      ProgressView()
        .onAppear {
          if scenePhase == .active || UIApplication.shared.applicationState == .active {
            bootstrap.sceneBecameActive()
          }
        }

    case .verifyingMigration:
      ProgressView()

    case let .needsMigration(paths):
      LegacyMigrationBootstrapView(
        progress: bootstrap.migrationProgress,
        errorMessage: nil,
        onRetry: nil
      )
      .onAppear {
        if scenePhase == .active || UIApplication.shared.applicationState == .active {
          bootstrap.sceneBecameActive()
        }
      }
      .task(id: bootstrap.machine.hasEnteredActiveScene ? MigrationRunKey(paths: paths, attempt: bootstrap.machine.migrationAttempt) : nil) {
        guard bootstrap.machine.hasEnteredActiveScene else { return }
        await bootstrap.performForegroundMigration(paths: paths)
      }

    case let .migrationFailed(_, message):
      LegacyMigrationBootstrapView(
        progress: nil,
        errorMessage: message,
        onRetry: {
          bootstrap.retryMigration(isSceneActive: scenePhase == .active || UIApplication.shared.applicationState == .active)
        }
      )

    case .storageInaccessible:
      VStack(spacing: 16) {
        Image(systemName: "exclamationmark.triangle.fill")
          .font(.system(size: 36))
          .foregroundStyle(.orange)

        Text(L10n.Localizable.Common.Error.failedToLoad)
          .font(.headline)
      }
      .padding(32)
      .frame(maxWidth: .infinity, maxHeight: .infinity)

    case .ready:
      ContentView()
        .task {
          await runReadyLaunchStartup()
        }
    }
  }

  @MainActor
  private func runReadyLaunchStartup() async {
    guard bootstrap.claimReadyLaunchStartup() else { return }
    let appState = bootstrap.appState
    if scenePhase != .background {
      Self.configureTipsIfNeeded()
    }

    #if DEBUG
      if ProcessInfo.processInfo.isScreenshotMode {
        await setupScreenshotMode()
      } else if let wifiTarget = ProcessInfo.processInfo.wifiLaunchTarget {
        await setupWiFiLaunchConnect(wifiTarget)
      } else {
        if ProcessInfo.processInfo.launchRoute != nil {
          appState.onboarding.hasCompletedOnboarding = true
        }
        await appState.initialize()
      }
    #else
      await appState.initialize()
    #endif

    await runInitialForegroundReconciliationIfNeeded()
    #if DEBUG
      if let launchRoute = ProcessInfo.processInfo.launchRoute {
        await appState.navigation.applyLaunchRoute(
          launchRoute,
          dataStore: appState.connectionManager.persistenceStore,
          activeRadioID: appState.currentRadioID
        )
      }
    #endif
    pendingExternalURL.markReady(appState)
  }

  #if DEBUG && targetEnvironment(simulator)
    @MainActor
    private func setupScreenshotMode() async {
      let appState = bootstrap.appState
      appState.onboarding.hasCompletedOnboarding = true
      UserDefaults.standard.set(
        MockDataProvider.simulatorDeviceID.uuidString,
        forKey: PersistenceKeys.lastConnectedDeviceID
      )
      await appState.initialize()
    }

  #elseif DEBUG
    @MainActor
    private func setupScreenshotMode() async {
      await bootstrap.appState.initialize()
    }
  #endif

  #if DEBUG
    @MainActor
    private func setupWiFiLaunchConnect(_ target: WiFiLaunchTarget) async {
      let appState = bootstrap.appState
      appState.onboarding.hasCompletedOnboarding = true
      await appState.initialize()
      do {
        _ = try await appState.connectionManager.connectViaWiFi(
          host: target.host,
          port: target.port,
          forceFullSync: true
        )
      } catch {
        logger.error("WiFi launch connect failed for \(target.host):\(target.port): \(error.localizedDescription)")
      }
    }
  #endif

  private func handleScenePhaseChange(from oldPhase: ScenePhase, to newPhase: ScenePhase) {
    guard bootstrap.machine.state != .unitTestHost else { return }
    MacSuspendLockMarker.markIfNeeded()
    bootstrap.updateScenePhase(newPhase)

    if newPhase == .active {
      let wasReady = bootstrap.machine.state == .ready
      bootstrap.sceneBecameActive()
      guard wasReady else { return }
    } else {
      bootstrap.sceneLeftActive()
    }

    guard bootstrap.machine.state == .ready else { return }
    let appState = bootstrap.appState

    appState.updateScenePhase(newPhase)
    appState.logToolbarResumeProbe(
      source: "scenePhase",
      scene: "\(scenePhaseName(oldPhase))->\(scenePhaseName(newPhase))"
    )
    if newPhase != .background {
      Self.configureTipsIfNeeded()
    }
    switch newPhase {
    case .active:
      Task {
        await appState.handleReturnToForeground()
      }
    case .background:
      bootstrap.enterBackground(host: appState.connectionManager.rustHost)
    case .inactive:
      break
    @unknown default:
      break
    }
  }

  private func scenePhaseName(_ phase: ScenePhase) -> String {
    switch phase {
    case .active: "active"
    case .inactive: "inactive"
    case .background: "background"
    @unknown default: "unknown"
    }
  }

  @MainActor private static var hasConfiguredTips = false

  /// TipKit opens its datastore on configure, so it waits for the first foreground scene.
  @MainActor
  private static func configureTipsIfNeeded() {
    guard !hasConfiguredTips else { return }
    hasConfiguredTips = true
    try? Tips.configure([
      .displayFrequency(.immediate)
    ])
  }

  private func runInitialForegroundReconciliationIfNeeded() async {
    guard scenePhase == .active else { return }
    let appState = bootstrap.appState
    appState.updateScenePhase(.active)
    await appState.handleReturnToForeground()
  }
}

private struct LegacyMigrationBootstrapView: View {
  let progress: LegacyMigrationProgress?
  let errorMessage: String?
  let onRetry: (() -> Void)?

  var body: some View {
    VStack(spacing: 16) {
      if let errorMessage {
        Image(systemName: "exclamationmark.triangle.fill")
          .font(.system(size: 36))
          .foregroundStyle(.orange)

        Text(L10n.Localizable.Common.Error.failedToLoad)
          .font(.headline)

        Text(errorMessage)
          .font(.subheadline)
          .foregroundStyle(.secondary)
          .multilineTextAlignment(.center)

        if let onRetry {
          Button(L10n.Localizable.Common.tryAgain, action: onRetry)
            .buttonStyle(.borderedProminent)
        }
      } else {
        if let progress, progress.totalRows > 0 {
          ProgressView(value: progress.fractionCompleted)
            .progressViewStyle(.linear)
            .frame(maxWidth: 260)
        } else {
          ProgressView()
        }

        Text(L10n.Settings.Settings.Backup.Import.progress)
          .font(.subheadline)
          .foregroundStyle(.secondary)
      }
    }
    .padding(32)
    .frame(maxWidth: .infinity, maxHeight: .infinity)
  }
}
