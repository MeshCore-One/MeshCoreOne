import Foundation
import MC1Services
import os
import UIKit

/// Import flow state. Collapsing the five overlapping booleans the view
/// model used to carry into a single enum makes invalid combinations
/// (e.g. `isImporting && importResult != nil`) unrepresentable, and
/// separates the sheet-scoped error surface from the top-level alert.
enum ImportState {
  case idle
  case parsing
  case preview(RustStagedBackup)
  case importing
  case success(ImportResult)
  case failed(String)
  case cancelled
}

/// Export flow state. Single owner of the export lifecycle so the
/// `.fileExporter` binding can be a pure read of the current case and
/// `handleExportResult` is the only code that transitions state.
enum ExportState {
  case idle
  case exporting
  case pending(AppBackupViewModel.PendingExport)
  case success(AppBackupViewModel.ExportSuccessSummary)
}

@Observable
@MainActor
final class AppBackupViewModel {
  // MARK: - Nested types

  /// Snapshot of an in-flight export waiting for the system save picker to return.
  struct PendingExport {
    let id = UUID()
    let data: Data
    let manifest: BackupManifest
  }

  struct ExportSuccessSummary: Identifiable, Equatable {
    let id = UUID()
    let filename: String
    let byteCount: Int
    let manifest: BackupManifest
  }

  // MARK: - Export state

  var exportState: ExportState = .idle
  var errorMessage: String?

  var isExporting: Bool {
    if case .exporting = exportState { true } else { false }
  }

  var pendingExport: PendingExport? {
    if case let .pending(pending) = exportState { pending } else { nil }
  }

  var exportSummary: ExportSuccessSummary? {
    if case let .success(summary) = exportState { summary } else { nil }
  }

  // MARK: - Import state

  var importState: ImportState = .idle
  /// Latched to `true` the instant the user taps Cancel during an active import,
  /// so the UI can acknowledge the tap before the import task reaches a
  /// cancellation point and actually tears down.
  var isCancellingImport = false
  private var parseTask: Task<Void, Never>?
  private var currentParseID: UUID?
  private var importTask: Task<Void, Never>?

  /// Computed view of the import flow. `.parsing` is treated as pre-sheet
  /// so the spinner in the import row is the only visible cue until a
  /// preview is ready; the sheet appears once state advances past parsing.
  var isImportSheetActive: Bool {
    switch importState {
    case .idle, .parsing: false
    case .preview, .importing, .success, .failed, .cancelled: true
    }
  }

  var isParsing: Bool {
    if case .parsing = importState { true } else { false }
  }

  var isImporting: Bool {
    if case .importing = importState { true } else { false }
  }

  var isCancelled: Bool {
    if case .cancelled = importState { true } else { false }
  }

  var stagedBackup: RustStagedBackup? {
    if case let .preview(staged) = importState { staged } else { nil }
  }

  var backupPreview: RustBackupPreview? {
    if case let .preview(staged) = importState { staged.preview } else { nil }
  }

  var importResult: ImportResult? {
    if case let .success(result) = importState { result } else { nil }
  }

  /// Error surfaced inside the import sheet (import-phase failure). Kept
  /// separate from `errorMessage`, which is reserved for top-level alerts
  /// shown when no sheet is active.
  var sheetErrorMessage: String? {
    if case let .failed(msg) = importState { msg } else { nil }
  }

  // MARK: - Dependencies

  private let connectionManager: ConnectionManager
  private let backgroundTaskRunner: BackgroundTaskRunner
  private let onImportRestoredData: (@MainActor () -> Void)?
  private let onChannelDraftSlotsAffected: (@MainActor ([UUID: Set<UInt8>]) -> Void)?
  private let logger = Logger(subsystem: "com.mc1", category: "AppBackupViewModel")

  init(
    connectionManager: ConnectionManager,
    backgroundTaskRunner: BackgroundTaskRunner = .live,
    onImportRestoredData: (@MainActor () -> Void)? = nil,
    onChannelDraftSlotsAffected: (@MainActor ([UUID: Set<UInt8>]) -> Void)? = nil
  ) {
    self.connectionManager = connectionManager
    self.backgroundTaskRunner = backgroundTaskRunner
    self.onImportRestoredData = onImportRestoredData
    self.onChannelDraftSlotsAffected = onChannelDraftSlotsAffected
  }

  // MARK: - Export

  func performExport() {
    guard case .idle = exportState else { return }
    exportState = .exporting
    errorMessage = nil
    let store = preferredPersistenceStore()

    Task {
      let wasIdleTimerDisabled = UIApplication.shared.isIdleTimerDisabled
      UIApplication.shared.isIdleTimerDisabled = true
      defer { UIApplication.shared.isIdleTimerDisabled = wasIdleTimerDisabled }
      do {
        let result = try await backgroundTaskRunner.run(
          named: "ExportAppBackup",
          host: store.attachedHost
        ) {
          let backupService = try store.backupService()
          return try await backupService.export()
        }
        exportState = .pending(PendingExport(data: result.data, manifest: result.manifest))
      } catch is CancellationError {
        exportState = .idle
      } catch {
        exportState = .idle
        errorMessage = error.userFacingMessage
        logger.error("Export failed: \(error.localizedDescription)")
      }
    }
  }

  func handleExportResult(_ result: Result<URL, Error>) {
    guard case let .pending(pending) = exportState else { return }

    switch result {
    case let .success(url):
      exportState = .success(ExportSuccessSummary(
        filename: url.lastPathComponent,
        byteCount: pending.data.count,
        manifest: pending.manifest
      ))
    case let .failure(error):
      exportState = .idle
      guard !isUserCancelled(error) else { return }
      errorMessage = error.userFacingMessage
    }
  }

  func dismissExportSuccess() {
    guard case .success = exportState else { return }
    exportState = .idle
  }

  // MARK: - Import

  func handleFileSelected(result: Result<URL, Error>) {
    switch result {
    case let .success(url):
      loadAndParseBackup(from: url)
    case let .failure(error):
      guard !isUserCancelled(error) else { return }
      errorMessage = error.userFacingMessage
    }
  }

  func loadAndParseBackup(from url: URL) {
    guard !isImporting else { return }
    parseTask?.cancel()
    discardStagedPreviewIfPresent()
    importState = .parsing
    let taskID = UUID()
    currentParseID = taskID
    let store = preferredPersistenceStore()

    parseTask = Task { [weak self] in
      do {
        let backupService = try store.backupService()
        let staged = try await backupService.stageImport(from: url)
        guard let self, !Task.isCancelled, self.currentParseID == taskID else {
          staged.discard()
          return
        }
        self.applyStageSuccess(staged, for: taskID)
      } catch is CancellationError {
        guard let self, self.currentParseID == taskID else { return }
        self.currentParseID = nil
        self.importState = .idle
      } catch {
        guard let self, !Task.isCancelled else { return }
        self.applyStageFailure(error.userFacingMessage, for: taskID)
      }
    }
  }

  private func applyStageSuccess(_ staged: RustStagedBackup, for taskID: UUID) {
    guard currentParseID == taskID else {
      staged.discard()
      return
    }
    discardStagedPreviewIfPresent()
    importState = .preview(staged)
    errorMessage = nil
  }

  /// Stage failure happens before the sheet opens, so surface via the top-level
  /// alert, not the in-sheet error view.
  private func applyStageFailure(_ message: String, for taskID: UUID) {
    guard currentParseID == taskID else { return }
    discardStagedPreviewIfPresent()
    importState = .idle
    errorMessage = message
  }

  private func discardStagedPreviewIfPresent() {
    if case let .preview(staged) = importState {
      staged.discard()
    }
  }

  func performImport() {
    guard case let .preview(staged) = importState else { return }
    // Re-check the connection at the commit point, not only via the disabled import row:
    // a foreground auto-reconnect can connect the radio while the user reads the preview.
    guard !connectionManager.connectionState.isConnected else {
      dismissImportSheet()
      return
    }
    let store = preferredPersistenceStore()
    isCancellingImport = false
    importState = .importing

    importTask = Task {
      let wasIdleTimerDisabled = UIApplication.shared.isIdleTimerDisabled
      UIApplication.shared.isIdleTimerDisabled = true
      defer {
        UIApplication.shared.isIdleTimerDisabled = wasIdleTimerDisabled
        staged.discard()
        importTask = nil
      }
      do {
        let (result, _) = try await backgroundTaskRunner.run(
          named: "CommitAppBackupImport",
          host: store.attachedHost,
          onExpiration: { [weak self] in self?.cancelImport() }
        ) {
          let backupService = try store.backupService()
          return try await backupService.commitImport(staged)
        }
        importState = .success(result)
        // Channel relocation during import can change which channel occupies a
        // slot; clear drafts for the affected slots before they are re-entered.
        if !result.channelSlotsAffectedByImport.isEmpty {
          onChannelDraftSlotsAffected?(result.channelSlotsAffectedByImport)
        }
        if result.hasRestoredChanges {
          // The import wrote directly to the persistence store, bypassing the
          // sync-path callbacks that normally bump contacts/conversations
          // versions. Fire the notifier so any mounted chat/contact tabs
          // reload their data rather than show the pre-restore snapshot.
          onImportRestoredData?()
        }
      } catch is CancellationError {
        importState = .cancelled
      } catch {
        importState = .failed(error.userFacingMessage)
        logger.error("Import failed: \(error.localizedDescription)")
      }
    }
  }

  func cancelImport() {
    guard !isCancellingImport else { return }
    isCancellingImport = true
    importTask?.cancel()
  }

  func dismissImportSheet() {
    parseTask?.cancel()
    parseTask = nil
    currentParseID = nil
    discardStagedPreviewIfPresent()
    importState = .idle
    isCancellingImport = false
    errorMessage = nil
  }

  // MARK: - Export file name

  var defaultExportFilename: String {
    let timestamp = Date.now.formatted(
      .iso8601
        .year()
        .month()
        .day()
        .dateSeparator(.dash)
        .dateTimeSeparator(.space)
        .time(includingFractionalSeconds: false)
        .timeSeparator(.omitted)
    )
    return L10n.Settings.Settings.Backup.Export.defaultFilename(timestamp)
  }

  private func preferredPersistenceStore() -> PersistenceStore {
    connectionManager.persistenceStore
  }

  private func isUserCancelled(_ error: any Error) -> Bool {
    let nsError = error as NSError
    return nsError.domain == NSCocoaErrorDomain && nsError.code == NSUserCancelledError
  }
}
