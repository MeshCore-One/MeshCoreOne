import MC1Services
import SwiftUI

extension ContactDetailPresenter {
  @ViewBuilder
  var roomJoinSheet: some View {
    if let state, state.isStillPresentedRoute, let role = RemoteNodeRole(contactType: state.currentContact.type) {
      let context = state.operationContext
      NodeAuthenticationSheet(contact: state.currentContact, role: role) { authenticated in
        guard state.accepts(context), case let .room(membership) = authenticated else { return }
        state.appState?.navigation.navigateToRoom(with: membership)
      }
      .presentationSizing(.page)
    }
  }

  @ViewBuilder
  func activeSheet(_ active: ContactDetailState.ActiveSheet) -> some View {
    if let state, state.isStillPresentedRoute {
      switch active {
      case .nodeAuth:
        if let role = RemoteNodeRole(contactType: state.currentContact.type) {
          let context = state.operationContext
          NodeAuthenticationSheet(
            contact: state.currentContact,
            role: role,
            requireAdmin: false,
            customTitle: L10n.Contacts.Contacts.Detail.telemetryAccess
          ) { authenticated in
            guard state.accepts(context) else { return }
            switch authenticated {
            case let .room(membership):
              state.pendingSheet = .roomStatus(membership)
            case let .adminTarget(target) where target.isRepeater:
              state.pendingSheet = .repeaterStatus(target)
            case let .adminTarget(target) where target.isSensor:
              state.pendingSheet = .nodeTelemetry(state.currentContact)
            case .adminTarget:
              state.pendingSheet = .nodeTelemetry(state.currentContact)
            }
            state.pendingSheetContext = context
            state.activeSheet = nil
          }
          .presentationSizing(.page)
        }
      case .adminAuth:
        if let role = RemoteNodeRole(contactType: state.currentContact.type) {
          let context = state.operationContext
          NodeAuthenticationSheet(contact: state.currentContact, role: role) { session in
            state.queueAdminSheet(for: session, context: context)
          }
          .presentationSizing(.page)
        }
      case let .repeaterStatus(session):
        RepeaterStatusView(session: session)
      case let .roomStatus(session):
        RoomStatusView(session: session)
      case let .nodeTelemetry(contact):
        NodeTelemetryView(contact: contact)
      case let .remoteCLI(contact):
        NavigationStack {
          RemoteCLISheet(contact: contact)
            .toolbar {
              ToolbarItem(placement: .confirmationAction) {
                Button(L10n.RemoteNodes.RemoteNodes.done) {
                  guard state.isStillPresentedRoute else { return }
                  state.activeSheet = nil
                }
              }
            }
        }
        .presentationSizing(.page)
      case let .adminSettings(authenticated):
        NavigationStack {
          Group {
            switch authenticated {
            case let .room(membership): RoomSettingsView(session: membership)
            case let .adminTarget(target) where target.isRepeater: RepeaterSettingsView(session: target)
            case let .adminTarget(target): SensorSettingsView(session: target)
            }
          }
          .toolbar {
            ToolbarItem(placement: .confirmationAction) {
              Button(L10n.RemoteNodes.RemoteNodes.done) {
                guard state.isStillPresentedRoute else { return }
                state.activeSheet = nil
              }
            }
          }
        }
        .presentationSizing(.page)
      }
    }
  }
}
