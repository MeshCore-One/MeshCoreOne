import MC1Services
import SwiftUI

extension ContactType {
  /// Localized display label for contact-type rows and sheets.
  var localizedName: String {
    switch self {
    case .chat: L10n.Contacts.Contacts.NodeKind.contact
    case .repeater: L10n.Contacts.Contacts.NodeKind.repeater
    case .room: L10n.Contacts.Contacts.NodeKind.room
    case .sensor: L10n.Contacts.Contacts.NodeKind.sensor
    }
  }

  var iconSystemName: String {
    switch self {
    case .chat: "person.fill"
    case .repeater: "antenna.radiowaves.left.and.right"
    case .room: "person.3.fill"
    case .sensor: "sensor"
    }
  }

  var displayColor: Color {
    switch self {
    case .chat: .blue
    case .repeater: .green
    case .room: .purple
    case .sensor: .gray
    }
  }

  var pinStyle: MapPoint.PinStyle {
    switch self {
    case .chat: .contactChat
    case .repeater: .contactRepeater
    case .room: .contactRoom
    case .sensor: .contactSensor
    }
  }
}

extension ContactNodeType {
  var localizedName: String {
    switch self {
    case .chat: ContactType.chat.localizedName
    case .repeater: ContactType.repeater.localizedName
    case .room: ContactType.room.localizedName
    case .sensor: ContactType.sensor.localizedName
    case let .unknown(raw): "Unknown (\(raw))"
    }
  }

  var iconSystemName: String {
    switch self {
    case .chat: ContactType.chat.iconSystemName
    case .repeater: ContactType.repeater.iconSystemName
    case .room: ContactType.room.iconSystemName
    case .sensor: ContactType.sensor.iconSystemName
    case .unknown: "questionmark.circle"
    }
  }

  var displayColor: Color {
    switch self {
    case .chat: ContactType.chat.displayColor
    case .repeater: ContactType.repeater.displayColor
    case .room: ContactType.room.displayColor
    case .sensor: ContactType.sensor.displayColor
    case .unknown: .gray
    }
  }

  var pinStyle: MapPoint.PinStyle {
    switch self {
    case .chat: .contactChat
    case .repeater: .contactRepeater
    case .room: .contactRoom
    case .sensor: .contactSensor
    case .unknown: .contactChat
    }
  }
}
