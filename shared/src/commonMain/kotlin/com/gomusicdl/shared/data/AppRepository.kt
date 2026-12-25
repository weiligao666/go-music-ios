package com.gomusicdl.shared.data

import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.AppIconPreset
import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.DesktopLyricsCardStep
import com.gomusicdl.shared.model.DownloadDirMode
import com.gomusicdl.shared.model.DownloadStatus
import com.gomusicdl.shared.model.DownloadTask
import com.gomusicdl.shared.model.EqPreset
import com.gomusicdl.shared.model.ListeningStats
import com.gomusicdl.shared.model.LocalCollection
import com.gomusicdl.shared.model.LyricOverride
import com.gomusicdl.shared.model.LyricSecondaryMode
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.PlayMode
import com.gomusicdl.shared.model.PlatformListenStat
import com.gomusicdl.shared.model.PlatformListenSyncStatus
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.SavedPlaybackState
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.SplashCoverMode
import com.gomusicdl.shared.model.SurroundPreset
import com.gomusicdl.shared.model.ThemeMode
import com.gomusicdl.shared.model.WebDavConfig
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.PlatformLock
import com.gomusicdl.shared.platform.PlatformTime
import com.gomusicdl.shared.platform.withLock
import com.gomusicdl.shared.player.DesktopLyricsCycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile

/**
 * Multiplatform persistent repository storing settings, cookies, favorites, recent plays,
 * local collections, bound playlists, listening duration stats, lyric offsets/overrides,
 * download history, and playback resume state inside [storageRootDir].
 */
class AppRepository(storageRootDir: KmpFile) {

    constructor(storageRootPath: String) : this(KmpFile(storageRootPath))

    private val lock = PlatformLock()
    private val rootDir: KmpFile = storageRootDir.mkdirs()
    private val dataDir: KmpFile = rootDir.child("library").mkdirs()
    private val prefsFile: KmpFile = rootDir.child("prefs.json")
    private val cookieFile: KmpFile = rootDir.child("cookies.json")

    private val prefsObj: JSONObject = loadJsonFile(prefsFile)
    private val cookieObj: JSONObject = loadJsonFile(cookieFile)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _cookies = MutableStateFlow(loadAllCookies())
    val cookies: StateFlow<Map<String, String>> = _cookies.asStateFlow()

    private val _searchHistory = MutableStateFlow(loadSearchHistory())
    val searchHistory: StateFlow<List<String>> = _searchHistory.asStateFlow()

    private val _favorites = MutableStateFlow(loadSongList("favorites.json"))
    val favorites: StateFlow<List<Song>> = _favorites.asStateFlow()

    private val _recentPlayed = MutableStateFlow(loadSongList("recent.json"))
    val recentPlayed: StateFlow<List<Song>> = _recentPlayed.asStateFlow()

    private val _collections = MutableStateFlow(loadCollections())
    val collections: StateFlow<List<LocalCollection>> = _collections.asStateFlow()

    private val _boundPlaylists = MutableStateFlow(loadBoundPlaylists())
    val boundPlaylists: StateFlow<List<Playlist>> = _boundPlaylists.asStateFlow()

    private val _listeningStats = MutableStateFlow(loadListeningStats())
    val listeningStats: StateFlow<ListeningStats> = _listeningStats.asStateFlow()

    private val _lyricOffsets = MutableStateFlow(loadLyricOffsets())
    val lyricOffsets: StateFlow<Map<String, Long>> = _lyricOffsets.asStateFlow()

    private val _lyricOverrides = MutableStateFlow(loadLyricOverrides())
    val lyricOverrides: StateFlow<Map<String, LyricOverride>> = _lyricOverrides.asStateFlow()

    private val _lastWebDavBackupMs = MutableStateFlow(prefsObj.optLong("last_webdav_backup_ms", 0L))
    val lastWebDavBackupMs: StateFlow<Long> = _lastWebDavBackupMs.asStateFlow()

    @Volatile
    private var lastListeningSaveMs: Long = 0L

    private fun loadJsonFile(file: KmpFile): JSONObject {
        if (!file.exists()) return JSONObject()
        return runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
    }

    private fun writeAtomic(target: KmpFile, content: String) {
        runCatching {
            val tmp = KmpFile("${target.absolutePath}.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(target)) {
                target.writeText(content)
                tmp.delete()
            }
        }
    }

    private fun persistPrefs() {
        lock.withLock {
            writeAtomic(prefsFile, prefsObj.toString())
        }
    }

    private fun persistCookies() {
        lock.withLock {
            writeAtomic(cookieFile, cookieObj.toString())
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        lock.withLock {
            val previous = _settings.value
            val candidate = normalizeSettingsRelations(transform(previous))
            storeSettings(DesktopLyricsCycle.normalize(previous, candidate))
        }
    }

    private fun normalizeSettingsRelations(updated: AppSettings): AppSettings {
        return updated.copy(
            audioCacheMaxMb = updated.audioCacheMaxMb.coerceIn(128, 4096),
            bassBoostStrength = updated.bassBoostStrength.coerceIn(0, 1000),
            crossfadeDurationSec = updated.crossfadeDurationSec.coerceIn(0, 10),
            eqBandLevelsMb = updated.normalizedEqBands,
        )
    }

    fun setDesktopLyricsCardStep(step: DesktopLyricsCardStep) {
        lock.withLock {
            storeSettings(DesktopLyricsCycle.withStep(_settings.value, step))
        }
    }

    private fun storeSettings(updated: AppSettings) {
        _settings.value = updated
        saveSettings(updated)
    }

    private fun loadSettings(): AppSettings {
        if (prefsObj.has("settings_obj")) {
            prefsObj.optJSONObject("settings_obj")?.let { return jsonToSettings(it) }
        }
        return AppSettings()
    }

    private fun saveSettings(s: AppSettings) {
        val obj = settingsToJson(s, includeSensitive = true).apply {
            put("desktopLyricsEnabled", s.desktopLyricsEnabled)
            put("desktopLyricsLocked", s.desktopLyricsLocked)
            put("desktopLyricsCloseOnNextTap", s.desktopLyricsCloseOnNextTap)
            put("splashCoverMode", s.splashCoverMode.value)
            put("customSplashPath", s.customSplashPath)
        }
        prefsObj.put("settings_obj", obj)
        persistPrefs()
    }

    private fun loadAllCookies(): Map<String, String> {
        val map = linkedMapOf<String, String>()
        MusicSource.onlineSources.forEach { src ->
            val v = cookieObj.optString(src.id, "").trim()
            if (v.isNotEmpty()) map[src.id] = v
        }
        return map
    }

    fun setCookie(sourceId: String, cookie: String) {
        lock.withLock {
            val cleaned = cookie.trim()
            if (cleaned.isEmpty()) {
                cookieObj.put(sourceId, null)
                _cookies.value = _cookies.value - sourceId
            } else {
                cookieObj.put(sourceId, cleaned)
                _cookies.value = _cookies.value + (sourceId to cleaned)
            }
            persistCookies()
        }
    }

    fun addSearchHistory(query: String) {
        lock.withLock {
            val q = query.trim()
            if (q.isEmpty()) return
            val next = (listOf(q) + _searchHistory.value.filterNot { it.equals(q, ignoreCase = true) }).take(20)
            _searchHistory.value = next
            prefsObj.put("search_history", JSONArray(next))
            persistPrefs()
        }
    }

    fun clearSearchHistory() {
        lock.withLock {
            _searchHistory.value = emptyList()
            prefsObj.put("search_history", null)
            persistPrefs()
        }
    }

    private fun loadSearchHistory(): List<String> {
        val arr = prefsObj.optJSONArray("search_history") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
    }

    fun toggleFavorite(song: Song): Boolean = lock.withLock {
        val current = _favorites.value
        val exists = current.any { it.uniqueKey == song.uniqueKey }
        val next = if (exists) current.filterNot { it.uniqueKey == song.uniqueKey } else listOf(song) + current
        _favorites.value = next
        saveSongList("favorites.json", next)
        !exists
    }

    fun isFavorite(song: Song?): Boolean {
        if (song == null) return false
        return _favorites.value.any { it.uniqueKey == song.uniqueKey }
    }

    fun recordPlayed(song: Song) = lock.withLock {
        val next = (listOf(song) + _recentPlayed.value.filterNot { it.uniqueKey == song.uniqueKey }).take(100)
        _recentPlayed.value = next
        saveSongList("recent.json", next)
    }

    fun reorderFavorites(songs: List<Song>) = lock.withLock {
        _favorites.value = songs
        saveSongList("favorites.json", songs)
    }

    fun addFavoritesBatch(songs: List<Song>): Int = lock.withLock {
        if (songs.isEmpty()) return@withLock 0
        val existingKeys = _favorites.value.mapTo(HashSet()) { it.uniqueKey }
        val toAdd = songs.filter { existingKeys.add(it.uniqueKey) }
        if (toAdd.isEmpty()) return@withLock 0
        val next = toAdd + _favorites.value
        _favorites.value = next
        saveSongList("favorites.json", next)
        toAdd.size
    }

    fun removeFavoritesBatch(songKeys: Set<String>): Int = lock.withLock {
        if (songKeys.isEmpty()) return@withLock 0
        val prev = _favorites.value
        val next = prev.filterNot { it.uniqueKey in songKeys }
        val removed = prev.size - next.size
        if (removed > 0) {
            _favorites.value = next
            saveSongList("favorites.json", next)
        }
        removed
    }

    fun reorderRecentPlayed(songs: List<Song>) = lock.withLock {
        _recentPlayed.value = songs
        saveSongList("recent.json", songs)
    }

    fun removeRecentPlayedBatch(songKeys: Set<String>): Int = lock.withLock {
        if (songKeys.isEmpty()) return@withLock 0
        val prev = _recentPlayed.value
        val next = prev.filterNot { it.uniqueKey in songKeys }
        val removed = prev.size - next.size
        if (removed > 0) {
            _recentPlayed.value = next
            saveSongList("recent.json", next)
        }
        removed
    }

    /**
     * Purges deleted local song keys across Favorites, Recent Played, and all Local Collections.
     */
    fun purgeDeletedSongs(songKeys: Set<String>) {
        if (songKeys.isEmpty()) return
        removeFavoritesBatch(songKeys)
        removeRecentPlayedBatch(songKeys)
        _collections.value.forEach { col ->
            removeSongsFromCollection(col.id, songKeys)
        }
    }

    // --- Local Collections (自建歌单) ---

    fun createCollection(name: String, description: String = "", songs: List<Song> = emptyList()): LocalCollection = lock.withLock {
        var id = PlatformTime.currentTimeMillis()
        while (_collections.value.any { it.id == id }) id++
        val col = LocalCollection(
            id = id,
            name = name.trim().ifEmpty { "新建歌单" },
            description = description.trim(),
            cover = songs.firstOrNull()?.cover.orEmpty(),
            trackCount = songs.size,
            createdAt = id,
        )
        saveSongList("col_$id.json", songs)
        val next = listOf(col) + _collections.value
        _collections.value = next
        saveCollections(next)
        col
    }

    fun renameCollection(collectionId: Long, newName: String, newDescription: String? = null): Boolean = lock.withLock {
        val cleaned = newName.trim()
        if (cleaned.isEmpty()) return@withLock false
        var changed = false
        val next = _collections.value.map { col ->
            if (col.id == collectionId) {
                changed = true
                col.copy(
                    name = cleaned,
                    description = newDescription?.trim() ?: col.description,
                )
            } else col
        }
        if (changed) {
            _collections.value = next
            saveCollections(next)
        }
        changed
    }

    fun deleteCollection(collectionId: Long) = lock.withLock {
        dataDir.child("col_$collectionId.json").delete()
        val next = _collections.value.filterNot { it.id == collectionId }
        _collections.value = next
        saveCollections(next)
    }

    fun getCollectionSongs(collectionId: Long): List<Song> = loadSongList("col_$collectionId.json")

    fun addSongToCollection(collectionId: Long, song: Song) {
        addSongsToCollection(collectionId, listOf(song))
    }

    fun addSongsToCollection(collectionId: Long, songs: List<Song>): Int = lock.withLock {
        if (songs.isEmpty()) return@withLock 0
        val cur = getCollectionSongs(collectionId)
        val existingKeys = cur.mapTo(HashSet()) { it.uniqueKey }
        val toAdd = songs.filter { existingKeys.add(it.uniqueKey) }
        if (toAdd.isEmpty()) return@withLock 0
        val nextSongs = toAdd + cur
        saveSongList("col_$collectionId.json", nextSongs)
        updateCollectionMeta(collectionId, nextSongs)
        toAdd.size
    }

    fun removeSongFromCollection(collectionId: Long, songKey: String) {
        removeSongsFromCollection(collectionId, setOf(songKey))
    }

    fun removeSongsFromCollection(collectionId: Long, songKeys: Set<String>): Int = lock.withLock {
        if (songKeys.isEmpty()) return@withLock 0
        val cur = getCollectionSongs(collectionId)
        val nextSongs = cur.filterNot { it.uniqueKey in songKeys }
        val removed = cur.size - nextSongs.size
        if (removed > 0) {
            saveSongList("col_$collectionId.json", nextSongs)
            updateCollectionMeta(collectionId, nextSongs)
        }
        removed
    }

    fun reorderCollectionSongs(collectionId: Long, songs: List<Song>) = lock.withLock {
        saveSongList("col_$collectionId.json", songs)
        updateCollectionMeta(collectionId, songs)
    }

    private fun updateCollectionMeta(collectionId: Long, songs: List<Song>) {
        val next = _collections.value.map { col ->
            if (col.id == collectionId) {
                col.copy(
                    trackCount = songs.size,
                    cover = col.cover.ifBlank { songs.firstOrNull()?.cover.orEmpty() },
                )
            } else col
        }
        _collections.value = next
        saveCollections(next)
    }

    private fun loadCollections(): List<LocalCollection> {
        val file = dataDir.child("collections.json")
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { idx ->
                val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                LocalCollection(
                    id = obj.optLong("id"),
                    name = obj.optString("name"),
                    description = obj.optString("description"),
                    cover = obj.optString("cover"),
                    trackCount = obj.optInt("trackCount"),
                    createdAt = obj.optLong("createdAt"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun saveCollections(list: List<LocalCollection>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("description", c.description)
                    .put("cover", c.cover)
                    .put("trackCount", c.trackCount)
                    .put("createdAt", c.createdAt)
            )
        }
        writeAtomic(dataDir.child("collections.json"), arr.toString())
    }

    // --- Bound Platform Playlists ---

    fun addBoundPlaylist(playlist: Playlist) = lock.withLock {
        val marked = playlist.copy(extra = playlist.extra + ("bound" to "true"))
        val key = "${marked.source}::${marked.id}"
        val next = listOf(marked) + _boundPlaylists.value.filterNot { "${it.source}::${it.id}" == key }
        _boundPlaylists.value = next
        saveBoundPlaylists(next)
    }

    fun removeBoundPlaylist(sourceId: String, playlistId: String) = lock.withLock {
        val key = "$sourceId::$playlistId"
        val next = _boundPlaylists.value.filterNot { "${it.source}::${it.id}" == key }
        if (next.size != _boundPlaylists.value.size) {
            _boundPlaylists.value = next
            saveBoundPlaylists(next)
        }
    }

    fun updateBoundPlaylistMeta(playlist: Playlist) = lock.withLock {
        val key = "${playlist.source}::${playlist.id}"
        if (_boundPlaylists.value.none { "${it.source}::${it.id}" == key }) return@withLock
        val marked = playlist.copy(extra = playlist.extra + ("bound" to "true"))
        val next = _boundPlaylists.value.map { if ("${it.source}::${it.id}" == key) marked else it }
        _boundPlaylists.value = next
        saveBoundPlaylists(next)
    }

    private fun loadBoundPlaylists(): List<Playlist> {
        val file = dataDir.child("bound_playlists.json")
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { idx ->
                val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                jsonToPlaylist(obj)?.let { p -> p.copy(extra = p.extra + ("bound" to "true")) }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveBoundPlaylists(list: List<Playlist>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(playlistToJson(p.copy(extra = p.extra + ("bound" to "true"))))
        }
        writeAtomic(dataDir.child("bound_playlists.json"), arr.toString())
    }

    // --- Listening Duration Stats ---

    fun addLocalListenSeconds(
        deltaSeconds: Long,
        sourceId: String,
        nowMs: Long = PlatformTime.currentTimeMillis(),
        forcePersist: Boolean = false,
    ) = lock.withLock {
        if (deltaSeconds <= 0L) {
            if (forcePersist) saveListeningStats(_listeningStats.value)
            return@withLock
        }
        val dateKey = ListeningStats.dateKeyFor(nowMs)
        val next = _listeningStats.value.withLocalDelta(deltaSeconds, sourceId, dateKey)
        _listeningStats.value = next
        if (forcePersist || nowMs - lastListeningSaveMs >= 10_000L) {
            lastListeningSaveMs = nowMs
            saveListeningStats(next)
        }
    }

    fun flushListeningStats() = lock.withLock {
        lastListeningSaveMs = PlatformTime.currentTimeMillis()
        saveListeningStats(_listeningStats.value)
    }

    fun updatePlatformListenStat(stat: PlatformListenStat) = lock.withLock {
        val next = _listeningStats.value.withPlatformStat(stat)
        _listeningStats.value = next
        lastListeningSaveMs = PlatformTime.currentTimeMillis()
        saveListeningStats(next)
    }

    fun setManualPlatformListenSeconds(sourceId: String, manualSeconds: Long) = lock.withLock {
        val next = _listeningStats.value.withManualPlatformSeconds(sourceId, manualSeconds)
        _listeningStats.value = next
        lastListeningSaveMs = PlatformTime.currentTimeMillis()
        saveListeningStats(next)
    }

    fun setPlatformIncludedInTotal(sourceId: String, included: Boolean) = lock.withLock {
        val next = _listeningStats.value.withPlatformIncluded(sourceId, included)
        _listeningStats.value = next
        lastListeningSaveMs = PlatformTime.currentTimeMillis()
        saveListeningStats(next)
    }

    fun setLocalIncludedInTotal(included: Boolean) = lock.withLock {
        val next = _listeningStats.value.copy(includeLocalInTotal = included)
        _listeningStats.value = next
        lastListeningSaveMs = PlatformTime.currentTimeMillis()
        saveListeningStats(next)
    }

    fun resetLocalListenStats() = lock.withLock {
        val next = _listeningStats.value.copy(
            localTotalSeconds = 0L,
            todayDate = ListeningStats.dateKeyFor(),
            todayLocalSeconds = 0L,
            localBySourceSeconds = emptyMap(),
        )
        _listeningStats.value = next
        lastListeningSaveMs = PlatformTime.currentTimeMillis()
        saveListeningStats(next)
    }

    private fun loadListeningStats(): ListeningStats {
        val file = dataDir.child("listening_stats.json")
        if (!file.exists()) return ListeningStats()
        return runCatching {
            jsonToListeningStats(JSONObject(file.readText()))
        }.getOrDefault(ListeningStats())
    }

    private fun saveListeningStats(stats: ListeningStats) {
        writeAtomic(dataDir.child("listening_stats.json"), listeningStatsToJson(stats).toString())
    }

    // --- Per-Song Lyric Time Offsets & Manual Lyric Overrides ---

    fun getLyricOffsetMs(songKey: String): Long = _lyricOffsets.value[songKey] ?: 0L

    fun setLyricOffsetMs(songKey: String, offsetMs: Long) = lock.withLock {
        if (songKey.isBlank()) return@withLock
        val clamped = offsetMs.coerceIn(-30_000L, 30_000L)
        val next = LinkedHashMap(_lyricOffsets.value)
        if (clamped == 0L) {
            next.remove(songKey)
        } else {
            next.remove(songKey)
            next[songKey] = clamped
            while (next.size > 500) {
                val eldest = next.keys.firstOrNull() ?: break
                next.remove(eldest)
            }
        }
        _lyricOffsets.value = next
        saveLyricOffsets(next)
    }

    fun replaceLyricOffsets(map: Map<String, Long>) = lock.withLock {
        val cleaned = LinkedHashMap<String, Long>()
        map.forEach { (k, v) ->
            val c = v.coerceIn(-30_000L, 30_000L)
            if (k.isNotBlank() && c != 0L) cleaned[k] = c
        }
        _lyricOffsets.value = cleaned
        saveLyricOffsets(cleaned)
    }

    private fun loadLyricOffsets(): Map<String, Long> {
        val file = dataDir.child("lyric_offsets.json")
        if (!file.exists()) return emptyMap()
        return runCatching {
            val obj = JSONObject(file.readText())
            val out = LinkedHashMap<String, Long>()
            for (k in obj.keys()) {
                val v = obj.optLong(k, 0L).coerceIn(-30_000L, 30_000L)
                if (k.isNotBlank() && v != 0L) out[k] = v
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun saveLyricOffsets(map: Map<String, Long>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> if (v != 0L) obj.put(k, v) }
        writeAtomic(dataDir.child("lyric_offsets.json"), obj.toString())
    }

    fun getLyricOverride(songKey: String): LyricOverride? = _lyricOverrides.value[songKey]

    fun setLyricOverride(songKey: String, targetSong: Song) = lock.withLock {
        if (songKey.isBlank()) return@withLock
        val next = LinkedHashMap(_lyricOverrides.value)
        next.remove(songKey)
        next[songKey] = LyricOverride(targetSong = targetSong, updatedAtMs = PlatformTime.currentTimeMillis())
        while (next.size > 300) {
            val eldest = next.keys.firstOrNull() ?: break
            next.remove(eldest)
        }
        _lyricOverrides.value = next
        saveLyricOverrides(next)
    }

    fun clearLyricOverride(songKey: String) = lock.withLock {
        if (songKey !in _lyricOverrides.value) return@withLock
        val next = LinkedHashMap(_lyricOverrides.value)
        next.remove(songKey)
        _lyricOverrides.value = next
        saveLyricOverrides(next)
    }

    fun replaceLyricOverrides(map: Map<String, LyricOverride>) = lock.withLock {
        val cleaned = LinkedHashMap<String, LyricOverride>()
        map.forEach { (k, v) -> if (k.isNotBlank()) cleaned[k] = v }
        _lyricOverrides.value = cleaned
        saveLyricOverrides(cleaned)
    }

    private fun loadLyricOverrides(): Map<String, LyricOverride> {
        val file = dataDir.child("lyric_overrides.json")
        if (!file.exists()) return emptyMap()
        return runCatching {
            val obj = JSONObject(file.readText())
            val out = LinkedHashMap<String, LyricOverride>()
            for (k in obj.keys()) {
                val item = obj.optJSONObject(k) ?: continue
                val songObj = item.optJSONObject("targetSong") ?: continue
                out[k] = LyricOverride(
                    targetSong = jsonToSong(songObj),
                    updatedAtMs = item.optLong("updatedAtMs", 0L),
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun saveLyricOverrides(map: Map<String, LyricOverride>) {
        val obj = JSONObject()
        map.forEach { (k, v) ->
            obj.put(
                k,
                JSONObject()
                    .put("targetSong", songToJson(v.targetSong))
                    .put("updatedAtMs", v.updatedAtMs)
            )
        }
        writeAtomic(dataDir.child("lyric_overrides.json"), obj.toString())
    }

    // --- Backup & Restore Bulk Helpers ---

    fun setLastWebDavBackupMs(ms: Long) = lock.withLock {
        _lastWebDavBackupMs.value = ms
        prefsObj.put("last_webdav_backup_ms", ms)
        persistPrefs()
    }

    fun replaceFavorites(songs: List<Song>) = lock.withLock {
        _favorites.value = songs
        saveSongList("favorites.json", songs)
    }

    fun replaceRecentPlayed(songs: List<Song>) = lock.withLock {
        val capped = songs.take(100)
        _recentPlayed.value = capped
        saveSongList("recent.json", capped)
    }

    fun replaceCollections(items: List<Pair<LocalCollection, List<Song>>>) = lock.withLock {
        val oldIds = _collections.value.map { it.id }.toSet()
        val newIds = items.map { it.first.id }.toSet()
        (oldIds - newIds).forEach { removedId ->
            dataDir.child("col_$removedId.json").delete()
        }
        val metas = items.map { (col, songs) ->
            saveSongList("col_${col.id}.json", songs)
            col.copy(
                trackCount = songs.size,
                cover = col.cover.ifBlank { songs.firstOrNull()?.cover.orEmpty() },
            )
        }
        _collections.value = metas
        saveCollections(metas)
    }

    fun replaceBoundPlaylists(list: List<Playlist>) = lock.withLock {
        val marked = list.map { it.copy(extra = it.extra + ("bound" to "true")) }
        _boundPlaylists.value = marked
        saveBoundPlaylists(marked)
    }

    fun replaceListeningStats(stats: ListeningStats) = lock.withLock {
        _listeningStats.value = stats
        lastListeningSaveMs = PlatformTime.currentTimeMillis()
        saveListeningStats(stats)
    }

    fun replaceSearchHistory(history: List<String>) = lock.withLock {
        val cleaned = history.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(20)
        _searchHistory.value = cleaned
        prefsObj.put("search_history", JSONArray(cleaned))
        persistPrefs()
    }

    fun applyRestoredSettings(restored: AppSettings) {
        updateSettings { restored }
    }

    fun applyRestoredCookies(restored: Map<String, String>, overwrite: Boolean) = lock.withLock {
        if (restored.isEmpty()) return@withLock
        val next = _cookies.value.toMutableMap()
        restored.forEach { (srcId, cookie) ->
            val cleaned = cookie.trim()
            if (cleaned.isNotEmpty() && (overwrite || next[srcId].isNullOrBlank())) {
                cookieObj.put(srcId, cleaned)
                next[srcId] = cleaned
            }
        }
        _cookies.value = next
        persistCookies()
    }

    private fun loadSongList(filename: String): List<Song> {
        val file = dataDir.child(filename)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { idx -> arr.optJSONObject(idx)?.let(::jsonToSong) }
        }.getOrDefault(emptyList())
    }

    private fun saveSongList(filename: String, songs: List<Song>) {
        val arr = JSONArray()
        songs.forEach { arr.put(songToJson(it)) }
        writeAtomic(dataDir.child(filename), arr.toString())
    }

    // --- Persistent Download History ---

    fun loadDownloadHistory(): List<DownloadTask> {
        val file = dataDir.child("downloads.json")
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { idx ->
                val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                val songObj = obj.optJSONObject("song") ?: return@mapNotNull null
                val rawStatus = runCatching { DownloadStatus.valueOf(obj.optString("status")) }
                    .getOrDefault(DownloadStatus.CANCELLED)
                val restoredStatus = if (rawStatus.isActive) DownloadStatus.CANCELLED else rawStatus
                val restoredMsg = if (rawStatus.isActive) {
                    "上次下载未完成，可点击重试"
                } else {
                    obj.optString("message")
                }
                DownloadTask(
                    id = obj.optString("id"),
                    song = jsonToSong(songObj),
                    requestedQuality = obj.optString("requestedQuality", "auto"),
                    status = restoredStatus,
                    progress = if (restoredStatus.isPlayable) 1f else 0f,
                    bytesDownloaded = obj.optLong("bytesDownloaded"),
                    totalBytes = obj.optLong("totalBytes"),
                    savedPath = obj.optString("savedPath"),
                    savedUri = obj.optString("savedUri"),
                    lyricPath = obj.optString("lyricPath"),
                    ext = obj.optString("ext"),
                    resolvedBitrate = obj.optInt("resolvedBitrate"),
                    resolvedSource = obj.optString("resolvedSource"),
                    message = restoredMsg,
                    warning = obj.optString("warning"),
                    createdAt = obj.optLong("createdAt"),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveDownloadHistory(tasks: List<DownloadTask>) = lock.withLock {
        val arr = JSONArray()
        tasks.take(200).forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("song", songToJson(t.song))
                    .put("requestedQuality", t.requestedQuality)
                    .put("status", t.status.name)
                    .put("bytesDownloaded", t.bytesDownloaded)
                    .put("totalBytes", t.totalBytes)
                    .put("savedPath", t.savedPath)
                    .put("savedUri", t.savedUri)
                    .put("lyricPath", t.lyricPath)
                    .put("ext", t.ext)
                    .put("resolvedBitrate", t.resolvedBitrate)
                    .put("resolvedSource", t.resolvedSource)
                    .put("message", t.message)
                    .put("warning", t.warning)
                    .put("createdAt", t.createdAt)
            )
        }
        writeAtomic(dataDir.child("downloads.json"), arr.toString())
    }

    // --- Persistent Playback Queue & Position Resume ---

    fun loadPlaybackState(): SavedPlaybackState {
        val file = dataDir.child("playback_state.json")
        if (!file.exists()) return SavedPlaybackState()
        return runCatching {
            val obj = JSONObject(file.readText())
            val qArr = obj.optJSONArray("queue") ?: JSONArray()
            val queue = (0 until qArr.length()).mapNotNull { idx -> qArr.optJSONObject(idx)?.let(::jsonToSong) }
            val idx = obj.optInt("currentIndex", -1).let { if (it in queue.indices) it else if (queue.isNotEmpty()) 0 else -1 }
            val currentKey = queue.getOrNull(idx)?.uniqueKey
            val jsonPos = obj.optLong("positionMs", 0L).coerceAtLeast(0L)
            val pos = if (currentKey != null && prefsObj.optString("playback_position_song_key") == currentKey) {
                prefsObj.optLong("playback_position_ms", jsonPos).coerceAtLeast(0L)
            } else {
                jsonPos
            }
            val mode = runCatching { PlayMode.valueOf(obj.optString("playMode", PlayMode.ORDER.name)) }
                .getOrDefault(PlayMode.ORDER)
            val speed = obj.optDouble("playbackSpeed", 1.0).toFloat().coerceIn(0.5f, 2.0f)
            SavedPlaybackState(
                queue = queue,
                currentIndex = idx,
                positionMs = pos,
                playMode = mode,
                playbackSpeed = speed,
            )
        }.getOrDefault(SavedPlaybackState())
    }

    fun savePlaybackPosition(songKey: String, positionMs: Long) = lock.withLock {
        prefsObj.put("playback_position_song_key", songKey)
        prefsObj.put("playback_position_ms", positionMs.coerceAtLeast(0L))
        persistPrefs()
    }

    fun savePlaybackState(state: SavedPlaybackState) = lock.withLock {
        val safePos = state.positionMs.coerceAtLeast(0L)
        val currentKey = state.queue.getOrNull(state.currentIndex)?.uniqueKey.orEmpty()
        prefsObj.put("playback_position_song_key", currentKey)
        prefsObj.put("playback_position_ms", safePos)
        persistPrefs()
        val obj = JSONObject().apply {
            val arr = JSONArray()
            state.queue.take(300).forEach { arr.put(songToJson(it)) }
            put("queue", arr)
            put("currentIndex", state.currentIndex)
            put("positionMs", safePos)
            put("playMode", state.playMode.name)
            put("playbackSpeed", state.playbackSpeed.toDouble())
        }
        writeAtomic(dataDir.child("playback_state.json"), obj.toString())
    }

    companion object {
        fun songToJson(s: Song): JSONObject = JSONObject().apply {
            put("id", s.id)
            put("name", s.name)
            put("artist", s.artist)
            put("album", s.album)
            put("albumId", s.albumId)
            put("duration", s.duration)
            put("size", s.size)
            put("bitrate", s.bitrate)
            put("source", s.source)
            put("url", s.url)
            put("ext", s.ext)
            put("cover", s.cover)
            put("link", s.link)
            put("isVip", s.isVip)
            put("isLocal", s.isLocal)
            put("localUri", s.localUri)
            val extraObj = JSONObject()
            s.extra.forEach { (k, v) -> extraObj.put(k, v) }
            put("extra", extraObj)
        }

        fun jsonToSong(obj: JSONObject): Song {
            val extraMap = mutableMapOf<String, String>()
            obj.optJSONObject("extra")?.let { ex ->
                for (k in ex.keys()) extraMap[k] = ex.optString(k)
            }
            return Song(
                id = obj.optString("id"),
                name = obj.optString("name"),
                artist = obj.optString("artist"),
                album = obj.optString("album"),
                albumId = obj.optString("albumId"),
                duration = obj.optInt("duration"),
                size = obj.optLong("size"),
                bitrate = obj.optInt("bitrate"),
                source = obj.optString("source"),
                url = obj.optString("url"),
                ext = obj.optString("ext"),
                cover = obj.optString("cover"),
                link = obj.optString("link"),
                extra = extraMap,
                isVip = obj.optBoolean("isVip"),
                isLocal = obj.optBoolean("isLocal"),
                localUri = obj.optString("localUri"),
            )
        }

        fun playlistToJson(p: Playlist): JSONObject = JSONObject().apply {
            val extraObj = JSONObject()
            p.extra.forEach { (k, v) -> extraObj.put(k, v) }
            put("id", p.id)
            put("name", p.name)
            put("cover", p.cover)
            put("trackCount", p.trackCount)
            put("playCount", p.playCount)
            put("creator", p.creator)
            put("description", p.description)
            put("source", p.source)
            put("link", p.link)
            put("isAlbum", p.isAlbum)
            put("extra", extraObj)
        }

        fun jsonToPlaylist(obj: JSONObject): Playlist? {
            val id = obj.optString("id").trim()
            val src = obj.optString("source").trim()
            if (id.isEmpty() || src.isEmpty()) return null
            val extraMap = mutableMapOf<String, String>()
            obj.optJSONObject("extra")?.let { ex ->
                for (k in ex.keys()) extraMap[k] = ex.optString(k)
            }
            return Playlist(
                id = id,
                name = obj.optString("name"),
                cover = obj.optString("cover"),
                trackCount = obj.optInt("trackCount"),
                playCount = obj.optLong("playCount"),
                creator = obj.optString("creator"),
                description = obj.optString("description"),
                source = src,
                link = obj.optString("link"),
                isAlbum = obj.optBoolean("isAlbum", false),
                extra = extraMap,
            )
        }

        fun listeningStatsToJson(stats: ListeningStats): JSONObject {
            val bySourceObj = JSONObject()
            stats.localBySourceSeconds.forEach { (k, v) -> if (v > 0L) bySourceObj.put(k, v) }
            val platformsObj = JSONObject()
            stats.orderedPlatforms().forEach { p ->
                platformsObj.put(
                    p.sourceId,
                    JSONObject()
                        .put("sourceId", p.sourceId)
                        .put("syncedSeconds", p.syncedSeconds)
                        .put("manualSeconds", p.manualSeconds)
                        .put("includeInTotal", p.includeInTotal)
                        .put("listenSongsCount", p.listenSongsCount)
                        .put("levelText", p.levelText)
                        .put("accountName", p.accountName)
                        .put("lastSyncedAtMs", p.lastSyncedAtMs)
                        .put("status", p.status.id)
                        .put("message", p.message)
                )
            }
            return JSONObject()
                .put("localTotalSeconds", stats.localTotalSeconds)
                .put("todayDate", stats.todayDate)
                .put("todayLocalSeconds", stats.todayLocalSeconds)
                .put("localBySourceSeconds", bySourceObj)
                .put("includeLocalInTotal", stats.includeLocalInTotal)
                .put("platforms", platformsObj)
        }

        fun jsonToListeningStats(obj: JSONObject): ListeningStats {
            val bySource = linkedMapOf<String, Long>()
            obj.optJSONObject("localBySourceSeconds")?.let { mapObj ->
                for (k in mapObj.keys()) {
                    val v = mapObj.optLong(k, 0L)
                    if (v > 0L) bySource[k] = v
                }
            }
            val platforms = ListeningStats.defaultPlatforms().toMutableMap()
            obj.optJSONObject("platforms")?.let { pObj ->
                for (k in pObj.keys()) {
                    val item = pObj.optJSONObject(k) ?: continue
                    val srcId = item.optString("sourceId", k).trim()
                    if (srcId.isEmpty()) continue
                    platforms[srcId] = PlatformListenStat(
                        sourceId = srcId,
                        syncedSeconds = item.optLong("syncedSeconds", 0L).coerceAtLeast(0L),
                        manualSeconds = item.optLong("manualSeconds", -1L),
                        includeInTotal = item.optBoolean("includeInTotal", true),
                        listenSongsCount = item.optLong("listenSongsCount", 0L).coerceAtLeast(0L),
                        levelText = item.optString("levelText"),
                        accountName = item.optString("accountName"),
                        lastSyncedAtMs = item.optLong("lastSyncedAtMs", 0L),
                        status = PlatformListenSyncStatus.fromId(item.optString("status")),
                        message = item.optString("message"),
                    )
                }
            }
            return ListeningStats(
                localTotalSeconds = obj.optLong("localTotalSeconds", 0L).coerceAtLeast(0L),
                todayDate = obj.optString("todayDate"),
                todayLocalSeconds = obj.optLong("todayLocalSeconds", 0L).coerceAtLeast(0L),
                localBySourceSeconds = bySource,
                includeLocalInTotal = obj.optBoolean("includeLocalInTotal", true),
                platforms = platforms,
            )
        }

        fun settingsToJson(s: AppSettings, includeSensitive: Boolean = false): JSONObject = JSONObject().apply {
            put("defaultQuality", s.defaultQuality.value)
            put("preferLocalDownloadedPlayback", s.preferLocalDownloadedPlayback)
            put("separateNetworkQuality", s.separateNetworkQuality)
            put("wifiPlayQuality", s.wifiPlayQuality.value)
            put("cellularPlayQuality", s.cellularPlayQuality.value)
            put("wifiOnlyDownload", s.wifiOnlyDownload)
            put("audioCacheMaxMb", s.audioCacheMaxMb)
            put("filenameTemplate", s.filenameTemplate)
            put("exportLyricsLrc", s.exportLyricsLrc)
            put("embedMetadata", s.embedMetadata)
            put("skipExistingFiles", s.skipExistingFiles)
            put("allowPreviewDownload", s.allowPreviewDownload)
            put("downloadDirMode", s.downloadDirMode.value)
            put("autoSwitchSource", s.autoSwitchSource)
            put("filterVersionKeywords", s.filterVersionKeywords)
            put("versionFilterKeywords", s.versionFilterKeywords)
            put("filterShortTracks", s.filterShortTracks)
            put("maxConcurrentDownloads", s.maxConcurrentDownloads)
            put("lyricFontSizeSp", s.lyricFontSizeSp)
            put("lyricSecondaryMode", s.lyricSecondaryMode.value)
            put("desktopLyricsFontSizeSp", s.desktopLyricsFontSizeSp)
            put("desktopLyricsColor", s.desktopLyricsColor)
            put("desktopLyricsShowTranslation", s.desktopLyricsShowTranslation)
            put("desktopLyricsSecondaryMode", s.desktopLyricsSecondaryMode.value)
            put("desktopLyricsYOffset", s.desktopLyricsYOffset)
            put("eqEnabled", s.eqEnabled)
            put("eqPreset", s.eqPreset.value)
            put("eqBandLevelsMb", JSONArray(s.normalizedEqBands))
            put("bassBoostStrength", s.bassBoostStrength)
            put("surroundEnabled", s.surroundEnabled)
            put("surroundPreset", s.surroundPreset.value)
            put("surroundStrength", s.normalizedSurroundStrength)
            put("volumeLevelingEnabled", s.volumeLevelingEnabled)
            put("smoothFadeEnabled", s.smoothFadeEnabled)
            put("autoPlayOnLaunch", s.autoPlayOnLaunch)
            put("crossfadeDurationSec", s.crossfadeDurationSec)
            put("themeMode", s.themeMode.value)
            put("appIconPreset", s.appIconPreset.value)
            put("splashCoverMode", if (s.splashCoverMode == SplashCoverMode.CUSTOM) SplashCoverMode.WAVE.value else s.splashCoverMode.value)
            put("customAppName", s.customAppName)
            put("selectedSearchSources", JSONArray(s.selectedSearchSources.toList()))
            put("autoCheckUpdates", s.autoCheckUpdates)
            put("ignoredUpdateVersion", s.ignoredUpdateVersion)
            val davObj = JSONObject()
                .put("enabled", s.webDav.enabled)
                .put("url", s.webDav.url)
                .put("username", s.webDav.username)
                .put("remoteDir", s.webDav.remoteDir)
            if (includeSensitive) {
                davObj.put("password", s.webDav.password)
                put("sodaSignerUrl", s.sodaSignerUrl)
                put("sodaSignerToken", s.sodaSignerToken)
            }
            put("webDav", davObj)
        }

        fun jsonToSettings(obj: JSONObject, fallback: AppSettings = AppSettings()): AppSettings {
            val sourcesArr = obj.optJSONArray("selectedSearchSources")
            val sources = if (sourcesArr != null && sourcesArr.length() > 0) {
                (0 until sourcesArr.length()).mapNotNull { sourcesArr.optString(it).takeIf { id -> id.isNotBlank() } }.toSet()
            } else {
                fallback.selectedSearchSources
            }
            val eqPreset = if (obj.has("eqPreset")) EqPreset.fromValue(obj.optString("eqPreset")) else fallback.eqPreset
            val bandsArr = obj.optJSONArray("eqBandLevelsMb")
            val eqBands = if (bandsArr != null && bandsArr.length() == 5) {
                (0 until 5).map { bandsArr.optInt(it, 0).coerceIn(-1200, 1200) }
            } else {
                fallback.normalizedEqBands
            }
            val desktopSec = if (obj.has("desktopLyricsSecondaryMode")) {
                LyricSecondaryMode.fromValue(obj.optString("desktopLyricsSecondaryMode"))
            } else {
                fallback.desktopLyricsSecondaryMode
            }
            val davObj = obj.optJSONObject("webDav")
            val restoredDav = if (davObj != null) {
                val restoredUrl = davObj.optString("url", "")
                val keepExistingPass = restoredUrl == fallback.webDav.url && davObj.optString("password", "").isEmpty()
                WebDavConfig(
                    enabled = davObj.optBoolean("enabled", fallback.webDav.enabled),
                    url = restoredUrl.ifBlank { fallback.webDav.url },
                    username = davObj.optString("username", "").ifBlank { fallback.webDav.username },
                    password = davObj.optString("password", "").ifBlank { if (keepExistingPass) fallback.webDav.password else "" },
                    remoteDir = davObj.optString("remoteDir", fallback.webDav.remoteDir).ifBlank { "music-dl" },
                )
            } else {
                fallback.webDav
            }
            val lyricsEnabled = obj.optBoolean("desktopLyricsEnabled", fallback.desktopLyricsEnabled)
            val lyricsLocked = lyricsEnabled && obj.optBoolean("desktopLyricsLocked", fallback.desktopLyricsLocked)
            val lyricsCloseNext = lyricsEnabled && !lyricsLocked && obj.optBoolean("desktopLyricsCloseOnNextTap", fallback.desktopLyricsCloseOnNextTap)
            return fallback.copy(
                defaultQuality = if (obj.has("defaultQuality")) AudioQuality.normalize(obj.optString("defaultQuality")) else fallback.defaultQuality,
                preferLocalDownloadedPlayback = obj.optBoolean("preferLocalDownloadedPlayback", fallback.preferLocalDownloadedPlayback),
                separateNetworkQuality = obj.optBoolean("separateNetworkQuality", fallback.separateNetworkQuality),
                wifiPlayQuality = if (obj.has("wifiPlayQuality")) AudioQuality.normalize(obj.optString("wifiPlayQuality")) else fallback.wifiPlayQuality,
                cellularPlayQuality = if (obj.has("cellularPlayQuality")) AudioQuality.normalize(obj.optString("cellularPlayQuality")) else fallback.cellularPlayQuality,
                wifiOnlyDownload = obj.optBoolean("wifiOnlyDownload", fallback.wifiOnlyDownload),
                audioCacheMaxMb = obj.optInt("audioCacheMaxMb", fallback.audioCacheMaxMb).coerceIn(64, 4096),
                filenameTemplate = obj.optString("filenameTemplate", fallback.filenameTemplate).ifBlank { fallback.filenameTemplate },
                exportLyricsLrc = obj.optBoolean("exportLyricsLrc", fallback.exportLyricsLrc),
                embedMetadata = obj.optBoolean("embedMetadata", fallback.embedMetadata),
                skipExistingFiles = obj.optBoolean("skipExistingFiles", fallback.skipExistingFiles),
                allowPreviewDownload = obj.optBoolean("allowPreviewDownload", fallback.allowPreviewDownload),
                downloadDirMode = if (obj.has("downloadDirMode")) DownloadDirMode.fromValue(obj.optString("downloadDirMode")) else fallback.downloadDirMode,
                autoSwitchSource = obj.optBoolean("autoSwitchSource", fallback.autoSwitchSource),
                filterVersionKeywords = obj.optBoolean("filterVersionKeywords", fallback.filterVersionKeywords),
                versionFilterKeywords = obj.optString("versionFilterKeywords", fallback.versionFilterKeywords),
                filterShortTracks = obj.optBoolean("filterShortTracks", fallback.filterShortTracks),
                maxConcurrentDownloads = obj.optInt("maxConcurrentDownloads", fallback.maxConcurrentDownloads).coerceIn(1, 5),
                lyricFontSizeSp = obj.optInt("lyricFontSizeSp", fallback.lyricFontSizeSp).coerceIn(14, 28),
                lyricSecondaryMode = if (obj.has("lyricSecondaryMode")) LyricSecondaryMode.fromValue(obj.optString("lyricSecondaryMode")) else fallback.lyricSecondaryMode,
                desktopLyricsEnabled = lyricsEnabled,
                desktopLyricsLocked = lyricsLocked,
                desktopLyricsCloseOnNextTap = lyricsCloseNext,
                desktopLyricsFontSizeSp = obj.optInt("desktopLyricsFontSizeSp", fallback.desktopLyricsFontSizeSp).coerceIn(14, 32),
                desktopLyricsColor = obj.optLong("desktopLyricsColor", fallback.desktopLyricsColor),
                desktopLyricsShowTranslation = obj.optBoolean("desktopLyricsShowTranslation", fallback.desktopLyricsShowTranslation),
                desktopLyricsSecondaryMode = desktopSec,
                desktopLyricsYOffset = obj.optInt("desktopLyricsYOffset", fallback.desktopLyricsYOffset),
                eqEnabled = obj.optBoolean("eqEnabled", fallback.eqEnabled),
                eqPreset = eqPreset,
                eqBandLevelsMb = eqBands,
                bassBoostStrength = obj.optInt("bassBoostStrength", fallback.bassBoostStrength).coerceIn(0, 1000),
                surroundEnabled = obj.optBoolean("surroundEnabled", fallback.surroundEnabled),
                surroundPreset = if (obj.has("surroundPreset")) SurroundPreset.fromValue(obj.optString("surroundPreset")) else fallback.surroundPreset,
                surroundStrength = obj.optInt("surroundStrength", fallback.surroundStrength).coerceIn(0, 100),
                volumeLevelingEnabled = obj.optBoolean("volumeLevelingEnabled", fallback.volumeLevelingEnabled),
                smoothFadeEnabled = obj.optBoolean("smoothFadeEnabled", fallback.smoothFadeEnabled),
                autoPlayOnLaunch = obj.optBoolean("autoPlayOnLaunch", fallback.autoPlayOnLaunch),
                crossfadeDurationSec = obj.optInt("crossfadeDurationSec", fallback.crossfadeDurationSec).coerceIn(0, 10),
                themeMode = if (obj.has("themeMode")) ThemeMode.fromValue(obj.optString("themeMode")) else fallback.themeMode,
                appIconPreset = if (obj.has("appIconPreset")) AppIconPreset.fromValue(obj.optString("appIconPreset")) else fallback.appIconPreset,
                splashCoverMode = if (obj.has("splashCoverMode")) SplashCoverMode.fromValue(obj.optString("splashCoverMode")) else fallback.splashCoverMode,
                customSplashPath = obj.optString("customSplashPath", fallback.customSplashPath),
                customAppName = obj.optString("customAppName", fallback.customAppName),
                webDav = restoredDav,
                sodaSignerUrl = obj.optString("sodaSignerUrl", "").ifBlank { fallback.sodaSignerUrl },
                sodaSignerToken = obj.optString("sodaSignerToken", "").ifBlank { fallback.sodaSignerToken },
                selectedSearchSources = sources,
                autoCheckUpdates = obj.optBoolean("autoCheckUpdates", fallback.autoCheckUpdates),
                ignoredUpdateVersion = obj.optString("ignoredUpdateVersion", fallback.ignoredUpdateVersion),
            )
        }
    }
}
