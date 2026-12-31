import Foundation
import Store6Kotlin

/// The folder of a store on disk.
final class StoreFolder: NSObject, StoreDirectory {
    private let name: String
    private let parent: URL?

    init(name: String, parent: URL?) {
        self.name = name
        self.parent = parent
    }

    func create() -> DirectoryAnswer {
        do {
            var folder = try url
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            #if os(iOS)
            // The files that SQLite creates here get the same protection.
            try FileManager.default.setAttributes(
                [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
                ofItemAtPath: folder.path
            )
            #endif
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try folder.setResourceValues(values)
            let canonicalPath = try folder.resourceValues(forKeys: [.canonicalPathKey]).canonicalPath
            return DirectoryAnswer(path: canonicalPath ?? folder.path, problem: nil)
        } catch {
            return DirectoryAnswer(path: nil, problem: error.localizedDescription)
        }
    }

    func clear() -> String? {
        do {
            try FileManager.default.removeItem(at: url)
        } catch CocoaError.fileNoSuchFile {
            // The app deleted the folder itself.
        } catch {
            return error.localizedDescription
        }
        return create().problem
    }

    private var url: URL {
        get throws {
            try (parent ?? Self.defaultParent()).appendingPathComponent(name, isDirectory: true)
        }
    }

    private static func defaultParent() throws -> URL {
        var folder = try FileManager.default.url(
            for: .applicationSupportDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        )
        #if os(macOS)
        // Mac apps without a sandbox share this folder.
        folder.appendPathComponent(Bundle.main.bundleIdentifier ?? ProcessInfo.processInfo.processName)
        #endif
        return folder.appendingPathComponent("Store6", isDirectory: true)
    }
}
