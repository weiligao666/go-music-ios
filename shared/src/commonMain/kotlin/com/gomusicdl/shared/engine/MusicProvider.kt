package com.gomusicdl.shared.engine

import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.PlatformListenStat
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.QRLoginResult
import com.gomusicdl.shared.model.QRLoginSession
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList

interface MusicProvider {
    val source: MusicSource

    fun updateCookie(cookie: String) {}

    fun searchSongs(keyword: String, limit: Int = 20, page: Int = 1): List<Song> = emptyList()

    suspend fun getSimilarSongs(songId: String, limit: Int = 20): List<Song> = emptyList()

    fun searchPlaylists(keyword: String, limit: Int = 15, page: Int = 1): List<Playlist> = emptyList()

    fun searchAlbums(keyword: String, limit: Int = 15, page: Int = 1): List<Playlist> = emptyList()

    fun resolveStream(song: Song, quality: AudioQuality = AudioQuality.AUTO): ResolvedStream? = null

    fun resolveStream(
        song: Song,
        quality: AudioQuality = AudioQuality.AUTO,
        forceRefresh: Boolean = false,
    ): ResolvedStream? = resolveStream(song, quality)

    fun getLyrics(song: Song): ParsedLyrics = ParsedLyrics()

    fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? = null

    fun getAlbumDetail(albumId: String): Pair<Playlist, List<Song>>? = null

    fun getSongById(songId: String): Song? = null

    fun getTopLists(): List<TopList> = emptyList()

    fun getTopListSongs(topListId: String, limit: Int = 100): List<Song> = emptyList()

    fun getPlaylistCategories(): List<PlaylistCategory> = emptyList()

    fun getCategoryPlaylists(categoryId: String, page: Int = 1, limit: Int = 24): List<Playlist> = emptyList()

    fun getUserPlaylists(page: Int = 1, limit: Int = 30): List<Playlist> = emptyList()

    fun getUserListenStat(): PlatformListenStat? = null

    fun createQrLogin(): QRLoginSession? = null

    fun checkQrLogin(key: String): QRLoginResult? = null
}

internal fun JSONObject.str(key: String, fallback: String = ""): String {
    if (!has(key) || isNull(key)) return fallback
    return optString(key, fallback).trim()
}

internal fun JSONObject.firstStr(vararg keys: String): String {
    for (k in keys) {
        val v = str(k)
        if (v.isNotEmpty()) return v
    }
    return ""
}

internal fun JSONArray.forEachObject(block: (JSONObject) -> Unit) {
    for (i in 0 until length()) {
        val obj = optJSONObject(i) ?: continue
        block(obj)
    }
}

internal fun String.ensureHttps(): String {
    val t = trim()
    return when {
        t.isEmpty() -> ""
        t.startsWith("//") -> "https:$t"
        t.startsWith("http://") -> "https://" + t.removePrefix("http://")
        else -> t
    }
}

internal fun inferExtFromUrl(url: String, fallback: String = "mp3"): String {
    val clean = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
        clean.endsWith(".flac") -> "flac"
        clean.endsWith(".wav") -> "wav"
        clean.endsWith(".m4a") || clean.endsWith(".mp4") -> "m4a"
        clean.endsWith(".ogg") -> "ogg"
        clean.endsWith(".aac") -> "aac"
        clean.endsWith(".mp3") -> "mp3"
        else -> fallback.ifBlank { "mp3" }
    }
}
