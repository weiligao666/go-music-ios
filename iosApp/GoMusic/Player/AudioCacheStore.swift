import CryptoKit
import Foundation

/// 边听边存磁盘缓存管理器（Range 分片落盘 + 自动转正完整文件 + LRU 容量淘汰）。
///
/// 目录：`Library/Caches/GoMusicStreamCache/`
/// - 未完整下载时：`<hash>.part` + `<hash>.meta.json`（记录 `totalLength` 与已落盘区间 `[start, end)`）
/// - 全区间覆盖 `0..<totalLength` 后：原子重命名为 `<hash>.<ext>`，后续重播直走本地文件、下载器可直接秒拷免重下。
final class AudioCacheStore: @unchecked Sendable {
    static let shared = AudioCacheStore()

    struct ByteRange: Codable, Equatable {
        var start: Int64
        var end: Int64
    }

    struct EntryMeta: Codable {
        var keyHash: String
        var songKey: String
        var qualityId: String
        var ext: String
        var mimeType: String
        var totalLength: Int64
        var ranges: [ByteRange]
        var isComplete: Bool
        var updatedAtMs: Int64
    }

    struct CompleteCacheHit {
        let url: URL
        let ext: String
        let qualityId: String
        let sizeBytes: Int64
    }

    let rootDirectory: URL
    private let queue = DispatchQueue(label: "com.gomusic.ios.audio-cache-store")
    private var metaCache: [String: EntryMeta] = [:]
    private var dirtyBytesSincePersist: [String: Int64] = [:]

    private init() {
        let fm = FileManager.default
        let caches = fm.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        var dir = caches.appendingPathComponent("GoMusicStreamCache", isDirectory: true)
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        var rv = URLResourceValues()
        rv.isExcludedFromBackup = true
        try? dir.setResourceValues(rv)
        rootDirectory = dir
    }

    static func cacheKeyHash(songKey: String, qualityId: String) -> String {
        let normalizedQuality = qualityId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let raw = "\(songKey)|\(normalizedQuality.isEmpty ? "auto" : normalizedQuality)"
        let digest = SHA256.hash(data: Data(raw.utf8))
        return digest.prefix(16).map { String(format: "%02x", $0) }.joined()
    }

    // MARK: - 查询命中

    /// 查找指定歌曲和音质的完整缓存文件；若 `allowAnyQualityFallback` 为 true，找不到精确音质时回退到同歌曲已缓存的最大文件。
    func findCompleteFile(
        songKey: String,
        qualityId: String,
        allowAnyQualityFallback: Bool = false
    ) -> CompleteCacheHit? {
        queue.sync {
            let exactHash = Self.cacheKeyHash(songKey: songKey, qualityId: qualityId)
            if let hit = loadCompleteHitLocked(keyHash: exactHash) {
                return hit
            }
            if qualityId.lowercased() != "auto" {
                let autoHash = Self.cacheKeyHash(songKey: songKey, qualityId: "auto")
                if let hit = loadCompleteHitLocked(keyHash: autoHash) {
                    return hit
                }
            }
            guard allowAnyQualityFallback else { return nil }
            let fm = FileManager.default
            guard let files = try? fm.contentsOfDirectory(at: rootDirectory, includingPropertiesForKeys: nil) else {
                return nil
            }
            var best: CompleteCacheHit?
            for file in files where file.pathExtension == "json" && file.lastPathComponent.hasSuffix(".meta.json") {
                let hash = String(file.lastPathComponent.dropLast(".meta.json".count))
                guard let meta = loadMetaLocked(keyHash: hash), meta.songKey == songKey, meta.isComplete else { continue }
                if let hit = loadCompleteHitLocked(keyHash: hash) {
                    if best == nil || hit.sizeBytes > (best?.sizeBytes ?? 0) {
                        best = hit
                    }
                }
            }
            return best
        }
    }

    func cachedMeta(keyHash: String) -> EntryMeta? {
        queue.sync { loadMetaLocked(keyHash: keyHash) }
    }

    /// 读取从 `offset` 开始已连续落盘的前缀字节（最多 `maxLength` 字节），用于 `StreamResourceLoader` 命中本地片段免重拉。
    func readCachedPrefix(keyHash: String, offset: Int64, maxLength: Int64) -> Data? {
        guard offset >= 0, maxLength > 0 else { return nil }
        return queue.sync {
            guard let meta = loadMetaLocked(keyHash: keyHash) else { return nil }
            let targetURL: URL
            let availableEnd: Int64
            if meta.isComplete {
                targetURL = completeFileURL(keyHash: keyHash, ext: meta.ext)
                let total = meta.totalLength > 0 ? meta.totalLength : fileSize(targetURL)
                guard offset < total else { return nil }
                availableEnd = min(total, offset + maxLength)
            } else {
                guard let covering = meta.ranges.first(where: { $0.start <= offset && $0.end > offset }) else {
                    return nil
                }
                targetURL = partFileURL(keyHash: keyHash)
                availableEnd = min(covering.end, offset + maxLength)
            }
            let count = availableEnd - offset
            guard count > 0, let handle = try? FileHandle(forReadingFrom: targetURL) else { return nil }
            defer { try? handle.close() }
            do {
                try handle.seek(toOffset: UInt64(offset))
                let data = try handle.read(upToCount: Int(min(Int64(Int.max), count)))
                touchFile(targetURL)
                return data
            } catch {
                return nil
            }
        }
    }

    // MARK: - 流式写入与转正

    func recordResponseInfo(
        keyHash: String,
        songKey: String,
        qualityId: String,
        totalLength: Int64,
        extHint: String,
        mimeType: String?
    ) {
        queue.sync {
            let safeExt = Self.sanitizeExt(extHint, mimeType: mimeType)
            var meta = loadMetaLocked(keyHash: keyHash) ?? EntryMeta(
                keyHash: keyHash,
                songKey: songKey,
                qualityId: qualityId,
                ext: safeExt,
                mimeType: mimeType ?? "",
                totalLength: max(0, totalLength),
                ranges: [],
                isComplete: false,
                updatedAtMs: Self.nowMs()
            )
            if totalLength > 0 && meta.totalLength != totalLength && !meta.isComplete {
                // 若远端资源长度发生变化，重置旧分片防止错位拼接
                if meta.totalLength > 0 {
                    try? FileManager.default.removeItem(at: partFileURL(keyHash: keyHash))
                    meta.ranges = []
                }
                meta.totalLength = totalLength
            }
            if !safeExt.isEmpty && (meta.ext.isEmpty || meta.ext == "bin") {
                meta.ext = safeExt
            }
            if let mimeType, !mimeType.isEmpty {
                meta.mimeType = mimeType
            }
            meta.updatedAtMs = Self.nowMs()
            if !meta.isComplete {
                ensurePartFileExistsLocked(keyHash: keyHash)
            }
            metaCache[keyHash] = meta
            saveMetaLocked(meta)
        }
    }

    func writeChunk(keyHash: String, offset: Int64, data: Data, maxCacheMb: Int) {
        guard !data.isEmpty, offset >= 0 else { return }
        queue.sync {
            guard var meta = loadMetaLocked(keyHash: keyHash), !meta.isComplete else { return }
            ensurePartFileExistsLocked(keyHash: keyHash)
            let partURL = partFileURL(keyHash: keyHash)
            guard let handle = try? FileHandle(forUpdating: partURL) else { return }
            do {
                try handle.seek(toOffset: UInt64(offset))
                try handle.write(contentsOf: data)
                try handle.close()
            } catch {
                try? handle.close()
                return
            }

            let endOffset = offset + Int64(data.count)
            meta.ranges = Self.mergeRanges(meta.ranges + [ByteRange(start: offset, end: endOffset)])
            meta.updatedAtMs = Self.nowMs()
            metaCache[keyHash] = meta

            if promoteIfCompleteLocked(&meta, maxCacheMb: maxCacheMb) {
                dirtyBytesSincePersist[keyHash] = 0
                return
            }

            let accumulated = (dirtyBytesSincePersist[keyHash] ?? 0) + Int64(data.count)
            if accumulated >= 512 * 1024 {
                dirtyBytesSincePersist[keyHash] = 0
                saveMetaLocked(meta)
            } else {
                dirtyBytesSincePersist[keyHash] = accumulated
            }
        }
    }

    func flushMeta(keyHash: String, expectedStreamEnd: Int64? = nil, maxCacheMb: Int) {
        queue.sync {
            guard var meta = loadMetaLocked(keyHash: keyHash) else { return }
            // 某些无 Content-Length 的 chunked 流在正常读到 EOF 且从 0 连续写满时也可转正
            if !meta.isComplete,
               meta.totalLength <= 0,
               let eof = expectedStreamEnd,
               eof > 0,
               meta.ranges.count == 1,
               meta.ranges[0].start == 0,
               meta.ranges[0].end == eof {
                meta.totalLength = eof
            }
            meta.updatedAtMs = Self.nowMs()
            metaCache[keyHash] = meta
            if !promoteIfCompleteLocked(&meta, maxCacheMb: maxCacheMb) {
                saveMetaLocked(meta)
            }
            dirtyBytesSincePersist[keyHash] = 0
        }
    }

    /// 将外部已完整解密的音频文件直接纳入缓存池（用于咪咕 Z3D / 汽水 CENC 播放解密后复用）。
    func storeCompleteFile(
        from sourceURL: URL,
        songKey: String,
        qualityId: String,
        ext: String,
        maxCacheMb: Int
    ) -> URL? {
        queue.sync {
            let fm = FileManager.default
            let size = fileSize(sourceURL)
            guard size > 0 else { return nil }
            let keyHash = Self.cacheKeyHash(songKey: songKey, qualityId: qualityId)
            let safeExt = Self.sanitizeExt(ext, mimeType: nil)
            let destURL = completeFileURL(keyHash: keyHash, ext: safeExt)
            try? fm.removeItem(at: destURL)
            try? fm.removeItem(at: partFileURL(keyHash: keyHash))
            do {
                try fm.copyItem(at: sourceURL, to: destURL)
            } catch {
                return nil
            }
            let meta = EntryMeta(
                keyHash: keyHash,
                songKey: songKey,
                qualityId: qualityId,
                ext: safeExt,
                mimeType: "",
                totalLength: size,
                ranges: [ByteRange(start: 0, end: size)],
                isComplete: true,
                updatedAtMs: Self.nowMs()
            )
            metaCache[keyHash] = meta
            saveMetaLocked(meta)
            trimToLimitLocked(maxBytes: Int64(max(64, maxCacheMb)) * 1024 * 1024, protectedHash: keyHash)
            return destURL
        }
    }

    // MARK: - 容量统计与清理

    func currentSizeBytes() -> Int64 {
        queue.sync {
            let fm = FileManager.default
            guard let urls = try? fm.contentsOfDirectory(
                at: rootDirectory,
                includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey]
            ) else { return 0 }
            var total: Int64 = 0
            for url in urls {
                if let values = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]),
                   values.isRegularFile == true {
                    total += Int64(values.fileSize ?? 0)
                }
            }
            return total
        }
    }

    func trimToLimit(maxMegabytes: Int) {
        queue.sync {
            trimToLimitLocked(maxBytes: Int64(max(64, maxMegabytes)) * 1024 * 1024, protectedHash: nil)
        }
    }

    func clearAll() {
        queue.sync {
            let fm = FileManager.default
            metaCache.removeAll()
            dirtyBytesSincePersist.removeAll()
            if let urls = try? fm.contentsOfDirectory(at: rootDirectory, includingPropertiesForKeys: nil) {
                for url in urls {
                    try? fm.removeItem(at: url)
                }
            }
        }
    }

    // MARK: - 内部辅助

    private func metaFileURL(keyHash: String) -> URL {
        rootDirectory.appendingPathComponent("\(keyHash).meta.json")
    }

    private func partFileURL(keyHash: String) -> URL {
        rootDirectory.appendingPathComponent("\(keyHash).part")
    }

    private func completeFileURL(keyHash: String, ext: String) -> URL {
        let safeExt = ext.isEmpty ? "mp3" : ext
        return rootDirectory.appendingPathComponent("\(keyHash).\(safeExt)")
    }

    private func ensurePartFileExistsLocked(keyHash: String) {
        let url = partFileURL(keyHash: keyHash)
        if !FileManager.default.fileExists(atPath: url.path) {
            FileManager.default.createFile(atPath: url.path, contents: nil)
        }
    }

    private func loadMetaLocked(keyHash: String) -> EntryMeta? {
        if let cached = metaCache[keyHash] { return cached }
        let url = metaFileURL(keyHash: keyHash)
        guard let data = try? Data(contentsOf: url),
              let decoded = try? JSONDecoder().decode(EntryMeta.self, from: data) else {
            return nil
        }
        metaCache[keyHash] = decoded
        return decoded
    }

    private func saveMetaLocked(_ meta: EntryMeta) {
        guard let data = try? JSONEncoder().encode(meta) else { return }
        try? data.write(to: metaFileURL(keyHash: meta.keyHash), options: .atomic)
    }

    private func loadCompleteHitLocked(keyHash: String) -> CompleteCacheHit? {
        guard var meta = loadMetaLocked(keyHash: keyHash), meta.isComplete else { return nil }
        let url = completeFileURL(keyHash: keyHash, ext: meta.ext)
        let size = fileSize(url)
        guard size > 0 else {
            metaCache.removeValue(forKey: keyHash)
            try? FileManager.default.removeItem(at: metaFileURL(keyHash: keyHash))
            return nil
        }
        meta.updatedAtMs = Self.nowMs()
        metaCache[keyHash] = meta
        touchFile(url)
        return CompleteCacheHit(url: url, ext: meta.ext, qualityId: meta.qualityId, sizeBytes: size)
    }

    @discardableResult
    private func promoteIfCompleteLocked(_ meta: inout EntryMeta, maxCacheMb: Int) -> Bool {
        guard !meta.isComplete,
              meta.totalLength > 0,
              meta.ranges.count == 1,
              meta.ranges[0].start == 0,
              meta.ranges[0].end >= meta.totalLength else {
            return false
        }
        let partURL = partFileURL(keyHash: meta.keyHash)
        let finalExt = Self.sanitizeExt(meta.ext, mimeType: meta.mimeType)
        meta.ext = finalExt
        let finalURL = completeFileURL(keyHash: meta.keyHash, ext: finalExt)
        let fm = FileManager.default
        if let handle = try? FileHandle(forUpdating: partURL) {
            try? handle.truncate(atOffset: UInt64(meta.totalLength))
            try? handle.close()
        }
        try? fm.removeItem(at: finalURL)
        do {
            try fm.moveItem(at: partURL, to: finalURL)
            meta.isComplete = true
            meta.ranges = [ByteRange(start: 0, end: meta.totalLength)]
            meta.updatedAtMs = Self.nowMs()
            metaCache[meta.keyHash] = meta
            saveMetaLocked(meta)
            trimToLimitLocked(maxBytes: Int64(max(64, maxCacheMb)) * 1024 * 1024, protectedHash: meta.keyHash)
            return true
        } catch {
            return false
        }
    }

    private func trimToLimitLocked(maxBytes: Int64, protectedHash: String?) {
        let fm = FileManager.default
        guard let urls = try? fm.contentsOfDirectory(
            at: rootDirectory,
            includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey, .isRegularFileKey]
        ) else { return }

        struct Bucket {
            var keyHash: String
            var files: [URL]
            var totalBytes: Int64
            var lastAccess: Date
            var isComplete: Bool
        }

        var buckets: [String: Bucket] = [:]
        var grandTotal: Int64 = 0

        for url in urls {
            guard let values = try? url.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey, .isRegularFileKey]),
                  values.isRegularFile == true else { continue }
            let size = Int64(values.fileSize ?? 0)
            let mtime = values.contentModificationDate ?? .distantPast
            grandTotal += size

            let name = url.lastPathComponent
            let hash: String
            if name.hasSuffix(".meta.json") {
                hash = String(name.dropLast(".meta.json".count))
            } else if let dot = name.firstIndex(of: ".") {
                hash = String(name[..<dot])
            } else {
                hash = name
            }

            var b = buckets[hash] ?? Bucket(
                keyHash: hash,
                files: [],
                totalBytes: 0,
                lastAccess: .distantPast,
                isComplete: loadMetaLocked(keyHash: hash)?.isComplete ?? false
            )
            b.files.append(url)
            b.totalBytes += size
            if mtime > b.lastAccess { b.lastAccess = mtime }
            buckets[hash] = b
        }

        guard grandTotal > maxBytes else { return }

        // 优先淘汰陈旧的未完成 .part 分片，再按最近最少访问（LRU）淘汰旧完整缓存
        let sorted = buckets.values.sorted { lhs, rhs in
            if lhs.isComplete != rhs.isComplete {
                return !lhs.isComplete
            }
            return lhs.lastAccess < rhs.lastAccess
        }

        for bucket in sorted {
            if grandTotal <= maxBytes { break }
            if bucket.keyHash == protectedHash { continue }
            for file in bucket.files {
                try? fm.removeItem(at: file)
            }
            metaCache.removeValue(forKey: bucket.keyHash)
            dirtyBytesSincePersist.removeValue(forKey: bucket.keyHash)
            grandTotal -= bucket.totalBytes
        }
    }

    private func fileSize(_ url: URL) -> Int64 {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let num = attrs[.size] as? NSNumber else { return 0 }
        return num.int64Value
    }

    private func touchFile(_ url: URL) {
        try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: url.path)
    }

    static func mergeRanges(_ input: [ByteRange]) -> [ByteRange] {
        let valid = input.filter { $0.end > $0.start }.sorted {
            $0.start == $1.start ? $0.end < $1.end : $0.start < $1.start
        }
        guard var current = valid.first else { return [] }
        var out: [ByteRange] = []
        for next in valid.dropFirst() {
            if next.start <= current.end {
                current.end = max(current.end, next.end)
            } else {
                out.append(current)
                current = next
            }
        }
        out.append(current)
        return out
    }

    static func sanitizeExt(_ extHint: String, mimeType: String?) -> String {
        let cleaned = extHint.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if ["flac", "mp3", "m4a", "mp4", "wav", "ogg", "aac"].contains(cleaned) {
            return cleaned == "mp4" ? "m4a" : cleaned
        }
        if let mime = mimeType?.lowercased() {
            if mime.contains("flac") { return "flac" }
            if mime.contains("mp4") || mime.contains("m4a") || mime.contains("aac") { return "m4a" }
            if mime.contains("wav") { return "wav" }
            if mime.contains("ogg") { return "ogg" }
            if mime.contains("mpeg") || mime.contains("mp3") { return "mp3" }
        }
        return "mp3"
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}
