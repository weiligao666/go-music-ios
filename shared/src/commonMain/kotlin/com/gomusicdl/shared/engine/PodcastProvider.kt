package com.gomusicdl.shared.engine

import com.gomusicdl.shared.data.AppRepository
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.platform.HttpIoException
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.PlatformHttp
import com.gomusicdl.shared.platform.PlatformHttpRequest
import com.gomusicdl.shared.platform.PlatformLock
import com.gomusicdl.shared.platform.PlatformTime
import com.gomusicdl.shared.platform.runBlockingIo
import com.gomusicdl.shared.platform.withLock
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class CuratedPodcast(
    val id: String,
    val name: String,
    val author: String,
    val feedUrl: String,
    val cover: String,
    val categoryId: String,
    val levelTag: String,
    val description: String,
    val itunesId: String = "",
    val hasNativeSubtitles: Boolean = false,
)

/**
 * Multiplatform English Podcast & Listening Provider:
 * - Fast Apple Podcasts Episode Lookup API (`~400ms` JSON fast-path) + Streaming RSS Prefix Reader
 * - Unwraps blocked/slow analytics redirect prefixes (`podtrac.com`, `swap.fm`, `adbarker.com`, etc.)
 *   directly to the underlying audio CDN with automatic fallback on refresh
 * - Podcasting 2.0 `<podcast:transcript>` (SRT / WebVTT / JSON / plain), TED official HLS + bilingual VTT,
 *   VOA article extraction, and sentence-level spoken notes ready for EN+ZH bilingual synced display
 */
class PodcastProvider : MusicProvider {

    override val source: MusicSource = MusicSource.PODCAST

    private val feedCache = TimedLruCache<String, Pair<Playlist, List<Song>>>(
        maxEntries = 24,
        ttlMs = FEED_CACHE_TTL_MS,
    )

    private val transcriptCache = TimedLruCache<String, ParsedLyrics>(
        maxEntries = 24,
        ttlMs = TRANSCRIPT_CACHE_TTL_MS,
    )

    private val inFlightLock = PlatformLock()
    private val inFlightFeeds = HashMap<String, CompletableDeferred<Pair<Playlist, List<Song>>?>>()

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()
        val fetchLimit = (limit * page).coerceIn(10, 80)
        val url = "https://itunes.apple.com/search?media=podcast&entity=podcastEpisode&limit=$fetchLimit&term=${encodeUrl(q)}"
        val root = runCatching { JSONObject(fastGetString(url)) }.getOrNull()
            ?: return emptyList()
        val results = root.optJSONArray("results") ?: return emptyList()
        val startIdx = ((page - 1).coerceAtLeast(0)) * limit
        if (startIdx >= results.length()) return emptyList()
        val out = mutableListOf<Song>()
        for (i in startIdx until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val song = parseAppleEpisodeItem(item, fallbackShowName = "", fallbackAuthor = "", fallbackCover = "")
                ?: continue
            out.add(song)
            if (out.size >= limit) break
        }
        return out
    }

    override fun searchPlaylists(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()
        val fetchLimit = (limit * page).coerceIn(10, 60)
        val url = "https://itunes.apple.com/search?media=podcast&entity=podcast&limit=$fetchLimit&term=${encodeUrl(q)}"
        val root = runCatching { JSONObject(fastGetString(url)) }.getOrNull()
            ?: return emptyList()
        val results = root.optJSONArray("results") ?: return emptyList()
        val startIdx = ((page - 1).coerceAtLeast(0)) * limit
        if (startIdx >= results.length()) return emptyList()
        val out = mutableListOf<Playlist>()
        for (i in startIdx until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val feedUrl = item.str("feedUrl").ensureHttps()
            val itunesId = item.str("collectionId")
            if (feedUrl.isBlank() && itunesId.isBlank()) continue
            val name = item.str("collectionName").ifBlank { item.str("trackName") }
            if (name.isBlank()) continue
            val author = item.str("artistName")
            val cover = item.firstStr("artworkUrl600", "artworkUrl100").ensureHttps()
            val trackCount = item.optInt("trackCount", 0)
            val genre = item.str("primaryGenreName")
            if (itunesId.isNotBlank() && feedUrl.isNotBlank()) {
                rememberItunesFeedMapping(itunesId, feedUrl)
            }
            val effectiveId = feedUrl.ifBlank { "https://podcasts.apple.com/us/podcast/id$itunesId" }
            out.add(
                Playlist(
                    id = effectiveId,
                    name = name,
                    cover = cover,
                    trackCount = trackCount,
                    creator = author,
                    description = if (genre.isNotBlank()) "$genre · Apple Podcasts" else "Apple Podcasts",
                    source = source.id,
                    link = item.str("collectionViewUrl").ifBlank { effectiveId },
                    extra = buildMap {
                        if (feedUrl.isNotBlank()) put(EXTRA_FEED_URL, feedUrl)
                        if (itunesId.isNotBlank()) put(EXTRA_ITUNES_ID, itunesId)
                    },
                )
            )
            if (out.size >= limit) break
        }
        return out
    }

    override fun getTopLists(): List<TopList> {
        return CURATED_PODCASTS.map { item ->
            if (item.itunesId.isNotBlank()) {
                rememberItunesFeedMapping(item.itunesId, item.feedUrl)
            }
            TopList(
                id = item.feedUrl,
                name = item.name,
                cover = item.cover,
                description = item.description,
                updateFrequency = item.levelTag,
                source = source.id,
                link = item.feedUrl,
                group = item.categoryId,
                extra = buildMap {
                    put(EXTRA_FEED_URL, item.feedUrl)
                    put("presetId", item.id)
                    if (item.itunesId.isNotBlank()) put(EXTRA_ITUNES_ID, item.itunesId)
                },
            )
        }
    }

    override fun getTopListSongs(topListId: String, limit: Int): List<Song> {
        val detail = getPlaylistDetail(topListId) ?: return emptyList()
        return detail.second.take(limit.coerceIn(1, MAX_EPISODES))
    }

    override fun getPlaylistCategories(): List<PlaylistCategory> {
        return CATEGORIES.map { (id, label) ->
            val count = when (id) {
                CAT_ALL -> CURATED_PODCASTS.size
                CAT_SYNCED -> CURATED_PODCASTS.count { it.hasNativeSubtitles }
                else -> CURATED_PODCASTS.count { it.categoryId == id }
            }
            PlaylistCategory(
                id = id,
                name = label,
                source = source.id,
                count = count,
                hot = id == CAT_SYNCED || id == CAT_BEGINNER || id == CAT_DAILY,
            )
        }
    }

    override fun getCategoryPlaylists(categoryId: String, page: Int, limit: Int): List<Playlist> {
        if (page > 1) return emptyList()
        val list = when {
            categoryId.isBlank() || categoryId == CAT_ALL -> CURATED_PODCASTS
            categoryId == CAT_SYNCED -> CURATED_PODCASTS.filter { it.hasNativeSubtitles }
            else -> CURATED_PODCASTS.filter { it.categoryId == categoryId }
        }
        return list.take(limit).map { item ->
            if (item.itunesId.isNotBlank()) {
                rememberItunesFeedMapping(item.itunesId, item.feedUrl)
            }
            Playlist(
                id = item.feedUrl,
                name = item.name,
                cover = item.cover,
                creator = "${item.author} · ${item.levelTag}",
                description = item.description,
                source = source.id,
                link = item.feedUrl,
                extra = buildMap {
                    put(EXTRA_FEED_URL, item.feedUrl)
                    put("presetId", item.id)
                    if (item.itunesId.isNotBlank()) put(EXTRA_ITUNES_ID, item.itunesId)
                },
            )
        }
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val raw = playlistId.trim()
        if (raw.isEmpty()) return null

        val preset = CURATED_PODCASTS.firstOrNull {
            it.id.equals(raw, ignoreCase = true) ||
                it.feedUrl.equals(raw, ignoreCase = true) ||
                (it.itunesId.isNotBlank() && it.itunesId == raw)
        }
        val directAppleId = preset?.itunesId?.takeIf { it.isNotBlank() }
            ?: extractApplePodcastId(raw)
            ?: raw.takeIf { it.all(Char::isDigit) && it.length in 5..14 }
            ?: lookupCachedItunesIdForFeed(raw)

        val canonicalKey = (preset?.feedUrl ?: raw).lowercase()
        feedCache.get(canonicalKey)?.let { return it }
        readDiskFeedCache(canonicalKey, allowStale = false)?.let { cached ->
            feedCache.put(canonicalKey, cached)
            return cached
        }

        var isOwner = false
        val deferred = inFlightLock.withLock {
            val existing = inFlightFeeds[canonicalKey]
            if (existing != null) {
                existing
            } else {
                isOwner = true
                CompletableDeferred<Pair<Playlist, List<Song>>?>().also { inFlightFeeds[canonicalKey] = it }
            }
        }

        if (!isOwner) {
            return runBlockingIo {
                withTimeoutOrNull(14_000L) { deferred.await() }
            } ?: readDiskFeedCache(canonicalKey, allowStale = true)
        }

        return try {
            val result = fetchPlaylistDetailRace(
                raw = raw,
                canonicalKey = canonicalKey,
                preset = preset,
                directAppleId = directAppleId,
            )
            val effective = result ?: readDiskFeedCache(canonicalKey, allowStale = true)
            deferred.complete(effective)
            effective
        } catch (_: Throwable) {
            deferred.complete(null)
            readDiskFeedCache(canonicalKey, allowStale = true)
        } finally {
            inFlightLock.withLock {
                if (inFlightFeeds[canonicalKey] === deferred) {
                    inFlightFeeds.remove(canonicalKey)
                }
            }
        }
    }

    private fun fetchPlaylistDetailRace(
        raw: String,
        canonicalKey: String,
        preset: CuratedPodcast?,
        directAppleId: String?,
    ): Pair<Playlist, List<Song>>? {
        val knownFeedUrl = preset?.feedUrl
            ?: raw.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?.takeUnless { extractApplePodcastId(it) != null }
            ?: directAppleId?.let { lookupCachedFeedForItunesId(it) }

        val preferRss = preset?.hasNativeSubtitles == true

        if (!directAppleId.isNullOrBlank() && !knownFeedUrl.isNullOrBlank()) {
            return runBlockingIo {
                val channel = Channel<Pair<String, Pair<Playlist, List<Song>>?>>(Channel.UNLIMITED)
                val appleJob = launch {
                    val res = fetchEpisodesViaAppleLookup(directAppleId, knownFeedUrl, preset)
                    channel.trySend("apple" to res)
                }
                val rssJob = launch {
                    val res = fetchAndParseRssFeed(knownFeedUrl, preset)
                    if (res != null && res.second.isNotEmpty()) {
                        cacheFeedResult(canonicalKey, res)
                        cacheFeedResult(knownFeedUrl.lowercase(), res)
                    }
                    channel.trySend("rss" to res)
                }

                var appleWinner: Pair<Playlist, List<Song>>? = null
                var rssWinner: Pair<Playlist, List<Song>>? = null
                var completed = 0

                withTimeoutOrNull(11_000L) {
                    while (completed < 2) {
                        val (tag, res) = channel.receive()
                        completed++
                        if (tag == "rss" && res != null && res.second.isNotEmpty()) {
                            rssWinner = res
                            break
                        }
                        if (tag == "apple" && res != null && res.second.isNotEmpty()) {
                            appleWinner = res
                            if (!preferRss) {
                                break
                            } else if (completed < 2) {
                                // Give RSS a 1200ms grace window on native-subtitle feeds
                                val second = withTimeoutOrNull(1_200L) { channel.receive() }
                                if (second != null) {
                                    completed++
                                    if (second.first == "rss" && second.second?.second?.isNotEmpty() == true) {
                                        rssWinner = second.second
                                    }
                                }
                                break
                            }
                        }
                    }
                }

                val finalRss = rssWinner
                if (finalRss != null) {
                    appleJob.cancel()
                    channel.close()
                    cacheFeedResult(canonicalKey, finalRss)
                    cacheFeedResult(knownFeedUrl.lowercase(), finalRss)
                    return@runBlockingIo finalRss
                }

                val finalApple = appleWinner
                if (finalApple != null) {
                    if (!preferRss) {
                        rssJob.cancel()
                    }
                    cacheFeedResult(canonicalKey, finalApple)
                    if (!finalApple.first.id.equals(canonicalKey, ignoreCase = true)) {
                        cacheFeedResult(finalApple.first.id.lowercase(), finalApple)
                    }
                    return@runBlockingIo finalApple
                }

                appleJob.cancel()
                rssJob.cancel()
                channel.close()
                null
            }
        }

        if (!directAppleId.isNullOrBlank()) {
            val fromApple = fetchEpisodesViaAppleLookup(
                collectionId = directAppleId,
                fallbackFeedUrl = "",
                preset = preset,
            )
            if (fromApple != null && fromApple.second.isNotEmpty()) {
                cacheFeedResult(canonicalKey, fromApple)
                if (!fromApple.first.id.equals(canonicalKey, ignoreCase = true)) {
                    cacheFeedResult(fromApple.first.id.lowercase(), fromApple)
                }
                return fromApple
            }
        }

        val feedUrl = knownFeedUrl ?: resolveFeedUrl(raw)
        if (!feedUrl.isNullOrBlank()) {
            val parsed = fetchAndParseRssFeed(feedUrl, preset)
            if (parsed != null && parsed.second.isNotEmpty()) {
                cacheFeedResult(canonicalKey, parsed)
                cacheFeedResult(feedUrl.lowercase(), parsed)
                return parsed
            }
        }
        return null
    }

    private fun fetchAndParseRssFeed(
        feedUrl: String,
        preset: CuratedPodcast?,
    ): Pair<Playlist, List<Song>>? {
        val xmlPrefix = runCatching {
            fetchRssPrefix(feedUrl, maxBytes = MAX_RSS_PREFIX_BYTES)
        }.getOrNull().orEmpty()
        return parseRssFeed(
            xml = xmlPrefix,
            feedUrl = feedUrl,
            fallbackTitle = preset?.name.orEmpty(),
            fallbackAuthor = preset?.author.orEmpty(),
            fallbackCover = preset?.cover.orEmpty(),
            maxEpisodes = MAX_EPISODES,
        )
    }

    private fun lookupRssEpisodeMatch(song: Song): Song? {
        val feedUrl = song.extra[EXTRA_FEED_URL].orEmpty()
        if (feedUrl.isBlank()) return null
        val cachedEpisodes = feedCache.get(feedUrl.lowercase())?.second
        val episodes = cachedEpisodes?.takeIf { list ->
            list.any {
                it.extra[EXTRA_TRANSCRIPT_URL].orEmpty().isNotBlank() ||
                    it.link.contains("go.ted.com/", true) ||
                    it.link.contains("ted.com/talks/", true)
            }
        } ?: runCatching {
            val xml = fetchRssPrefix(feedUrl, maxBytes = 120_000, timeoutMs = 3_500L)
            parseRssFeed(xml, feedUrl, maxEpisodes = 16)?.second
        }.getOrNull().orEmpty()
        return episodes.firstOrNull {
            it.id == song.id ||
                it.name.equals(song.name, ignoreCase = true) ||
                unwrapPodcastTrackingUrl(it.url).equals(unwrapPodcastTrackingUrl(song.url), ignoreCase = true)
        }
    }

    override fun resolveStream(song: Song, quality: AudioQuality, forceRefresh: Boolean): ResolvedStream? {
        if (!forceRefresh && TedPodcastResolver.isTedEpisode(song)) {
            val tedMedia = TedPodcastResolver.resolveTalkMedia(song) {
                lookupRssEpisodeMatch(song)?.link
            }
            if (tedMedia != null && tedMedia.hlsAudioUrl.startsWith("http")) {
                val fallbackDirect = song.url.trim().ensureHttps().takeIf { it.startsWith("http") }
                return ResolvedStream(
                    url = tedMedia.hlsAudioUrl,
                    ext = "m3u8",
                    bitrate = 128,
                    size = 0L,
                    headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
                    backupUrls = listOfNotNull(fallbackDirect?.let(::unwrapPodcastTrackingUrl)),
                )
            }
        }

        val rawOriginalUrl = song.extra[EXTRA_RAW_AUDIO_URL].orEmpty().trim().ensureHttps()
        val primaryUrl = song.url.trim().ensureHttps()
        val chosenUrl = when {
            forceRefresh && rawOriginalUrl.startsWith("http") && rawOriginalUrl != primaryUrl -> rawOriginalUrl
            primaryUrl.startsWith("http") -> unwrapPodcastTrackingUrl(primaryUrl)
            else -> ""
        }
        if (chosenUrl.startsWith("http://") || chosenUrl.startsWith("https://")) {
            val backups = if (rawOriginalUrl.startsWith("http") && rawOriginalUrl != chosenUrl) {
                listOf(rawOriginalUrl)
            } else {
                emptyList()
            }
            return ResolvedStream(
                url = chosenUrl,
                ext = inferExtFromUrl(chosenUrl, song.ext.ifBlank { "mp3" }),
                bitrate = song.bitrate,
                size = song.size,
                headers = mapOf("User-Agent" to HttpClientFactory.UA_ANDROID_SEARCH),
                backupUrls = backups,
            )
        }
        val feedUrl = song.extra[EXTRA_FEED_URL].orEmpty()
        if (feedUrl.isBlank()) return null
        val (_, episodes) = getPlaylistDetail(feedUrl) ?: return null
        val match = episodes.firstOrNull { it.id == song.id }
            ?: episodes.firstOrNull { it.name.equals(song.name, ignoreCase = true) }
            ?: return null
        val resolved = unwrapPodcastTrackingUrl(match.url.trim().ensureHttps())
        if (resolved.isBlank()) return null
        return ResolvedStream(
            url = resolved,
            ext = inferExtFromUrl(resolved, match.ext.ifBlank { "mp3" }),
            bitrate = match.bitrate,
            size = match.size,
            headers = mapOf("User-Agent" to HttpClientFactory.UA_ANDROID_SEARCH),
        )
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        transcriptCache.get(song.uniqueKey)?.let { return it }

        if (TedPodcastResolver.isTedEpisode(song)) {
            val tedMedia = TedPodcastResolver.resolveTalkMedia(song) {
                lookupRssEpisodeMatch(song)?.link
            }
            if (tedMedia != null) {
                val tedLyrics = TedPodcastResolver.fetchBilingualLyrics(tedMedia)
                if (tedLyrics != null && !tedLyrics.isEmpty) {
                    transcriptCache.put(song.uniqueKey, tedLyrics)
                    return tedLyrics
                }
            }
        }

        var transcriptUrl = song.extra[EXTRA_TRANSCRIPT_URL].orEmpty().ensureHttps()
        var transcriptType = song.extra[EXTRA_TRANSCRIPT_TYPE].orEmpty()
        var transcriptZhUrl = song.extra[EXTRA_TRANSCRIPT_ZH_URL].orEmpty().ensureHttps()
        var transcriptZhType = song.extra[EXTRA_TRANSCRIPT_ZH_TYPE].orEmpty()
        var shownotes = episodeNotesCache.get(song.uniqueKey)
            ?.takeIf { it.length >= song.extra[EXTRA_SHOWNOTES].orEmpty().length }
            ?: song.extra[EXTRA_SHOWNOTES].orEmpty()
        var durationSec = song.duration

        if (transcriptUrl.isBlank()) {
            val feedUrl = song.extra[EXTRA_FEED_URL].orEmpty()
            val shouldProbeRss = feedUrl.isNotBlank() && (
                shownotes.length < 160 ||
                    CURATED_PODCASTS.any { it.hasNativeSubtitles && it.feedUrl.equals(feedUrl, ignoreCase = true) } ||
                    feedCache.get(feedUrl.lowercase()) != null
                )
            if (shouldProbeRss) {
                val matched = lookupRssEpisodeMatch(song)
                if (matched != null) {
                    transcriptUrl = matched.extra[EXTRA_TRANSCRIPT_URL].orEmpty().ensureHttps()
                    transcriptType = matched.extra[EXTRA_TRANSCRIPT_TYPE].orEmpty()
                    transcriptZhUrl = matched.extra[EXTRA_TRANSCRIPT_ZH_URL].orEmpty().ensureHttps()
                    transcriptZhType = matched.extra[EXTRA_TRANSCRIPT_ZH_TYPE].orEmpty()
                    val candidateNotes = episodeNotesCache.get(matched.uniqueKey)
                        .orEmpty()
                        .ifBlank { matched.extra[EXTRA_SHOWNOTES].orEmpty() }
                    if (candidateNotes.length > shownotes.length) {
                        shownotes = candidateNotes
                    }
                    if (durationSec <= 0) durationSec = matched.duration
                }
            }
        }

        if (transcriptUrl.isNotBlank()) {
            val fetched = runBlockingIo {
                val zhJob = if (transcriptZhUrl.isNotBlank()) {
                    async { runCatching { fastGetString(transcriptZhUrl) }.getOrNull().orEmpty() }
                } else null
                val rawTranscript = runCatching { fastGetString(transcriptUrl) }.getOrNull().orEmpty()
                if (rawTranscript.isBlank()) {
                    zhJob?.cancel()
                    return@runBlockingIo null
                }
                val parsed = LyricParser.parsePodcastTranscript(rawTranscript, transcriptType, durationSec)
                if (parsed.isEmpty) {
                    zhJob?.cancel()
                    return@runBlockingIo null
                }
                if (parsed.isTimed && zhJob != null) {
                    val rawZh = withTimeoutOrNull(4_500L) { zhJob.await() }.orEmpty()
                    val zhParsed = if (rawZh.isNotBlank()) {
                        LyricParser.parsePodcastTranscript(rawZh, transcriptZhType, durationSec)
                    } else ParsedLyrics()
                    if (zhParsed.isTimed && !zhParsed.isEmpty) {
                        val merged = LyricParser.mergeBilingualTimedLines(parsed.lines, zhParsed.lines)
                        ParsedLyrics(lines = merged, rawLrc = LyricParser.exportStandardLrc(merged), isTimed = true)
                    } else parsed
                } else {
                    zhJob?.cancel()
                    parsed
                }
            }
            if (fetched != null && !fetched.isEmpty) {
                transcriptCache.put(song.uniqueKey, fetched)
                return fetched
            }
        }

        if (shownotes.length < 80 && song.link.contains("voanews.com/a/", ignoreCase = true)) {
            val voaScript = fetchVoaArticleTranscript(song.link)
            if (voaScript.isNotBlank()) {
                shownotes = voaScript
                episodeNotesCache.put(song.uniqueKey, voaScript)
            }
        }

        if (shownotes.isNotBlank()) {
            val notes = LyricParser.parsePlainTextAsLyrics(shownotes, durationSec)
            if (!notes.isEmpty) {
                transcriptCache.put(song.uniqueKey, notes)
                return notes
            }
        }
        return ParsedLyrics()
    }

    suspend fun prewarmTopCurated(count: Int = 2) {
        var warmed = 0
        for (item in CURATED_PODCASTS) {
            if (warmed >= count) break
            val key = item.feedUrl.lowercase()
            if (feedCache.get(key) != null || readDiskFeedCache(key, allowStale = false) != null) continue
            runCatching { getPlaylistDetail(item.feedUrl) }
            warmed++
            if (warmed < count) {
                delay(400L)
            }
        }
    }

    fun resolveFeedUrl(input: String): String? {
        val raw = input.trim()
        if (raw.isEmpty()) return null

        CURATED_PODCASTS.firstOrNull {
            it.id.equals(raw, ignoreCase = true) ||
                it.feedUrl.equals(raw, ignoreCase = true) ||
                (it.itunesId.isNotBlank() && it.itunesId == raw)
        }?.let { return it.feedUrl }

        extractApplePodcastId(raw)?.let { collectionId ->
            return lookupApplePodcastFeedUrl(collectionId)
        }

        if (raw.all { it.isDigit() } && raw.length in 5..14) {
            return lookupApplePodcastFeedUrl(raw)
        }

        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        return null
    }

    private fun lookupApplePodcastFeedUrl(collectionId: String): String? {
        lookupCachedFeedForItunesId(collectionId)?.let { return it }
        val url = "https://itunes.apple.com/lookup?id=$collectionId&entity=podcast"
        val root = runCatching { JSONObject(fastGetString(url)) }.getOrNull()
            ?: return null
        val results = root.optJSONArray("results") ?: return null
        for (i in 0 until results.length()) {
            val feed = results.optJSONObject(i)?.str("feedUrl")?.ensureHttps().orEmpty()
            if (feed.startsWith("http")) {
                rememberItunesFeedMapping(collectionId, feed)
                return feed
            }
        }
        return null
    }

    private fun fetchEpisodesViaAppleLookup(
        collectionId: String,
        fallbackFeedUrl: String,
        preset: CuratedPodcast?,
    ): Pair<Playlist, List<Song>>? = runCatching {
        val url = "https://itunes.apple.com/lookup?id=$collectionId&entity=podcastEpisode&limit=$APPLE_LOOKUP_EPISODE_LIMIT"
        val root = JSONObject(fastGetString(url))
        val results = root.optJSONArray("results") ?: return null
        if (results.length() == 0) return null

        var showObj: JSONObject? = null
        val episodes = mutableListOf<Song>()
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            val wrapper = obj.str("wrapperType")
            val kind = obj.str("kind")
            if (showObj == null && (kind == "podcast" || wrapper == "track")) {
                showObj = obj
                continue
            }
            if (wrapper == "podcastEpisode" || kind == "podcast-episode" || obj.has("episodeUrl")) {
                val showTitle = showObj?.str("collectionName").orEmpty().ifBlank { preset?.name.orEmpty() }
                val showAuthor = showObj?.str("artistName").orEmpty().ifBlank { preset?.author.orEmpty() }
                val showCover = showObj?.firstStr("artworkUrl600", "artworkUrl100").orEmpty()
                    .ifBlank { preset?.cover.orEmpty() }
                    .ensureHttps()
                val song = parseAppleEpisodeItem(
                    item = obj,
                    fallbackShowName = showTitle,
                    fallbackAuthor = showAuthor,
                    fallbackCover = showCover,
                    fallbackFeedUrl = showObj?.str("feedUrl").orEmpty().ifBlank { fallbackFeedUrl },
                )
                if (song != null) episodes.add(song)
            }
        }
        if (episodes.isEmpty()) return null

        val resolvedFeed = showObj?.str("feedUrl").orEmpty().ensureHttps()
            .ifBlank { fallbackFeedUrl.ensureHttps() }
            .ifBlank { "https://podcasts.apple.com/us/podcast/id$collectionId" }
        if (resolvedFeed.startsWith("http")) {
            rememberItunesFeedMapping(collectionId, resolvedFeed)
        }
        val title = showObj?.str("collectionName").orEmpty().ifBlank { preset?.name.orEmpty() }.ifBlank { "英文播客" }
        val creator = showObj?.str("artistName").orEmpty().ifBlank { preset?.author.orEmpty() }
        val cover = preset?.cover.orEmpty()
            .ifBlank { showObj?.firstStr("artworkUrl600", "artworkUrl100").orEmpty() }
            .ensureHttps()
        val desc = preset?.description.orEmpty()
            .ifBlank { showObj?.str("primaryGenreName")?.let { "$it · Apple Podcasts" }.orEmpty() }

        val playlist = Playlist(
            id = resolvedFeed,
            name = title,
            cover = cover,
            trackCount = episodes.size,
            creator = creator,
            description = desc,
            source = MusicSource.PODCAST.id,
            link = showObj?.str("collectionViewUrl").orEmpty().ifBlank { resolvedFeed },
            extra = buildMap {
                put(EXTRA_FEED_URL, resolvedFeed)
                put(EXTRA_ITUNES_ID, collectionId)
            },
        )
        playlist to episodes
    }.getOrNull()

    private fun parseAppleEpisodeItem(
        item: JSONObject,
        fallbackShowName: String,
        fallbackAuthor: String,
        fallbackCover: String,
        fallbackFeedUrl: String = "",
    ): Song? {
        val rawEpisodeUrl = item.str("episodeUrl").ifBlank { item.str("previewUrl") }.ensureHttps()
        if (rawEpisodeUrl.isBlank()) return null
        val cleanAudioUrl = unwrapPodcastTrackingUrl(rawEpisodeUrl)
        val trackName = item.str("trackName").trim()
        if (trackName.isBlank()) return null
        val showName = item.str("collectionName").ifBlank { fallbackShowName }
        val artist = item.str("artistName").ifBlank { fallbackAuthor }.ifBlank { showName }
        val cover = item.firstStr("artworkUrl600", "artworkUrl160", "artworkUrl100")
            .ifBlank { fallbackCover }
            .ensureHttps()
        val durationSec = (item.optLong("trackTimeMillis", 0L) / 1000L).toInt().coerceAtLeast(0)
        val trackId = item.str("trackId").ifBlank { stableEpisodeId(rawEpisodeUrl, trackName) }
        val feedUrl = item.str("feedUrl").ifBlank { fallbackFeedUrl }.ensureHttps()
        val desc = item.str("description").ifBlank { item.str("shortDescription") }
        val ext = inferExtFromUrl(cleanAudioUrl, item.str("episodeFileExtension").ifBlank { "mp3" })
        val releaseDate = item.str("releaseDate")

        val extra = buildMap {
            if (feedUrl.isNotBlank()) put(EXTRA_FEED_URL, feedUrl)
            if (rawEpisodeUrl != cleanAudioUrl) put(EXTRA_RAW_AUDIO_URL, rawEpisodeUrl)
            if (desc.isNotBlank()) put(EXTRA_SHOWNOTES, desc.take(INLINE_SHOWNOTES_CHARS))
            if (releaseDate.isNotBlank()) put(EXTRA_PUB_DATE, releaseDate.take(10))
        }
        val song = Song(
            id = trackId,
            name = trackName,
            artist = artist.ifBlank { "Podcast" },
            album = showName,
            duration = durationSec,
            source = MusicSource.PODCAST.id,
            url = cleanAudioUrl,
            ext = ext,
            cover = cover,
            link = item.str("trackViewUrl").ifBlank { feedUrl },
            extra = extra,
        )
        if (desc.isNotBlank()) {
            episodeNotesCache.put(song.uniqueKey, desc.take(MAX_SHOWNOTES_CHARS))
        }
        return song
    }

    private fun cacheFeedResult(key: String, value: Pair<Playlist, List<Song>>) {
        feedCache.put(key, value)
        writeDiskFeedCache(key, value)
    }

    companion object {
        const val EXTRA_FEED_URL = "feedUrl"
        const val EXTRA_ITUNES_ID = "itunesId"
        const val EXTRA_RAW_AUDIO_URL = "rawAudioUrl"
        const val EXTRA_TRANSCRIPT_URL = "transcriptUrl"
        const val EXTRA_TRANSCRIPT_TYPE = "transcriptType"
        const val EXTRA_TRANSCRIPT_ZH_URL = "transcriptZhUrl"
        const val EXTRA_TRANSCRIPT_ZH_TYPE = "transcriptZhType"
        const val EXTRA_SHOWNOTES = "shownotes"
        const val EXTRA_PUB_DATE = "pubDate"

        private const val CAT_ALL = "all"
        private const val CAT_SYNCED = "synced"
        private const val CAT_BEGINNER = "beginner"
        private const val CAT_DAILY = "daily"
        private const val CAT_TALKS = "talks"
        private const val CAT_NEWS = "news"
        private const val CAT_TECH = "tech"

        private const val MAX_EPISODES = 40
        private const val APPLE_LOOKUP_EPISODE_LIMIT = 24
        private const val MAX_RSS_PREFIX_BYTES = 280 * 1024
        private const val MAX_SHOWNOTES_CHARS = 12_000
        private const val INLINE_SHOWNOTES_CHARS = 2_400
        private const val FEED_CACHE_TTL_MS = 30 * 60_000L
        private const val DISK_FEED_FRESH_TTL_MS = 2 * 60 * 60_000L
        private const val TRANSCRIPT_CACHE_TTL_MS = 30 * 60_000L

        private val PODCAST_HEADERS = mapOf(
            "User-Agent" to HttpClientFactory.UA_ANDROID_SEARCH,
            "Accept" to "application/json, application/rss+xml, application/xml, text/xml, */*",
        )

        private val episodeNotesCache = TimedLruCache<String, String>(
            maxEntries = 320,
            ttlMs = 2 * 60 * 60_000L,
        )

        private val mapLock = PlatformLock()
        private val itunesToFeedMap = HashMap<String, String>()
        private val feedToItunesMap = HashMap<String, String>()

        @Volatile
        private var diskCacheDir: KmpFile? = null

        fun initDiskCache(cacheRoot: KmpFile) {
            val dir = cacheRoot.child("podcast_feeds_v1")
            runCatching { dir.mkdirs() }
            diskCacheDir = dir
        }

        fun rememberItunesFeedMapping(itunesId: String, feedUrl: String) {
            if (itunesId.isNotBlank() && feedUrl.isNotBlank()) {
                mapLock.withLock {
                    itunesToFeedMap[itunesId] = feedUrl
                    feedToItunesMap[feedUrl.lowercase()] = itunesId
                }
            }
        }

        private fun lookupCachedFeedForItunesId(itunesId: String): String? =
            mapLock.withLock { itunesToFeedMap[itunesId] }

        private fun lookupCachedItunesIdForFeed(feedUrl: String): String? =
            mapLock.withLock { feedToItunesMap[feedUrl.trim().lowercase()] }

        private val APPLE_PODCAST_ID_RE = Regex(
            "podcasts\\.apple\\.com/(?:[a-z]{2}/)?podcast/(?:[^/?#]+/)?id(\\d+)",
            RegexOption.IGNORE_CASE,
        )
        private val RSS_URL_HINT_RE = Regex(
            "(\\.rss|\\.xml|/rss\\b|/feed\\b|feeds\\.|rss\\.|megaphone\\.fm|simplecast\\.com|libsyn\\.com|acast\\.com|anchor\\.fm|transistor\\.fm|podbean\\.com|buzzsprout\\.com|audioboom\\.com|spreaker\\.com|files\\.bbci\\.co\\.uk|feeds\\.npr\\.org|voanews\\.com/podcast)",
            RegexOption.IGNORE_CASE,
        )
        private val TRACKER_PREFIX_PATTERNS = listOf(
            Regex("^https?://(?:www\\.|dts\\.)?podtrac\\.com/(?:pts/)?redirect\\.[A-Za-z0-9]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://play\\.podtrac\\.com/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://prfx\\.byspotify\\.com/e/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://pdst\\.fm/e/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://pfx\\.vpixl\\.com/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://pscrb\\.fm/rss/p/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://chtbl\\.com/track/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://(?:www\\.)?mgln\\.ai/(?:e|track)/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://tracking\\.swap\\.fm/track/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://op3\\.dev/e(?:,[^/]+)?/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://p\\.podderapp\\.com/\\d+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://rss\\.pdrl\\.fm/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://claritaspod\\.com/measure/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://adbarker\\.com/stream/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://chrt\\.fm/track/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://(?:verifi\\.)?podscribe\\.com/rss/p/(?:https?://)?", RegexOption.IGNORE_CASE),
            Regex("^https?://arttrk\\.com/p/[^/]+/(?:https?://)?", RegexOption.IGNORE_CASE),
        )
        private val URL_ENCODED_TAIL_RE = Regex("https?%3A%2F%2F.+", RegexOption.IGNORE_CASE)
        private val ITEM_BLOCK_RE = Regex("<item\\b[^>]*>([\\s\\S]*?)</item>", RegexOption.IGNORE_CASE)
        private val ENCLOSURE_TAG_RE = Regex("<enclosure\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
        private val TRANSCRIPT_TAG_RE = Regex("<podcast:transcript\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
        private val ITUNES_IMAGE_RE = Regex("<itunes:image\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
        private val MEDIA_THUMB_RE = Regex("<media:(?:thumbnail|content)\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
        private val CHANNEL_IMAGE_URL_RE = Regex("<image\\b[^>]*>[\\s\\S]*?<url\\b[^>]*>([\\s\\S]*?)</url>[\\s\\S]*?</image>", RegexOption.IGNORE_CASE)
        private val ATTR_RE = Regex("""([A-Za-z0-9_:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
        private val CDATA_RE = Regex("<!\\[CDATA\\[([\\s\\S]*?)]]>")
        private val HTML_P_RE = Regex("<p\\b[^>]*>([\\s\\S]*?)</p>", RegexOption.IGNORE_CASE)

        val CATEGORIES: List<Pair<String, String>> = listOf(
            CAT_ALL to "全部精选",
            CAT_SYNCED to "原生逐句字幕",
            CAT_BEGINNER to "精听入门",
            CAT_DAILY to "日常口语",
            CAT_TALKS to "演讲与故事",
            CAT_NEWS to "国际新闻",
            CAT_TECH to "科技极客",
        )

        val CURATED_PODCASTS: List<CuratedPodcast> = listOf(
            CuratedPodcast(
                id = "ted_talks_daily",
                name = "TED Talks Daily",
                author = "TED",
                feedUrl = "https://feeds.acast.com/public/shows/67587e77c705e441797aff96",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts116/v4/2e/cf/99/2ecf996f-71f7-604f-b0a0-43116b9d6619/mza_10257768296573848480.png/600x600bb.jpg",
                categoryId = CAT_TALKS,
                levelTag = "官方纯净源 · 中英人工逐句字幕",
                description = "直连 TED 官方无广告音频流与人工校对中英双语逐句 VTT 字幕，毫秒级精准同步。",
                itunesId = "160904630",
                hasNativeSubtitles = true,
            ),
            CuratedPodcast(
                id = "stuff_you_should_know",
                name = "Stuff You Should Know",
                author = "iHeartPodcasts",
                feedUrl = "https://www.omnycontent.com/d/playlist/e73c998e-6e60-432f-8610-ae210140c5b1/a91018a4-ea4f-4130-bf55-ae270180c327/44710ecc-10bb-48d1-93c7-ae270180c33e/podcast.rss",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/aa/82/91/aa82912f-23ee-6f6a-583c-a4e993164d0e/mza_12111158076643383507.jpg/600x600bb.jpg",
                categoryId = CAT_TALKS,
                levelTag = "原生字幕 · 百科趣味精听",
                description = "全球最受欢迎的科普叙事播客之一，原生提供 Podcasting 2.0 逐句 SRT/VTT 时间轴字幕并自动配中文译文。",
                itunesId = "278981407",
                hasNativeSubtitles = true,
            ),
            CuratedPodcast(
                id = "podnews_daily",
                name = "Podnews Daily",
                author = "Podnews",
                feedUrl = "https://podnews.net/rss",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts211/v4/75/67/f4/7567f44f-d7b7-05a6-5954-7bca55cb670c/mza_17183189248787065716.png/600x600bb.jpg",
                categoryId = CAT_NEWS,
                levelTag = "原生字幕 · 4分钟每日速听",
                description = "每天 4 分钟清晰英文资讯简报，原生内置逐句 WebVTT 字幕，通勤晨跑零负担。",
                itunesId = "1375125990",
                hasNativeSubtitles = true,
            ),
            CuratedPodcast(
                id = "darknet_diaries",
                name = "Darknet Diaries",
                author = "Jack Rhysider",
                feedUrl = "https://feeds.megaphone.fm/darknetdiaries",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts122/v4/3a/80/a7/3a80a7db-5620-f77b-9935-016e61cc2fbc/mza_9399859904175514567.jpg/600x600bb.jpg",
                categoryId = CAT_TECH,
                levelTag = "原生字幕 · 网络安全故事",
                description = "真实黑客与网络安全纪实故事，语速清晰有代入感，原生提供 WebVTT 逐句字幕。",
                itunesId = "1296350485",
                hasNativeSubtitles = true,
            ),
            CuratedPodcast(
                id = "python_bytes",
                name = "Python Bytes",
                author = "Michael Kennedy & Brian Okken",
                feedUrl = "https://pythonbytes.fm/episodes/rss",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts211/v4/30/f9/a7/30f9a7ca-3868-720d-0de8-c2fdeead9ae5/mza_3229621282139207112.jpg/600x600bb.jpg",
                categoryId = CAT_TECH,
                levelTag = "原生字幕 · 科技开发快讯",
                description = "每周精选编程与 AI 热点头条，原生附带 WebVTT 逐句时间轴字幕与自动中文译文。",
                itunesId = "1173690032",
                hasNativeSubtitles = true,
            ),
            CuratedPodcast(
                id = "talk_python",
                name = "Talk Python To Me",
                author = "Michael Kennedy",
                feedUrl = "https://talkpython.fm/episodes/rss",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/7f/ee/d3/7feed322-e0d8-0868-a6f2-afcd25832018/mza_14034932616368773461.jpg/600x600bb.jpg",
                categoryId = CAT_TECH,
                levelTag = "原生字幕 · 开发者深度访谈",
                description = "高质量英文开发者与 AI 工程访谈，每期原生提供 WebVTT 逐句字幕。",
                itunesId = "979020229",
                hasNativeSubtitles = true,
            ),
            CuratedPodcast(
                id = "thinking_in_english",
                name = "Thinking in English",
                author = "Tom Wilkinson",
                feedUrl = "https://feeds.megaphone.fm/ARML8307714981",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts211/v4/9b/63/9b/9b639b69-413b-6c40-2b08-6d71ca0d1d4f/mza_14691032682552505509.jpg/600x600bb.jpg",
                categoryId = CAT_BEGINNER,
                levelTag = "英音慢中速 · 附英文导读",
                description = "专为英语学习者打造的慢中速话题精讲，每期自带详尽英文导读与核心词汇。",
                itunesId = "1535401964",
            ),
            CuratedPodcast(
                id = "all_ears_english",
                name = "All Ears English",
                author = "Lindsay & Michelle",
                feedUrl = "https://feeds.megaphone.fm/allearsenglish",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts211/v4/cb/a1/13/cba113a7-999d-3c3d-a594-900adb69624e/mza_7992161192502469150.jpg/600x600bb.jpg",
                categoryId = CAT_DAILY,
                levelTag = "美音 · 轻松口语",
                description = "自然流畅的美式日常表达与文化聊天，跑步听不枯燥。",
                itunesId = "751574016",
            ),
            CuratedPodcast(
                id = "npr_up_first",
                name = "NPR Up First",
                author = "NPR",
                feedUrl = "https://feeds.npr.org/510318/podcast.xml",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts211/v4/0e/35/25/0e352569-e694-81d9-ea55-5f935981c15a/mza_1788275989855583986.png/600x600bb.jpg",
                categoryId = CAT_NEWS,
                levelTag = "美音 · 每日12分钟",
                description = "每天 12 分钟速览全球头条，晨跑通勤必听。",
                itunesId = "1222114325",
            ),
            CuratedPodcast(
                id = "easy_stories_english",
                name = "Easy Stories in English",
                author = "Ariel Goodbody",
                feedUrl = "https://feeds.megaphone.fm/GLSS2276105381",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts126/v4/68/df/5c/68df5cb5-7778-9d23-956b-2c269506a26f/mza_5217121139541078671.png/600x600bb.jpg",
                categoryId = CAT_BEGINNER,
                levelTag = "英音 · 分级趣味故事",
                description = "按入门/初级/中级/高级分级演绎的趣味英文故事，轻松沉浸磨耳朵。",
                itunesId = "1448201565",
            ),
            CuratedPodcast(
                id = "espresso_english",
                name = "Espresso English Podcast",
                author = "Shayna Oliveira",
                feedUrl = "https://rss.libsyn.com/shows/56803/destinations/212704.xml",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts115/v4/83/4a/31/834a31b2-3941-72ae-1253-b9e430796451/mza_16021704442878844145.jpg/600x600bb.jpg",
                categoryId = CAT_BEGINNER,
                levelTag = "美音 · 5~10分钟",
                description = "短小精悍的英语语法、口语与常用搭配课程。",
                itunesId = "957223102",
            ),
            CuratedPodcast(
                id = "spotlight_english",
                name = "Spotlight English",
                author = "Spotlight",
                feedUrl = "https://www.spreaker.com/show/4065149/episodes/feed",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts116/v4/9a/42/e6/9a42e6bf-1884-7c0b-10c1-a8bb3be5a4a0/mza_10282173704155553429.jpg/600x600bb.jpg",
                categoryId = CAT_BEGINNER,
                levelTag = "慢速清晰 · 15分钟精听",
                description = "采用高频核心词汇与清晰慢速朗读的 15 分钟文化与科学故事。",
                itunesId = "1461661420",
            ),
            CuratedPodcast(
                id = "culips_english",
                name = "Culips Everyday English",
                author = "Culips",
                feedUrl = "https://esl.culips.com/feed/podcast/",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts125/v4/ca/bd/be/cabdbe46-9408-6ff9-dd4c-fa944d90d9f4/mza_9088968848133222748.jpg/600x600bb.jpg",
                categoryId = CAT_DAILY,
                levelTag = "北美 · 情景对话",
                description = "真实语速日常情景对话，拆解母语者习语和连读。",
                itunesId = "279999557",
            ),
            CuratedPodcast(
                id = "lukes_english",
                name = "Luke's English Podcast",
                author = "Luke Thompson",
                feedUrl = "https://feeds.acast.com/public/shows/62b0ada25c7ea10012f541cb",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts112/v4/07/8c/30/078c3053-2fdf-bd8b-7065-0eb490e27029/mza_8948714377807896144.jpeg/600x600bb.jpg",
                categoryId = CAT_DAILY,
                levelTag = "英音 · 幽默长聊",
                description = "广受好评的英音播客，由脱口秀演员兼英语教师主讲，附详细节目笔记。",
                itunesId = "312059190",
            ),
            CuratedPodcast(
                id = "reallife_english",
                name = "RealLife English",
                author = "RealLife English",
                feedUrl = "https://rss.libsyn.com/shows/41632/destinations/126390.xml",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts112/v4/6a/16/96/6a16968c-e765-54f6-d222-ed5fbe16efdc/mza_17156835718007196421.png/600x600bb.jpg",
                categoryId = CAT_DAILY,
                levelTag = "进阶 · 母语表达",
                description = "结合电影、流行文化与生活话题练就自信英语听力。",
                itunesId = "600128442",
            ),
            CuratedPodcast(
                id = "speak_with_harry",
                name = "Speak Better English with Harry",
                author = "Harry",
                feedUrl = "https://anchor.fm/s/11803a930/podcast/rss",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/75/84/7a/75847a12-579f-47f7-6b9b-b30722dafb7c/mza_771048615833820258.jpg/600x600bb.jpg",
                categoryId = CAT_DAILY,
                levelTag = "英音 · 商务与雅思",
                description = "针对中高级学习者的词汇升级、商务与雅思表达训练。",
                itunesId = "1474389130",
            ),
            CuratedPodcast(
                id = "simple_english_news",
                name = "Simple English News Daily",
                author = "SEND7",
                feedUrl = "https://www.spreaker.com/show/4907677/episodes/feed",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts116/v4/54/9c/b2/549cb2f8-7d69-310c-9f07-657282b88687/mza_14697028931083121417.jpg/600x600bb.jpg",
                categoryId = CAT_NEWS,
                levelTag = "英音 · 7分钟慢速新闻",
                description = "每天 7 分钟慢中速世界新闻，附重点新闻英文摘要。",
                itunesId = "1505603790",
            ),
            CuratedPodcast(
                id = "voa_as_it_is",
                name = "VOA As It Is",
                author = "VOA Learning English",
                feedUrl = "https://learningenglish.voanews.com/podcast/?count=20&zoneId=3521",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/a4/79/8f/a4798f8c-0141-b772-60ba-bbf3cb11a434/mza_10851420336968258567.jpg/600x600bb.jpg",
                categoryId = CAT_BEGINNER,
                levelTag = "美音 · 慢速新闻",
                description = "VOA 慢速英语每日资讯，吐字清晰，适合入门磨耳朵。",
            ),
            CuratedPodcast(
                id = "voa_tech",
                name = "VOA Science & Technology",
                author = "VOA Learning English",
                feedUrl = "https://learningenglish.voanews.com/podcast/?count=50&zoneId=1579",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts211/v4/38/14/a8/3814a891-cd00-f487-3407-3dbd5e93e218/mza_4616373010908908714.jpg/600x600bb.jpg",
                categoryId = CAT_BEGINNER,
                levelTag = "美音 · 慢速科技",
                description = "VOA 慢速科技与科学报道，轻松积累科技英语词汇。",
            ),
            CuratedPodcast(
                id = "npr_planet_money",
                name = "NPR Planet Money",
                author = "NPR",
                feedUrl = "https://feeds.npr.org/510289/podcast.xml",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts211/v4/85/df/53/85df5334-0fae-28a9-2bc4-b97b81061d0e/mza_10839245066228881011.jpg/600x600bb.jpg",
                categoryId = CAT_TALKS,
                levelTag = "美音 · 商业经济",
                description = "用讲故事的方式解释经济学与日常生活中的商业现象。",
                itunesId = "290783428",
            ),
            CuratedPodcast(
                id = "hidden_brain",
                name = "Hidden Brain",
                author = "Shankar Vedantam",
                feedUrl = "https://feeds.simplecast.com/kwWc0lhf",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/e2/18/b8/e218b838-b790-3a33-441f-c3772d9abbbf/mza_6896085647855199484.jpg/600x600bb.jpg",
                categoryId = CAT_TALKS,
                levelTag = "美音 · 心理科学",
                description = "探索潜意识与人类行为模式的高品质叙事播客。",
                itunesId = "1028908750",
            ),
            CuratedPodcast(
                id = "npr_life_kit",
                name = "NPR Life Kit",
                author = "NPR",
                feedUrl = "https://feeds.npr.org/510338/podcast.xml",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/d5/80/28/d5802807-0091-e50c-6395-09944a6124ea/mza_4206547085430839338.jpg/600x600bb.jpg",
                categoryId = CAT_TALKS,
                levelTag = "美音 · 生活技能",
                description = "健康、理财、效率与习惯养成的实用英文指南。",
                itunesId = "1461493560",
            ),
            CuratedPodcast(
                id = "economist_money_talks",
                name = "Money Talks (The Economist)",
                author = "The Economist",
                feedUrl = "https://access.acast.com/rss/39fc4a99-8861-437d-81e2-684d13e48f92",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/65/b1/ca/65b1caa5-0e1d-78ff-eac9-eeaa6800dbc7/mza_6760604965865885930.jpeg/600x600bb.jpg",
                categoryId = CAT_NEWS,
                levelTag = "英音 · 财经深度",
                description = "《经济学人》商业金融与宏观经济精讲。",
                itunesId = "420929545",
            ),
            CuratedPodcast(
                id = "nyt_hard_fork",
                name = "Hard Fork",
                author = "The New York Times",
                feedUrl = "https://feeds.simplecast.com/6HKOhNgS",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/de/c5/20/dec52092-6be0-9007-875c-6aa8e690a905/mza_12490014444602578825.jpg/600x600bb.jpg",
                categoryId = CAT_TECH,
                levelTag = "美音 · AI 与科技",
                description = "《纽约时报》科技记者每周探讨 AI、互联网与前沿动态。",
                itunesId = "1528594034",
            ),
            CuratedPodcast(
                id = "syntax_fm",
                name = "Syntax – Web Dev",
                author = "Wes Bos & Scott Tolinski",
                feedUrl = "https://feeds.megaphone.fm/FSI1483080183",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/14/0a/50/140a50d8-f974-6542-e6d5-8362701cde23/mza_16091458091864441720.jpeg/600x600bb.jpg",
                categoryId = CAT_TECH,
                levelTag = "北美 · 程序员",
                description = "轻松幽默的英文开发者播客，聊架构、工具与工程实战。",
                itunesId = "1253186678",
            ),
            CuratedPodcast(
                id = "lex_fridman",
                name = "Lex Fridman Podcast",
                author = "Lex Fridman",
                feedUrl = "https://lexfridman.com/feed/podcast/",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts211/v4/ea/42/d7/ea42d7b1-8d4e-dd97-da5d-c508756550ca/mza_16782152345430036863.jpg/600x600bb.jpg",
                categoryId = CAT_TECH,
                levelTag = "美音 · 深度长访谈",
                description = "与 AI 科学家、工程师与思想家的深度英文长对话。",
                itunesId = "1434243584",
            ),
            CuratedPodcast(
                id = "huberman_lab",
                name = "Huberman Lab",
                author = "Andrew Huberman",
                feedUrl = "https://feeds.megaphone.fm/hubermanlab",
                cover = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/9a/d3/19/9ad31912-0b5a-a16e-2d7c-9fd074698b9c/mza_8994222203629500925.jpg/600x600bb.jpg",
                categoryId = CAT_TECH,
                levelTag = "美音 · 神经科学/运动",
                description = "斯坦福神经科学教授讲解睡眠、专注力、体能与科学训练。",
                itunesId = "1545953110",
            ),
        )

        fun extractApplePodcastId(url: String): String? =
            APPLE_PODCAST_ID_RE.find(url)?.groupValues?.get(1)

        fun looksLikePodcastUrl(url: String): Boolean {
            val t = url.trim()
            if (!t.startsWith("http://", ignoreCase = true) && !t.startsWith("https://", ignoreCase = true)) {
                return false
            }
            return APPLE_PODCAST_ID_RE.containsMatchIn(t) || RSS_URL_HINT_RE.containsMatchIn(t)
        }

        fun unwrapPodcastTrackingUrl(rawUrl: String): String {
            var cur = rawUrl.trim().ensureHttps()
            if (!cur.startsWith("http")) return cur
            for (step in 0 until 10) {
                val prev = cur
                val encodedTail = URL_ENCODED_TAIL_RE.find(cur)?.value
                if (encodedTail != null) {
                    val decoded = runCatching { HttpClientFactory.urlDecode(encodedTail) }.getOrNull()
                    if (!decoded.isNullOrBlank() && decoded.startsWith("http", ignoreCase = true)) {
                        cur = decoded.ensureHttps()
                        continue
                    }
                }
                for (re in TRACKER_PREFIX_PATTERNS) {
                    if (re.containsMatchIn(cur)) {
                        cur = re.replaceFirst(cur, "https://")
                    }
                }
                if (cur == prev) return cur
            }
            return cur
        }

        private fun fastGetString(url: String, timeoutMs: Long = 6_000L): String {
            val resp = PlatformHttp.execute(
                PlatformHttpRequest(
                    url = url,
                    method = "GET",
                    headers = PODCAST_HEADERS,
                    followRedirects = true,
                    connectTimeoutMs = minOf(5_000L, timeoutMs),
                    readTimeoutMs = timeoutMs,
                )
            )
            if (!resp.isSuccessful) throw HttpIoException("HTTP ${resp.code} for $url")
            return resp.bodyString()
        }

        internal fun fetchRssPrefix(
            url: String,
            maxBytes: Int = MAX_RSS_PREFIX_BYTES,
            timeoutMs: Long = 6_500L,
        ): String {
            val resp = PlatformHttp.execute(
                PlatformHttpRequest(
                    url = url,
                    method = "GET",
                    headers = PODCAST_HEADERS,
                    followRedirects = true,
                    connectTimeoutMs = minOf(5_000L, timeoutMs),
                    readTimeoutMs = timeoutMs,
                    maxBodyBytes = maxBytes,
                )
            )
            if (!resp.isSuccessful) throw HttpIoException("HTTP ${resp.code} for $url")
            return resp.bodyString()
        }

        internal fun extractVoaArticleParagraphs(html: String): String {
            if (html.isBlank()) return ""
            val paragraphs = mutableListOf<String>()
            for (m in HTML_P_RE.findAll(html)) {
                val p = LyricParser.cleanTranscriptHtml(m.groupValues[1])
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (p.length < 24) continue
                val lower = p.lowercase()
                if (lower.startsWith("write to us") ||
                    lower.startsWith("we want to hear from you") ||
                    (lower.contains("voa learning english") && p.length < 60) ||
                    lower.startsWith("___") ||
                    lower.startsWith("words in this story")
                ) {
                    if (lower.startsWith("words in this story")) break
                    continue
                }
                val latinLetters = p.count { it in 'A'..'Z' || it in 'a'..'z' }
                if (latinLetters * 2 >= p.length) {
                    paragraphs.add(p)
                }
                if (paragraphs.size >= 80) break
            }
            return paragraphs.joinToString("\n")
        }

        private fun fetchVoaArticleTranscript(articleUrl: String): String = runCatching {
            val html = fastGetString(articleUrl.ensureHttps(), timeoutMs = 6_000L)
            extractVoaArticleParagraphs(html)
        }.getOrDefault("")

        fun parseRssFeed(
            xml: String,
            feedUrl: String,
            fallbackTitle: String = "",
            fallbackAuthor: String = "",
            fallbackCover: String = "",
            maxEpisodes: Int = MAX_EPISODES,
        ): Pair<Playlist, List<Song>>? {
            if (xml.isBlank() || (!xml.contains("<item", ignoreCase = true) && !xml.contains("<rss", ignoreCase = true))) {
                return null
            }
            val firstItemPos = xml.indexOf("<item", ignoreCase = true)
            val headerBlock = if (firstItemPos > 0) xml.substring(0, firstItemPos) else xml

            val channelTitle = extractTagText(headerBlock, "title").ifBlank { fallbackTitle }.ifBlank { "英文播客" }
            val channelAuthor = extractTagText(headerBlock, "itunes:author")
                .ifBlank { extractTagText(headerBlock, "author") }
                .ifBlank { fallbackAuthor }
            val channelDesc = LyricParser.cleanTranscriptHtml(
                extractTagText(headerBlock, "itunes:summary")
                    .ifBlank { extractTagText(headerBlock, "description") }
            ).replace(Regex("\\s+"), " ").trim().take(300)
            val channelCover = fallbackCover
                .ifBlank { extractImageHref(headerBlock) }
                .ifBlank { extractChannelImageUrl(headerBlock) }
                .ensureHttps()

            val songs = mutableListOf<Song>()
            for (match in ITEM_BLOCK_RE.findAll(xml)) {
                val block = match.groupValues[1]
                val encAttrs = ENCLOSURE_TAG_RE.find(block)?.groupValues?.get(1)?.let(::parseAttributes) ?: continue
                val rawAudioUrl = decodeXmlEntities(encAttrs["url"].orEmpty()).trim().ensureHttps()
                if (!rawAudioUrl.startsWith("http")) continue
                val cleanAudioUrl = unwrapPodcastTrackingUrl(rawAudioUrl)

                val encType = encAttrs["type"].orEmpty().lowercase()
                if (encType.startsWith("video/") && !cleanAudioUrl.endsWith(".mp3", true) && !cleanAudioUrl.endsWith(".m4a", true)) {
                    continue
                }
                val title = extractTagText(block, "title").ifBlank { "Episode ${songs.size + 1}" }
                val epAuthor = extractTagText(block, "itunes:author")
                    .ifBlank { extractTagText(block, "dc:creator") }
                    .ifBlank { channelAuthor }
                    .ifBlank { channelTitle }
                val rawEpCover = extractImageHref(block)
                    .replace("_w3000_h3000_", "_w600_h600_")
                    .replace("_w2000_h2000_", "_w600_h600_")
                val epCover = (if (rawEpCover.contains("gdb.voanews.com") && fallbackCover.isNotBlank()) {
                    fallbackCover
                } else {
                    rawEpCover.ifBlank { channelCover }
                }).ensureHttps()
                val durationSec = parseDurationSeconds(extractTagText(block, "itunes:duration"))
                val lengthBytes = encAttrs["length"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val guid = extractTagText(block, "guid")
                val pubDate = extractTagText(block, "pubDate").take(25)
                val link = extractTagText(block, "link").ifBlank { feedUrl }
                val shownotes = extractTagText(block, "content:encoded")
                    .ifBlank { extractTagText(block, "description") }
                    .ifBlank { extractTagText(block, "itunes:summary") }
                    .take(MAX_SHOWNOTES_CHARS)
                val (primaryTranscript, zhTranscript) = extractBestTranscripts(block)
                val ext = inferExtFromUrl(cleanAudioUrl, extFromMime(encType))
                val epId = stableEpisodeId(guid.ifBlank { rawAudioUrl }, title)

                val extra = buildMap {
                    put(EXTRA_FEED_URL, feedUrl)
                    if (rawAudioUrl != cleanAudioUrl) put(EXTRA_RAW_AUDIO_URL, rawAudioUrl)
                    if (primaryTranscript != null) {
                        put(EXTRA_TRANSCRIPT_URL, primaryTranscript.first)
                        put(EXTRA_TRANSCRIPT_TYPE, primaryTranscript.second)
                    }
                    if (zhTranscript != null) {
                        put(EXTRA_TRANSCRIPT_ZH_URL, zhTranscript.first)
                        put(EXTRA_TRANSCRIPT_ZH_TYPE, zhTranscript.second)
                    }
                    if (shownotes.isNotBlank()) put(EXTRA_SHOWNOTES, shownotes.take(INLINE_SHOWNOTES_CHARS))
                    if (pubDate.isNotBlank()) put(EXTRA_PUB_DATE, pubDate)
                }

                val song = Song(
                    id = epId,
                    name = title,
                    artist = epAuthor,
                    album = channelTitle,
                    duration = durationSec,
                    size = lengthBytes,
                    source = MusicSource.PODCAST.id,
                    url = cleanAudioUrl,
                    ext = ext,
                    cover = epCover,
                    link = link,
                    extra = extra,
                )
                if (shownotes.isNotBlank()) {
                    episodeNotesCache.put(song.uniqueKey, shownotes)
                }
                songs.add(song)
                if (songs.size >= maxEpisodes) break
            }

            if (songs.isEmpty()) return null
            val playlist = Playlist(
                id = feedUrl,
                name = channelTitle,
                cover = channelCover,
                trackCount = songs.size,
                creator = channelAuthor,
                description = channelDesc,
                source = MusicSource.PODCAST.id,
                link = feedUrl,
                extra = mapOf(EXTRA_FEED_URL to feedUrl),
            )
            return playlist to songs
        }

        internal fun parseDurationSeconds(raw: String): Int {
            val t = raw.trim()
            if (t.isEmpty()) return 0
            t.toIntOrNull()?.let { return it.coerceAtLeast(0) }
            val parts = t.split(":").mapNotNull { it.trim().toIntOrNull() }
            return when (parts.size) {
                3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]).coerceAtLeast(0)
                2 -> (parts[0] * 60 + parts[1]).coerceAtLeast(0)
                else -> 0
            }
        }

        private data class TranscriptCandidate(
            val rank: Int,
            val url: String,
            val type: String,
            val language: String,
        )

        private fun extractBestTranscripts(itemBlock: String): Pair<Pair<String, String>?, Pair<String, String>?> {
            val candidates = TRANSCRIPT_TAG_RE.findAll(itemBlock).mapNotNull { m ->
                val attrs = parseAttributes(m.groupValues[1])
                val url = decodeXmlEntities(attrs["url"].orEmpty()).trim().ensureHttps()
                if (!url.startsWith("http")) return@mapNotNull null
                val type = attrs["type"].orEmpty().lowercase()
                val lang = attrs["language"].orEmpty().lowercase().trim()
                val rank = when {
                    type.contains("srt") || type.contains("subrip") || url.endsWith(".srt", true) -> 1
                    type.contains("vtt") || url.endsWith(".vtt", true) -> 2
                    type.contains("json") || url.endsWith(".json", true) -> 3
                    type.contains("plain") || url.endsWith(".txt", true) -> 4
                    else -> 5
                }
                TranscriptCandidate(rank, url, type, lang)
            }.toList()
            if (candidates.isEmpty()) return null to null

            val zhCandidates = candidates.filter { it.language.startsWith("zh") }
            val nonZhCandidates = candidates.filterNot { it.language.startsWith("zh") }
            val bestPrimary = (nonZhCandidates.ifEmpty { candidates }).minByOrNull { it.rank }
            val bestZh = zhCandidates
                .filter { it.rank <= 3 && it.url != bestPrimary?.url }
                .minByOrNull {
                    val langBias = when {
                        it.language.contains("cn") || it.language.contains("hans") -> 0
                        it.language == "zh" -> 1
                        else -> 2
                    }
                    langBias * 10 + it.rank
                }
            return bestPrimary?.let { it.url to it.type } to bestZh?.let { it.url to it.type }
        }

        private fun extractTagText(xml: String, tagName: String): String {
            val escaped = Regex.escape(tagName)
            val re = Regex("<$escaped(?:\\s[^>]*)?>([\\s\\S]*?)</$escaped>", RegexOption.IGNORE_CASE)
            val raw = re.find(xml)?.groupValues?.get(1)?.trim() ?: return ""
            val unwrapped = CDATA_RE.replace(raw) { it.groupValues[1] }
                .replace("<![CDATA[", "")
                .replace("]]>", "")
            return decodeXmlEntities(unwrapped).trim()
        }

        private fun extractImageHref(xml: String): String {
            ITUNES_IMAGE_RE.find(xml)?.groupValues?.get(1)?.let { attrs ->
                val href = decodeXmlEntities(parseAttributes(attrs)["href"].orEmpty()).trim()
                if (href.startsWith("http")) return href
            }
            MEDIA_THUMB_RE.find(xml)?.groupValues?.get(1)?.let { attrs ->
                val url = decodeXmlEntities(parseAttributes(attrs)["url"].orEmpty()).trim()
                if (url.startsWith("http")) return url
            }
            return ""
        }

        private fun extractChannelImageUrl(xml: String): String {
            val raw = CHANNEL_IMAGE_URL_RE.find(xml)?.groupValues?.get(1)?.trim() ?: return ""
            return decodeXmlEntities(raw).trim()
        }

        private fun parseAttributes(attrText: String): Map<String, String> {
            val map = linkedMapOf<String, String>()
            for (m in ATTR_RE.findAll(attrText)) {
                val key = m.groupValues[1].lowercase()
                val value = m.groupValues[2].ifEmpty { m.groupValues[3] }
                map[key] = value
            }
            return map
        }

        private fun decodeXmlEntities(raw: String): String {
            if (!raw.contains('&')) return raw
            return raw
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&#x27;", "'")
                .replace("&nbsp;", " ")
        }

        private fun extFromMime(mime: String): String = when {
            mime.contains("mp4") || mime.contains("m4a") || mime.contains("aac") -> "m4a"
            mime.contains("ogg") -> "ogg"
            mime.contains("wav") -> "wav"
            mime.contains("flac") -> "flac"
            else -> "mp3"
        }

        private fun stableEpisodeId(seed: String, title: String): String {
            val key = "${seed.trim()}|${title.trim()}"
            var h = 1125899906842597L
            for (ch in key) {
                h = 31L * h + ch.code.toLong()
            }
            return "ep_${h.toULong().toString(36)}"
        }

        private fun encodeUrl(s: String): String = HttpClientFactory.urlEncode(s)

        private fun feedDiskHash(key: String): String =
            (CryptoUtils.md5Hex(key) + CryptoUtils.sha1Hex(key).take(8)).take(28)

        private fun readDiskFeedCache(key: String, allowStale: Boolean): Pair<Playlist, List<Song>>? = runCatching {
            val dir = diskCacheDir ?: return null
            val file = dir.child("${feedDiskHash(key)}.json")
            if (!file.exists() || file.isDirectory()) return null
            val ageMs = PlatformTime.currentTimeMillis() - file.lastModifiedAtMs()
            if (!allowStale && ageMs > DISK_FEED_FRESH_TTL_MS) return null
            val root = JSONObject(file.readText())
            val plObj = root.optJSONObject("playlist") ?: return null
            val songsArr = root.optJSONArray("songs") ?: return null
            val extraMap = mutableMapOf<String, String>()
            plObj.optJSONObject("extra")?.let { ex ->
                ex.keys().forEach { k -> extraMap[k] = ex.optString(k) }
            }
            val playlist = Playlist(
                id = plObj.optString("id"),
                name = plObj.optString("name"),
                cover = plObj.optString("cover"),
                trackCount = plObj.optInt("trackCount"),
                creator = plObj.optString("creator"),
                description = plObj.optString("description"),
                source = plObj.optString("source", MusicSource.PODCAST.id),
                link = plObj.optString("link"),
                extra = extraMap,
            )
            val songs = MutableList(songsArr.length()) { idx ->
                AppRepository.jsonToSong(songsArr.getJSONObject(idx))
            }.filter { it.id.isNotBlank() }
            if (songs.isEmpty()) return null
            songs.forEach { s ->
                val notes = s.extra[EXTRA_SHOWNOTES].orEmpty()
                if (notes.isNotBlank()) episodeNotesCache.put(s.uniqueKey, notes)
            }
            playlist to songs
        }.getOrNull()

        private fun writeDiskFeedCache(key: String, data: Pair<Playlist, List<Song>>) {
            runCatching {
                val dir = diskCacheDir ?: return
                dir.mkdirs()
                val (pl, songs) = data
                val plObj = JSONObject().apply {
                    put("id", pl.id)
                    put("name", pl.name)
                    put("cover", pl.cover)
                    put("trackCount", pl.trackCount)
                    put("creator", pl.creator)
                    put("description", pl.description)
                    put("source", pl.source)
                    put("link", pl.link)
                    val ex = JSONObject()
                    pl.extra.forEach { (k, v) -> ex.put(k, v) }
                    put("extra", ex)
                }
                val arr = JSONArray()
                songs.forEach { s -> arr.put(AppRepository.songToJson(s)) }
                val root = JSONObject().apply {
                    put("playlist", plObj)
                    put("songs", arr)
                }
                dir.child("${feedDiskHash(key)}.json").writeText(root.toString())
                val files = dir.listChildren().filter { !it.isDirectory() }
                if (files.size > 48) {
                    files.sortedByDescending { it.lastModifiedAtMs() }.drop(36).forEach { it.delete() }
                }
            }
        }
    }
}
