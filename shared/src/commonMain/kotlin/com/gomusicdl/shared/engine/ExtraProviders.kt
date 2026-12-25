package com.gomusicdl.shared.engine

import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.LyricLine
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.platform.PlatformText
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.concurrent.Volatile

// --- 1. Soda (汽水音乐) ---

class SodaProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.SODA

    @Volatile
    private var cookie: String = initialCookie.trim()

    @Volatile
    private var signerUrl: String = ""

    @Volatile
    private var signerToken: String = ""

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    fun updateSigner(url: String, token: String) {
        this.signerUrl = url.trim()
        this.signerToken = token.trim()
    }

    private fun headers(referer: String = "https://music.douyin.com/qishui/"): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        put("Accept", "application/json")
        put("Referer", referer)
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    private fun maybeSignUrl(targetUrl: String): String {
        val base = signerUrl.trimEnd('/')
        if (!base.startsWith("http")) return targetUrl
        return runCatching {
            val payload = JSONObject().put("url", targetUrl).put("user_agent", HttpClientFactory.UA_CHROME)
            val hdrs = buildMap {
                put("User-Agent", HttpClientFactory.UA_CHROME)
                if (signerToken.isNotBlank()) put("Authorization", "Bearer $signerToken")
            }
            val resp = parseJsonObjectOrNull(HttpClientFactory.postJson(base, payload.toString(), headers = hdrs))
            resp?.firstStr("signed_url", "url")?.takeIf { it.startsWith("http") } ?: targetUrl
        }.getOrDefault(targetUrl)
    }

    private fun getJsonOrNull(url: String): JSONObject? {
        return runCatching {
            val finalUrl = maybeSignUrl(url)
            val text = HttpClientFactory.getString(finalUrl, headers = headers())
            parseJsonObjectOrNull(text)
        }.getOrNull()
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val searchId = PlatformText.randomUuid()
        val q = HttpClientFactory.urlEncode(keyword)
        val count = limit.coerceIn(1, 20)
        val cursor = ((page - 1).coerceAtLeast(0)) * count
        val songs = mutableListOf<Song>()
        val seenIds = HashSet<String>()

        val trackUrl = "https://api.qishui.com/luna/pc/search/track?q=$q&cursor=$cursor&count=$count&search_id=$searchId&search_method=input&aid=386088&device_platform=web&channel=pc_web"
        getJsonOrNull(trackUrl)?.optJSONArray("result_groups")?.forEachObject { group ->
            group.optJSONArray("data")?.forEachObject { entry ->
                val track = entry.optJSONObject("entity")?.optJSONObject("track") ?: return@forEachObject
                parseSodaTrack(track)?.let { if (seenIds.add(it.id)) songs.add(it) }
            }
        }
        if (songs.isNotEmpty()) return songs.take(count)

        val allUrl = "https://api.qishui.com/luna/pc/search/all?q=$q&cursor=$cursor&count=$count&search_id=$searchId&search_method=input&aid=386088&device_platform=web&channel=pc_web"
        val allObj = getJsonOrNull(allUrl)
        var firstPlaylistId = ""
        allObj?.optJSONArray("result_groups")?.forEachObject { group ->
            group.optJSONArray("data")?.forEachObject { entry ->
                val entity = entry.optJSONObject("entity") ?: return@forEachObject
                entity.optJSONObject("track")?.let { tr ->
                    parseSodaTrack(tr)?.let { if (seenIds.add(it.id)) songs.add(it) }
                }
                if (firstPlaylistId.isEmpty()) {
                    firstPlaylistId = entity.optJSONObject("playlist")?.str("id").orEmpty()
                }
            }
        }

        if (page == 1 && songs.size < minOf(count, 10) && firstPlaylistId.isNotEmpty()) {
            runCatching {
                getPlaylistDetail(firstPlaylistId)?.second?.forEach { s ->
                    if (songs.size < count && seenIds.add(s.id)) {
                        val kwLower = keyword.trim().lowercase()
                        if (s.name.lowercase().contains(kwLower) ||
                            s.artist.lowercase().contains(kwLower) ||
                            songs.size < 6
                        ) {
                            songs.add(s)
                        }
                    }
                }
            }
        }
        return songs.take(count)
    }

    override fun searchPlaylists(keyword: String, limit: Int, page: Int): List<Playlist> {
        val searchId = PlatformText.randomUuid()
        val q = HttpClientFactory.urlEncode(keyword)
        val count = limit.coerceIn(1, 20)
        val cursor = ((page - 1).coerceAtLeast(0)) * count
        val url = "https://api.qishui.com/luna/pc/search/playlist?q=$q&cursor=$cursor&count=$count&search_id=$searchId&search_method=input&aid=386088&device_platform=web&channel=pc_web"
        val obj = getJsonOrNull(url)
            ?: getJsonOrNull("https://api.qishui.com/luna/pc/search/all?q=$q&cursor=$cursor&count=$count&search_id=$searchId&search_method=input&aid=386088&device_platform=web&channel=pc_web")
            ?: return emptyList()
        val groups = obj.optJSONArray("result_groups") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        groups.forEachObject { group ->
            group.optJSONArray("data")?.forEachObject { entry ->
                val pl = entry.optJSONObject("entity")?.optJSONObject("playlist") ?: return@forEachObject
                val id = pl.str("id")
                if (id.isEmpty()) return@forEachObject
                out.add(
                    Playlist(
                        id = id,
                        name = pl.firstStr("title", "public_title"),
                        cover = buildSodaImage(pl.optJSONObject("url_cover")),
                        trackCount = pl.optInt("count_tracks"),
                        playCount = pl.optLong("play_count"),
                        creator = pl.optJSONObject("owner")?.firstStr("nickname", "public_name").orEmpty(),
                        description = pl.str("desc"),
                        source = source.id,
                        link = "https://www.qishui.com/playlist/$id",
                    )
                )
            }
        }
        return out
    }

    override fun searchAlbums(keyword: String, limit: Int, page: Int): List<Playlist> {
        val searchId = PlatformText.randomUuid()
        val q = HttpClientFactory.urlEncode(keyword)
        val count = limit.coerceIn(1, 20)
        val cursor = ((page - 1).coerceAtLeast(0)) * count
        val url = "https://api.qishui.com/luna/pc/search/album?q=$q&cursor=$cursor&count=$count&search_id=$searchId&search_method=input&aid=386088&device_platform=web&channel=pc_web"
        val obj = getJsonOrNull(url)
            ?: getJsonOrNull("https://api.qishui.com/luna/pc/search/all?q=$q&cursor=$cursor&count=$count&search_id=$searchId&search_method=input&aid=386088&device_platform=web&channel=pc_web")
            ?: return emptyList()
        val groups = obj.optJSONArray("result_groups") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        val seen = HashSet<String>()
        groups.forEachObject { group ->
            group.optJSONArray("data")?.forEachObject { entry ->
                val al = entry.optJSONObject("entity")?.optJSONObject("album") ?: return@forEachObject
                val id = al.str("id")
                if (id.isEmpty() || !seen.add(id)) return@forEachObject
                val artists = mutableListOf<String>()
                al.optJSONArray("artists")?.forEachObject { a ->
                    val n = a.str("name")
                    if (n.isNotEmpty()) artists.add(n)
                }
                out.add(
                    Playlist(
                        id = id,
                        name = al.str("name"),
                        cover = buildSodaImage(al.optJSONObject("url_cover")),
                        trackCount = al.optInt("count_tracks"),
                        creator = artists.joinToString(" / "),
                        description = al.str("desc"),
                        source = source.id,
                        link = "https://music.douyin.com/qishui/share/album?album_id=$id",
                        isAlbum = true,
                    )
                )
            }
        }
        return out.take(count)
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val trackId = song.extra["track_id"]?.ifBlank { null } ?: song.id
        if (trackId.isBlank()) return null

        val v2Url = "https://api.qishui.com/luna/pc/track_v2?track_id=$trackId&aid=386088&device_platform=web&channel=pc_web"
        val resp = getJsonOrNull(v2Url)
        val player = resp?.optJSONObject("track_player")
        if (player != null) {
            val videoModelStr = player.str("video_model")
            if (videoModelStr.isNotEmpty()) {
                parseVideoModel(videoModelStr)?.let { return it }
            }
            val playerInfoUrl = player.str("url_player_info")
            if (playerInfoUrl.startsWith("http")) {
                val piObj = getJsonOrNull(playerInfoUrl)
                val playList = piObj?.optJSONObject("Result")?.optJSONObject("Data")?.optJSONArray("PlayInfoList")
                    ?: piObj?.optJSONArray("play_info_list")
                var best: ResolvedStream? = null
                playList?.forEachObject { item ->
                    val mainU = item.firstStr("MainPlayUrl", "main_play_url")
                    val backupU = item.firstStr("BackupPlayUrl", "backup_play_url")
                    val u = mainU.ifEmpty { backupU }
                    if (!u.startsWith("http")) return@forEachObject
                    val backups = if (mainU.startsWith("http") && backupU.startsWith("http") && backupU != mainU) {
                        listOf(backupU)
                    } else emptyList()
                    val br = item.optInt("Bitrate").takeIf { it > 0 } ?: item.optInt("bitrate")
                    val auth = item.firstStr("PlayAuth", "play_auth")
                    val fmt = item.firstStr("Format", "format").lowercase().ifEmpty { inferExtFromUrl(u, "m4a") }
                    val candidate = ResolvedStream(
                        url = u,
                        ext = if (fmt == "mp4") "m4a" else fmt,
                        bitrate = if (br > 10000) br / 1000 else br,
                        size = item.optLong("Size").takeIf { it > 0 } ?: item.optLong("size"),
                        headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
                        backupUrls = backups,
                        encryptedMode = if (auth.isNotEmpty()) "soda_cenc" else "",
                        decryptKey = auth,
                    )
                    if (best == null || candidate.bitrate > best!!.bitrate) best = candidate
                }
                if (best != null) return best
            }
        }

        val opt = fetchShareTrackOption(trackId, attempts = 2) ?: return null
        return buildShareStream(opt, song)
    }

    internal fun buildShareStream(opt: JSONObject, song: Song): ResolvedStream? {
        val directUrl = opt.str("url").ensureHttps()
        if (!directUrl.startsWith("http")) return null
        val brRaw = opt.optInt("bitRate").takeIf { it > 0 } ?: 128_000
        val brKbps = if (brRaw > 10_000) brRaw / 1000 else brRaw
        val optDurSec = parseSodaDurationSec(opt)
        val level = opt.firstStr("group_playable_level", "playable_level").lowercase()
        val previewStart = opt.optDouble("previewStart", opt.optDouble("preview_start", 0.0))
        val previewEnd = opt.optDouble("previewEnd", opt.optDouble("preview_end", 0.0))
        val hasPreviewWindow = previewStart > 0.05 ||
            (previewEnd > 0.0 && optDurSec > 0 && previewEnd - previewStart < optDurSec - 5.0)
        val isVipTrial = opt.optBoolean("isPreview", false) ||
            (level.isNotEmpty() && level != "free") ||
            hasPreviewWindow ||
            (song.isVip && cookie.isBlank() && level.isEmpty())
        return ResolvedStream(
            url = directUrl,
            ext = inferExtFromUrl(directUrl, "m4a"),
            bitrate = brKbps.coerceAtLeast(128),
            headers = mapOf(
                "User-Agent" to HttpClientFactory.UA_MOBILE_IPHONE,
                "Referer" to "https://music.douyin.com/",
            ),
            isPreview = isVipTrial,
        )
    }

    internal fun fetchShareTrackOption(trackId: String, attempts: Int = 1): JSONObject? {
        repeat(attempts.coerceAtLeast(1)) {
            val opt = runCatching {
                val shareUrl = "https://music.douyin.com/qishui/share/track?track_id=${HttpClientFactory.urlEncode(trackId)}"
                val html = HttpClientFactory.getString(
                    shareUrl,
                    headers = buildMap {
                        put("User-Agent", HttpClientFactory.UA_MOBILE_IPHONE)
                        if (cookie.isNotBlank()) put("Cookie", cookie)
                    },
                )
                val routerObj = extractBalancedJsonAfter(html, "_ROUTER_DATA") ?: return@runCatching null
                routerObj.optJSONObject("loaderData")
                    ?.optJSONObject("track_page")
                    ?.optJSONObject("audioWithLyricsOption")
            }.getOrNull()
            if (opt != null) return opt
        }
        return null
    }

    private fun parseVideoModel(videoModelStr: String): ResolvedStream? {
        return try {
            val vm = JSONObject(videoModelStr)
            val list = vm.optJSONObject("video_list") ?: return null
            var best: ResolvedStream? = null
            for (k in list.keys()) {
                val item = list.optJSONObject(k) ?: continue
                val mainB64 = item.str("main_url")
                val u = decodeSodaUrl(mainB64)
                if (!u.startsWith("http")) continue
                val backupU = decodeSodaUrl(item.str("backup_url_1"))
                val backups = if (backupU.startsWith("http") && backupU != u) listOf(backupU) else emptyList()
                val br = item.optInt("bitrate")
                val auth = item.str("spade_a")
                val cand = ResolvedStream(
                    url = u,
                    ext = "m4a",
                    bitrate = if (br > 10000) br / 1000 else br,
                    size = item.optLong("size"),
                    headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
                    backupUrls = backups,
                    encryptedMode = if (auth.isNotEmpty()) "soda_cenc" else "",
                    decryptKey = auth,
                )
                if (best == null || cand.bitrate > best!!.bitrate) best = cand
            }
            best
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeSodaUrl(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        return if (t.startsWith("http")) t else runCatching {
            CryptoUtils.base64Decode(t).decodeToString()
        }.getOrDefault("")
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val trackId = song.extra["track_id"]?.ifBlank { null } ?: song.id
        if (trackId.isBlank()) return ParsedLyrics()

        val v2Url = "https://api.qishui.com/luna/pc/track_v2?track_id=$trackId&aid=386088&device_platform=web&channel=pc_web"
        val lyricText = getJsonOrNull(v2Url)?.optJSONObject("lyric")?.str("content").orEmpty()
        if (lyricText.isNotBlank()) {
            val parsed = LyricParser.parseSodaLyric(lyricText)
            if (!parsed.isEmpty) return parsed
        }

        val opt = fetchShareTrackOption(trackId) ?: return ParsedLyrics()
        val lrcObj = opt.optJSONObject("lyrics") ?: return ParsedLyrics()
        val rawContent = lrcObj.str("content")
        if (rawContent.isNotBlank()) {
            val parsed = LyricParser.parseSodaLyric(rawContent)
            if (!parsed.isEmpty) return parsed
        }
        val sentences = lrcObj.optJSONArray("sentences") ?: return ParsedLyrics()
        val lines = mutableListOf<LyricLine>()
        sentences.forEachObject { s ->
            val startMs = s.optLong("startMs", -1L).takeIf { it >= 0L } ?: s.optLong("start_ms", 0L)
            val endMs = s.optLong("endMs", startMs + 3000L)
            val text = buildString {
                val direct = s.firstStr("text", "content")
                if (direct.isNotEmpty()) {
                    append(direct)
                } else {
                    s.optJSONArray("words")?.forEachObject { w -> append(w.firstStr("text", "word")) }
                }
            }.trim()
            if (text.isNotEmpty()) {
                lines.add(LyricLine(startMs = startMs, endMs = endMs.coerceAtLeast(startMs), text = text))
            }
        }
        return if (lines.isEmpty()) ParsedLyrics() else ParsedLyrics(lines = lines.sortedBy { it.startMs })
    }

    override fun getSongById(songId: String): Song? {
        val v2Url = "https://api.qishui.com/luna/pc/track_v2?track_id=$songId&aid=386088&device_platform=web&channel=pc_web"
        getJsonOrNull(v2Url)?.let { resp ->
            val track = resp.optJSONObject("track") ?: resp.optJSONObject("track_info")
            if (track != null) parseSodaTrack(track)?.let { return it }
        }
        val opt = fetchShareTrackOption(songId) ?: return null
        val name = opt.firstStr("trackName", "name")
        if (name.isEmpty()) return null
        return Song(
            id = songId,
            name = name,
            artist = opt.firstStr("artistName", "author"),
            album = opt.firstStr("albumName", "album_name"),
            albumId = opt.firstStr("album_id", "albumId"),
            duration = parseSodaDurationSec(opt),
            source = source.id,
            ext = "m4a",
            cover = opt.firstStr("coverURL", "coverUrl").ensureHttps(),
            link = "https://www.qishui.com/track/$songId",
            extra = mapOf("track_id" to songId),
        )
    }

    internal fun parseSodaDurationSec(obj: JSONObject): Int {
        val d = obj.optDouble("duration", 0.0)
        if (d.isNaN() || d <= 0.0) return 0
        return if (d > 10_000.0) (d / 1000.0).toInt() else (d + 0.5).toInt()
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val url = "https://api.qishui.com/luna/pc/playlist/detail?playlist_id=$playlistId&cursor=0&cnt=100&aid=386088&device_platform=web&channel=pc_web"
        val obj = getJsonOrNull(url) ?: return null
        val plObj = obj.optJSONObject("playlist") ?: return null
        val songs = mutableListOf<Song>()
        obj.optJSONArray("media_resources")?.forEachObject { mr ->
            val track = mr.optJSONObject("entity")?.optJSONObject("track_wrapper")?.optJSONObject("track")
                ?: return@forEachObject
            parseSodaTrack(track)?.let { songs.add(it) }
        }
        val pl = Playlist(
            id = playlistId,
            name = plObj.firstStr("title", "public_title").ifEmpty { "汽水歌单 $playlistId" },
            cover = buildSodaImage(plObj.optJSONObject("url_cover")),
            trackCount = plObj.optInt("count_tracks").takeIf { it > 0 } ?: songs.size,
            playCount = plObj.optLong("play_count"),
            creator = plObj.optJSONObject("owner")?.firstStr("nickname", "public_name").orEmpty(),
            description = plObj.str("desc"),
            source = source.id,
            link = "https://www.qishui.com/playlist/$playlistId",
        )
        return pl to songs
    }

    override fun getAlbumDetail(albumId: String): Pair<Playlist, List<Song>>? {
        val pcUrl = "https://api.qishui.com/luna/pc/albums/$albumId?aid=386088&device_platform=web&channel=pc_web"
        val pcObj = getJsonOrNull(pcUrl)
        val info = pcObj?.optJSONObject("album_info")
        if (info != null) {
            val songs = mutableListOf<Song>()
            pcObj.optJSONArray("tracks")?.forEachObject { tr ->
                parseSodaTrack(tr)?.let { songs.add(it) }
            }
            val artists = mutableListOf<String>()
            info.optJSONArray("artists")?.forEachObject { a ->
                val n = a.str("name")
                if (n.isNotEmpty()) artists.add(n)
            }
            val stats = info.optJSONObject("stats")
            val album = Playlist(
                id = albumId,
                name = info.str("name").ifEmpty { "汽水专辑 $albumId" },
                cover = buildSodaImage(info.optJSONObject("url_cover")),
                trackCount = info.optInt("count_tracks").takeIf { it > 0 } ?: songs.size,
                playCount = stats?.optLong("play_count") ?: 0L,
                creator = artists.joinToString(" / "),
                description = info.firstStr("intro", "desc"),
                source = source.id,
                link = "https://music.douyin.com/qishui/share/album?album_id=$albumId",
                isAlbum = true,
            )
            return album to songs.distinctBy { it.id }
        }
        val url = "https://api.qishui.com/luna/pc/album/detail?album_id=$albumId&cursor=0&cnt=100&aid=386088&device_platform=web&channel=pc_web"
        val obj = getJsonOrNull(url) ?: return null
        val alObj = obj.optJSONObject("album") ?: return null
        val songs = mutableListOf<Song>()
        obj.optJSONArray("media_resources")?.forEachObject { mr ->
            val track = mr.optJSONObject("entity")?.optJSONObject("track_wrapper")?.optJSONObject("track")
                ?: mr.optJSONObject("entity")?.optJSONObject("track")
                ?: return@forEachObject
            parseSodaTrack(track)?.let { songs.add(it) }
        }
        obj.optJSONArray("tracks")?.forEachObject { tr ->
            parseSodaTrack(tr)?.let { songs.add(it) }
        }
        val artists = mutableListOf<String>()
        alObj.optJSONArray("artists")?.forEachObject { a ->
            val n = a.str("name")
            if (n.isNotEmpty()) artists.add(n)
        }
        val album = Playlist(
            id = albumId,
            name = alObj.str("name").ifEmpty { "汽水专辑 $albumId" },
            cover = buildSodaImage(alObj.optJSONObject("url_cover")),
            trackCount = alObj.optInt("count_tracks").takeIf { it > 0 } ?: songs.size,
            creator = artists.joinToString(" / "),
            description = alObj.str("desc"),
            source = source.id,
            link = "https://music.douyin.com/qishui/share/album?album_id=$albumId",
            isAlbum = true,
        )
        return album to songs.distinctBy { it.id }
    }

    private fun parseSodaTrack(track: JSONObject): Song? {
        val id = track.str("id")
        val name = track.str("name")
        if (id.isEmpty() || name.isEmpty()) return null
        val artists = mutableListOf<String>()
        track.optJSONArray("artists")?.forEachObject { a -> artists.add(a.str("name")) }
        val al = track.optJSONObject("album")
        val cover = buildSodaImage(al?.optJSONObject("url_cover"))
        val label = track.optJSONObject("label_info")
        val isVip = label?.optBoolean("only_vip_playable") == true
        return Song(
            id = id,
            name = name,
            artist = artists.joinToString(" / "),
            album = al?.str("name").orEmpty(),
            albumId = al?.str("id").orEmpty(),
            duration = ((track.optLong("duration").takeIf { it > 0 } ?: track.optLong("duration_ms")) / 1000L).toInt(),
            source = source.id,
            ext = "m4a",
            cover = cover,
            link = "https://www.qishui.com/track/$id",
            extra = mapOf("track_id" to id),
            isVip = isVip,
        )
    }

    private fun buildSodaImage(img: JSONObject?): String {
        if (img == null) return ""
        val urls = img.optJSONArray("urls")
        val first = urls?.optString(0)?.takeIf { it.startsWith("http") }
        val uri = img.str("uri")
        return when {
            !first.isNullOrBlank() && uri.isNotEmpty() -> "$first$uri~c5_300x300.jpg"
            !first.isNullOrBlank() -> first
            uri.isNotEmpty() -> "https://p3-luna.douyinpic.com/img/$uri~c5_300x300.jpg"
            else -> ""
        }
    }
}

// --- 2. 5sing ---

class FivesingProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.FIVESING

    @Volatile
    private var cookie: String = initialCookie.trim()

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    private fun headers(): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val url = "http://search.5sing.kugou.com/home/json?keyword=$q&sort=1&page=${page.coerceAtLeast(1)}&filter=0&type=0"
        val arr = parseJsonObjectOrNull(HttpClientFactory.getString(url, headers = headers()))
            ?.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<Song>()
        arr.forEachObject { item ->
            val songId = item.optLong("songId")
            val type = item.str("typeEname")
            if (songId <= 0 || type.isEmpty()) return@forEachObject
            val sz = item.optLong("songSize")
            out.add(
                Song(
                    id = "$songId|$type",
                    name = HttpClientFactory.stripHtmlTags(item.str("songName")),
                    artist = HttpClientFactory.stripHtmlTags(item.str("singer")),
                    duration = if (sz > 0) ((sz * 8) / 320_000).toInt() else 0,
                    size = sz,
                    bitrate = 320,
                    source = source.id,
                    ext = "mp3",
                    link = "https://5sing.kugou.com/$type/$songId.html",
                    extra = mapOf("songid" to songId.toString(), "songtype" to type),
                )
            )
        }
        return out.take(limit)
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val songId = song.extra["songid"]?.ifBlank { null } ?: song.id.substringBefore('|')
        val songType = song.extra["songtype"]?.ifBlank { null } ?: song.id.substringAfter('|', "yc")
        val url = "http://mobileapi.5sing.kugou.com/song/getSongUrl?songid=$songId&songtype=$songType"
        val data = parseJsonObjectOrNull(HttpClientFactory.getString(url, headers = headers()))
            ?.optJSONObject("data") ?: return null
        return buildFivesingStream(data, quality)
    }

    internal fun buildFivesingStream(data: JSONObject, quality: AudioQuality): ResolvedStream? {
        val sqUrls = listOf(data.str("squrl"), data.str("squrl_backup")).filter { it.startsWith("http") }.distinct()
        val hqUrls = listOf(data.str("hqurl"), data.str("hqurl_backup")).filter { it.startsWith("http") }.distinct()
        val lqUrls = listOf(data.str("lqurl"), data.str("lqurl_backup")).filter { it.startsWith("http") }.distinct()
        val (tierUrls, defaultBr) = when (quality) {
            AudioQuality.LOW, AudioQuality.STANDARD -> when {
                lqUrls.isNotEmpty() -> lqUrls to 128
                hqUrls.isNotEmpty() -> hqUrls to 192
                else -> sqUrls to 320
            }
            AudioQuality.HIGHER -> when {
                hqUrls.isNotEmpty() -> hqUrls to 192
                lqUrls.isNotEmpty() -> lqUrls to 128
                else -> sqUrls to 320
            }
            else -> when {
                sqUrls.isNotEmpty() -> sqUrls to 320
                hqUrls.isNotEmpty() -> hqUrls to 192
                else -> lqUrls to 128
            }
        }
        val primary = tierUrls.firstOrNull() ?: return null
        val ext = inferExtFromUrl(primary, "mp3")
        val realBr = if (ext in setOf("flac", "wav", "ape")) 900 else defaultBr
        val backups = (tierUrls.drop(1) + hqUrls + lqUrls).filter { it != primary }.distinct()
        return ResolvedStream(
            url = primary,
            ext = ext,
            bitrate = realBr,
            headers = headers(),
            backupUrls = backups,
        )
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val songId = song.extra["songid"]?.ifBlank { null } ?: song.id.substringBefore('|')
        val songType = song.extra["songtype"]?.ifBlank { null } ?: song.id.substringAfter('|', "yc")
        return try {
            val data = parseJsonObjectOrNull(
                HttpClientFactory.getString(
                    "http://mobileapi.5sing.kugou.com/song/newget?songid=$songId&songtype=$songType",
                    headers = headers(),
                )
            )?.optJSONObject("data") ?: return ParsedLyrics()
            val lrc = data.firstStr("dynamicWords", "SW")
            LyricParser.parseAuto(lrc)
        } catch (_: Exception) {
            ParsedLyrics()
        }
    }

    override fun getSongById(songId: String): Song? {
        val idPart = songId.substringBefore('|').trim()
        if (idPart.isEmpty()) return null
        val candidateTypes = if (songId.contains('|')) {
            listOf(songId.substringAfter('|').ifBlank { "yc" })
        } else {
            listOf("yc", "fc", "bz")
        }
        for (type in candidateTypes) {
            val data = runCatching {
                parseJsonObjectOrNull(
                    HttpClientFactory.getString(
                        "http://mobileapi.5sing.kugou.com/song/newget?songid=$idPart&songtype=$type",
                        headers = headers(),
                    )
                )?.optJSONObject("data")
            }.getOrNull() ?: continue
            val name = data.firstStr("SN", "songName")
            if (name.isEmpty()) continue
            val user = data.optJSONObject("user")
            val artist = user?.firstStr("NN", "nickname").orEmpty().ifBlank { data.str("singer") }
            val cover = user?.str("I").orEmpty().ensureHttps()
            return Song(
                id = "$idPart|$type",
                name = HttpClientFactory.stripHtmlTags(name),
                artist = HttpClientFactory.stripHtmlTags(artist),
                source = source.id,
                ext = "mp3",
                bitrate = 320,
                cover = cover,
                link = "https://5sing.kugou.com/$type/$idPart.html",
                extra = mapOf("songid" to idPart, "songtype" to type),
            )
        }
        return null
    }
}

// --- 3. Qianqian (千千音乐) ---

class QianqianProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.QIANQIAN

    @Volatile
    private var cookie: String = initialCookie.trim()

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    private fun headers(): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        put("Referer", "https://music.91q.com/player")
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    private fun signedGet(path: String, params: MutableMap<String, String>): JSONObject {
        CryptoUtils.qianqianSignParams(params)
        val q = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
        return JSONObject(HttpClientFactory.getString("https://music.91q.com$path?$q", headers = headers()))
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val resp = signedGet(
            "/v1/search",
            linkedMapOf("word" to keyword, "type" to "1", "pageNo" to page.coerceAtLeast(1).toString(), "pageSize" to limit.coerceIn(1, 20).toString())
        )
        val arr = resp.optJSONObject("data")?.optJSONArray("typeTrack") ?: return emptyList()
        val out = mutableListOf<Song>()
        arr.forEachObject { item ->
            parseQianqianTrack(item)?.let { out.add(it) }
        }
        return out
    }

    override fun searchAlbums(keyword: String, limit: Int, page: Int): List<Playlist> {
        val resp = signedGet(
            "/v1/search",
            linkedMapOf("word" to keyword, "type" to "3", "pageNo" to page.coerceAtLeast(1).toString(), "pageSize" to limit.coerceIn(1, 20).toString())
        )
        val arr = resp.optJSONObject("data")?.optJSONArray("typeAlbum") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val code = item.firstStr("albumAssetCode", "assetId")
            val title = item.str("title")
            if (code.isEmpty() || title.isEmpty()) return@forEachObject
            val artists = mutableListOf<String>()
            item.optJSONArray("artist")?.forEachObject { a ->
                val n = a.str("name")
                if (n.isNotEmpty()) artists.add(n)
            }
            out.add(
                Playlist(
                    id = code,
                    name = title,
                    cover = item.str("pic").ensureHttps(),
                    trackCount = item.optJSONArray("trackList")?.length() ?: 0,
                    creator = artists.joinToString(" / "),
                    description = item.firstStr("introduce", "desc"),
                    source = source.id,
                    link = "https://music.91q.com/album/$code",
                    isAlbum = true,
                )
            )
        }
        return out
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val tsid = song.extra["tsid"]?.ifBlank { null } ?: song.id
        val rates = when (quality) {
            AudioQuality.LOW -> listOf("64", "128")
            AudioQuality.STANDARD -> listOf("128", "64")
            else -> listOf("3000", "320", "128", "64")
        }
        var previewFallback: ResolvedStream? = null
        for (rate in rates) {
            try {
                val resp = signedGet("/v1/song/tracklink", linkedMapOf("TSID" to tsid, "rate" to rate))
                val data = resp.optJSONObject("data") ?: continue
                val mainPath = data.str("path")
                val trailPath = data.optJSONObject("trail_audio_info")?.str("path").orEmpty()
                val path = mainPath.ifEmpty { trailPath }
                if (!path.startsWith("http")) continue
                val isTrail = mainPath.isEmpty() && trailPath.isNotEmpty()
                val fmt = data.str("format").lowercase().ifEmpty { inferExtFromUrl(path, "mp3") }
                val actualRate = data.optInt("rate").takeIf { it > 0 }
                    ?: rate.toIntOrNull()?.coerceAtMost(1500)
                    ?: 128
                val candidate = ResolvedStream(
                    url = path,
                    ext = fmt,
                    bitrate = if (fmt == "flac" && actualRate < 700) 900 else actualRate.coerceAtMost(2000),
                    size = data.optLong("size"),
                    headers = headers(),
                    isPreview = isTrail,
                )
                if (!isTrail) return candidate
                if (previewFallback == null) previewFallback = candidate
            } catch (_: Exception) {
            }
        }
        return previewFallback
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val tsid = song.extra["tsid"]?.ifBlank { null } ?: song.id
        return try {
            val resp = signedGet("/v1/song/info", linkedMapOf("TSID" to tsid))
            val lrcUrl = resp.optJSONArray("data")?.optJSONObject(0)?.str("lyric").orEmpty()
            if (lrcUrl.startsWith("http")) {
                LyricParser.parseAuto(HttpClientFactory.getString(lrcUrl, headers = headers()))
            } else ParsedLyrics()
        } catch (_: Exception) {
            ParsedLyrics()
        }
    }

    override fun getSongById(songId: String): Song? {
        return runCatching {
            val resp = signedGet("/v1/song/info", linkedMapOf("TSID" to songId))
            val item = resp.optJSONArray("data")?.optJSONObject(0) ?: return null
            parseQianqianTrack(item)
        }.getOrNull()
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val resp = signedGet("/v1/tracklist/info", linkedMapOf("id" to playlistId, "type" to "0"))
        val data = resp.optJSONObject("data") ?: return null
        val songs = mutableListOf<Song>()
        data.optJSONArray("trackList")?.forEachObject { item ->
            parseQianqianTrack(item)?.let { songs.add(it) }
        }
        val pl = Playlist(
            id = playlistId,
            name = data.str("title").ifEmpty { "千千歌单 $playlistId" },
            cover = data.str("pic").ensureHttps(),
            trackCount = data.optInt("trackCount").takeIf { it > 0 } ?: songs.size,
            creator = data.firstStr("creator", "author", "userName"),
            description = data.firstStr("desc", "description"),
            source = source.id,
            link = "https://music.91q.com/songlist/$playlistId",
        )
        return pl to songs
    }

    override fun getAlbumDetail(albumId: String): Pair<Playlist, List<Song>>? {
        val resp = signedGet("/v1/album/info", linkedMapOf("albumAssetCode" to albumId))
        val data = resp.optJSONObject("data") ?: return null
        val albumCover = data.str("pic").ensureHttps()
        val albumTitle = data.str("title").ifEmpty { "千千专辑 $albumId" }
        val artists = mutableListOf<String>()
        data.optJSONArray("artist")?.forEachObject { a ->
            val n = a.str("name")
            if (n.isNotEmpty()) artists.add(n)
        }
        val songs = mutableListOf<Song>()
        data.optJSONArray("trackList")?.forEachObject { item ->
            parseQianqianTrack(item, defaultAlbum = albumTitle, defaultCover = albumCover)?.let { songs.add(it) }
        }
        val album = Playlist(
            id = albumId,
            name = albumTitle,
            cover = albumCover,
            trackCount = songs.size,
            creator = artists.joinToString(" / "),
            description = data.firstStr("introduce", "desc"),
            source = source.id,
            link = "https://music.91q.com/album/$albumId",
            isAlbum = true,
        )
        return album to songs
    }

    private fun parseQianqianTrack(item: JSONObject, defaultAlbum: String = "", defaultCover: String = ""): Song? {
        val tsid = item.firstStr("TSID", "assetId")
        val title = item.str("title")
        if (tsid.isEmpty() || title.isEmpty()) return null
        val artists = mutableListOf<String>()
        item.optJSONArray("artist")?.forEachObject { a ->
            val n = a.str("name")
            if (n.isNotEmpty()) artists.add(n)
        }
        if (artists.isEmpty()) {
            val singleArtist = item.str("artist")
            if (singleArtist.isNotBlank() && !singleArtist.startsWith("[")) artists.add(singleArtist)
        }
        return Song(
            id = tsid,
            name = title,
            artist = artists.joinToString(" / "),
            album = item.str("albumTitle").ifBlank { defaultAlbum },
            albumId = item.str("albumAssetCode"),
            duration = item.optInt("duration"),
            bitrate = 320,
            source = source.id,
            ext = "mp3",
            cover = item.str("pic").ensureHttps().ifBlank { defaultCover },
            link = "https://music.91q.com/song/$tsid",
            extra = mapOf("tsid" to tsid),
            isVip = item.optInt("isVip") != 0,
        )
    }
}

// --- 4. Jamendo ---

class JamendoProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.JAMENDO

    @Volatile
    private var cookie: String = initialCookie.trim()

    @Volatile
    private var jamVersion: String = DEFAULT_JAM_VERSION

    @Volatile
    private var featuredCache: Pair<Long, JSONArray>? = null

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    private fun extractV3ClientId(): String {
        val raw = cookie.trim()
        if (raw.matches(Regex("^[0-9a-fA-F]{8}$"))) return raw
        val map = HttpClientFactory.parseCookieMap(raw)
        return map["client_id"].orEmpty().trim()
    }

    private fun jamHeaders(apiPath: String): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        put("Referer", "https://www.jamendo.com/start")
        put("X-Jam-Version", jamVersion)
        put("X-Jam-Call", CryptoUtils.jamendoXJamCall(apiPath))
        if (cookie.isNotBlank() && !cookie.matches(Regex("^[0-9a-fA-F]{8}$"))) {
            put("Cookie", cookie)
        }
    }

    private fun refreshJamVersionIfNeeded(): Boolean {
        return runCatching {
            val html = HttpClientFactory.getString("https://www.jamendo.com/start", headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME))
            val scriptPath = Regex("""src="([^"]*main-build\.[0-9]+\.js[^"]*)"""").find(html)?.groupValues?.get(1) ?: return false
            val scriptUrl = when {
                scriptPath.startsWith("http") -> scriptPath
                scriptPath.startsWith("//") -> "https:$scriptPath"
                else -> "https://www.jamendo.com$scriptPath"
            }
            val js = HttpClientFactory.getString(scriptUrl, headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME))
            val verNum = Regex("""currentVersion\s*:\s*parseInt\("(\d+)"\)""").find(js)?.groupValues?.get(1)?.toLongOrNull()
                ?: return false
            val nextVer = verNum.toString(36)
            if (nextVer.isNotBlank()) {
                jamVersion = nextVer
                true
            } else false
        }.getOrDefault(false)
    }

    private fun jamGetArray(apiPath: String, query: String): JSONArray? {
        val url = "https://www.jamendo.com$apiPath?$query"
        return try {
            parseJsonArrayOrNull(HttpClientFactory.getString(url, headers = jamHeaders(apiPath)))
        } catch (_: Exception) {
            if (refreshJamVersionIfNeeded()) {
                runCatching { parseJsonArrayOrNull(HttpClientFactory.getString(url, headers = jamHeaders(apiPath))) }.getOrNull()
            } else null
        }
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val lim = limit.coerceIn(1, 20)
        val offset = ((page - 1).coerceAtLeast(0)) * lim
        val q = HttpClientFactory.urlEncode(keyword)

        val clientId = extractV3ClientId()
        if (clientId.isNotEmpty()) {
            runCatching {
                val v3Url = "https://api.jamendo.com/v3.0/tracks/?client_id=${HttpClientFactory.urlEncode(clientId)}&format=json&limit=$lim&offset=$offset&search=$q&audioformat=mp32"
                val results = parseJsonObjectOrNull(HttpClientFactory.getString(v3Url))?.optJSONArray("results")
                if (results != null && results.length() > 0) {
                    val v3Songs = mutableListOf<Song>()
                    results.forEachObject { item ->
                        val id = item.str("id")
                        val name = item.str("name")
                        if (id.isEmpty() || name.isEmpty()) return@forEachObject
                        val audio = item.firstStr("audiodownload", "audio")
                        v3Songs.add(
                            Song(
                                id = id,
                                name = name,
                                artist = item.str("artist_name"),
                                album = item.str("album_name"),
                                albumId = item.str("album_id"),
                                duration = item.optInt("duration"),
                                bitrate = 192,
                                source = source.id,
                                url = audio,
                                ext = "mp3",
                                cover = item.str("image").ensureHttps(),
                                link = item.str("shareurl").ifBlank { "https://www.jamendo.com/track/$id" },
                            )
                        )
                    }
                    if (v3Songs.isNotEmpty()) return v3Songs
                }
            }
        }

        val searchQuery = buildString {
            append("query=").append(q).append("&type=track&limit=").append(lim)
            if (offset > 0) append("&offset=").append(offset)
            append("&identities=www")
        }
        jamGetArray("/api/search", searchQuery)?.let { arr ->
            val parsed = parseWebTracksWithArtists(arr)
            if (parsed.isNotEmpty()) return parsed.take(lim)
        }

        val featured = fetchFeaturedPlaylists() ?: return emptyList()
        val kwLower = keyword.trim().lowercase()
        val matchedTrackIds = LinkedHashSet<Int>()
        val fallbackTrackIds = LinkedHashSet<Int>()

        featured.forEachObject { pl ->
            val plText = "${pl.str("name")} ${pl.str("description")}".lowercase()
            val plMatches = kwLower.isEmpty() || plText.contains(kwLower)
            pl.optJSONArray("tracks")?.forEachObject { t ->
                val tid = t.optInt("id")
                if (tid > 0) {
                    if (plMatches && matchedTrackIds.size < 60) matchedTrackIds.add(tid)
                    if (fallbackTrackIds.size < 80) fallbackTrackIds.add(tid)
                }
            }
        }

        val candidateIds = (matchedTrackIds + fallbackTrackIds).toList()
        if (candidateIds.isEmpty()) return emptyList()
        val sliceStart = offset.coerceAtMost(candidateIds.size)
        if (sliceStart >= candidateIds.size) return emptyList()
        val batchIds = candidateIds.subList(sliceStart, minOf(candidateIds.size, sliceStart + maxOf(lim * 2, 24)))
        val tracks = fetchTracksByIds(batchIds)
        if (tracks.isEmpty()) return emptyList()

        val exactMatches = if (kwLower.isNotEmpty()) {
            tracks.filter {
                it.name.lowercase().contains(kwLower) ||
                    it.artist.lowercase().contains(kwLower) ||
                    it.album.lowercase().contains(kwLower)
            }
        } else emptyList()

        return (exactMatches + tracks).distinctBy { it.id }.take(lim)
    }

    override fun searchPlaylists(keyword: String, limit: Int, page: Int): List<Playlist> {
        if (page > 1) return emptyList()
        val featured = fetchFeaturedPlaylists() ?: return emptyList()
        val kwLower = keyword.trim().lowercase()
        val all = mutableListOf<Playlist>()
        featured.forEachObject { pl ->
            val id = pl.str("id")
            val name = HttpClientFactory.htmlUnescape(pl.str("name"))
            if (id.isEmpty() || name.isEmpty()) return@forEachObject
            val cover = extractJamendoCover(pl.optJSONObject("cover"))
            all.add(
                Playlist(
                    id = id,
                    name = name,
                    cover = cover,
                    trackCount = pl.optJSONArray("tracks")?.length() ?: 0,
                    description = HttpClientFactory.stripHtmlTags(pl.str("description")),
                    source = source.id,
                    link = "https://www.jamendo.com/playlist/$id",
                )
            )
        }
        val filtered = if (kwLower.isNotEmpty()) {
            all.filter {
                it.name.lowercase().contains(kwLower) ||
                    it.description.lowercase().contains(kwLower)
            }
        } else all
        return (if (filtered.isNotEmpty()) filtered else all).take(limit.coerceIn(1, 20))
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val item = jamGetArray("/api/playlists", "id[]=${HttpClientFactory.urlEncode(playlistId)}&identities=www")
            ?.optJSONObject(0) ?: return null
        val ids = mutableListOf<Int>()
        item.optJSONArray("tracks")?.forEachObject { t ->
            val tid = t.optInt("id")
            if (tid > 0) ids.add(tid)
        }
        val songs = fetchTracksByIds(ids.take(60))
        val pl = Playlist(
            id = playlistId,
            name = HttpClientFactory.htmlUnescape(item.str("name")).ifBlank { "Jamendo Playlist $playlistId" },
            cover = extractJamendoCover(item.optJSONObject("cover")).ifBlank { songs.firstOrNull()?.cover.orEmpty() },
            trackCount = ids.size.takeIf { it > 0 } ?: songs.size,
            description = HttpClientFactory.stripHtmlTags(item.str("description")),
            source = source.id,
            link = "https://www.jamendo.com/playlist/$playlistId",
        )
        return pl to songs
    }

    override fun getSongById(songId: String): Song? {
        val idNum = songId.trim().toIntOrNull() ?: return null
        return fetchTracksByIds(listOf(idNum)).firstOrNull()
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val urlQuery = "id[]=${HttpClientFactory.urlEncode(song.id)}&identities=www"
        val item = jamGetArray("/api/tracks", urlQuery)?.optJSONObject(0) ?: return ParsedLyrics()
        val rawLyrics = item.str("lyrics")
        if (rawLyrics.isBlank()) return ParsedLyrics()
        val parsed = LyricParser.parseAuto(rawLyrics)
        if (!parsed.isEmpty) return parsed
        val plainLines = rawLyrics.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (plainLines.isEmpty()) return ParsedLyrics()
        val stepMs = ((song.duration.coerceAtLeast(60) * 1000L) / plainLines.size.coerceAtLeast(1)).coerceAtLeast(2000L)
        return ParsedLyrics(
            lines = plainLines.mapIndexed { idx, line ->
                LyricLine(startMs = idx * stepMs, endMs = (idx + 1) * stepMs, text = line)
            }
        )
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? =
        resolveStream(song, quality, forceRefresh = false)

    override fun resolveStream(song: Song, quality: AudioQuality, forceRefresh: Boolean): ResolvedStream? {
        val jamHeaders = mapOf("User-Agent" to HttpClientFactory.UA_CHROME, "Referer" to "https://www.jamendo.com/")
        if (!forceRefresh && song.url.startsWith("http")) {
            val ext = inferExtFromUrl(song.url, "mp3")
            val br = if (ext == "flac") 900 else if (song.bitrate > 0) song.bitrate else 192
            return ResolvedStream(url = song.url, ext = ext, bitrate = br, headers = jamHeaders)
        }
        val item = jamGetArray("/api/tracks", "id[]=${HttpClientFactory.urlEncode(song.id)}&identities=www")
            ?.optJSONObject(0) ?: return null
        val urls = extractJamendoAudioUrls(item, quality)
        val audio = urls.firstOrNull() ?: return null
        val ext = when {
            audio.contains("flac", ignoreCase = true) -> "flac"
            audio.contains("ogg", ignoreCase = true) -> "ogg"
            else -> inferExtFromUrl(audio, "mp3")
        }
        val br = when {
            ext == "flac" -> 900
            audio.contains("mp32", ignoreCase = true) || audio.contains("mp33", ignoreCase = true) -> 320
            else -> 192
        }
        return ResolvedStream(
            url = audio,
            ext = ext,
            bitrate = br,
            headers = jamHeaders,
            backupUrls = urls.drop(1),
        )
    }

    private fun fetchFeaturedPlaylists(): JSONArray? {
        val now = PlatformTime.currentTimeMillis()
        featuredCache?.let { (ts, arr) ->
            if (now - ts < 10 * 60 * 1000L) return arr
        }
        val arr = jamGetArray("/api/playlists/featured", "limit=25&identities=www") ?: return null
        if (arr.length() > 0) {
            featuredCache = now to arr
        }
        return arr
    }

    private fun fetchTracksByIds(ids: List<Int>): List<Song> {
        if (ids.isEmpty()) return emptyList()
        val out = mutableListOf<Song>()
        for (chunk in ids.distinct().chunked(25)) {
            val q = chunk.joinToString("&") { "id[]=$it" } + "&identities=www"
            val arr = jamGetArray("/api/tracks", q) ?: continue
            out.addAll(parseWebTracksWithArtists(arr))
        }
        return out
    }

    private fun parseWebTracksWithArtists(arr: JSONArray): List<Song> {
        val artistIds = LinkedHashSet<Int>()
        arr.forEachObject { item ->
            if (item.optJSONObject("artist") == null) {
                val aid = item.optInt("artistId")
                if (aid > 0) artistIds.add(aid)
            }
        }
        val artistMap = HashMap<Int, String>()
        if (artistIds.isNotEmpty()) {
            val aq = artistIds.take(30).joinToString("&") { "id[]=$it" } + "&identities=www"
            jamGetArray("/api/artists", aq)?.forEachObject { a ->
                val id = a.optInt("id")
                val name = a.str("name")
                if (id > 0 && name.isNotEmpty()) artistMap[id] = name
            }
        }
        val songs = mutableListOf<Song>()
        arr.forEachObject { item ->
            val id = item.optInt("id").takeIf { it > 0 }?.toString() ?: return@forEachObject
            val name = HttpClientFactory.htmlUnescape(item.str("name"))
            if (name.isEmpty()) return@forEachObject
            val audioUrl = extractJamendoAudioUrl(item, AudioQuality.AUTO)
            val cover = extractJamendoCover(item.optJSONObject("cover"))
            val artistName = item.optJSONObject("artist")?.str("name").orEmpty()
                .ifBlank { artistMap[item.optInt("artistId")].orEmpty() }
            songs.add(
                Song(
                    id = id,
                    name = name,
                    artist = HttpClientFactory.htmlUnescape(artistName),
                    album = HttpClientFactory.htmlUnescape(item.optJSONObject("album")?.str("name").orEmpty()),
                    albumId = item.optInt("albumId").takeIf { it > 0 }?.toString().orEmpty(),
                    duration = item.optInt("duration"),
                    bitrate = 192,
                    source = source.id,
                    url = audioUrl,
                    ext = "mp3",
                    cover = cover,
                    link = "https://www.jamendo.com/track/$id",
                )
            )
        }
        return songs
    }

    private fun extractJamendoAudioUrl(item: JSONObject, quality: AudioQuality): String =
        extractJamendoAudioUrls(item, quality).firstOrNull().orEmpty()

    internal fun extractJamendoAudioUrls(item: JSONObject, quality: AudioQuality): List<String> {
        val stream = item.optJSONObject("stream")
        val dl = item.optJSONObject("download")
        val raw = if (quality == AudioQuality.LOW || quality == AudioQuality.STANDARD) {
            listOfNotNull(
                stream?.str("mp3"),
                stream?.str("mp31"),
                stream?.str("mp32"),
                dl?.str("mp3"),
            )
        } else {
            listOfNotNull(
                dl?.str("flac"),
                dl?.str("mp32"),
                dl?.str("mp3"),
                stream?.str("mp32"),
                stream?.str("mp33"),
                stream?.str("mp3"),
                stream?.str("ogg"),
                dl?.str("ogg"),
            )
        }
        return raw.filter { it.startsWith("http") }.distinct()
    }

    private fun extractJamendoCover(coverObj: JSONObject?): String {
        if (coverObj == null) return ""
        val big = coverObj.optJSONObject("big") ?: coverObj
        return big.firstStr("size300", "size500", "size200", "size100").ensureHttps()
    }

    companion object {
        private const val DEFAULT_JAM_VERSION = "4rkl5f"
    }
}

// --- 5. JOOX ---

class JooxProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.JOOX

    @Volatile
    private var cookie: String = initialCookie.trim().ifEmpty { DEFAULT_COOKIE }

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim().ifEmpty { DEFAULT_COOKIE }
    }

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to HttpClientFactory.UA_CHROME,
        "Cookie" to cookie,
        "X-Forwarded-For" to "36.73.34.109",
        "Origin" to "https://www.joox.com",
        "Referer" to "https://www.joox.com/",
    )

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        if (page > 1) return emptyList()
        val q = HttpClientFactory.urlEncode(keyword)
        val url = "https://cache.api.joox.com/openjoox/v3/search?country=sg&lang=zh_cn&keyword=$q"
        val sections = parseJsonObjectOrNull(HttpClientFactory.getString(url, headers = headers()))
            ?.optJSONArray("section_list") ?: return emptyList()
        val songs = mutableListOf<Song>()
        sections.forEachObject { sec ->
            sec.optJSONArray("item_list")?.forEachObject { items ->
                items.optJSONArray("song")?.forEachObject { s ->
                    val info = s.optJSONObject("song_info") ?: return@forEachObject
                    val id = info.str("id")
                    if (id.isEmpty()) return@forEachObject
                    val ar = mutableListOf<String>()
                    info.optJSONArray("artist_list")?.forEachObject { a -> ar.add(a.str("name")) }
                    val cover = info.optJSONArray("images")?.optJSONObject(0)?.str("url").orEmpty().ensureHttps()
                    songs.add(
                        Song(
                            id = id,
                            name = info.str("name"),
                            artist = ar.joinToString(" / "),
                            album = info.str("album_name"),
                            duration = info.optInt("play_duration"),
                            bitrate = 320,
                            source = source.id,
                            ext = "mp3",
                            cover = cover,
                            link = "https://www.joox.com/hk/single/$id",
                            extra = mapOf("songid" to id),
                            isVip = info.optInt("vip_flag") != 0,
                        )
                    )
                }
            }
        }
        return songs.take(limit)
    }

    internal fun fetchOpenJooxTrack(songId: String): JSONObject? {
        if (songId.isBlank()) return null
        return try {
            val map = HttpClientFactory.parseCookieMap(cookie)
            val uid = map["wmid"] ?: "142420656"
            val usk = map["session_key"] ?: "2a5d97d05dc8fe238150184eaf3519ad"
            val ordered = listOf(
                "country" to "sg",
                "lang" to "zh_cn",
                "lyric" to "1",
                "fs" to "1",
                "im" to "0",
                "uid" to uid,
                "usk" to usk,
                "id" to songId,
            )
            val secret = CryptoUtils.jooxTrackSecret(ordered)
            val query = ordered.dropLast(1).joinToString("&") { (k, v) -> "$k=${CryptoUtils.jooxPercentEncode(v)}" } + "&secret=$secret"
            val pathId = songId.replace("/", "_")
            parseJsonObjectOrNull(
                HttpClientFactory.getString("https://cache.api.joox.com/openjoox2/v1/track/$pathId?$query", headers = headers())
            )
        } catch (_: Exception) {
            null
        }
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val songId = song.extra["songid"]?.ifBlank { null } ?: song.id
        val track = fetchOpenJooxTrack(songId)
        if (track != null) {
            pickJooxStreamFromTrack(track, quality)?.let { return it }
        }
        return try {
            val raw = HttpClientFactory.getString(
                "https://api.joox.com/web-fcgi-bin/web_get_songinfo?songid=${HttpClientFactory.urlEncode(songId)}&lang=zh_cn&country=sg",
                headers = headers(),
            )
            val obj = parseJsonObjectOrNull(HttpClientFactory.unwrapJsonp(raw.trimEnd(';'))) ?: return null
            val r320 = obj.str("r320Url")
            val r192 = obj.str("r192Url")
            val mp3 = obj.str("mp3Url")
            val m4a = obj.str("m4aUrl")
            val ordered = listOf(r320 to 320, r192 to 192, mp3 to 128, m4a to 96)
                .filter { it.first.startsWith("http") }
            val picked = ordered.firstOrNull() ?: return null
            val isTrial = (obj.optInt("pay_track") != 0 && r320.isEmpty() && r192.isEmpty()) ||
                picked.first.contains("preview", ignoreCase = true) ||
                picked.first.contains("trial", ignoreCase = true)
            ResolvedStream(
                url = picked.first,
                ext = inferExtFromUrl(picked.first, "mp3"),
                bitrate = picked.second,
                headers = headers(),
                backupUrls = ordered.drop(1).map { it.first }.distinct(),
                isPreview = isTrial,
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun pickJooxStreamFromTrack(track: JSONObject, quality: AudioQuality): ResolvedStream? {
        val playList = track.optJSONArray("play_url_list") ?: return null
        if (playList.length() == 0) return null
        val preferredStart = when (quality) {
            AudioQuality.LOW, AudioQuality.PREVIEW -> playList.length() - 1
            AudioQuality.STANDARD, AudioQuality.HIGHER -> minOf(2, playList.length() - 1)
            AudioQuality.HIGH, AudioQuality.ULTRA -> minOf(1, playList.length() - 1)
            else -> 0
        }
        val order = buildList {
            for (i in preferredStart until playList.length()) add(i)
            for (i in preferredStart - 1 downTo 0) add(i)
        }
        val valid = order.mapNotNull { idx ->
            val u = HttpClientFactory.htmlUnescape(playList.optString(idx)).trim()
            if (u.startsWith("http")) idx to u else null
        }
        val (pickedIdx, primaryUrl) = valid.firstOrNull() ?: return null
        val br = when (pickedIdx) {
            0 -> 320
            1 -> 192
            2 -> 128
            else -> 64
        }
        val isTrial = track.optInt("is_preview", 0) == 1 ||
            primaryUrl.contains("preview", ignoreCase = true) ||
            primaryUrl.contains("trial", ignoreCase = true)
        return ResolvedStream(
            url = primaryUrl,
            ext = inferExtFromUrl(primaryUrl, "mp3"),
            bitrate = br,
            headers = headers(),
            backupUrls = valid.drop(1).map { it.second }.distinct(),
            isPreview = isTrial,
        )
    }

    internal fun decodeJooxLyric(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty() || t.startsWith("[") || t.startsWith("{")) return t
        return runCatching { CryptoUtils.base64Decode(t).decodeToString() }.getOrDefault(t)
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val songId = song.extra["songid"]?.ifBlank { null } ?: song.id
        if (songId.isBlank()) return ParsedLyrics()
        val lrcRaw = fetchOpenJooxTrack(songId)?.str("lrc_content").orEmpty()
        if (lrcRaw.isNotBlank()) {
            val parsed = runCatching { LyricParser.parseAuto(decodeJooxLyric(lrcRaw)) }.getOrNull()
            if (parsed != null && !parsed.isEmpty) return parsed
        }
        return try {
            val raw = HttpClientFactory.getString(
                "https://api.joox.com/web-fcgi-bin/web_lyric?musicid=${HttpClientFactory.urlEncode(songId)}&lang=zh_cn&country=sg",
                headers = headers(),
            )
            val b64 = parseJsonObjectOrNull(HttpClientFactory.unwrapJsonp(raw.trimEnd(';')))?.str("lyric").orEmpty()
            if (b64.isEmpty()) return ParsedLyrics()
            val decoded = CryptoUtils.base64Decode(b64).decodeToString()
            LyricParser.parseAuto(decoded)
        } catch (_: Exception) {
            ParsedLyrics()
        }
    }

    override fun getSongById(songId: String): Song? {
        fetchOpenJooxTrack(songId)?.let { obj ->
            val name = obj.str("name")
            if (name.isNotEmpty()) {
                val ar = mutableListOf<String>()
                obj.optJSONArray("artist_list")?.forEachObject { a -> a.str("name").takeIf { it.isNotEmpty() }?.let { ar.add(it) } }
                val cover = obj.optJSONArray("images")?.optJSONObject(0)?.str("url").orEmpty().ensureHttps()
                return Song(
                    id = songId,
                    name = name,
                    artist = ar.joinToString(" / "),
                    album = obj.str("album_name"),
                    albumId = obj.str("album_id"),
                    duration = obj.optInt("play_duration"),
                    bitrate = 320,
                    source = source.id,
                    ext = "mp3",
                    cover = cover,
                    link = "https://www.joox.com/hk/single/$songId",
                    extra = mapOf("songid" to songId),
                    isVip = obj.optInt("vip_flag") != 0,
                )
            }
        }
        return try {
            val raw = HttpClientFactory.getString(
                "https://api.joox.com/web-fcgi-bin/web_get_songinfo?songid=${HttpClientFactory.urlEncode(songId)}&lang=zh_cn&country=sg",
                headers = headers(),
            )
            val obj = parseJsonObjectOrNull(HttpClientFactory.unwrapJsonp(raw.trimEnd(';'))) ?: return null
            val name = obj.firstStr("msong", "songName")
            if (name.isEmpty()) return null
            Song(
                id = songId,
                name = name,
                artist = obj.firstStr("msinger", "singerName"),
                album = obj.str("malbum"),
                duration = obj.optInt("minterval"),
                bitrate = 320,
                source = source.id,
                ext = "mp3",
                cover = obj.str("imgSrc").ensureHttps(),
                link = "https://www.joox.com/hk/single/$songId",
                extra = mapOf("songid" to songId),
            )
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val DEFAULT_COOKIE = "wmid=142420656; user_type=1; country=id; session_key=2a5d97d05dc8fe238150184eaf3519ad;"
    }
}

// --- 6. Apple Music ---

class AppleProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.APPLE

    @Volatile
    private var cookie: String = initialCookie.trim()

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val lim = limit.coerceIn(1, 30)
        val offset = ((page - 1).coerceAtLeast(0)) * lim
        val songs = mutableListOf<Song>()
        val seenIds = HashSet<String>()

        val storefronts = listOf("cn", "hk", "us")
        for (country in storefronts) {
            if (songs.size >= lim) break
            val url = "https://itunes.apple.com/search?term=$q&media=music&entity=song&country=$country&limit=$lim&offset=$offset"
            val arr = runCatching {
                parseJsonObjectOrNull(HttpClientFactory.getString(url))?.optJSONArray("results")
            }.getOrNull() ?: continue
            arr.forEachObject { item ->
                parseItunesSong(item, country)?.let { song ->
                    if (songs.size < lim && seenIds.add(song.id)) {
                        songs.add(song)
                    }
                }
            }
            if (songs.size >= minOf(lim, 5)) break
        }
        return songs
    }

    override fun searchAlbums(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = HttpClientFactory.urlEncode(keyword)
        val lim = limit.coerceIn(1, 20)
        val offset = ((page - 1).coerceAtLeast(0)) * lim
        val albums = mutableListOf<Playlist>()
        val seenIds = HashSet<String>()

        for (country in listOf("cn", "hk", "us")) {
            if (albums.size >= lim) break
            val url = "https://itunes.apple.com/search?term=$q&media=music&entity=album&country=$country&limit=$lim&offset=$offset"
            val arr = runCatching {
                parseJsonObjectOrNull(HttpClientFactory.getString(url))?.optJSONArray("results")
            }.getOrNull() ?: continue
            arr.forEachObject { item ->
                val id = item.optLong("collectionId").takeIf { it > 0 }?.toString() ?: return@forEachObject
                val name = item.str("collectionName")
                if (name.isEmpty() || !seenIds.add(id)) return@forEachObject
                albums.add(
                    Playlist(
                        id = id,
                        name = name,
                        cover = item.str("artworkUrl100").replace("100x100bb", "500x500bb").ensureHttps(),
                        trackCount = item.optInt("trackCount"),
                        creator = item.str("artistName"),
                        source = source.id,
                        link = item.str("collectionViewUrl").ifBlank { "https://music.apple.com/$country/album/$id" },
                        isAlbum = true,
                        extra = mapOf("country" to country),
                    )
                )
            }
            if (albums.size >= minOf(lim, 4)) break
        }
        return albums.take(lim)
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? =
        resolveStream(song, quality, forceRefresh = false)

    override fun resolveStream(song: Song, quality: AudioQuality, forceRefresh: Boolean): ResolvedStream? {
        val direct = song.url.ifBlank { song.extra["preview_url"].orEmpty() }
        if (!forceRefresh && direct.startsWith("http")) {
            return ResolvedStream(url = direct, ext = "m4a", bitrate = 256, isPreview = true)
        }
        val preferredCountry = song.extra["country"]?.ifBlank { null }
        val countries = listOfNotNull(preferredCountry, "cn", "hk", "us").distinct()
        for (country in countries) {
            try {
                val res = parseJsonObjectOrNull(
                    HttpClientFactory.getString("https://itunes.apple.com/lookup?id=${HttpClientFactory.urlEncode(song.id)}&country=$country")
                )?.optJSONArray("results")?.optJSONObject(0) ?: continue
                val preview = res.str("previewUrl")
                if (preview.startsWith("http")) {
                    return ResolvedStream(url = preview, ext = "m4a", bitrate = 256, isPreview = true)
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    override fun getSongById(songId: String): Song? {
        for (country in listOf("cn", "hk", "us")) {
            val arr = runCatching {
                parseJsonObjectOrNull(
                    HttpClientFactory.getString("https://itunes.apple.com/lookup?id=${HttpClientFactory.urlEncode(songId)}&country=$country")
                )?.optJSONArray("results")
            }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.str("wrapperType") == "track" || item.optLong("trackId") > 0L) {
                    val parsed = parseItunesSong(item, country)
                    if (parsed != null) return parsed
                }
            }
        }
        return null
    }

    override fun getAlbumDetail(albumId: String): Pair<Playlist, List<Song>>? {
        for (country in listOf("cn", "hk", "us")) {
            val arr = runCatching {
                parseJsonObjectOrNull(
                    HttpClientFactory.getString("https://itunes.apple.com/lookup?id=${HttpClientFactory.urlEncode(albumId)}&entity=song&country=$country")
                )?.optJSONArray("results")
            }.getOrNull() ?: continue
            if (arr.length() == 0) continue
            var colObj: JSONObject? = null
            val songs = mutableListOf<Song>()
            arr.forEachObject { item ->
                when (item.str("wrapperType")) {
                    "collection" -> colObj = item
                    "track" -> parseItunesSong(item, country)?.let { songs.add(it) }
                }
            }
            if (songs.isNotEmpty()) {
                val album = Playlist(
                    id = albumId,
                    name = colObj?.str("collectionName").orEmpty().ifBlank { songs.firstOrNull()?.album ?: "Apple Album $albumId" },
                    cover = colObj?.str("artworkUrl100").orEmpty().replace("100x100bb", "500x500bb").ensureHttps()
                        .ifBlank { songs.firstOrNull()?.cover.orEmpty() },
                    trackCount = colObj?.optInt("trackCount")?.takeIf { it > 0 } ?: songs.size,
                    creator = colObj?.str("artistName").orEmpty().ifBlank { songs.firstOrNull()?.artist.orEmpty() },
                    source = source.id,
                    link = colObj?.str("collectionViewUrl").orEmpty().ifBlank { "https://music.apple.com/$country/album/$albumId" },
                    isAlbum = true,
                )
                return album to songs
            }
        }
        return null
    }

    override fun getTopLists(): List<TopList> {
        val regions = listOf(
            "cn" to "中国内地", "hk" to "中国香港", "tw" to "中国台湾", "us" to "美国",
            "jp" to "日本", "kr" to "韩国", "gb" to "英国", "sg" to "新加坡",
        )
        return regions.map { (code, name) ->
            TopList(
                id = "most-played:songs:$code",
                name = "$name Top 100",
                description = "Apple Music · ${name}热门歌曲 Top 100",
                updateFrequency = "每日更新",
                trackCount = 100,
                source = source.id,
                link = "https://music.apple.com/$code/new/top-charts",
                group = "全球 Top 100",
            )
        }
    }

    override fun getTopListSongs(topListId: String, limit: Int): List<Song> {
        val storefront = topListId.substringAfterLast(':').ifBlank { "cn" }
        val count = limit.coerceIn(1, 100)
        val urls = listOf(
            "https://rss.marketingtools.apple.com/api/v2/$storefront/music/most-played/$count/songs.json",
            "https://rss.applemarketingtools.com/api/v2/$storefront/music/most-played/$count/songs.json",
        )
        var results: JSONArray? = null
        for (u in urls) {
            try {
                results = parseJsonObjectOrNull(HttpClientFactory.getString(u))
                    ?.optJSONObject("feed")?.optJSONArray("results")
                if (results != null && results.length() > 0) break
            } catch (_: Exception) {
            }
        }
        if (results == null) return emptyList()
        val songs = mutableListOf<Song>()
        var rank = 0
        results.forEachObject { item ->
            val id = item.str("id")
            if (id.isEmpty()) return@forEachObject
            rank++
            songs.add(
                Song(
                    id = id,
                    name = item.str("name"),
                    artist = item.str("artistName"),
                    source = source.id,
                    ext = "m4a",
                    cover = item.str("artworkUrl100").replace("100x100bb", "500x500bb").ensureHttps(),
                    link = item.str("url"),
                    extra = mapOf("rank" to rank.toString(), "country" to storefront),
                )
            )
        }
        return songs
    }

    private fun parseItunesSong(item: JSONObject, country: String): Song? {
        val id = item.optLong("trackId").takeIf { it > 0 }?.toString() ?: return null
        val name = item.str("trackName")
        if (name.isEmpty()) return null
        val preview = item.str("previewUrl")
        val cover = item.str("artworkUrl100").replace("100x100bb", "500x500bb").ensureHttps()
        return Song(
            id = id,
            name = name,
            artist = item.str("artistName"),
            album = item.str("collectionName"),
            albumId = item.optLong("collectionId").takeIf { it > 0 }?.toString().orEmpty(),
            duration = item.optInt("trackTimeMillis") / 1000,
            bitrate = 256,
            source = source.id,
            url = preview,
            ext = "m4a",
            cover = cover,
            link = item.str("trackViewUrl"),
            extra = buildMap {
                put("country", country)
                if (preview.isNotEmpty()) put("preview_url", preview)
            },
        )
    }
}

internal fun parseJsonObjectOrNull(raw: String?): JSONObject? {
    val trimmed = raw?.trim().orEmpty()
    if (!trimmed.startsWith("{")) return null
    return runCatching { JSONObject(trimmed) }.getOrNull()
}

internal fun parseJsonArrayOrNull(raw: String?): JSONArray? {
    val trimmed = raw?.trim().orEmpty()
    if (!trimmed.startsWith("[")) return null
    return runCatching { JSONArray(trimmed) }.getOrNull()
}

internal fun extractBalancedJsonAfter(text: String, marker: String): JSONObject? {
    val markerIdx = text.indexOf(marker)
    if (markerIdx < 0) return null
    val braceStart = text.indexOf('{', markerIdx + marker.length)
    if (braceStart < 0) return null

    var depth = 0
    var inString = false
    var escaped = false
    for (i in braceStart until text.length) {
        val c = text[i]
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                inString = false
            }
        } else {
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return parseJsonObjectOrNull(text.substring(braceStart, i + 1))
                    }
                }
            }
        }
    }
    return null
}
