package com.gomusicdl.shared.facade

import com.gomusicdl.shared.auth.WebLoginCatalog
import com.gomusicdl.shared.data.AppRepository
import com.gomusicdl.shared.data.AudioMetadataTagger
import com.gomusicdl.shared.data.AudioTagMetadata
import com.gomusicdl.shared.data.BackupManager
import com.gomusicdl.shared.data.OfflinePlaybackMatcher
import com.gomusicdl.shared.data.RestoreMergeMode
import com.gomusicdl.shared.engine.LyricParser
import com.gomusicdl.shared.engine.ParsedLinkResult
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.DownloadStatus
import com.gomusicdl.shared.model.DownloadTask
import com.gomusicdl.shared.model.LocalCollection
import com.gomusicdl.shared.model.LyricLine
import com.gomusicdl.shared.model.LyricWord
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.QRLoginSession
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.PlatformTime
import com.gomusicdl.shared.player.NetworkQualityPolicy
import com.gomusicdl.shared.player.NetworkTransport

/**
 * Swift 专用窄接口。
 *
 * 设计约束（Apple 端 XCFramework 边界）：
 * 1) 所有公开函数的参数与返回值只用 `String` / `Int` / `Long` / `Boolean` / `Double` / `String?`，
 *    不使用 Kotlin 泛型、枚举、data class、函数类型、Map —— 这些在 Objective-C 头里会退化或无法映射；
 * 2) 全部返回**信封 JSON**：`{"ok":true,"data":...}` / `{"ok":false,"error":"..."}`，
 *    Swift 侧只需一个 `BridgeEnvelope<T>` 解码器；
 * 3) 内部异常一律被捕获并转成 `ok:false`，不让 Kotlin 异常跨越 ObjC 边界（K/N 要求 `@Throws` 才安全，
 *    而 `@Throws` 无法覆盖所有 `Throwable`）。
 */
class IosBridge(storageRootPath: String) {

    private val sdk: GoMusicSdk = GoMusicSdk(storageRootPath)

    val repository: AppRepository get() = sdk.repository

    // ───────────────────────── 基础 ─────────────────────────

    fun settingsJson(): String = guard {
        AppRepository.settingsToJson(repository.settings.value, includeSensitive = false)
    }

    fun saveSettingsJson(rawJson: String): String = guard {
        val incoming = AppRepository.jsonToSettings(JSONObject(rawJson), repository.settings.value)
        repository.updateSettings { incoming }
        true
    }

    fun setCookie(sourceId: String, cookie: String): String = guard {
        sdk.setPlatformCookie(sourceId, cookie)
        true
    }

    fun cookiesJson(): String = guard {
        val out = JSONObject()
        repository.cookies.value.forEach { (key, value) -> out.put(key, value) }
        out
    }

    fun sourcesJson(): String = guard {
        val arr = JSONArray()
        MUSIC_SOURCE_LIST.forEach { src ->
            arr.put(
                JSONObject().apply {
                    put("id", src.id)
                    put("name", src.displayName)
                    put("short", src.shortName)
                    put("defaultEnabled", src.defaultEnabled)
                    put("supportsPlaylist", src.supportsPlaylist)
                    put("supportsAlbum", src.supportsAlbum)
                    put("supportsTopList", src.supportsTopList)
                    put("supportsCategories", src.supportsCategories)
                    put("supportsUserPlaylists", src.supportsUserPlaylists)
                    put("supportsQrLogin", src.supportsQrLogin)
                    put("loginUrl", src.loginUrl)
                    put("cookieDomain", src.cookieDomain)
                    put("cookieHint", src.cookieHint)
                },
            )
        }
        arr
    }

    fun qualitiesJson(): String = guard {
        val selectable = AudioQuality.userSelectable.toSet()
        val arr = JSONArray()
        AudioQuality.entries.forEach { q ->
            arr.put(
                JSONObject().apply {
                    put("id", q.value)
                    put("label", q.label)
                    put("rank", q.rank)
                    put("userSelectable", selectable.contains(q))
                },
            )
        }
        arr
    }

    // ───────────────────────── 搜索 / 详情 ─────────────────────────

    suspend fun searchSongsJson(
        keyword: String,
        sourceIdsJson: String,
        limitPerSource: Int,
        page: Int,
    ): String = guard {
        val ids = parseStringList(sourceIdsJson)
        songsToJson(sdk.searchSongs(keyword, ids, limitPerSource, page))
    }

    suspend fun searchPlaylistsJson(
        keyword: String,
        sourceIdsJson: String,
        limitPerSource: Int,
        page: Int,
    ): String = guard {
        val ids = parseStringList(sourceIdsJson)
        playlistsToJson(sdk.searchPlaylists(keyword, ids, limitPerSource, page))
    }

    suspend fun searchAlbumsJson(
        keyword: String,
        sourceIdsJson: String,
        limitPerSource: Int,
        page: Int,
    ): String = guard {
        val ids = parseStringList(sourceIdsJson)
        playlistsToJson(sdk.searchAlbums(keyword, ids, limitPerSource, page))
    }

    suspend fun playlistDetailJson(sourceId: String, playlistId: String): String = guard {
        val detail = sdk.getPlaylistDetail(sourceId, playlistId) ?: return@guard null
        JSONObject().apply {
            put("playlist", AppRepository.playlistToJson(detail.playlist))
            put("songs", songsToJsonArray(detail.songs))
        }
    }

    suspend fun albumDetailJson(sourceId: String, albumId: String): String = guard {
        val detail = sdk.getAlbumDetail(sourceId, albumId) ?: return@guard null
        JSONObject().apply {
            put("playlist", AppRepository.playlistToJson(detail.playlist))
            put("songs", songsToJsonArray(detail.songs))
        }
    }

    suspend fun topListsJson(sourceId: String): String = guard {
        val arr = JSONArray()
        sdk.getTopLists(sourceId).forEach { arr.put(topListToJson(it)) }
        arr
    }

    suspend fun topListSongsJson(sourceId: String, topListId: String, limit: Int): String = guard {
        songsToJson(sdk.getTopListSongs(sourceId, topListId, limit))
    }

    suspend fun categoriesJson(sourceId: String): String = guard {
        val arr = JSONArray()
        sdk.getPlaylistCategories(sourceId).forEach { arr.put(categoryToJson(it)) }
        arr
    }

    suspend fun categoryPlaylistsJson(
        sourceId: String,
        categoryId: String,
        page: Int,
        limit: Int,
    ): String = guard {
        playlistsToJson(sdk.getCategoryPlaylists(sourceId, categoryId, page, limit))
    }

    suspend fun userPlaylistsJson(sourceId: String): String = guard {
        playlistsToJson(sdk.getUserPlaylists(sourceId))
    }

    // ───────────────────────── 播放地址 / 歌词 ─────────────────────────

    suspend fun resolveStreamJson(
        songJson: String,
        qualityId: String,
        allowCrossSource: Boolean,
        forceRefresh: Boolean,
    ): String = guard {
        val song = AppRepository.jsonToSong(JSONObject(songJson))
        val quality = resolveQuality(qualityId)
        val resolved = sdk.resolveStream(song, quality, allowCrossSource, forceRefresh)
            ?: return@guard null
        JSONObject().apply {
            put("song", AppRepository.songToJson(resolved.song))
            put("stream", streamToJson(resolved.stream))
        }
    }

    suspend fun lyricsJson(songJson: String): String = guard {
        val song = AppRepository.jsonToSong(JSONObject(songJson))
        lyricsToJson(sdk.getLyrics(song))
    }

    suspend fun searchLyricCandidatesJson(keyword: String, limitPerSource: Int): String = guard {
        songsToJson(sdk.searchLyricCandidates(keyword, limitPerSource))
    }

    suspend fun heartJson(seedJson: String, excludedJson: String, limit: Int): String = guard {
        val seed = AppRepository.jsonToSong(JSONObject(seedJson))
        val excluded = parseStringList(excludedJson).mapNotNull { raw ->
            runCatching { AppRepository.jsonToSong(JSONObject(raw)) }.getOrNull()
        }
        songsToJson(sdk.recommendHeartSongs(seed, excluded, limit))
    }

    // ───────────────────────── 链接解析 ─────────────────────────

    suspend fun parseLinkJson(rawInput: String): String = guard {
        when (val parsed = sdk.parseLink(rawInput)) {
            null -> null
            is ParsedLinkResult.SingleSong -> JSONObject().apply {
                put("kind", "song")
                put("song", AppRepository.songToJson(parsed.song))
            }
            is ParsedLinkResult.TrackCollection -> JSONObject().apply {
                put("kind", "playlist")
                put("playlist", AppRepository.playlistToJson(parsed.playlist))
                put("songs", songsToJsonArray(parsed.songs))
            }
        }
    }

    suspend fun parsePlaylistLinkJson(rawInput: String, preferredSourceId: String): String = guard {
        val preferred = if (preferredSourceId.isBlank()) {
            null
        } else {
            MusicSource.fromId(preferredSourceId)
        }
        val detail = sdk.parsePlaylistLink(rawInput, preferred) ?: return@guard null
        JSONObject().apply {
            put("playlist", AppRepository.playlistToJson(detail.playlist))
            put("songs", songsToJsonArray(detail.songs))
        }
    }

    // ───────────────────────── 登录 ─────────────────────────

    suspend fun qrCreateJson(sourceId: String): String = guard {
        val session = sdk.createQrLogin(sourceId) ?: return@guard null
        qrSessionToJson(session)
    }

    suspend fun qrCheckJson(sourceId: String, key: String): String = guard {
        val result = sdk.checkQrLogin(sourceId, key) ?: return@guard null
        JSONObject().apply {
            put("source", result.source)
            put("key", result.key)
            put("status", result.status.name)
            put("statusValue", result.status.value)
            put("statusLabel", result.status.label)
            put("message", result.message)
            put("cookie", result.cookie)
            put("authenticated", result.status.name == "SUCCESS")
        }
    }

    fun webLoginSpecJson(sourceId: String): String = guard {
        val source = MusicSource.fromId(sourceId) ?: return@guard null
        val spec = WebLoginCatalog.specFor(source)
        JSONObject().apply {
            put("sourceId", spec.source.id)
            put("loginUrl", spec.loginUrl)
            put("alternateUrl", spec.alternateUrl)
            put("alternateLabel", spec.alternateLabel)
            put("preferDesktopUa", spec.preferDesktopUa)
            put("mobileUserAgent", WebLoginCatalog.MOBILE_CHROME_UA)
            put("desktopUserAgent", WebLoginCatalog.DESKTOP_CHROME_UA)
            put("loginHint", spec.loginHint)
            put("authKeyDescription", spec.authKeyDescription)
            put("cookieUrls", JSONArray(spec.cookieUrls))
        }
    }

    fun classifyWebLoginUrlJson(rawUrl: String): String = guard {
        val action = sdk.classifyWebLoginUrl(rawUrl)
        JSONObject().apply {
            put("action", action.name)
            put("shouldLoad", action == com.gomusicdl.shared.auth.WebNavigationAction.LOAD_IN_WEBVIEW)
            put("shouldOpenExternal", action == com.gomusicdl.shared.auth.WebNavigationAction.LAUNCH_EXTERNAL_AUTH)
            put("shouldBlock", action == com.gomusicdl.shared.auth.WebNavigationAction.BLOCK_HIJACK)
        }
    }

    fun evaluateWebLoginCookiesJson(sourceId: String, rawCookieHeadersJson: String): String = guard {
        val source = MusicSource.fromId(sourceId) ?: return@guard null
        val headers = parseStringList(rawCookieHeadersJson)
        val result = sdk.evaluateWebLoginCookies(source, headers)
        JSONObject().apply {
            put("cookieHeader", result.cookieHeader)
            put("authenticated", result.isAuthenticated)
            val map = JSONObject()
            result.cookieMap.forEach { (k, v) -> map.put(k, v) }
            put("cookies", map)
        }
    }

    /** WKWebView 抓到 cookie 后由 Swift 调这个落库；返回是否被判定为已登录。 */
    fun commitWebLoginCookiesJson(sourceId: String, rawCookieHeadersJson: String): String = guard {
        val source = MusicSource.fromId(sourceId) ?: return@guard null
        val result = sdk.evaluateWebLoginCookies(source, parseStringList(rawCookieHeadersJson))
        if (result.cookieHeader.isNotBlank()) sdk.setPlatformCookie(sourceId, result.cookieHeader)
        JSONObject().apply {
            put("authenticated", result.isAuthenticated)
            put("cookieHeader", result.cookieHeader)
        }
    }

    // ───────────────────────── 听歌统计 ─────────────────────────

    suspend fun syncListenStatsJson(): String = guard {
        val arr = JSONArray()
        sdk.syncAllPlatformListenStats().forEach { stat ->
            arr.put(
                JSONObject().apply {
                    put("sourceId", stat.sourceId)
                    put("syncedSeconds", stat.syncedSeconds)
                    put("manualSeconds", stat.manualSeconds)
                    put("includeInTotal", stat.includeInTotal)
                    put("listenSongsCount", stat.listenSongsCount)
                    put("levelText", stat.levelText)
                    put("accountName", stat.accountName)
                    put("lastSyncedAtMs", stat.lastSyncedAtMs)
                    put("status", stat.status.name)
                    put("message", stat.message)
                },
            )
        }
        arr
    }

    fun listeningStatsJson(): String = guard {
        AppRepository.listeningStatsToJson(repository.listeningStats.value)
    }

    fun addLocalListenSeconds(seconds: Long, sourceId: String): String = guard {
        repository.addLocalListenSeconds(seconds, sourceId.ifBlank { "local" })
        true
    }

    // ───────────────────────── 收藏 / 歌单 / 历史 ─────────────────────────

    fun favoritesJson(): String = guard { songsToJsonArray(repository.favorites.value) }

    fun toggleFavoriteJson(songJson: String): String = guard {
        val song = AppRepository.jsonToSong(JSONObject(songJson))
        val nowFavorite = repository.toggleFavorite(song)
        JSONObject().apply {
            put("favorite", nowFavorite)
            put("count", repository.favorites.value.size)
        }
    }

    fun isFavoriteJson(songJson: String): String = guard {
        val song = AppRepository.jsonToSong(JSONObject(songJson))
        JSONObject().apply { put("favorite", repository.isFavorite(song)) }
    }

    fun recordPlayed(songJson: String): String = guard {
        repository.recordPlayed(AppRepository.jsonToSong(JSONObject(songJson)))
        true
    }

    fun recentPlayedJson(): String = guard { songsToJsonArray(repository.recentPlayed.value) }

    fun collectionsJson(): String = guard {
        val arr = JSONArray()
        repository.collections.value.forEach { arr.put(collectionToJson(it)) }
        arr
    }

    fun collectionSongsJson(collectionId: Long): String = guard {
        songsToJsonArray(repository.getCollectionSongs(collectionId))
    }

    fun createCollectionJson(name: String, songsJson: String): String = guard {
        val songs = parseSongList(songsJson)
        collectionToJson(repository.createCollection(name = name, songs = songs))
    }

    fun renameCollection(collectionId: Long, newName: String): String = guard {
        repository.renameCollection(collectionId, newName)
    }

    fun deleteCollection(collectionId: Long): String = guard {
        repository.deleteCollection(collectionId)
        true
    }

    fun addSongsToCollectionJson(collectionId: Long, songsJson: String): String = guard {
        val added = repository.addSongsToCollection(collectionId, parseSongList(songsJson))
        JSONObject().apply { put("added", added) }
    }

    fun removeSongFromCollection(collectionId: Long, songKey: String): String = guard {
        repository.removeSongFromCollection(collectionId, songKey)
        true
    }

    fun boundPlaylistsJson(): String = guard { playlistsToJson(repository.boundPlaylists.value) }

    fun searchHistoryJson(): String = guard { JSONArray(repository.searchHistory.value) }

    fun addSearchHistory(query: String): String = guard {
        repository.addSearchHistory(query)
        JSONArray(repository.searchHistory.value)
    }

    fun clearSearchHistory(): String = guard {
        repository.clearSearchHistory()
        true
    }

    // ───────────────────────── 下载 / 打标 / 离线匹配 ─────────────────────────

    suspend fun decryptAndTagJson(
        rawFilePath: String,
        finalFilePath: String,
        streamJson: String,
        songJson: String,
        lyrics: String,
        embedTags: Boolean,
    ): String = guard {
        val stream = streamFromJson(JSONObject(streamJson))
        val song = AppRepository.jsonToSong(JSONObject(songJson))
        val meta = AudioTagMetadata(
            title = song.name,
            artist = song.artist,
            album = song.album,
            lyrics = lyrics,
        )
        val ext = sdk.decryptAndTagDownloadedFile(
            rawFilePath = rawFilePath,
            finalFilePath = finalFilePath,
            stream = stream,
            meta = meta,
            embedTags = embedTags,
        )
        JSONObject().apply {
            put("path", finalFilePath)
            put("ext", ext)
        }
    }

    /**
     * 完整下载落盘流水线：解密（migu_z3d / soda_cenc）→ 嗅探真实扩展名 → 写入标题/歌手/专辑/歌词/封面标签 → 可选导出同名 .lrc。
     */
    suspend fun finalizeDownloadJson(
        rawFilePath: String,
        outputDirPath: String,
        baseFileName: String,
        streamJson: String,
        songJson: String,
        lyrics: String,
        coverFilePath: String,
        embedTags: Boolean,
        exportLrc: Boolean,
    ): String = guard {
        val stream = streamFromJson(JSONObject(streamJson))
        val song = AppRepository.jsonToSong(JSONObject(songJson))
        val resolvedBase = baseFileName.ifBlank {
            OfflinePlaybackMatcher.formatFilename(repository.settings.value.filenameTemplate, song)
        }.ifBlank { "track_${song.id}" }
        val coverBytes = if (coverFilePath.isNotBlank()) {
            runCatching {
                val cf = KmpFile(coverFilePath)
                if (cf.exists() && cf.length() in 1L..(8L * 1024L * 1024L)) cf.readBytes() else null
            }.getOrNull()
        } else {
            null
        }
        val meta = AudioTagMetadata(
            title = song.name,
            artist = song.artist,
            album = song.album,
            lyrics = lyrics,
            coverBytes = coverBytes,
            coverMime = AudioMetadataTagger.detectImageMime(coverBytes),
        )
        val result = sdk.finalizeDownloadedTrack(
            rawFilePath = rawFilePath,
            outputDirPath = outputDirPath,
            baseFileName = resolvedBase,
            stream = stream,
            meta = meta,
            embedTags = embedTags,
            exportLrcText = if (exportLrc) lyrics else "",
        )
        JSONObject().apply {
            put("path", result.finalPath)
            put("ext", result.ext)
            put("size", result.size)
            put("embedded", result.embedded)
            put("lyricPath", result.lyricPath)
        }
    }

    fun formatDownloadFilename(songJson: String): String = guard {
        val song = AppRepository.jsonToSong(JSONObject(songJson))
        OfflinePlaybackMatcher.formatFilename(repository.settings.value.filenameTemplate, song)
            .ifBlank { "track_${song.id}" }
    }

    fun downloadHistoryJson(): String = guard {
        val arr = JSONArray()
        repository.loadDownloadHistory().forEach { arr.put(downloadTaskToJson(it)) }
        arr
    }

    fun saveDownloadHistoryJson(tasksJson: String): String = guard {
        val arr = if (tasksJson.isBlank()) JSONArray() else JSONArray(tasksJson)
        val list = ArrayList<DownloadTask>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            jsonToDownloadTask(obj)?.let { list.add(it) }
        }
        repository.saveDownloadHistory(list)
        true
    }

    fun findOfflineMatchJson(songJson: String, searchDirsJson: String): String = guard {
        val song = AppRepository.jsonToSong(JSONObject(songJson))
        val dirs = parseStringList(searchDirsJson).filter { it.isNotBlank() }.map { KmpFile(it) }
        val tasks = repository.loadDownloadHistory().map { rebaseTaskForSearchDirs(it, dirs) }
        val match = OfflinePlaybackMatcher.findLocalMatch(
            song = song,
            downloadTasks = tasks,
            settings = repository.settings.value,
            searchDirs = dirs,
        ) ?: return@guard null
        JSONObject().apply {
            put("uri", match.uri)
            put("path", match.path)
            put("ext", match.ext)
            put("size", match.size)
            put("bitrate", match.bitrate)
            put("lyricPath", match.lyricPath)
        }
    }

    fun localLyricsJson(audioFilePath: String, lyricFilePath: String, extHint: String): String = guard {
        var rawText = ""
        if (lyricFilePath.isNotBlank()) {
            val lf = KmpFile(lyricFilePath)
            if (lf.exists() && lf.length() > 0L) {
                rawText = runCatching { lf.readText() }.getOrDefault("")
            }
        }
        if (rawText.isBlank() && audioFilePath.isNotBlank()) {
            rawText = sdk.extractEmbeddedLyrics(audioFilePath, extHint).orEmpty()
        }
        lyricsToJson(LyricParser.parseAuto(rawText))
    }

    fun effectivePlaybackQualityId(transport: String): String = guard {
        val netTransport = when (transport.trim().lowercase()) {
            "wifi" -> NetworkTransport.WIFI
            "cellular" -> NetworkTransport.CELLULAR
            "offline" -> NetworkTransport.OFFLINE
            else -> NetworkTransport.OTHER
        }
        NetworkQualityPolicy.effectivePlaybackQuality(repository.settings.value, netTransport).value
    }

    fun extractEmbeddedLyrics(filePath: String, extHint: String): String = guard {
        sdk.extractEmbeddedLyrics(filePath, extHint)
    }

    // ───────────────────────── 备份 / 迁移 ─────────────────────────

    fun exportBackupJson(includeSensitive: Boolean, appVersion: String): String =
        guard { sdk.exportBackupJson(appVersion, includeSensitive) }

    fun restoreBackupJson(rawJson: String, mode: String, restoreCookies: Boolean): String =
        guard { summaryToJson(sdk.restoreFromBackupJson(rawJson, parseRestoreMode(mode), restoreCookies)) }

    fun exportM3u8(name: String, songsJson: String): String =
        guard { sdk.exportPlaylistM3u8(name, parseSongList(songsJson)) }

    fun importM3u8Json(rawM3u8: String, fallbackName: String): String = guard {
        val result = sdk.importPlaylistM3u8(rawM3u8, fallbackName)
        JSONObject().apply {
            put("name", result.playlistName)
            put("songs", songsToJsonArray(result.songs))
        }
    }

    suspend fun webDavUploadJson(appVersion: String, includeSensitive: Boolean): String =
        guard { sdk.uploadWebDavBackup(appVersion, includeSensitive) }

    suspend fun webDavRestoreJson(mode: String, restoreCookies: Boolean): String =
        guard { summaryToJson(sdk.restoreWebDavBackup(parseRestoreMode(mode), restoreCookies)) }

    // ───────────────────────── 内部：信封与序列化 ─────────────────────────

    private inline fun guard(block: () -> Any?): String = try {
        val value = block()
        JSONObject().apply {
            put("ok", true)
            if (value != null) put("data", value)
        }.toString()
    } catch (t: Throwable) {
        JSONObject().apply {
            put("ok", false)
            put("error", t.message ?: t::class.simpleName ?: "unknown_error")
        }.toString()
    }

    private fun songsToJson(songs: List<Song>): Any = songsToJsonArray(songs)

    private fun songsToJsonArray(songs: List<Song>): JSONArray {
        val arr = JSONArray()
        songs.forEach { arr.put(AppRepository.songToJson(it)) }
        return arr
    }

    private fun playlistsToJson(playlists: List<Playlist>): Any {
        val arr = JSONArray()
        playlists.forEach { arr.put(AppRepository.playlistToJson(it)) }
        return arr
    }

    private fun topListToJson(top: TopList): JSONObject = JSONObject().apply {
        put("id", top.id)
        put("name", top.name)
        put("cover", top.cover)
        put("description", top.description)
        put("updateFrequency", top.updateFrequency)
        put("trackCount", top.trackCount)
        put("playCount", top.playCount)
        put("source", top.source)
        put("link", top.link)
        put("group", top.group)
    }

    private fun categoryToJson(category: PlaylistCategory): JSONObject = JSONObject().apply {
        put("id", category.id)
        put("name", category.name)
        put("group", category.group)
        put("source", category.source)
        put("count", category.count)
        put("hot", category.hot)
    }

    private fun collectionToJson(collection: LocalCollection): JSONObject = JSONObject().apply {
        put("id", collection.id)
        put("name", collection.name)
        put("description", collection.description)
        put("cover", collection.cover)
        put("trackCount", collection.trackCount)
        put("createdAt", collection.createdAt)
    }

    private fun qrSessionToJson(session: QRLoginSession): JSONObject = JSONObject().apply {
        put("source", session.source)
        put("key", session.key)
        put("qrContentUrl", session.qrContentUrl)
        put("imageBase64", session.imageDataBase64)
        put("expiresAtSec", session.expiresAtSec)
        put("extraText", session.extra.entries.joinToString("&") { "${it.key}=${it.value}" })
    }

    private fun lyricsToJson(lyrics: ParsedLyrics): JSONObject {
        val arr = JSONArray()
        lyrics.lines.forEach { line: LyricLine ->
            arr.put(
                JSONObject().apply {
                    put("startMs", line.startMs)
                    put("endMs", line.endMs)
                    put("text", line.text)
                    put("translation", line.translation)
                    put("romaji", line.romaji)
                    if (line.words.isNotEmpty()) {
                        val words = JSONArray()
                        line.words.forEach { w: LyricWord ->
                            words.put(
                                JSONObject().apply {
                                    put("startMs", w.startMs)
                                    put("endMs", w.endMs)
                                    put("text", w.text)
                                },
                            )
                        }
                        put("words", words)
                    }
                },
            )
        }
        return JSONObject().apply {
            put("lines", arr)
            put("rawLrc", lyrics.rawLrc)
            put("isEmpty", lyrics.isEmpty)
        }
    }

    private fun streamToJson(stream: ResolvedStream): JSONObject = JSONObject().apply {
        put("url", stream.url)
        put("ext", stream.ext)
        put("bitrate", stream.bitrate)
        put("size", stream.size)
        put("encryptedMode", stream.encryptedMode)
        put("decryptKey", stream.decryptKey)
        put("preview", stream.isPreview)
        val headers = JSONObject()
        stream.headers.forEach { (k, v) -> headers.put(k, v) }
        put("headers", headers)
    }

    private fun streamFromJson(obj: JSONObject): ResolvedStream {
        val headersObj = obj.optJSONObject("headers") ?: JSONObject()
        val headers = LinkedHashMap<String, String>()
        headersObj.keySet().forEach { key -> headers[key] = headersObj.optString(key) }
        return ResolvedStream(
            url = obj.optString("url"),
            ext = obj.optString("ext", "mp3"),
            bitrate = obj.optInt("bitrate"),
            size = obj.optLong("size"),
            headers = headers,
            encryptedMode = obj.optString("encryptedMode"),
            decryptKey = obj.optString("decryptKey"),
            isPreview = obj.optBoolean("preview"),
        )
    }

    private fun summaryToJson(summary: com.gomusicdl.shared.data.BackupSummary): JSONObject =
        JSONObject().apply {
            put("exportedAtMs", summary.exportedAtMs)
            put("exportTime", summary.formatExportTime())
            put("appVersion", summary.appVersion)
            put("favoritesCount", summary.favoritesCount)
            put("recentCount", summary.recentCount)
            put("collectionsCount", summary.collectionsCount)
            put("collectionSongsCount", summary.collectionSongsCount)
            put("boundPlaylistsCount", summary.boundPlaylistsCount)
            put("listeningTotalSeconds", summary.listeningTotalSeconds)
            put("lyricCustomizationsCount", summary.lyricCustomizationsCount)
            put("hasSettings", summary.hasSettings)
            put("cookiesCount", summary.cookiesCount)
        }

    private fun resolveQuality(qualityId: String): AudioQuality {
        if (qualityId.isBlank()) return repository.settings.value.defaultQuality
        return AudioQuality.entries.firstOrNull { it.value.equals(qualityId, ignoreCase = true) }
            ?: AudioQuality.entries.firstOrNull { it.name.equals(qualityId, ignoreCase = true) }
            ?: repository.settings.value.defaultQuality
    }

    private fun parseRestoreMode(raw: String): RestoreMergeMode =
        if (raw.equals("overwrite", ignoreCase = true)) RestoreMergeMode.OVERWRITE else RestoreMergeMode.MERGE

    private fun parseStringList(rawJson: String): List<String> {
        if (rawJson.isBlank()) return emptyList()
        val arr = JSONArray(rawJson)
        val out = ArrayList<String>(arr.length())
        for (index in 0 until arr.length()) out.add(arr.optString(index))
        return out
    }

    private fun parseSongList(rawJson: String): List<Song> {
        if (rawJson.isBlank()) return emptyList()
        val arr = JSONArray(rawJson)
        val out = ArrayList<Song>(arr.length())
        for (index in 0 until arr.length()) {
            val obj = arr.optJSONObject(index) ?: continue
            runCatching { AppRepository.jsonToSong(obj) }.getOrNull()?.let { out.add(it) }
        }
        return out
    }

    private fun downloadTaskToJson(task: DownloadTask): JSONObject = JSONObject().apply {
        val computedProgress = when {
            task.status.isPlayable -> 1.0
            task.progress > 0f -> task.progress.toDouble().coerceIn(0.0, 1.0)
            task.totalBytes > 0L -> (task.bytesDownloaded.toDouble() / task.totalBytes.toDouble()).coerceIn(0.0, 1.0)
            else -> 0.0
        }
        put("id", task.id)
        put("song", AppRepository.songToJson(task.song))
        put("requestedQuality", task.requestedQuality)
        put("status", task.status.name)
        put("statusLabel", task.status.label)
        put("isActive", task.status.isActive)
        put("isPlayable", task.status.isPlayable)
        put("progress", computedProgress)
        put("bytesDownloaded", task.bytesDownloaded)
        put("totalBytes", task.totalBytes)
        put("savedPath", task.savedPath)
        put("savedUri", task.savedUri)
        put("lyricPath", task.lyricPath)
        put("ext", task.ext)
        put("message", task.message)
        put("warning", task.warning)
        put("createdAt", task.createdAt)
    }

    private fun jsonToDownloadTask(obj: JSONObject): DownloadTask? {
        val songObj = obj.optJSONObject("song") ?: return null
        val statusName = obj.optString("status", DownloadStatus.QUEUED.name)
        val status = DownloadStatus.entries.firstOrNull { it.name.equals(statusName, ignoreCase = true) }
            ?: DownloadStatus.CANCELLED
        val id = obj.optString("id").ifBlank { "dl_${PlatformTime.currentTimeMillis()}" }
        return DownloadTask(
            id = id,
            song = AppRepository.jsonToSong(songObj),
            requestedQuality = obj.optString("requestedQuality", "auto"),
            status = status,
            progress = obj.optDouble("progress", 0.0).toFloat().coerceIn(0f, 1f),
            bytesDownloaded = obj.optLong("bytesDownloaded", 0L),
            totalBytes = obj.optLong("totalBytes", 0L),
            savedPath = obj.optString("savedPath"),
            savedUri = obj.optString("savedUri"),
            lyricPath = obj.optString("lyricPath"),
            ext = obj.optString("ext"),
            message = obj.optString("message"),
            warning = obj.optString("warning"),
            createdAt = obj.optLong("createdAt", PlatformTime.currentTimeMillis()),
        )
    }

    /**
     * iOS 侧载每 7 天重签或覆盖安装时，沙盒容器 UUID 可能变化。
     * 若历史记录中的旧绝对路径不存在，则在当前容器搜索目录里按文件名自动重绑定。
     */
    private fun rebaseTaskForSearchDirs(task: DownloadTask, dirs: List<KmpFile>): DownloadTask {
        if (task.savedPath.isBlank() || dirs.isEmpty()) return task
        val oldFile = KmpFile(task.savedPath)
        if (oldFile.exists()) return task
        val baseName = oldFile.name
        if (baseName.isBlank()) return task
        val foundAudio = dirs.map { it.child(baseName) }.firstOrNull { it.exists() && it.length() > 0L }
            ?: return task
        val rebasedLyric = if (task.lyricPath.isNotBlank() && !KmpFile(task.lyricPath).exists()) {
            val lrcName = KmpFile(task.lyricPath).name
            dirs.map { it.child(lrcName) }.firstOrNull { it.exists() }?.absolutePath.orEmpty()
        } else {
            task.lyricPath
        }
        return task.copy(
            savedPath = foundAudio.absolutePath,
            savedUri = "file://${foundAudio.absolutePath}",
            lyricPath = rebasedLyric,
        )
    }

    // ───────────────────────── 一次性常量 ─────────────────────────

}

private val MUSIC_SOURCE_LIST: List<MusicSource> = buildList {
    MusicSource.entries.forEach { add(it) }
}
