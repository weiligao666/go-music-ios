package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.PlatformListenStat
import com.gomusicdl.shared.model.PlatformListenSyncStatus
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.model.parseChineseDurationToSeconds
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.platform.PlatformText
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.concurrent.Volatile
import kotlin.random.Random

class KuwoProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.KUWO

    @Volatile
    private var cookie: String = initialCookie.trim()

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    private fun headers(referer: String = "http://www.kuwo.cn/"): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        put("Referer", referer)
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val pn = (page - 1).coerceAtLeast(0)
        val url = "http://www.kuwo.cn/search/searchMusicBykeyWord?vipver=1&client=kt&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&mobi=1&issubtitle=1&show_copyright_off=1&pn=$pn&rn=${limit.coerceIn(1, 30)}&all=$q"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true)
        val root = JSONObject(raw)
        val list = root.optJSONArray("abslist") ?: return emptyList()
        val songs = mutableListOf<Song>()
        list.forEachObject { item ->
            if (item.optInt("bitSwitch", 1) == 0) return@forEachObject
            val rid = item.str("MUSICRID").removePrefix("MUSIC_")
            if (rid.isEmpty()) return@forEachObject
            val name = HttpClientFactory.htmlUnescape(item.str("SONGNAME"))
            val artist = HttpClientFactory.htmlUnescape(item.str("ARTIST"))
            val album = HttpClientFactory.htmlUnescape(item.str("ALBUM"))
            val duration = item.str("DURATION").toIntOrNull() ?: 0
            val minfo = item.str("MINFO")
            val hasFlac = minfo.contains("format:flac", ignoreCase = true)
            val has320 = minfo.contains("bitrate:320", ignoreCase = true)
            val cover = normalizeKuwoImage(item.firstStr("hts_MVPIC", "web_albumpic_short"))
            songs.add(
                Song(
                    id = rid,
                    name = name,
                    artist = artist,
                    album = album,
                    albumId = item.str("ALBUMID"),
                    duration = duration,
                    bitrate = if (hasFlac) 900 else if (has320) 320 else 128,
                    source = source.id,
                    ext = if (hasFlac) "flac" else "mp3",
                    cover = cover,
                    link = "http://www.kuwo.cn/play_detail/$rid",
                    extra = mapOf("rid" to rid),
                )
            )
        }
        return songs
    }

    override fun searchPlaylists(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = HttpClientFactory.urlEncode(keyword)
        val pn = (page - 1).coerceAtLeast(0)
        val url = "http://search.kuwo.cn/r.s?all=$q&ft=playlist&itemset=web_2013&client=kt&pcmp4=1&geo=c&vipver=1&pn=$pn&rn=${limit.coerceIn(1, 20)}&rformat=json&encoding=utf8"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true).replace('\'', '"')
        val arr = JSONObject(raw).optJSONArray("abslist") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val id = item.str("playlistid")
            if (id.isEmpty()) return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = HttpClientFactory.htmlUnescape(item.str("name")),
                    cover = normalizeKuwoImage(item.str("pic")),
                    trackCount = item.str("songnum").toIntOrNull() ?: 0,
                    playCount = item.str("playcnt").toLongOrNull() ?: 0L,
                    creator = HttpClientFactory.htmlUnescape(item.str("nickname")),
                    description = HttpClientFactory.htmlUnescape(item.str("intro")),
                    source = source.id,
                    link = "http://www.kuwo.cn/playlist_detail/$id",
                )
            )
        }
        return out
    }

    override fun searchAlbums(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = HttpClientFactory.urlEncode(keyword)
        val pn = (page - 1).coerceAtLeast(0)
        val url = "http://search.kuwo.cn/r.s?all=$q&ft=album&itemset=web_2013&client=kt&pcmp4=1&geo=c&vipver=1&pn=$pn&rn=${limit.coerceIn(1, 20)}&rformat=json&encoding=utf8"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true).replace('\'', '"')
        val arr = JSONObject(raw).optJSONArray("albumlist") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val id = item.str("albumid")
            if (id.isEmpty()) return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = HttpClientFactory.htmlUnescape(item.str("name")),
                    cover = normalizeKuwoImage(item.str("pic")),
                    trackCount = item.str("songnum").toIntOrNull() ?: 0,
                    creator = HttpClientFactory.htmlUnescape(item.str("artist")),
                    description = HttpClientFactory.htmlUnescape(item.str("info")),
                    source = source.id,
                    link = "http://www.kuwo.cn/album_detail/$id",
                    isAlbum = true,
                )
            )
        }
        return out
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val rid = song.extra["rid"]?.ifBlank { null } ?: song.id
        if (rid.isBlank()) return null

        val brList = candidateBitrates(quality)
        val randomUser = "C_APK_guanwang_${PlatformTime.currentTimeMillis()}${Random.nextInt(100000, 999999)}"
        var lowFallback: ResolvedStream? = null
        for (br in brList) {
            try {
                val url = "https://mobi.kuwo.cn/mobi.s?f=web&source=kwplayercar_ar_6.0.0.9_B_jiakong_vh.apk&from=PC&type=convert_url_with_sign&br=$br&rid=$rid&user=$randomUser"
                val obj = JSONObject(HttpClientFactory.getString(url, headers = headers(), randomIp = true))
                val data = obj.optJSONObject("data") ?: continue
                val parsed = parseMobiStream(br, data) ?: continue
                if (isSevereDowngrade(br, parsed)) {
                    if (lowFallback == null) lowFallback = parsed
                    continue
                }
                return parsed
            } catch (_: Exception) {
            }
        }
        // Web fallback
        val webStream = try {
            val webCookie = if (cookie.contains("kw_token")) cookie else "$cookie; kw_token=secret_token"
            val text = HttpClientFactory.getString(
                "http://www.kuwo.cn/api/v1/www/music/playUrl?mid=$rid&type=music&httpsStatus=1",
                headers = mapOf(
                    "User-Agent" to HttpClientFactory.UA_CHROME,
                    "Cookie" to webCookie,
                    "Secret" to "kuwo_web_secret",
                ),
                randomIp = true,
            )
            val audioUrl = JSONObject(text).optJSONObject("data")?.str("url").orEmpty()
            if (audioUrl.startsWith("http")) {
                ResolvedStream(url = audioUrl, ext = inferExtFromUrl(audioUrl, "mp3"), bitrate = 128)
            } else null
        } catch (_: Exception) {
            null
        }
        return webStream ?: lowFallback
    }

    internal fun candidateBitrates(quality: AudioQuality): List<String> = when (quality) {
        AudioQuality.AUTO, AudioQuality.MASTER, AudioQuality.HIRES, AudioQuality.LOSSLESS,
        AudioQuality.ATMOS, AudioQuality.ATMOS_51, AudioQuality.SPATIAL, AudioQuality.VIVID,
        AudioQuality.ULTRA -> listOf("2000kflac", "320kmp3", "flac", "192kmp3", "128kmp3")
        AudioQuality.HIGH -> listOf("320kmp3", "192kmp3", "128kmp3")
        AudioQuality.HIGHER -> listOf("192kmp3", "128kmp3")
        else -> listOf("128kmp3")
    }

    internal fun parseMobiStream(requestedBr: String, data: JSONObject): ResolvedStream? {
        val audioUrl = data.str("url")
        if (!audioUrl.startsWith("http")) return null
        val rawFmt = data.str("format").lowercase()
        val fmt = rawFmt.ifEmpty { inferExtFromUrl(audioUrl, if (requestedBr.contains("flac")) "flac" else "mp3") }
        if (fmt in ENCRYPTED_KUWO_FORMATS || audioUrl.substringBefore('?').endsWith(".mflac", ignoreCase = true)) {
            return null
        }
        val reportedBr = data.optInt("bitrate")
        val actualBr = when {
            reportedBr in 1..9999 -> reportedBr
            requestedBr.contains("2000") -> 2000
            requestedBr.contains("flac") -> 900
            requestedBr.contains("320") -> 320
            requestedBr.contains("192") -> 192
            else -> 128
        }
        return ResolvedStream(
            url = audioUrl,
            ext = fmt,
            bitrate = actualBr,
            headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
        )
    }

    internal fun isSevereDowngrade(requestedBr: String, stream: ResolvedStream): Boolean {
        val requestedHigh = requestedBr.contains("flac") || requestedBr.contains("320")
        return requestedHigh && stream.bitrate in 1..95
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val rid = song.extra["rid"]?.ifBlank { null } ?: song.id
        if (rid.isBlank()) return ParsedLyrics()

        // 1. Try NewLyric verbatim + translation (yeelion XOR + zlib + GB18030)
        try {
            val encParam = CryptoUtils.kuwoEncryptNewLyricParam("user=12345,web,web,web&requester=localhost&req=1&rid=MUSIC_$rid&lrcx=1")
            val rawBytes = HttpClientFactory.getBytes(
                "http://newlyric.kuwo.cn/newlyric.lrc?$encParam",
                headers = headers(),
                randomIp = true,
            )
            val decoded = CryptoUtils.kuwoDecryptNewLyric(rawBytes)
            if (!decoded.isNullOrBlank()) {
                val parsed = LyricParser.parseKuwoLrcx(decoded)
                if (!parsed.isEmpty) return parsed
            }
        } catch (_: Exception) {
        }

        // 2. Fallback: mobile H5 JSON lyrics
        return try {
            val text = HttpClientFactory.getString(
                "http://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=$rid&httpsStatus=1",
                headers = headers(),
                randomIp = true,
            )
            val arr = JSONObject(text).optJSONObject("data")?.optJSONArray("lrclist") ?: return ParsedLyrics()
            val sb = StringBuilder()
            arr.forEachObject { line ->
                val sec = line.str("time").toDoubleOrNull() ?: return@forEachObject
                val textLine = line.str("lineLyric")
                sb.append(LyricParser.formatLrcTimestamp((sec * 1000).toLong())).append(textLine).append('\n')
            }
            LyricParser.parseAuto(sb.toString())
        } catch (_: Exception) {
            ParsedLyrics()
        }
    }

    override fun getSongById(songId: String): Song? {
        val text = HttpClientFactory.getString(
            "http://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=$songId&httpsStatus=1",
            headers = headers(),
            randomIp = true,
        )
        val info = JSONObject(text).optJSONObject("data")?.optJSONObject("songinfo") ?: return null
        return Song(
            id = songId,
            name = HttpClientFactory.htmlUnescape(info.str("songName").ifEmpty { "Kuwo_$songId" }),
            artist = HttpClientFactory.htmlUnescape(info.str("artist")),
            album = HttpClientFactory.htmlUnescape(info.str("album")),
            duration = info.str("duration").toIntOrNull() ?: 0,
            source = source.id,
            cover = normalizeKuwoImage(info.str("pic")),
            link = "http://www.kuwo.cn/play_detail/$songId",
            extra = mapOf("rid" to songId),
        )
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val (uid, sid) = extractUidAndSid()
        val authQuery = buildString {
            if (uid.isNotEmpty()) append("&uid=").append(HttpClientFactory.urlEncode(uid))
            if (sid.isNotEmpty()) append("&sid=").append(HttpClientFactory.urlEncode(sid))
        }
        val url = "http://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid=$playlistId&pn=0&rn=200&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1&vipver=1&newver=1$authQuery"
        val obj = JSONObject(HttpClientFactory.getString(url, headers = headers(), randomIp = true))
        val arr = obj.optJSONArray("musiclist")
        if (arr == null && !obj.has("title") && !obj.has("id")) return null
        val songs = mutableListOf<Song>()
        arr?.forEachObject { item ->
            val rid = item.str("id")
            if (rid.isEmpty()) return@forEachObject
            songs.add(
                Song(
                    id = rid,
                    name = HttpClientFactory.htmlUnescape(item.firstStr("name", "song_name")),
                    artist = HttpClientFactory.htmlUnescape(item.firstStr("artist", "artist_name")),
                    album = HttpClientFactory.htmlUnescape(item.str("album")),
                    duration = item.str("duration").toIntOrNull() ?: item.optInt("duration"),
                    source = source.id,
                    cover = normalizeKuwoImage(item.str("albumpic")),
                    link = "http://www.kuwo.cn/play_detail/$rid",
                    extra = mapOf("rid" to rid),
                )
            )
        }
        val pl = Playlist(
            id = playlistId,
            name = HttpClientFactory.htmlUnescape(obj.str("title").ifEmpty { "酷我歌单 $playlistId" }),
            cover = normalizeKuwoImage(obj.str("pic")).ifBlank { songs.firstOrNull()?.cover.orEmpty() },
            trackCount = obj.str("total").toIntOrNull()?.takeIf { it > 0 } ?: songs.size,
            playCount = obj.str("playnum").toLongOrNull() ?: 0L,
            creator = HttpClientFactory.htmlUnescape(obj.str("uname")),
            description = HttpClientFactory.htmlUnescape(obj.str("info")),
            source = source.id,
            link = "http://www.kuwo.cn/playlist_detail/$playlistId",
        )
        return pl to songs
    }

    override fun getUserPlaylists(page: Int, limit: Int): List<Playlist> {
        val (uid, sid) = extractUidAndSid()
        if (uid.isEmpty()) return emptyList()
        val pn = (page - 1).coerceAtLeast(0)
        val rn = limit.coerceIn(1, 50)
        val sidQuery = if (sid.isNotEmpty()) "&sid=${HttpClientFactory.urlEncode(sid)}" else ""
        val ops = listOf("getlistbyuid", "getuserlist")
        for (op in ops) {
            val url = "http://nplserver.kuwo.cn/pl.svc?op=$op&uid=${HttpClientFactory.urlEncode(uid)}$sidQuery&pn=$pn&rn=$rn&encode=utf8&keyset=pl2012&identity=kuwo&newver=1"
            val parsed = runCatching {
                val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true)
                parseKuwoUserPlaylistsJson(raw, uid)
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    override fun getUserListenStat(): PlatformListenStat {
        val nowMs = PlatformTime.currentTimeMillis()
        val (uid, sid) = extractUidAndSid()
        if (cookie.isBlank() || uid.isEmpty()) {
            return PlatformListenStat(
                sourceId = source.id,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.NEED_LOGIN,
                message = "未登录酷我账号；因酷我暂无公开累计时长接口，也可直接点右侧「校准」录入历史时长",
            )
        }
        val cookieMap = HttpClientFactory.parseCookieMap(cookie)
        val csrf = cookieMap["kw_token"].orEmpty().ifBlank { cookieMap["Hm_Iuvt_cdb524f42f23cer9b268564v7y735ewrq2324"].orEmpty() }
        val webHeaders = headers("https://www.kuwo.cn/").toMutableMap().apply {
            if (csrf.isNotBlank()) put("csrf", csrf)
        }
        val userInfoRaw = runCatching {
            HttpClientFactory.getString("https://www.kuwo.cn/api/www/user/info", headers = webHeaders, randomIp = true)
        }.getOrNull()

        val signListRaw = if (sid.isNotBlank()) {
            runCatching {
                val url = "https://integralapi.kuwo.cn/api/v1/online/sign/v1/earningSignIn/newUserSignList" +
                    "?loginUid=${HttpClientFactory.urlEncode(uid)}&loginSid=${HttpClientFactory.urlEncode(sid)}&appUid=${HttpClientFactory.urlEncode(uid)}"
                HttpClientFactory.getString(
                    url = url,
                    headers = headers("https://h5app.kuwo.cn/"),
                    randomIp = true,
                )
            }.getOrNull()
        } else {
            null
        }
        return parseKuwoListenStatJson(userInfoRaw, signListRaw, uid, nowMs)
    }

    internal fun parseKuwoListenStatJson(
        userInfoRaw: String?,
        signListRaw: String?,
        uid: String,
        nowMs: Long = PlatformTime.currentTimeMillis(),
    ): PlatformListenStat {
        var nickname = ""
        var totalSeconds = 0L

        fun scanObj(obj: JSONObject?) {
            if (obj == null) return
            if (nickname.isBlank()) {
                nickname = obj.firstStr("nickname", "uname", "name", "username")
            }
            val secKeys = listOf("totalListenTime", "total_listen_time", "totalDuration", "listenDuration")
            for (k in secKeys) {
                val v = obj.optLong(k, -1L)
                if (v > totalSeconds) totalSeconds = v
            }
            val minKeys = listOf("totalListenMin", "total_listen_min")
            for (k in minKeys) {
                val v = obj.optLong(k, -1L)
                if (v > 0L && v * 60L > totalSeconds) totalSeconds = v * 60L
            }
            val textVal = obj.firstStr("listenTimeDesc", "totalListenDesc")
            if (textVal.isNotBlank()) {
                parseChineseDurationToSeconds(textVal)?.let { if (it > totalSeconds) totalSeconds = it }
            }
        }

        userInfoRaw?.trim()?.takeIf { it.startsWith("{") }?.let { raw ->
            runCatching {
                val root = JSONObject(raw)
                scanObj(root.optJSONObject("data"))
                scanObj(root)
            }
        }
        signListRaw?.trim()?.takeIf { it.startsWith("{") }?.let { raw ->
            runCatching {
                val root = JSONObject(raw)
                scanObj(root.optJSONObject("data"))
            }
        }

        val displayAccount = nickname.ifBlank { if (uid.isNotBlank()) "酷我 $uid" else "" }
        return if (totalSeconds > 0L) {
            PlatformListenStat(
                sourceId = source.id,
                syncedSeconds = totalSeconds,
                accountName = displayAccount,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.SYNCED,
                message = "已同步酷我云端听歌时长",
            )
        } else {
            PlatformListenStat(
                sourceId = source.id,
                accountName = displayAccount,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.UNSUPPORTED,
                message = "酷我官方暂无公开的累计总听歌时长接口，请点击右侧「校准」填入酷我 App 个人页时长即可参与累加",
            )
        }
    }

    private fun extractUidAndSid(): Pair<String, String> {
        val map = HttpClientFactory.parseCookieMap(cookie)
        val uid = listOf(map["userid"], map["uid"])
            .firstOrNull { !it.isNullOrBlank() && it.trim() != "0" }
            ?.trim()
            .orEmpty()
        val sid = listOf(map["websid"], map["sid"], map["token"], map["t3"])
            .firstOrNull { !it.isNullOrBlank() && !it.equals("null", ignoreCase = true) }
            ?.trim()
            .orEmpty()
        return uid to sid
    }

    internal fun parseKuwoUserPlaylistsJson(raw: String, uid: String): List<Playlist> {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return emptyList()
        val arr = JSONObject(trimmed).optJSONArray("plist") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        val skippedTypes = setOf("RADIO", "ORDER", "TAG", "ARTIST", "ALBUM", "USER", "PC_DEFAULT", "MOBI_DEFAULT")
        arr.forEachObject { item ->
            if (item.optInt("hidden", 0) == 1) return@forEachObject
            val type = item.str("type").uppercase()
            if (type in skippedTypes) return@forEachObject
            val id = item.optLong("id").takeIf { it > 0L }?.toString()
                ?: item.str("id").takeIf { it.isNotEmpty() && it != "0" }
                ?: return@forEachObject
            val rawTitle = HttpClientFactory.htmlUnescape(item.str("title"))
            val title = when {
                rawTitle.isNotBlank() -> rawTitle
                type == "MYFAVORITE" -> "我喜欢听"
                else -> return@forEachObject
            }
            out.add(
                Playlist(
                    id = id,
                    name = title,
                    cover = normalizeKuwoImage(item.str("pic")),
                    trackCount = item.optInt("musicnum"),
                    playCount = item.optLong("playnum"),
                    creator = if (type == "MYFAVORITE") "酷我我喜欢" else "酷我账号 ($uid)",
                    description = HttpClientFactory.htmlUnescape(item.str("info")),
                    source = source.id,
                    link = "http://www.kuwo.cn/playlist_detail/$id",
                )
            )
        }
        return out.distinctBy { it.id }
    }

    override fun getAlbumDetail(albumId: String): Pair<Playlist, List<Song>>? {
        val url = "http://search.kuwo.cn/r.s?stype=albuminfo&albumid=$albumId&show_copyright_off=1&alflac=1&vipver=1&mobi=1&pn=0&rn=100"
        val raw = HttpClientFactory.getString(url, headers = headers(), randomIp = true).replace('\'', '"')
        val obj = JSONObject(raw)
        val arr = obj.optJSONArray("musiclist") ?: return null
        val albumName = HttpClientFactory.htmlUnescape(obj.str("name"))
        val albumCover = normalizeKuwoImage(obj.firstStr("hts_img", "img"))
        val songs = mutableListOf<Song>()
        arr.forEachObject { item ->
            val rid = item.firstStr("id", "musicrid").removePrefix("MUSIC_")
            if (rid.isEmpty()) return@forEachObject
            songs.add(
                Song(
                    id = rid,
                    name = HttpClientFactory.htmlUnescape(item.str("name")),
                    artist = HttpClientFactory.htmlUnescape(item.str("artist")),
                    album = albumName,
                    albumId = albumId,
                    duration = item.str("duration").toIntOrNull() ?: item.optInt("duration"),
                    source = source.id,
                    cover = albumCover,
                    link = "http://www.kuwo.cn/play_detail/$rid",
                    extra = mapOf("rid" to rid),
                )
            )
        }
        val album = Playlist(
            id = albumId,
            name = albumName,
            cover = albumCover,
            trackCount = songs.size,
            creator = HttpClientFactory.htmlUnescape(obj.firstStr("aartist", "artist")),
            description = HttpClientFactory.htmlUnescape(obj.str("info")),
            source = source.id,
            link = "http://www.kuwo.cn/album_detail/$albumId",
            isAlbum = true,
        )
        return album to songs
    }

    override fun getTopLists(): List<TopList> {
        return DEFAULT_KUWO_TOPLISTS
    }

    override fun getTopListSongs(topListId: String, limit: Int): List<Song> {
        val url = "http://kbangserver.kuwo.cn/ksong.s?from=pc&fmt=json&pn=0&rn=${limit.coerceIn(1, 200)}&type=bang&data=content&id=$topListId&show_copyright_off=1&pcmp4=1"
        val obj = JSONObject(HttpClientFactory.getString(url, headers = headers(), randomIp = true))
        val arr = obj.optJSONArray("musiclist") ?: return emptyList()
        val songs = mutableListOf<Song>()
        var rank = 0
        arr.forEachObject { item ->
            val rid = item.str("id")
            val name = HttpClientFactory.htmlUnescape(item.str("name"))
            if (rid.isEmpty() || name.isEmpty()) return@forEachObject
            rank++
            songs.add(
                Song(
                    id = rid,
                    name = name,
                    artist = HttpClientFactory.htmlUnescape(item.str("artist")),
                    album = HttpClientFactory.htmlUnescape(item.str("album")),
                    albumId = item.str("albumid"),
                    duration = item.str("song_duration").toIntOrNull() ?: item.str("duration").toIntOrNull() ?: 0,
                    source = source.id,
                    cover = "",
                    link = "http://www.kuwo.cn/play_detail/$rid",
                    extra = mapOf("rid" to rid, "rank" to rank.toString()),
                )
            )
        }
        return songs
    }

    override fun getPlaylistCategories(): List<PlaylistCategory> {
        return listOf(
            "热门", "华语", "欧美", "日韩", "粤语", "流行", "摇滚", "民谣", "电子", "说唱", "古风", "轻音乐", "影视", "伤感", "治愈", "运动", "开车"
        ).map { PlaylistCategory(id = it, name = it, group = "热门分类", source = source.id, hot = true) }
    }

    override fun getCategoryPlaylists(categoryId: String, page: Int, limit: Int): List<Playlist> {
        val kw = categoryId.trim().ifEmpty { "热门" }
        return searchPlaylists(kw, limit)
    }

    private fun normalizeKuwoImage(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        val url = when {
            s.startsWith("http://") || s.startsWith("https://") -> s
            s.startsWith("//") -> "https:$s"
            s.startsWith("img") -> "https://$s"
            else -> "https://img1.kuwo.cn/star/albumcover/${s.trimStart('/')}"
        }
        return url.replace("/120/", "/500/").replace("/150/", "/500/").replace("/240/", "/500/").ensureHttps()
    }

    companion object {
        private val ENCRYPTED_KUWO_FORMATS = setOf(
            "mflac", "mgg", "qmc", "qmc0", "qmc3", "qmcflac", "ncm", "kgm", "kgg",
        )

        private val DEFAULT_KUWO_TOPLISTS = listOf(
            TopList("93", "酷我飙升榜", "", "酷我音乐热度飙升最快单曲", "每日更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "官方榜"),
            TopList("17", "酷我新歌榜", "", "酷我最新发行热门单曲", "每日更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "官方榜"),
            TopList("16", "酷我热歌榜", "", "酷我全站收听量最高单曲", "每日更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "官方榜"),
            TopList("158", "抖音热歌榜", "", "抖音热门流行单曲", "每日更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "特色榜"),
            TopList("292", "DJ 嗨歌榜", "", "劲爆 DJ 与电音精选", "每周更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "特色榜"),
            TopList("284", "酷我热评榜", "", "评论互动最多单曲", "每周更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "特色榜"),
            TopList("145", "酷我会员畅听榜", "", "高音质热门畅听榜单", "每周更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "官方榜"),
            TopList("104", "酷我华语榜", "", "华语流行精选排行", "每周更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "地区榜"),
            TopList("22", "欧美榜", "", "欧美热门流行排行", "每周更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "地区榜"),
            TopList("184", "韩语榜", "", "K-Pop 热门单曲排行", "每周更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "地区榜"),
            TopList("183", "日语榜", "", "J-Pop & ACG 热门排行", "每周更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "地区榜"),
            TopList("278", "古风音乐榜", "", "国风与古风热门单曲", "每周更新", 100, 0, "kuwo", "http://www.kuwo.cn/rankList", "曲风榜"),
        )
    }
}
