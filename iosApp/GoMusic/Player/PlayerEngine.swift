import AVFoundation
import Foundation
import MediaPlayer
import UIKit
import UniformTypeIdentifiers
@preconcurrency import GoMusicCore

/// 用自定义 scheme 拦截 AVPlayer 请求：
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

        // 1) 若磁盘已有元数据，先行回填 ContentInformation
        let existingMeta = AudioCacheStore.shared.cachedMeta(keyHash: cacheKeyHash)
        if let info = loadingRequest.contentInformationRequest,
           let meta = existingMeta,
           meta.totalLength > 0 {
            info.contentType = Self.resolveAppleUTI(extHint: meta.ext.isEmpty ? extHint : meta.ext, mimeType: meta.mimeType)
            info.contentLength = meta.totalLength
            info.isByteRangeAccessSupported = true
        }

        // 2) 先从磁盘缓存直接喂入已命中的连续前缀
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

        // 检查是否已经完全由本地磁盘满足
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

        // 3) 剩余未命中区间走网络流式拉取，并边播边写入 AudioCacheStore
        var request = URLRequest(url: realURL)
        request.httpMethod = "GET"
        for (key, value) in headers {
            request.setValue(value, forHTTPHeaderField: key)
        }
        if let end = requestedEnd, loadingRequest.contentInformationRequest == nil {
            request.setValue("bytes=\(cursor)-\(end - 1)", forHTTPHeaderField: "Range")
        } else {
            // 带 contentInformationRequest 或 requestsToEnd 时请求到文件末尾，便于拿 Content-Range 总长度并顺畅续播缓存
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

        // 解析真实总长度与服务端实际起始偏移（兼容部分忽略 Range 返回 200 的源）
        var totalLength: Int64 = 0
        if http.statusCode == 206 {
            if let contentRange = http.value(forHTTPHeaderField: "Content-Range") ?? http.value(forHTTPHeaderField: "content-range"),
               let slashPart = contentRange.split(separator: "/").last,
               let parsedTotal = Int64(slashPart.trimmingCharacters(in: .whitespaces)) {
                totalLength = parsedTotal
            }
            active.currentReceiveOffset = active.networkStartOffset
        } else {
            // 200 OK：从 0 字节开始返回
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

        // 1) 落盘到边听边存缓存
        AudioCacheStore.shared.writeChunk(
            keyHash: cacheKeyHash,
            offset: chunkStart,
            data: data,
            maxCacheMb: maxCacheMb
        )

        // 2) 回填给 AVPlayer 当前请求的区间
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

        // 若该请求是固定长度探针且已喂满，提前结束避免阻塞 AVPlayer 首帧解码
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

/// 播放内核：本地已下载优先 → 边听边存完整缓存命中 → 在线解析（加密流自动解密入缓存 / 普通流边播边存） → 锁屏与歌词同步。
@MainActor
final class PlayerEngine: NSObject, ObservableObject {
    @Published private(set) var currentSong: SongDTO?
    @Published private(set) var currentStream: StreamDTO?
    @Published private(set) var playbackSourceBadge: String = ""
    @Published private(set) var isPlayingOfflineLocal = false
    @Published private(set) var isPlaying = false
    @Published private(set) var isLoading = false
    @Published private(set) var position: Double = 0
    @Published private(set) var duration: Double = 0
    @Published private(set) var lyrics: LyricsDTO?
    @Published private(set) var activeLineIndex: Int = -1
    @Published private(set) var errorText: String?

    private let core = MusicCore.shared
    private var player: AVPlayer?
    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var loader: StreamResourceLoader?
    private var statusObservation: NSKeyValueObservation?
    private var playTask: Task<Void, Never>?
    private var lyricTask: Task<Void, Never>?
    private var lastListenTickSecond: Int = -1

    var hasTrack: Bool { currentSong != nil }

    var activeLineText: String? {
        guard let lyrics, activeLineIndex >= 0, activeLineIndex < lyrics.lines.count else { return nil }
        let line = lyrics.lines[activeLineIndex]
        return line.translation.isEmpty ? line.text : "\(line.text)\n\(line.translation)"
    }

    override init() {
        super.init()
        configureSession()
        configureRemoteCommands()
        configureAudioSessionNotifications()
    }

    // MARK: - 对外

    func play(song: SongDTO) {
        if currentSong?.uniqueKey == song.uniqueKey, player != nil, errorText == nil {
            resume()
            return
        }

        playTask?.cancel()
        lyricTask?.cancel()
        teardownCurrentPlayer()

        isLoading = true
        errorText = nil
        currentSong = song
        currentStream = nil
        playbackSourceBadge = ""
        isPlayingOfflineLocal = false
        lyrics = nil
        activeLineIndex = -1
        position = 0
        duration = 0
        lastListenTickSecond = -1

        playTask = Task { [weak self] in
            guard let self else { return }
            await self.resolveAndStartPlayback(for: song)
        }
    }

    func resume() {
        guard let player else { return }
        try? AVAudioSession.sharedInstance().setActive(true)
        player.play()
        isPlaying = true
        updateNowPlayingPlaybackRate()
    }

    func pause() {
        player?.pause()
        isPlaying = false
        updateNowPlayingPlaybackRate()
    }

    func toggle() { isPlaying ? pause() : resume() }

    func seek(to seconds: Double) {
        player?.seek(to: CMTime(seconds: seconds, preferredTimescale: 600))
        position = seconds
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
        playbackSourceBadge = ""
        isPlayingOfflineLocal = false
        lyrics = nil
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }

    // MARK: - 解析与播放主流程

    private func resolveAndStartPlayback(for song: SongDTO) async {
        let settings = (try? core.settings()) ?? [:]
        let preferLocal = (settings["preferLocalDownloadedPlayback"] as? Bool) ?? true
        let autoSwitch = (settings["autoSwitchSource"] as? Bool) ?? true
        let maxCacheMb = (settings["audioCacheMaxMb"] as? Int) ?? 256
        let transport = NetworkMonitor.shared.transport
        let quality = (try? core.effectivePlaybackQualityId(transport: transport))
            ?? ((settings["defaultQuality"] as? String) ?? "auto")

        // 1) 本地曲目或已下载离线文件优先（零流量秒播）
        if song.isLocal || preferLocal {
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
                    headers: [:]
                )
                isPlayingOfflineLocal = true
                playbackSourceBadge = "本地离线 · \(offlineMatch.ext.uppercased())"
                startLocalFile(url: localURL, stream: syntheticStream)
                loadLyrics(for: song, localAudioPath: offlineMatch.path, localLyricPath: offlineMatch.lyricPath, extHint: offlineMatch.ext)
                return
            }
        }

        // 2) 边听边存完整缓存命中（免解析、免流量秒播）
        if let cacheHit = AudioCacheStore.shared.findCompleteFile(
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
                headers: [:]
            )
            isPlayingOfflineLocal = false
            playbackSourceBadge = "已缓存 · \(cacheHit.ext.uppercased())"
            startLocalFile(url: cacheHit.url, stream: cachedStream)
            loadLyrics(for: song, localAudioPath: nil, localLyricPath: nil, extHint: cacheHit.ext)
            return
        }

        // 3) 在线解析流地址
        loadLyrics(for: song, localAudioPath: nil, localLyricPath: nil, extHint: song.ext)
        do {
            guard let resolved = try await core.resolveStream(
                song: song,
                qualityId: quality,
                allowCrossSource: autoSwitch,
                forceRefresh: false
            ) else {
                guard !Task.isCancelled else { return }
                fail("没有拿到可播放的地址（可能需要先登录对应平台）")
                return
            }
            guard !Task.isCancelled else { return }

            // 跨源兜底解析后若目标源歌曲已有完整缓存，同样直接命中
            if resolved.song.uniqueKey != song.uniqueKey,
               let crossHit = AudioCacheStore.shared.findCompleteFile(
                   songKey: resolved.song.uniqueKey,
                   qualityId: quality,
                   allowAnyQualityFallback: false
               ) {
                playbackSourceBadge = "已缓存 · \(crossHit.ext.uppercased())"
                startLocalFile(url: crossHit.url, stream: resolved.stream)
                return
            }

            // 4) 加密流（咪咕 Z3D / 汽水 CENC）：先拉取并调用核心解密入缓存池，再走本地播放
            if resolved.stream.isEncrypted {
                try await playEncryptedStream(resolved: resolved, originalSongKey: song.uniqueKey, qualityId: quality, maxCacheMb: maxCacheMb)
                return
            }

            // 5) 常规 HTTP/HTTPS 流：挂 StreamResourceLoader 边播边存
            playbackSourceBadge = "边听边存 · \(resolved.stream.ext.uppercased())"
            startStreamingWithCache(
                resolved: resolved,
                cacheSongKey: song.uniqueKey,
                qualityId: quality,
                maxCacheMb: maxCacheMb
            )
        } catch {
            guard !Task.isCancelled else { return }
            fail(error.localizedDescription)
        }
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
            // 若入缓存失败，保留临时解密文件直接播放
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

    private func loadLyrics(for song: SongDTO, localAudioPath: String?, localLyricPath: String?, extHint: String) {
        lyricTask?.cancel()
        lyricTask = Task { [weak self] in
            guard let self else { return }
            if let audioPath = localAudioPath {
                if let localLoaded = try? self.core.localLyrics(
                    audioPath: audioPath,
                    lyricPath: localLyricPath ?? "",
                    extHint: extHint
                ), !localLoaded.isEmpty {
                    guard !Task.isCancelled else { return }
                    self.lyrics = localLoaded
                    return
                }
            }
            guard NetworkMonitor.shared.isConnected else { return }
            if let onlineLoaded = try? await self.core.lyrics(song: song), !onlineLoaded.isEmpty {
                guard !Task.isCancelled else { return }
                self.lyrics = onlineLoaded
            }
        }
    }

    private func startLocalFile(url: URL, stream: StreamDTO) {
        let item = AVPlayerItem(url: url)
        attachAndPlay(item: item, stream: stream)
    }

    private func startStreamingWithCache(
        resolved: ResolvedTrackDTO,
        cacheSongKey: String,
        qualityId: String,
        maxCacheMb: Int
    ) {
        guard let url = URL(string: resolved.stream.url) else {
            fail("播放地址无效")
            return
        }
        let streamLoader = StreamResourceLoader(
            songKey: cacheSongKey,
            qualityId: qualityId,
            extHint: resolved.stream.ext,
            maxCacheMb: maxCacheMb,
            headers: resolved.stream.headers
        )
        loader = streamLoader
        let asset = AVURLAsset(url: StreamResourceLoader.rewrite(url))
        asset.resourceLoader.setDelegate(streamLoader, queue: streamLoader.loaderQueue)
        let item = AVPlayerItem(asset: asset)
        attachAndPlay(item: item, stream: resolved.stream)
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
                    self.beginTimeObserver()
                    newPlayer.play()
                    self.isPlaying = true
                    self.updateNowPlaying()
                case .failed:
                    self.fail(observedItem.error?.localizedDescription ?? "播放失败")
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
                self.isPlaying = false
                self.position = self.duration
                self.updateNowPlayingPlaybackRate()
            }
        }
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
                if let lyrics = self.lyrics {
                    self.activeLineIndex = lyrics.activeLineIndex(at: Int64(seconds * 1000))
                }
                self.tickListenSeconds(seconds: seconds)
            }
        }
    }

    /// 每满整 30 秒往核心记一次本地听歌时长（核心内部会按 sourceId 归档）
    private func tickListenSeconds(seconds: Double) {
        guard let song = currentSong else { return }
        let bucket = Int(seconds / 30)
        guard bucket > 0, bucket != lastListenTickSecond else { return }
        lastListenTickSecond = bucket
        try? core.addLocalListenSeconds(30, sourceId: song.source)
    }

    private func fail(_ message: String) {
        isLoading = false
        isPlaying = false
        errorText = message
    }

    // MARK: - 系统音频会话与锁屏控制

    private func configureSession() {
        do {
            try AVAudioSession.sharedInstance().setCategory(.playback, mode: .default, options: [.allowAirPlay, .allowBluetooth])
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
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? 1.0 : 0.0,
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
        info[MPNowPlayingInfoPropertyPlaybackRate] = isPlaying ? 1.0 : 0.0
        info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = position
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }
}
