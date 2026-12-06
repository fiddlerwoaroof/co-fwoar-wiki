import Foundation
import MoldableCore
@_exported import MoldableIroh

/// Where a wiki is: an address served over HTTP(S), or a server reached over Iroh
/// (its ticket or its endpoint id) — the text a person typed or scanned.
public enum WikiAddress: Hashable, Sendable {
    case http(URL)
    case iroh(IrohServer)

    public init?(_ text: String) {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if let server = try? IrohServer(text) {
            self = .iroh(server)
        } else if let url = URL(string: text), let scheme = url.scheme, ["http", "https"].contains(scheme), url.host != nil {
            self = .http(url)
        } else {
            return nil
        }
    }

    /// What is kept to open it again.
    public var text: String {
        switch self {
        case .http(let url): url.absoluteString
        case .iroh(let server): server.text
        }
    }
}

extension WikiReader {
    /// The device's key, kept in the Keychain: its identity to every wiki it pairs with.
    nonisolated public static func deviceKey() throws -> Data { try DeviceKey.load(service: "co.fwoar.wiki.iroh") }

    /// This device's endpoint id: what the operator approves with `wiki device add`.
    nonisolated public static func deviceID() -> String? {
        (try? deviceKey()).flatMap { try? DeviceKey.endpointID($0) }
    }

    /// A reader of the wiki at `address` -> nil if the core cannot be started (or, over
    /// Iroh, the device has no key).
    public static func connect(_ address: WikiAddress) -> WikiReader? {
        switch address {
        case .http(let base): return connect(to: base)
        case .iroh(let server):
            guard let key = try? deviceKey() else { return nil }
            return reader(of: server, key: key)
        }
    }

    /// A reader of the wiki at `address`, its secret — the device's key, or the server's
    /// token unless `token` is given — read from the Keychain off the main thread. On a
    /// Mac that read can wait on the system asking whether to allow it (the login
    /// keychain's permission names the app's signature, which a rebuild changes), and
    /// the window must not freeze while it does.
    public static func opening(_ address: WikiAddress, token: String? = nil) async -> WikiReader? {
        guard let conn = await WikiConnectionPool.liveConnection(for: address, tokenOverride: token) else {
            return nil
        }
        return session(conn.transport, cache: conn.cache).map(WikiReader.init(session:))
    }

    /// A reader of the wiki `server` serves over Iroh, reached with this device's `key`.
    static func reader(of server: IrohServer, key: Data) -> WikiReader? {
        let conn = WikiConnectionPool.irohConnection(server: server, key: key)
        return session(conn.transport, cache: conn.cache).map(WikiReader.init(session:))
    }

    /// Pair this device with the wiki a code from `wiki pair` names -> what the server
    /// recorded of it (its name, its operations).
    nonisolated public static func pair(_ code: PairingCode, name: String) async throws -> JSON {
        let (_, recorded) = try await IrohTransport.pair(code, key: try deviceKey(), name: name)
        return recorded
    }
}
