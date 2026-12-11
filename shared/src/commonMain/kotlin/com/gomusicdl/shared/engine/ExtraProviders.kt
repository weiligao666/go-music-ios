package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.platform.PlatformText
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.concurrent.Volatile

// --- 1. Soda (汽水音乐) ---

class SodaProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.SODA

    @Volatile
    private var cookie: String = initialCookie.trim()

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    private fun headers(): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        put("Accept", "application/json")
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val searchId = PlatformText.randomUuid()
        val q = HttpClientFactory.urlEncode(keyword)
        val count = limit.coerceIn(1, 20)
        val cursor = ((page - 1).coerceAtLeast(0)) * count
        val url = "https://api.qishui.com/luna/pc/search/track?q=$q&cursor=$cursor&count=$count&search_id=$searchId&search_method=input&aid=386088&device_platform=web&channel=pc_web"
        val obj = JSONObject(HttpClientFactory.getString(url, headers = headers()))
        val groups = obj.optJSONArray("result_groups") ?: return emptyList()
        val songs = mutableListOf<Song>()
        groups.forEachObject { group ->
            group.optJSONArray("data")?.forEachObject { entry ->
                val track = entry.optJSONObject("entity")?.optJSONObject("track") ?: return@forEachObject
                parseSodaTrack(track)?.let { songs.add(it) }
            }
        }
        return songs
    }

    override fun searchPlaylists(keyword: String, limit: Int, page: Int): List<Playlist> {
        val searchId = PlatformText.randomUuid()
        val q = HttpClientFactory.urlEncode(keyword)
        val count = limit.coerceIn(1, 20)
        val cursor = ((page - 1).coerceAtLeast(0)) * count
        val url = "https://api.qishui.com/luna/pc/search/playlist?q=$q&cursor=$cursor&count=$count&search_id=$searchId&search_method=input&aid=386088&device_platform=web&channel=pc_web"
        val obj = JSONObject(HttpClientFactory.getString(url, headers = headers()))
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

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val trackId = song.extra["track_id"]?.ifBlank { null } ?: song.id
        if (trackId.isBlank()) return null
        val url = "https://api.qishui.com/luna/pc/track_v2?track_id=$trackId&aid=386088&device_platform=web&channel=pc_web"
        val text = HttpClientFactory.getString(url, headers = headers())
        val resp = JSONObject(text)
        val player = resp.optJSONObject("track_player") ?: return null
        val videoModelStr = player.str("video_model")
        if (videoModelStr.isNotEmpty()) {
            val stream = parseVideoModel(videoModelStr)
            if (stream != null) return stream
        }
        val playerInfoUrl = player.str("url_player_info")
        if (playerInfoUrl.startsWith("http")) {
            val piObj = JSONObject(HttpClientFactory.getString(playerInfoUrl, headers = headers()))
            val playList = piObj.optJSONObject("Result")?.optJSONObject("Data")?.optJSONArray("PlayInfoList")
                ?: piObj.optJSONArray("play_info_list")
            var best: ResolvedStream? = null
            playList?.forEachObject { item ->
                val u = item.firstStr("MainPlayUrl", "main_play_url", "BackupPlayUrl", "backup_play_url")
                if (u.isEmpty()) return@forEachObject
                val br = item.optInt("Bitrate").takeIf { it > 0 } ?: item.optInt("bitrate")
                val auth = item.firstStr("PlayAuth", "play_auth")
                val fmt = item.firstStr("Format", "format").lowercase().ifEmpty { inferExtFromUrl(u, "m4a") }
                val candidate = ResolvedStream(
                    url = u,
                    ext = if (fmt == "mp4") "m4a" else fmt,
                    bitrate = if (br > 10000) br / 1000 else br,
                    size = item.optLong("Size").takeIf { it > 0 } ?: item.optLong("size"),
                    headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
                    encryptedMode = if (auth.isNotEmpty()) "soda_cenc" else "",
                    decryptKey = auth,
                )
                if (best == null || candidate.bitrate > best!!.bitrate) best = candidate
            }
            if (best != null) return best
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
                val u = if (mainB64.startsWith("http")) mainB64 else runCatching {
                    (CryptoUtils.base64Decode(mainB64)).decodeToString()
                }.getOrDefault("")
                if (!u.startsWith("http")) continue
                val br = item.optInt("bitrate")
                val auth = item.str("spade_a")
                val cand = ResolvedStream(
                    url = u,
                    ext = "m4a",
                    bitrate = if (br > 10000) br / 1000 else br,
                    size = item.optLong("size"),
                    headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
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

    override fun getLyrics(song: Song): ParsedLyrics {
        val trackId = song.extra["track_id"]?.ifBlank { null } ?: song.id
        if (trackId.isBlank()) return ParsedLyrics()
        return try {
            val url = "https://api.qishui.com/luna/pc/track_v2?track_id=$trackId&aid=386088&device_platform=web&channel=pc_web"
            val lyricText = JSONObject(HttpClientFactory.getString(url, headers = headers()))
                .optJSONObject("lyric")?.str("content").orEmpty()
            LyricParser.parseSodaLyric(lyricText)
        } catch (_: Exception) {
            ParsedLyrics()
        }
    }

    override fun getSongById(songId: String): Song? {
        val url = "https://api.qishui.com/luna/pc/track_v2?track_id=$songId&aid=386088&device_platform=web&channel=pc_web"
        val resp = JSONObject(HttpClientFactory.getString(url, headers = headers()))
        val track = resp.optJSONObject("track") ?: resp.optJSONObject("track_info") ?: return null
        return parseSodaTrack(track)
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val url = "https://api.qishui.com/luna/pc/playlist/detail?playlist_id=$playlistId&cursor=0&cnt=100&aid=386088&device_platform=web&channel=pc_web"
        val obj = JSONObject(HttpClientFactory.getString(url, headers = headers()))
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

    private fun parseSodaTrack(track: JSONObject): Song? {
        val id = track.str("id")
        val name = track.str("name")
        if (id.isEmpty() || name.isEmpty()) return null
        val artists = mutableListOf<String>()
        track.optJSONArray("artists")?.forEachObject { a -> artists.add(a.str("name")) }
        val al = track.optJSONObject("album")
        val cover = buildSodaImage(al?.optJSONObject("url_cover"))
        val label = track.optJSONObject("label_info")
        val isVip = label?.optBoolean("only_vip_playable") == true || label?.optBoolean("only_vip_download") == true
        return Song(
            id = id,
            name = name,
            artist = artists.joinToString(" / "),
            album = al?.str("name").orEmpty(),
            albumId = al?.str("id").orEmpty(),
            duration = track.optInt("duration") / 1000,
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
        val arr = JSONObject(HttpClientFactory.getString(url, headers = headers())).optJSONArray("list") ?: return emptyList()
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
                    link = "http://5sing.kugou.com/$type/$songId.html",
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
        val data = JSONObject(HttpClientFactory.getString(url, headers = headers())).optJSONObject("data") ?: return null
        val sq = data.firstStr("squrl", "squrl_backup")
        val hq = data.firstStr("hqurl", "hqurl_backup")
        val lq = data.firstStr("lqurl", "lqurl_backup")
        val (picked, br) = when (quality) {
            AudioQuality.LOW, AudioQuality.STANDARD -> (lq.ifEmpty { hq }.ifEmpty { sq }) to 128
            AudioQuality.HIGHER -> (hq.ifEmpty { lq }.ifEmpty { sq }) to 192
            else -> when {
                sq.isNotEmpty() -> sq to 320
                hq.isNotEmpty() -> hq to 192
                else -> lq to 128
            }
        }
        if (picked.isEmpty()) return null
        return ResolvedStream(url = picked, ext = inferExtFromUrl(picked, "mp3"), bitrate = br)
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val songId = song.extra["songid"]?.ifBlank { null } ?: song.id.substringBefore('|')
        val songType = song.extra["songtype"]?.ifBlank { null } ?: song.id.substringAfter('|', "yc")
        return try {
            val data = JSONObject(
                HttpClientFactory.getString(
                    "http://mobileapi.5sing.kugou.com/song/newget?songid=$songId&songtype=$songType",
                    headers = headers(),
                )
            ).optJSONObject("data") ?: return ParsedLyrics()
            val lrc = data.firstStr("dynamicWords", "SW")
            LyricParser.parseAuto(lrc)
        } catch (_: Exception) {
            ParsedLyrics()
        }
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
            val tsid = item.str("TSID")
            if (tsid.isEmpty()) return@forEachObject
            val artists = mutableListOf<String>()
            item.optJSONArray("artist")?.forEachObject { a -> artists.add(a.str("name")) }
            out.add(
                Song(
                    id = tsid,
                    name = item.str("title"),
                    artist = artists.joinToString(" / "),
                    album = item.str("albumTitle"),
                    albumId = item.str("albumAssetCode"),
                    duration = item.optInt("duration"),
                    bitrate = 320,
                    source = source.id,
                    ext = "mp3",
                    cover = item.str("pic").ensureHttps(),
                    link = "https://music.91q.com/song/$tsid",
                    extra = mapOf("tsid" to tsid),
                    isVip = item.optInt("isVip") != 0,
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
        for (rate in rates) {
            try {
                val resp = signedGet("/v1/song/tracklink", linkedMapOf("TSID" to tsid, "rate" to rate))
                val data = resp.optJSONObject("data") ?: continue
                val path = data.str("path").ifEmpty { data.optJSONObject("trail_audio_info")?.str("path").orEmpty() }
                if (path.startsWith("http")) {
                    val fmt = data.str("format").lowercase().ifEmpty { inferExtFromUrl(path, "mp3") }
                    return ResolvedStream(
                        url = path,
                        ext = fmt,
                        bitrate = rate.toIntOrNull()?.coerceAtMost(1500) ?: 128,
                        size = data.optLong("size"),
                        headers = headers(),
                    )
                }
            } catch (_: Exception) {
            }
        }
        return null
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

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val resp = signedGet("/v1/tracklist/info", linkedMapOf("id" to playlistId, "type" to "0"))
        val data = resp.optJSONObject("data") ?: return null
        val songs = mutableListOf<Song>()
        data.optJSONArray("trackList")?.forEachObject { item ->
            val tsid = item.str("TSID")
            if (tsid.isEmpty()) return@forEachObject
            val ar = mutableListOf<String>()
            item.optJSONArray("artist")?.forEachObject { a -> ar.add(a.str("name")) }
            songs.add(
                Song(
                    id = tsid,
                    name = item.str("title"),
                    artist = ar.joinToString(" / "),
                    album = item.str("albumTitle"),
                    duration = item.optInt("duration"),
                    source = source.id,
                    cover = item.str("pic").ensureHttps(),
                    link = "https://music.91q.com/song/$tsid",
                    extra = mapOf("tsid" to tsid),
                )
            )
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
}

// --- 4. Jamendo ---

class JamendoProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.JAMENDO

    private fun jamHeaders(apiPath: String): Map<String, String> = mapOf(
        "User-Agent" to HttpClientFactory.UA_CHROME,
        "Referer" to "https://www.jamendo.com/search?q=musicdl",
        "X-Jam-Version" to "4gvfvv",
        "X-Jam-Call" to CryptoUtils.jamendoXJamCall(apiPath),
    )

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val lim = limit.coerceIn(1, 20)
        val offset = ((page - 1).coerceAtLeast(0)) * lim
        val url = "https://www.jamendo.com/api/search?query=$q&type=track&limit=$lim&offset=$offset&identities=www"
        val arr = JSONArray(HttpClientFactory.getString(url, headers = jamHeaders("/api/search")))
        val songs = mutableListOf<Song>()
        arr.forEachObject { item ->
            val id = item.optInt("id").takeIf { it > 0 }?.toString() ?: return@forEachObject
            val dl = item.optJSONObject("download")
            val stream = item.optJSONObject("stream")
            val audioUrl = dl?.firstStr("mp32", "mp31").orEmpty().ifBlank { stream?.firstStr("mp32", "mp31").orEmpty() }
            val cover = item.optJSONObject("cover")?.optJSONObject("big")?.str("size300").orEmpty().ensureHttps()
            songs.add(
                Song(
                    id = id,
                    name = item.str("name"),
                    artist = item.optJSONObject("artist")?.str("name").orEmpty(),
                    album = item.optJSONObject("album")?.str("name").orEmpty(),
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

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? =
        resolveStream(song, quality, forceRefresh = false)

    override fun resolveStream(song: Song, quality: AudioQuality, forceRefresh: Boolean): ResolvedStream? {
        if (!forceRefresh && song.url.startsWith("http")) {
            return ResolvedStream(url = song.url, ext = "mp3", bitrate = 192)
        }
        val url = "https://www.jamendo.com/api/tracks?id[]=${song.id}&identities=www"
        val item = JSONArray(HttpClientFactory.getString(url, headers = jamHeaders("/api/tracks"))).optJSONObject(0) ?: return null
        val audio = item.optJSONObject("download")?.firstStr("mp32", "mp31").orEmpty()
            .ifBlank { item.optJSONObject("stream")?.firstStr("mp32", "mp31").orEmpty() }
        if (!audio.startsWith("http")) return null
        return ResolvedStream(url = audio, ext = "mp3", bitrate = 192)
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
        val sections = JSONObject(HttpClientFactory.getString(url, headers = headers())).optJSONArray("section_list") ?: return emptyList()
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

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val songId = song.extra["songid"]?.ifBlank { null } ?: song.id
        // Try openjoox2 signed track endpoint first
        try {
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
            val obj = JSONObject(HttpClientFactory.getString("https://cache.api.joox.com/openjoox2/v1/track/$pathId?$query", headers = headers()))
            val playList = obj.optJSONArray("play_url_list")
            if (playList != null && playList.length() > 0) {
                val u = HttpClientFactory.htmlUnescape(playList.optString(0))
                if (u.startsWith("http")) {
                    return ResolvedStream(url = u, ext = inferExtFromUrl(u, "m4a"), bitrate = 320, headers = headers())
                }
            }
        } catch (_: Exception) {
        }
        // Fallback legacy web_get_songinfo
        return try {
            val raw = HttpClientFactory.getString(
                "https://api.joox.com/web-fcgi-bin/web_get_songinfo?songid=${HttpClientFactory.urlEncode(songId)}&lang=zh_cn&country=sg",
                headers = headers(),
            )
            val obj = JSONObject(HttpClientFactory.unwrapJsonp(raw.trimEnd(';')))
            val u = obj.firstStr("r320Url", "r192Url", "mp3Url", "m4aUrl")
            if (u.startsWith("http")) {
                ResolvedStream(url = u, ext = inferExtFromUrl(u, "mp3"), bitrate = 192, headers = headers())
            } else null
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
    private var devToken: String = ""

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val lim = limit.coerceIn(1, 30)
        val offset = ((page - 1).coerceAtLeast(0)) * lim
        val url = "https://itunes.apple.com/search?term=$q&media=music&entity=song&country=cn&limit=$lim&offset=$offset"
        val arr = JSONObject(HttpClientFactory.getString(url)).optJSONArray("results") ?: return emptyList()
        val songs = mutableListOf<Song>()
        arr.forEachObject { item ->
            val id = item.optLong("trackId").takeIf { it > 0 }?.toString() ?: return@forEachObject
            val preview = item.str("previewUrl")
            val cover = item.str("artworkUrl100").replace("100x100bb", "500x500bb").ensureHttps()
            songs.add(
                Song(
                    id = id,
                    name = item.str("trackName"),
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
                        if (preview.isNotEmpty()) put("preview_url", preview)
                    },
                )
            )
        }
        return songs
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? =
        resolveStream(song, quality, forceRefresh = false)

    override fun resolveStream(song: Song, quality: AudioQuality, forceRefresh: Boolean): ResolvedStream? {
        val direct = song.url.ifBlank { song.extra["preview_url"].orEmpty() }
        if (!forceRefresh && direct.startsWith("http")) {
            return ResolvedStream(url = direct, ext = "m4a", bitrate = 256, isPreview = true)
        }
        return try {
            val res = JSONObject(HttpClientFactory.getString("https://itunes.apple.com/lookup?id=${song.id}&country=cn"))
                .optJSONArray("results")?.optJSONObject(0) ?: return null
            val preview = res.str("previewUrl")
            if (preview.startsWith("http")) ResolvedStream(url = preview, ext = "m4a", bitrate = 256, isPreview = true) else null
        } catch (_: Exception) {
            null
        }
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
                results = JSONObject(HttpClientFactory.getString(u)).optJSONObject("feed")?.optJSONArray("results")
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
                    extra = mapOf("rank" to rank.toString()),
                )
            )
        }
        return songs
    }
}
