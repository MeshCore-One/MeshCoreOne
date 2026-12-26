// MC1Services - iOS-specific services for MeshCore One

enum MC1ServicesVersion {
  static let version = "0.1.0"
}

// MARK: - Type Aliases

public typealias PersistenceStore = RustDataStore
public typealias DataStore = RustDataStore

public typealias RemoteNodeStatus = StatusResponse

public typealias NeighbourInfo = Neighbour
