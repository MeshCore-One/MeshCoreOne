import Foundation
import MC1Services

/// Subscribe/unsubscribe lifecycle for an `RxLogService` entry stream, shared by the
/// RX Log and Live Map view models. Each owner keeps its own pause, grouping, and selection.
@MainActor
final class RxLogSubscription {
  private var streamTask: Task<Void, Never>?
  private var pendingResume: (generation: UInt, action: @MainActor () -> Void)?
  /// Bumped by every subscribe and unsubscribe so a load that resumes after
  /// hide cannot install a stream for a subscription that already ended.
  private var generation: UInt = 0

  /// The provider reads live state, so change detection needs the instance
  /// seen at the previous subscribe. Weak, so a torn-down container's
  /// deallocated service reads as a change.
  private weak var subscribedService: RxLogService?

  /// Acquires the live stream before `load` so entries arriving during the load are buffered,
  /// then deduplicates them against `loaded` by `entry.id`.
  func subscribe(
    to service: RxLogService,
    onServiceChange: () -> Void,
    load: @escaping @MainActor (RxLogService) async -> [RxLogEntryDTO],
    onLoaded: @escaping @MainActor ([RxLogEntryDTO]) -> Void,
    onEntry: @escaping @MainActor (RxLogEntryDTO) -> Void
  ) async {
    unsubscribe()

    if subscribedService !== service {
      onServiceChange()
    }
    subscribedService = service

    let expectedGeneration = generation
    await withTaskCancellationHandler {
      await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
        var resumed = false
        let resumeOnce: @MainActor () -> Void = { [weak self] in
          guard !resumed else { return }
          resumed = true
          if self?.pendingResume?.generation == expectedGeneration {
            self?.pendingResume = nil
          }
          continuation.resume()
        }
        pendingResume = (generation: expectedGeneration, action: resumeOnce)
        guard !Task.isCancelled, expectedGeneration == generation else {
          resumeOnce()
          return
        }
        let task = Task { @MainActor [weak self] in
          guard self != nil else {
            resumeOnce()
            return
          }
          let stream = service.entryStream()
          let loaded = await load(service)
          guard !Task.isCancelled, expectedGeneration == self?.generation else {
            resumeOnce()
            return
          }
          let loadedIDs = Set(loaded.map(\.id))
          onLoaded(loaded)
          resumeOnce()
          for await entry in stream {
            guard !Task.isCancelled, expectedGeneration == self?.generation else { break }
            guard !loadedIDs.contains(entry.id) else { continue }
            onEntry(entry)
          }
        }
        streamTask = task
      }
    } onCancel: {
      Task { @MainActor [weak self] in
        guard let self, self.generation == expectedGeneration else { return }
        self.unsubscribe()
      }
    }
  }

  func unsubscribe() {
    generation &+= 1
    streamTask?.cancel()
    streamTask = nil
    let resume = pendingResume?.action
    pendingResume = nil
    resume?()
  }

  var isSubscribed: Bool {
    streamTask != nil
  }
}
