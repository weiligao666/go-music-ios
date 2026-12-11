import Foundation
import SwiftUI

/// 全局状态：所有界面共用的数据源 + 动作入口。
/// 这里只放「跨页面」的东西，页面私有状态留在各自 View 里。
@MainActor
final class AppStore: ObservableObject {
    let core = MusicCore.shared
    let player = PlayerEngine()
    let downloads = DownloadManager.shared

    @Published private(set) var sources: [MusicSourceDTO] = []
    @Published private(set) var qualities: [QualityDTO] = []
    @Published private(set) var settings: [String: Any] = [:]
    @Published private(set) var favorites: [SongDTO] = []
    @Published private(set) var recentPlayed: [SongDTO] = []
    @Published private(set) var collections: [CollectionDTO] = []
    @Published private(set) var cookies: [String: String] = [:]
    @Published private(set) var listeningStats: [String: Any] = [:]

    @Published var searchText: String = ""
    @Published private(set) var searchResults: [SongDTO] = []
    @Published private(set) var isSearching = false
    @Published private(set) var searchError: String?
    @Published var statusText: String?

    @Published var showPlayerSheet = false

    private var searchTask: Task<Void, Never>?

    // MARK: - 启动

    func bootstrap() {
        downloads.bootstrapIfNeeded()
        Task {
            do {
                sources = try core.sources()
                qualities = try core.qualities()
                settings = try core.settings()
                cookies = try core.cookies()
                reloadLibrary()
            } catch {
                statusText = error.localizedDescription
            }
        }
    }

    func reloadLibrary() {
        favorites = (try? core.favorites()) ?? []
        recentPlayed = (try? core.recentPlayed()) ?? []
        collections = (try? core.collections()) ?? []
        listeningStats = (try? core.listenStatsRaw()) ?? [:]
    }

    // MARK: - 设置

    var defaultQuality: String {
        (settings["defaultQuality"] as? String) ?? "auto"
    }

    var audioCacheMaxMb: Int {
        (settings["audioCacheMaxMb"] as? Int) ?? 256
    }

    var preferLocalDownloadedPlayback: Bool {
        (settings["preferLocalDownloadedPlayback"] as? Bool) ?? true
    }

    var wifiOnlyDownload: Bool {
        (settings["wifiOnlyDownload"] as? Bool) ?? false
    }

    var embedMetadata: Bool {
        (settings["embedMetadata"] as? Bool) ?? true
    }

    var exportLyricsLrc: Bool {
        (settings["exportLyricsLrc"] as? Bool) ?? true
    }

    var skipExistingFiles: Bool {
        (settings["skipExistingFiles"] as? Bool) ?? true
    }

    var maxConcurrentDownloads: Int {
        min(5, max(1, (settings["maxConcurrentDownloads"] as? Int) ?? 3))
    }

    var enabledSourceIds: Set<String> {
        if let ids = settings["selectedSearchSources"] as? [String], !ids.isEmpty { return Set(ids) }
        return Set(sources.filter(\.defaultEnabled).map(\.id))
    }

    func setDefaultQuality(_ qualityId: String) {
        updateSettings(["defaultQuality": qualityId])
    }

    func setAudioCacheMaxMb(_ mb: Int) {
        let clamped = max(64, mb)
        updateSettings(["audioCacheMaxMb": clamped])
        AudioCacheStore.shared.trimToLimit(maxMegabytes: clamped)
    }

    func setSourceEnabled(_ sourceId: String, enabled: Bool) {
        var ids = enabledSourceIds
        if enabled { ids.insert(sourceId) } else { ids.remove(sourceId) }
        // 至少留一个，否则搜索会往回落到默认源，行为很迷惑
        if ids.isEmpty { ids.insert(sourceId) }
        updateSettings(["selectedSearchSources": Array(ids)])
    }

    func updateSettings(_ patch: [String: Any]) {
        do {
            try core.patchSettings(patch)
            settings = try core.settings()
        } catch {
            statusText = error.localizedDescription
        }
    }

    func setCookie(sourceId: String, cookie: String) {
        do {
            try core.setCookie(sourceId: sourceId, cookie: cookie)
            cookies = (try? core.cookies()) ?? [:]
            statusText = "已保存 \(sourceId) 的登录信息"
        } catch {
            statusText = error.localizedDescription
        }
    }

    // MARK: - 搜索

    func scheduleSearch() {
        searchTask?.cancel()
        let keyword = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !keyword.isEmpty else {
            searchResults = []
            searchError = nil
            return
        }
        searchTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 350_000_000)
            guard !Task.isCancelled else { return }
            await self?.runSearch(keyword)
        }
    }

    func runSearch(_ keyword: String) async {
        isSearching = true
        searchError = nil
        defer { isSearching = false }
        do {
            let ids = Array(enabledSourceIds)
            searchResults = try await core.searchSongs(
                keyword: keyword,
                sources: ids,
                limitPerSource: 20,
                page: 0
            )
            _ = try core.addSearchHistory(keyword)
        } catch {
            searchError = error.localizedDescription
            searchResults = []
        }
    }

    var searchHistory: [String] {
        (try? core.searchHistory()) ?? []
    }

    func clearSearchHistory() {
        try? core.clearSearchHistory()
        objectWillChange.send()
    }

    // MARK: - 播放、下载与收藏

    func play(_ song: SongDTO) {
        player.play(song: song)
        try? core.recordPlayed(song: song)
        showPlayerSheet = true
        reloadLibrary()
    }

    func download(_ song: SongDTO) {
        statusText = downloads.enqueue(song: song)
    }

    func downloadAll(_ songs: [SongDTO]) {
        let added = downloads.enqueueBatch(songs: songs)
        statusText = added > 0 ? "已加入 \(added) 首歌曲到下载队列" : "所选歌曲已在下载队列中"
    }

    func downloadState(for song: SongDTO) -> DownloadTaskDTO? {
        downloads.tasks.first { $0.song.uniqueKey == song.uniqueKey }
    }

    func isFavorite(_ song: SongDTO) -> Bool {
        (try? core.isFavorite(song: song)) ?? false
    }

    @discardableResult
    func toggleFavorite(_ song: SongDTO) -> Bool {
        let nowFavorite = (try? core.toggleFavorite(song: song))?.favorite ?? false
        favorites = (try? core.favorites()) ?? []
        return nowFavorite
    }

    func addToCollection(_ song: SongDTO, collectionId: Int64) {
        do {
            _ = try core.addSongsToCollection(collectionId: collectionId, songs: [song])
            collections = (try? core.collections()) ?? []
            statusText = "已加入歌单"
        } catch {
            statusText = error.localizedDescription
        }
    }

    func createCollection(named name: String) {
        guard !name.isEmpty else { return }
        do {
            _ = try core.createCollection(name: name, songs: [])
            collections = (try? core.collections()) ?? []
        } catch {
            statusText = error.localizedDescription
        }
    }

    func deleteCollection(_ collection: CollectionDTO) {
        do {
            try core.deleteCollection(collectionId: collection.id)
            collections = (try? core.collections()) ?? []
        } catch {
            statusText = error.localizedDescription
        }
    }

    // MARK: - 链接解析

    func parseLink(_ raw: String) async -> ParsedLinkDTO? {
        do {
            return try await core.parseLink(raw)
        } catch {
            statusText = error.localizedDescription
            return nil
        }
    }
}
