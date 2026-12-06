import MoldableCore
import MoldableIroh
import XCTest

@testable import WikiKit

private final class CountingExchange: HTTPExchange, @unchecked Sendable {
    private let lock = NSLock()
    private var closes = 0
    var closedCount: Int { lock.withLock { closes } }
    func send(_ request: URLRequest) async throws -> (status: Int, body: Data) {
        throw Unreachable.Down()
    }
    func lines(_ request: URLRequest) async throws -> (status: Int, lines: AsyncThrowingStream<String, Error>) {
        throw Unreachable.Down()
    }
    func close() async {
        lock.withLock { closes += 1 }
    }
}

private struct PairingRefused: Error, CustomStringConvertible {
    let description: String
}

private actor Counter {
    var count = 0
    func next() -> Int {
        count += 1
        return count
    }
}

@MainActor
final class ConnectionPoolTests: XCTestCase {
    private var cacheDir: URL!

    override func setUp() async throws {
        cacheDir = FileManager.default.temporaryDirectory.appendingPathComponent("wiki-pool-\(UUID().uuidString)")
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: cacheDir)
    }

    func testConcurrentBlankWindowsShareOneTransportButOwnSeparateSessions() async throws {
        let counter = Counter()
        let baseCacheDir = cacheDir!
        let pool = WikiConnectionPool { address, tokenOverride in
            let n = await counter.next()
            try? await Task.sleep(nanoseconds: 20_000_000)
            let exchange = CountingExchange()
            let base = URL(string: "http://wiki-\(n).invalid")!
            let transport = HTTPTransport(base: base, token: tokenOverride, exchange: exchange)
            let cache = OfflineCache(directory: baseCacheDir.appendingPathComponent(address.text.replacingOccurrences(of: "/", with: "_")))
            return .init(transport: transport, cache: cache)
        }

        let address = try XCTUnwrap(WikiAddress("http://127.0.0.1:8788"))
        let slotA = WikiWindowSlot(pool: pool)
        let slotB = WikiWindowSlot(pool: pool)

        async let a: Void = slotA.connect(key: "\(address.text)#0", address: address, openWindow: nil)
        async let b: Void = slotB.connect(key: "\(address.text)#0", address: address, openWindow: nil)
        _ = await (a, b)

        let built = await counter.count
        XCTAssertEqual(built, 1, "concurrent window launches build at most one shared transport")

        let readerA = try XCTUnwrap(slotA.reader)
        let readerB = try XCTUnwrap(slotB.reader)
        XCTAssertTrue(readerA !== readerB)
        XCTAssertTrue(readerA.session !== readerB.session, "blank windows never share a Session")

        let transportA = try XCTUnwrap(readerA.session.transport as? HTTPTransport)
        let transportB = try XCTUnwrap(readerB.session.transport as? HTTPTransport)
        let exA = transportA.exchange as AnyObject
        let exB = transportB.exchange as AnyObject
        XCTAssertTrue(exA === exB, "every window on the wiki shares the underlying HTTP/Iroh exchange")
        XCTAssertEqual(readerA.session.cache?.directory, readerB.session.cache?.directory)

        // Mutating navigation/state in window A leaves window B untouched.
        readerA.session.present(PaneTree(["title": "Window A", "root": ["tag": "text", "kind": "view", "text": "A"]]))
        XCTAssertEqual(readerA.session.tree?.title, "Window A")
        XCTAssertNil(readerB.session.tree)
    }

    func testServerSetupSavingTokenInvalidatesPoolAndBumpsRevision() async throws {
        let counter = Counter()
        let baseCacheDir = cacheDir!
        let pool = WikiConnectionPool { _, token in
            _ = await counter.next()
            let transport = HTTPTransport(base: URL(string: "http://127.0.0.1:8788")!, token: token, exchange: CountingExchange())
            return .init(transport: transport, cache: OfflineCache(directory: baseCacheDir))
        }

        var savedTokens: [URL: String] = [:]
        let setup = ServerSetupModel(
            draft: "http://127.0.0.1:8788",
            pool: pool,
            loadToken: { savedTokens[$0] },
            saveToken: { tok, url in savedTokens[url] = tok },
            pairDevice: { _, _ in .null },
            readDeviceID: { "dev-id" }
        )

        let address = try XCTUnwrap(WikiAddress("http://127.0.0.1:8788"))
        _ = await pool.connection(for: address)
        let initialBuilds = await counter.count
        XCTAssertEqual(initialBuilds, 1)

        var server = "http://127.0.0.1:8788"
        var revision = 0

        // Opening the same server without a new token does not bump revision.
        let unchanged = try XCTUnwrap(setup.openServer())
        unchanged.commit(server: &server, revision: &revision)
        XCTAssertEqual(revision, 0)
        XCTAssertFalse(unchanged.credentialsChanged)

        // Saving a new token clears the field, forgets the cached connection, and bumps revision.
        setup.token = "secret-token"
        let updated = try XCTUnwrap(setup.openServer())
        updated.commit(server: &server, revision: &revision)
        XCTAssertTrue(updated.credentialsChanged)
        XCTAssertEqual(revision, 1)
        XCTAssertEqual(setup.token, "")
        XCTAssertTrue(setup.hasSavedToken())

        _ = await pool.connection(for: address)
        let afterForgetBuilds = await counter.count
        XCTAssertEqual(afterForgetBuilds, 2, "pool reconnects after credential change")
    }

    func testRePairingSameServerBumpsRevisionAndFormatsErrorsPlainly() async throws {
        let endpointID = try DeviceKey.endpointID(Data(repeating: 9, count: 32))
        let codeJSON: JSON = ["ticket": .string(endpointID), "pair": .string("one-shot-pair-token")]

        let counter = Counter()
        let baseCacheDir = cacheDir!
        let pool = WikiConnectionPool { _, _ in
            _ = await counter.next()
            let transport = HTTPTransport(base: URL(string: "http://iroh.invalid")!, exchange: CountingExchange())
            return .init(transport: transport, cache: OfflineCache(directory: baseCacheDir))
        }

        let irohAddr = try XCTUnwrap(WikiAddress(endpointID))
        _ = await pool.connection(for: irohAddr)
        let before = await counter.count
        XCTAssertEqual(before, 1)

        var server = endpointID
        var revision = 3

        let okSetup = ServerSetupModel(
            pool: pool,
            loadToken: { _ in nil },
            saveToken: { _, _ in },
            pairDevice: { _, _ in ["name": "Mac"] },
            readDeviceID: { nil }
        )
        okSetup.pairingCode = codeJSON.serialized
        let maybePaired = await okSetup.pair(deviceName: "Test Mac")
        let paired = try XCTUnwrap(maybePaired)
        paired.commit(server: &server, revision: &revision)
        XCTAssertEqual(server, endpointID)
        XCTAssertEqual(revision, 4, "re-pairing an already-selected server still advances serverRevision")
        XCTAssertEqual(okSetup.pairingCode, "")

        _ = await pool.connection(for: irohAddr)
        let after = await counter.count
        XCTAssertEqual(after, 2, "pairing invalidates any cached connection for that Iroh server")

        let failingSetup = ServerSetupModel(
            pool: pool,
            loadToken: { _ in nil },
            saveToken: { _, _ in },
            pairDevice: { _, _ in throw PairingRefused(description: "403: pairing code expired") },
            readDeviceID: { nil }
        )
        failingSetup.pairingCode = codeJSON.serialized
        let failed = await failingSetup.pair(deviceName: "Test Mac")
        XCTAssertNil(failed)
        XCTAssertEqual(failingSetup.problem, "The server didn't pair this device. 403: pairing code expired.")
    }

    func testSwitchingServersEvictsAndClosesUnusedConnectionsWhileKeepingSharedOnes() async throws {
        let baseCacheDir = cacheDir!
        let exchanges = Locked<[String: CountingExchange]>([:])
        let pool = WikiConnectionPool { address, tokenOverride in
            let ex = CountingExchange()
            exchanges.withLock { $0[address.text] = ex }
            let transport = HTTPTransport(base: URL(string: "http://wiki.invalid")!, token: tokenOverride, exchange: ex)
            let cache = OfflineCache(directory: baseCacheDir.appendingPathComponent(UUID().uuidString))
            return .init(transport: transport, cache: cache)
        }

        let serverA = try XCTUnwrap(WikiAddress("http://127.0.0.1:8788"))
        let serverB = try XCTUnwrap(WikiAddress("http://127.0.0.1:8789"))
        let slot1 = WikiWindowSlot(pool: pool)
        let slot2 = WikiWindowSlot(pool: pool)

        await slot1.connect(key: "\(serverA.text)#0", address: serverA, openWindow: nil)
        await slot2.connect(key: "\(serverA.text)#0", address: serverA, openWindow: nil)
        let exA = try XCTUnwrap(exchanges.withLock { $0[serverA.text] })

        // Window 1 switches to server B while window 2 still reads server A: A stays open.
        await slot1.connect(key: "\(serverB.text)#0", address: serverB, openWindow: nil)
        try? await Task.sleep(nanoseconds: 10_000_000)
        XCTAssertEqual(exA.closedCount, 0, "still used by window 2")

        // Window 2 also switches to server B: A has no windows left and is evicted + closed.
        await slot2.connect(key: "\(serverB.text)#0", address: serverB, openWindow: nil)
        for _ in 0..<20 where exA.closedCount == 0 {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTAssertEqual(exA.closedCount, 1, "unused server connection is evicted and closed")
    }

    func testStaleSlowConnectCannotOverwriteNewerCredentials() async throws {
        let baseCacheDir = cacheDir!
        let counter = Counter()
        let pool = WikiConnectionPool { _, _ in
            let n = await counter.next()
            if n == 1 {
                try? await Task.sleep(nanoseconds: 60_000_000)
            }
            let transport = HTTPTransport(
                base: URL(string: "http://127.0.0.1:8788")!,
                token: "tok-\(n)",
                exchange: CountingExchange())
            return .init(transport: transport, cache: OfflineCache(directory: baseCacheDir))
        }

        let address = try XCTUnwrap(WikiAddress("http://127.0.0.1:8788"))
        let slot = WikiWindowSlot(pool: pool)

        let slowTask = Task {
            await slot.connect(key: "\(address.text)#0", address: address, openWindow: nil)
        }
        try? await Task.sleep(nanoseconds: 10_000_000)
        pool.forget(address)
        slowTask.cancel()
        await slot.connect(key: "\(address.text)#1", address: address, openWindow: nil)
        await slowTask.value

        XCTAssertEqual(slot.openedKey, "\(address.text)#1")
        let transport = try XCTUnwrap(slot.reader?.session.transport as? HTTPTransport)
        XCTAssertEqual(transport.token, "tok-2", "stale slow connect must not overwrite newer credentials")
    }

    func testFailedOpenCanBeRetriedWithoutChangingServerOrRevision() async throws {
        let baseCacheDir = cacheDir!
        let locked = Locked(true)
        let pool = WikiConnectionPool { _, _ in
            if locked.withLock({ $0 }) { return nil }
            let transport = HTTPTransport(base: URL(string: "http://127.0.0.1:8788")!, exchange: CountingExchange())
            return .init(transport: transport, cache: OfflineCache(directory: baseCacheDir))
        }

        let address = try XCTUnwrap(WikiAddress("http://127.0.0.1:8788"))
        let slot = WikiWindowSlot(pool: pool)
        let key = "\(address.text)#0"

        await slot.connect(key: key, address: address, openWindow: nil)
        XCTAssertNil(slot.reader)
        XCTAssertEqual(slot.openedKey, key, "failed open ends connecting spinner")

        // Device unlocks (or user taps Try Again) with the same server and revision: retry succeeds.
        locked.withLock { $0 = false }
        await slot.connect(key: key, address: address, openWindow: nil)
        XCTAssertNotNil(slot.reader, "retrying the same key after a failed open succeeds")
        XCTAssertEqual(slot.openedKey, key)
    }
}

private final class Locked<Value>: @unchecked Sendable {
    private var value: Value
    private let lock = NSLock()
    init(_ value: Value) { self.value = value }
    func withLock<T>(_ body: (inout Value) -> T) -> T { lock.withLock { body(&value) } }
}
