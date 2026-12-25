@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.platform.PlatformText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

class HeartRecommendations(private val aggregator: MusicAggregator) {
    suspend fun recommend(
        seed: Song,
        favorites: List<Song>,
        recents: List<Song>,
        settings: AppSettings,
        excluded: List<Song>,
        limit: Int = 18,
    ): List<Song> = recommendHeartTracks(
        seed, favorites, recents, settings, excluded, limit,
        related = { source, id, count -> aggregator.providerFor(source)?.getSimilarSongs(id, count).orEmpty() },
        search = { source, query, count ->
            val provider = aggregator.providerFor(source)
            if (provider == null) emptyList() else searchLegacyProvider(provider, query, count)
        },
    )
}

// Identity across sources when both credits are known; incomplete credits must not match by title alone.
fun heartTrackKey(song: Song): String {
    val artists = heartArtists(song.artist)
    val title = heartText(song.name)
    return if (title.isNotEmpty() && artists.isNotEmpty()) {
        "track:$title:${artists.sorted().joinToString("+")}"
    } else {
        "source:${song.uniqueKey}"
    }
}

suspend fun recommendHeartTracks(
    seed: Song,
    favorites: List<Song>,
    recents: List<Song>,
    settings: AppSettings,
    excluded: List<Song>,
    limit: Int,
    related: suspend (MusicSource, String, Int) -> List<Song>,
    search: suspend (MusicSource, String, Int) -> List<Song>,
): List<Song> {
    currentCoroutineContext().ensureActive()
    val target = limit.coerceIn(0, 50)
    if (target == 0) return emptyList()
    val selected = settings.selectedSearchSources.mapNotNull(MusicSource::fromId).toSet()
    val eligible = MusicSource.onlineSources.filter {
        it in selected && it != MusicSource.APPLE && it != MusicSource.PODCAST
    }
    if (eligible.isEmpty()) return emptyList()
    val seedSource = MusicSource.fromId(seed.source)
    val ranker = HeartRanker(seed, favorites, recents, excluded, settings, eligible.toSet())

    if (!seed.isLocal && seedSource == MusicSource.NETEASE && seedSource in eligible) {
        val id = seed.extra["song_id"]?.toLongOrNull()?.takeIf { it > 0 }
            ?: seed.id.toLongOrNull()?.takeIf { it > 0 }
        if (id != null) {
            val count = (target * 2).coerceIn(12, 50)
            ranker.add(tryHeartRequest { related(seedSource, id.toString(), count) }.take(count), native = true)
        }
    }
    val nativeResults = ranker.rank(target)
    if (nativeResults.size >= target) return nativeResults

    // The only search text is the current song's credited artist; no paths, URLs, history or favorites.
    val query = heartSearchArtist(seed.artist) ?: return nativeResults
    val count = (target * 2).coerceIn(12, 24)
    val sources = eligible.sortedBy { if (it == seedSource) 0 else 1 }.take(MAX_SEARCH_SOURCES)
    for (batch in sources.chunked(MAX_SEARCH_CONCURRENCY)) {
        currentCoroutineContext().ensureActive()
        val results = coroutineScope {
            batch.map { source -> async { tryHeartRequest { search(source, query, count) }.take(count) } }.awaitAll()
        }
        results.forEach { ranker.add(it, native = false) }
        val ranked = ranker.rank(target)
        if (ranked.size >= target) return ranked
    }
    currentCoroutineContext().ensureActive()
    return ranker.rank(target)
}

private class HeartRanker(
    private val seed: Song,
    favorites: List<Song>,
    recents: List<Song>,
    excluded: List<Song>,
    settings: AppSettings,
    private val eligible: Set<MusicSource>,
) {
    private val blocked = recents + excluded + seed
    private val blockedKeys = blocked.mapTo(hashSetOf(), ::heartTrackKey)
    private val blockedIds = blocked.mapTo(hashSetOf()) { it.uniqueKey }
    private val seedArtists = heartArtists(seed.artist)
    private val seedAlbum = heartAlbum(seed.album)
    private val favoriteArtists = favorites.flatMapTo(hashSetOf()) { heartArtists(it.artist) }
    private val recentArtists = recents.flatMapTo(hashSetOf()) { heartArtists(it.artist) }
    private val excludedVersions = if (settings.filterVersionKeywords) {
        settings.versionFilterKeywords.split(',', '，', ';', '；')
            .map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    } else emptyList()
    private val filterShort = settings.filterShortTracks
    private val candidates = mutableListOf<Candidate>()

    fun add(songs: List<Song>, native: Boolean) {
        for ((index, song) in songs.withIndex()) {
            val source = MusicSource.fromId(song.source) ?: continue
            if (source !in eligible || song.isLocal || song.isVip || song.id.isBlank() || song.name.isBlank()) continue
            if (song.uniqueKey in blockedIds || (filterShort && song.duration in 1..44)) continue
            if (excludedVersions.any { song.name.lowercase().contains(it) }) continue
            val key = heartTrackKey(song)
            if (key in blockedKeys) continue

            val artists = heartArtists(song.artist)
            val sharedArtist = artists.any(seedArtists::contains)
            val album = heartAlbum(song.album)
            val exactRelease = song.source == seed.source && song.albumId.isNotBlank() && song.albumId != "0" &&
                song.albumId == seed.albumId
            val tier = when {
                native -> 3
                sharedArtist -> 2
                exactRelease -> 1
                else -> continue
            }
            val affinity = (if (artists == seedArtists && artists.isNotEmpty()) 5 else 0) +
                (if (exactRelease || (sharedArtist && album.isNotEmpty() && album == seedAlbum)) 4 else 0) +
                (if (artists.any(favoriteArtists::contains)) 3 else 0) +
                (if (artists.any(recentArtists::contains)) 1 else 0) +
                (if (song.source == seed.source) 1 else 0)
            val albumKey = if (song.albumId.isNotBlank() && song.albumId != "0") "${source.id}:${song.albumId}"
            else if (album.isNotEmpty() && artists.isNotEmpty()) "$album:${artists.sorted().joinToString("+")}"
            else ""
            candidates += Candidate(song, key, artists, albumKey, tier, affinity - index.coerceAtMost(12))
        }
    }

    fun rank(limit: Int): List<Song> {
        val pending = candidates.toMutableList()
        val result = mutableListOf<Song>()
        val artistCount = mutableMapOf<String, Int>()
        val albumCount = mutableMapOf<String, Int>()
        while (pending.isNotEmpty() && result.size < limit) {
            val next = pending.maxWithOrNull(compareBy<Candidate> { it.tier }.thenBy { candidate ->
                candidate.affinity - 7 * (candidate.artists.maxOfOrNull { artistCount[it] ?: 0 } ?: 0) -
                    3 * (albumCount[candidate.album] ?: 0)
            }) ?: break
            result += next.song
            next.artists.forEach { artistCount[it] = (artistCount[it] ?: 0) + 1 }
            if (next.album.isNotEmpty()) albumCount[next.album] = (albumCount[next.album] ?: 0) + 1
            pending.removeAll { it.key == next.key || it.song.uniqueKey == next.song.uniqueKey }
        }
        return result
    }

    private data class Candidate(
        val song: Song,
        val key: String,
        val artists: Set<String>,
        val album: String,
        val tier: Int,
        val affinity: Int,
    )
}

private val nonWord = Regex("[^\\p{L}\\p{M}\\p{N}]+")
private val artistSeparator = Regex("\\s*[/、|;,;]\\s*|\\s+&\\s+")
private val reference = Regex("(?:[A-Za-z][A-Za-z0-9+.-]*://|(?:^|\\s)[A-Za-z]:[/\\\\]|^\\s*[/\\\\]|\\.(?:mp3|flac|m4a|wav|ogg|aac|opus)$)", RegexOption.IGNORE_CASE)
private val unknownArtists = setOf("unknown", "unknownartist", "variousartists", "未知歌手", "未知艺术家", "未知", "群星", "本地下载")
private val unknownAlbums = setOf("unknown", "unknownalbum", "未知", "未知专辑", "single", "单曲")

private fun heartUnicode(text: String): String = PlatformText.normalizeNfkc(text)
private fun heartText(text: String): String = nonWord.replace(heartUnicode(text).lowercase(), "")
private fun heartAlbum(text: String): String = heartText(text).takeUnless(unknownAlbums::contains).orEmpty()
private fun artistCredits(text: String): List<String> = heartUnicode(text).split(artistSeparator)
private fun heartArtists(text: String): Set<String> = artistCredits(text).map(::heartText)
    .filter { it.isNotEmpty() && it !in unknownArtists }.toSet()

private fun heartSearchArtist(credit: String): String? {
    val normalized = heartUnicode(credit).trim()
    if (normalized.length > 120 || reference.containsMatchIn(normalized)) return null
    return artistCredits(normalized).map(String::trim).firstOrNull { artist ->
        val key = heartText(artist)
        key.isNotEmpty() && key !in unknownArtists && artist.none(Char::isISOControl)
    }
}

private const val MAX_SEARCH_SOURCES = 4
private const val MAX_SEARCH_CONCURRENCY = 2
private const val HEART_REQUEST_TIMEOUT_MS = 6_000L

private suspend fun tryHeartRequest(request: suspend () -> List<Song>): List<Song> = withTimeoutOrNull(HEART_REQUEST_TIMEOUT_MS) {
    try {
        request()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyList()
    }
}.orEmpty()

private val heartSearchScope by lazy {
    CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(MAX_SEARCH_CONCURRENCY))
}

private suspend fun searchLegacyProvider(provider: MusicProvider, query: String, limit: Int): List<Song> {
    val deferred = heartSearchScope.async {
        provider.searchSongs(query, limit = limit, page = 1)
    }
    return try {
        deferred.await()
    } catch (cancelled: CancellationException) {
        deferred.cancel()
        throw cancelled
    }
}
