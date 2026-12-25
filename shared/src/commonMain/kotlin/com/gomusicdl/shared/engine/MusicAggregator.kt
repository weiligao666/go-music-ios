package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.ListeningStats
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.PlatformListenStat
import com.gomusicdl.shared.model.PlatformListenSyncStatus
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.QRLoginResult
import com.gomusicdl.shared.model.QRLoginSession
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

sealed class ParsedLinkResult {
    data class SingleSong(val song: Song) : ParsedLinkResult()
    data class TrackCollection(val playlist: Playlist, val songs: List<Song>) : ParsedLinkResult()
}

class MusicAggregator(
    val circuitBreaker: SourceCircuitBreaker = SourceCircuitBreaker(),
) {

    private val providers: Map<MusicSource, MusicProvider> = mapOf(
        MusicSource.NETEASE to NeteaseProvider(),
        MusicSource.QQ to QqProvider(),
        MusicSource.KUGOU to KugouProvider(),
        MusicSource.KUWO to KuwoProvider(),
        MusicSource.MIGU to MiguProvider(),
        MusicSource.BILIBILI to BilibiliProvider(),
        MusicSource.SODA to SodaProvider(),
        MusicSource.FIVESING to FivesingProvider(),
        MusicSource.QIANQIAN to QianqianProvider(),
        MusicSource.JAMENDO to JamendoProvider(),
        MusicSource.JOOX to JooxProvider(),
        MusicSource.APPLE to AppleProvider(),
        MusicSource.PODCAST to PodcastProvider(),
    )

    private val searchSongsCache = TimedLruCache<String, List<Song>>(
        maxEntries = 16,
        ttlMs = SEARCH_CACHE_TTL_MS,
    )

    private val streamResolveCache = TimedLruCache<String, Pair<Song, ResolvedStream>>(
        maxEntries = 32,
        ttlMs = STREAM_CACHE_TTL_MS,
    )

    fun providerFor(source: MusicSource): MusicProvider? = providers[source]

    fun providerFor(sourceId: String): MusicProvider? = MusicSource.fromId(sourceId)?.let { providers[it] }

    fun updateCookies(cookies: Map<String, String>) {
        providers.forEach { (src, provider) ->
            provider.updateCookie(cookies[src.id].orEmpty())
        }
        circuitBreaker.resetAll()
        searchSongsCache.clear()
        streamResolveCache.clear()
    }

    fun updateCookie(sourceId: String, cookie: String) {
        val src = MusicSource.fromId(sourceId)
        if (src != null) {
            providers[src]?.updateCookie(cookie)
            circuitBreaker.reset(src)
            searchSongsCache.clear()
            streamResolveCache.clear()
        }
    }

    fun updateSodaSigner(url: String, token: String) {
        (providers[MusicSource.SODA] as? SodaProvider)?.updateSigner(url, token)
    }

    private suspend fun <T> callGuarded(
        source: MusicSource,
        opName: String,
        timeoutMs: Long = SEARCH_PROVIDER_TIMEOUT_MS,
        isExplicitSingleSource: Boolean = false,
        fallback: T,
        block: (MusicProvider) -> T,
    ): T {
        val provider = providers[source] ?: return fallback
        if (!circuitBreaker.allowRequest(source, isExplicitSingleSource)) {
            return fallback
        }
        val startMs = PlatformTime.currentTimeMillis()
        return try {
            val result = withTimeout(timeoutMs) {
                withContext(Dispatchers.IO) {
                    block(provider)
                }
            }
            val elapsed = (PlatformTime.currentTimeMillis() - startMs).coerceAtLeast(1L)
            circuitBreaker.recordSuccess(source, elapsed)
            result
        } catch (_: TimeoutCancellationException) {
            circuitBreaker.recordFailure(source, "$opName timeout (${timeoutMs}ms)")
            fallback
        } catch (cancelled: CancellationException) {
            circuitBreaker.onRequestCancelled(source)
            throw cancelled
        } catch (err: Throwable) {
            circuitBreaker.recordFailure(source, "$opName ${err::class.simpleName ?: "Error"}: ${err.message.orEmpty()}")
            fallback
        }
    }

    suspend fun searchSongs(
        keyword: String,
        sourceIds: Collection<String>,
        settings: AppSettings = AppSettings(),
        limitPerSource: Int = 15,
        page: Int = 1,
    ): List<Song> = searchSongsProgressive(
        keyword = keyword,
        sourceIds = sourceIds,
        settings = settings,
        limitPerSource = limitPerSource,
        page = page,
        onPartialResults = null,
    )

    suspend fun searchSongsProgressive(
        keyword: String,
        sourceIds: Collection<String>,
        settings: AppSettings = AppSettings(),
        limitPerSource: Int = 15,
        page: Int = 1,
        onPartialResults: ((songs: List<Song>, completedSources: Int, totalSources: Int) -> Unit)? = null,
    ): List<Song> = withContext(Dispatchers.IO) {
        val effectivePage = page.coerceAtLeast(1)
        val rawSources = sourceIds.mapNotNull { MusicSource.fromId(it) }.filter { it != MusicSource.LOCAL }
            .ifEmpty { MusicSource.defaultSearchSources }
        val sources = circuitBreaker.rankSources(rawSources)
        val cacheKey = buildSearchCacheKey(keyword, sources, limitPerSource, effectivePage)
        searchSongsCache.get(cacheKey)?.let { cachedRaw ->
            val filtered = applySearchFilters(cachedRaw, settings).distinctBy { it.uniqueKey }
            onPartialResults?.invoke(filtered, sources.size, sources.size)
            return@withContext filtered
        }

        val isSingle = sources.size == 1
        val totalSources = sources.size
        val perSource = Array<List<Song>?>(totalSources) { null }
        val channel = Channel<Pair<Int, List<Song>>>(Channel.UNLIMITED)

        coroutineScope {
            sources.forEachIndexed { idx, src ->
                launch {
                    val list = callGuarded(
                        source = src,
                        opName = "searchSongs",
                        timeoutMs = SEARCH_PROVIDER_TIMEOUT_MS,
                        isExplicitSingleSource = isSingle,
                        fallback = emptyList(),
                    ) { prov ->
                        prov.searchSongs(keyword, limitPerSource, effectivePage)
                    }
                    channel.send(idx to list)
                }
            }

            var completed = 0
            var lastEmitMs = 0L
            var emittedAny = false
            while (completed < totalSources) {
                val (idx, list) = channel.receive()
                perSource[idx] = list
                completed++
                if (onPartialResults != null && completed < totalSources) {
                    val now = PlatformTime.currentTimeMillis()
                    val shouldEmit = (!emittedAny && list.isNotEmpty()) ||
                        (list.isNotEmpty() && now - lastEmitMs >= PROGRESSIVE_EMIT_INTERVAL_MS)
                    if (shouldEmit) {
                        val partialRaw = interleaveResults(perSource.map { it.orEmpty() })
                        val partialFiltered = applySearchFilters(partialRaw, settings).distinctBy { it.uniqueKey }
                        if (partialFiltered.isNotEmpty()) {
                            emittedAny = true
                            lastEmitMs = now
                            onPartialResults(partialFiltered, completed, totalSources)
                        }
                    }
                }
            }
            channel.close()
        }

        val finalRaw = interleaveResults(perSource.map { it.orEmpty() })
        if (finalRaw.isNotEmpty()) {
            searchSongsCache.put(cacheKey, finalRaw)
        }
        val finalFiltered = applySearchFilters(finalRaw, settings).distinctBy { it.uniqueKey }
        onPartialResults?.invoke(finalFiltered, totalSources, totalSources)
        finalFiltered
    }

    private fun buildSearchCacheKey(
        keyword: String,
        sources: List<MusicSource>,
        limitPerSource: Int,
        page: Int,
    ): String {
        val normKw = keyword.trim().lowercase()
        val sortedSrc = sources.map { it.id }.sorted().joinToString(",")
        return "$normKw|$sortedSrc|$limitPerSource|$page"
    }

    private fun applySearchFilters(songs: List<Song>, settings: AppSettings): List<Song> {
        var list = songs
        if (settings.filterShortTracks) {
            list = list.filter { it.duration == 0 || it.duration >= 45 }
        }
        if (settings.filterVersionKeywords && settings.versionFilterKeywords.isNotBlank()) {
            val kws = settings.versionFilterKeywords.split(',', '，', ';', '；')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
            if (kws.isNotEmpty()) {
                list = list.filter { song ->
                    val title = song.name.lowercase()
                    kws.none { kw -> title.contains(kw) }
                }
            }
        }
        return list
    }

    suspend fun searchPlaylists(
        keyword: String,
        sourceIds: Collection<String>,
        limitPerSource: Int = 10,
        page: Int = 1,
    ): List<Playlist> = withContext(Dispatchers.IO) {
        val effectivePage = page.coerceAtLeast(1)
        val sources = sourceIds.mapNotNull { MusicSource.fromId(it) }.filter { it.supportsPlaylist }
            .ifEmpty { MusicSource.defaultSearchSources }
        val isSingle = sources.size == 1
        val lists = coroutineScope {
            sources.map { src ->
                async {
                    callGuarded(
                        source = src,
                        opName = "searchPlaylists",
                        timeoutMs = SEARCH_PROVIDER_TIMEOUT_MS,
                        isExplicitSingleSource = isSingle,
                        fallback = emptyList(),
                    ) { prov ->
                        prov.searchPlaylists(keyword, limitPerSource, effectivePage)
                    }
                }
            }.awaitAll()
        }
        interleaveResults(lists)
    }

    suspend fun searchAlbums(
        keyword: String,
        sourceIds: Collection<String>,
        limitPerSource: Int = 10,
        page: Int = 1,
    ): List<Playlist> = withContext(Dispatchers.IO) {
        val effectivePage = page.coerceAtLeast(1)
        val sources = sourceIds.mapNotNull { MusicSource.fromId(it) }.filter { it.supportsAlbum }
            .ifEmpty { MusicSource.defaultSearchSources }
        val isSingle = sources.size == 1
        val lists = coroutineScope {
            sources.map { src ->
                async {
                    callGuarded(
                        source = src,
                        opName = "searchAlbums",
                        timeoutMs = SEARCH_PROVIDER_TIMEOUT_MS,
                        isExplicitSingleSource = isSingle,
                        fallback = emptyList(),
                    ) { prov ->
                        prov.searchAlbums(keyword, limitPerSource, effectivePage)
                    }
                }
            }.awaitAll()
        }
        interleaveResults(lists)
    }

    suspend fun resolveStream(
        song: Song,
        quality: AudioQuality = AudioQuality.AUTO,
        allowCrossSourceFallback: Boolean = true,
        forceRefresh: Boolean = false,
    ): Pair<Song, ResolvedStream>? = withContext(Dispatchers.IO) {
        if (song.isLocal && song.localUri.isNotBlank()) {
            return@withContext song to ResolvedStream(url = song.localUri, ext = song.ext.ifBlank { "mp3" }, bitrate = song.bitrate)
        }
        val primarySrc = MusicSource.fromId(song.source)
        val effectiveFallback = allowCrossSourceFallback && primarySrc != MusicSource.PODCAST
        val cacheKey = "${song.uniqueKey}|${quality.value}|$effectiveFallback"
        if (forceRefresh) {
            streamResolveCache.invalidate(cacheKey)
        } else {
            streamResolveCache.get(cacheKey)?.let { return@withContext it }
        }
        val primaryStream = if (primarySrc != null) {
            callGuarded(
                source = primarySrc,
                opName = "resolveStream",
                timeoutMs = if (primarySrc == MusicSource.PODCAST) PODCAST_RESOLVE_TIMEOUT_MS else RESOLVE_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = true,
                fallback = null,
            ) { prov ->
                prov.resolveStream(song, quality, forceRefresh)
            }
        } else {
            null
        }
        if (primaryStream != null && !primaryStream.isPreview) {
            val primaryPair = song to primaryStream
            if (!effectiveFallback || !shouldSeekHigherQualityCrossSource(primarySrc, primaryStream, quality)) {
                cacheResolvedStreamIfEligible(cacheKey, primaryPair)
                return@withContext primaryPair
            }
            val primaryScore = streamQualityScore(primaryStream)
            val upgraded = findCrossSourceMatch(song, quality, minimumScoreToBeat = primaryScore)
            val best = if (upgraded != null && streamQualityScore(upgraded.second) > primaryScore) {
                upgraded
            } else {
                primaryPair
            }
            cacheResolvedStreamIfEligible(cacheKey, best)
            return@withContext best
        }
        if (effectiveFallback) {
            val alt = findCrossSourceMatch(song, quality)
            if (alt != null) {
                cacheResolvedStreamIfEligible(cacheKey, alt)
                return@withContext alt
            }
        }
        if (primaryStream != null) {
            return@withContext song to primaryStream
        }
        null
    }

    private fun cacheResolvedStreamIfEligible(cacheKey: String, pair: Pair<Song, ResolvedStream>) {
        val stream = pair.second
        if (!stream.isPreview &&
            stream.encryptedMode.isEmpty() &&
            (stream.url.startsWith("https://", true) || stream.url.startsWith("http://", true))
        ) {
            streamResolveCache.put(cacheKey, pair)
        }
    }

    private suspend fun findCrossSourceMatch(
        target: Song,
        quality: AudioQuality,
        minimumScoreToBeat: Int = 0,
    ): Pair<Song, ResolvedStream>? {
        val baseFallbackOrder = CROSS_SOURCE_FALLBACK_POOL.filter { it.id != target.source }
        val rankedOrder = circuitBreaker.rankSources(baseFallbackOrder)
        val queries = buildFallbackQueries(target)
        if (queries.isEmpty()) return null

        val desiredScore = minimumDesiredBitrateKbps(quality)
        var bestOverall: Pair<Song, ResolvedStream>? = null
        var bestOverallScore = minimumScoreToBeat

        for (wave in rankedOrder.chunked(3)) {
            val waveBest = raceCrossSourceWave(wave, target, queries, quality, desiredScore)
            if (waveBest != null) {
                val score = streamQualityScore(waveBest.second)
                if (score > bestOverallScore) {
                    bestOverall = waveBest
                    bestOverallScore = score
                }
                if (desiredScore <= 0 || bestOverallScore >= desiredScore) {
                    return bestOverall
                }
                if (minimumScoreToBeat == 0 && bestOverallScore >= 300) {
                    return bestOverall
                }
            }
        }
        return bestOverall
    }

    private suspend fun raceCrossSourceWave(
        sources: List<MusicSource>,
        target: Song,
        queries: List<String>,
        quality: AudioQuality,
        desiredScore: Int,
    ): Pair<Song, ResolvedStream>? = coroutineScope {
        val results = Channel<Pair<Song, ResolvedStream>?>(Channel.UNLIMITED)
        val jobs = sources.map { src ->
            launch {
                val match = resolveFallbackCandidate(src, target, queries, quality)
                results.trySend(match)
            }
        }
        var best: Pair<Song, ResolvedStream>? = null
        var bestScore = -1
        try {
            var remaining = sources.size
            while (remaining > 0) {
                val candidate = results.receive()
                remaining--
                if (candidate != null) {
                    val score = streamQualityScore(candidate.second)
                    if (score > bestScore) {
                        best = candidate
                        bestScore = score
                    }
                    if (desiredScore <= 0 || bestScore >= desiredScore) {
                        break
                    }
                }
            }
        } finally {
            jobs.forEach { it.cancel() }
            results.close()
        }
        best
    }

    private suspend fun resolveFallbackCandidate(
        src: MusicSource,
        target: Song,
        queries: List<String>,
        quality: AudioQuality,
    ): Pair<Song, ResolvedStream>? {
        var best: Song? = null
        for (query in queries) {
            val candidates = callGuarded(
                source = src,
                opName = "fallbackSearch",
                timeoutMs = FALLBACK_SEARCH_TIMEOUT_MS,
                isExplicitSingleSource = false,
                fallback = emptyList(),
            ) { prov ->
                prov.searchSongs(query, limit = 8)
            }
            if (candidates.isNotEmpty()) {
                best = selectFallbackCandidate(target, candidates)
                if (best != null) break
            }
        }
        val picked = best ?: return null

        val stream = callGuarded(
            source = src,
            opName = "fallbackResolve",
            timeoutMs = RESOLVE_PROVIDER_TIMEOUT_MS,
            isExplicitSingleSource = false,
            fallback = null,
        ) { prov ->
            prov.resolveStream(picked, quality)
        }
        return if (stream != null && !stream.isPreview) picked to stream else null
    }

    suspend fun findAlternativeSources(target: Song): List<Song> = withContext(Dispatchers.IO) {
        val query = "${target.name} ${target.artist}".trim()
        if (query.isBlank()) return@withContext emptyList()
        val sources = circuitBreaker.rankSources(
            CROSS_SOURCE_FALLBACK_POOL.filter { it.id != target.source }
        )
        coroutineScope {
            sources.map { src ->
                async {
                    callGuarded(
                        source = src,
                        opName = "findAlternatives",
                        timeoutMs = SEARCH_PROVIDER_TIMEOUT_MS,
                        isExplicitSingleSource = false,
                        fallback = emptyList(),
                    ) { prov ->
                        prov.searchSongs(query, 4)
                    }
                }
            }.awaitAll().flatten()
        }
    }

    suspend fun getLyrics(song: Song): ParsedLyrics = withContext(Dispatchers.IO) {
        val primarySrc = MusicSource.fromId(song.source)
        val primary = if (primarySrc != null) {
            callGuarded(
                source = primarySrc,
                opName = "getLyrics",
                timeoutMs = if (primarySrc == MusicSource.PODCAST) DETAIL_PROVIDER_TIMEOUT_MS else SEARCH_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = true,
                fallback = null,
            ) { prov ->
                prov.getLyrics(song)
            }
        } else {
            null
        }
        if (primary != null && !primary.isEmpty) return@withContext primary
        if (primarySrc == MusicSource.PODCAST) return@withContext ParsedLyrics()

        val query = "${song.name} ${song.artist}".trim()
        if (query.isBlank()) return@withContext ParsedLyrics()
        val lyricSources = circuitBreaker.rankSources(
            listOf(MusicSource.NETEASE, MusicSource.KUWO, MusicSource.KUGOU, MusicSource.QQ)
                .filter { it.id != song.source }
        )
        for (src in lyricSources) {
            val hit = callGuarded(
                source = src,
                opName = "lyricFallbackSearch",
                timeoutMs = SEARCH_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = false,
                fallback = null,
            ) { prov ->
                prov.searchSongs(query, 3).firstOrNull()
            } ?: continue
            val lrc = callGuarded(
                source = src,
                opName = "lyricFallbackFetch",
                timeoutMs = SEARCH_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = false,
                fallback = null,
            ) { prov ->
                prov.getLyrics(hit)
            }
            if (lrc != null && !lrc.isEmpty) return@withContext lrc
        }
        ParsedLyrics()
    }

    suspend fun getLyricsExact(song: Song): ParsedLyrics = withContext(Dispatchers.IO) {
        val primarySrc = MusicSource.fromId(song.source)
        val exact = if (primarySrc != null) {
            callGuarded(
                source = primarySrc,
                opName = "getLyricsExact",
                timeoutMs = SEARCH_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = true,
                fallback = null,
            ) { prov ->
                prov.getLyrics(song)
            }
        } else {
            null
        }
        if (exact != null && !exact.isEmpty) return@withContext exact
        getLyrics(song)
    }

    suspend fun searchLyricCandidates(keyword: String, limitPerSource: Int = 6): List<Song> = withContext(Dispatchers.IO) {
        val q = keyword.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val sources = listOf(MusicSource.NETEASE, MusicSource.KUGOU, MusicSource.QQ, MusicSource.KUWO)
        val lists = coroutineScope {
            sources.map { src ->
                async {
                    callGuarded(
                        source = src,
                        opName = "searchLyricCandidates",
                        timeoutMs = SEARCH_PROVIDER_TIMEOUT_MS,
                        isExplicitSingleSource = false,
                        fallback = emptyList(),
                    ) { prov ->
                        prov.searchSongs(q, limitPerSource, page = 1)
                    }
                }
            }.awaitAll()
        }
        interleaveResults(lists).distinctBy { it.uniqueKey }
    }

    suspend fun getPlaylistDetail(sourceId: String, playlistId: String): Pair<Playlist, List<Song>>? =
        withContext(Dispatchers.IO) {
            val src = MusicSource.fromId(sourceId) ?: return@withContext null
            callGuarded(
                source = src,
                opName = "getPlaylistDetail",
                timeoutMs = if (src == MusicSource.PODCAST) PODCAST_DETAIL_TIMEOUT_MS else DETAIL_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = true,
                fallback = null,
            ) { prov ->
                prov.getPlaylistDetail(playlistId)
            }
        }

    suspend fun getAlbumDetail(sourceId: String, albumId: String): Pair<Playlist, List<Song>>? =
        withContext(Dispatchers.IO) {
            val src = MusicSource.fromId(sourceId) ?: return@withContext null
            callGuarded(
                source = src,
                opName = "getAlbumDetail",
                timeoutMs = DETAIL_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = true,
                fallback = null,
            ) { prov ->
                prov.getAlbumDetail(albumId)
            }
        }

    suspend fun prewarmPodcasts(count: Int = 3) = withContext(Dispatchers.IO) {
        (providers[MusicSource.PODCAST] as? PodcastProvider)?.prewarmTopCurated(count)
    }

    suspend fun getTopLists(sourceId: String): List<TopList> = withContext(Dispatchers.IO) {
        val src = MusicSource.fromId(sourceId) ?: return@withContext emptyList()
        callGuarded(
            source = src,
            opName = "getTopLists",
            timeoutMs = DETAIL_PROVIDER_TIMEOUT_MS,
            isExplicitSingleSource = true,
            fallback = emptyList(),
        ) { prov ->
            prov.getTopLists()
        }
    }

    suspend fun getTopListSongs(sourceId: String, topListId: String, limit: Int = 100): List<Song> =
        withContext(Dispatchers.IO) {
            val src = MusicSource.fromId(sourceId) ?: return@withContext emptyList()
            callGuarded(
                source = src,
                opName = "getTopListSongs",
                timeoutMs = if (src == MusicSource.PODCAST) PODCAST_DETAIL_TIMEOUT_MS else DETAIL_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = true,
                fallback = emptyList(),
            ) { prov ->
                prov.getTopListSongs(topListId, limit)
            }
        }

    suspend fun getPlaylistCategories(sourceId: String): List<PlaylistCategory> = withContext(Dispatchers.IO) {
        val src = MusicSource.fromId(sourceId) ?: return@withContext emptyList()
        callGuarded(
            source = src,
            opName = "getPlaylistCategories",
            timeoutMs = DETAIL_PROVIDER_TIMEOUT_MS,
            isExplicitSingleSource = true,
            fallback = emptyList(),
        ) { prov ->
            prov.getPlaylistCategories()
        }
    }

    suspend fun getCategoryPlaylists(sourceId: String, categoryId: String, page: Int = 1, limit: Int = 24): List<Playlist> =
        withContext(Dispatchers.IO) {
            val src = MusicSource.fromId(sourceId) ?: return@withContext emptyList()
            callGuarded(
                source = src,
                opName = "getCategoryPlaylists",
                timeoutMs = DETAIL_PROVIDER_TIMEOUT_MS,
                isExplicitSingleSource = true,
                fallback = emptyList(),
            ) { prov ->
                prov.getCategoryPlaylists(categoryId, page.coerceAtLeast(1), limit)
            }
        }

    suspend fun getUserPlaylists(sourceId: String): List<Playlist> = withContext(Dispatchers.IO) {
        val src = MusicSource.fromId(sourceId) ?: return@withContext emptyList()
        callGuarded(
            source = src,
            opName = "getUserPlaylists",
            timeoutMs = DETAIL_PROVIDER_TIMEOUT_MS,
            isExplicitSingleSource = true,
            fallback = emptyList(),
        ) { prov ->
            prov.getUserPlaylists()
        }
    }

    suspend fun syncPlatformListenStat(source: MusicSource): PlatformListenStat = withContext(Dispatchers.IO) {
        val nowMs = PlatformTime.currentTimeMillis()
        runCatching {
            providers[source]?.getUserListenStat() ?: PlatformListenStat(
                sourceId = source.id,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.UNSUPPORTED,
                message = "${source.displayName} 暂不支持自动同步，可手动校准",
            )
        }.getOrElse { e ->
            PlatformListenStat(
                sourceId = source.id,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.ERROR,
                message = "同步失败：${e.message ?: "网络异常"}",
            )
        }
    }

    suspend fun syncAllFourPlatformListenStats(): List<PlatformListenStat> = coroutineScope {
        ListeningStats.SYNCED_LISTEN_SOURCES.map { src ->
            async(Dispatchers.IO) { syncPlatformListenStat(src) }
        }.awaitAll()
    }

    suspend fun createQrLogin(sourceId: String): QRLoginSession? = withContext(Dispatchers.IO) {
        runCatching { providerFor(sourceId)?.createQrLogin() }.getOrNull()
    }

    suspend fun checkQrLogin(sourceId: String, key: String): QRLoginResult? = withContext(Dispatchers.IO) {
        runCatching { providerFor(sourceId)?.checkQrLogin(key) }.getOrNull()
    }

    fun looksLikeLink(input: String): Boolean {
        val t = input.trim()
        return t.contains("http://") || t.contains("https://") ||
            Regex("\\bBV[0-9A-Za-z]{10}\\b").containsMatchIn(t)
    }

    suspend fun parseLink(rawInput: String): ParsedLinkResult? = withContext(Dispatchers.IO) {
        val urlMatch = Regex("https?://[^\\s\"'<>\\u4e00-\\u9fff]+").find(rawInput)
        var targetUrl = urlMatch?.value ?: rawInput.trim()

        if (targetUrl.startsWith("http") &&
            (targetUrl.contains("163cn.tv") || targetUrl.contains("b23.tv") ||
                targetUrl.contains("c6.y.qq.com") || targetUrl.contains("qishui.douyin.com/s/") ||
                Regex("https?://t\\d*\\.kugou\\.com/", RegexOption.IGNORE_CASE).containsMatchIn(targetUrl) ||
                Regex("https?://[tcs]\\.kuwo\\.cn/", RegexOption.IGNORE_CASE).containsMatchIn(targetUrl))
        ) {
            targetUrl = resolveRedirectUrl(targetUrl) ?: targetUrl
        }

        if (targetUrl.contains("music.163.com")) {
            val id = Regex("[?&]id=(\\d+)").find(targetUrl)?.groupValues?.get(1)
                ?: Regex("/(song|playlist|album)/(\\d+)").find(targetUrl)?.groupValues?.get(2)
            if (id != null) {
                return@withContext when {
                    targetUrl.contains("playlist") -> providers[MusicSource.NETEASE]?.getPlaylistDetail(id)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                    targetUrl.contains("album") -> providers[MusicSource.NETEASE]?.getAlbumDetail(id)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                    else -> providers[MusicSource.NETEASE]?.getSongById(id)?.let { ParsedLinkResult.SingleSong(it) }
                }
            }
        }

        if (targetUrl.contains("y.qq.com")) {
            Regex("playlist/(\\d+)|[?&]id=(\\d+)|[?&]disstid=(\\d+)").find(targetUrl)?.let { m ->
                val pid = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
                if (pid != null && (targetUrl.contains("playlist") || targetUrl.contains("details") || targetUrl.contains("disstid"))) {
                    return@withContext providers[MusicSource.QQ]?.getPlaylistDetail(pid)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
            }
            Regex("albumDetail/([0-9A-Za-z]+)").find(targetUrl)?.groupValues?.get(1)?.let { aid ->
                return@withContext providers[MusicSource.QQ]?.getAlbumDetail(aid)?.let {
                    ParsedLinkResult.TrackCollection(it.first, it.second)
                }
            }
            val songId = Regex("songDetail/([0-9A-Za-z]+)").find(targetUrl)?.groupValues?.get(1)
                ?: Regex("[?&](?:songmid|songid)=([0-9A-Za-z]+)").find(targetUrl)?.groupValues?.get(1)
            if (songId != null) {
                return@withContext providers[MusicSource.QQ]?.getSongById(songId)?.let { ParsedLinkResult.SingleSong(it) }
            }
        }

        Regex("\\b(BV[0-9A-Za-z]{10})\\b").find(targetUrl)?.groupValues?.get(1)?.let { bvid ->
            val pl = providers[MusicSource.BILIBILI]?.getPlaylistDetail(bvid)
            if (pl != null && pl.second.size > 1) {
                return@withContext ParsedLinkResult.TrackCollection(pl.first, pl.second)
            }
            return@withContext providers[MusicSource.BILIBILI]?.getSongById(bvid)?.let { ParsedLinkResult.SingleSong(it) }
        }

        if (targetUrl.contains("kugou.com")) {
            extractKugouPlaylistIdFromUrl(targetUrl)?.let { pid ->
                providers[MusicSource.KUGOU]?.getPlaylistDetail(pid)?.let {
                    return@withContext ParsedLinkResult.TrackCollection(it.first, it.second)
                }
            }
            Regex("album/(\\d+)").find(targetUrl)?.groupValues?.get(1)?.let { aid ->
                return@withContext providers[MusicSource.KUGOU]?.getAlbumDetail(aid)?.let {
                    ParsedLinkResult.TrackCollection(it.first, it.second)
                }
            }
            Regex("hash=([a-f0-9]{32})", RegexOption.IGNORE_CASE).find(targetUrl)?.groupValues?.get(1)?.let { h ->
                return@withContext providers[MusicSource.KUGOU]?.getSongById(h)?.let { ParsedLinkResult.SingleSong(it) }
            }
            if (targetUrl.startsWith("http")) {
                extractKugouPlaylistIdFromShareHtml(targetUrl)?.let { pid ->
                    providers[MusicSource.KUGOU]?.getPlaylistDetail(pid)?.let {
                        return@withContext ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
            }
        }

        if (targetUrl.contains("kuwo.cn")) {
            extractKuwoPlaylistIdFromUrl(targetUrl)?.let { pid ->
                return@withContext providers[MusicSource.KUWO]?.getPlaylistDetail(pid)?.let {
                    ParsedLinkResult.TrackCollection(it.first, it.second)
                }
            }
            Regex("album_detail/(\\d+)").find(targetUrl)?.groupValues?.get(1)?.let { aid ->
                return@withContext providers[MusicSource.KUWO]?.getAlbumDetail(aid)?.let {
                    ParsedLinkResult.TrackCollection(it.first, it.second)
                }
            }
            Regex("play_detail/(\\d+)").find(targetUrl)?.groupValues?.get(1)?.let { rid ->
                return@withContext providers[MusicSource.KUWO]?.getSongById(rid)?.let { ParsedLinkResult.SingleSong(it) }
            }
        }

        if (targetUrl.contains("migu.cn")) {
            Regex("playlistId=(\\d+)|playlist/(\\d+)").find(targetUrl)?.let { m ->
                val pid = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
                if (pid != null) {
                    return@withContext providers[MusicSource.MIGU]?.getPlaylistDetail(pid)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
            }
            Regex("album/(\\d+)").find(targetUrl)?.groupValues?.get(1)?.let { aid ->
                return@withContext providers[MusicSource.MIGU]?.getAlbumDetail(aid)?.let {
                    ParsedLinkResult.TrackCollection(it.first, it.second)
                }
            }
            Regex("song/(\\d+)").find(targetUrl)?.groupValues?.get(1)?.let { cid ->
                return@withContext providers[MusicSource.MIGU]?.getSongById(cid)?.let { ParsedLinkResult.SingleSong(it) }
            }
        }

        if (targetUrl.contains("5sing.kugou.com")) {
            Regex("5sing\\.kugou\\.com/(?:m/detail/)?(yc|fc|bz)[/-](\\d+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.let { m ->
                    val type = m.groupValues[1].lowercase()
                    val sid = m.groupValues[2]
                    return@withContext providers[MusicSource.FIVESING]?.getSongById("$sid|$type")
                        ?.let { ParsedLinkResult.SingleSong(it) }
                }
        }

        if (targetUrl.contains("91q.com")) {
            val tid = Regex("music\\.91q\\.com/(?:#/)?song/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.groupValues?.get(1)
                ?: Regex("[?&](?:TSID|tsid|assetId)=([A-Za-z0-9]+)").find(targetUrl)?.groupValues?.get(1)
            if (tid != null) {
                return@withContext providers[MusicSource.QIANQIAN]?.getSongById(tid)?.let { ParsedLinkResult.SingleSong(it) }
            }
            Regex("music\\.91q\\.com/(?:#/)?album/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.groupValues?.get(1)?.let { aid ->
                    return@withContext providers[MusicSource.QIANQIAN]?.getAlbumDetail(aid)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
            Regex("music\\.91q\\.com/(?:#/)?(?:songlist|tracklist)/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.groupValues?.get(1)?.let { pid ->
                    return@withContext providers[MusicSource.QIANQIAN]?.getPlaylistDetail(pid)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
        }

        if (targetUrl.contains("joox.com")) {
            val sid = Regex("joox\\.com/(?:[a-z_]+/)?(?:single|song|mv)/([A-Za-z0-9_=-]+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.groupValues?.get(1)
                ?: Regex("[?&](?:musicid|songid|id)=(\\d+)", RegexOption.IGNORE_CASE)
                    .find(targetUrl)?.groupValues?.get(1)
            if (sid != null) {
                return@withContext providers[MusicSource.JOOX]?.getSongById(sid)?.let { ParsedLinkResult.SingleSong(it) }
            }
        }

        if (targetUrl.contains("jamendo.com")) {
            Regex("jamendo\\.com/(?:[a-z]{2}/)?playlist/(\\d+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.groupValues?.get(1)?.let { pid ->
                    return@withContext providers[MusicSource.JAMENDO]?.getPlaylistDetail(pid)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
            Regex("jamendo\\.com/(?:[a-z]{2}/)?track/(\\d+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.groupValues?.get(1)?.let { tid ->
                    return@withContext providers[MusicSource.JAMENDO]?.getSongById(tid)?.let { ParsedLinkResult.SingleSong(it) }
                }
        }

        if (targetUrl.contains("music.apple.com")) {
            val iParam = Regex("[?&]i=(\\d+)").find(targetUrl)?.groupValues?.get(1)
            val songPath = Regex("music\\.apple\\.com/(?:[a-z]{2}/)?song/(?:[^/?#]+/)?(\\d+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.groupValues?.get(1)
            val sid = iParam ?: songPath
            if (sid != null) {
                return@withContext providers[MusicSource.APPLE]?.getSongById(sid)?.let { ParsedLinkResult.SingleSong(it) }
            }
            Regex("music\\.apple\\.com/(?:[a-z]{2}/)?album/(?:[^/?#]+/)?(\\d+)", RegexOption.IGNORE_CASE)
                .find(targetUrl)?.groupValues?.get(1)?.let { aid ->
                    return@withContext providers[MusicSource.APPLE]?.getAlbumDetail(aid)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
        }

        if (targetUrl.contains("qishui.com") || targetUrl.contains("qishui.douyin.com") ||
            targetUrl.contains("luna.douyin.com") || targetUrl.contains("music.douyin.com")
        ) {
            Regex("playlist_id=(\\d+)|playlist/(\\d+)").find(targetUrl)?.let { m ->
                val pid = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
                if (pid != null) {
                    return@withContext providers[MusicSource.SODA]?.getPlaylistDetail(pid)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
            }
            Regex("album_id=(\\d+)|album/(\\d+)").find(targetUrl)?.let { m ->
                val aid = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
                if (aid != null) {
                    return@withContext providers[MusicSource.SODA]?.getAlbumDetail(aid)?.let {
                        ParsedLinkResult.TrackCollection(it.first, it.second)
                    }
                }
            }
            Regex("track_id=(\\d+)|track/(\\d+)").find(targetUrl)?.let { m ->
                val tid = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
                if (tid != null) {
                    return@withContext providers[MusicSource.SODA]?.getSongById(tid)?.let { ParsedLinkResult.SingleSong(it) }
                }
            }
        }

        if (PodcastProvider.looksLikePodcastUrl(targetUrl)) {
            providers[MusicSource.PODCAST]?.getPlaylistDetail(targetUrl)?.let {
                return@withContext ParsedLinkResult.TrackCollection(it.first, it.second)
            }
        }

        null
    }

    suspend fun parsePlaylistLink(
        rawInput: String,
        preferredSource: MusicSource? = null,
    ): Pair<Playlist, List<Song>>? = withContext(Dispatchers.IO) {
        val text = rawInput.trim()
        if (text.isEmpty()) return@withContext null

        if (preferredSource == MusicSource.PODCAST) {
            val urlMatch = Regex("https?://[^\\s\"'<>\\u4e00-\\u9fff]+").find(text)?.value ?: text
            runCatching { providers[MusicSource.PODCAST]?.getPlaylistDetail(urlMatch) }.getOrNull()?.let {
                return@withContext it
            }
        }

        val parsed = parseLink(text)
        if (parsed is ParsedLinkResult.TrackCollection && !parsed.playlist.isAlbum) {
            return@withContext parsed.playlist to parsed.songs
        }

        Regex("(collection_\\d+_\\d+_\\d+_\\d+)").find(text)?.groupValues?.get(1)?.let { gcid ->
            providers[MusicSource.KUGOU]?.getPlaylistDetail(gcid)?.let { return@withContext it }
        }

        if (preferredSource != null && text.all { it.isDigit() } && text.length >= 2) {
            runCatching { providers[preferredSource]?.getPlaylistDetail(text) }.getOrNull()?.let {
                return@withContext it
            }
        }

        null
    }

    internal fun extractKugouPlaylistIdFromUrl(url: String): String? {
        Regex("[?&](?:global_collection_id|gcid|global_specialid)=([A-Za-z0-9_]+)", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.get(1)?.let { return it }
        Regex("special/single/(\\d+)").find(url)?.groupValues?.get(1)?.let { return it }
        Regex("[?&]specialid=(\\d+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.let { return it }
        val uid = Regex("[?&](?:uid|userid|list_create_userid)=(\\d+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
        val listId = Regex("[?&](?:listid|list_create_listid)=(\\d+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
        if (!uid.isNullOrBlank() && !listId.isNullOrBlank()) {
            return "collection_3_${uid}_${listId}_0"
        }
        return null
    }

    internal fun extractKuwoPlaylistIdFromUrl(url: String): String? {
        Regex("playlist_detail/(\\d+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.let { return it }
        Regex("/playlist/(\\d+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.let { return it }
        Regex("[?&](?:pid|listid|c_id)=(\\d+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.let { return it }
        if (url.contains("playlist", ignoreCase = true) ||
            url.contains("newh5app", ignoreCase = true) ||
            url.contains("h5app", ignoreCase = true) ||
            url.contains("share", ignoreCase = true)
        ) {
            Regex("[?&]id=(\\d+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.let { return it }
        }
        return null
    }

    private fun extractKugouPlaylistIdFromShareHtml(url: String): String? {
        return runCatching {
            val html = HttpClientFactory.getString(
                url,
                headers = mapOf("User-Agent" to HttpClientFactory.UA_MOBILE_KUGOU),
                randomIp = true,
            )
            Regex("\"(?:global_collection_id|global_specialid|gcid)\"\\s*:\\s*\"([A-Za-z0-9_]+)\"")
                .find(html)?.groupValues?.get(1)
                ?: Regex("(collection_\\d+_\\d+_\\d+_\\d+)").find(html)?.groupValues?.get(1)
                ?: Regex("\"?specialid\"?\\s*[:=]\\s*\"?(\\d{3,})\"?").find(html)?.groupValues?.get(1)
        }.getOrNull()
    }

    private fun resolveRedirectUrl(shortUrl: String): String? {
        var current = shortUrl
        repeat(3) {
            val next = try {
                HttpClientFactory.getResponse(current, followRedirects = false).header("Location")
            } catch (_: Exception) {
                null
            }
            if (next.isNullOrBlank() || next == current) return current
            current = if (next.startsWith("http")) next else current
        }
        return current
    }

    companion object {
        const val SEARCH_PROVIDER_TIMEOUT_MS = 4_800L
        const val FALLBACK_SEARCH_TIMEOUT_MS = 3_400L
        const val RESOLVE_PROVIDER_TIMEOUT_MS = 6_000L
        const val PODCAST_RESOLVE_TIMEOUT_MS = 9_000L
        const val DETAIL_PROVIDER_TIMEOUT_MS = 12_000L
        const val PODCAST_DETAIL_TIMEOUT_MS = 15_000L
        const val SEARCH_CACHE_TTL_MS = 45_000L
        const val STREAM_CACHE_TTL_MS = 120_000L
        private const val PROGRESSIVE_EMIT_INTERVAL_MS = 120L

        private val LOSSLESS_EXTS = setOf("flac", "wav", "alac", "ape")

        internal fun minimumDesiredBitrateKbps(quality: AudioQuality): Int = when (quality) {
            AudioQuality.AUTO,
            AudioQuality.MASTER,
            AudioQuality.HIRES,
            AudioQuality.LOSSLESS,
            AudioQuality.ATMOS,
            AudioQuality.ATMOS_51,
            AudioQuality.SPATIAL,
            AudioQuality.VIVID -> 700
            AudioQuality.ULTRA -> 500
            AudioQuality.HIGH -> 300
            AudioQuality.HIGHER -> 180
            AudioQuality.STANDARD,
            AudioQuality.LOW,
            AudioQuality.PREVIEW -> 0
        }

        internal fun streamQualityScore(stream: ResolvedStream): Int {
            if (stream.isPreview) return -1
            val ext = stream.ext.trim().lowercase()
            val br = stream.bitrate.coerceAtLeast(0)
            return if (ext in LOSSLESS_EXTS) maxOf(br, 900) + 100 else br
        }

        internal fun shouldSeekHigherQualityCrossSource(
            primarySource: MusicSource?,
            primaryStream: ResolvedStream,
            quality: AudioQuality,
        ): Boolean {
            if (primarySource == MusicSource.PODCAST ||
                primarySource == MusicSource.BILIBILI ||
                primarySource == MusicSource.FIVESING ||
                primarySource == MusicSource.JAMENDO
            ) {
                return false
            }
            if (primaryStream.isPreview) return true
            val desired = minimumDesiredBitrateKbps(quality)
            return desired > 0 && streamQualityScore(primaryStream) < desired
        }

        internal val CROSS_SOURCE_FALLBACK_POOL: List<MusicSource> = listOf(
            MusicSource.KUWO,
            MusicSource.MIGU,
            MusicSource.NETEASE,
            MusicSource.KUGOU,
            MusicSource.QQ,
            MusicSource.BILIBILI,
            MusicSource.QIANQIAN,
            MusicSource.FIVESING,
            MusicSource.JAMENDO,
            MusicSource.JOOX,
            MusicSource.SODA,
        )

        private val SOFT_VARIANT_TAGS: Set<String> = setOf("live", "cover")

        private val VARIANT_TAG_PATTERNS: List<Pair<String, Regex>> = listOf(
            "live" to Regex("""(?<![a-z])live(?![a-z])|现场版|演唱会""", RegexOption.IGNORE_CASE),
            "dj" to Regex("""(?<![a-z])dj(?![a-z])""", RegexOption.IGNORE_CASE),
            "remix" to Regex("""(?<![a-z])remix(?![a-z])|混音""", RegexOption.IGNORE_CASE),
            "instrumental" to Regex("""伴奏|纯音乐|消音|(?<![a-z])(instrumental|karaoke|ktv|off\s*vocal)(?![a-z])""", RegexOption.IGNORE_CASE),
            "cover" to Regex("""翻唱|(?<![a-z])cover(?![a-z])""", RegexOption.IGNORE_CASE),
            "ringtone" to Regex("""铃声|片段|高潮版|剪辑版|试听版"""),
            "speed" to Regex("""加速版|降调版|升调版|变速|(?<![a-z])(sped\s*up|slowed|nightcore)(?![a-z])""", RegexOption.IGNORE_CASE),
            "medley" to Regex("""串烧|合集|联唱"""),
        )

        private val FEAT_TAIL_RE = Regex("""\b(feat\.?|ft\.?)\b.*$""", RegexOption.IGNORE_CASE)

        internal fun detectedVariantTags(rawTitle: String): Set<String> {
            if (rawTitle.isBlank()) return emptySet()
            return buildSet {
                for ((tag, regex) in VARIANT_TAG_PATTERNS) {
                    if (regex.containsMatchIn(rawTitle)) add(tag)
                }
            }
        }

        internal fun extractArtistTokens(rawArtist: String): List<String> =
            rawArtist.split('/', '、', ',', '，', ';', '；', '&', '+')
                .map { normalizeMatchTitle(it) }
                .filter { it.isNotBlank() }
                .distinct()

        internal fun buildFallbackQueries(target: Song): List<String> {
            val full = "${target.name} ${target.artist}".trim()
            if (full.isBlank()) return emptyList()
            val cleanTitle = target.name
                .replace(Regex("""\([^)]*\)|（[^）]*）|\[[^]]*]"""), " ")
                .replace(FEAT_TAIL_RE, " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            val primaryArtist = target.artist
                .split('/', '、', ',', '，', ';', '；', '&', '+')
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                .orEmpty()
            val simplified = "$cleanTitle $primaryArtist".trim()
            return buildList {
                add(full)
                if (simplified.isNotBlank() && !simplified.equals(full, ignoreCase = true)) {
                    add(simplified)
                }
            }
        }

        internal fun normalizeMatchTitle(raw: String): String =
            raw.lowercase()
                .replace(Regex("\\([^)]*\\)|（[^）]*）|\\[[^]]*]"), "")
                .replace(Regex("[^\\p{L}\\p{Nd}]"), "")

        internal fun durationCompatible(targetSeconds: Int, candidateSeconds: Int): Boolean {
            if (targetSeconds <= 0 || candidateSeconds <= 0) return true
            val tolerance = maxOf(15, (targetSeconds * 0.12).toInt())
            return abs(targetSeconds - candidateSeconds) <= tolerance
        }

        internal fun selectFallbackCandidate(target: Song, candidates: List<Song>): Song? {
            val tName = normalizeMatchTitle(target.name)
            if (tName.isBlank()) return null
            val targetVariants = detectedVariantTags(target.name)
            val targetArtists = extractArtistTokens(target.artist)
            val primaryArtist = targetArtists.firstOrNull().orEmpty()

            var bestSong: Song? = null
            var bestScore = Int.MIN_VALUE

            for (c in candidates) {
                val cn = normalizeMatchTitle(c.name)
                if (cn.isBlank() || !(cn.contains(tName) || tName.contains(cn))) continue
                if (!durationCompatible(target.duration, c.duration)) continue

                val candVariants = detectedVariantTags(c.name)
                val extraUnwantedVariants = candVariants - targetVariants
                if (extraUnwantedVariants.any { it !in SOFT_VARIANT_TAGS }) continue

                var score = if (cn == tName) 100 else 40
                if (extraUnwantedVariants.isNotEmpty()) {
                    score -= 90 * extraUnwantedVariants.size
                } else if (targetVariants.isNotEmpty() && candVariants == targetVariants) {
                    score += 25
                }

                val candArtists = extractArtistTokens(c.artist)
                if (targetArtists.isNotEmpty() && candArtists.isNotEmpty()) {
                    val primaryMatched = primaryArtist.isNotEmpty() && candArtists.any { ca ->
                        ca == primaryArtist || ca.contains(primaryArtist) || primaryArtist.contains(ca)
                    }
                    val anyOverlap = candArtists.any { ca ->
                        targetArtists.any { ta -> ca == ta || ca.contains(ta) || ta.contains(ca) }
                    }
                    score += when {
                        primaryMatched -> 80
                        anyOverlap -> 50
                        else -> -25
                    }
                }

                if (target.duration > 0 && c.duration > 0) {
                    val diff = abs(target.duration - c.duration)
                    score += (30 - diff.coerceAtMost(30))
                }

                if (score > bestScore) {
                    bestScore = score
                    bestSong = c
                }
            }
            return bestSong
        }

        internal fun <T> interleaveResults(lists: List<List<T>>): List<T> {
            val maxLen = lists.maxOfOrNull { it.size } ?: 0
            if (maxLen == 0) return emptyList()
            val out = ArrayList<T>(lists.sumOf { it.size })
            for (i in 0 until maxLen) {
                for (list in lists) {
                    if (i < list.size) out.add(list[i])
                }
            }
            return out
        }
    }
}
