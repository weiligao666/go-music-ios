import Foundation
import SwiftUI

/// 全局状态：跨页面数据源 + 动作入口（对齐安卓 v1.8.0 ~ v1.8.9）。
@MainActor
final class AppStore: ObservableObject {
    let core = MusicCore.shared
    let player = PlayerEngine()
    let downloads = DownloadManager.shared
    let localAudio = LocalAudioStore.shared

    @Published private(set) var sources: [MusicSourceDTO] = []
    @Published private(set) var qualities: [QualityDTO] = []
    @Published private(set) var sortOrders: [SortOrderDTO] = []
    @Published private(set) var settings: [String: Any] = [:]
    @Published private(set) var favorites: [SongDTO] = []
    @Published private(set) var recentPlayed: [SongDTO] = []
    @Published private(set) var collections: [CollectionDTO] = []
    @Published private(set) var boundPlaylists: [PlaylistDTO] = []
    @Published private(set) var cookies: [String: String] = [:]
    @Published private(set) var listeningStats: [String: Any] = [:]

    @Published var searchText: String = ""
    @Published private(set) var searchResults: [SongDTO] = []
    @Published private(set) var isSearching = false
    @Published private(set) var searchError: String?
    @Published var statusText: String?

    @Published var showPlayerSheet = false
    @Published var showNowPlaying = true
    @Published var showSearchPage = false
    @Published var selectedTab: Int = 0
    @Published var showLaunchSplash = true

    private var searchTask: Task<Void, Never>?
    private var toastClearTask: Task<Void, Never>?
    private var didBootstrap = false

    init() {
        player.onTrackRecorded = { [weak self] in
            self?.reloadLibrary()
        }
    }

    // MARK: - 启动与开屏自动播放（v1.8.6）

    func bootstrap() {
        guard !didBootstrap else { return }
        didBootstrap = true
        downloads.bootstrapIfNeeded()
        player.restoreSavedState()
        localAudio.refresh()

        Task {
            do {
                sources = try core.sources()
                qualities = try core.qualities()
                sortOrders = (try? core.sortOrders()) ?? []
                settings = try core.settings()
                cookies = try core.cookies()
                reloadLibrary()
                if !splashAnimationEnabled {
                    showLaunchSplash = false
                    onLaunchSplashFinished()
                }
            } catch {
                showToast(error.localizedDescription)
            }
            // 后台静默预热精选英文播客 RSS/Episodes，点进发现页秒开
            await core.prewarmPodcasts(count: 3)
        }
    }

    func onLaunchSplashFinished() {
        showLaunchSplash = false
        guard autoPlayOnLaunch else { return }
        Task {
            // 等待初始库数据到位
            if favorites.isEmpty && recentPlayed.isEmpty && localAudio.songs.isEmpty {
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            let started = player.resumeOrAutoStartIfIdle(
                fallbackCandidates: [recentPlayed, favorites, localAudio.songs]
            )
            if !started && !player.isPlaying && !player.isLoading && NetworkMonitor.shared.isConnected {
                // 若完全是新用户无历史/收藏/本地文件，自动拉取发现首榜首曲起播
                if let tops = try? await core.topLists(sourceId: "netease"),
                   let firstTop = tops.first,
                   let songs = try? await core.topListSongs(sourceId: "netease", topListId: firstTop.id, limit: 30),
                   !songs.isEmpty,
                   !player.isPlaying, !player.isLoading {
                    player.playQueue(songs, startIndex: 0)
                }
            }
        }
    }

    func reloadLibrary() {
        favorites = (try? core.favorites()) ?? []
        recentPlayed = (try? core.recentPlayed()) ?? []
        collections = (try? core.collections()) ?? []
        boundPlaylists = (try? core.boundPlaylists()) ?? []
        listeningStats = (try? core.listenStatsRaw()) ?? [:]
    }

    func showToast(_ message: String) {
        statusText = message
        toastClearTask?.cancel()
        toastClearTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled else { return }
            if self?.statusText == message {
                self?.statusText = nil
            }
        }
    }

    // MARK: - 设置项

    var defaultQuality: String {
        (settings["defaultQuality"] as? String) ?? "auto"
    }

    var separateNetworkQuality: Bool {
        (settings["separateNetworkQuality"] as? Bool) ?? false
    }

    var wifiQuality: String {
        (settings["wifiPlayQuality"] as? String) ?? "flac"
    }

    var cellularQuality: String {
        (settings["cellularPlayQuality"] as? String) ?? "320"
    }

    var autoSwitchSource: Bool {
        (settings["autoSwitchSource"] as? Bool) ?? true
    }

    var allowPreviewDownload: Bool {
        (settings["allowPreviewDownload"] as? Bool) ?? false
    }

    var autoPlayOnLaunch: Bool {
        (settings["autoPlayOnLaunch"] as? Bool) ?? true
    }

    var splashAnimationEnabled: Bool {
        if UserDefaults.standard.object(forKey: "gm_splash_enabled") == nil { return true }
        return UserDefaults.standard.bool(forKey: "gm_splash_enabled")
    }

    func setSplashAnimationEnabled(_ enabled: Bool) {
        UserDefaults.standard.set(enabled, forKey: "gm_splash_enabled")
        objectWillChange.send()
    }

    var themeMode: String {
        (settings["themeMode"] as? String) ?? "system"
    }

    var preferredColorScheme: ColorScheme? {
        switch themeMode.lowercased() {
        case "light": return .light
        case "dark": return .dark
        default: return nil
        }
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
        if ids.isEmpty { ids.insert(sourceId) }
        updateSettings(["selectedSearchSources": Array(ids)])
    }

    func updateSettings(_ patch: [String: Any]) {
        do {
            try core.patchSettings(patch)
            settings = try core.settings()
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func setCookie(sourceId: String, cookie: String) {
        do {
            try core.setCookie(sourceId: sourceId, cookie: cookie)
            cookies = (try? core.cookies()) ?? [:]
            showToast("已保存 \(sourceId) 的登录信息")
        } catch {
            showToast(error.localizedDescription)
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

    // MARK: - 播放、队列、下载、本地音频删除与收藏

    func play(_ song: SongDTO, inQueue: [SongDTO]? = nil, openPlayer: Bool = true) {
        player.play(song: song, inQueue: inQueue)
        if openPlayer {
            showPlayerSheet = true
            showNowPlaying = true
        }
    }

    func playQueue(_ songs: [SongDTO], startIndex: Int = 0, openPlayer: Bool = true) {
        guard !songs.isEmpty else { return }
        player.playQueue(songs, startIndex: startIndex)
        if openPlayer {
            showPlayerSheet = true
            showNowPlaying = true
        }
    }

    func download(_ song: SongDTO) {
        showToast(downloads.enqueue(song: song))
    }

    func downloadAll(_ songs: [SongDTO]) {
        let added = downloads.enqueueBatch(songs: songs)
        showToast(added > 0 ? "已加入 \(added) 首歌曲到下载队列" : "所选歌曲已在下载队列中")
    }

    func downloadState(for song: SongDTO) -> DownloadTaskDTO? {
        downloads.tasks.first { $0.song.uniqueKey == song.uniqueKey }
    }

    @discardableResult
    func deleteLocalSongs(_ songs: [SongDTO]) -> LocalDeleteResultDTO {
        let res = localAudio.delete(
            songs: songs,
            player: player,
            downloads: downloads,
            onLibraryMutated: { [weak self] in
                self?.reloadLibrary()
            }
        )
        showToast(res.toast)
        return res
    }

    func isFavorite(_ song: SongDTO) -> Bool {
        favorites.contains { $0.uniqueKey == song.uniqueKey }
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
            showToast("已加入歌单")
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func createCollection(named name: String, songs: [SongDTO] = []) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        do {
            _ = try core.createCollection(name: trimmed, songs: songs)
            collections = (try? core.collections()) ?? []
            showToast("已创建歌单「\(trimmed)」")
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func renameCollection(_ collection: CollectionDTO, to newName: String) {
        let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        do {
            try core.renameCollection(collectionId: collection.id, newName: trimmed)
            collections = (try? core.collections()) ?? []
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func deleteCollection(_ collection: CollectionDTO) {
        do {
            try core.deleteCollection(collectionId: collection.id)
            collections = (try? core.collections()) ?? []
        } catch {
            showToast(error.localizedDescription)
        }
    }

    // MARK: - RSS 播客订阅与歌单绑定

    func isBoundPlaylist(sourceId: String, playlistId: String) -> Bool {
        boundPlaylists.contains { $0.source == sourceId && $0.id == playlistId }
    }

    func subscribeBoundPlaylist(_ playlist: PlaylistDTO) {
        do {
            boundPlaylists = try core.addBoundPlaylist(playlist)
            showToast(playlist.source == "podcast" ? "已订阅播客：\(playlist.name)" : "已收藏歌单：\(playlist.name)")
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func unsubscribeBoundPlaylist(sourceId: String, playlistId: String) {
        do {
            boundPlaylists = try core.removeBoundPlaylist(sourceId: sourceId, playlistId: playlistId)
            showToast("已取消订阅")
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func bindPlaylistFromLink(_ raw: String, preferredSource: String = "") async -> PlaylistDetailDTO? {
        do {
            if let detail = try await core.bindPlaylistFromLink(raw, preferredSource: preferredSource) {
                reloadLibrary()
                showToast("已订阅：\(detail.playlist.name)")
                return detail
            }
            showToast("未能识别该链接，请检查是否为有效 RSS / Apple Podcasts / 平台歌单链接")
            return nil
        } catch {
            showToast(error.localizedDescription)
            return nil
        }
    }

    // MARK: - 链接解析

    func parseLink(_ raw: String) async -> ParsedLinkDTO? {
        do {
            return try await core.parseLink(raw)
        } catch {
            showToast(error.localizedDescription)
            return nil
        }
    }
}
