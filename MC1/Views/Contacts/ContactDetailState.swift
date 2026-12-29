import MC1Services
import PhotosUI
import SwiftUI
import UIKit

@Observable
@MainActor
final class ContactDetailState {
  var currentContact: ContactDTO
  let showFromDirectChat: Bool
  var nickname: String
  var isEditingNickname = false
  var nicknameSelection: TextSelection?
  var nicknameFocused = false
  var scrollSection: ScrollSection?
  var showingBlockAlert = false
  var showingDeleteAlert = false
  var showingClearMessagesAlert = false
  var isClearingMessages = false
  var isSaving = false
  var isSettingFavorite = false
  var isSettingWatchlistMembership = false
  var isFavorite: Bool {
    get { currentContact.isFavorite }
    set { requestFavorite(newValue) }
  }

  var errorMessage: String?
  let pathViewModel = PathManagementViewModel()
  var showRoomJoinSheet = false
  var activeSheet: ActiveSheet?
  var pendingSheet: ActiveSheet?
  var pendingSheetContext: OperationContext?
  var showQRShareSheet = false
  var showFullMap = false
  var isPinging = false
  var pingResult: PingResult?
  var isSharing = false
  var showShareSuccess = false
  var showAvatarSourceMenu = false
  var showAvatarPhotosPicker = false
  var showAvatarFileImporter = false
  var avatarPickerItem: PhotosPickerItem?
  var isSavingAvatar = false
  var pendingCropImage: UIImage?
  var cropRequest: AvatarCropRequest?
  private(set) var isEnded = false
  private(set) var rendererID: UUID?
  @ObservationIgnored private(set) var containerSwapEpoch = 0
  @ObservationIgnored private var overlappingViewInstances: [UUID] = []

  @ObservationIgnored private var contactServiceProvider: @MainActor () -> ContactService? = { nil }
  @ObservationIgnored private var dataStoreProvider: @MainActor () -> PersistenceStore? = { nil }
  @ObservationIgnored private var notificationServiceProvider: @MainActor () -> NotificationService? = { nil }
  @ObservationIgnored private var connectedDeviceProvider: @MainActor () -> DeviceDTO? = { nil }
  @ObservationIgnored private var appStateProvider: @MainActor () -> AppState? = { nil }
  @ObservationIgnored private var onClose: () -> Void = {}
  @ObservationIgnored private var isCurrentPresentation: () -> Bool = { true }
  @ObservationIgnored private let onClearMessages: () -> Void
  @ObservationIgnored private var activityTask: Task<Void, Never>?
  @ObservationIgnored private var activityServicesVersion: Int?
  @ObservationIgnored private var isActive = false
  @ObservationIgnored private var hasLoadedContact = false
  private var loadedRadioPublicKey: Data?
  @ObservationIgnored var actionTasks: [Action: Task<Void, Never>] = [:]
  @ObservationIgnored var actionOperationIDs: [Action: UUID] = [:]
  @ObservationIgnored var ownedOperationContext: OperationContext?
  @ObservationIgnored var avatarOperationID: UUID?
  @ObservationIgnored var avatarOperationIsWrite = false
  @ObservationIgnored var avatarTask: Task<Void, Never>?

  var isStillPresentedRoute: Bool {
    !isEnded && isCurrentPresentation()
  }

  var appState: AppState? {
    appStateProvider()
  }

  var contactService: ContactService? {
    isStillPresentedRoute ? contactServiceProvider() : nil
  }

  var dataStore: PersistenceStore? {
    isStillPresentedRoute ? dataStoreProvider() : nil
  }

  var notificationService: NotificationService? {
    isStillPresentedRoute ? notificationServiceProvider() : nil
  }

  var connectedDevice: DeviceDTO? {
    isStillPresentedRoute ? connectedDeviceProvider() : nil
  }

  var contactTypeLabel: String {
    currentContact.type.localizedName
  }

  var operationContext: OperationContext {
    OperationContext(servicesVersion: appState?.servicesVersion, radioID: appState?.connectedDevice?.radioID)
  }

  var isVContact: Bool {
    if currentContact.isVirtualLocalCli { return true }
    let selfKey: Data? = if let connectedDevice, connectedDevice.radioID == currentContact.radioID {
      connectedDevice.publicKey
    } else {
      loadedRadioPublicKey
    }
    guard let selfKey else { return false }
    return VContactIdentity.isVContact(publicKey: currentContact.publicKey, selfPublicKey: selfKey)
  }

  init(contact: ContactDTO) {
    currentContact = contact
    nickname = contact.nickname ?? ""
    showFromDirectChat = false
    onClearMessages = {}
  }

  init(contact: ContactDTO, showFromDirectChat: Bool, onClearMessages: @escaping () -> Void) {
    currentContact = contact
    nickname = contact.nickname ?? ""
    self.showFromDirectChat = showFromDirectChat
    self.onClearMessages = onClearMessages
  }

  func configure(appState: AppState, onClose: @escaping () -> Void) {
    configure(appState: appState, isCurrentPresentation: { true }, onClose: onClose)
  }

  func configure(
    appState: AppState,
    isCurrentPresentation: @escaping () -> Bool,
    onClose: @escaping () -> Void
  ) {
    guard !isEnded else { return }
    self.isCurrentPresentation = isCurrentPresentation
    appStateProvider = { [weak appState] in appState }
    reconcileOperationContext()
    self.onClose = onClose
    let dependencies = Dependencies(
      contactService: { [weak appState] in appState?.services?.contactService },
      dataStore: { [weak appState] in appState?.services?.dataStore ?? appState?.offlineDataStore },
      notifications: { [weak appState] in appState?.services?.notificationService },
      connectedDevice: { [weak appState] in appState?.connectedDevice }
    )
    contactServiceProvider = dependencies.contactService
    dataStoreProvider = dependencies.dataStore
    notificationServiceProvider = dependencies.notifications
    connectedDeviceProvider = dependencies.connectedDevice
    pathViewModel.configure(
      dataStore: { [weak self] in self?.dataStore },
      contactService: { [weak self] in self?.contactService },
      connectedDevice: { [weak self] in self?.connectedDevice },
      onContactNeedsRefresh: { [weak self] in self?.perform(.refresh) }
    )
  }

  func setActive(_ active: Bool, appState: AppState) {
    reconcileOperationContext()
    guard isStillPresentedRoute, isActive != active || (active && activityServicesVersion != appState.servicesVersion) else { return }
    isActive = active
    activityTask?.cancel()
    activityTask = nil
    pathViewModel.cancelDiscovery()
    guard active else { return }
    let needsReload = !hasLoadedContact || activityServicesVersion != appState.servicesVersion
    activityServicesVersion = appState.servicesVersion
    let context = operationContext
    activityTask = Task { [weak self] in
      guard let self, accepts(context), isActive else { return }
      if needsReload {
        if loadedRadioPublicKey == nil, connectedDevice?.radioID != currentContact.radioID,
           let deviceKey = try? await appState.offlineDataStore?.fetchDevice(radioID: currentContact.radioID)?.publicKey {
          guard accepts(context), isActive else { return }
          loadedRadioPublicKey = deviceKey
        }
        await pathViewModel.loadContacts(radioID: currentContact.radioID)
        guard accepts(context), isActive else { return }
        let fresh: ContactDTO? = if let contactService {
          try? await contactService.getContact(
            radioID: currentContact.radioID,
            publicKey: currentContact.publicKey
          )
        } else {
          try? await dataStore?.fetchContact(
            radioID: currentContact.radioID,
            publicKey: currentContact.publicKey
          )
        }
        if let fresh {
          guard accepts(context), isActive else { return }
          updateContact(fresh)
        }
        guard accepts(context), isActive else { return }
        hasLoadedContact = true
      }
    }
  }

  func updateContact(_ contact: ContactDTO) {
    guard isStillPresentedRoute, contact.id == currentContact.id else { return }
    currentContact = contact
  }

  func accepts(_ context: OperationContext) -> Bool {
    isStillPresentedRoute && !Task.isCancelled && operationContext == context
  }

  func close() {
    guard isStillPresentedRoute else { return }
    onClose()
  }

  func didClearMessages() {
    guard isStillPresentedRoute else { return }
    onClearMessages()
    close()
  }

  func beginContainerSwap(epoch: Int) {
    guard isStillPresentedRoute, containerSwapEpoch != epoch else { return }
    containerSwapEpoch = epoch
    invalidateRenderer()
  }

  func registerActiveViewInstance(_ id: UUID, epoch: Int = 0) {
    guard isStillPresentedRoute, containerSwapEpoch == epoch else { return }
    overlappingViewInstances.removeAll { $0 == id }
    overlappingViewInstances.append(id)
    rendererID = id
  }

  func unregisterViewInstance(_ id: UUID, epoch: Int = 0) {
    guard containerSwapEpoch == epoch else { return }
    overlappingViewInstances.removeAll { $0 == id }
    // Recover the remaining mounted renderer because native navigation can briefly overlap renderers.
    if rendererID == id { rendererID = overlappingViewInstances.last }
  }

  func invalidateRenderer() {
    overlappingViewInstances = []
    rendererID = nil
  }

  func end() {
    guard !isEnded else { return }
    isEnded = true
    isActive = false
    invalidateRenderer()
    activityTask?.cancel()
    activityTask = nil
    retireOperations()
    pathViewModel.cancelDiscovery()
    pathViewModel.onContactNeedsRefresh = nil
    activeSheet = nil
    pendingSheet = nil
    cropRequest = nil
    pendingCropImage = nil
    showRoomJoinSheet = false
    showQRShareSheet = false
    showFullMap = false
    showAvatarPhotosPicker = false
    showAvatarFileImporter = false
  }
}
