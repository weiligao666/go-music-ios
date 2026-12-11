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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

sealed class ParsedLinkResult {
    data class SingleSong(val song: Song) : ParsedLinkResult()
    data class TrackCollection(val playlist: Playlist, val songs: List<Song>) : ParsedLinkResult()
}

class MusicAggregator {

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
    )

    fun providerFor(source: MusicSource): MusicProvider? = providers[source]

    fun providerFor(sourceId: String): MusicProvider? = MusicSource.fromId(sourceId)?.let { providers[it] }

    fun updateCookies(cookies: Map<String, String>) {
        providers.forEach { (src, provider) ->
            provider.updateCookie(cookies[src.id].orEmpty())
        }
    }

    fun updateCookie(sourceId: String, cookie: String) {
        providerFor(sourceId)?.updateCookie(cookie)
    }

    suspend fun searchSongs(
        keyword: String,
        sourceIds: Collection<String>,
        settings: AppSettings = AppSettings(),
        limitPerSource: Int = 15,
        page: Int = 1,
    ): List<Song> = withContext(Dispatchers.IO) {
        val sources = sourceIds.mapNotNull { MusicSource.fromId(it) }.filter { it != MusicSource.LOCAL }
            .ifEmpty { MusicSource.defaultSearchSources }
        val results = coroutineScope {
            sources.map { src ->
                async {
                    runCatching { providers[src]?.searchSongs(keyword, limitPerSource, page).orEmpty() }
                        .getOrDefault(emptyList())
                }
            }.awaitAll()
        }
        val interleaved = mutableListOf<Song>()
        val maxLen = results.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (list in results) {
                if (i < list.size) interleaved.add(list[i])
            }
        }
        applySearchFilters(interleaved, settings)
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
        val sources = sourceIds.mapNotNull { MusicSource.fromId(it) }.filter { it.supportsPlaylist }
            .ifEmpty { MusicSource.defaultSearchSources }
        coroutineScope {
            sources.map { src ->
                async {
                    runCatching { providers[src]?.searchPlaylists(keyword, limitPerSource, page).orEmpty() }
                        .getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }
    }

    suspend fun searchAlbums(
        keyword: String,
        sourceIds: Collection<String>,
        limitPerSource: Int = 10,
        page: Int = 1,
    ): List<Playlist> = withContext(Dispatchers.IO) {
        val sources = sourceIds.mapNotNull { MusicSource.fromId(it) }.filter { it.supportsAlbum }
            .ifEmpty { MusicSource.defaultSearchSources }
        coroutineScope {
            sources.map { src ->
                async {
                    runCatching { providers[src]?.searchAlbums(keyword, limitPerSource, page).orEmpty() }
                        .getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }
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
        val primary = providerFor(song.source)
        val primaryStream = runCatching { primary?.resolveStream(song, quality, forceRefresh) }.getOrNull()
        if (primaryStream != null && !primaryStream.isPreview) {
            return@withContext song to primaryStream
        }
        if (allowCrossSourceFallback) {
            val alt = findCrossSourceMatch(song, quality)
            if (alt != null) return@withContext alt
        }
        if (primaryStream != null) {
            return@withContext song to primaryStream
        }
        null
    }

    private suspend fun findCrossSourceMatch(
        target: Song,
        quality: AudioQuality,
    ): Pair<Song, ResolvedStream>? {
        val fallbackOrder = listOf(
            MusicSource.KUWO,
            MusicSource.MIGU,
            MusicSource.NETEASE,
            MusicSource.KUGOU,
            MusicSource.QQ,
            MusicSource.BILIBILI,
        ).filter { it.id != target.source }
        val query = "${target.name} ${target.artist}".trim()
        if (query.isBlank()) return null

        val targetNameNorm = normalizeTitle(target.name)
        val targetArtistNorm = normalizeTitle(target.artist)
        for (src in fallbackOrder) {
            val prov = providers[src] ?: continue
            val candidates = runCatching { prov.searchSongs(query, limit = 6) }.getOrDefault(emptyList())
            val best = candidates.firstOrNull { cand ->
                val cn = normalizeTitle(cand.name)
                val ca = normalizeTitle(cand.artist)
                (cn.contains(targetNameNorm) || targetNameNorm.contains(cn)) &&
                    (targetArtistNorm.isEmpty() || ca.contains(targetArtistNorm) || targetArtistNorm.contains(ca))
            } ?: candidates.firstOrNull { cand ->
                val cn = normalizeTitle(cand.name)
                cn.contains(targetNameNorm) || targetNameNorm.contains(cn)
            }
            if (best != null) {
                val stream = runCatching { prov.resolveStream(best, quality) }.getOrNull()
                if (stream != null && !stream.isPreview) {
                    return best to stream
                }
            }
        }
        return null
    }

    suspend fun findAlternativeSources(target: Song): List<Song> = withContext(Dispatchers.IO) {
        val query = "${target.name} ${target.artist}".trim()
        if (query.isBlank()) return@withContext emptyList()
        val sources = listOf(
            MusicSource.NETEASE, MusicSource.QQ, MusicSource.KUGOU,
            MusicSource.KUWO, MusicSource.MIGU, MusicSource.BILIBILI,
        ).filter { it.id != target.source }
        coroutineScope {
            sources.map { src ->
                async {
                    runCatching { providers[src]?.searchSongs(query, 4).orEmpty() }.getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }
    }

    suspend fun getLyrics(song: Song): ParsedLyrics = withContext(Dispatchers.IO) {
        val primary = runCatching { providerFor(song.source)?.getLyrics(song) }.getOrNull()
        if (primary != null && !primary.isEmpty) return@withContext primary
        val query = "${song.name} ${song.artist}".trim()
        if (query.isBlank()) return@withContext ParsedLyrics()
        for (src in listOf(MusicSource.NETEASE, MusicSource.KUWO, MusicSource.KUGOU, MusicSource.QQ)) {
            if (src.id == song.source) continue
            val prov = providers[src] ?: continue
            val hit = runCatching { prov.searchSongs(query, 3).firstOrNull() }.getOrNull() ?: continue
            val lrc = runCatching { prov.getLyrics(hit) }.getOrNull()
            if (lrc != null && !lrc.isEmpty) return@withContext lrc
        }
        ParsedLyrics()
    }

    suspend fun getLyricsExact(song: Song): ParsedLyrics = withContext(Dispatchers.IO) {
        val exact = runCatching { providerFor(song.source)?.getLyrics(song) }.getOrNull()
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
                    runCatching { providers[src]?.searchSongs(q, limitPerSource, page = 1).orEmpty() }
                        .getOrDefault(emptyList())
                }
            }.awaitAll()
        }
        val interleaved = mutableListOf<Song>()
        val maxLen = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (list in lists) {
                if (i < list.size) interleaved.add(list[i])
            }
        }
        interleaved.distinctBy { it.uniqueKey }
    }

    suspend fun getPlaylistDetail(sourceId: String, playlistId: String): Pair<Playlist, List<Song>>? =
        withContext(Dispatchers.IO) {
            runCatching { providerFor(sourceId)?.getPlaylistDetail(playlistId) }.getOrNull()
        }

    suspend fun getAlbumDetail(sourceId: String, albumId: String): Pair<Playlist, List<Song>>? =
        withContext(Dispatchers.IO) {
            runCatching { providerFor(sourceId)?.getAlbumDetail(albumId) }.getOrNull()
        }

    suspend fun getTopLists(sourceId: String): List<TopList> = withContext(Dispatchers.IO) {
        runCatching { providerFor(sourceId)?.getTopLists().orEmpty() }.getOrDefault(emptyList())
    }

    suspend fun getTopListSongs(sourceId: String, topListId: String, limit: Int = 100): List<Song> =
        withContext(Dispatchers.IO) {
            runCatching { providerFor(sourceId)?.getTopListSongs(topListId, limit).orEmpty() }.getOrDefault(emptyList())
        }

    suspend fun getPlaylistCategories(sourceId: String): List<PlaylistCategory> = withContext(Dispatchers.IO) {
        runCatching { providerFor(sourceId)?.getPlaylistCategories().orEmpty() }.getOrDefault(emptyList())
    }

    suspend fun getCategoryPlaylists(sourceId: String, categoryId: String, page: Int = 1, limit: Int = 24): List<Playlist> =
        withContext(Dispatchers.IO) {
            runCatching { providerFor(sourceId)?.getCategoryPlaylists(categoryId, page, limit).orEmpty() }.getOrDefault(emptyList())
        }

    suspend fun getUserPlaylists(sourceId: String): List<Playlist> = withContext(Dispatchers.IO) {
        runCatching { providerFor(sourceId)?.getUserPlaylists().orEmpty() }.getOrDefault(emptyList())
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
            Regex("hash=([a-fA-F0-9]{32})").find(targetUrl)?.groupValues?.get(1)?.let { h ->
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

        if (targetUrl.contains("qishui.com") || targetUrl.contains("qishui.douyin.com") || targetUrl.contains("luna.douyin.com")) {
            Regex("playlist_id=(\\d+)|playlist/(\\d+)").find(targetUrl)?.let { m ->
                val pid = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
                if (pid != null) {
                    return@withContext providers[MusicSource.SODA]?.getPlaylistDetail(pid)?.let {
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

        null
    }

    suspend fun parsePlaylistLink(
        rawInput: String,
        preferredSource: MusicSource? = null,
    ): Pair<Playlist, List<Song>>? = withContext(Dispatchers.IO) {
        val text = rawInput.trim()
        if (text.isEmpty()) return@withContext null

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

    private fun normalizeTitle(raw: String): String =
        raw.lowercase()
            .replace(Regex("\\([^)]*\\)|（[^）]*）|\\[[^]]*]"), "")
            .replace(Regex("[^\\p{L}\\p{Nd}]"), "")
}
