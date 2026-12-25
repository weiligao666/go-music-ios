import Foundation

// 这些结构与 Kotlin 侧 `AppRepository.songToJson` / `playlistToJson` / `IosBridge` 里手写的 JSON 一一对应。
// 全部字段名必须与 Kotlin 完全一致 —— 契约由 `IosBridgeJsonTest` 在 CI 前就锁死。

struct SongDTO: Codable, Identifiable, Hashable {
    var id: String
    var name: String
    var artist: String
    var album: String
    var albumId: String
    var duration: Int
    var size: Int64
    var bitrate: Int
    var source: String
    var url: String
    var ext: String
    var cover: String
    var link: String
    var isVip: Bool
    var isLocal: Bool
    var localUri: String
    var extra: [String: String]

    /// 与 Kotlin `Song.uniqueKey` 保持一致：`source::id`
    var uniqueKey: String { "\(source)::\(id)" }

    var isPodcast: Bool { source.lowercased() == "podcast" }

    var durationText: String {
        guard duration > 0 else { return "--:--" }
        let total = duration >= 10_000 ? (duration / 1000) : duration
        let h = total / 3600
        let m = (total % 3600) / 60
        let s = total % 60
        return h > 0 ? String(format: "%d:%02d:%02d", h, m, s) : String(format: "%d:%02d", m, s)
    }

    var sizeText: String {
        guard size > 0 else { return "" }
        let mb = Double(size) / 1024.0 / 1024.0
        return mb >= 1 ? String(format: "%.1f MB", mb) : String(format: "%.0f KB", Double(size) / 1024.0)
    }

    var localFilePath: String {
        if let p = extra["file_path"], !p.isEmpty { return p }
        if localUri.hasPrefix("file://"), let u = URL(string: localUri) { return u.path }
        return localUri
    }
}

struct PlaylistDTO: Codable, Identifiable, Hashable {
    var id: String
    var name: String
    var cover: String
    var trackCount: Int
    var playCount: Int64
    var creator: String
    var description: String
    var source: String
    var link: String
    var isAlbum: Bool
    var extra: [String: String]

    var uniqueKey: String { "\(source)::\(id)" }
}

struct TopListDTO: Codable, Identifiable, Hashable {
    var id: String
    var name: String
    var cover: String
    var description: String
    var updateFrequency: String
    var trackCount: Int
    var playCount: Int64
    var source: String
    var link: String
    var group: String
    var extra: [String: String]

    enum CodingKeys: String, CodingKey {
        case id, name, cover, description, updateFrequency, trackCount, playCount, source, link, group, extra
    }

    init(
        id: String,
        name: String,
        cover: String,
        description: String,
        updateFrequency: String,
        trackCount: Int,
        playCount: Int64,
        source: String,
        link: String,
        group: String,
        extra: [String: String] = [:]
    ) {
        self.id = id
        self.name = name
        self.cover = cover
        self.description = description
        self.updateFrequency = updateFrequency
        self.trackCount = trackCount
        self.playCount = playCount
        self.source = source
        self.link = link
        self.group = group
        self.extra = extra
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        name = try c.decode(String.self, forKey: .name)
        cover = try c.decodeIfPresent(String.self, forKey: .cover) ?? ""
        description = try c.decodeIfPresent(String.self, forKey: .description) ?? ""
        updateFrequency = try c.decodeIfPresent(String.self, forKey: .updateFrequency) ?? ""
        trackCount = try c.decodeIfPresent(Int.self, forKey: .trackCount) ?? 0
        playCount = try c.decodeIfPresent(Int64.self, forKey: .playCount) ?? 0
        source = try c.decodeIfPresent(String.self, forKey: .source) ?? ""
        link = try c.decodeIfPresent(String.self, forKey: .link) ?? ""
        group = try c.decodeIfPresent(String.self, forKey: .group) ?? ""
        extra = try c.decodeIfPresent([String: String].self, forKey: .extra) ?? [:]
    }
}

struct CategoryDTO: Codable, Identifiable, Hashable {
    var id: String
    var name: String
    var group: String
    var source: String
    var count: Int
    var hot: Bool
}

struct CollectionDTO: Codable, Identifiable, Hashable {
    var id: Int64
    var name: String
    var description: String
    var cover: String
    var trackCount: Int
    var createdAt: Int64
}

struct MusicSourceDTO: Codable, Identifiable, Hashable {
    var id: String
    var name: String
    var short: String
    var defaultEnabled: Bool
    var supportsPlaylist: Bool
    var supportsAlbum: Bool
    var supportsTopList: Bool
    var supportsCategories: Bool
    var supportsUserPlaylists: Bool
    var supportsQrLogin: Bool
    var loginUrl: String
    var cookieDomain: String
    var cookieHint: String
}

struct QualityDTO: Codable, Identifiable, Hashable {
    var id: String
    var label: String
    var rank: Int
    var userSelectable: Bool
}

struct SortOrderDTO: Codable, Identifiable, Hashable {
    var id: String
    var label: String
}

enum PlayModeKind: String, Codable, CaseIterable {
    case order = "ORDER"
    case repeatOne = "REPEAT_ONE"
    case shuffle = "SHUFFLE"
    case heart = "HEART"

    var label: String {
        switch self {
        case .order: return "顺序播放"
        case .repeatOne: return "单曲循环"
        case .shuffle: return "随机播放"
        case .heart: return "心动模式"
        }
    }

    var systemImage: String {
        switch self {
        case .order: return "repeat"
        case .repeatOne: return "repeat.1"
        case .shuffle: return "shuffle"
        case .heart: return "heart.circle"
        }
    }

    var next: PlayModeKind {
        switch self {
        case .order: return .repeatOne
        case .repeatOne: return .shuffle
        case .shuffle: return .heart
        case .heart: return .order
        }
    }
}

enum LyricDisplayMode: String, CaseIterable {
    case translation = "译"
    case romaji = "音"
    case both = "全"
    case original = "原"

    var label: String { rawValue }

    var next: LyricDisplayMode {
        switch self {
        case .translation: return .romaji
        case .romaji: return .both
        case .both: return .original
        case .original: return .translation
        }
    }
}

struct StreamDTO: Codable, Hashable {
    var url: String
    var ext: String
    var bitrate: Int
    var size: Int64
    var encryptedMode: String
    var decryptKey: String
    var preview: Bool
    var backupUrls: [String]
    var headers: [String: String]

    enum CodingKeys: String, CodingKey {
        case url, ext, bitrate, size, encryptedMode, decryptKey, preview, backupUrls, headers
    }

    init(
        url: String,
        ext: String,
        bitrate: Int,
        size: Int64,
        encryptedMode: String,
        decryptKey: String,
        preview: Bool,
        backupUrls: [String] = [],
        headers: [String: String]
    ) {
        self.url = url
        self.ext = ext
        self.bitrate = bitrate
        self.size = size
        self.encryptedMode = encryptedMode
        self.decryptKey = decryptKey
        self.preview = preview
        self.backupUrls = backupUrls
        self.headers = headers
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        url = try c.decode(String.self, forKey: .url)
        ext = try c.decodeIfPresent(String.self, forKey: .ext) ?? "mp3"
        bitrate = try c.decodeIfPresent(Int.self, forKey: .bitrate) ?? 0
        size = try c.decodeIfPresent(Int64.self, forKey: .size) ?? 0
        encryptedMode = try c.decodeIfPresent(String.self, forKey: .encryptedMode) ?? ""
        decryptKey = try c.decodeIfPresent(String.self, forKey: .decryptKey) ?? ""
        preview = try c.decodeIfPresent(Bool.self, forKey: .preview) ?? false
        backupUrls = try c.decodeIfPresent([String].self, forKey: .backupUrls) ?? []
        headers = try c.decodeIfPresent([String: String].self, forKey: .headers) ?? [:]
    }

    var isEncrypted: Bool { !encryptedMode.isEmpty }
    var isPreview: Bool { preview }

    var isHls: Bool {
        let lowUrl = url.lowercased()
        let lowExt = ext.lowercased()
        return lowExt == "m3u8" || lowUrl.contains(".m3u8")
    }

    /// 主链 + 备用 CDN 去重列表
    var candidateUrls: [String] {
        var out: [String] = []
        var seen = Set<String>()
        for u in ([url] + backupUrls) {
            let trimmed = u.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty, seen.insert(trimmed).inserted {
                out.append(trimmed)
            }
        }
        return out
    }
}

struct ResolvedTrackDTO: Codable {
    var song: SongDTO
    var stream: StreamDTO
}

struct PlaylistDetailDTO: Codable {
    var playlist: PlaylistDTO
    var songs: [SongDTO]
}

struct LyricWordDTO: Codable, Hashable {
    var startMs: Int64
    var endMs: Int64
    var text: String
}

struct LyricLineDTO: Codable, Hashable, Identifiable {
    var startMs: Int64
    var endMs: Int64
    var text: String
    var translation: String
    var romaji: String
    var words: [LyricWordDTO]?

    var id: String { "\(startMs)_\(text)" }
}

struct LyricsDTO: Codable {
    var lines: [LyricLineDTO]
    var rawLrc: String
    var isEmpty: Bool
    var isTimed: Bool
    var needsTranslation: Bool

    enum CodingKeys: String, CodingKey {
        case lines, rawLrc, isEmpty, isTimed, needsTranslation
    }

    init(
        lines: [LyricLineDTO] = [],
        rawLrc: String = "",
        isEmpty: Bool = true,
        isTimed: Bool = true,
        needsTranslation: Bool = false
    ) {
        self.lines = lines
        self.rawLrc = rawLrc
        self.isEmpty = isEmpty
        self.isTimed = isTimed
        self.needsTranslation = needsTranslation
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        lines = try c.decodeIfPresent([LyricLineDTO].self, forKey: .lines) ?? []
        rawLrc = try c.decodeIfPresent(String.self, forKey: .rawLrc) ?? ""
        isEmpty = try c.decodeIfPresent(Bool.self, forKey: .isEmpty) ?? lines.isEmpty
        isTimed = try c.decodeIfPresent(Bool.self, forKey: .isTimed) ?? true
        needsTranslation = try c.decodeIfPresent(Bool.self, forKey: .needsTranslation) ?? false
    }

    /// 与 Kotlin `ParsedLyrics.activeLineIndex` 同样的二分查找
    func activeLineIndex(at positionMs: Int64) -> Int {
        guard !lines.isEmpty, isTimed else { return -1 }
        var low = 0
        var high = lines.count - 1
        var answer = -1
        while low <= high {
            let mid = (low + high) / 2
            if lines[mid].startMs <= positionMs {
                answer = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return answer
    }
}

struct LyricOffsetInfoDTO: Codable {
    var offsetMs: Int64
    var hasCustomOverride: Bool
}

struct SavedPlaybackStateDTO: Codable {
    var queue: [SongDTO]
    var currentIndex: Int
    var positionMs: Int64
    var playMode: String
    var playbackSpeed: Double
}

struct QueueMutationDTO: Codable {
    var queue: [SongDTO]
    var currentIndex: Int
}

struct PrunedQueueDTO: Codable {
    var queue: [SongDTO]
    var currentIndex: Int
    var currentSong: SongDTO?
    var removedCount: Int
    var currentSongRemoved: Bool
}

struct LocalDeleteResultDTO: Codable {
    var deletedKeys: [String]
    var deletedPaths: [String]
    var failedKeys: [String]
    var deletedCount: Int
    var failedCount: Int
    var toast: String
}

struct ParsedLinkDTO: Codable {
    var kind: String
    var song: SongDTO?
    var playlist: PlaylistDTO?
    var songs: [SongDTO]?
}

struct ImportedPlaylistDTO: Codable {
    var name: String
    var songs: [SongDTO]
}

struct QRLoginSessionDTO: Codable {
    var source: String
    var key: String
    var qrContentUrl: String
    var imageBase64: String
    var expiresAtSec: Int64
    var extraText: String
}

struct QRLoginResultDTO: Codable {
    var source: String
    var key: String
    var status: String
    var statusValue: String
    var statusLabel: String
    var message: String
    var cookie: String
    var authenticated: Bool
}

struct WebLoginSpecDTO: Codable {
    var sourceId: String
    var loginUrl: String
    var alternateUrl: String
    var alternateLabel: String
    var preferDesktopUa: Bool
    var mobileUserAgent: String
    var desktopUserAgent: String
    var loginHint: String
    var authKeyDescription: String
    var cookieUrls: [String]
}

struct WebLoginActionDTO: Codable {
    var action: String
    var shouldLoad: Bool
    var shouldOpenExternal: Bool
    var shouldBlock: Bool
}

struct WebLoginCookieResultDTO: Codable {
    var authenticated: Bool
    var cookieHeader: String
}

struct FavoriteToggleDTO: Codable {
    var favorite: Bool
    var count: Int
}

struct ListenStatDTO: Codable {
    var sourceId: String
    var syncedSeconds: Int64
    var manualSeconds: Int64
    var includeInTotal: Bool
    var listenSongsCount: Int
    var levelText: String
    var accountName: String
    var lastSyncedAtMs: Int64
    var status: String
    var message: String
}

struct BackupSummaryDTO: Codable {
    var exportedAtMs: Int64
    var exportTime: String
    var appVersion: String
    var favoritesCount: Int
    var recentCount: Int
    var collectionsCount: Int
    var collectionSongsCount: Int
    var boundPlaylistsCount: Int
    var listeningTotalSeconds: Int64
    var lyricCustomizationsCount: Int
    var hasSettings: Bool
    var cookiesCount: Int
}

enum DownloadStatusKind: String, Codable, CaseIterable {
    case queued = "QUEUED"
    case resolving = "RESOLVING"
    case downloading = "DOWNLOADING"
    case decrypting = "DECRYPTING"
    case tagging = "TAGGING"
    case syncingWebDav = "SYNCING_WEBDAV"
    case completed = "COMPLETED"
    case completedWithWarning = "COMPLETED_WITH_WARNING"
    case skipped = "SKIPPED"
    case failed = "FAILED"
    case cancelled = "CANCELLED"

    var label: String {
        switch self {
        case .queued: return "排队中"
        case .resolving: return "解析音质"
        case .downloading: return "下载中"
        case .decrypting: return "解密处理"
        case .tagging: return "写入封面与标签"
        case .syncingWebDav: return "同步 WebDAV"
        case .completed: return "已完成"
        case .completedWithWarning: return "已完成(有提示)"
        case .skipped: return "本地已存在"
        case .failed: return "失败"
        case .cancelled: return "已暂停/取消"
        }
    }

    var isActive: Bool {
        switch self {
        case .queued, .resolving, .downloading, .decrypting, .tagging, .syncingWebDav:
            return true
        case .completed, .completedWithWarning, .skipped, .failed, .cancelled:
            return false
        }
    }

    var isPlayable: Bool {
        switch self {
        case .completed, .completedWithWarning, .skipped:
            return true
        default:
            return false
        }
    }
}

struct DownloadTaskDTO: Codable, Identifiable, Hashable {
    var id: String
    var song: SongDTO
    var requestedQuality: String
    var status: String
    var progress: Double
    var bytesDownloaded: Int64
    var totalBytes: Int64
    var savedPath: String
    var savedUri: String
    var lyricPath: String
    var ext: String
    var resolvedBitrate: Int
    var resolvedSource: String
    var qualityBadge: String
    var message: String
    var warning: String
    var createdAt: Int64

    enum CodingKeys: String, CodingKey {
        case id, song, requestedQuality, status, progress, bytesDownloaded, totalBytes
        case savedPath, savedUri, lyricPath, ext, resolvedBitrate, resolvedSource, qualityBadge
        case message, warning, createdAt
    }

    init(
        id: String,
        song: SongDTO,
        requestedQuality: String,
        status: String,
        progress: Double,
        bytesDownloaded: Int64,
        totalBytes: Int64,
        savedPath: String,
        savedUri: String,
        lyricPath: String,
        ext: String,
        resolvedBitrate: Int = 0,
        resolvedSource: String = "",
        qualityBadge: String = "",
        message: String,
        warning: String,
        createdAt: Int64
    ) {
        self.id = id
        self.song = song
        self.requestedQuality = requestedQuality
        self.status = status
        self.progress = progress
        self.bytesDownloaded = bytesDownloaded
        self.totalBytes = totalBytes
        self.savedPath = savedPath
        self.savedUri = savedUri
        self.lyricPath = lyricPath
        self.ext = ext
        self.resolvedBitrate = resolvedBitrate
        self.resolvedSource = resolvedSource
        self.qualityBadge = qualityBadge
        self.message = message
        self.warning = warning
        self.createdAt = createdAt
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        song = try c.decode(SongDTO.self, forKey: .song)
        requestedQuality = try c.decodeIfPresent(String.self, forKey: .requestedQuality) ?? "auto"
        status = try c.decodeIfPresent(String.self, forKey: .status) ?? DownloadStatusKind.cancelled.rawValue
        progress = try c.decodeIfPresent(Double.self, forKey: .progress) ?? 0
        bytesDownloaded = try c.decodeIfPresent(Int64.self, forKey: .bytesDownloaded) ?? 0
        totalBytes = try c.decodeIfPresent(Int64.self, forKey: .totalBytes) ?? 0
        savedPath = try c.decodeIfPresent(String.self, forKey: .savedPath) ?? ""
        savedUri = try c.decodeIfPresent(String.self, forKey: .savedUri) ?? ""
        lyricPath = try c.decodeIfPresent(String.self, forKey: .lyricPath) ?? ""
        ext = try c.decodeIfPresent(String.self, forKey: .ext) ?? ""
        resolvedBitrate = try c.decodeIfPresent(Int.self, forKey: .resolvedBitrate) ?? 0
        resolvedSource = try c.decodeIfPresent(String.self, forKey: .resolvedSource) ?? ""
        qualityBadge = try c.decodeIfPresent(String.self, forKey: .qualityBadge) ?? ""
        message = try c.decodeIfPresent(String.self, forKey: .message) ?? ""
        warning = try c.decodeIfPresent(String.self, forKey: .warning) ?? ""
        createdAt = try c.decodeIfPresent(Int64.self, forKey: .createdAt) ?? 0
    }

    var statusKind: DownloadStatusKind {
        DownloadStatusKind(rawValue: status.uppercased()) ?? .cancelled
    }

    var statusLabel: String { statusKind.label }
    var isActive: Bool { statusKind.isActive }
    var isPlayable: Bool { statusKind.isPlayable }

    var displayQualityBadge: String {
        if !qualityBadge.isEmpty { return qualityBadge }
        let cleanExt = ext.uppercased()
        if resolvedBitrate > 0 {
            let brText = resolvedBitrate >= 1000
                ? "\(resolvedBitrate)k"
                : "\(resolvedBitrate)k"
            if cleanExt == "FLAC" || cleanExt == "WAV" || resolvedBitrate >= 600 {
                return "无损 \(cleanExt.isEmpty ? "FLAC" : cleanExt) · \(brText)"
            }
            if resolvedBitrate >= 300 {
                return "高品 \(cleanExt.isEmpty ? "MP3" : cleanExt) · \(brText)"
            }
            return cleanExt.isEmpty ? brText : "\(cleanExt) · \(brText)"
        }
        return cleanExt
    }

    var progressFraction: Double {
        if isPlayable { return 1.0 }
        if progress > 0 { return min(1.0, max(0.0, progress)) }
        if totalBytes > 0 { return min(1.0, max(0.0, Double(bytesDownloaded) / Double(totalBytes))) }
        return 0.0
    }

    var byteProgressText: String {
        let dlMb = Double(bytesDownloaded) / 1024.0 / 1024.0
        if totalBytes > 0 {
            let totalMb = Double(totalBytes) / 1024.0 / 1024.0
            return String(format: "%.1f / %.1f MB", dlMb, totalMb)
        }
        if bytesDownloaded > 0 {
            return String(format: "%.1f MB", dlMb)
        }
        return ""
    }
}

struct LocalAudioMatchDTO: Codable, Hashable {
    var uri: String
    var path: String
    var ext: String
    var size: Int64
    var bitrate: Int
    var lyricPath: String
}

struct FinalizedDownloadDTO: Codable, Hashable {
    var path: String
    var ext: String
    var size: Int64
    var embedded: Bool
    var lyricPath: String
}
