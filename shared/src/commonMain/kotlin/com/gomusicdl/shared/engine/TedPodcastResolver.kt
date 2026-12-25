package com.gomusicdl.shared.engine

import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.platform.PlatformHttp
import com.gomusicdl.shared.platform.PlatformHttpRequest
import com.gomusicdl.shared.platform.PlatformLock
import com.gomusicdl.shared.platform.runBlockingIo
import com.gomusicdl.shared.platform.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

data class TedTalkMedia(
    val talkId: String,
    val hlsAudioUrl: String,
    val enVttUrl: String,
    val zhCnVttUrl: String,
    val zhTwVttUrl: String,
    val durationSec: Int = 0,
)

/**
 * Multiplatform official TED resolver:
 * - Resolves any TED Talks Daily episode (`go.ted.com/...`, `ted.com/talks/...`, or `Title | Speaker` slug)
 *   to its ad-free official HLS audio playlist (`hls.ted.com/project_masters/.../index-*-a1.m3u8`)
 *   and official human-translated EN + ZH-CN/ZH-TW WebVTT subtitle tracks with 0ms sync drift.
 * - Uses Single-Flight deduplication so concurrent `resolveStream()` and `getLyrics()` calls
 *   share a single talk-page HTTP fetch.
 */
object TedPodcastResolver {

    private const val TED_ACAST_SHOW_ID = "67587e77c705e441797aff96"
    private const val TED_MEDIA_TTL_MS = 60 * 60_000L

    private val NEXT_DATA_RE = Regex(
        "<script\\s+id=[\"']__NEXT_DATA__[\"'][^>]*>([\\s\\S]*?)</script>",
        RegexOption.IGNORE_CASE,
    )
    private val HLS_MANIFEST_RE = Regex("https://hls\\.ted\\.com/project_masters/\\d+/manifest\\.m3u8")
    private val VIDEO_DATA_ID_RE = Regex("\"videoData\"\\s*:\\s*\\{[^\\}]{0,500}\"id\"\\s*:\\s*\"(\\d{3,8})\"")
    private val HLS_AUDIO_MEDIA_RE = Regex("^#EXT-X-MEDIA:.*TYPE=AUDIO.*$", RegexOption.MULTILINE)
    private val HLS_ATTR_RE = Regex("""([A-Z0-9-]+)=("([^"]*)"|([^,\r\n]*))""")
    private val PAREN_SUFFIX_RE = Regex("\\s*[\\(\\[（][^\\)\\]）]{1,40}[\\)\\]）]\\s*$")
    private val NON_SLUG_RE = Regex("[^a-z0-9]+")

    private val mediaCache = TimedLruCache<String, TedTalkMedia>(
        maxEntries = 64,
        ttlMs = TED_MEDIA_TTL_MS,
    )

    private val inFlightLock = PlatformLock()
    private val inFlight = HashMap<String, CompletableDeferred<TedTalkMedia?>>()

    fun isTedEpisode(song: Song): Boolean {
        val link = song.link.lowercase()
        if (link.contains("go.ted.com/") || link.contains("ted.com/talks/")) return true
        val feed = song.extra[PodcastProvider.EXTRA_FEED_URL].orEmpty().lowercase()
        if (feed.contains(TED_ACAST_SHOW_ID) || feed.contains("tedtalks") || feed.contains("tedcdn.com")) return true
        val album = song.album.lowercase()
        val artist = song.artist.trim()
        return album.contains("ted talks") || artist.equals("TED", ignoreCase = true)
    }

    fun resolveTalkMedia(
        song: Song,
        resolveRssLinkFallback: (() -> String?)? = null,
    ): TedTalkMedia? {
        if (!isTedEpisode(song)) return null
        val cacheKey = song.uniqueKey
        mediaCache.get(cacheKey)?.let { return it }

        var isOwner = false
        val deferred = inFlightLock.withLock {
            val existing = inFlight[cacheKey]
            if (existing != null) {
                existing
            } else {
                isOwner = true
                CompletableDeferred<TedTalkMedia?>().also { inFlight[cacheKey] = it }
            }
        }

        if (!isOwner) {
            return runBlockingIo {
                withTimeoutOrNull(7_500L) { deferred.await() }
            }
        }

        try {
            val resolved = doResolveTalkMedia(song, resolveRssLinkFallback)
            if (resolved != null) {
                mediaCache.put(cacheKey, resolved)
            }
            deferred.complete(resolved)
            return resolved
        } catch (_: Throwable) {
            deferred.complete(null)
            return null
        } finally {
            inFlightLock.withLock {
                if (inFlight[cacheKey] === deferred) {
                    inFlight.remove(cacheKey)
                }
            }
        }
    }

    private fun doResolveTalkMedia(
        song: Song,
        resolveRssLinkFallback: (() -> String?)?,
    ): TedTalkMedia? {
        val candidateUrls = linkedSetOf<String>()
        val directLink = song.link.trim()
        if (directLink.contains("go.ted.com/", true) || directLink.contains("ted.com/talks/", true)) {
            candidateUrls.add(directLink.replace("http://", "https://"))
        } else {
            resolveRssLinkFallback?.invoke()?.trim()?.takeIf {
                it.contains("go.ted.com/", true) || it.contains("ted.com/talks/", true)
            }?.let { candidateUrls.add(it.replace("http://", "https://")) }
        }
        buildSlugCandidateUrls(song.name, song.artist).forEach { candidateUrls.add(it) }

        var talkId = ""
        var manifestUrl = ""
        var durationSec = 0

        for (url in candidateUrls.take(3)) {
            val html = fetchTextOrNull(url) ?: continue
            val parsed = extractTalkMetadataFromHtml(html) ?: continue
            talkId = parsed.first
            manifestUrl = parsed.second
            durationSec = parsed.third
            break
        }
        if (talkId.isBlank() || manifestUrl.isBlank()) return null

        val manifestText = fetchTextOrNull(manifestUrl).orEmpty()
        val audioPlaylistUrl = pickAudioPlaylistUrlFromManifest(manifestText, manifestUrl) ?: manifestUrl
        return TedTalkMedia(
            talkId = talkId,
            hlsAudioUrl = audioPlaylistUrl,
            enVttUrl = "https://hls.ted.com/talks/$talkId/subtitles/en/full.vtt",
            zhCnVttUrl = "https://hls.ted.com/talks/$talkId/subtitles/zh-cn/full.vtt",
            zhTwVttUrl = "https://hls.ted.com/talks/$talkId/subtitles/zh-tw/full.vtt",
            durationSec = durationSec,
        )
    }

    fun fetchBilingualLyrics(media: TedTalkMedia): ParsedLyrics? = runBlockingIo {
        val enJob = async { fetchTextOrNull(media.enVttUrl).orEmpty() }
        val zhJob = async {
            fetchTextOrNull(media.zhCnVttUrl)?.takeIf { it.contains("-->") }
                ?: fetchTextOrNull(media.zhTwVttUrl)?.takeIf { it.contains("-->") }
                ?: ""
        }

        val enRaw = withTimeoutOrNull(6_000L) { enJob.await() }.orEmpty()
        if (enRaw.isBlank()) {
            zhJob.cancel()
            return@runBlockingIo null
        }
        val enLines = LyricParser.parseWebVtt(enRaw)
        if (enLines.isEmpty()) {
            zhJob.cancel()
            return@runBlockingIo null
        }

        val zhRaw = withTimeoutOrNull(5_500L) { zhJob.await() }.orEmpty()
        val zhLines = if (zhRaw.isNotBlank()) LyricParser.parseWebVtt(zhRaw) else emptyList()
        val merged = if (zhLines.isNotEmpty()) {
            LyricParser.mergeBilingualTimedLines(enLines, zhLines)
        } else {
            enLines
        }
        ParsedLyrics(
            lines = merged,
            rawLrc = LyricParser.exportStandardLrc(merged),
            isTimed = true,
        )
    }

    internal fun extractTalkMetadataFromHtml(html: String): Triple<String, String, Int>? {
        if (html.isBlank()) return null
        val manifestUrl = HLS_MANIFEST_RE.find(html)?.value.orEmpty()
        var talkId = ""
        var durationSec = 0

        NEXT_DATA_RE.find(html)?.groupValues?.get(1)?.let { jsonStr ->
            runCatching {
                val root = JSONObject(jsonStr)
                val vd = root.optJSONObject("props")
                    ?.optJSONObject("pageProps")
                    ?.optJSONObject("videoData")
                if (vd != null) {
                    talkId = vd.optString("id").trim()
                    durationSec = vd.optInt("duration", 0).coerceAtLeast(0)
                }
            }
        }
        if (talkId.isBlank()) {
            talkId = VIDEO_DATA_ID_RE.find(html)?.groupValues?.get(1).orEmpty()
        }
        if (talkId.isBlank() || manifestUrl.isBlank()) return null
        return Triple(talkId, manifestUrl, durationSec)
    }

    internal fun pickAudioPlaylistUrlFromManifest(manifestText: String, manifestUrl: String): String? {
        if (manifestText.isBlank()) return null
        val candidates = mutableListOf<Pair<Int, String>>()
        for (match in HLS_AUDIO_MEDIA_RE.findAll(manifestText)) {
            val attrs = linkedMapOf<String, String>()
            for (am in HLS_ATTR_RE.findAll(match.value.substringAfter(':'))) {
                val k = am.groupValues[1].uppercase()
                val v = am.groupValues[3].ifEmpty { am.groupValues[4] }
                attrs[k] = v
            }
            val uri = attrs["URI"].orEmpty().trim()
            if (uri.isEmpty()) continue
            val name = attrs["NAME"].orEmpty().lowercase()
            val isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true)
            val rank = when {
                name == "high" -> 1
                name == "medium" || isDefault -> 2
                name == "low" -> 3
                else -> 4
            }
            candidates.add(rank to resolveRelativeUrl(manifestUrl, uri))
        }
        return candidates.minByOrNull { it.first }?.second
    }

    internal fun buildSlugCandidateUrls(episodeTitle: String, fallbackArtist: String = ""): List<String> {
        val cleaned = PAREN_SUFFIX_RE.replace(episodeTitle.trim(), "").trim()
        if (cleaned.isBlank()) return emptyList()
        val parts = cleaned.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        val out = linkedSetOf<String>()
        if (parts.size >= 2) {
            val talkPart = parts.first()
            val speakerPart = PAREN_SUFFIX_RE.replace(parts.last(), "").trim()
            val slug = toTedSlug("$speakerPart $talkPart")
            if (slug.length >= 6) out.add("https://www.ted.com/talks/$slug")
        } else if (fallbackArtist.isNotBlank() && !fallbackArtist.equals("TED", ignoreCase = true)) {
            val slug = toTedSlug("$fallbackArtist $cleaned")
            if (slug.length >= 6) out.add("https://www.ted.com/talks/$slug")
        }
        val titleOnly = toTedSlug(parts.firstOrNull().orEmpty())
        if (titleOnly.length >= 6) out.add("https://www.ted.com/talks/$titleOnly")
        return out.toList()
    }

    private fun toTedSlug(raw: String): String {
        return raw.lowercase()
            .replace("'", "")
            .replace("\u2019", "")
            .replace("&", " and ")
            .let { NON_SLUG_RE.replace(it, "_") }
            .trim('_')
    }

    private fun resolveRelativeUrl(baseUrl: String, relative: String): String {
        if (relative.startsWith("http://", true) || relative.startsWith("https://", true)) return relative
        val schemeHostEnd = baseUrl.indexOf('/', startIndex = baseUrl.indexOf("://") + 3)
        if (relative.startsWith("/") && schemeHostEnd > 0) {
            return baseUrl.substring(0, schemeHostEnd) + relative
        }
        val dirEnd = baseUrl.lastIndexOf('/')
        return if (dirEnd > 0) baseUrl.substring(0, dirEnd + 1) + relative else relative
    }

    private fun fetchTextOrNull(url: String): String? = runCatching {
        val resp = PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "GET",
                headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
                followRedirects = true,
                connectTimeoutMs = 5_000L,
                readTimeoutMs = 6_000L,
            )
        )
        if (!resp.isSuccessful) null else resp.bodyString()
    }.getOrNull()
}
