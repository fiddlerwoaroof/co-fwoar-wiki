import Foundation
import MoldableCore
import Observation

/// One shared connection (`HTTPTransport` + `OfflineCache`) per wiki address, minting a
/// fresh `WikiReader` (and its own `Session` + `Core`) for every window.
///
/// Storing only the shared transport and offline copy — never a `Session` — makes it
/// impossible by construction for two windows on iPad or macOS to share navigation or
/// view state, while every window reading the same wiki shares one HTTP/Iroh exchange
/// and one offline copy.
@MainActor
public final class WikiConnectionPool {
    public struct SharedConnection: Sendable {
        public let transport: HTTPTransport
        public let cache: OfflineCache

        public init(transport: HTTPTransport, cache: OfflineCache) {
            self.transport = transport
            self.cache = cache
        }
    }

    private struct Key: Hashable, Sendable {
        let address: WikiAddress
        let tokenOverride: String?
    }

    public static let shared = WikiConnectionPool()

    private let makeConnection: @Sendable (WikiAddress, String?) async -> SharedConnection?
    private var cached: [Key: SharedConnection] = [:]
    private var inflight: [Key: (epoch: UInt64, task: Task<SharedConnection?, Never>)] = [:]
    private var leases: [Key: Set<UUID>] = [:]
    private var epochs: [Key: UInt64] = [:]
    private var generation: UInt64 = 0

    public init(
        makeConnection: @escaping @Sendable (WikiAddress, String?) async -> SharedConnection? = { address, token in
            await WikiConnectionPool.liveConnection(for: address, tokenOverride: token)
        }
    ) {
        self.makeConnection = makeConnection
    }

    private func epoch(for key: Key) -> UInt64 {
        generation &+ epochs[key, default: 0]
    }

    private func closeLater(_ conn: SharedConnection?) {
        guard let conn else { return }
        Task { await conn.transport.exchange.close() }
    }

    func retain(_ address: WikiAddress, tokenOverride: String?, by owner: UUID) {
        let key = Key(address: address, tokenOverride: tokenOverride)
        leases[key, default: []].insert(owner)
    }

    func release(_ address: WikiAddress, tokenOverride: String?, by owner: UUID) {
        let key = Key(address: address, tokenOverride: tokenOverride)
        guard var holders = leases[key] else { return }
        holders.remove(owner)
        if holders.isEmpty {
            leases.removeValue(forKey: key)
            epochs[key, default: 0] &+= 1
            closeLater(cached.removeValue(forKey: key))
            if let entry = inflight.removeValue(forKey: key) {
                entry.task.cancel()
            }
        } else {
            leases[key] = holders
        }
    }

    func releaseAll(by owner: UUID) {
        for key in Array(leases.keys) where leases[key]?.contains(owner) == true {
            release(key.address, tokenOverride: key.tokenOverride, by: owner)
        }
    }

    func evictUnleased(except keep: WikiAddress) {
        for key in Array(cached.keys) where key.address != keep && (leases[key]?.isEmpty ?? true) {
            epochs[key, default: 0] &+= 1
            closeLater(cached.removeValue(forKey: key))
        }
        for (key, entry) in inflight where key.address != keep && (leases[key]?.isEmpty ?? true) {
            epochs[key, default: 0] &+= 1
            entry.task.cancel()
            inflight.removeValue(forKey: key)
        }
    }

    /// Shared transport + offline copy for `address`, constructed at most once across
    /// concurrent window launches until `forget` invalidates it or all windows release it.
    public func connection(for address: WikiAddress, tokenOverride: String? = nil) async -> SharedConnection? {
        let key = Key(address: address, tokenOverride: tokenOverride)
        if let existing = cached[key] { return existing }
        if let pending = inflight[key] {
            let pendingEpoch = pending.epoch
            let made = await pending.task.value
            return pendingEpoch == epoch(for: key) ? made : nil
        }
        let begun = epoch(for: key)
        let build = makeConnection
        let task = Task { await build(address, tokenOverride) }
        inflight[key] = (begun, task)
        let made = await task.value
        if inflight[key]?.epoch == begun { inflight[key] = nil }
        guard begun == epoch(for: key) else {
            closeLater(made)
            return nil
        }
        if let made { cached[key] = made }
        return made
    }

    /// A fresh per-window `WikiReader` (its own `Session` and `Core`) over the shared
    /// connection for `address`.
    public func reader(for address: WikiAddress, tokenOverride: String? = nil) async -> WikiReader? {
        guard let conn = await connection(for: address, tokenOverride: tokenOverride) else { return nil }
        return WikiReader.session(conn.transport, cache: conn.cache).map(WikiReader.init(session:))
    }

    /// Drop any cached or in-flight connection for `address` (after saving a token or
    /// re-pairing so reconnecting windows pick up the new credentials).
    public func forget(_ address: WikiAddress) {
        let matching = Set(cached.keys.filter { $0.address == address })
            .union(inflight.keys.filter { $0.address == address })
            .union([Key(address: address, tokenOverride: nil)])
        for key in matching {
            epochs[key, default: 0] &+= 1
        }
        for key in Array(cached.keys) where key.address == address {
            closeLater(cached.removeValue(forKey: key))
        }
        for (key, entry) in inflight where key.address == address {
            entry.task.cancel()
            inflight.removeValue(forKey: key)
        }
    }

    /// Clear every cached connection.
    public func reset() {
        generation &+= 1
        for entry in inflight.values { entry.task.cancel() }
        inflight.removeAll()
        let evicted = Array(cached.values)
        cached.removeAll()
        leases.removeAll()
        for conn in evicted { closeLater(conn) }
    }

    /// Build a connection over HTTP(S) using `RevalidatingExchange` and the server's offline cache.
    nonisolated static func httpConnection(base: URL, token: String?) -> SharedConnection {
        let cache = OfflineCache.forServer(base)
        let transport = HTTPTransport(
            base: base, token: token, exchange: RevalidatingExchange(inner: URLSessionExchange(), directory: cache.http))
        return SharedConnection(transport: transport, cache: cache)
    }

    /// Build a connection over Iroh using `RelayMemory`, `RevalidatingExchange`, and the server's offline cache.
    nonisolated static func irohConnection(server: IrohServer, key: Data) -> SharedConnection {
        let memory = RelayMemory()
        let id = server.id
        var transport = IrohTransport.make(server: memory.reach(server), key: key) { relay in
            memory.remember(relay, for: id)
        }
        let cache = OfflineCache.forServer(URL(string: "iroh://\(server.id)")!)
        transport.exchange = RevalidatingExchange(inner: transport.exchange, directory: cache.http)
        // Warm the shared connection once when created while the offline copy opens.
        Task { [transport] in await transport.warm() }
        return SharedConnection(transport: transport, cache: cache)
    }

    /// Build a live connection, reading Keychain secrets off the main thread so a macOS
    /// authorization prompt never blocks the UI.
    nonisolated public static func liveConnection(for address: WikiAddress, tokenOverride: String?) async -> SharedConnection? {
        switch address {
        case .http(let base):
            let token = await Task.detached { tokenOverride ?? TokenStore.token(for: base) }.value
            return httpConnection(base: base, token: token)
        case .iroh(let server):
            guard let key = await Task.detached(operation: { try? WikiReader.deviceKey() }).value else { return nil }
            return irohConnection(server: server, key: key)
        }
    }
}

/// Per-window connection holder shared by iOS `WikiScene` and macOS `WikiWindow`: opens a
/// dedicated `WikiReader` per window whenever `(address, revision)` changes.
@MainActor
@Observable
public final class WikiWindowSlot {
    public private(set) var reader: WikiReader?
    public private(set) var openedKey: String?
    private let pool: WikiConnectionPool
    private let slotID = UUID()
    private var connectEpoch: UInt64 = 0
    private var leased: (address: WikiAddress, tokenOverride: String?)?

    public init(pool: WikiConnectionPool? = nil) {
        self.pool = pool ?? .shared
    }

    deinit {
        let pool = self.pool
        let owner = self.slotID
        Task { @MainActor in pool.releaseAll(by: owner) }
    }

    private func replaceLease(with next: (address: WikiAddress, tokenOverride: String?)?) {
        if leased?.address == next?.address && leased?.tokenOverride == next?.tokenOverride {
            if let next { pool.retain(next.address, tokenOverride: next.tokenOverride, by: slotID) }
            return
        }
        if let next { pool.retain(next.address, tokenOverride: next.tokenOverride, by: slotID) }
        if let old = leased { pool.release(old.address, tokenOverride: old.tokenOverride, by: slotID) }
        leased = next
    }

    public func connect(
        key: String,
        address: WikiAddress?,
        tokenOverride: String? = nil,
        openWindow: ((String) -> Void)?
    ) async {
        // A live reader already serving `key` needs nothing; a nil reader (`openedKey == key`
        // after a failed Keychain read before first unlock) may always be retried.
        guard reader == nil || openedKey != key else { return }
        connectEpoch &+= 1
        let myEpoch = connectEpoch
        reader = nil
        openedKey = nil
        guard let address else {
            guard myEpoch == connectEpoch, !Task.isCancelled else { return }
            replaceLease(with: nil)
            openedKey = key
            return
        }
        pool.retain(address, tokenOverride: tokenOverride, by: slotID)
        let made = await pool.reader(for: address, tokenOverride: tokenOverride)
        guard myEpoch == connectEpoch, !Task.isCancelled else {
            if leased?.address != address || leased?.tokenOverride != tokenOverride {
                pool.release(address, tokenOverride: tokenOverride, by: slotID)
            }
            return
        }
        if let made {
            replaceLease(with: (address, tokenOverride))
            made.session.openWindow = openWindow
            reader = made
        } else {
            if leased?.address != address || leased?.tokenOverride != tokenOverride {
                pool.release(address, tokenOverride: tokenOverride, by: slotID)
            }
            replaceLease(with: nil)
        }
        openedKey = key
    }

    public func updateOpenWindow(_ openWindow: ((String) -> Void)?) {
        reader?.session.openWindow = openWindow
    }
}

/// Shared server-selection, Keychain-token, and Iroh-pairing model used by both iOS
/// `ServerForm` and macOS `WikiSettings`.
@MainActor
@Observable
public final class ServerSetupModel {
    public struct AppliedServer: Equatable, Sendable {
        /// Value persisted to `@AppStorage("server")` (`""` when falling back to `defaultServer`).
        public let storedServer: String
        /// Resolved canonical server text.
        public let displayServer: String
        /// True when credentials changed (token saved or device paired), requiring `serverRevision += 1`.
        public let credentialsChanged: Bool

        public func commit(server: inout String, revision: inout Int) {
            if credentialsChanged { revision += 1 }
            server = storedServer
        }
    }

    public var draft: String
    public var token: String = ""
    public var pairingCode: String = ""
    public private(set) var isPairing = false
    public var status: String?
    public var problem: String?
    public private(set) var deviceID: String?

    private let pool: WikiConnectionPool
    private let loadToken: (URL) -> String?
    private let saveToken: (String?, URL) -> Void
    private let pairDevice: @Sendable (PairingCode, String) async throws -> JSON
    private let readDeviceID: @Sendable () -> String?

    public init(
        draft: String = "",
        pool: WikiConnectionPool? = nil,
        loadToken: @escaping (URL) -> String? = TokenStore.token(for:),
        saveToken: @escaping (String?, URL) -> Void = TokenStore.save(_:for:),
        pairDevice: @escaping @Sendable (PairingCode, String) async throws -> JSON = { code, name in
            try await WikiReader.pair(code, name: name)
        },
        readDeviceID: @escaping @Sendable () -> String? = { WikiReader.deviceID() }
    ) {
        self.draft = draft
        self.pool = pool ?? .shared
        self.loadToken = loadToken
        self.saveToken = saveToken
        self.pairDevice = pairDevice
        self.readDeviceID = readDeviceID
        self.deviceID = readDeviceID()
    }

    public func refreshDeviceID() {
        deviceID = readDeviceID()
    }

    public func resolvedAddress(defaultServer: String? = nil) -> WikiAddress? {
        let trimmed = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        let candidate = (trimmed.isEmpty ? defaultServer : trimmed) ?? trimmed
        return WikiAddress(candidate)
    }

    public func hasSavedToken(defaultServer: String? = nil) -> Bool {
        guard case .http(let base)? = resolvedAddress(defaultServer: defaultServer) else { return false }
        return loadToken(base) != nil
    }

    /// Validate `draft` (or `defaultServer` when `draft` is empty), persist any non-empty
    /// HTTP token in the Keychain, invalidate the pool on credential change, and return
    /// the applied server values for `@AppStorage`.
    @discardableResult
    public func openServer(defaultServer: String? = nil) -> AppliedServer? {
        problem = nil
        status = nil
        let trimmed = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let address = resolvedAddress(defaultServer: defaultServer) else {
            problem = "Neither an address nor an Iroh server."
            return nil
        }
        var changed = false
        if case .http(let base) = address, !token.isEmpty {
            saveToken(token, base)
            token = ""
            pool.forget(address)
            changed = true
        }
        pool.evictUnleased(except: address)
        let stored = (trimmed.isEmpty && defaultServer != nil) ? "" : address.text
        status = "Reading \(address.text)."
        return AppliedServer(storedServer: stored, displayServer: address.text, credentialsChanged: changed)
    }

    /// Pair this device using `pairingCode`, invalidate any cached connection for the
    /// server, and return an `AppliedServer` that always bumps `serverRevision` so
    /// re-pairing an already-open server reconnects existing windows.
    @discardableResult
    public func pair(from text: String? = nil, deviceName: String) async -> AppliedServer? {
        problem = nil
        status = nil
        let raw = text ?? pairingCode
        guard let parsed = try? PairingCode(raw) else {
            problem = "That is not a code from `wiki pair`."
            return nil
        }
        isPairing = true
        defer { isPairing = false }
        do {
            _ = try await pairDevice(parsed, deviceName)
            let target = WikiAddress.iroh(parsed.server)
            pool.forget(target)
            pool.evictUnleased(except: target)
            if text == nil { pairingCode = "" }
            status = "Paired; reading it."
            return AppliedServer(storedServer: target.text, displayServer: target.text, credentialsChanged: true)
        } catch {
            problem = "The server didn't pair this device. \(plainly(error))"
            return nil
        }
    }
}
