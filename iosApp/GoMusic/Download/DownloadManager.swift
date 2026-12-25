import Foundation
import UIKit

/// iOS 后台下载队列管理器（对齐安卓 v1.8.7 / v1.8.8）：
/// - 使用 `URLSessionConfiguration.background` 托管系统级后台下载，锁屏/切后台不断流；
/// - 音质保护（v1.8.7）：默认拦截试听片段下载（除非开启 `allowPreviewDownload`），
///   校验异常小包/假无损（`isSuspiciouslySmallFile`），主备 CDN (`backupUrls`) 自动切换重试，
///   落盘记录真实 `resolvedBitrate` / `resolvedSource` / `qualityBadge`；
/// - 自动复用「边听边存」完整缓存（已听完的歌点下载直接秒拷打标，零重复流量）；
/// - 落盘后调用共享核心 `finalizeDownload` 完成咪咕 Z3D / 汽水 CENC 解密、真实格式嗅探、
///   ID3/FLAC/M4A 封面与双语歌词打标及外置 `.lrc` 导出，并自动刷新 `LocalAudioStore`。
@MainActor
final class DownloadManager: NSObject, ObservableObject {
    static let shared = DownloadManager()
    nonisolated static let backgroundSessionIdentifier = "com.gomusic.ios.bgdownload"

    @Published private(set) var tasks: [DownloadTaskDTO] = []

    private let core = MusicCore.shared
    private let stagingDirectory: URL
    private var backgroundSession: URLSession!
    private var activeURLTasks: [String: URLSessionDownloadTask] = [:]
    private var resolvingTasks: [String: Task<Void, Never>] = [:]
    private var retriedExpiredResumeIds: Set<String> = []
    private var candidateUrlIndexByTask: [String: Int] = [:]
    private var backgroundCompletionHandlers: [String: () -> Void] = [:]
    private var lastProgressPersistTime: [String: TimeInterval] = [:]
    private var didBootstrap = false

    var activeCount: Int {
        tasks.filter(\.isActive).count
    }

    private override init() {
        let fm = FileManager.default
        let caches = fm.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        var dir = caches.appendingPathComponent("GoMusicDownloadStaging", isDirectory: true)
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        var rv = URLResourceValues()
        rv.isExcludedFromBackup = true
        try? dir.setResourceValues(rv)
        stagingDirectory = dir

        super.init()

        let cfg = URLSessionConfiguration.background(withIdentifier: Self.backgroundSessionIdentifier)
        cfg.isDiscretionary = false
        cfg.sessionSendsLaunchEvents = true
        cfg.timeoutIntervalForRequest = 60
        cfg.timeoutIntervalForResource = 60 * 60 * 4
        backgroundSession = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)

        NotificationCenter.default.addObserver(
            forName: NetworkMonitor.transportDidChangeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                self?.handleNetworkTransportChange()
            }
        }
    }

    // MARK: - 启动与后台唤醒接管

    func bootstrapIfNeeded() {
        guard !didBootstrap else { return }
        didBootstrap = true

        let loaded = (try? core.downloadHistory()) ?? []
        tasks = loaded.map { rebaseSandboxPathsIfNeeded($0) }
        persistHistory()

        backgroundSession.getAllTasks { [weak self] urlTasks in
            Task { @MainActor in
                guard let self else { return }
                var changed = false
                for rawTask in urlTasks {
                    guard let dlTask = rawTask as? URLSessionDownloadTask,
                          let taskId = dlTask.taskDescription,
                          !taskId.isEmpty else { continue }
                    if dlTask.state == .running || dlTask.state == .suspended {
                        self.activeURLTasks[taskId] = dlTask
                        if let idx = self.tasks.firstIndex(where: { $0.id == taskId }),
                           !self.tasks[idx].isPlayable {
                            self.tasks[idx].status = DownloadStatusKind.downloading.rawValue
                            self.tasks[idx].message = "后台继续下载中…"
                            changed = true
                        }
                        if dlTask.state == .suspended {
                            dlTask.resume()
                        }
                    }
                }
                if changed { self.persistHistory() }
                self.pumpQueue()
            }
        }
    }

    nonisolated func registerBackgroundCompletionHandler(_ handler: @escaping () -> Void, for identifier: String) {
        Task { @MainActor in
            self.bootstrapIfNeeded()
            self.backgroundCompletionHandlers[identifier] = handler
        }
    }

    // MARK: - 对外操作

    @discardableResult
    func enqueue(song: SongDTO, qualityId: String? = nil) -> String {
        bootstrapIfNeeded()

        if let existingActive = tasks.first(where: { $0.song.uniqueKey == song.uniqueKey && $0.isActive }) {
            return "\(song.name) 已在下载队列中（\(existingActive.statusLabel)）"
        }

        let settings = (try? core.settings()) ?? [:]
        let requestedQuality = qualityId ?? ((settings["defaultQuality"] as? String) ?? "auto")
        let skipExisting = (settings["skipExistingFiles"] as? Bool) ?? true

        if skipExisting,
           let match = try? core.findOfflineMatch(song: song),
           !match.path.isEmpty,
           FileManager.default.fileExists(atPath: match.path) {
            let nowMs = Self.nowMs()
            let fileURL = URL(fileURLWithPath: match.path)
            let badge = core.formatQualityBadge(ext: match.ext, bitrateKbps: match.bitrate)
            let skippedTask = DownloadTaskDTO(
                id: "dl_\(nowMs)_\(UUID().uuidString.prefix(6))",
                song: song,
                requestedQuality: requestedQuality,
                status: DownloadStatusKind.skipped.rawValue,
                progress: 1.0,
                bytesDownloaded: match.size,
                totalBytes: match.size,
                savedPath: match.path,
                savedUri: fileURL.absoluteString,
                lyricPath: match.lyricPath,
                ext: match.ext,
                resolvedBitrate: match.bitrate,
                resolvedSource: song.source,
                qualityBadge: badge,
                message: "本地已存在，可直接离线播放",
                warning: "",
                createdAt: nowMs
            )
            tasks.removeAll { $0.song.uniqueKey == song.uniqueKey && !$0.isActive }
            tasks.insert(skippedTask, at: 0)
            persistHistory()
            return "\(song.name) 本地已存在，已跳过重复下载"
        }

        if let oldIdx = tasks.firstIndex(where: { $0.song.uniqueKey == song.uniqueKey && !$0.isPlayable }) {
            let oldId = tasks[oldIdx].id
            cleanupStagingFiles(for: oldId, keepResumeData: false)
            tasks.remove(at: oldIdx)
        }

        let nowMs = Self.nowMs()
        let newTask = DownloadTaskDTO(
            id: "dl_\(nowMs)_\(UUID().uuidString.prefix(6))",
            song: song,
            requestedQuality: requestedQuality,
            status: DownloadStatusKind.queued.rawValue,
            progress: 0.0,
            bytesDownloaded: 0,
            totalBytes: 0,
            savedPath: "",
            savedUri: "",
            lyricPath: "",
            ext: song.ext,
            resolvedBitrate: song.bitrate,
            resolvedSource: song.source,
            qualityBadge: "",
            message: "等待开始",
            warning: "",
            createdAt: nowMs
        )
        tasks.insert(newTask, at: 0)
        persistHistory()
        pumpQueue()
        return "已加入下载队列：\(song.name)"
    }

    func enqueueBatch(songs: [SongDTO], qualityId: String? = nil) -> Int {
        var added = 0
        for song in songs where !song.isLocal {
            let alreadyActive = tasks.contains { $0.song.uniqueKey == song.uniqueKey && $0.isActive }
            if !alreadyActive {
                enqueue(song: song, qualityId: qualityId)
                added += 1
            }
        }
        return added
    }

    func pause(taskId: String) {
        resolvingTasks[taskId]?.cancel()
        resolvingTasks.removeValue(forKey: taskId)

        if let urlTask = activeURLTasks.removeValue(forKey: taskId) {
            urlTask.cancel { [weak self] resumeData in
                Task { @MainActor in
                    guard let self else { return }
                    if let resumeData, !resumeData.isEmpty {
                        self.saveResumeData(resumeData, for: taskId)
                    }
                    self.updateTask(id: taskId) { item in
                        item.status = DownloadStatusKind.cancelled.rawValue
                        item.message = (resumeData?.isEmpty == false) ? "已暂停（支持断点续传）" : "已暂停"
                    }
                    self.pumpQueue()
                }
            }
        } else {
            updateTask(id: taskId) { item in
                item.status = DownloadStatusKind.cancelled.rawValue
                item.message = self.hasResumeData(for: taskId) ? "已暂停（支持断点续传）" : "已取消"
            }
            pumpQueue()
        }
    }

    func resumeOrRetry(taskId: String) {
        guard let idx = tasks.firstIndex(where: { $0.id == taskId }) else { return }
        guard !tasks[idx].isActive else { return }
        retriedExpiredResumeIds.remove(taskId)
        candidateUrlIndexByTask.removeValue(forKey: taskId)
        tasks[idx].status = DownloadStatusKind.queued.rawValue
        tasks[idx].warning = ""
        tasks[idx].message = hasResumeData(for: taskId) ? "准备断点续传…" : "重新排队中…"
        persistHistory()
        pumpQueue()
    }

    func retryAllFailed() {
        var touched = false
        for idx in tasks.indices {
            let kind = tasks[idx].statusKind
            if kind == .failed || kind == .cancelled {
                retriedExpiredResumeIds.remove(tasks[idx].id)
                candidateUrlIndexByTask.removeValue(forKey: tasks[idx].id)
                tasks[idx].status = DownloadStatusKind.queued.rawValue
                tasks[idx].warning = ""
                tasks[idx].message = hasResumeData(for: tasks[idx].id) ? "准备断点续传…" : "重新排队中…"
                touched = true
            }
        }
        if touched {
            persistHistory()
            pumpQueue()
        }
    }

    func removeTask(taskId: String, deleteLocalFile: Bool = false) {
        resolvingTasks[taskId]?.cancel()
        resolvingTasks.removeValue(forKey: taskId)
        if let urlTask = activeURLTasks.removeValue(forKey: taskId) {
            urlTask.cancel()
        }
        if let task = tasks.first(where: { $0.id == taskId }), deleteLocalFile {
            if !task.savedPath.isEmpty {
                try? FileManager.default.removeItem(atPath: task.savedPath)
            }
            if !task.lyricPath.isEmpty {
                try? FileManager.default.removeItem(atPath: task.lyricPath)
            }
            LocalAudioStore.shared.refresh()
        }
        cleanupStagingFiles(for: taskId, keepResumeData: false)
        candidateUrlIndexByTask.removeValue(forKey: taskId)
        tasks.removeAll { $0.id == taskId }
        persistHistory()
        pumpQueue()
    }

    /// 本地音频在「本地音频」标签被物理删除后，联动清理已完成的下载任务记录。
    func purgeDeletedFiles(paths: Set<String>, keys: Set<String>) {
        guard !paths.isEmpty || !keys.isEmpty else { return }
        let before = tasks.count
        tasks.removeAll { task in
            guard !task.isActive else { return false }
            if !task.savedPath.isEmpty && paths.contains(task.savedPath) { return true }
            if task.isPlayable && keys.contains(task.song.uniqueKey) { return true }
            return false
        }
        if tasks.count != before {
            persistHistory()
        }
    }

    func clearFinishedRecordOnly() {
        let finishedIds = tasks.filter { !$0.isActive }.map(\.id)
        for id in finishedIds {
            cleanupStagingFiles(for: id, keepResumeData: false)
            candidateUrlIndexByTask.removeValue(forKey: id)
        }
        tasks.removeAll { !$0.isActive }
        persistHistory()
    }

    func hasResumeData(for taskId: String) -> Bool {
        FileManager.default.fileExists(atPath: resumeFileURL(for: taskId).path)
    }

    // MARK: - 调度器

    private func handleNetworkTransportChange() {
        let settings = (try? core.settings()) ?? [:]
        let wifiOnly = (settings["wifiOnlyDownload"] as? Bool) ?? false
        if wifiOnly && NetworkMonitor.shared.isCellular {
            let runningIds = Array(activeURLTasks.keys)
            for taskId in runningIds {
                if let urlTask = activeURLTasks.removeValue(forKey: taskId) {
                    urlTask.cancel { [weak self] resumeData in
                        Task { @MainActor in
                            guard let self else { return }
                            if let resumeData, !resumeData.isEmpty {
                                self.saveResumeData(resumeData, for: taskId)
                            }
                            self.updateTask(id: taskId) { item in
                                item.status = DownloadStatusKind.queued.rawValue
                                item.message = "仅 Wi-Fi 下载已开启，等待连接 Wi-Fi 自动继续"
                            }
                        }
                    }
                }
            }
        } else if NetworkMonitor.shared.isConnected {
            pumpQueue()
        }
    }

    private func pumpQueue() {
        let settings = (try? core.settings()) ?? [:]
        let maxConcurrent = min(5, max(1, (settings["maxConcurrentDownloads"] as? Int) ?? 3))
        let wifiOnly = (settings["wifiOnlyDownload"] as? Bool) ?? false

        if wifiOnly && NetworkMonitor.shared.isCellular {
            var changed = false
            for idx in tasks.indices where tasks[idx].statusKind == .queued {
                if tasks[idx].message != "等待连接 Wi-Fi 自动继续" {
                    tasks[idx].message = "等待连接 Wi-Fi 自动继续"
                    changed = true
                }
            }
            if changed { persistHistory() }
            return
        }

        let currentRunning = activeURLTasks.count + resolvingTasks.count
        guard currentRunning < maxConcurrent else { return }

        let availableSlots = maxConcurrent - currentRunning
        let queuedIds = tasks
            .filter { $0.statusKind == .queued }
            .sorted { $0.createdAt < $1.createdAt }
            .prefix(availableSlots)
            .map(\.id)

        for taskId in queuedIds {
            startQueuedTask(taskId: taskId, settings: settings)
        }
    }

    private func startQueuedTask(taskId: String, settings: [String: Any]) {
        guard let idx = tasks.firstIndex(where: { $0.id == taskId }) else { return }
        let taskSnapshot = tasks[idx]

        // 1) 优先检查「边听边存」是否已缓存该曲目完整文件（零重复下载）
        if let cacheHit = AudioCacheStore.shared.findCompleteFile(
            songKey: taskSnapshot.song.uniqueKey,
            qualityId: taskSnapshot.requestedQuality,
            allowAnyQualityFallback: false
        ) {
            tasks[idx].status = DownloadStatusKind.tagging.rawValue
            tasks[idx].progress = 0.92
            tasks[idx].bytesDownloaded = cacheHit.sizeBytes
            tasks[idx].totalBytes = cacheHit.sizeBytes
            tasks[idx].message = "命中边听边存缓存，正在写入封面与标签…"
            persistHistory()

            let stagedCopy = stagingRawFileURL(for: taskId)
            try? FileManager.default.removeItem(at: stagedCopy)
            do {
                try FileManager.default.copyItem(at: cacheHit.url, to: stagedCopy)
                let syntheticResolved = ResolvedTrackDTO(
                    song: taskSnapshot.song,
                    stream: StreamDTO(
                        url: cacheHit.url.absoluteString,
                        ext: cacheHit.ext,
                        bitrate: taskSnapshot.song.bitrate,
                        size: cacheHit.sizeBytes,
                        encryptedMode: "",
                        decryptKey: "",
                        preview: false,
                        backupUrls: [],
                        headers: [:]
                    )
                )
                let worker = Task<Void, Never> { [weak self] in
                    guard let self else { return }
                    await self.finalizeDownloadedFile(
                        taskId: taskId,
                        stagedRawURL: stagedCopy,
                        resolved: syntheticResolved
                    )
                }
                resolvingTasks[taskId] = worker
                return
            } catch {
                // 若复制失败则走在线下载
            }
        }

        // 2) 若磁盘上有上次暂停/断网留下的 resumeData 与 resolved 元数据，直接断点续传
        if let resumeData = loadResumeData(for: taskId),
           loadResolvedMeta(for: taskId) != nil {
            try? FileManager.default.removeItem(at: resumeFileURL(for: taskId))
            tasks[idx].status = DownloadStatusKind.downloading.rawValue
            tasks[idx].message = "正在断点续传…"
            persistHistory()

            let dlTask = backgroundSession.downloadTask(withResumeData: resumeData)
            dlTask.taskDescription = taskId
            activeURLTasks[taskId] = dlTask
            dlTask.resume()
            return
        }

        // 3) 在线解析流地址（自动跨源升无损 + 音质保护 + 主备 CDN）
        tasks[idx].status = DownloadStatusKind.resolving.rawValue
        tasks[idx].message = "正在跨源解析最高音质…"
        persistHistory()

        let autoSwitch = (settings["autoSwitchSource"] as? Bool) ?? true
        let allowPreview = (settings["allowPreviewDownload"] as? Bool) ?? false
        let forceRefresh = retriedExpiredResumeIds.contains(taskId)

        let worker = Task { [weak self] in
            guard let self else { return }
            defer {
                self.resolvingTasks.removeValue(forKey: taskId)
            }
            do {
                guard let resolved = try await self.core.resolveStream(
                    song: taskSnapshot.song,
                    qualityId: taskSnapshot.requestedQuality,
                    allowCrossSource: autoSwitch,
                    forceRefresh: forceRefresh
                ) else {
                    guard !Task.isCancelled else { return }
                    self.markFailed(taskId: taskId, reason: "未能解析可用下载地址（可能需要登录对应平台）")
                    return
                }
                guard !Task.isCancelled else { return }

                // v1.8.7 试听下载保护
                if resolved.stream.isPreview && !allowPreview {
                    self.markFailed(
                        taskId: taskId,
                        reason: "仅解析到试听片段，已拦截保存（可在设置中开启「允许下载试听片段」）"
                    )
                    return
                }

                // HLS 流无法直接以单文件 downloadTask 落盘，优先使用非 m3u8 备链（如 TED MP3 音频兜底）
                let usableUrls = resolved.stream.candidateUrls.filter { !$0.lowercased().contains(".m3u8") }
                guard let firstUrlStr = usableUrls.first ?? resolved.stream.candidateUrls.first,
                      URL(string: firstUrlStr) != nil else {
                    self.markFailed(taskId: taskId, reason: "下载流地址格式无效")
                    return
                }
                if firstUrlStr.lowercased().contains(".m3u8") {
                    self.markFailed(taskId: taskId, reason: "该单集当前仅提供 HLS 流媒体，支持在线播放，暂不支持离线单文件下载")
                    return
                }

                // 将可用的非 m3u8 列表写回 resolvedMeta 供备链切换
                var normalized = resolved
                normalized.stream.url = firstUrlStr
                normalized.stream.backupUrls = Array(usableUrls.dropFirst())
                self.saveResolvedMeta(normalized, for: taskId)
                self.candidateUrlIndexByTask[taskId] = 0

                self.startBackgroundDownload(taskId: taskId, resolved: normalized, urlIndex: 0)
            } catch {
                guard !Task.isCancelled else { return }
                self.markFailed(taskId: taskId, reason: error.localizedDescription)
            }
        }
        resolvingTasks[taskId] = worker
    }

    private func startBackgroundDownload(taskId: String, resolved: ResolvedTrackDTO, urlIndex: Int) {
        let candidates = resolved.stream.candidateUrls
        guard urlIndex >= 0, urlIndex < candidates.count, let remoteURL = URL(string: candidates[urlIndex]) else {
            markFailed(taskId: taskId, reason: "无可用 CDN 下载节点")
            return
        }
        candidateUrlIndexByTask[taskId] = urlIndex

        var request = URLRequest(url: remoteURL)
        request.httpMethod = "GET"
        for (key, value) in resolved.stream.headers {
            request.setValue(value, forHTTPHeaderField: key)
        }

        let badge = core.formatQualityBadge(ext: resolved.stream.ext, bitrateKbps: resolved.stream.bitrate)
        updateTask(id: taskId) { item in
            item.status = DownloadStatusKind.downloading.rawValue
            item.ext = resolved.stream.ext
            item.resolvedBitrate = resolved.stream.bitrate
            item.resolvedSource = resolved.song.source
            item.qualityBadge = badge
            if resolved.stream.size > 0 {
                item.totalBytes = resolved.stream.size
            }
            if urlIndex > 0 {
                item.message = "主节点不可用，已切换备用节点(\(urlIndex + 1)/\(candidates.count))下载…"
            } else {
                item.message = resolved.stream.isPreview ? "试听片段下载中…" : "下载中…"
            }
        }

        let dlTask = backgroundSession.downloadTask(with: request)
        dlTask.taskDescription = taskId
        activeURLTasks[taskId] = dlTask
        dlTask.resume()
    }

    /// 尝试切换下一个备用 CDN 节点；返回 true 表示已发起切节点重试
    private func tryNextCdnOrRefresh(taskId: String, reason: String) -> Bool {
        if let resolved = loadResolvedMeta(for: taskId) {
            let candidates = resolved.stream.candidateUrls
            let nextIdx = (candidateUrlIndexByTask[taskId] ?? 0) + 1
            if nextIdx < candidates.count {
                try? FileManager.default.removeItem(at: resumeFileURL(for: taskId))
                startBackgroundDownload(taskId: taskId, resolved: resolved, urlIndex: nextIdx)
                return true
            }
        }
        if !retriedExpiredResumeIds.contains(taskId) {
            retriedExpiredResumeIds.insert(taskId)
            candidateUrlIndexByTask.removeValue(forKey: taskId)
            cleanupStagingFiles(for: taskId, keepResumeData: false)
            updateTask(id: taskId) { item in
                item.status = DownloadStatusKind.queued.rawValue
                item.message = "\(reason)，正在刷新直链重试…"
            }
            pumpQueue()
            return true
        }
        return false
    }

    // MARK: - 落盘后校验、解密、打标、导出双语 LRC

    private func finalizeDownloadedFile(
        taskId: String,
        stagedRawURL: URL,
        resolved: ResolvedTrackDTO
    ) async {
        defer {
            resolvingTasks.removeValue(forKey: taskId)
            try? FileManager.default.removeItem(at: stagedRawURL)
            pumpQueue()
        }

        guard let currentTask = tasks.first(where: { $0.id == taskId }) else { return }

        // v1.8.7 异常小文件 / 假无损损坏包拦截
        let fileSize = (try? FileManager.default.attributesOfItem(atPath: stagedRawURL.path)[.size] as? NSNumber)?.int64Value ?? 0
        let durationSec = currentTask.song.duration >= 10_000 ? currentTask.song.duration / 1000 : currentTask.song.duration
        if core.isSuspiciouslySmallFile(
            fileBytes: fileSize,
            ext: resolved.stream.ext,
            expectedDurationSec: durationSec,
            isPreview: resolved.stream.isPreview
        ) {
            if tryNextCdnOrRefresh(taskId: taskId, reason: "下载包体异常偏小(\(fileSize / 1024)KB)") {
                return
            }
            markFailed(taskId: taskId, reason: "下载音频包体异常偏小(\(fileSize / 1024)KB)，疑似损坏或无效文件，已拦截保存")
            return
        }

        let settings = (try? core.settings()) ?? [:]
        let embedMetadata = (settings["embedMetadata"] as? Bool) ?? true
        let exportLyricsLrc = (settings["exportLyricsLrc"] as? Bool) ?? true

        updateTask(id: taskId) { item in
            item.status = resolved.stream.isEncrypted
                ? DownloadStatusKind.decrypting.rawValue
                : DownloadStatusKind.tagging.rawValue
            item.progress = 0.94
            item.message = resolved.stream.isEncrypted ? "正在解密音频容器…" : "正在写入封面与双语标签…"
        }

        var warnings: [String] = []
        if resolved.stream.isPreview {
            warnings.append("音源仅返回试听片段")
        }
        if resolved.song.source != currentTask.song.source {
            warnings.append("已自动跨源至 \(resolved.song.source.uppercased()) 提升音质")
        }

        // 拉取完整双语歌词（含自动英译中）
        var lyricsRawLrc = ""
        if embedMetadata || exportLyricsLrc {
            do {
                let loaded = try await core.lyrics(song: resolved.song)
                if !loaded.rawLrc.isEmpty {
                    lyricsRawLrc = loaded.rawLrc
                } else {
                    let fallback = try await core.lyrics(song: currentTask.song)
                    lyricsRawLrc = fallback.rawLrc
                }
            } catch {
                warnings.append("歌词拉取失败")
            }
        }

        var coverTempURL: URL?
        defer {
            if let coverTempURL {
                try? FileManager.default.removeItem(at: coverTempURL)
            }
        }
        let coverUrlString = !currentTask.song.cover.isEmpty ? currentTask.song.cover : resolved.song.cover
        if embedMetadata, !coverUrlString.isEmpty, let coverURL = URL(string: coverUrlString) {
            do {
                let (data, resp) = try await URLSession.shared.data(from: coverURL)
                if let http = resp as? HTTPURLResponse, http.statusCode >= 400 {
                    warnings.append("封面获取失败")
                } else if !data.isEmpty, data.count <= 8 * 1024 * 1024 {
                    let cURL = stagingDirectory.appendingPathComponent("\(taskId).cover.img")
                    try data.write(to: cURL, options: .atomic)
                    coverTempURL = cURL
                }
            } catch {
                warnings.append("封面获取失败")
            }
        }

        if resolved.stream.isEncrypted {
            updateTask(id: taskId) { item in
                item.status = DownloadStatusKind.tagging.rawValue
                item.progress = 0.97
                item.message = "解密完成，正在写入封面与标签…"
            }
        }

        do {
            let baseName = (try? core.formatDownloadFilename(song: currentTask.song)) ?? ""
            let finalized = try await core.finalizeDownload(
                rawPath: stagedRawURL.path,
                outputDirPath: core.musicDirectory.path,
                baseFileName: baseName,
                stream: resolved.stream,
                song: currentTask.song,
                lyrics: lyricsRawLrc,
                coverPath: coverTempURL?.path ?? "",
                embedTags: embedMetadata,
                exportLrc: exportLyricsLrc
            )

            let finalURL = URL(fileURLWithPath: finalized.path)
            let warningText = warnings.joined(separator: "；")
            let badge = core.formatQualityBadge(ext: finalized.ext, bitrateKbps: resolved.stream.bitrate)
            cleanupStagingFiles(for: taskId, keepResumeData: false)
            retriedExpiredResumeIds.remove(taskId)
            candidateUrlIndexByTask.removeValue(forKey: taskId)

            updateTask(id: taskId) { item in
                item.status = warnings.isEmpty
                    ? DownloadStatusKind.completed.rawValue
                    : DownloadStatusKind.completedWithWarning.rawValue
                item.progress = 1.0
                item.bytesDownloaded = finalized.size
                item.totalBytes = finalized.size
                item.savedPath = finalized.path
                item.savedUri = finalURL.absoluteString
                item.lyricPath = finalized.lyricPath
                item.ext = finalized.ext
                item.resolvedBitrate = resolved.stream.bitrate
                item.resolvedSource = resolved.song.source
                item.qualityBadge = badge
                item.warning = warningText
                item.message = "已保存至「文件 → Go Music/Music」(\(badge.isEmpty ? finalized.ext.uppercased() : badge))"
            }
            LocalAudioStore.shared.refresh()
        } catch {
            markFailed(taskId: taskId, reason: "解密或打标失败：\(error.localizedDescription)")
        }
    }

    // MARK: - 状态与持久化辅助

    private func markFailed(taskId: String, reason: String) {
        activeURLTasks.removeValue(forKey: taskId)
        resolvingTasks.removeValue(forKey: taskId)
        updateTask(id: taskId) { item in
            item.status = DownloadStatusKind.failed.rawValue
            item.message = reason
        }
        pumpQueue()
    }

    private func updateTask(id: String, persist: Bool = true, mutate: (inout DownloadTaskDTO) -> Void) {
        guard let idx = tasks.firstIndex(where: { $0.id == id }) else { return }
        mutate(&tasks[idx])
        if persist {
            persistHistory()
        }
    }

    private func persistHistory() {
        try? core.saveDownloadHistory(tasks)
    }

    private func rebaseSandboxPathsIfNeeded(_ task: DownloadTaskDTO) -> DownloadTaskDTO {
        guard !task.savedPath.isEmpty else { return task }
        let fm = FileManager.default
        if fm.fileExists(atPath: task.savedPath) { return task }
        let fileName = URL(fileURLWithPath: task.savedPath).lastPathComponent
        let candidate = core.musicDirectory.appendingPathComponent(fileName)
        guard fm.fileExists(atPath: candidate.path) else { return task }
        var updated = task
        updated.savedPath = candidate.path
        updated.savedUri = candidate.absoluteString
        if !task.lyricPath.isEmpty, !fm.fileExists(atPath: task.lyricPath) {
            let lrcName = URL(fileURLWithPath: task.lyricPath).lastPathComponent
            let candidateLrc = core.musicDirectory.appendingPathComponent(lrcName)
            updated.lyricPath = fm.fileExists(atPath: candidateLrc.path) ? candidateLrc.path : ""
        }
        return updated
    }

    private func resumeFileURL(for taskId: String) -> URL {
        stagingDirectory.appendingPathComponent("\(taskId).resume")
    }

    private func resolvedMetaURL(for taskId: String) -> URL {
        stagingDirectory.appendingPathComponent("\(taskId).resolved.json")
    }

    private func stagingRawFileURL(for taskId: String) -> URL {
        stagingDirectory.appendingPathComponent("\(taskId).raw.bin")
    }

    private func saveResumeData(_ data: Data, for taskId: String) {
        try? data.write(to: resumeFileURL(for: taskId), options: .atomic)
    }

    private func loadResumeData(for taskId: String) -> Data? {
        try? Data(contentsOf: resumeFileURL(for: taskId))
    }

    private func saveResolvedMeta(_ resolved: ResolvedTrackDTO, for taskId: String) {
        if let data = try? JSONEncoder().encode(resolved) {
            try? data.write(to: resolvedMetaURL(for: taskId), options: .atomic)
        }
    }

    private func loadResolvedMeta(for taskId: String) -> ResolvedTrackDTO? {
        guard let data = try? Data(contentsOf: resolvedMetaURL(for: taskId)) else { return nil }
        return try? JSONDecoder().decode(ResolvedTrackDTO.self, from: data)
    }

    private func cleanupStagingFiles(for taskId: String, keepResumeData: Bool) {
        let fm = FileManager.default
        if !keepResumeData {
            try? fm.removeItem(at: resumeFileURL(for: taskId))
            try? fm.removeItem(at: resolvedMetaURL(for: taskId))
        }
        try? fm.removeItem(at: stagingRawFileURL(for: taskId))
        try? fm.removeItem(at: stagingDirectory.appendingPathComponent("\(taskId).cover.img"))
        lastProgressPersistTime.removeValue(forKey: taskId)
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}

// MARK: - URLSessionDownloadDelegate

extension DownloadManager: URLSessionDownloadDelegate {
    nonisolated func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        guard let taskId = downloadTask.taskDescription, !taskId.isEmpty else { return }
        Task { @MainActor in
            let now = Date().timeIntervalSince1970
            let shouldPersist = (now - (self.lastProgressPersistTime[taskId] ?? 0)) >= 2.0
            if shouldPersist {
                self.lastProgressPersistTime[taskId] = now
            }
            self.updateTask(id: taskId, persist: shouldPersist) { item in
                item.bytesDownloaded = totalBytesWritten
                if totalBytesExpectedToWrite > 0 {
                    item.totalBytes = totalBytesExpectedToWrite
                    item.progress = min(0.90, max(0.0, Double(totalBytesWritten) / Double(totalBytesExpectedToWrite) * 0.90))
                }
                if item.statusKind != .downloading {
                    item.status = DownloadStatusKind.downloading.rawValue
                }
            }
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        guard let taskId = downloadTask.taskDescription, !taskId.isEmpty else { return }

        let fm = FileManager.default
        let caches = fm.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        let stageDir = caches.appendingPathComponent("GoMusicDownloadStaging", isDirectory: true)
        try? fm.createDirectory(at: stageDir, withIntermediateDirectories: true)
        let stagedURL = stageDir.appendingPathComponent("\(taskId).raw.bin")

        let httpStatus = (downloadTask.response as? HTTPURLResponse)?.statusCode ?? 200
        if httpStatus >= 400 {
            try? fm.removeItem(at: location)
            Task { @MainActor in
                self.activeURLTasks.removeValue(forKey: taskId)
                if !self.tryNextCdnOrRefresh(taskId: taskId, reason: "节点返回 HTTP \(httpStatus)") {
                    self.markFailed(taskId: taskId, reason: "下载服务器返回 HTTP \(httpStatus)")
                }
            }
            return
        }

        do {
            try? fm.removeItem(at: stagedURL)
            try fm.moveItem(at: location, to: stagedURL)
        } catch {
            let moveError = error.localizedDescription
            Task { @MainActor in
                self.markFailed(taskId: taskId, reason: "保存临时下载文件失败：\(moveError)")
            }
            return
        }

        Task { @MainActor in
            self.bootstrapIfNeeded()
            self.activeURLTasks.removeValue(forKey: taskId)
            let resolved: ResolvedTrackDTO
            if let savedMeta = self.loadResolvedMeta(for: taskId) {
                resolved = savedMeta
            } else if let taskItem = self.tasks.first(where: { $0.id == taskId }) {
                resolved = ResolvedTrackDTO(
                    song: taskItem.song,
                    stream: StreamDTO(
                        url: "",
                        ext: taskItem.ext.isEmpty ? "mp3" : taskItem.ext,
                        bitrate: taskItem.resolvedBitrate > 0 ? taskItem.resolvedBitrate : taskItem.song.bitrate,
                        size: taskItem.totalBytes,
                        encryptedMode: "",
                        decryptKey: "",
                        preview: false,
                        backupUrls: [],
                        headers: [:]
                    )
                )
            } else {
                try? FileManager.default.removeItem(at: stagedURL)
                return
            }

            let finalizeWorker = Task<Void, Never> { [weak self] in
                guard let self else { return }
                await self.finalizeDownloadedFile(
                    taskId: taskId,
                    stagedRawURL: stagedURL,
                    resolved: resolved
                )
            }
            self.resolvingTasks[taskId] = finalizeWorker
        }
    }

    nonisolated func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error,
              let taskId = task.taskDescription,
              !taskId.isEmpty else { return }

        let nsError = error as NSError
        if nsError.domain == NSURLErrorDomain && nsError.code == NSURLErrorCancelled {
            return
        }

        let extractedResume = nsError.userInfo[NSURLSessionDownloadTaskResumeData] as? Data

        Task { @MainActor in
            self.bootstrapIfNeeded()
            self.activeURLTasks.removeValue(forKey: taskId)
            if let extractedResume, !extractedResume.isEmpty {
                self.saveResumeData(extractedResume, for: taskId)
                self.updateTask(id: taskId) { item in
                    item.status = DownloadStatusKind.failed.rawValue
                    item.message = "网络中断，已保存断点（点击续传继续）：\(nsError.localizedDescription)"
                }
            } else if !self.tryNextCdnOrRefresh(taskId: taskId, reason: "节点连接失败") {
                self.markFailed(taskId: taskId, reason: nsError.localizedDescription)
            }
            self.pumpQueue()
        }
    }

    nonisolated func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        let identifier = session.configuration.identifier ?? Self.backgroundSessionIdentifier
        Task { @MainActor in
            if let handler = self.backgroundCompletionHandlers.removeValue(forKey: identifier) {
                handler()
            }
        }
    }
}
