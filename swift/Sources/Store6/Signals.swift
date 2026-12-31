import Foundation
import Network
import Store6Kotlin

#if canImport(UIKit)
import UIKit
#else
import AppKit
#endif

/// Calls a function when the app comes to the foreground, and when the network changes.
final class Signals: @unchecked Sendable {
    private let observer: any NSObjectProtocol
    private let monitor: NWPathMonitor?
    /// Whether the monitor has reported the state that it found first. Only its queue uses this.
    private var hasReported = false

    init(watchesNetwork: Bool, _ wake: @escaping @Sendable () -> Void) {
        #if canImport(UIKit)
        let foreground = UIApplication.willEnterForegroundNotification
        #else
        let foreground = NSApplication.didBecomeActiveNotification
        #endif
        observer = NotificationCenter.default.addObserver(forName: foreground, object: nil, queue: nil) { _ in
            wake()
        }
        monitor = watchesNetwork ? NWPathMonitor() : nil
        monitor?.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            if self.hasReported, path.status == .satisfied { wake() }
            self.hasReported = true
        }
        monitor?.start(queue: DispatchQueue(label: "org.mobilenativefoundation.store6.network"))
    }

    deinit {
        NotificationCenter.default.removeObserver(observer)
        monitor?.cancel()
    }
}

/// Asks iOS to let the app run until this is cancelled, also if the app moves to the background.
final class BackgroundActivity: NSObject, Cancellation {
    private let end = DispatchSemaphore(value: 0)

    override init() {
        super.init()
        #if os(iOS)
        ProcessInfo.processInfo.performExpiringActivity(withReason: "Sending changes") { [end] isExpired in
            // The activity lasts until the first call returns. The second call says that time is up.
            if isExpired { end.signal() } else { end.wait() }
        }
        #endif
    }

    func cancel() { end.signal() }
}
