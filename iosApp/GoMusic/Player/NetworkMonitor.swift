import Foundation
import Network

/// 全局轻量网络类型监视器（供播放音质 Wi-Fi/蜂窝分流与「仅 Wi-Fi 下载」策略共用）。
final class NetworkMonitor: @unchecked Sendable {
    static let shared = NetworkMonitor()

    static let transportDidChangeNotification = Notification.Name("GoMusicNetworkTransportDidChange")

    private let monitor = NWPathMonitor()
    private let queue = DispatchQueue(label: "com.gomusic.ios.network-monitor")
    private let lock = NSLock()

    private var _transport: String = "wifi"
    private var _isConnected: Bool = true
    private var _isCellular: Bool = false

    private init() {
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let connected = path.status == .satisfied
            let cellular = path.usesInterfaceType(.cellular)
            let nextTransport: String
            if !connected {
                nextTransport = "offline"
            } else if path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet) {
                nextTransport = "wifi"
            } else if cellular {
                nextTransport = "cellular"
            } else {
                nextTransport = "other"
            }

            var changed = false
            self.lock.lock()
            if self._transport != nextTransport || self._isConnected != connected || self._isCellular != cellular {
                self._transport = nextTransport
                self._isConnected = connected
                self._isCellular = cellular
                changed = true
            }
            self.lock.unlock()

            if changed {
                NotificationCenter.default.post(name: Self.transportDidChangeNotification, object: nil)
            }
        }
        monitor.start(queue: queue)
    }

    var transport: String {
        lock.lock()
        defer { lock.unlock() }
        return _transport
    }

    var isConnected: Bool {
        lock.lock()
        defer { lock.unlock() }
        return _isConnected
    }

    var isCellular: Bool {
        lock.lock()
        defer { lock.unlock() }
        return _isCellular
    }
}
