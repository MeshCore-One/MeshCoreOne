import MC1Services
import SwiftUI

/// Shared menu and swipe buttons for a node row. `edge` picks the full set or one swipe side; send message is menu-only.
struct ContactRowActions: View {
  enum Edge {
    case all
    case leading
    case trailing
  }

  @Environment(\.appState) private var appState

  let contact: ContactDTO
  let viewModel: ContactsViewModel
  let edge: Edge

  private var isConnected: Bool {
    appState.connectionState == .ready
  }

  /// ZephCore V-contact remove and block are disabled (would disrupt firmware admin CLI).
  private var isVContact: Bool {
    if contact.isVirtualLocalCli { return true }
    let selfKey: Data? = if let connectedDevice = appState.connectedDevice, connectedDevice.radioID == contact.radioID {
      connectedDevice.publicKey
    } else {
      viewModel.loadedPublicKey(for: contact.radioID)
    }
    guard let selfKey else { return false }
    return VContactIdentity.isVContact(publicKey: contact.publicKey, selfPublicKey: selfKey)
  }

  static func showsSendMessage(for contact: ContactDTO) -> Bool {
    contact.type == .chat && !contact.isBlocked
  }

  static func showsBlock(for contact: ContactDTO, isVContact: Bool) -> Bool {
    contact.type == .chat && !isVContact && !contact.isVirtualLocalCli
  }

  static func showsDelete(for contact: ContactDTO, isVContact: Bool) -> Bool {
    !isVContact && !contact.isVirtualLocalCli
  }

  var body: some View {
    switch edge {
    case .all:
      if Self.showsSendMessage(for: contact) {
        sendMessageButton
      }
      if Self.showsBlock(for: contact, isVContact: isVContact) {
        blockButton
      }
      favoriteButton
      if contact.supportsWatchlist, !(isVContact && !contact.isMyNode) {
        watchlistButton
      }
      if Self.showsDelete(for: contact, isVContact: isVContact) {
        Divider()
        deleteButton
      }
    case .leading:
      favoriteButton
    case .trailing:
      if Self.showsDelete(for: contact, isVContact: isVContact) {
        deleteButton
      }
      if Self.showsBlock(for: contact, isVContact: isVContact) {
        blockButton
      }
    }
  }

  private var sendMessageButton: some View {
    Button {
      appState.navigation.navigateToChat(with: contact)
    } label: {
      Label(L10n.Contacts.Contacts.Detail.sendMessage, systemImage: "message.fill")
    }
    .disabled(!isConnected)
  }

  private var deleteButton: some View {
    Button(role: .destructive) {
      Task {
        await viewModel.deleteContact(contact)
      }
    } label: {
      Label(L10n.Contacts.Contacts.Common.delete, systemImage: "trash")
    }
    .disabled(!isConnected || viewModel.isDeletePending(contact.id))
  }

  private var blockButton: some View {
    Button {
      Task {
        await viewModel.toggleBlocked(contact: contact)
      }
    } label: {
      Label(
        contact.isBlocked ? L10n.Contacts.Contacts.Action.unblock : L10n.Contacts.Contacts.Action.block,
        systemImage: contact.isBlocked ? "hand.raised.slash" : "hand.raised"
      )
    }
  }

  private var favoriteButton: some View {
    Button {
      Task {
        await viewModel.toggleFavorite(contact: contact)
      }
    } label: {
      Label(
        contact.isFavorite ? L10n.Contacts.Contacts.Action.unfavorite : L10n.Contacts.Contacts.Row.favorite,
        systemImage: contact.isFavorite ? "star.slash" : "star.fill"
      )
    }
    .disabled(
      !isConnected || viewModel.togglingFavoriteID == contact.id || viewModel.togglingWatchlistID == contact.id
        || WatchlistFavoriteExplanation.locksFavorite(
          supportsWatchlist: contact.supportsWatchlist,
          isMyNode: contact.isMyNode,
          isFavorite: contact.isFavorite,
          isVContact: isVContact
        )
    )
  }

  private var watchlistButton: some View {
    Button {
      Task {
        await viewModel.setWatchlistMembership(contact, isMember: !contact.isMyNode)
      }
    } label: {
      Label(
        contact.isMyNode
          ? L10n.Contacts.Contacts.Action.removeFromWatchlist
          : L10n.Contacts.Contacts.Action.addToWatchlist,
        systemImage: contact.isMyNode ? "minus.circle" : "plus.circle"
      )
    }
    .disabled(
      !isConnected || viewModel.togglingWatchlistID != nil || viewModel.togglingFavoriteID == contact.id
    )
  }
}

extension View {
  func contactContextMenu(contact: ContactDTO, viewModel: ContactsViewModel) -> some View {
    contextMenu {
      ContactRowActions(contact: contact, viewModel: viewModel, edge: .all)
    }
  }

  func contactSwipeActions(contact: ContactDTO, viewModel: ContactsViewModel) -> some View {
    swipeActions(edge: .leading, allowsFullSwipe: true) {
      ContactRowActions(contact: contact, viewModel: viewModel, edge: .leading)
    }
    // Full-swipe off so Delete cannot fire without a tap.
    .swipeActions(edge: .trailing, allowsFullSwipe: false) {
      ContactRowActions(contact: contact, viewModel: viewModel, edge: .trailing)
    }
  }
}
