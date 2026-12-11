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

    var durationText: String {
        guard duration > 0 else { return "--:--" }
        let total = duration >= 10_000 ? (duration / 1000) : duration
        return String(format: "%d:%02d", total / 60, total % 60)
    }

    var sizeText: String {
        guard size > 0 else { return "" }
        let mb = Double(size) / 1024.0 / 1024.0
        return mb >= 1 ? String(format: "%.1f MB", mb) : String(format: "%.0f KB", Double(size) / 1024.0)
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

struct StreamDTO: Codable, Hashable {
    var url: String
    var ext: String
    var bitrate: Int
    var size: Int64
    var encryptedMode: String
    var decryptKey: String
    var preview: Bool
    var headers: [String: String]

    var isEncrypted: Bool { !encryptedMode.isEmpty }
    var isPreview: Bool { preview }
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

    var id: Int64 { startMs }
}

struct LyricsDTO: Codable {
    var lines: [LyricLineDTO]
    var rawLrc: String
    var isEmpty: Bool

    /// 与 Kotlin `ParsedLyrics.activeLineIndex` 同样的二分查找
    func activeLineIndex(at positionMs: Int64) -> Int {
        guard !lines.isEmpty else { return -1 }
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
    var message: String
    var warning: String
    var createdAt: Int64

    enum CodingKeys: String, CodingKey {
        case id, song, requestedQuality, status, progress, bytesDownloaded, totalBytes
        case savedPath, savedUri, lyricPath, ext, message, warning, createdAt
    }

    var statusKind: DownloadStatusKind {
        DownloadStatusKind(rawValue: status.uppercased()) ?? .cancelled
    }

    var statusLabel: String { statusKind.label }
    var isActive: Bool { statusKind.isActive }
    var isPlayable: Bool { statusKind.isPlayable }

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
