import Foundation
import Store6
import XCTest

/// Like `XCTAssertTrue`, but the condition can contain `await`.
func check(
    _ condition: Bool,
    _ message: String = "",
    file: StaticString = #filePath,
    line: UInt = #line
) {
    XCTAssertTrue(condition, message, file: file, line: line)
}

/// Returns the error that a function throws.
func error<Result>(
    file: StaticString = #filePath,
    line: UInt = #line,
    of function: () async throws -> Result
) async -> (any Error)? {
    do {
        _ = try await function()
        XCTFail("No error was thrown.", file: file, line: line)
        return nil
    } catch {
        return error
    }
}

func isStorageError(_ error: (any Error)?) -> Bool {
    if case StoreError.storage? = error { return true }
    return false
}

/// Returns the first element that matches, or fails after ten seconds.
func first<Element: Sendable>(
    _ stream: AsyncStream<Element>,
    file: StaticString = #filePath,
    line: UInt = #line,
    where matches: @escaping @Sendable (Element) -> Bool = { _ in true }
) async -> Element? {
    let element = await withTaskGroup(of: Element?.self) { group in
        group.addTask { await stream.first(where: matches) }
        group.addTask {
            try? await Task.sleep(nanoseconds: 10_000_000_000)
            return nil
        }
        let element = await group.next() ?? nil
        group.cancelAll()
        return element
    }
    if element == nil { XCTFail("No element matched within ten seconds.", file: file, line: line) }
    return element
}

/// Waits until a condition is true, or fails after ten seconds.
func waitUntil(
    file: StaticString = #filePath,
    line: UInt = #line,
    _ condition: () async -> Bool
) async throws {
    let deadline = Date(timeIntervalSinceNow: 10)
    while await !condition() {
        guard Date() < deadline else {
            return XCTFail("The condition wasn't true within ten seconds.", file: file, line: line)
        }
        try await Task.sleep(nanoseconds: 2_000_000)
    }
}

/// Collects values from functions that run at the same time.
actor Recorder<Element: Sendable> {
    private(set) var list: [Element] = []

    func append(_ element: Element) { list.append(element) }
}

/// A test class with a folder of its own for stores on disk.
class StoreTestCase: XCTestCase {
    private(set) var folder: URL!

    override func setUp() {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("Store6-\(UUID())")
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: folder)
    }

    func disk(_ name: String = "notes") -> StoreStorage { .disk(name, directory: folder) }
}
