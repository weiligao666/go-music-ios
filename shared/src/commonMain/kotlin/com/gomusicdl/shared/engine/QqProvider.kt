package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.PlatformListenStat
import com.gomusicdl.shared.model.PlatformListenSyncStatus
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.parseChineseDurationToSeconds
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.QRLoginResult
import com.gomusicdl.shared.model.QRLoginSession
import com.gomusicdl.shared.model.QRLoginStatus
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.platform.PlatformHttpResponse
import com.gomusicdl.shared.platform.PlatformText
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.concurrent.Volatile
import kotlin.random.Random

class QqProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.QQ

    @Volatile
    private var cookie: String = initialCookie.trim()

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    private fun headers(referer: String = "https://y.qq.com/", mobileUa: Boolean = false): Map<String, String> = buildMap {
        put("User-Agent", if (mobileUa) HttpClientFactory.UA_MOBILE_IPHONE else HttpClientFactory.UA_CHROME)
        put("Referer", referer)
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    private fun extractUin(): String {
        val map = HttpClientFactory.parseCookieMap(cookie)
        val raw = map["uin"] ?: map["o_cookie"] ?: map["wxuin"] ?: map["musicid"] ?: return "0"
        return raw.trimStart('o', 'O', '0').ifEmpty { "0" }
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val p = page.coerceAtLeast(1)
        val api = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=$q&format=json&p=$p&n=${limit.coerceIn(1, 30)}&cr=1&new_json=1"
        val raw = try {
            HttpClientFactory.getString(api, headers = headers(referer = "https://y.qq.com/", mobileUa = true), randomIp = true)
        } catch (_: Exception) {
            val fallback = "http://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp?w=$q&format=json&p=$p&n=${limit.coerceIn(1, 30)}"
            HttpClientFactory.getString(fallback, headers = headers(referer = "http://m.y.qq.com", mobileUa = true), randomIp = true)
        }
        val root = JSONObject(HttpClientFactory.unwrapJsonp(raw))
        val list = root.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: return emptyList()
        val songs = mutableListOf<Song>()
        list.forEachObject { item ->
            val mid = item.firstStr("mid", "songmid")
            val name = HttpClientFactory.htmlUnescape(item.firstStr("name", "songname"))
            if (mid.isEmpty() || name.isEmpty()) return@forEachObject
            val songId = item.optLong("id").takeIf { it > 0 } ?: item.optLong("songid")
            val artists = mutableListOf<String>()
            item.optJSONArray("singer")?.forEachObject { s ->
                val n = HttpClientFactory.htmlUnescape(s.str("name"))
                if (n.isNotEmpty()) artists.add(n)
            }
            val albumObj = item.optJSONObject("album")
            val albumName = HttpClientFactory.htmlUnescape(albumObj?.str("name") ?: item.str("albumname"))
            val albumMid = albumObj?.str("mid").orEmpty().ifBlank { item.str("albummid") }
            val interval = item.optInt("interval")
            val fileObj = item.optJSONObject("file")
            val sizeFlac = fileObj?.optLong("size_flac") ?: item.optLong("sizeflac")
            val size320 = fileObj?.optLong("size_320mp3") ?: item.optLong("size320")
            val size128 = fileObj?.optLong("size_128mp3") ?: item.optLong("size128")
            val payObj = item.optJSONObject("pay")
            val isVip = (payObj?.optInt("pay_play") ?: payObj?.optInt("payplay") ?: 0) == 1
            val (size, bitrate, ext) = when {
                sizeFlac > 0 -> Triple(sizeFlac, if (interval > 0) ((sizeFlac * 8) / 1000 / interval).toInt() else 900, "flac")
                size320 > 0 -> Triple(size320, 320, "mp3")
                else -> Triple(size128, 128, "mp3")
            }
            val cover = if (albumMid.isNotEmpty()) "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg" else ""
            songs.add(
                Song(
                    id = mid,
                    name = name,
                    artist = artists.joinToString(" / "),
                    album = albumName,
                    albumId = albumMid,
                    duration = interval,
                    size = size,
                    bitrate = bitrate,
                    source = source.id,
                    ext = ext,
                    cover = cover,
                    link = "https://y.qq.com/n/ryqq/songDetail/$mid",
                    extra = buildMap {
                        put("songmid", mid)
                        if (songId > 0) put("song_id", songId.toString())
                        if (albumMid.isNotEmpty()) put("album_mid", albumMid)
                    },
                    isVip = isVip,
                )
            )
        }
        return songs
    }

    override fun searchPlaylists(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = HttpClientFactory.urlEncode(keyword)
        val pageNo = (page - 1).coerceAtLeast(0)
        val url = "https://c.y.qq.com/soso/fcgi-bin/client_music_search_songlist?query=$q&page_no=$pageNo&num_per_page=${limit.coerceIn(1, 20)}&format=json&remoteplace=txt.yqq.playlist&flag_qc=0"
        val raw = HttpClientFactory.getString(url, headers = headers(referer = "https://y.qq.com/portal/search.html"), randomIp = true)
        val root = JSONObject(HttpClientFactory.unwrapJsonp(raw))
        val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val id = item.str("dissid")
            val name = HttpClientFactory.stripHtmlTags(item.str("dissname"))
            if (id.isEmpty() || name.isEmpty()) return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = name,
                    cover = item.str("imgurl").ensureHttps(),
                    trackCount = item.optInt("song_count"),
                    playCount = item.optLong("listennum"),
                    creator = HttpClientFactory.htmlUnescape(item.optJSONObject("creator")?.str("name").orEmpty()),
                    source = source.id,
                    link = "https://y.qq.com/n/ryqq/playlist/$id",
                )
            )
        }
        return out
    }

    override fun searchAlbums(keyword: String, limit: Int, page: Int): List<Playlist> {
        val lim = limit.coerceIn(1, 20)
        val out = mutableListOf<Playlist>()
        val seenMids = HashSet<String>()

        // 1. Primary: QQ smartbox album search (works reliably without desktop signature)
        if (page <= 1) {
            runCatching {
                val q = HttpClientFactory.urlEncode(keyword)
                val sbUrl = "https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg?" +
                    "is_xml=0&format=json&key=$q&g_tk=5381&loginUin=0&hostUin=0&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq&needNewCode=0"
                val raw = HttpClientFactory.getString(sbUrl, headers = headers(), randomIp = true)
                val items = JSONObject(HttpClientFactory.unwrapJsonp(raw))
                    .optJSONObject("data")?.optJSONObject("album")?.optJSONArray("itemlist")
                items?.forEachObject { item ->
                    val mid = item.str("mid")
                    val name = HttpClientFactory.htmlUnescape(item.str("name"))
                    if (mid.isNotEmpty() && name.isNotEmpty() && seenMids.add(mid)) {
                        val pic = item.str("pic").ensureHttps()
                            .ifBlank { "https://y.gtimg.cn/music/photo_new/T002R300x300M000$mid.jpg" }
                            .replace("R180x180", "R300x300")
                        out.add(
                            Playlist(
                                id = mid,
                                name = name,
                                cover = pic,
                                creator = HttpClientFactory.htmlUnescape(item.str("singer")),
                                source = source.id,
                                link = "https://y.qq.com/n/ryqq/albumDetail/$mid",
                                isAlbum = true,
                            )
                        )
                    }
                }
            }
        }

        // 2. Supplement / paginate from song search album metadata so page >= 1 always returns rich results
        if (out.size < lim) {
            runCatching {
                val songs = searchSongs(keyword, limit = (lim * 2).coerceAtMost(30), page = page)
                for (s in songs) {
                    if (out.size >= lim) break
                    val mid = s.albumId.trim()
                    val albumName = s.album.trim()
                    if (mid.isNotEmpty() && albumName.isNotEmpty() && seenMids.add(mid)) {
                        out.add(
                            Playlist(
                                id = mid,
                                name = albumName,
                                cover = "https://y.gtimg.cn/music/photo_new/T002R300x300M000$mid.jpg",
                                creator = s.artist,
                                source = source.id,
                                link = "https://y.qq.com/n/ryqq/albumDetail/$mid",
                                isAlbum = true,
                            )
                        )
                    }
                }
            }
        }
        return out.take(lim)
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val mid = song.extra["songmid"]?.ifBlank { null } ?: song.id
        if (mid.isBlank()) return null

        val allCandidates = listOf(
            Triple("AI00", "flac", 2000),
            Triple("Q001", "flac", 1500),
            Triple("Q000", "flac", 1200),
            Triple("F000", "flac", 900),
            Triple("O801", "ogg", 640),
            Triple("M800", "mp3", 320),
            Triple("M500", "mp3", 128),
            Triple("C400", "m4a", 96),
        )
        val candidates = when (quality) {
            AudioQuality.AUTO, AudioQuality.MASTER -> allCandidates
            AudioQuality.ATMOS_51 -> allCandidates.drop(1)
            AudioQuality.ATMOS -> allCandidates.drop(2)
            AudioQuality.HIRES, AudioQuality.LOSSLESS -> allCandidates.drop(3)
            AudioQuality.ULTRA -> allCandidates.drop(4)
            AudioQuality.HIGH -> allCandidates.drop(5)
            AudioQuality.HIGHER, AudioQuality.STANDARD -> allCandidates.drop(6)
            AudioQuality.LOW, AudioQuality.PREVIEW -> allCandidates.drop(7)
            else -> allCandidates
        }

        val guid = (Random.nextLong(1_000_000_000L, 9_999_999_999L)).toString()
        val uin = extractUin()
        val reqBody = buildVkeyRequest(mid, candidates, guid, uin)
        val text = HttpClientFactory.postJson(
            url = "https://u.y.qq.com/cgi-bin/musicu.fcg",
            jsonBody = reqBody.toString(),
            headers = headers(referer = "http://y.qq.com", mobileUa = true),
            randomIp = true,
        )
        return pickStreamFromVkeyResponse(text, mid, candidates)
    }

    internal fun buildVkeyRequest(
        mid: String,
        candidates: List<Triple<String, String, Int>>,
        guid: String,
        uin: String,
    ): JSONObject {
        val filenames = JSONArray()
        val songmids = JSONArray()
        val songtypes = JSONArray()
        candidates.forEach { (prefix, ext, _) ->
            filenames.put("$prefix$mid$mid.$ext")
            songmids.put(mid)
            songtypes.put(0)
        }
        return JSONObject().apply {
            put("loginUin", uin)
            put(
                "comm",
                JSONObject()
                    .put("uin", uin)
                    .put("format", "json")
                    .put("ct", 24)
                    .put("cv", 0)
            )
            put(
                "req_1",
                JSONObject()
                    .put("module", "vkey.GetVkeyServer")
                    .put("method", "CgiGetVkey")
                    .put(
                        "param",
                        JSONObject()
                            .put("guid", guid)
                            .put("songmid", songmids)
                            .put("songtype", songtypes)
                            .put("uin", uin)
                            .put("loginflag", 1)
                            .put("platform", "20")
                            .put("filename", filenames)
                    )
            )
        }
    }

    internal fun pickStreamFromVkeyResponse(
        text: String,
        mid: String,
        candidates: List<Triple<String, String, Int>>,
    ): ResolvedStream? {
        val req1 = runCatching { JSONObject(text).optJSONObject("req_1") }.getOrNull() ?: return null
        val midUrlInfo = req1.optJSONObject("data")?.optJSONArray("midurlinfo") ?: return null
        val purlMap = mutableMapOf<String, String>()
        midUrlInfo.forEachObject { info ->
            val fn = info.str("filename")
            val purl = info.str("purl")
            if (fn.isNotEmpty() && purl.isNotEmpty()) purlMap[fn] = purl
        }
        for ((prefix, ext, br) in candidates) {
            val purl = purlMap["$prefix$mid$mid.$ext"]
            if (!purl.isNullOrBlank()) {
                val fullUrl = if (purl.startsWith("http")) purl else "https://ws.stream.qqmusic.qq.com/$purl"
                return ResolvedStream(
                    url = fullUrl,
                    ext = ext,
                    bitrate = br,
                    headers = mapOf("Referer" to "https://y.qq.com/", "User-Agent" to HttpClientFactory.UA_MOBILE_IPHONE),
                )
            }
        }
        return null
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val mid = song.extra["songmid"]?.ifBlank { null } ?: song.id
        var songId = song.extra["song_id"]?.toLongOrNull() ?: 0L
        if (songId <= 0L) {
            songId = getSongById(mid)?.extra?.get("song_id")?.toLongOrNull() ?: 0L
        }
        if (songId > 0L) {
            val qrcResult = fetchQrcLyrics(song, songId)
            if (!qrcResult.isEmpty) return qrcResult
        }
        // Fallback: public LRC endpoint
        return try {
            val api = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$mid&format=json&nobase64=1&g_tk=5381"
            val raw = HttpClientFactory.getString(api, headers = headers(referer = "https://y.qq.com/portal/player.html"), randomIp = true)
            val obj = JSONObject(HttpClientFactory.unwrapJsonp(raw))
            val lrc = HttpClientFactory.htmlUnescape(obj.str("lyric"))
            val trans = HttpClientFactory.htmlUnescape(obj.str("trans"))
            val orig = LyricParser.parseLrc(lrc)
            if (orig.isEmpty()) ParsedLyrics()
            else LyricParser.mergeTracks(orig, LyricParser.parseLrc(trans))
        } catch (_: Exception) {
            ParsedLyrics()
        }
    }

    private fun fetchQrcLyrics(song: Song, songId: Long): ParsedLyrics {
        return try {
            val req = JSONObject().apply {
                put(
                    "comm",
                    JSONObject()
                        .put("ct", 11)
                        .put("cv", "1003006")
                        .put("v", "1003006")
                        .put("tmeAppID", "qqmusiclight")
                        .put("platform", "yqq.json")
                        .put("needNewCode", 0)
                )
                put(
                    "request",
                    JSONObject()
                        .put("method", "GetPlayLyricInfo")
                        .put("module", "music.musichallSong.PlayLyricInfo")
                        .put(
                            "param",
                            JSONObject()
                                .put("albumName", CryptoUtils.base64Encode(song.album.encodeToByteArray()))
                                .put("crypt", 1)
                                .put("ct", 19)
                                .put("cv", 2111)
                                .put("interval", song.duration)
                                .put("lrc_t", 0)
                                .put("qrc", 1)
                                .put("qrc_t", 0)
                                .put("roma", 1)
                                .put("roma_t", 0)
                                .put("singerName", CryptoUtils.base64Encode(song.artist.encodeToByteArray()))
                                .put("songID", songId)
                                .put("songName", CryptoUtils.base64Encode(song.name.encodeToByteArray()))
                                .put("trans", 1)
                                .put("trans_t", 0)
                                .put("type", 0)
                        )
                )
            }
            val text = HttpClientFactory.postJson(
                url = "https://u.y.qq.com/cgi-bin/musicu.fcg",
                jsonBody = req.toString(),
                headers = headers(referer = "https://y.qq.com/portal/player.html", mobileUa = true),
                randomIp = true,
            )
            val data = JSONObject(text).optJSONObject("request")?.optJSONObject("data") ?: return ParsedLyrics()
            val lyricHex = data.str("lyric")
            if (lyricHex.isEmpty()) return ParsedLyrics()
            val origXml = CryptoUtils.decryptQrcHex(lyricHex)
            val orig = LyricParser.parseQrc(origXml)
            if (orig.isEmpty()) return ParsedLyrics()
            val transHex = data.str("trans")
            val trans = if (transHex.isNotEmpty()) runCatching { LyricParser.parseQrc(CryptoUtils.decryptQrcHex(transHex)) }.getOrDefault(emptyList()) else emptyList()
            val romaHex = data.str("roma")
            val roma = if (romaHex.isNotEmpty()) runCatching { LyricParser.parseQrc(CryptoUtils.decryptQrcHex(romaHex)) }.getOrDefault(emptyList()) else emptyList()
            LyricParser.mergeTracks(orig, trans, roma)
        } catch (_: Exception) {
            ParsedLyrics()
        }
    }

    override fun getSongById(songId: String): Song? {
        val isNum = songId.all { it.isDigit() }
        val param = JSONObject().apply {
            if (isNum) put("song_id", songId.toLong()) else put("song_mid", songId)
        }
        val req = JSONObject()
            .put("comm", JSONObject().put("ct", 24).put("cv", 0))
            .put(
                "songinfo",
                JSONObject()
                    .put("module", "music.pf_song_detail_svr")
                    .put("method", "get_song_detail_yqq")
                    .put("param", param)
            )
        val text = HttpClientFactory.postJson("https://u.y.qq.com/cgi-bin/musicu.fcg", req.toString(), headers(), randomIp = true)
        val track = JSONObject(text).optJSONObject("songinfo")?.optJSONObject("data")?.optJSONObject("track_info") ?: return null
        val mid = track.str("mid")
        if (mid.isEmpty()) return null
        val artists = mutableListOf<String>()
        track.optJSONArray("singer")?.forEachObject { s -> artists.add(s.str("name")) }
        val al = track.optJSONObject("album")
        val alMid = al?.str("mid").orEmpty()
        return Song(
            id = mid,
            name = track.str("name"),
            artist = artists.joinToString(" / "),
            album = al?.str("name").orEmpty(),
            albumId = alMid,
            duration = track.optInt("interval"),
            source = source.id,
            cover = if (alMid.isNotEmpty()) "https://y.gtimg.cn/music/photo_new/T002R300x300M000$alMid.jpg" else "",
            link = "https://y.qq.com/n/ryqq/songDetail/$mid",
            extra = mapOf("songmid" to mid, "song_id" to track.optLong("id").toString()),
        )
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val url = "https://i.y.qq.com/qzone-music/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?" +
            "type=1&json=1&utf8=1&onlysong=0&disstid=$playlistId&format=json&g_tk=5381&loginUin=0&hostUin=0&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq&needNewCode=0"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true)
        val cd = JSONObject(HttpClientFactory.unwrapJsonp(raw)).optJSONArray("cdlist")?.optJSONObject(0) ?: return null
        val playlist = Playlist(
            id = playlistId,
            name = HttpClientFactory.htmlUnescape(cd.str("dissname")),
            cover = cd.str("logo").ensureHttps(),
            trackCount = cd.optInt("songnum"),
            playCount = cd.optLong("visitnum"),
            creator = HttpClientFactory.htmlUnescape(cd.str("nickname")),
            description = HttpClientFactory.stripHtmlTags(cd.str("desc")),
            source = source.id,
            link = "https://y.qq.com/n/ryqq/playlist/$playlistId",
        )
        val songs = mutableListOf<Song>()
        cd.optJSONArray("songlist")?.forEachObject { item ->
            val mid = item.firstStr("songmid", "mid")
            val name = HttpClientFactory.htmlUnescape(item.firstStr("songname", "name"))
            if (mid.isEmpty() || name.isEmpty()) return@forEachObject
            val artists = mutableListOf<String>()
            item.optJSONArray("singer")?.forEachObject { s -> artists.add(HttpClientFactory.htmlUnescape(s.str("name"))) }
            val alMid = item.str("albummid")
            songs.add(
                Song(
                    id = mid,
                    name = name,
                    artist = artists.joinToString(" / "),
                    album = HttpClientFactory.htmlUnescape(item.str("albumname")),
                    albumId = alMid,
                    duration = item.optInt("interval"),
                    size = item.optLong("sizeflac").takeIf { it > 0 } ?: item.optLong("size320").takeIf { it > 0 } ?: item.optLong("size128"),
                    bitrate = when {
                        item.optLong("sizeflac") > 0 -> 900
                        item.optLong("size320") > 0 -> 320
                        else -> 128
                    },
                    source = source.id,
                    ext = if (item.optLong("sizeflac") > 0) "flac" else "mp3",
                    cover = if (alMid.isNotEmpty()) "https://y.gtimg.cn/music/photo_new/T002R300x300M000$alMid.jpg" else "",
                    link = "https://y.qq.com/n/ryqq/songDetail/$mid",
                    extra = mapOf("songmid" to mid, "song_id" to item.optLong("songid").toString()),
                    isVip = item.optJSONObject("pay")?.optInt("payplay") == 1,
                )
            )
        }
        return playlist to songs
    }

    override fun getAlbumDetail(albumId: String): Pair<Playlist, List<Song>>? {
        val detailReq = JSONObject()
            .put("comm", JSONObject().put("ct", 24).put("cv", 0))
            .put(
                "album",
                JSONObject()
                    .put("module", "music.musichallAlbum.AlbumInfoServer")
                    .put("method", "GetAlbumDetail")
                    .put("param", JSONObject().put("albumMid", albumId))
            )
        val detailResp = JSONObject(HttpClientFactory.postJson("https://u.y.qq.com/cgi-bin/musicu.fcg", detailReq.toString(), headers(), randomIp = true))
        val basic = detailResp.optJSONObject("album")?.optJSONObject("data")?.optJSONObject("basicInfo") ?: return null
        val mid = basic.str("albumMid").ifEmpty { albumId }
        val singers = mutableListOf<String>()
        detailResp.optJSONObject("album")?.optJSONObject("data")?.optJSONObject("singer")
            ?.optJSONArray("singerList")?.forEachObject { s -> singers.add(s.str("name")) }

        val songsReq = JSONObject()
            .put("comm", JSONObject().put("ct", 24).put("cv", 0))
            .put(
                "album",
                JSONObject()
                    .put("module", "music.musichallAlbum.AlbumSongList")
                    .put("method", "GetAlbumSongList")
                    .put("param", JSONObject().put("albumMid", mid).put("begin", 0).put("num", 100).put("order", 2))
            )
        val songsResp = JSONObject(HttpClientFactory.postJson("https://u.y.qq.com/cgi-bin/musicu.fcg", songsReq.toString(), headers(), randomIp = true))
        val songList = songsResp.optJSONObject("album")?.optJSONObject("data")?.optJSONArray("songList")
        val songs = mutableListOf<Song>()
        songList?.forEachObject { wrapper ->
            val info = wrapper.optJSONObject("songInfo") ?: return@forEachObject
            val sMid = info.str("mid")
            if (sMid.isEmpty()) return@forEachObject
            val ar = mutableListOf<String>()
            info.optJSONArray("singer")?.forEachObject { s -> ar.add(s.str("name")) }
            val al = info.optJSONObject("album")
            val alMid = al?.str("mid").orEmpty().ifEmpty { mid }
            val fileObj = info.optJSONObject("file")
            val flac = fileObj?.optLong("size_flac") ?: 0L
            val mp320 = fileObj?.optLong("size_320mp3") ?: 0L
            songs.add(
                Song(
                    id = sMid,
                    name = info.str("name"),
                    artist = ar.joinToString(" / "),
                    album = al?.str("name").orEmpty().ifEmpty { basic.str("albumName") },
                    albumId = alMid,
                    duration = info.optInt("interval"),
                    size = flac.takeIf { it > 0 } ?: mp320.takeIf { it > 0 } ?: (fileObj?.optLong("size_128mp3") ?: 0L),
                    bitrate = if (flac > 0) 900 else if (mp320 > 0) 320 else 128,
                    source = source.id,
                    ext = if (flac > 0) "flac" else "mp3",
                    cover = "https://y.gtimg.cn/music/photo_new/T002R300x300M000$alMid.jpg",
                    link = "https://y.qq.com/n/ryqq/songDetail/$sMid",
                    extra = mapOf("songmid" to sMid, "song_id" to info.optLong("id").toString()),
                    isVip = info.optJSONObject("pay")?.optInt("pay_play") == 1,
                )
            )
        }
        val album = Playlist(
            id = mid,
            name = basic.str("albumName"),
            cover = "https://y.gtimg.cn/music/photo_new/T002R300x300M000$mid.jpg",
            trackCount = songs.size,
            creator = singers.joinToString(" / "),
            description = basic.str("desc"),
            source = source.id,
            link = "https://y.qq.com/n/ryqq/albumDetail/$mid",
            isAlbum = true,
        )
        return album to songs
    }

    override fun getTopLists(): List<TopList> {
        val payload = JSONObject()
            .put("comm", JSONObject().put("cv", 4747474).put("ct", 24).put("format", "json").put("platform", "yqq.json"))
            .put("topList", JSONObject().put("module", "musicToplist.ToplistInfoServer").put("method", "GetAll").put("param", JSONObject()))
        val url = "https://u.y.qq.com/cgi-bin/musicu.fcg?format=json&data=${HttpClientFactory.urlEncode(payload.toString())}"
        val root = JSONObject(HttpClientFactory.getString(url, headers = headers(), randomIp = true))
        val groups = root.optJSONObject("topList")?.optJSONObject("data")?.optJSONArray("group") ?: return emptyList()
        val out = mutableListOf<TopList>()
        groups.forEachObject { group ->
            val groupName = group.str("groupName")
            group.optJSONArray("toplist")?.forEachObject { item ->
                val topId = item.optInt("topId")
                val title = item.str("title")
                if (topId <= 0 || title.isEmpty() || item.optInt("recType") == 10010) return@forEachObject
                val cover = item.firstStr("frontPicUrl", "mbFrontPicUrl", "headPicUrl", "musichallPicUrl").ensureHttps()
                out.add(
                    TopList(
                        id = topId.toString(),
                        name = title,
                        cover = cover,
                        description = HttpClientFactory.stripHtmlTags(item.str("intro")),
                        updateFrequency = item.str("updateTips"),
                        trackCount = item.optInt("totalNum"),
                        playCount = item.optLong("listenNum"),
                        source = source.id,
                        link = "https://y.qq.com/n/ryqq/toplist/$topId",
                        group = groupName,
                    )
                )
            }
        }
        return out
    }

    override fun getTopListSongs(topListId: String, limit: Int): List<Song> {
        val count = limit.coerceIn(1, 100)
        val url = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_toplist_cp.fcg?topid=$topListId&song_begin=0&song_num=$count&format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=h5&needNewCode=1&tpl=3"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true)
        val arr = JSONObject(HttpClientFactory.unwrapJsonp(raw)).optJSONArray("songlist") ?: return emptyList()
        val songs = mutableListOf<Song>()
        var rank = 0
        arr.forEachObject { wrapper ->
            val data = wrapper.optJSONObject("data") ?: return@forEachObject
            val mid = data.str("songmid")
            val name = HttpClientFactory.htmlUnescape(data.str("songname"))
            if (mid.isEmpty() || name.isEmpty()) return@forEachObject
            rank++
            val artists = mutableListOf<String>()
            data.optJSONArray("singer")?.forEachObject { s -> artists.add(HttpClientFactory.htmlUnescape(s.str("name"))) }
            val alMid = data.str("albummid")
            val flac = data.optLong("sizeflac")
            val mp320 = data.optLong("size320")
            songs.add(
                Song(
                    id = mid,
                    name = name,
                    artist = artists.joinToString(" / "),
                    album = HttpClientFactory.htmlUnescape(data.str("albumname")),
                    albumId = alMid,
                    duration = data.optInt("interval"),
                    size = flac.takeIf { it > 0 } ?: mp320.takeIf { it > 0 } ?: data.optLong("size128"),
                    bitrate = if (flac > 0) 900 else if (mp320 > 0) 320 else 128,
                    source = source.id,
                    ext = if (flac > 0) "flac" else "mp3",
                    cover = if (alMid.isNotEmpty()) "https://y.gtimg.cn/music/photo_new/T002R300x300M000$alMid.jpg" else "",
                    link = "https://y.qq.com/n/ryqq/songDetail/$mid",
                    extra = mapOf("songmid" to mid, "song_id" to data.optLong("songid").toString(), "rank" to rank.toString()),
                    isVip = data.optJSONObject("pay")?.optInt("payplay") == 1,
                )
            )
        }
        return songs
    }

    override fun getPlaylistCategories(): List<PlaylistCategory> {
        val url = "https://c.y.qq.com/splcloud/fcgi-bin/fcg_get_diss_tag_conf.fcg?format=json&inCharset=utf8&outCharset=utf-8"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true)
        val cats = JSONObject(HttpClientFactory.unwrapJsonp(raw)).optJSONObject("data")?.optJSONArray("categories") ?: return emptyList()
        val out = mutableListOf(PlaylistCategory(id = "10000000", name = "全部", group = "全部", source = source.id, hot = true))
        cats.forEachObject { group ->
            val groupName = group.str("categoryGroupName")
            group.optJSONArray("items")?.forEachObject { item ->
                val cid = item.optInt("categoryId")
                val name = HttpClientFactory.htmlUnescape(item.str("categoryName"))
                if (item.optInt("usable") == 0 || cid == 0 || cid == 10000000 || name.isEmpty()) return@forEachObject
                out.add(PlaylistCategory(id = cid.toString(), name = name, group = groupName, source = source.id))
            }
        }
        return out
    }

    override fun getCategoryPlaylists(categoryId: String, page: Int, limit: Int): List<Playlist> {
        val cid = categoryId.trim().ifEmpty { "10000000" }
        val offset = (page.coerceAtLeast(1) - 1) * limit
        val url = "https://c.y.qq.com/splcloud/fcgi-bin/fcg_get_diss_by_tag.fcg?" +
            "picmid=1&rnd=0.1&g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0&categoryId=$cid&sortId=5&sin=$offset&ein=${offset + limit - 1}"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true)
        val list = JSONObject(HttpClientFactory.unwrapJsonp(raw)).optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        list.forEachObject { item ->
            val id = item.str("dissid")
            val name = HttpClientFactory.htmlUnescape(item.str("dissname"))
            if (id.isEmpty() || name.isEmpty()) return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = name,
                    cover = item.str("imgurl").ensureHttps(),
                    trackCount = item.optInt("song_count").takeIf { it > 0 } ?: item.optInt("song_num"),
                    playCount = item.optLong("listennum"),
                    creator = HttpClientFactory.htmlUnescape(item.optJSONObject("creator")?.str("name").orEmpty()),
                    description = HttpClientFactory.stripHtmlTags(item.str("introduction")),
                    source = source.id,
                    link = "https://y.qq.com/n/ryqq/playlist/$id",
                )
            )
        }
        return out
    }

    override fun getUserPlaylists(page: Int, limit: Int): List<Playlist> {
        if (cookie.isBlank()) return emptyList()
        val uin = extractUin()
        if (uin == "0") return emptyList()
        val url = "https://c.y.qq.com/rsc/fcgi-bin/fcg_user_created_diss?hostuin=$uin&sin=${(page - 1) * limit}&size=$limit&format=json&inCharset=utf8&outCharset=utf-8"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true)
        val data = JSONObject(HttpClientFactory.unwrapJsonp(raw)).optJSONObject("data") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        data.optJSONArray("disslist")?.forEachObject { item ->
            val id = item.optLong("dissid").takeIf { it > 0 }?.toString()
                ?: item.optLong("tid").takeIf { it > 0 }?.toString()
                ?: return@forEachObject
            val name = item.firstStr("diss_name", "title")
            if (name.isEmpty()) return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = HttpClientFactory.htmlUnescape(name),
                    cover = item.firstStr("diss_cover", "cover").ensureHttps(),
                    trackCount = item.optInt("song_cnt").takeIf { it > 0 } ?: item.optInt("song_count"),
                    playCount = item.optLong("listen_num"),
                    creator = uin,
                    source = source.id,
                    link = "https://y.qq.com/n/ryqq/playlist/$id",
                )
            )
        }
        return out
    }

    override fun getUserListenStat(): PlatformListenStat {
        val nowMs = PlatformTime.currentTimeMillis()
        if (cookie.isBlank()) {
            return PlatformListenStat(
                sourceId = source.id,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.NEED_LOGIN,
                message = "未登录 QQ 音乐账号，登录后可尝试同步听歌时长，或点击右侧「校准」手动录入",
            )
        }
        val map = HttpClientFactory.parseCookieMap(cookie)
        val uin = extractUin()
        val musicKey = listOf(map["qqmusic_key"], map["qm_keyst"], map["musickey"])
            .firstOrNull { !it.isNullOrBlank() }
            ?.trim()
            .orEmpty()
        if (uin == "0" && musicKey.isBlank()) {
            return PlatformListenStat(
                sourceId = source.id,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.NEED_LOGIN,
                message = "QQ 音乐 Cookie 缺少登录票据，请重新登录后同步",
            )
        }
        val payload = JSONObject().apply {
            put(
                "comm",
                JSONObject().apply {
                    put("ct", 24)
                    put("cv", 0)
                    put("platform", "yqq")
                    put("format", "json")
                    if (uin != "0") put("uin", uin)
                    if (musicKey.isNotBlank()) put("authst", musicKey)
                }
            )
            put(
                "profileReport",
                JSONObject()
                    .put("module", "music.recommend.UserProfileSettingSvr")
                    .put("method", "GetProfileReport")
                    .put("param", JSONObject())
            )
            put(
                "listenDetail",
                JSONObject()
                    .put("module", "music.listening.ListeningSvr")
                    .put("method", "QueryListeningDetail")
                    .put("param", JSONObject())
            )
        }
        val musicuRaw = runCatching {
            HttpClientFactory.postJson(
                url = "https://u.y.qq.com/cgi-bin/musicu.fcg",
                jsonBody = payload.toString(),
                headers = headers(referer = "https://y.qq.com/"),
                randomIp = true,
            )
        }.getOrNull()

        val homepageRaw = if (uin != "0") {
            runCatching {
                val url = "https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg?cid=205360838&userid=$uin&reqfrom=1&format=json"
                HttpClientFactory.getString(
                    url = url,
                    headers = headers(referer = "https://y.qq.com/portal/profile.html"),
                    randomIp = true,
                )
            }.getOrNull()
        } else {
            null
        }
        return parseQqListenStatJson(musicuRaw, homepageRaw, uin, nowMs)
    }

    internal fun parseQqListenStatJson(
        musicuRaw: String?,
        homepageRaw: String?,
        uin: String = "",
        nowMs: Long = PlatformTime.currentTimeMillis(),
    ): PlatformListenStat {
        var nickname = ""
        var syncedSeconds = 0L
        var listenSongs = 0L
        var loginExpired = false
        var listenCode = -1

        musicuRaw?.trim()?.takeIf { it.startsWith("{") }?.let { raw ->
            runCatching {
                val root = JSONObject(raw)
                val listenReq = root.optJSONObject("listenDetail")
                if (listenReq != null) {
                    listenCode = listenReq.optInt("code", -1)
                    if (listenCode == 1000) loginExpired = true
                    if (listenCode == 0) {
                        val d = listenReq.optJSONObject("data")
                        if (d != null) {
                            extractDurationSecondsFromJson(d)?.let { if (it > syncedSeconds) syncedSeconds = it }
                        }
                    }
                }
                val profileReq = root.optJSONObject("profileReport")
                if (profileReq != null) {
                    val pCode = profileReq.optInt("code", -1)
                    if (pCode == 1000) loginExpired = true
                    if (pCode == 0) {
                        val d = profileReq.optJSONObject("data")
                        val card = d?.optJSONObject("UserInfoCard")
                        val cardNick = card?.firstStr("NickName", "nickName", "nick").orEmpty()
                        if (cardNick.isNotBlank()) nickname = cardNick
                        val reportArr = d?.optJSONObject("ListeningReport")?.optJSONArray("Report")
                        if (reportArr != null) {
                            extractDurationSecondsFromArray(reportArr)?.let {
                                if (it > syncedSeconds) syncedSeconds = it
                            }
                        }
                    }
                }
            }
        }

        homepageRaw?.let { raw ->
            runCatching {
                val unwrapped = HttpClientFactory.unwrapJsonp(raw).trim()
                if (unwrapped.startsWith("{")) {
                    val root = JSONObject(unwrapped)
                    if (root.optInt("code", 0) == 1000) {
                        loginExpired = true
                    } else {
                        val data = root.optJSONObject("data")
                        val creator = data?.optJSONObject("creator")
                        if (nickname.isBlank()) {
                            nickname = creator?.firstStr("nick", "nickname").orEmpty()
                        }
                        if (creator != null) {
                            val nums = creator.optJSONObject("nums")
                            val songs = nums?.optLong("favsongnum", 0L) ?: 0L
                            if (songs > listenSongs) listenSongs = songs
                            extractDurationSecondsFromJson(creator)?.let {
                                if (it > syncedSeconds) syncedSeconds = it
                            }
                        }
                    }
                }
            }
        }

        val displayAccount = nickname.ifBlank { if (uin.isNotBlank() && uin != "0") "QQ $uin" else "" }
        return when {
            syncedSeconds > 0L -> PlatformListenStat(
                sourceId = source.id,
                syncedSeconds = syncedSeconds,
                listenSongsCount = listenSongs,
                accountName = displayAccount,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.SYNCED,
                message = "已同步 QQ 音乐云端听歌时长",
            )
            loginExpired && nickname.isBlank() -> PlatformListenStat(
                sourceId = source.id,
                accountName = displayAccount,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.NEED_LOGIN,
                message = "QQ 音乐登录态已过期，请重新登录后重试",
            )
            nickname.isNotBlank() || listenCode == 10007 -> PlatformListenStat(
                sourceId = source.id,
                listenSongsCount = listenSongs,
                accountName = displayAccount,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.PARTIAL,
                message = "已识别 QQ 账号，但 QQ 音乐接口暂未开放累计总时长读取，请点右侧「校准」填入 QQ 音乐个人页时长参与累加",
            )
            else -> PlatformListenStat(
                sourceId = source.id,
                accountName = displayAccount,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.ERROR,
                message = "QQ 音乐时长接口暂不可用，可点击右侧「校准」手动填入历史时长",
            )
        }
    }

    private fun extractDurationSecondsFromArray(arr: JSONArray): Long? {
        var best = 0L
        for (i in 0 until arr.length()) {
            val item = arr.opt(i) ?: continue
            val candidate = when (item) {
                is JSONObject -> extractDurationSecondsFromJson(item)
                is JSONArray -> extractDurationSecondsFromArray(item)
                is String -> parseChineseDurationToSeconds(item)
                else -> null
            }
            if (candidate != null && candidate > best) best = candidate
        }
        return best.takeIf { it > 0L }
    }

    private fun extractDurationSecondsFromJson(obj: JSONObject, depth: Int = 0): Long? {
        if (depth > 4) return null
        val secKeys = listOf(
            "total_listen_time", "totalListenTime", "total_time", "totalTime",
            "total_duration", "totalDuration", "listen_time", "listenTime",
            "listen_duration", "listenDuration", "play_time", "playTime",
        )
        for (k in secKeys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.optLong(k, -1L)
                if (v > 0L) return v
            }
        }
        val minKeys = listOf("total_min", "totalMin", "listen_min", "listenMin", "total_minutes", "listen_minutes")
        for (k in minKeys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.optLong(k, -1L)
                if (v > 0L) return v * 60L
            }
        }
        val msKeys = listOf("total_time_ms", "listen_time_ms", "total_duration_ms")
        for (k in msKeys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.optLong(k, -1L)
                if (v >= 1000L) return v / 1000L
            }
        }
        var best = 0L
        for (k in obj.keys()) {
            val v = obj.opt(k) ?: continue
            val candidate = when (v) {
                is String -> {
                    val looksLikeListenText = v.contains("听") || v.contains("时长") ||
                        k.contains("time", ignoreCase = true) || k.contains("duration", ignoreCase = true) ||
                        k.contains("title", ignoreCase = true) || k.contains("desc", ignoreCase = true) ||
                        k.contains("text", ignoreCase = true) || k.contains("sub", ignoreCase = true)
                    if (looksLikeListenText) parseChineseDurationToSeconds(v) else null
                }
                is JSONObject -> extractDurationSecondsFromJson(v, depth + 1)
                is JSONArray -> extractDurationSecondsFromArray(v)
                else -> null
            }
            if (candidate != null && candidate > best) best = candidate
        }
        return best.takeIf { it > 0L }
    }

    // --- QQ QR Login with persistent in-memory session cookie jar ---
    private class MemoryCookieJar {
        val store = linkedMapOf<String, String>()

        fun capture(resp: PlatformHttpResponse) {
            HttpClientFactory.parseSetCookieHeaders(resp.headers("Set-Cookie")).forEach { (k, v) ->
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    store[k] = v
                }
            }
        }

        fun cookieHeader(): String = HttpClientFactory.joinCookieMap(store)

        fun cookieMap(): Map<String, String> = store.toMap()
    }

    private var activeQrJar: MemoryCookieJar? = null
    private var activeQrsig: String = ""
    private var activeLoginSig: String = ""

    private fun qrHeaders(jar: MemoryCookieJar, referer: String, origin: String = ""): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        put("Referer", referer)
        if (origin.isNotEmpty()) put("Origin", origin)
        val ck = jar.cookieHeader()
        if (ck.isNotEmpty()) put("Cookie", ck)
    }

    override fun createQrLogin(): QRLoginSession? {
        val jar = MemoryCookieJar()
        val warmupUrl = "https://xui.ptlogin2.qq.com/cgi-bin/xlogin?appid=716027609&daid=383&style=33&login_text=%E7%99%BB%E5%BD%95&hide_title_bar=1&hide_border=1&target=self&s_url=https%3A%2F%2Fgraph.qq.com%2Foauth2.0%2Flogin_jump&pt_3rd_aid=100497308&theme=2"
        runCatching {
            val warmResp = HttpClientFactory.getResponse(
                url = warmupUrl,
                headers = qrHeaders(jar, referer = "https://xui.ptlogin2.qq.com/"),
                connectTimeoutMs = 15_000L,
                readTimeoutMs = 20_000L,
            )
            jar.capture(warmResp)
        }
        val showUrl = "https://xui.ptlogin2.qq.com/ssl/ptqrshow?appid=716027609&e=2&l=M&s=3&d=72&v=4&t=${Random.nextDouble()}&daid=383&pt_3rd_aid=100497308&u1=https%3A%2F%2Fgraph.qq.com%2Foauth2.0%2Flogin_jump"
        val showResp = HttpClientFactory.getResponse(
            url = showUrl,
            headers = qrHeaders(jar, referer = "https://xui.ptlogin2.qq.com/"),
            connectTimeoutMs = 15_000L,
            readTimeoutMs = 20_000L,
        )
        if (!showResp.isSuccessful || showResp.body.isEmpty()) return null
        jar.capture(showResp)
        val cookies = jar.cookieMap()
        val qrsig = cookies["qrsig"]?.takeIf { it.isNotBlank() } ?: return null
        activeQrJar = jar
        activeQrsig = qrsig
        activeLoginSig = cookies["pt_login_sig"].orEmpty()
        return QRLoginSession(
            source = source.id,
            key = qrsig,
            imageDataBase64 = CryptoUtils.base64Encode(showResp.body),
            expiresAtSec = PlatformTime.currentTimeMillis() / 1000L + 120L,
        )
    }

    override fun checkQrLogin(key: String): QRLoginResult? {
        val jar = activeQrJar ?: return QRLoginResult(source.id, key, QRLoginStatus.EXPIRED, "会话已失效，请重新获取二维码")
        val qrsig = activeQrsig.ifBlank { key }
        val ptqrtoken = CryptoUtils.qqHash33(qrsig)
        val checkUrl = "https://xui.ptlogin2.qq.com/ssl/ptqrlogin?u1=https%3A%2F%2Fgraph.qq.com%2Foauth2.0%2Flogin_jump" +
            "&ptqrtoken=$ptqrtoken&ptredirect=0&h=1&t=1&g=1&from_ui=1&ptlang=2052" +
            "&action=0-0-${PlatformTime.currentTimeMillis()}&js_ver=26071711&js_type=1" +
            "&login_sig=${HttpClientFactory.urlEncode(activeLoginSig)}&pt_uistyle=40&aid=716027609&daid=383&pt_3rd_aid=100497308&pt_js_version=c1987b96"
        val checkResp = HttpClientFactory.getResponse(
            url = checkUrl,
            headers = qrHeaders(jar, referer = "https://xui.ptlogin2.qq.com/"),
            followRedirects = false,
            connectTimeoutMs = 15_000L,
            readTimeoutMs = 20_000L,
        )
        jar.capture(checkResp)
        val raw = checkResp.bodyString()
        val parts = Regex("'([^']*)'").findAll(raw).map { it.groupValues[1] }.toList()
        if (parts.size < 5) {
            return QRLoginResult(source.id, key, QRLoginStatus.FAILED, "状态解析失败")
        }
        val code = parts[0]
        val redirectUrl = parts[2]
        val message = parts[4]
        val status = when (code) {
            "0" -> QRLoginStatus.SUCCESS
            "65" -> QRLoginStatus.EXPIRED
            "66" -> QRLoginStatus.WAITING
            "67" -> QRLoginStatus.SCANNED
            else -> QRLoginStatus.FAILED
        }
        if (status != QRLoginStatus.SUCCESS) {
            return QRLoginResult(source.id, key, status, message.ifBlank { status.label })
        }
        return try {
            val finalCookie = completeQqOAuth(jar, redirectUrl)
            if (finalCookie.isNotBlank()) {
                updateCookie(finalCookie)
                QRLoginResult(source.id, key, QRLoginStatus.SUCCESS, "登录成功", finalCookie)
            } else {
                QRLoginResult(source.id, key, QRLoginStatus.FAILED, "未能获取 QQ 音乐票据")
            }
        } catch (e: Exception) {
            QRLoginResult(source.id, key, QRLoginStatus.FAILED, "OAuth 换票失败: ${e.message}")
        }
    }

    private fun completeQqOAuth(jar: MemoryCookieJar, startUrl: String): String {
        var cur = startUrl
        repeat(8) {
            val hopResp = HttpClientFactory.getResponse(
                url = cur,
                headers = qrHeaders(jar, referer = "https://xui.ptlogin2.qq.com/"),
                followRedirects = false,
            )
            jar.capture(hopResp)
            val loc = hopResp.header("Location")
            if (loc.isNullOrBlank()) return@repeat
            cur = if (loc.startsWith("http")) loc else "https://graph.qq.com$loc"
        }
        val pSkey = jar.store["p_skey"] ?: return ""
        val redirectUri = "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=${HttpClientFactory.urlEncode("https://y.qq.com/")}"
        val formParams = linkedMapOf(
            "response_type" to "code",
            "client_id" to "100497308",
            "redirect_uri" to redirectUri,
            "scope" to "get_user_info,get_app_friends",
            "state" to "state",
            "switch" to "",
            "from_ptlogin" to "1",
            "src" to "1",
            "update_auth" to "1",
            "openapi" to "1010_1030",
            "g_tk" to CryptoUtils.qqGtk33(pSkey).toString(),
            "auth_time" to PlatformTime.currentTimeMillis().toString(),
            "ui" to PlatformText.randomUuid(),
        )
        val authResp = HttpClientFactory.postFormResponse(
            url = "https://graph.qq.com/oauth2.0/authorize",
            formParams = formParams,
            headers = qrHeaders(jar, referer = "https://graph.qq.com/oauth2.0/login_jump", origin = "https://graph.qq.com"),
            followRedirects = false,
        )
        jar.capture(authResp)
        val authFinalUrl = authResp.header("Location").orEmpty()
        val code = Regex("[?&]code=([^&]+)").find(authFinalUrl)?.groupValues?.get(1) ?: return ""
        val loginPayload = JSONObject()
            .put("comm", JSONObject().put("g_tk", 5381).put("platform", "yqq").put("ct", 24).put("cv", 0))
            .put(
                "req",
                JSONObject()
                    .put("module", "QQConnectLogin.LoginServer")
                    .put("method", "QQLogin")
                    .put("param", JSONObject().put("code", code))
            )
        val merged = jar.cookieMap().toMutableMap()
        val musicuResp = HttpClientFactory.postJsonResponse(
            url = "https://u.y.qq.com/cgi-bin/musicu.fcg",
            jsonBody = loginPayload.toString(),
            headers = qrHeaders(jar, referer = "https://y.qq.com/"),
        )
        val bodyStr = musicuResp.bodyString()
        merged.putAll(HttpClientFactory.parseSetCookieHeaders(musicuResp.headers("Set-Cookie")))
        runCatching {
            val data = JSONObject(bodyStr).optJSONObject("req")?.optJSONObject("data")
            if (data != null) {
                val mKey = data.firstStr("musickey", "qqmusic_key", "qm_keyst")
                val mId = data.firstStr("musicid", "uin")
                if (mKey.isNotEmpty()) {
                    merged["qqmusic_key"] = mKey
                    merged["qm_keyst"] = mKey
                    merged["musickey"] = mKey
                }
                if (mId.isNotEmpty()) {
                    merged["uin"] = mId
                    merged["musicid"] = mId
                }
            }
        }
        return HttpClientFactory.joinCookieMap(merged)
    }
}