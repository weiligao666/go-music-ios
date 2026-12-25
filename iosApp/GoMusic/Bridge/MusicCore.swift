import Foundation
@preconcurrency import GoMusicCore

/// Kotlin `IosBridge` 的 Swift 门面。
///
/// 设计约定：
/// - 所有 Kotlin 调用都过 `Bridge` 解包信封，UI 层只拿到 DTO 或 `Error`；
/// - Kotlin `Int` 在 Swift 里是 `Int32`、`Long` 是 `Int64`，这里统一收成 `Int` / `Int64` 再转换；
/// - Kotlin 侧内部自带锁，这里用 `@unchecked Sendable` 而不是 actor，避免每个 await 都跨 executor 抖动。
final class MusicCore: @unchecked Sendable {
    static let shared = MusicCore()

    private let bridge: IosBridge
    /// 沙盒内核心数据的根目录（prefs.json / cookies.json / library/）
    let storageRoot: URL
    /// iOS「文件」App 可见的下载目录（Documents/Music），已标记跳过 iCloud 备份避免撑爆免费空间
    let musicDirectory: URL
    let documentsDirectory: URL

    private init() {
        let fm = FileManager.default
        let support = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        let root = support.appendingPathComponent("GoMusic", isDirectory: true)
        try? fm.createDirectory(at: root, withIntermediateDirectories: true)

        let docs = fm.urls(for: .documentDirectory, in: .userDomainMask).first
            ?? root.appendingPathComponent("Documents", isDirectory: true)
        var musicDir = docs.appendingPathComponent("Music", isDirectory: true)
        try? fm.createDirectory(at: musicDir, withIntermediateDirectories: true)
        var rv = URLResourceValues()
        rv.isExcludedFromBackup = true
        try? musicDir.setResourceValues(rv)

        storageRoot = root
        documentsDirectory = docs
        musicDirectory = musicDir
        bridge = IosBridge(storageRootPath: root.path)
    }

    var offlineSearchDirectories: [String] {
        [musicDirectory.path, documentsDirectory.path]
    }

    // MARK: - 静态元数据

    func sources() throws -> [MusicSourceDTO] {
        try Bridge.optionalArray(bridge.sourcesJson(), as: MusicSourceDTO.self)
    }

    func qualities() throws -> [QualityDTO] {
        try Bridge.optionalArray(bridge.qualitiesJson(), as: QualityDTO.self)
    }

    func sortOrders() throws -> [SortOrderDTO] {
        try Bridge.optionalArray(bridge.sortOrdersJson(), as: SortOrderDTO.self)
    }

    // MARK: - 设置

    func settings() throws -> [String: Any] {
        try Bridge.settingsDictionary(bridge.settingsJson())
    }

    func patchSettings(_ patch: [String: Any]) throws {
        var current = try settings()
        for (key, value) in patch { current[key] = value }
        let data = try JSONSerialization.data(withJSONObject: current, options: [])
        guard let text = String(data: data, encoding: .utf8) else { throw BridgeError.notUtf8 }
        _ = try Bridge.payload(bridge.saveSettingsJson(rawJson: text))
    }

    // MARK: - 搜索

    func searchSongs(keyword: String, sources: [String], limitPerSource: Int = 20, page: Int = 0) async throws -> [SongDTO] {
        let ids = Self.jsonStringArray(sources)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.searchSongsJson(
                keyword: keyword,
                sourceIdsJson: ids,
                limitPerSource: Int32(limitPerSource),
                page: Int32(page),
                completionHandler: completion
            )
        }
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    func searchPlaylists(keyword: String, sources: [String], limitPerSource: Int = 20, page: Int = 0) async throws -> [PlaylistDTO] {
        let ids = Self.jsonStringArray(sources)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.searchPlaylistsJson(
                keyword: keyword,
                sourceIdsJson: ids,
                limitPerSource: Int32(limitPerSource),
                page: Int32(page),
                completionHandler: completion
            )
        }
        return try Bridge.optionalArray(raw, as: PlaylistDTO.self)
    }

    func searchAlbums(keyword: String, sources: [String], limitPerSource: Int = 20, page: Int = 0) async throws -> [PlaylistDTO] {
        let ids = Self.jsonStringArray(sources)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.searchAlbumsJson(
                keyword: keyword,
                sourceIdsJson: ids,
                limitPerSource: Int32(limitPerSource),
                page: Int32(page),
                completionHandler: completion
            )
        }
        return try Bridge.optionalArray(raw, as: PlaylistDTO.self)
    }

    // MARK: - 详情 / 榜单 / 播客

    func playlistDetail(sourceId: String, playlistId: String) async throws -> PlaylistDetailDTO? {
        let raw: String = try await kotlinAwait { completion in
            self.bridge.playlistDetailJson(sourceId: sourceId, playlistId: playlistId, completionHandler: completion)
        }
        return try Bridge.decodeOptional(raw, as: PlaylistDetailDTO.self)
    }

    func albumDetail(sourceId: String, albumId: String) async throws -> PlaylistDetailDTO? {
        let raw: String = try await kotlinAwait { completion in
            self.bridge.albumDetailJson(sourceId: sourceId, albumId: albumId, completionHandler: completion)
        }
        return try Bridge.decodeOptional(raw, as: PlaylistDetailDTO.self)
    }

    func topLists(sourceId: String) async throws -> [TopListDTO] {
        let raw: String = try await kotlinAwait { completion in
            self.bridge.topListsJson(sourceId: sourceId, completionHandler: completion)
        }
        return try Bridge.optionalArray(raw, as: TopListDTO.self)
    }

    func topListSongs(sourceId: String, topListId: String, limit: Int = 200) async throws -> [SongDTO] {
        let raw: String = try await kotlinAwait { completion in
            self.bridge.topListSongsJson(
                sourceId: sourceId,
                topListId: topListId,
                limit: Int32(limit),
                completionHandler: completion
            )
        }
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    func categories(sourceId: String) async throws -> [CategoryDTO] {
        let raw: String = try await kotlinAwait { completion in
            self.bridge.categoriesJson(sourceId: sourceId, completionHandler: completion)
        }
        return try Bridge.optionalArray(raw, as: CategoryDTO.self)
    }

    func categoryPlaylists(sourceId: String, categoryId: String, page: Int = 0, limit: Int = 30) async throws -> [PlaylistDTO] {
        let raw: String = try await kotlinAwait { completion in
            self.bridge.categoryPlaylistsJson(
                sourceId: sourceId,
                categoryId: categoryId,
                page: Int32(page),
                limit: Int32(limit),
                completionHandler: completion
            )
        }
        return try Bridge.optionalArray(raw, as: PlaylistDTO.self)
    }

    func userPlaylists(sourceId: String) async throws -> [PlaylistDTO] {
        let raw: String = try await kotlinAwait { completion in
            self.bridge.userPlaylistsJson(sourceId: sourceId, completionHandler: completion)
        }
        return try Bridge.optionalArray(raw, as: PlaylistDTO.self)
    }

    func prewarmPodcasts(count: Int = 3) async {
        do {
            let _: String = try await kotlinAwait { completion in
                self.bridge.prewarmPodcastsJson(count: Int32(count), completionHandler: completion)
            }
        } catch {
            // 预热失败静默忽略
        }
    }

    // MARK: - 播放地址 / 双语歌词 / 调词

    func resolveStream(song: SongDTO, qualityId: String, allowCrossSource: Bool = true, forceRefresh: Bool = false) async throws -> ResolvedTrackDTO? {
        let songJson = try Self.jsonString(song)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.resolveStreamJson(
                songJson: songJson,
                qualityId: qualityId,
                allowCrossSource: allowCrossSource,
                forceRefresh: forceRefresh,
                completionHandler: completion
            )
        }
        return try Bridge.decodeOptional(raw, as: ResolvedTrackDTO.self)
    }

    func lyrics(song: SongDTO) async throws -> LyricsDTO {
        let songJson = try Self.jsonString(song)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.lyricsJson(songJson: songJson, completionHandler: completion)
        }
        return try Bridge.decode(raw, as: LyricsDTO.self)
    }

    func lyricsFast(song: SongDTO) async throws -> LyricsDTO {
        let songJson = try Self.jsonString(song)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.lyricsFastJson(songJson: songJson, completionHandler: completion)
        }
        return try Bridge.decode(raw, as: LyricsDTO.self)
    }

    func translateLyrics(_ lyrics: LyricsDTO, cacheId: String) async throws -> LyricsDTO {
        let rawLyrics = try Self.jsonString(lyrics)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.translateLyricsJson(
                rawLyricsJson: rawLyrics,
                cacheId: cacheId,
                completionHandler: completion
            )
        }
        return try Bridge.decode(raw, as: LyricsDTO.self)
    }

    func lyricCandidates(keyword: String, limitPerSource: Int = 8) async throws -> [SongDTO] {
        let raw: String = try await kotlinAwait { completion in
            self.bridge.searchLyricCandidatesJson(
                keyword: keyword,
                limitPerSource: Int32(limitPerSource),
                completionHandler: completion
            )
        }
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    func lyricOffsetInfo(songKey: String) throws -> LyricOffsetInfoDTO {
        try Bridge.decode(bridge.lyricOffsetMsJson(songKey: songKey), as: LyricOffsetInfoDTO.self)
    }

    func setLyricOffsetMs(songKey: String, offsetMs: Int64) throws {
        _ = try Bridge.payload(bridge.setLyricOffsetMs(songKey: songKey, offsetMs: offsetMs))
    }

    func setLyricOverride(songKey: String, targetSong: SongDTO) throws {
        _ = try Bridge.payload(
            bridge.setLyricOverrideJson(songKey: songKey, targetSongJson: try Self.jsonString(targetSong))
        )
    }

    func clearLyricOverride(songKey: String) throws {
        _ = try Bridge.payload(bridge.clearLyricOverride(songKey: songKey))
    }

    func heartSongs(seed: SongDTO, excluded: [SongDTO], limit: Int = 20) async throws -> [SongDTO] {
        let seedJson = try Self.jsonString(seed)
        let excludedJson = try Self.jsonArray(excluded)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.heartJson(
                seedJson: seedJson,
                excludedJson: excludedJson,
                limit: Int32(limit),
                completionHandler: completion
            )
        }
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    // MARK: - 链接解析 & RSS 订阅

    func parseLink(_ raw: String) async throws -> ParsedLinkDTO? {
        let text: String = try await kotlinAwait { completion in
            self.bridge.parseLinkJson(rawInput: raw, completionHandler: completion)
        }
        return try Bridge.decodeOptional(text, as: ParsedLinkDTO.self)
    }

    func parsePlaylistLink(_ raw: String, preferredSource: String = "") async throws -> PlaylistDetailDTO? {
        let text: String = try await kotlinAwait { completion in
            self.bridge.parsePlaylistLinkJson(
                rawInput: raw,
                preferredSourceId: preferredSource,
                completionHandler: completion
            )
        }
        return try Bridge.decodeOptional(text, as: PlaylistDetailDTO.self)
    }

    func bindPlaylistFromLink(_ raw: String, preferredSource: String = "") async throws -> PlaylistDetailDTO? {
        let text: String = try await kotlinAwait { completion in
            self.bridge.bindPlaylistFromLinkJson(
                rawInput: raw,
                preferredSourceId: preferredSource,
                completionHandler: completion
            )
        }
        return try Bridge.decodeOptional(text, as: PlaylistDetailDTO.self)
    }

    func boundPlaylists() throws -> [PlaylistDTO] {
        try Bridge.optionalArray(bridge.boundPlaylistsJson(), as: PlaylistDTO.self)
    }

    @discardableResult
    func addBoundPlaylist(_ playlist: PlaylistDTO) throws -> [PlaylistDTO] {
        let raw = bridge.addBoundPlaylistJson(playlistJson: try Self.jsonString(playlist))
        return try Bridge.optionalArray(raw, as: PlaylistDTO.self)
    }

    @discardableResult
    func removeBoundPlaylist(sourceId: String, playlistId: String) throws -> [PlaylistDTO] {
        let raw = bridge.removeBoundPlaylistJson(sourceId: sourceId, playlistId: playlistId)
        return try Bridge.optionalArray(raw, as: PlaylistDTO.self)
    }

    // MARK: - 登录

    func qrLogin(sourceId: String) async throws -> QRLoginSessionDTO? {
        let text: String = try await kotlinAwait { completion in
            self.bridge.qrCreateJson(sourceId: sourceId, completionHandler: completion)
        }
        return try Bridge.decodeOptional(text, as: QRLoginSessionDTO.self)
    }

    func checkQrLogin(sourceId: String, key: String) async throws -> QRLoginResultDTO? {
        let text: String = try await kotlinAwait { completion in
            self.bridge.qrCheckJson(sourceId: sourceId, key: key, completionHandler: completion)
        }
        return try Bridge.decodeOptional(text, as: QRLoginResultDTO.self)
    }

    func webLoginSpec(sourceId: String) throws -> WebLoginSpecDTO? {
        try Bridge.decodeOptional(bridge.webLoginSpecJson(sourceId: sourceId), as: WebLoginSpecDTO.self)
    }

    func classifyWebLoginUrl(_ url: String) throws -> WebLoginActionDTO? {
        try Bridge.decodeOptional(bridge.classifyWebLoginUrlJson(rawUrl: url), as: WebLoginActionDTO.self)
    }

    func commitWebLoginCookies(sourceId: String, cookieHeaders: [String]) throws -> WebLoginCookieResultDTO? {
        try Bridge.decodeOptional(
            bridge.commitWebLoginCookiesJson(sourceId: sourceId, rawCookieHeadersJson: Self.jsonStringArray(cookieHeaders)),
            as: WebLoginCookieResultDTO.self
        )
    }

    func setCookie(sourceId: String, cookie: String) throws {
        _ = try Bridge.payload(bridge.setCookie(sourceId: sourceId, cookie: cookie))
    }

    func cookies() throws -> [String: String] {
        guard let payload = try Bridge.payload(bridge.cookiesJson()) as? [String: Any] else { return [:] }
        var out: [String: String] = [:]
        for (key, value) in payload { out[key] = (value as? String) ?? "" }
        return out
    }

    // MARK: - 收藏 / 歌单 / 历史

    func favorites() throws -> [SongDTO] {
        try Bridge.optionalArray(bridge.favoritesJson(), as: SongDTO.self)
    }

    func toggleFavorite(song: SongDTO) throws -> FavoriteToggleDTO {
        let raw = bridge.toggleFavoriteJson(songJson: try Self.jsonString(song))
        return try Bridge.decode(raw, as: FavoriteToggleDTO.self)
    }

    func addFavoritesBatch(songs: [SongDTO]) throws -> Int {
        let dict = try Bridge.payload(bridge.addFavoritesBatchJson(songsJson: try Self.jsonArray(songs))) as? [String: Any]
        return (dict?["added"] as? Int) ?? 0
    }

    func removeFavoritesBatch(songKeys: [String]) throws -> Int {
        let dict = try Bridge.payload(bridge.removeFavoritesBatchJson(songKeysJson: Self.jsonStringArray(songKeys))) as? [String: Any]
        return (dict?["removed"] as? Int) ?? 0
    }

    func reorderFavorites(songs: [SongDTO]) throws -> [SongDTO] {
        let raw = bridge.reorderFavoritesJson(songsJson: try Self.jsonArray(songs))
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    func isFavorite(song: SongDTO) throws -> Bool {
        let dict = try Bridge.payload(bridge.isFavoriteJson(songJson: try Self.jsonString(song))) as? [String: Any]
        return (dict?["favorite"] as? Bool) ?? false
    }

    func recordPlayed(song: SongDTO) throws {
        _ = try Bridge.payload(bridge.recordPlayed(songJson: try Self.jsonString(song)))
    }

    func recentPlayed() throws -> [SongDTO] {
        try Bridge.optionalArray(bridge.recentPlayedJson(), as: SongDTO.self)
    }

    func collections() throws -> [CollectionDTO] {
        try Bridge.optionalArray(bridge.collectionsJson(), as: CollectionDTO.self)
    }

    func collectionSongs(collectionId: Int64) throws -> [SongDTO] {
        try Bridge.optionalArray(bridge.collectionSongsJson(collectionId: collectionId), as: SongDTO.self)
    }

    func createCollection(name: String, songs: [SongDTO] = []) throws -> CollectionDTO {
        let raw = bridge.createCollectionJson(name: name, songsJson: try Self.jsonArray(songs))
        return try Bridge.decode(raw, as: CollectionDTO.self)
    }

    func renameCollection(collectionId: Int64, newName: String) throws {
        _ = try Bridge.payload(bridge.renameCollection(collectionId: collectionId, newName: newName))
    }

    func addSongsToCollection(collectionId: Int64, songs: [SongDTO]) throws -> Int {
        let dict = try Bridge.payload(
            bridge.addSongsToCollectionJson(collectionId: collectionId, songsJson: try Self.jsonArray(songs))
        ) as? [String: Any]
        return (dict?["added"] as? Int) ?? 0
    }

    func removeSongFromCollection(collectionId: Int64, songKey: String) throws {
        _ = try Bridge.payload(
            bridge.removeSongFromCollection(collectionId: collectionId, songKey: songKey)
        )
    }

    func removeSongsFromCollection(collectionId: Int64, songKeys: [String]) throws -> Int {
        let dict = try Bridge.payload(
            bridge.removeSongsFromCollectionJson(collectionId: collectionId, songKeysJson: Self.jsonStringArray(songKeys))
        ) as? [String: Any]
        return (dict?["removed"] as? Int) ?? 0
    }

    func reorderCollectionSongs(collectionId: Int64, songs: [SongDTO]) throws -> [SongDTO] {
        let raw = bridge.reorderCollectionSongsJson(collectionId: collectionId, songsJson: try Self.jsonArray(songs))
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    func deleteCollection(collectionId: Int64) throws {
        _ = try Bridge.payload(bridge.deleteCollection(collectionId: collectionId))
    }

    func searchHistory() throws -> [String] {
        guard let payload = try Bridge.payload(bridge.searchHistoryJson()) as? [Any] else { return [] }
        return payload.compactMap { $0 as? String }
    }

    func addSearchHistory(_ query: String) throws -> [String] {
        guard let payload = try Bridge.payload(bridge.addSearchHistory(query: query)) as? [Any] else { return [] }
        return payload.compactMap { $0 as? String }
    }

    func clearSearchHistory() throws {
        _ = try Bridge.payload(bridge.clearSearchHistory())
    }

    // MARK: - 播放队列持久化与独立排序 / 调序 / 裁剪

    func loadPlaybackState() throws -> SavedPlaybackStateDTO {
        try Bridge.decode(bridge.loadPlaybackStateJson(), as: SavedPlaybackStateDTO.self)
    }

    func savePlaybackState(
        queue: [SongDTO],
        currentIndex: Int,
        positionMs: Int64,
        playMode: String,
        playbackSpeed: Double
    ) throws {
        let queueJson = try Self.jsonArray(queue)
        _ = try Bridge.payload(
            bridge.savePlaybackStateJson(
                queueJson: queueJson,
                currentIndex: Int32(currentIndex),
                positionMs: positionMs,
                playMode: playMode,
                playbackSpeed: playbackSpeed
            )
        )
    }

    func savePlaybackPosition(songKey: String, positionMs: Int64) throws {
        _ = try Bridge.payload(bridge.savePlaybackPosition(songKey: songKey, positionMs: positionMs))
    }

    func sortQueue(queue: [SongDTO], currentIndex: Int, orderId: String) throws -> QueueMutationDTO {
        let raw = bridge.sortQueueJson(
            queueJson: try Self.jsonArray(queue),
            currentIndex: Int32(currentIndex),
            orderId: orderId
        )
        return try Bridge.decode(raw, as: QueueMutationDTO.self)
    }

    func moveQueueItem(queue: [SongDTO], currentIndex: Int, fromIndex: Int, toIndex: Int) throws -> QueueMutationDTO {
        let raw = bridge.moveQueueItemJson(
            queueJson: try Self.jsonArray(queue),
            currentIndex: Int32(currentIndex),
            fromIndex: Int32(fromIndex),
            toIndex: Int32(toIndex)
        )
        return try Bridge.decode(raw, as: QueueMutationDTO.self)
    }

    func pruneQueue(
        queue: [SongDTO],
        currentIndex: Int,
        currentSong: SongDTO?,
        removeKeys: Set<String>
    ) throws -> PrunedQueueDTO {
        let currentJson = try currentSong.map { try Self.jsonString($0) } ?? ""
        let raw = bridge.pruneQueueJson(
            queueJson: try Self.jsonArray(queue),
            currentIndex: Int32(currentIndex),
            currentSongJson: currentJson,
            removeKeysJson: Self.jsonStringArray(Array(removeKeys))
        )
        return try Bridge.decode(raw, as: PrunedQueueDTO.self)
    }

    func sortSongs(_ songs: [SongDTO], orderId: String) throws -> [SongDTO] {
        let raw = bridge.sortSongsJson(songsJson: try Self.jsonArray(songs), orderId: orderId)
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    func filterSongs(_ songs: [SongDTO], query: String) throws -> [SongDTO] {
        let raw = bridge.filterSongsJson(songsJson: try Self.jsonArray(songs), query: query)
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    // MARK: - 下载 / 打标 / 音质守卫 / 本地音频管理

    func isSuspiciouslySmallFile(
        fileBytes: Int64,
        ext: String,
        expectedDurationSec: Int,
        isPreview: Bool
    ) -> Bool {
        let raw = bridge.checkDownloadFileGuardJson(
            fileBytes: fileBytes,
            ext: ext,
            expectedDurationSec: Int32(expectedDurationSec),
            isPreview: isPreview
        )
        let dict = (try? Bridge.payload(raw)) as? [String: Any]
        return (dict?["suspicious"] as? Bool) ?? false
    }

    func formatQualityBadge(ext: String, bitrateKbps: Int) -> String {
        let raw = bridge.formatQualityBadge(ext: ext, bitrateKbps: Int32(bitrateKbps))
        return (try? Bridge.optionalString(raw)) ?? ext.uppercased()
    }

    func scanLocalAudio(searchDirs: [String]? = nil) throws -> [SongDTO] {
        let dirs = searchDirs ?? offlineSearchDirectories
        let raw = bridge.scanLocalAudioJson(searchDirsJson: Self.jsonStringArray(dirs))
        return try Bridge.optionalArray(raw, as: SongDTO.self)
    }

    func buildLocalDeleteConfirmMessage(songs: [SongDTO]) -> String {
        let fallback = songs.count == 1
            ? "确定永久删除本地音频「\(songs[0].name)」吗？"
            : "确定永久删除选中的 \(songs.count) 首本地音频吗？"
        guard let json = try? Self.jsonArray(songs) else { return fallback }
        let raw = bridge.buildLocalDeleteConfirmMessage(songsJson: json)
        return (try? Bridge.optionalString(raw)) ?? fallback
    }

    func deleteLocalSongs(songs: [SongDTO]) throws -> LocalDeleteResultDTO {
        let raw = bridge.deleteLocalSongsJson(songsJson: try Self.jsonArray(songs))
        return try Bridge.decode(raw, as: LocalDeleteResultDTO.self)
    }

    func purgeDeletedSongs(songKeys: Set<String>) throws {
        guard !songKeys.isEmpty else { return }
        _ = try Bridge.payload(bridge.purgeDeletedSongsJson(songKeysJson: Self.jsonStringArray(Array(songKeys))))
    }

    func decryptAndTag(rawPath: String, finalPath: String, stream: StreamDTO, song: SongDTO, lyrics: String, embedTags: Bool) async throws -> String {
        let streamJson = try Self.jsonString(stream)
        let songJson = try Self.jsonString(song)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.decryptAndTagJson(
                rawFilePath: rawPath,
                finalFilePath: finalPath,
                streamJson: streamJson,
                songJson: songJson,
                lyrics: lyrics,
                embedTags: embedTags,
                completionHandler: completion
            )
        }
        let dict = try Bridge.payload(raw) as? [String: Any]
        return (dict?["ext"] as? String) ?? "mp3"
    }

    func finalizeDownload(
        rawPath: String,
        outputDirPath: String,
        baseFileName: String = "",
        stream: StreamDTO,
        song: SongDTO,
        lyrics: String,
        coverPath: String,
        embedTags: Bool,
        exportLrc: Bool
    ) async throws -> FinalizedDownloadDTO {
        let streamJson = try Self.jsonString(stream)
        let songJson = try Self.jsonString(song)
        let raw: String = try await kotlinAwait { completion in
            self.bridge.finalizeDownloadJson(
                rawFilePath: rawPath,
                outputDirPath: outputDirPath,
                baseFileName: baseFileName,
                streamJson: streamJson,
                songJson: songJson,
                lyrics: lyrics,
                coverFilePath: coverPath,
                embedTags: embedTags,
                exportLrc: exportLrc,
                completionHandler: completion
            )
        }
        return try Bridge.decode(raw, as: FinalizedDownloadDTO.self)
    }

    func formatDownloadFilename(song: SongDTO) throws -> String {
        let raw = bridge.formatDownloadFilename(songJson: try Self.jsonString(song))
        return try Bridge.optionalString(raw) ?? "track_\(song.id)"
    }

    func downloadHistory() throws -> [DownloadTaskDTO] {
        try Bridge.optionalArray(bridge.downloadHistoryJson(), as: DownloadTaskDTO.self)
    }

    func saveDownloadHistory(_ tasks: [DownloadTaskDTO]) throws {
        let json = try Self.jsonArray(tasks)
        _ = try Bridge.payload(bridge.saveDownloadHistoryJson(tasksJson: json))
    }

    func findOfflineMatch(song: SongDTO, searchDirs: [String]? = nil) throws -> LocalAudioMatchDTO? {
        let dirs = searchDirs ?? offlineSearchDirectories
        let raw = bridge.findOfflineMatchJson(
            songJson: try Self.jsonString(song),
            searchDirsJson: Self.jsonStringArray(dirs)
        )
        return try Bridge.decodeOptional(raw, as: LocalAudioMatchDTO.self)
    }

    func localLyrics(audioPath: String, lyricPath: String = "", extHint: String = "") throws -> LyricsDTO {
        let raw = bridge.localLyricsJson(audioFilePath: audioPath, lyricFilePath: lyricPath, extHint: extHint)
        return try Bridge.decode(raw, as: LyricsDTO.self)
    }

    func effectivePlaybackQualityId(transport: String) throws -> String {
        try Bridge.optionalString(bridge.effectivePlaybackQualityId(transport: transport)) ?? "auto"
    }

    func extractEmbeddedLyrics(path: String, extHint: String) throws -> String? {
        try Bridge.optionalString(bridge.extractEmbeddedLyrics(filePath: path, extHint: extHint))
    }

    // MARK: - 备份

    func exportBackup(includeSensitive: Bool, appVersion: String = "1.8.9-ios") throws -> String {
        try Bridge.optionalString(bridge.exportBackupJson(includeSensitive: includeSensitive, appVersion: appVersion)) ?? ""
    }

    func restoreBackup(_ json: String, overwrite: Bool, restoreCookies: Bool) throws -> BackupSummaryDTO {
        let raw = bridge.restoreBackupJson(rawJson: json, mode: overwrite ? "overwrite" : "merge", restoreCookies: restoreCookies)
        return try Bridge.decode(raw, as: BackupSummaryDTO.self)
    }

    func exportM3U8(name: String, songs: [SongDTO]) throws -> String {
        try Bridge.optionalString(bridge.exportM3u8(name: name, songsJson: try Self.jsonArray(songs))) ?? ""
    }

    func importM3U8(_ raw: String, fallbackName: String = "导入歌单") throws -> ImportedPlaylistDTO {
        try Bridge.decode(bridge.importM3u8Json(rawM3u8: raw, fallbackName: fallbackName), as: ImportedPlaylistDTO.self)
    }

    func webDavUpload(includeSensitive: Bool) async throws -> String {
        let text: String = try await kotlinAwait { completion in
            self.bridge.webDavUploadJson(
                appVersion: "1.8.9-ios",
                includeSensitive: includeSensitive,
                completionHandler: completion
            )
        }
        return try Bridge.optionalString(text) ?? "已上传"
    }

    func webDavRestore(overwrite: Bool, restoreCookies: Bool) async throws -> BackupSummaryDTO {
        let text: String = try await kotlinAwait { completion in
            self.bridge.webDavRestoreJson(
                mode: overwrite ? "overwrite" : "merge",
                restoreCookies: restoreCookies,
                completionHandler: completion
            )
        }
        return try Bridge.decode(text, as: BackupSummaryDTO.self)
    }

    // MARK: - 听歌统计

    func syncListenStats() async throws -> [ListenStatDTO] {
        let text: String = try await kotlinAwait { completion in
            self.bridge.syncListenStatsJson(completionHandler: completion)
        }
        return try Bridge.optionalArray(text, as: ListenStatDTO.self)
    }

    func listenStatsRaw() throws -> [String: Any] {
        guard let payload = try Bridge.payload(bridge.listeningStatsJson()) as? [String: Any] else { return [:] }
        return payload
    }

    func addLocalListenSeconds(_ seconds: Int64, sourceId: String) throws {
        _ = try Bridge.payload(bridge.addLocalListenSeconds(seconds: seconds, sourceId: sourceId))
    }

    func setManualPlatformListenSeconds(sourceId: String, manualSeconds: Int64) throws -> [String: Any] {
        guard let payload = try Bridge.payload(
            bridge.setManualPlatformListenSeconds(sourceId: sourceId, manualSeconds: manualSeconds)
        ) as? [String: Any] else { return [:] }
        return payload
    }

    // MARK: - JSON 助手

    static func jsonString<T: Encodable>(_ value: T) throws -> String {
        let data = try JSONEncoder().encode(value)
        guard let text = String(data: data, encoding: .utf8) else { throw BridgeError.notUtf8 }
        return text
    }

    static func jsonArray<T: Encodable>(_ values: [T]) throws -> String {
        let data = try JSONEncoder().encode(values)
        guard let text = String(data: data, encoding: .utf8) else { throw BridgeError.notUtf8 }
        return text
    }

    static func jsonStringArray(_ values: [String]) -> String {
        let body = values.map { value -> String in
            let escaped = value
                .replacingOccurrences(of: "\\", with: "\\\\")
                .replacingOccurrences(of: "\"", with: "\\\"")
            return "\"\(escaped)\""
        }.joined(separator: ",")
        return "[\(body)]"
    }
}
