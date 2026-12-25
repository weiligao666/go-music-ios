import AVFoundation
import Foundation
import MediaPlayer
import UIKit
import UniformTypeIdentifiers
@preconcurrency import GoMusicCore

/// 用自定义 scheme 拦截普通 HTTP/HTTPS 音频流：
/// 1) 还原原始 `http` / `https`（`gomusicstream` → `http`，`gomusicstreams` → `https`）；
/// 2) 注入各音源防盗链 `Referer` / `Cookie` / `User-Agent`；
/// 3) 把响应 MIME / 扩展名转换为 Apple 标准 UTI（尤其是 `org.xiph.flac`），避免 `application/octet-stream` 导致探测失败；
/// 4) 通过 `URLSessionDataDelegate` 流式边播边写入 `AudioCacheStore`，已缓存区间直接走磁盘零流量回填。
final class StreamResourceLoader: NSObject, AVAssetResourceLoaderDelegate, URLSessionDataDelegate {
    static let httpScheme = "gomusicstream"
    static let httpsScheme = "gomusicstreams"

    private final class ActiveLoad {
        let loadingRequest: AVAssetResourceLoadingRequest
        let requestedOffset: Int64
        let requestedEnd: Int64?
        let requestsToEnd: Bool
        let networkStartOffset: Int64
        var currentReceiveOffset: Int64
        var deliveredOffset: Int64
        var didReceiveError = false

        init(
            loadingRequest: AVAssetResourceLoadingRequest,
            requestedOffset: Int64,
            requestedEnd: Int64?,
            requestsToEnd: Bool,
            networkStartOffset: Int64
        ) {
            self.loadingRequest = loadingRequest
            self.requestedOffset = requestedOffset
            self.requestedEnd = requestedEnd
            self.requestsToEnd = requestsToEnd
            self.networkStartOffset = networkStartOffset
            self.currentReceiveOffset = networkStartOffset
            self.deliveredOffset = networkStartOffset
        }
    }

    let songKey: String
    let qualityId: String
    let extHint: String
    let maxCacheMb: Int
    let headers: [String: String]
    let cacheKeyHash: String

    let loaderQueue = DispatchQueue(label: "com.gomusic.ios.stream-loader")
    private lazy var delegateQueue: OperationQueue = {
        let q = OperationQueue()
        q.maxConcurrentOperationCount = 1
        q.underlyingQueue = loaderQueue
        return q
    }()

    private lazy var session: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.timeoutIntervalForRequest = 30
        cfg.timeoutIntervalForResource = 600
        return URLSession(configuration: cfg, delegate: self, delegateQueue: delegateQueue)
    }()

    private var activeByTaskId: [Int: ActiveLoad] = [:]
    private var taskByRequestId: [ObjectIdentifier: URLSessionDataTask] = [:]

    init(
        songKey: String,
        qualityId: String,
        extHint: String,
        maxCacheMb: Int,
        headers: [String: String]
    ) {
        self.songKey = songKey
        self.qualityId = qualityId
        self.extHint = extHint
        self.maxCacheMb = max(64, maxCacheMb)
        self.headers = headers
        self.cacheKeyHash = AudioCacheStore.cacheKeyHash(songKey: songKey, qualityId: qualityId)
        super.init()
    }

    func invalidate() {
        loaderQueue.async { [weak self] in
            guard let self else { return }
            self.activeByTaskId.removeAll()
            self.taskByRequestId.removeAll()
            self.session.invalidateAndCancel()
        }
    }

    static func rewrite(_ url: URL) -> URL {
        guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return url }
        let lower = (url.scheme ?? "https").lowercased()
        components.scheme = (lower == "http") ? httpScheme : httpsScheme
        return components.url ?? url
    }

    private func restore(_ url: URL) -> URL? {
        guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
        switch (url.scheme ?? "").lowercased() {
        case Self.httpScheme:
            components.scheme = "http"
        case Self.httpsScheme:
            components.scheme = "https"
        default:
            break
        }
        return components.url
    }

    static func resolveAppleUTI(extHint: String, mimeType: String?) -> String {
        let ext = extHint.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        switch ext {
        case "flac":
            return UTType(filenameExtension: "flac")?.identifier ?? "org.xiph.flac"
        case "mp3":
            return UTType.mp3.identifier
        case "m4a", "mp4", "aac":
            return UTType.mpeg4Audio.identifier
        case "wav":
            return UTType.wav.identifier
        case "ogg", "oga":
            return UTType(filenameExtension: "ogg")?.identifier ?? "org.xiph.ogg"
        default:
            break
        }
        if let mime = mimeType?.lowercased(),
           !mime.isEmpty,
           mime != "application/octet-stream",
           mime != "binary/octet-stream" {
            if mime.contains("flac") {
                return UTType(filenameExtension: "flac")?.identifier ?? "org.xiph.flac"
            }
            if let ut = UTType(mimeType: mime), ut != .data {
                return ut.identifier
            }
        }
        if !ext.isEmpty, let ut = UTType(filenameExtension: ext), ut != .data {
            return ut.identifier
        }
        return UTType.mp3.identifier
    }

    // MARK: - AVAssetResourceLoaderDelegate

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest
    ) -> Bool {
        guard let rewrittenURL = loadingRequest.request.url,
              let realURL = restore(rewrittenURL) else {
            return false
        }

        let dataReq = loadingRequest.dataRequest
        let requestedOffset: Int64 = {
            guard let dataReq else { return 0 }
            return dataReq.currentOffset > 0 ? dataReq.currentOffset : dataReq.requestedOffset
        }()
        let requestsToEnd = dataReq?.requestsAllDataToEndOfResource ?? false
        let requestedLength = Int64(dataReq?.requestedLength ?? 0)
        let requestedEnd: Int64? = (!requestsToEnd && requestedLength > 0) ? (requestedOffset + requestedLength) : nil

        let existingMeta = AudioCacheStore.shared.cachedMeta(keyHash: cacheKeyHash)
        if let info = loadingRequest.contentInformationRequest,
           let meta = existingMeta,
           meta.totalLength > 0 {
            info.contentType = Self.resolveAppleUTI(extHint: meta.ext.isEmpty ? extHint : meta.ext, mimeType: meta.mimeType)
            info.contentLength = meta.totalLength
            info.isByteRangeAccessSupported = true
        }

        var cursor = requestedOffset
        if let dataReq {
            let chunkStep: Int64 = 256 * 1024
            while true {
                let remainingNeeded: Int64
                if let end = requestedEnd {
                    remainingNeeded = end - cursor
                } else if let meta = existingMeta, meta.totalLength > 0 {
                    remainingNeeded = meta.totalLength - cursor
                } else {
                    break
                }
                if remainingNeeded <= 0 { break }
                let toRead = min(chunkStep, remainingNeeded)
                guard let cachedChunk = AudioCacheStore.shared.readCachedPrefix(
                    keyHash: cacheKeyHash,
                    offset: cursor,
                    maxLength: toRead
                ), !cachedChunk.isEmpty else {
                    break
                }
                dataReq.respond(with: cachedChunk)
                cursor += Int64(cachedChunk.count)
                if Int64(cachedChunk.count) < toRead {
                    break
                }
            }
        }

        if let end = requestedEnd, cursor >= end, loadingRequest.contentInformationRequest == nil || (existingMeta?.totalLength ?? 0) > 0 {
            loadingRequest.finishLoading()
            return true
        }
        if requestsToEnd,
           let meta = existingMeta,
           meta.isComplete,
           meta.totalLength > 0,
           cursor >= meta.totalLength {
            loadingRequest.finishLoading()
            return true
        }

        var request = URLRequest(url: realURL)
        request.httpMethod = "GET"
        for (key, value) in headers {
            request.setValue(value, forHTTPHeaderField: key)
        }
        if let end = requestedEnd, loadingRequest.contentInformationRequest == nil {
            request.setValue("bytes=\(cursor)-\(end - 1)", forHTTPHeaderField: "Range")
        } else {
            request.setValue("bytes=\(cursor)-", forHTTPHeaderField: "Range")
        }

        let active = ActiveLoad(
            loadingRequest: loadingRequest,
            requestedOffset: requestedOffset,
            requestedEnd: requestedEnd,
            requestsToEnd: requestsToEnd,
            networkStartOffset: cursor
        )
        let task = session.dataTask(with: request)
        activeByTaskId[task.taskIdentifier] = active
        taskByRequestId[ObjectIdentifier(loadingRequest)] = task
        task.resume()
        return true
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        didCancel loadingRequest: AVAssetResourceLoadingRequest
    ) {
        let reqKey = ObjectIdentifier(loadingRequest)
        if let task = taskByRequestId.removeValue(forKey: reqKey) {
            activeByTaskId.removeValue(forKey: task.taskIdentifier)
            task.cancel()
        }
    }

    // MARK: - URLSessionDataDelegate

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let active = activeByTaskId[dataTask.taskIdentifier] else {
            completionHandler(.cancel)
            return
        }
        guard let http = response as? HTTPURLResponse else {
            active.didReceiveError = true
            active.loadingRequest.finishLoading(with: BridgeError.unreadable)
            cleanup(task: dataTask)
            completionHandler(.cancel)
            return
        }
        if http.statusCode >= 400 {
            active.didReceiveError = true
            let err = NSError(
                domain: "GoMusicStream",
                code: http.statusCode,
                userInfo: [NSLocalizedDescriptionKey: "音频流响应异常 (HTTP \(http.statusCode))"]
            )
            active.loadingRequest.finishLoading(with: err)
            cleanup(task: dataTask)
            completionHandler(.cancel)
            return
        }

        var totalLength: Int64 = 0
        if http.statusCode == 206 {
            if let contentRange = http.value(forHTTPHeaderField: "Content-Range") ?? http.value(forHTTPHeaderField: "content-range"),
               let slashPart = contentRange.split(separator: "/").last,
               let parsedTotal = Int64(slashPart.trimmingCharacters(in: .whitespaces)) {
                totalLength = parsedTotal
            }
            active.currentReceiveOffset = active.networkStartOffset
        } else {
            active.currentReceiveOffset = 0
            if http.expectedContentLength > 0 {
                totalLength = http.expectedContentLength
            }
        }

        if let info = active.loadingRequest.contentInformationRequest {
            info.contentType = Self.resolveAppleUTI(extHint: extHint, mimeType: http.mimeType)
            if totalLength > 0 {
                info.contentLength = totalLength
            } else if http.expectedContentLength > 0 {
                info.contentLength = active.networkStartOffset + http.expectedContentLength
            }
            info.isByteRangeAccessSupported = true
        }

        AudioCacheStore.shared.recordResponseInfo(
            keyHash: cacheKeyHash,
            songKey: songKey,
            qualityId: qualityId,
            totalLength: totalLength,
            extHint: extHint,
            mimeType: http.mimeType
        )

        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !data.isEmpty, let active = activeByTaskId[dataTask.taskIdentifier] else { return }

        let chunkStart = active.currentReceiveOffset
        let chunkEnd = chunkStart + Int64(data.count)
        active.currentReceiveOffset = chunkEnd

        AudioCacheStore.shared.writeChunk(
            keyHash: cacheKeyHash,
            offset: chunkStart,
            data: data,
            maxCacheMb: maxCacheMb
        )

        guard let dataReq = active.loadingRequest.dataRequest else { return }
        let feedStart = max(chunkStart, active.deliveredOffset)
        let feedEnd: Int64
        if let reqEnd = active.requestedEnd {
            feedEnd = min(chunkEnd, reqEnd)
        } else {
            feedEnd = chunkEnd
        }

        if feedEnd > feedStart {
            let sliceLower = Int(feedStart - chunkStart)
            let sliceUpper = Int(feedEnd - chunkStart)
            if sliceLower >= 0, sliceUpper <= data.count, sliceLower < sliceUpper {
                let sub = data.subdata(in: sliceLower..<sliceUpper)
                dataReq.respond(with: sub)
                active.deliveredOffset = feedEnd
            }
        }

        if let reqEnd = active.requestedEnd, active.deliveredOffset >= reqEnd {
            AudioCacheStore.shared.flushMeta(keyHash: cacheKeyHash, maxCacheMb: maxCacheMb)
            active.loadingRequest.finishLoading()
            cleanup(task: dataTask)
            dataTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let active = activeByTaskId[task.taskIdentifier] else { return }
        defer { cleanup(task: task) }

        if let error {
            let nsErr = error as NSError
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
                AudioCacheStore.shared.flushMeta(keyHash: cacheKeyHash, maxCacheMb: maxCacheMb)
                return
            }
            AudioCacheStore.shared.flushMeta(keyHash: cacheKeyHash, maxCacheMb: maxCacheMb)
            if !active.didReceiveError {
                active.loadingRequest.finishLoading(with: error)
            }
            return
        }

        AudioCacheStore.shared.flushMeta(
            keyHash: cacheKeyHash,
            expectedStreamEnd: active.currentReceiveOffset,
            maxCacheMb: maxCacheMb
        )
        active.loadingRequest.finishLoading()
    }

    private func cleanup(task: URLSessionTask) {
        if let active = activeByTaskId.removeValue(forKey: task.taskIdentifier) {
            taskByRequestId.removeValue(forKey: ObjectIdentifier(active.loadingRequest))
        }
    }
}

/// 播放内核（完整对齐安卓 v1.8.0 ~ v1.8.9）：
/// - 完整播放队列、4 种播放模式（顺序 / 单曲循环 / 随机 / 心动推荐）、倍速、睡眠定时、断点持久化与开屏自动续播；
/// - 队列独立一键排序 + 手动拖动/置顶/上下移调序（v1.8.9，不中断当前播放且不改原歌单）；
/// - 本地音频删除联动裁剪播放队列（v1.8.8）；
/// - 主备 CDN (`backupUrls`) 容错切换、TED 官方 HLS (`.m3u8`) 原生直播、加密流自动解密缓存（v1.8.4 / v1.8.7）；
/// - 两阶段渐进双语歌词（英文原文即刻上屏 → 异步无缝补齐中文翻译）+ 偏移微调与搜词换词（v1.8.3 / v1.8.4）；
/// - 后台音频会话与锁屏 / 控制中心完整切歌与进度联动。
@MainActor
final class PlayerEngine: NSObject, ObservableObject {
    @Published private(set) var queue: [SongDTO] = []
    @Published private(set) var currentIndex: Int = -1
    @Published private(set) var currentSong: SongDTO?
    @Published private(set) var currentStream: StreamDTO?
    @Published private(set) var playMode: PlayModeKind = .order
    @Published private(set) var playbackSpeed: Float = 1.0
    @Published private(set) var qualityOverride: String? = nil

    @Published private(set) var playbackSourceBadge: String = ""
    @Published private(set) var isPlayingOfflineLocal = false
    @Published private(set) var isPlaying = false
    @Published private(set) var isLoading = false
    @Published private(set) var position: Double = 0
    @Published private(set) var duration: Double = 0

    @Published private(set) var lyrics: LyricsDTO?
    @Published private(set) var activeLineIndex: Int = -1
    @Published private(set) var lyricOffsetMs: Int64 = 0
    @Published private(set) var hasCustomLyricOverride = false
    @Published private(set) var isTranslatingLyrics = false

    @Published private(set) var sleepTimerRemainingSec: Int = 0
    @Published private(set) var errorText: String?

    var onTrackRecorded: (() -> Void)?

    private let core = MusicCore.shared
    private var player: AVPlayer?
    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var loader: StreamResourceLoader?
    private var statusObservation: NSKeyValueObservation?
    private var playTask: Task<Void, Never>?
    private var lyricTask: Task<Void, Never>?
    private var heartTask: Task<Void, Never>?
    private var sleepTimerTask: Task<Void, Never>?
    private var lastListenTickSecond: Int = -1
    private var lastPersistPositionSecond: Int = -1

    // CDN 容错状态
    private var activeResolvedTrack: ResolvedTrackDTO?
    private var activeCandidateIndex: Int = 0
    private var activeCacheQualityId: String = "auto"
    private var activeMaxCacheMb: Int = 256
    private var didForceRefreshCurrent: Bool = false
    private var pendingSeekAfterReadySec: Double = 0

    var hasTrack: Bool { currentSong != nil }

    var activeLineText: String? {
        guard let lyrics, activeLineIndex >= 0, activeLineIndex < lyrics.lines.count else { return nil }
        let line = lyrics.lines[activeLineIndex]
        return line.translation.isEmpty ? line.text : "\(line.text)\n\(line.translation)"
    }

    var sleepTimerLabel: String {
        guard sleepTimerRemainingSec > 0 else { return "" }
        let m = sleepTimerRemainingSec / 60
        let s = sleepTimerRemainingSec % 60
        return String(format: "%d:%02d", m, s)
    }

    override init() {
        super.init()
        configureSession()
        configureRemoteCommands()
        configureAudioSessionNotifications()
    }

    // MARK: - 启动恢复与开屏自动播放（v1.8.6）

    func restoreSavedState() {
        guard let saved = try? core.loadPlaybackState() else { return }
        if let mode = PlayModeKind(rawValue: saved.playMode.uppercased()) {
            playMode = mode
        }
        playbackSpeed = Float(min(2.0, max(0.5, saved.playbackSpeed)))
        guard !saved.queue.isEmpty else { return }
        queue = saved.queue
        let idx = min(max(0, saved.currentIndex), saved.queue.count - 1)
        currentIndex = idx
        currentSong = saved.queue[idx]
        position = Double(max(0, saved.positionMs)) / 1000.0
        if let song = currentSong {
            let songDur = song.duration >= 10_000 ? song.duration / 1000 : song.duration
            if songDur > 0 { duration = Double(songDur) }
            refreshLyricMeta(for: song)
        }
    }

    /// 开屏动画结束时按安卓 v1.8.6 优先级自动起播：
    /// 1) 若已恢复上次队列且当前空闲，从断点继续播放；
    /// 2) 否则按 fallbackCandidates（最近播放 → 收藏 → 本地音频 → 发现首榜）起播第一批非空列表。
    @discardableResult
    func resumeOrAutoStartIfIdle(fallbackCandidates: [[SongDTO]]) -> Bool {
        if isPlaying || isLoading { return false }
        if player != nil, currentSong != nil {
            resume()
            return true
        }
        if let song = currentSong, !queue.isEmpty {
            let startMs = Int64(max(0, position) * 1000)
            startPlayingSong(song, startPositionMs: startMs, forceRefresh: false)
            return true
        }
        if let firstList = fallbackCandidates.first(where: { !$0.isEmpty }),
           let firstSong = firstList.first {
            play(song: firstSong, inQueue: firstList)
            return true
        }
        return false
    }

    // MARK: - 队列播放控制

    func play(song: SongDTO, inQueue newQueue: [SongDTO]? = nil, startPositionMs: Int64 = 0) {
        if let newQueue, !newQueue.isEmpty {
            queue = newQueue
            if let idx = newQueue.firstIndex(where: { $0.uniqueKey == song.uniqueKey }) {
                currentIndex = idx
            } else {
                queue.insert(song, at: 0)
                currentIndex = 0
            }
        } else if let existingIdx = queue.firstIndex(where: { $0.uniqueKey == song.uniqueKey }) {
            currentIndex = existingIdx
            if currentSong?.uniqueKey == song.uniqueKey, player != nil, errorText == nil, startPositionMs == 0 {
                resume()
                return
            }
        } else {
            let insertAt = currentIndex >= 0 && currentIndex < queue.count ? currentIndex + 1 : queue.count
            queue.insert(song, at: insertAt)
            currentIndex = insertAt
        }
        startPlayingSong(song, startPositionMs: startPositionMs, forceRefresh: false)
    }

    func playQueue(_ songs: [SongDTO], startIndex: Int = 0) {
        guard !songs.isEmpty else { return }
        let idx = min(max(0, startIndex), songs.count - 1)
        queue = songs
        currentIndex = idx
        startPlayingSong(songs[idx], startPositionMs: 0, forceRefresh: false)
    }

    func playAt(index: Int) {
        guard index >= 0, index < queue.count else { return }
        currentIndex = index
        startPlayingSong(queue[index], startPositionMs: 0, forceRefresh: false)
    }

    func addToQueue(_ song: SongDTO, playNext: Bool = false) {
        if queue.isEmpty {
            play(song: song, inQueue: [song])
            return
        }
        if let existing = queue.firstIndex(where: { $0.uniqueKey == song.uniqueKey }) {
            if playNext && existing != currentIndex {
                let target = min(max(0, currentIndex + 1), queue.count - 1)
                moveQueueItem(fromIndex: existing, toIndex: target)
            }
            return
        }
        if playNext {
            let insertAt = min(max(0, currentIndex + 1), queue.count)
            queue.insert(song, at: insertAt)
        } else {
            queue.append(song)
        }
        persistPlaybackState()
    }

    func removeFromQueue(at index: Int) {
        guard index >= 0, index < queue.count else { return }
        let removingCurrent = (index == currentIndex)
        let wasPlaying = isPlaying
        queue.remove(at: index)
        if queue.isEmpty {
            stop()
            persistPlaybackState()
            return
        }
        if removingCurrent {
            let nextIdx = min(index, queue.count - 1)
            currentIndex = nextIdx
            if wasPlaying {
                startPlayingSong(queue[nextIdx], startPositionMs: 0, forceRefresh: false)
            } else {
                teardownCurrentPlayer()
                currentSong = queue[nextIdx]
                position = 0
                duration = 0
                persistPlaybackState()
            }
        } else {
            if index < currentIndex { currentIndex -= 1 }
            persistPlaybackState()
        }
    }

    func clearQueue() {
        queue = []
        currentIndex = -1
        stop()
        persistPlaybackState()
    }

    // MARK: - 播放队列独立排序与调序（v1.8.9：不中断播放，不影响原歌单）

    func sortQueue(orderId: String) {
        guard queue.count > 1 else { return }
        guard let result = try? core.sortQueue(queue: queue, currentIndex: currentIndex, orderId: orderId) else {
            return
        }
        queue = result.queue
        currentIndex = result.currentIndex
        persistPlaybackState()
    }

    func moveQueueItem(fromIndex: Int, toIndex: Int) {
        guard queue.count > 1, fromIndex != toIndex else { return }
        guard let result = try? core.moveQueueItem(
            queue: queue,
            currentIndex: currentIndex,
            fromIndex: fromIndex,
            toIndex: toIndex
        ) else { return }
        queue = result.queue
        currentIndex = result.currentIndex
        persistPlaybackState()
    }

    func moveQueueItemToTop(index: Int) {
        guard index > 0, index < queue.count else { return }
        moveQueueItem(fromIndex: index, toIndex: 0)
    }

    /// 本地音频删除时联动裁剪播放队列（v1.8.8）
    @discardableResult
    func removeSongsFromQueue(keys: Set<String>) -> Int {
        guard !keys.isEmpty, !queue.isEmpty else { return 0 }
        guard let pruned = try? core.pruneQueue(
            queue: queue,
            currentIndex: currentIndex,
            currentSong: currentSong,
            removeKeys: keys
        ) else { return 0 }
        guard pruned.removedCount > 0 else { return 0 }

        let wasPlaying = isPlaying
        queue = pruned.queue
        currentIndex = pruned.currentIndex

        if queue.isEmpty || pruned.currentIndex < 0 {
            stop()
        } else if pruned.currentSongRemoved, let nextSong = pruned.currentSong {
            if wasPlaying {
                startPlayingSong(nextSong, startPositionMs: 0, forceRefresh: false)
            } else {
                teardownCurrentPlayer()
                currentSong = nextSong
                position = 0
                duration = 0
                isPlaying = false
                isLoading = false
            }
        }
        persistPlaybackState()
        return pruned.removedCount
    }

    // MARK: - 切歌、播放模式、倍速、音质与睡眠定时

    func next(userInitiated: Bool = true) {
        guard !queue.isEmpty else { return }
        if !userInitiated && playMode == .repeatOne, let song = currentSong {
            seek(to: 0)
            resume()
            return
        }
        let targetIdx: Int
        switch playMode {
        case .shuffle:
            if queue.count <= 1 {
                targetIdx = 0
            } else {
                var candidate = Int.random(in: 0..<queue.count)
                if candidate == currentIndex {
                    candidate = (currentIndex + 1) % queue.count
                }
                targetIdx = candidate
            }
        case .heart:
            if currentIndex + 1 < queue.count {
                targetIdx = currentIndex + 1
            } else {
                targetIdx = 0
            }
            if queue.count - currentIndex <= 3 {
                appendHeartRecommendationsIfNeeded()
            }
        case .order, .repeatOne:
            targetIdx = (currentIndex + 1) % queue.count
        }
        currentIndex = targetIdx
        startPlayingSong(queue[targetIdx], startPositionMs: 0, forceRefresh: false)
    }

    func previous() {
        guard !queue.isEmpty else { return }
        if position > 4.0 && queue.count > 1 {
            seek(to: 0)
            return
        }
        let targetIdx: Int
        if playMode == .shuffle && queue.count > 1 {
            var candidate = Int.random(in: 0..<queue.count)
            if candidate == currentIndex {
                candidate = (currentIndex - 1 + queue.count) % queue.count
            }
            targetIdx = candidate
        } else {
            targetIdx = (currentIndex - 1 + queue.count) % queue.count
        }
        currentIndex = targetIdx
        startPlayingSong(queue[targetIdx], startPositionMs: 0, forceRefresh: false)
    }

    func skipBy(seconds delta: Double) {
        let target = min(max(0, position + delta), max(0, duration))
        seek(to: target)
    }

    func cyclePlayMode() {
        setPlayMode(playMode.next)
    }

    func setPlayMode(_ mode: PlayModeKind) {
        playMode = mode
        if mode == .heart {
            appendHeartRecommendationsIfNeeded()
        }
        persistPlaybackState()
    }

    func setPlaybackSpeed(_ speed: Float) {
        let clamped = min(2.0, max(0.5, speed))
        playbackSpeed = clamped
        if isPlaying {
            player?.rate = clamped
        }
        updateNowPlayingPlaybackRate()
        persistPlaybackState()
    }

    func setQualityOverride(_ qualityId: String?) {
        qualityOverride = qualityId
        if let song = currentSong {
            let resumeMs = Int64(max(0, position) * 1000)
            startPlayingSong(song, startPositionMs: resumeMs, forceRefresh: true)
        }
    }

    func setSleepTimer(minutes: Int) {
        sleepTimerTask?.cancel()
        sleepTimerTask = nil
        guard minutes > 0 else {
            sleepTimerRemainingSec = 0
            return
        }
        sleepTimerRemainingSec = minutes * 60
        sleepTimerTask = Task { [weak self] in
            while let self, !Task.isCancelled, self.sleepTimerRemainingSec > 0 {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard !Task.isCancelled else { return }
                self.sleepTimerRemainingSec = max(0, self.sleepTimerRemainingSec - 1)
                if self.sleepTimerRemainingSec == 0 {
                    self.pause()
                    return
                }
            }
        }
    }

    func resume() {
        guard let player else {
            if let song = currentSong {
                startPlayingSong(song, startPositionMs: Int64(max(0, position) * 1000), forceRefresh: false)
            }
            return
        }
        try? AVAudioSession.sharedInstance().setActive(true)
        player.play()
        player.rate = playbackSpeed
        isPlaying = true
        updateNowPlayingPlaybackRate()
    }

    func pause() {
        player?.pause()
        isPlaying = false
        updateNowPlayingPlaybackRate()
        persistPlaybackState()
    }

    func toggle() { isPlaying ? pause() : resume() }

    func seek(to seconds: Double) {
        let clamped = max(0, seconds)
        player?.seek(to: CMTime(seconds: clamped, preferredTimescale: 600))
        position = clamped
        updateActiveLyricLine(forSeconds: clamped)
        updateNowPlayingPlaybackRate()
    }

    func stop() {
        playTask?.cancel()
        lyricTask?.cancel()
        teardownCurrentPlayer()
        isPlaying = false
        isLoading = false
        currentSong = nil
        currentStream = nil
        activeResolvedTrack = nil
        playbackSourceBadge = ""
        isPlayingOfflineLocal = false
        lyrics = nil
        activeLineIndex = -1
        position = 0
        duration = 0
        errorText = nil
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }

    // MARK: - 歌词偏移与换词

    func adjustLyricOffset(deltaMs: Int64) {
        guard let song = currentSong else { return }
        let next = min(15_000, max(-15_000, lyricOffsetMs + deltaMs))
        lyricOffsetMs = next
        try? core.setLyricOffsetMs(songKey: song.uniqueKey, offsetMs: next)
        updateActiveLyricLine(forSeconds: position)
    }

    func resetLyricOffset() {
        guard let song = currentSong else { return }
        lyricOffsetMs = 0
        try? core.setLyricOffsetMs(songKey: song.uniqueKey, offsetMs: 0)
        updateActiveLyricLine(forSeconds: position)
    }

    func applyLyricOverride(targetSong: SongDTO) {
        guard let song = currentSong else { return }
        try? core.setLyricOverride(songKey: song.uniqueKey, targetSong: targetSong)
        hasCustomLyricOverride = true
        loadTwoPhaseLyrics(for: song, localAudioPath: nil, localLyricPath: nil, extHint: song.ext)
    }

    func clearLyricOverride() {
        guard let song = currentSong else { return }
        try? core.clearLyricOverride(songKey: song.uniqueKey)
        hasCustomLyricOverride = false
        loadTwoPhaseLyrics(for: song, localAudioPath: nil, localLyricPath: nil, extHint: song.ext)
    }

    // MARK: - 内部播放主流程

    private func startPlayingSong(_ song: SongDTO, startPositionMs: Int64, forceRefresh: Bool) {
        playTask?.cancel()
        lyricTask?.cancel()
        teardownCurrentPlayer()

        isLoading = true
        errorText = nil
        currentSong = song
        currentStream = nil
        activeResolvedTrack = nil
        activeCandidateIndex = 0
        didForceRefreshCurrent = forceRefresh
        pendingSeekAfterReadySec = Double(max(0, startPositionMs)) / 1000.0
        playbackSourceBadge = ""
        isPlayingOfflineLocal = false
        lyrics = nil
        activeLineIndex = -1
        isTranslatingLyrics = false
        position = pendingSeekAfterReadySec
        duration = 0
        lastListenTickSecond = -1
        lastPersistPositionSecond = -1

        refreshLyricMeta(for: song)
        try? core.recordPlayed(song: song)
        onTrackRecorded?()
        persistPlaybackState()

        if playMode == .heart && queue.count - currentIndex <= 3 {
            appendHeartRecommendationsIfNeeded()
        }

        playTask = Task { [weak self] in
            guard let self else { return }
            await self.resolveAndStartPlayback(for: song, forceRefresh: forceRefresh)
        }
    }

    private func refreshLyricMeta(for song: SongDTO) {
        if let info = try? core.lyricOffsetInfo(songKey: song.uniqueKey) {
            lyricOffsetMs = info.offsetMs
            hasCustomLyricOverride = info.hasCustomOverride
        } else {
            lyricOffsetMs = 0
            hasCustomLyricOverride = false
        }
    }

    private func resolveAndStartPlayback(for song: SongDTO, forceRefresh: Bool) async {
        let settings = (try? core.settings()) ?? [:]
        let preferLocal = (settings["preferLocalDownloadedPlayback"] as? Bool) ?? true
        let autoSwitch = (settings["autoSwitchSource"] as? Bool) ?? true
        let maxCacheMb = (settings["audioCacheMaxMb"] as? Int) ?? 256
        let transport = NetworkMonitor.shared.transport
        let quality = qualityOverride
            ?? (try? core.effectivePlaybackQualityId(transport: transport))
            ?? ((settings["defaultQuality"] as? String) ?? "auto")
        activeCacheQualityId = quality
        activeMaxCacheMb = maxCacheMb

        // 1) 本地曲目或已下载离线文件优先（零流量秒播）
        if !forceRefresh && (song.isLocal || preferLocal) {
            if song.isLocal, !song.localFilePath.isEmpty, FileManager.default.fileExists(atPath: song.localFilePath) {
                guard !Task.isCancelled else { return }
                let localURL = URL(fileURLWithPath: song.localFilePath)
                let ext = localURL.pathExtension.isEmpty ? (song.ext.isEmpty ? "mp3" : song.ext) : localURL.pathExtension.lowercased()
                let siblingLrc = localURL.deletingPathExtension().appendingPathExtension("lrc").path
                let syntheticStream = StreamDTO(
                    url: localURL.absoluteString,
                    ext: ext,
                    bitrate: song.bitrate,
                    size: song.size,
                    encryptedMode: "",
                    decryptKey: "",
                    preview: false,
                    backupUrls: [],
                    headers: [:]
                )
                isPlayingOfflineLocal = true
                playbackSourceBadge = "本地音频 · \(ext.uppercased())"
                startLocalFile(url: localURL, stream: syntheticStream)
                loadTwoPhaseLyrics(
                    for: song,
                    localAudioPath: song.localFilePath,
                    localLyricPath: FileManager.default.fileExists(atPath: siblingLrc) ? siblingLrc : nil,
                    extHint: ext
                )
                return
            }

            if let offlineMatch = try? core.findOfflineMatch(song: song),
               !offlineMatch.path.isEmpty,
               FileManager.default.fileExists(atPath: offlineMatch.path) {
                guard !Task.isCancelled else { return }
                let localURL = URL(fileURLWithPath: offlineMatch.path)
                let syntheticStream = StreamDTO(
                    url: localURL.absoluteString,
                    ext: offlineMatch.ext,
                    bitrate: offlineMatch.bitrate,
                    size: offlineMatch.size,
                    encryptedMode: "",
                    decryptKey: "",
                    preview: false,
                    backupUrls: [],
                    headers: [:]
                )
                isPlayingOfflineLocal = true
                playbackSourceBadge = "本地离线 · \(offlineMatch.ext.uppercased())"
                startLocalFile(url: localURL, stream: syntheticStream)
                loadTwoPhaseLyrics(for: song, localAudioPath: offlineMatch.path, localLyricPath: offlineMatch.lyricPath, extHint: offlineMatch.ext)
                return
            }
        }

        // 2) 边听边存完整缓存命中
        if !forceRefresh,
           let cacheHit = AudioCacheStore.shared.findCompleteFile(
               songKey: song.uniqueKey,
               qualityId: quality,
               allowAnyQualityFallback: !NetworkMonitor.shared.isConnected
           ) {
            guard !Task.isCancelled else { return }
            let cachedStream = StreamDTO(
                url: cacheHit.url.absoluteString,
                ext: cacheHit.ext,
                bitrate: song.bitrate,
                size: cacheHit.sizeBytes,
                encryptedMode: "",
                decryptKey: "",
                preview: false,
                backupUrls: [],
                headers: [:]
            )
            isPlayingOfflineLocal = false
            playbackSourceBadge = "已缓存 · \(cacheHit.ext.uppercased())"
            startLocalFile(url: cacheHit.url, stream: cachedStream)
            loadTwoPhaseLyrics(for: song, localAudioPath: nil, localLyricPath: nil, extHint: cacheHit.ext)
            return
        }

        // 3) 在线解析流地址（并发加载两阶段双语歌词）
        loadTwoPhaseLyrics(for: song, localAudioPath: nil, localLyricPath: nil, extHint: song.ext)
        do {
            guard let resolved = try await core.resolveStream(
                song: song,
                qualityId: quality,
                allowCrossSource: autoSwitch,
                forceRefresh: forceRefresh
            ) else {
                guard !Task.isCancelled else { return }
                fail("没有拿到可播放的地址（可能需要先登录对应平台）")
                return
            }
            guard !Task.isCancelled else { return }

            if !forceRefresh,
               resolved.song.uniqueKey != song.uniqueKey,
               let crossHit = AudioCacheStore.shared.findCompleteFile(
                   songKey: resolved.song.uniqueKey,
                   qualityId: quality,
                   allowAnyQualityFallback: false
               ) {
                playbackSourceBadge = "已缓存 · \(crossHit.ext.uppercased())"
                startLocalFile(url: crossHit.url, stream: resolved.stream)
                return
            }

            // 4) 加密流（咪咕 Z3D / 汽水 CENC）：拉取解密后走本地播放
            if resolved.stream.isEncrypted {
                try await playEncryptedStream(resolved: resolved, originalSongKey: song.uniqueKey, qualityId: quality, maxCacheMb: maxCacheMb)
                return
            }

            // 5) 常规流 / HLS 流：启动第 0 个候选 CDN 节点
            activeResolvedTrack = resolved
            activeCandidateIndex = 0
            startCandidateStream(resolved: resolved, candidateIndex: 0, cacheSongKey: song.uniqueKey)
        } catch {
            guard !Task.isCancelled else { return }
            fail(error.localizedDescription)
        }
    }

    private func startCandidateStream(resolved: ResolvedTrackDTO, candidateIndex: Int, cacheSongKey: String) {
        let candidates = resolved.stream.candidateUrls
        guard candidateIndex >= 0, candidateIndex < candidates.count, let url = URL(string: candidates[candidateIndex]) else {
            fail("播放地址无效")
            return
        }
        activeCandidateIndex = candidateIndex

        let badge = core.formatQualityBadge(ext: resolved.stream.ext, bitrateKbps: resolved.stream.bitrate)
        let crossTag = (currentSong != nil && resolved.song.source != currentSong?.source)
            ? "跨源 \(resolved.song.source.uppercased()) · "
            : ""

        // TED 官方 HLS (.m3u8) 直接交由 AVPlayer 原生 HLS 引擎播放，不经 StreamResourceLoader 改写 scheme
        if url.absoluteString.lowercased().contains(".m3u8") || resolved.stream.isHls {
            playbackSourceBadge = "\(crossTag)HLS 官方直连"
            var options: [String: Any] = [:]
            if !resolved.stream.headers.isEmpty {
                options["AVURLAssetHTTPHeaderFieldsKey"] = resolved.stream.headers
            }
            let asset = AVURLAsset(url: url, options: options.isEmpty ? nil : options)
            let item = AVPlayerItem(asset: asset)
            attachAndPlay(item: item, stream: resolved.stream)
            return
        }

        let nodeTag = candidateIndex > 0 ? "备线\(candidateIndex + 1) · " : ""
        let qualityLabel = badge.isEmpty ? resolved.stream.ext.uppercased() : badge
        playbackSourceBadge = "\(crossTag)\(nodeTag)\(qualityLabel)"

        let streamLoader = StreamResourceLoader(
            songKey: cacheSongKey,
            qualityId: activeCacheQualityId,
            extHint: resolved.stream.ext,
            maxCacheMb: activeMaxCacheMb,
            headers: resolved.stream.headers
        )
        loader = streamLoader
        let asset = AVURLAsset(url: StreamResourceLoader.rewrite(url))
        asset.resourceLoader.setDelegate(streamLoader, queue: streamLoader.loaderQueue)
        let item = AVPlayerItem(asset: asset)
        attachAndPlay(item: item, stream: resolved.stream)
    }

    private func handlePlaybackFailure(errorDescription: String) {
        // 1) 优先尝试主备 CDN 列表中的下一个节点
        if let resolved = activeResolvedTrack, let song = currentSong {
            let candidates = resolved.stream.candidateUrls
            let nextIdx = activeCandidateIndex + 1
            if nextIdx < candidates.count {
                teardownCurrentPlayer()
                isLoading = true
                errorText = nil
                startCandidateStream(resolved: resolved, candidateIndex: nextIdx, cacheSongKey: song.uniqueKey)
                return
            }
        }
        // 2) 若所有节点均失败且尚未强制刷新过签名直链，自动强刷解析一次
        if !didForceRefreshCurrent, let song = currentSong, !song.isLocal {
            didForceRefreshCurrent = true
            let resumeMs = Int64(max(0, position) * 1000)
            startPlayingSong(song, startPositionMs: resumeMs, forceRefresh: true)
            return
        }
        fail(errorDescription)
    }

    private func playEncryptedStream(
        resolved: ResolvedTrackDTO,
        originalSongKey: String,
        qualityId: String,
        maxCacheMb: Int
    ) async throws {
        guard let remoteURL = URL(string: resolved.stream.url) else {
            fail("加密流地址无效")
            return
        }
        playbackSourceBadge = "解密缓冲中…"
        var req = URLRequest(url: remoteURL)
        for (k, v) in resolved.stream.headers {
            req.setValue(v, forHTTPHeaderField: k)
        }
        let cfg = URLSessionConfiguration.ephemeral
        let ephemeralSession = URLSession(configuration: cfg)
        defer { ephemeralSession.finishTasksAndInvalidate() }

        let (tempDownloadedURL, response) = try await ephemeralSession.download(for: req)
        if let http = response as? HTTPURLResponse, http.statusCode >= 400 {
            throw NSError(
                domain: "GoMusicEncryptedStream",
                code: http.statusCode,
                userInfo: [NSLocalizedDescriptionKey: "加密音频拉取失败 (HTTP \(http.statusCode))"]
            )
        }

        let fm = FileManager.default
        let stagingDir = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("GoMusicEncPlay", isDirectory: true)
        try? fm.createDirectory(at: stagingDir, withIntermediateDirectories: true)
        let rawTemp = stagingDir.appendingPathComponent("\(UUID().uuidString).enc")
        let decTemp = stagingDir.appendingPathComponent("\(UUID().uuidString).dec")
        defer {
            try? fm.removeItem(at: rawTemp)
            try? fm.removeItem(at: decTemp)
        }
        try? fm.removeItem(at: rawTemp)
        try fm.moveItem(at: tempDownloadedURL, to: rawTemp)

        let detectedExt = try await core.decryptAndTag(
            rawPath: rawTemp.path,
            finalPath: decTemp.path,
            stream: resolved.stream,
            song: resolved.song,
            lyrics: "",
            embedTags: false
        )
        guard !Task.isCancelled else { return }

        let cachedURL = AudioCacheStore.shared.storeCompleteFile(
            from: decTemp,
            songKey: originalSongKey,
            qualityId: qualityId,
            ext: detectedExt,
            maxCacheMb: maxCacheMb
        )
        let playURL: URL
        if let cachedURL {
            playURL = cachedURL
        } else {
            let fallbackURL = stagingDir.appendingPathComponent("playing_current.\(detectedExt)")
            try? fm.removeItem(at: fallbackURL)
            try fm.copyItem(at: decTemp, to: fallbackURL)
            playURL = fallbackURL
        }

        var updatedStream = resolved.stream
        updatedStream.ext = detectedExt
        playbackSourceBadge = "解密缓存 · \(detectedExt.uppercased())"
        startLocalFile(url: playURL, stream: updatedStream)
    }

    /// 两阶段渐进双语歌词加载（v1.8.3 / v1.8.4）：
    /// 阶段一秒出英文原文或官方双语 VTT 字幕；若仍缺中文译文，阶段二后台异步补齐不丢当前进度。
    private func loadTwoPhaseLyrics(for song: SongDTO, localAudioPath: String?, localLyricPath: String?, extHint: String) {
        lyricTask?.cancel()
        isTranslatingLyrics = false
        lyricTask = Task { [weak self] in
            guard let self else { return }
            var initial: LyricsDTO?
            if let audioPath = localAudioPath {
                if let localLoaded = try? self.core.localLyrics(
                    audioPath: audioPath,
                    lyricPath: localLyricPath ?? "",
                    extHint: extHint
                ), !localLoaded.isEmpty {
                    initial = localLoaded
                }
            }
            if initial == nil, NetworkMonitor.shared.isConnected {
                if let fastLoaded = try? await self.core.lyricsFast(song: song), !fastLoaded.isEmpty {
                    initial = fastLoaded
                }
            }
            guard !Task.isCancelled, let stage1 = initial else { return }
            self.lyrics = stage1
            self.updateActiveLyricLine(forSeconds: self.position)

            if stage1.needsTranslation && NetworkMonitor.shared.isConnected {
                self.isTranslatingLyrics = true
                defer { self.isTranslatingLyrics = false }
                if let translated = try? await self.core.translateLyrics(stage1, cacheId: song.uniqueKey),
                   !Task.isCancelled,
                   !translated.isEmpty {
                    self.lyrics = translated
                    self.updateActiveLyricLine(forSeconds: self.position)
                }
            }
        }
    }

    private func appendHeartRecommendationsIfNeeded() {
        guard heartTask == nil, let seed = currentSong else { return }
        let excluded = queue
        heartTask = Task { [weak self] in
            guard let self else { return }
            defer { self.heartTask = nil }
            guard let recs = try? await self.core.heartSongs(seed: seed, excluded: excluded, limit: 15),
                  !recs.isEmpty else { return }
            let existing = Set(self.queue.map(\.uniqueKey))
            let fresh = recs.filter { !existing.contains($0.uniqueKey) }
            if !fresh.isEmpty {
                self.queue.append(contentsOf: fresh)
                self.persistPlaybackState()
            }
        }
    }

    private func startLocalFile(url: URL, stream: StreamDTO) {
        let item = AVPlayerItem(url: url)
        attachAndPlay(item: item, stream: stream)
    }

    private func attachAndPlay(item: AVPlayerItem, stream: StreamDTO) {
        let newPlayer = AVPlayer(playerItem: item)
        newPlayer.actionAtItemEnd = .pause
        player = newPlayer
        currentStream = stream

        statusObservation = item.observe(\.status, options: [.new]) { [weak self] observedItem, _ in
            Task { @MainActor in
                guard let self else { return }
                switch observedItem.status {
                case .readyToPlay:
                    self.isLoading = false
                    let dur = observedItem.duration.seconds
                    if dur.isFinite, dur > 0 {
                        self.duration = dur
                    } else if let songDur = self.currentSong?.duration, songDur > 0 {
                        self.duration = Double(songDur >= 10_000 ? songDur / 1000 : songDur)
                    }
                    if self.pendingSeekAfterReadySec > 1.0 {
                        let target = min(self.pendingSeekAfterReadySec, max(0, self.duration - 1))
                        self.pendingSeekAfterReadySec = 0
                        newPlayer.seek(to: CMTime(seconds: target, preferredTimescale: 600))
                        self.position = target
                    } else {
                        self.pendingSeekAfterReadySec = 0
                    }
                    self.beginTimeObserver()
                    newPlayer.play()
                    newPlayer.rate = self.playbackSpeed
                    self.isPlaying = true
                    self.updateNowPlaying()
                case .failed:
                    let msg = observedItem.error?.localizedDescription ?? "播放失败"
                    self.handlePlaybackFailure(errorDescription: msg)
                default:
                    break
                }
            }
        }

        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                self.handleTrackEnded()
            }
        }
    }

    private func handleTrackEnded() {
        if queue.count <= 1 && playMode != .repeatOne && playMode != .heart {
            isPlaying = false
            position = duration
            updateNowPlayingPlaybackRate()
            return
        }
        next(userInitiated: false)
    }

    private func teardownCurrentPlayer() {
        statusObservation?.invalidate()
        statusObservation = nil
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
            self.endObserver = nil
        }
        if let player, let timeObserver {
            player.removeTimeObserver(timeObserver)
        }
        timeObserver = nil
        player?.pause()
        player = nil
        loader?.invalidate()
        loader = nil
    }

    private func beginTimeObserver() {
        guard let player else { return }
        if let timeObserver { player.removeTimeObserver(timeObserver) }
        timeObserver = player.addPeriodicTimeObserver(
            forInterval: CMTime(seconds: 0.2, preferredTimescale: 600),
            queue: .main
        ) { [weak self] time in
            let seconds = time.seconds.isFinite ? time.seconds : 0
            Task { @MainActor in
                guard let self else { return }
                self.position = seconds
                if self.duration <= 0,
                   let itemDur = self.player?.currentItem?.duration.seconds,
                   itemDur.isFinite, itemDur > 0 {
                    self.duration = itemDur
                }
                self.updateActiveLyricLine(forSeconds: seconds)
                self.tickListenSeconds(seconds: seconds)
                self.tickPersistPosition(seconds: seconds)
            }
        }
    }

    private func updateActiveLyricLine(forSeconds seconds: Double) {
        guard let lyrics else { return }
        let adjustedMs = Int64(seconds * 1000) + lyricOffsetMs
        activeLineIndex = lyrics.activeLineIndex(at: adjustedMs)
    }

    private func tickListenSeconds(seconds: Double) {
        guard let song = currentSong else { return }
        let bucket = Int(seconds / 30)
        guard bucket > 0, bucket != lastListenTickSecond else { return }
        lastListenTickSecond = bucket
        try? core.addLocalListenSeconds(30, sourceId: song.source)
    }

    private func tickPersistPosition(seconds: Double) {
        guard let song = currentSong else { return }
        let bucket = Int(seconds / 10)
        guard bucket > 0, bucket != lastPersistPositionSecond else { return }
        lastPersistPositionSecond = bucket
        try? core.savePlaybackPosition(songKey: song.uniqueKey, positionMs: Int64(seconds * 1000))
    }

    private func persistPlaybackState() {
        try? core.savePlaybackState(
            queue: queue,
            currentIndex: currentIndex,
            positionMs: Int64(max(0, position) * 1000),
            playMode: playMode.rawValue,
            playbackSpeed: Double(playbackSpeed)
        )
    }

    private func fail(_ message: String) {
        isLoading = false
        isPlaying = false
        errorText = message
    }

    // MARK: - 系统音频会话与锁屏控制

    private func configureSession() {
        do {
            try AVAudioSession.sharedInstance().setCategory(.playback, mode: .default, options: [.allowAirPlay, .allowBluetoothA2DP])
            try AVAudioSession.sharedInstance().setActive(true)
        } catch {
            errorText = "音频会话初始化失败：\(error.localizedDescription)"
        }
    }

    private func configureAudioSessionNotifications() {
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] note in
            guard let rawType = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: rawType) else { return }
            let rawOptions = (note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt) ?? 0
            let shouldResume = AVAudioSession.InterruptionOptions(rawValue: rawOptions).contains(.shouldResume)
            Task { @MainActor in
                guard let self else { return }
                switch type {
                case .began:
                    self.pause()
                case .ended:
                    if shouldResume { self.resume() }
                @unknown default:
                    break
                }
            }
        }

        NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] note in
            guard let rawReason = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  let reason = AVAudioSession.RouteChangeReason(rawValue: rawReason),
                  reason == .oldDeviceUnavailable else { return }
            Task { @MainActor in
                self?.pause()
            }
        }
    }

    private func configureRemoteCommands() {
        let center = MPRemoteCommandCenter.shared()
        center.playCommand.addTarget { [weak self] _ in
            Task { @MainActor in self?.resume() }
            return .success
        }
        center.pauseCommand.addTarget { [weak self] _ in
            Task { @MainActor in self?.pause() }
            return .success
        }
        center.togglePlayPauseCommand.addTarget { [weak self] _ in
            Task { @MainActor in self?.toggle() }
            return .success
        }
        center.nextTrackCommand.addTarget { [weak self] _ in
            Task { @MainActor in self?.next(userInitiated: true) }
            return .success
        }
        center.previousTrackCommand.addTarget { [weak self] _ in
            Task { @MainActor in self?.previous() }
            return .success
        }
        center.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let event = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            Task { @MainActor in self?.seek(to: event.positionTime) }
            return .success
        }
    }

    private func updateNowPlaying() {
        guard let song = currentSong else { return }
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: song.name,
            MPMediaItemPropertyArtist: song.artist,
            MPMediaItemPropertyAlbumTitle: song.album,
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? Double(playbackSpeed) : 0.0,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: position,
        ]
        if duration > 0 { info[MPMediaItemPropertyPlaybackDuration] = duration }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info

        if !song.cover.isEmpty, let url = URL(string: song.cover) {
            Task {
                if let (data, _) = try? await URLSession.shared.data(from: url),
                   let image = UIImage(data: data) {
                    let artwork = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
                    var updated = MPNowPlayingInfoCenter.default().nowPlayingInfo ?? [:]
                    updated[MPMediaItemPropertyArtwork] = artwork
                    MPNowPlayingInfoCenter.default().nowPlayingInfo = updated
                }
            }
        }
    }

    private func updateNowPlayingPlaybackRate() {
        var info = MPNowPlayingInfoCenter.default().nowPlayingInfo ?? [:]
        info[MPNowPlayingInfoPropertyPlaybackRate] = isPlaying ? Double(playbackSpeed) : 0.0
        info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = position
        if duration > 0 { info[MPMediaItemPropertyPlaybackDuration] = duration }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }
}
