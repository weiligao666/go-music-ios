package com.gomusicdl.shared.data

import com.gomusicdl.shared.engine.CryptoUtils
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.ListeningStats
import com.gomusicdl.shared.model.LocalCollection
import com.gomusicdl.shared.model.LyricOverride
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.PlatformListenSyncStatus
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.WebDavConfig
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.PlatformHttp
import com.gomusicdl.shared.platform.PlatformHttpRequest
import com.gomusicdl.shared.platform.PlatformTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

enum class RestoreMergeMode(val label: String) {
    MERGE("合并恢复（保留本机已有数据）"),
    OVERWRITE("覆盖恢复（以备份为准）"),
}

data class CollectionBackup(
    val meta: LocalCollection,
    val songs: List<Song>,
)

data class AppBackupPayload(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val appVersion: String = "",
    val exportedAtMs: Long = PlatformTime.currentTimeMillis(),
    val favorites: List<Song> = emptyList(),
    val recentPlayed: List<Song> = emptyList(),
    val collections: List<CollectionBackup> = emptyList(),
    val boundPlaylists: List<Playlist> = emptyList(),
    val listeningStats: ListeningStats = ListeningStats(),
    val searchHistory: List<String> = emptyList(),
    val lyricOffsets: Map<String, Long> = emptyMap(),
    val lyricOverrides: Map<String, LyricOverride> = emptyMap(),
    val settings: AppSettings? = null,
    val cookies: Map<String, String> = emptyMap(),
) {
    fun summarize(): BackupSummary = BackupSummary(
        exportedAtMs = exportedAtMs,
        appVersion = appVersion,
        favoritesCount = favorites.size,
        recentCount = recentPlayed.size,
        collectionsCount = collections.size,
        collectionSongsCount = collections.sumOf { it.songs.size },
        boundPlaylistsCount = boundPlaylists.size,
        listeningTotalSeconds = listeningStats.grandTotalSeconds,
        lyricCustomizationsCount = lyricOffsets.size + lyricOverrides.size,
        hasSettings = settings != null,
        cookiesCount = cookies.size,
    )

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

data class BackupSummary(
    val exportedAtMs: Long,
    val appVersion: String,
    val favoritesCount: Int,
    val recentCount: Int,
    val collectionsCount: Int,
    val collectionSongsCount: Int,
    val boundPlaylistsCount: Int,
    val listeningTotalSeconds: Long,
    val lyricCustomizationsCount: Int,
    val hasSettings: Boolean,
    val cookiesCount: Int,
) {
    fun formatExportTime(): String {
        if (exportedAtMs <= 0L) return "未知时间"
        return PlatformTime.formatDateTimeMinute(exportedAtMs)
    }
}

object BackupManager {

    const val WEBDAV_BACKUP_FILENAME = "gomusic-backup-latest.json"

    fun buildSnapshot(
        repository: AppRepository,
        appVersion: String,
        includeSensitive: Boolean = false,
    ): AppBackupPayload {
        val collections = repository.collections.value.map { meta ->
            CollectionBackup(meta = meta, songs = repository.getCollectionSongs(meta.id))
        }
        return AppBackupPayload(
            schemaVersion = AppBackupPayload.CURRENT_SCHEMA_VERSION,
            appVersion = appVersion,
            exportedAtMs = PlatformTime.currentTimeMillis(),
            favorites = repository.favorites.value,
            recentPlayed = repository.recentPlayed.value,
            collections = collections,
            boundPlaylists = repository.boundPlaylists.value,
            listeningStats = repository.listeningStats.value,
            searchHistory = repository.searchHistory.value,
            lyricOffsets = repository.lyricOffsets.value,
            lyricOverrides = repository.lyricOverrides.value,
            settings = repository.settings.value,
            cookies = if (includeSensitive) repository.cookies.value else emptyMap(),
        )
    }

    fun encodeBackupJson(
        payload: AppBackupPayload,
        includeSensitive: Boolean = false,
    ): String {
        val root = JSONObject().apply {
            put("app", "GoMusicDL")
            put("schemaVersion", payload.schemaVersion)
            put("appVersion", payload.appVersion)
            put("exportedAtMs", payload.exportedAtMs)
            put("favorites", JSONArray().apply { payload.favorites.forEach { put(AppRepository.songToJson(it)) } })
            put("recentPlayed", JSONArray().apply { payload.recentPlayed.forEach { put(AppRepository.songToJson(it)) } })
            put("collections", JSONArray().apply {
                payload.collections.forEach { cb ->
                    put(
                        JSONObject()
                            .put("id", cb.meta.id)
                            .put("name", cb.meta.name)
                            .put("description", cb.meta.description)
                            .put("cover", cb.meta.cover)
                            .put("createdAt", cb.meta.createdAt)
                            .put("songs", JSONArray().apply { cb.songs.forEach { put(AppRepository.songToJson(it)) } })
                    )
                }
            })
            put("boundPlaylists", JSONArray().apply {
                payload.boundPlaylists.forEach { put(AppRepository.playlistToJson(it)) }
            })
            put("listeningStats", AppRepository.listeningStatsToJson(payload.listeningStats))
            put("searchHistory", JSONArray(payload.searchHistory))
            put("lyricOffsets", JSONObject().apply {
                payload.lyricOffsets.forEach { (k, v) -> if (v != 0L) put(k, v) }
            })
            put("lyricOverrides", JSONObject().apply {
                payload.lyricOverrides.forEach { (k, ov) ->
                    put(
                        k,
                        JSONObject()
                            .put("targetSong", AppRepository.songToJson(ov.targetSong))
                            .put("updatedAtMs", ov.updatedAtMs)
                    )
                }
            })
            payload.settings?.let {
                put("settings", AppRepository.settingsToJson(it, includeSensitive = includeSensitive))
            }
            if (includeSensitive && payload.cookies.isNotEmpty()) {
                put("cookies", JSONObject().apply {
                    payload.cookies.forEach { (k, v) -> if (v.isNotBlank()) put(k, v) }
                })
            }
        }
        return root.toString(2)
    }

    fun decodeBackupJson(
        rawJson: String,
        fallbackSettings: AppSettings = AppSettings(),
    ): Result<AppBackupPayload> = runCatching {
        val trimmed = rawJson.trim().removePrefix("\uFEFF")
        require(trimmed.startsWith("{")) { "备份文件格式无效（非 JSON 对象）" }
        val root = JSONObject(trimmed)
        val hasKnownSection = root.has("favorites") || root.has("collections") ||
            root.has("listeningStats") || root.has("settings") || root.has("boundPlaylists")
        require(hasKnownSection) { "未识别到 Go Music 备份数据字段" }

        fun parseSongs(arr: JSONArray?): List<Song> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { idx ->
                arr.optJSONObject(idx)?.let(AppRepository::jsonToSong)
            }
        }

        val collections = mutableListOf<CollectionBackup>()
        root.optJSONArray("collections")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val songs = parseSongs(obj.optJSONArray("songs"))
                val id = obj.optLong("id").takeIf { it > 0L } ?: (PlatformTime.currentTimeMillis() + i)
                val meta = LocalCollection(
                    id = id,
                    name = obj.optString("name").ifBlank { "导入歌单" },
                    description = obj.optString("description"),
                    cover = obj.optString("cover").ifBlank { songs.firstOrNull()?.cover.orEmpty() },
                    trackCount = songs.size,
                    createdAt = obj.optLong("createdAt").takeIf { it > 0L } ?: id,
                )
                collections.add(CollectionBackup(meta, songs))
            }
        }

        val boundPlaylists = mutableListOf<Playlist>()
        root.optJSONArray("boundPlaylists")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(AppRepository::jsonToPlaylist)?.let(boundPlaylists::add)
            }
        }

        val listeningStats = root.optJSONObject("listeningStats")
            ?.let(AppRepository::jsonToListeningStats)
            ?: ListeningStats()

        val searchHistory = mutableListOf<String>()
        root.optJSONArray("searchHistory")?.let { arr ->
            for (i in 0 until arr.length()) {
                val q = arr.optString(i).trim()
                if (q.isNotEmpty()) searchHistory.add(q)
            }
        }

        val lyricOffsets = LinkedHashMap<String, Long>()
        root.optJSONObject("lyricOffsets")?.let { obj ->
            for (k in obj.keys()) {
                val v = obj.optLong(k, 0L).coerceIn(-30_000L, 30_000L)
                if (k.isNotBlank() && v != 0L) lyricOffsets[k] = v
            }
        }

        val lyricOverrides = LinkedHashMap<String, LyricOverride>()
        root.optJSONObject("lyricOverrides")?.let { obj ->
            for (k in obj.keys()) {
                val item = obj.optJSONObject(k) ?: continue
                val sObj = item.optJSONObject("targetSong") ?: continue
                lyricOverrides[k] = LyricOverride(
                    targetSong = AppRepository.jsonToSong(sObj),
                    updatedAtMs = item.optLong("updatedAtMs", 0L),
                )
            }
        }

        val settings = root.optJSONObject("settings")?.let { sObj ->
            AppRepository.jsonToSettings(sObj, fallbackSettings)
        }

        val cookies = LinkedHashMap<String, String>()
        root.optJSONObject("cookies")?.let { cObj ->
            for (k in cObj.keys()) {
                val v = cObj.optString(k).trim()
                if (k.isNotBlank() && v.isNotEmpty()) cookies[k] = v
            }
        }

        AppBackupPayload(
            schemaVersion = root.optInt("schemaVersion", 1),
            appVersion = root.optString("appVersion"),
            exportedAtMs = root.optLong("exportedAtMs", 0L),
            favorites = parseSongs(root.optJSONArray("favorites")),
            recentPlayed = parseSongs(root.optJSONArray("recentPlayed")),
            collections = collections,
            boundPlaylists = boundPlaylists,
            listeningStats = listeningStats,
            searchHistory = searchHistory,
            lyricOffsets = lyricOffsets,
            lyricOverrides = lyricOverrides,
            settings = settings,
            cookies = cookies,
        )
    }

    fun applyRestore(
        repository: AppRepository,
        payload: AppBackupPayload,
        mode: RestoreMergeMode,
        restoreCookies: Boolean = false,
    ): BackupSummary {
        when (mode) {
            RestoreMergeMode.OVERWRITE -> {
                repository.replaceFavorites(payload.favorites)
                repository.replaceRecentPlayed(payload.recentPlayed)
                repository.replaceCollections(payload.collections.map { it.meta to it.songs })
                repository.replaceBoundPlaylists(payload.boundPlaylists)
                repository.replaceListeningStats(payload.listeningStats)
                repository.replaceSearchHistory(payload.searchHistory)
                repository.replaceLyricOffsets(payload.lyricOffsets)
                repository.replaceLyricOverrides(payload.lyricOverrides)
                payload.settings?.let { repository.applyRestoredSettings(it) }
                if (restoreCookies && payload.cookies.isNotEmpty()) {
                    repository.applyRestoredCookies(payload.cookies, overwrite = true)
                }
            }
            RestoreMergeMode.MERGE -> {
                repository.replaceFavorites(mergeSongLists(repository.favorites.value, payload.favorites))
                repository.replaceRecentPlayed(mergeSongLists(repository.recentPlayed.value, payload.recentPlayed))
                val localCols = repository.collections.value.map { CollectionBackup(it, repository.getCollectionSongs(it.id)) }
                val mergedCols = mergeCollections(localCols, payload.collections)
                repository.replaceCollections(mergedCols.map { it.meta to it.songs })
                repository.replaceBoundPlaylists(mergePlaylists(repository.boundPlaylists.value, payload.boundPlaylists))
                repository.replaceListeningStats(mergeListeningStats(repository.listeningStats.value, payload.listeningStats))
                repository.replaceSearchHistory((repository.searchHistory.value + payload.searchHistory).distinct().take(20))
                repository.replaceLyricOffsets(payload.lyricOffsets + repository.lyricOffsets.value)
                repository.replaceLyricOverrides(payload.lyricOverrides + repository.lyricOverrides.value)
                payload.settings?.let { repository.applyRestoredSettings(it) }
                if (restoreCookies && payload.cookies.isNotEmpty()) {
                    repository.applyRestoredCookies(payload.cookies, overwrite = false)
                }
            }
        }
        return payload.summarize()
    }

    internal fun mergeSongLists(local: List<Song>, incoming: List<Song>): List<Song> {
        val seen = HashSet<String>(local.size + incoming.size)
        val out = ArrayList<Song>(local.size + incoming.size)
        local.forEach { if (seen.add(it.uniqueKey)) out.add(it) }
        incoming.forEach { if (seen.add(it.uniqueKey)) out.add(it) }
        return out
    }

    internal fun mergePlaylists(local: List<Playlist>, incoming: List<Playlist>): List<Playlist> {
        val seen = HashSet<String>()
        val out = ArrayList<Playlist>()
        local.forEach { if (seen.add("${it.source}::${it.id}")) out.add(it) }
        incoming.forEach { if (seen.add("${it.source}::${it.id}")) out.add(it) }
        return out
    }

    internal fun mergeCollections(
        local: List<CollectionBackup>,
        incoming: List<CollectionBackup>,
    ): List<CollectionBackup> {
        val out = local.toMutableList()
        val usedIds = out.map { it.meta.id }.toMutableSet()
        for (inc in incoming) {
            val matchIdx = out.indexOfFirst {
                it.meta.id == inc.meta.id ||
                    it.meta.name.trim().equals(inc.meta.name.trim(), ignoreCase = true)
            }
            if (matchIdx >= 0) {
                val cur = out[matchIdx]
                val mergedSongs = mergeSongLists(cur.songs, inc.songs)
                out[matchIdx] = CollectionBackup(
                    meta = cur.meta.copy(
                        trackCount = mergedSongs.size,
                        cover = cur.meta.cover.ifBlank { inc.meta.cover.ifBlank { mergedSongs.firstOrNull()?.cover.orEmpty() } },
                    ),
                    songs = mergedSongs,
                )
            } else {
                var newId = inc.meta.id.takeIf { it > 0L } ?: PlatformTime.currentTimeMillis()
                while (!usedIds.add(newId)) newId++
                out.add(
                    CollectionBackup(
                        meta = inc.meta.copy(id = newId, trackCount = inc.songs.size),
                        songs = inc.songs,
                    )
                )
            }
        }
        return out
    }

    internal fun mergeListeningStats(local: ListeningStats, incoming: ListeningStats): ListeningStats {
        val today = ListeningStats.dateKeyFor()
        val localToday = local.todaySecondsFor(today)
        val incToday = incoming.todaySecondsFor(today)
        val mergedBySource = local.localBySourceSeconds.toMutableMap()
        incoming.localBySourceSeconds.forEach { (src, secs) ->
            mergedBySource[src] = maxOf(mergedBySource[src] ?: 0L, secs)
        }
        val mergedPlatforms = ListeningStats.defaultPlatforms().toMutableMap()
        ListeningStats.SYNCED_LISTEN_SOURCES.forEach { src ->
            val a = local.platforms[src.id]
            val b = incoming.platforms[src.id]
            if (a != null && b != null) {
                val manual = when {
                    a.isManualOverride && b.isManualOverride -> maxOf(a.manualSeconds, b.manualSeconds)
                    a.isManualOverride -> a.manualSeconds
                    b.isManualOverride -> b.manualSeconds
                    else -> -1L
                }
                val preferB = b.syncedSeconds > a.syncedSeconds || (b.syncedSeconds == a.syncedSeconds && b.lastSyncedAtMs > a.lastSyncedAtMs)
                val primary = if (preferB) b else a
                val secondary = if (preferB) a else b
                mergedPlatforms[src.id] = primary.copy(
                    syncedSeconds = maxOf(a.syncedSeconds, b.syncedSeconds),
                    manualSeconds = manual,
                    includeInTotal = a.includeInTotal,
                    listenSongsCount = maxOf(a.listenSongsCount, b.listenSongsCount),
                    levelText = primary.levelText.ifBlank { secondary.levelText },
                    accountName = primary.accountName.ifBlank { secondary.accountName },
                    status = if (primary.status == PlatformListenSyncStatus.IDLE) secondary.status else primary.status,
                )
            } else if (a != null) {
                mergedPlatforms[src.id] = a
            } else if (b != null) {
                mergedPlatforms[src.id] = b
            }
        }
        return ListeningStats(
            localTotalSeconds = maxOf(local.localTotalSeconds, incoming.localTotalSeconds),
            todayDate = today,
            todayLocalSeconds = maxOf(localToday, incToday),
            localBySourceSeconds = mergedBySource,
            includeLocalInTotal = local.includeLocalInTotal,
            platforms = mergedPlatforms,
        )
    }

    // ==================== M3U8 Playlist Export / Import ====================

    fun exportPlaylistToM3u8(playlistName: String, songs: List<Song>): String {
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        if (playlistName.isNotBlank()) {
            sb.append("#PLAYLIST:").append(playlistName.replace('\n', ' ').trim()).append('\n')
        }
        for (song in songs) {
            val dur = if (song.duration > 0) song.duration else -1
            val label = if (song.artist.isNotBlank()) "${song.artist} - ${song.name}" else song.name
            sb.append("#EXTINF:").append(dur).append(',').append(label.replace('\n', ' ')).append('\n')
            val metaJson = AppRepository.songToJson(song).toString().replace('\n', ' ')
            sb.append("#EXT-GOMUSIC:").append(metaJson).append('\n')
            val target = song.extra["file_path"]?.takeIf { it.isNotBlank() }
                ?: song.localUri.takeIf { it.isNotBlank() }
                ?: song.link.takeIf { it.isNotBlank() }
                ?: "gomusic://${song.source}/${song.id}"
            sb.append(target).append('\n')
        }
        return sb.toString()
    }

    fun parseM3u8(
        rawText: String,
        fallbackName: String = "导入的 M3U8 歌单",
    ): Pair<String, List<Song>> {
        val lines = rawText.removePrefix("\uFEFF").lines()
        var playlistName = fallbackName
        var pendingDuration = 0
        var pendingLabel = ""
        var pendingGoMusicSong: Song? = null
        val songs = mutableListOf<Song>()
        var syntheticIdx = 0

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#PLAYLIST:", ignoreCase = true) -> {
                    line.substringAfter(':').trim().takeIf { it.isNotEmpty() }?.let { playlistName = it }
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val body = line.substringAfter(':')
                    val commaIdx = body.indexOf(',')
                    if (commaIdx >= 0) {
                        pendingDuration = body.substring(0, commaIdx).trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                        pendingLabel = body.substring(commaIdx + 1).trim()
                    } else {
                        pendingLabel = body.trim()
                    }
                }
                line.startsWith("#EXT-GOMUSIC:", ignoreCase = true) -> {
                    val jsonStr = line.substringAfter(':').trim()
                    pendingGoMusicSong = runCatching { AppRepository.jsonToSong(JSONObject(jsonStr)) }.getOrNull()
                }
                line.startsWith("#") -> Unit
                else -> {
                    val restored = pendingGoMusicSong
                    if (restored != null) {
                        songs.add(restored)
                    } else {
                        val isLocalPath = line.startsWith("file://", ignoreCase = true) ||
                            line.startsWith("content://", ignoreCase = true) ||
                            line.startsWith("/") ||
                            Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(line)
                        val fileNameStem = line.substringAfterLast('/').substringAfterLast('\\')
                            .substringBeforeLast('.')
                            .ifBlank { line }
                        val rawTitle = pendingLabel.ifBlank { fileNameStem }
                        val parts = rawTitle.split(" - ", limit = 2)
                        val artist = if (parts.size == 2) parts[0].trim() else ""
                        val title = if (parts.size == 2) parts[1].trim() else rawTitle.trim()
                        val ext = line.substringAfterLast('.', "").lowercase()
                            .takeIf { it in setOf("mp3", "flac", "wav", "m4a", "ogg", "aac") }.orEmpty()
                        val localFileExists = isLocalPath && !line.startsWith("content://") && runCatching {
                            val p = if (line.startsWith("file://")) line.removePrefix("file://") else line
                            KmpFile(p).exists()
                        }.getOrDefault(false)
                        syntheticIdx++
                        songs.add(
                            Song(
                                id = "m3u_${syntheticIdx}_${title.hashCode()}",
                                name = title.ifBlank { "未知歌曲 $syntheticIdx" },
                                artist = artist,
                                duration = pendingDuration,
                                source = if (localFileExists || line.startsWith("content://")) MusicSource.LOCAL.id else MusicSource.NETEASE.id,
                                ext = ext,
                                link = if (line.startsWith("http")) line else "",
                                isLocal = localFileExists || line.startsWith("content://"),
                                localUri = when {
                                    line.startsWith("content://") || line.startsWith("file://") -> line
                                    localFileExists -> "file://$line"
                                    else -> ""
                                },
                                extra = if (localFileExists) mapOf("file_path" to line.removePrefix("file://")) else emptyMap(),
                            )
                        )
                    }
                    pendingDuration = 0
                    pendingLabel = ""
                    pendingGoMusicSong = null
                }
            }
        }
        return playlistName to songs
    }

    // ==================== WebDAV Cloud Backup & Restore ====================

    private fun buildWebDavBackupUrl(config: WebDavConfig): Pair<String, String?> {
        val base = config.url.trim().trimEnd('/')
        require(base.startsWith("http://") || base.startsWith("https://")) {
            "请先在上方填写有效的 WebDAV 服务器地址（以 http:// 或 https:// 开头）"
        }
        val remoteDir = config.remoteDir.trim().trim('/')
        val auth = if (config.username.isNotBlank()) {
            "Basic " + CryptoUtils.base64Encode("${config.username}:${config.password}".encodeToByteArray())
        } else null
        val url = if (remoteDir.isNotEmpty()) {
            "$base/$remoteDir/$WEBDAV_BACKUP_FILENAME"
        } else {
            "$base/$WEBDAV_BACKUP_FILENAME"
        }
        return url to auth
    }

    suspend fun uploadBackupToWebDav(
        config: WebDavConfig,
        jsonContent: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val base = config.url.trim().trimEnd('/')
            val (targetUrl, auth) = buildWebDavBackupUrl(config)
            val remoteDir = config.remoteDir.trim().trim('/')
            val authHeaders = if (auth != null) mapOf("Authorization" to auth) else emptyMap()
            if (remoteDir.isNotEmpty()) {
                runCatching {
                    PlatformHttp.execute(
                        PlatformHttpRequest(
                            url = "$base/$remoteDir/",
                            method = "MKCOL",
                            headers = authHeaders,
                        )
                    )
                }
            }
            val resp = PlatformHttp.execute(
                PlatformHttpRequest(
                    url = targetUrl,
                    method = "PUT",
                    headers = authHeaders,
                    body = jsonContent.encodeToByteArray(),
                    contentType = "application/json; charset=utf-8",
                )
            )
            if (resp.code in 200..299) {
                "已成功备份至 WebDAV（$WEBDAV_BACKUP_FILENAME）"
            } else {
                throw IllegalStateException("WebDAV 上传失败：HTTP ${resp.code}")
            }
        }
    }

    suspend fun downloadBackupFromWebDav(config: WebDavConfig): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val (targetUrl, auth) = buildWebDavBackupUrl(config)
            val authHeaders = if (auth != null) mapOf("Authorization" to auth) else emptyMap()
            val resp = PlatformHttp.execute(
                PlatformHttpRequest(
                    url = targetUrl,
                    method = "GET",
                    headers = authHeaders,
                )
            )
            if (resp.code == 404) {
                throw IllegalStateException("WebDAV 远端未找到备份文件（$WEBDAV_BACKUP_FILENAME）")
            }
            if (resp.code !in 200..299) {
                throw IllegalStateException("WebDAV 下载失败：HTTP ${resp.code}")
            }
            resp.bodyString().takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("远端备份文件内容为空")
        }
    }
}
