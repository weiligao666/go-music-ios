package com.gomusicdl.shared.model

import com.gomusicdl.shared.platform.PlatformText
import kotlin.random.Random

enum class PlaylistSortOrder(val label: String) {
    DEFAULT("默认顺序"),
    NAME_ASC("按歌名 A→Z"),
    NAME_DESC("按歌名 Z→A"),
    ARTIST_ASC("按歌手 A→Z"),
    ALBUM_ASC("按专辑 A→Z"),
    DURATION_ASC("按时长 短→长"),
    DURATION_DESC("按时长 长→短"),
    SOURCE_ASC("按音乐平台"),
    REVERSE("倒序排列"),
    SHUFFLE("随机打乱"),
}

enum class DetailListKind {
    ONLINE,
    LOCAL_COLLECTION,
    FAVORITES,
    RECENT,
}

object PlaylistSorter {

    private fun compareText(
        a: String,
        b: String,
        blankLast: Boolean = true,
    ): Int {
        val ta = a.trim()
        val tb = b.trim()
        if (blankLast) {
            if (ta.isEmpty() && tb.isEmpty()) return 0
            if (ta.isEmpty()) return 1
            if (tb.isEmpty()) return -1
        }
        val primary = PlatformText.compareChinesePinyin(ta, tb)
        if (primary != 0) return primary
        return ta.compareTo(tb, ignoreCase = true)
    }

    fun sort(
        songs: List<Song>,
        order: PlaylistSortOrder,
        random: Random = Random.Default,
    ): List<Song> {
        if (songs.size <= 1) return songs
        return when (order) {
            PlaylistSortOrder.DEFAULT -> songs
            PlaylistSortOrder.REVERSE -> songs.reversed()
            PlaylistSortOrder.SHUFFLE -> songs.shuffled(random)
            PlaylistSortOrder.NAME_ASC -> {
                songs.sortedWith { a, b ->
                    compareText(a.name, b.name).takeIf { it != 0 }
                        ?: compareText(a.artist, b.artist).takeIf { it != 0 }
                        ?: a.uniqueKey.compareTo(b.uniqueKey)
                }
            }
            PlaylistSortOrder.NAME_DESC -> {
                songs.sortedWith { a, b ->
                    val ta = a.name.trim()
                    val tb = b.name.trim()
                    when {
                        ta.isEmpty() && tb.isEmpty() -> 0
                        ta.isEmpty() -> 1
                        tb.isEmpty() -> -1
                        else -> compareText(tb, ta, blankLast = false)
                    }.takeIf { it != 0 }
                        ?: compareText(a.artist, b.artist).takeIf { it != 0 }
                        ?: a.uniqueKey.compareTo(b.uniqueKey)
                }
            }
            PlaylistSortOrder.ARTIST_ASC -> {
                songs.sortedWith { a, b ->
                    compareText(a.artist, b.artist).takeIf { it != 0 }
                        ?: compareText(a.name, b.name).takeIf { it != 0 }
                        ?: a.uniqueKey.compareTo(b.uniqueKey)
                }
            }
            PlaylistSortOrder.ALBUM_ASC -> {
                songs.sortedWith { a, b ->
                    compareText(a.album, b.album).takeIf { it != 0 }
                        ?: compareText(a.name, b.name).takeIf { it != 0 }
                        ?: a.uniqueKey.compareTo(b.uniqueKey)
                }
            }
            PlaylistSortOrder.DURATION_ASC -> {
                songs.sortedWith { a, b ->
                    val da = if (a.duration > 0) a.duration else Int.MAX_VALUE
                    val db = if (b.duration > 0) b.duration else Int.MAX_VALUE
                    da.compareTo(db).takeIf { it != 0 }
                        ?: compareText(a.name, b.name).takeIf { it != 0 }
                        ?: a.uniqueKey.compareTo(b.uniqueKey)
                }
            }
            PlaylistSortOrder.DURATION_DESC -> {
                songs.sortedWith { a, b ->
                    val aKnown = a.duration > 0
                    val bKnown = b.duration > 0
                    when {
                        aKnown && bKnown -> b.duration.compareTo(a.duration)
                        aKnown -> -1
                        bKnown -> 1
                        else -> 0
                    }.takeIf { it != 0 }
                        ?: compareText(a.name, b.name).takeIf { it != 0 }
                        ?: a.uniqueKey.compareTo(b.uniqueKey)
                }
            }
            PlaylistSortOrder.SOURCE_ASC -> {
                songs.sortedWith { a, b ->
                    val sa = MusicSource.fromId(a.source)?.displayName ?: a.source
                    val sb = MusicSource.fromId(b.source)?.displayName ?: b.source
                    compareText(sa, sb).takeIf { it != 0 }
                        ?: compareText(a.name, b.name).takeIf { it != 0 }
                        ?: a.uniqueKey.compareTo(b.uniqueKey)
                }
            }
        }
    }

    fun moveItem(songs: List<Song>, fromIndex: Int, toIndex: Int): List<Song> {
        if (fromIndex !in songs.indices || toIndex !in songs.indices || fromIndex == toIndex) {
            return songs
        }
        val mutable = songs.toMutableList()
        val item = mutable.removeAt(fromIndex)
        mutable.add(toIndex, item)
        return mutable
    }

    fun moveToTop(songs: List<Song>, index: Int): List<Song> = moveItem(songs, index, 0)

    /**
     * Generates unique, order-stable keys per song entry so reordering works reliably
     * even when a playlist contains duplicate songs.
     */
    fun stableRowKeys(songs: List<Song>): List<String> {
        val seen = HashMap<String, Int>(songs.size)
        return songs.map { song ->
            val count = (seen[song.uniqueKey] ?: 0) + 1
            seen[song.uniqueKey] = count
            "${song.uniqueKey}#$count"
        }
    }

    /**
     * Filters songs within a playlist by space-separated tokens matching name, artist, album, or source.
     */
    fun filterSongs(songs: List<Song>, rawQuery: String): List<Song> {
        val tokens = rawQuery.trim()
            .lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return songs
        return songs.filter { song ->
            val src = MusicSource.fromId(song.source)
            val haystack = buildString {
                append(song.name).append(' ')
                append(song.artist).append(' ')
                append(song.album).append(' ')
                append(song.source).append(' ')
                if (src != null) {
                    append(src.shortName).append(' ')
                    append(src.displayName)
                }
            }.lowercase()
            tokens.all { haystack.contains(it) }
        }
    }

    private fun normalizeDedupText(raw: String): String =
        raw.lowercase()
            .replace(Regex("\\([^)]*\\)|（[^）]*）|\\[[^]]*]"), "")
            .replace(Regex("[^\\p{L}\\p{Nd}]"), "")

    private fun qualityScore(song: Song): Int {
        var score = 0
        if (song.isLocal) score += 200
        val ext = song.ext.lowercase()
        score += when (ext) {
            "wav" -> 120
            "flac" -> 110
            "m4a" -> 60
            "mp3" -> 50
            else -> 20
        }
        score += (song.bitrate / 10).coerceAtMost(120)
        if (!song.isVip) score += 15
        if (song.cover.isNotBlank()) score += 5
        return score
    }

    /**
     * Removes exact duplicates and cross-platform same-track duplicates (same normalized title + artist),
     * preserving original list order and keeping the higher-quality entry when merging duplicates.
     */
    fun deduplicateSongs(songs: List<Song>): List<Song> {
        if (songs.size <= 1) return songs
        val result = ArrayList<Song>(songs.size)
        val byUniqueKey = HashMap<String, Int>()
        val byNormSig = HashMap<String, Int>()

        for (song in songs) {
            val existingByKey = byUniqueKey[song.uniqueKey]
            if (existingByKey != null) {
                if (qualityScore(song) > qualityScore(result[existingByKey])) {
                    result[existingByKey] = song
                }
                continue
            }
            val normName = normalizeDedupText(song.name)
            val normArtist = normalizeDedupText(song.artist)
            val sig = if (normName.isNotEmpty() && normArtist.isNotEmpty()) "$normName::$normArtist" else ""
            val existingBySig = if (sig.isNotEmpty()) byNormSig[sig] else null
            if (existingBySig != null) {
                if (qualityScore(song) > qualityScore(result[existingBySig])) {
                    result[existingBySig] = song
                }
                continue
            }
            val newIdx = result.size
            result.add(song)
            byUniqueKey[song.uniqueKey] = newIdx
            if (sig.isNotEmpty()) byNormSig[sig] = newIdx
        }
        return result
    }
}
