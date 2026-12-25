package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.PlatformListenStat
import com.gomusicdl.shared.model.PlatformListenSyncStatus
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.QRLoginResult
import com.gomusicdl.shared.model.QRLoginSession
import com.gomusicdl.shared.model.QRLoginStatus
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.platform.PlatformText
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.concurrent.Volatile

class KugouProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.KUGOU

    @Volatile
    private var cookie: String = initialCookie.trim()

    @Volatile
    private var cachedDfid: String = ""

    @Volatile
    private var cachedDfidMid: String = ""

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
        cachedDfid = ""
        cachedDfidMid = ""
    }

    private fun mobileHeaders(): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_MOBILE_KUGOU)
        put("Referer", "http://m.kugou.com")
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    private fun pcHeaders(): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        put("Referer", "https://www.kugou.com/")
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val p = page.coerceAtLeast(1)
        val url = "http://songsearch.kugou.com/song_search_v2?keyword=$q&platform=WebFilter&format=json&page=$p&pagesize=${limit.coerceIn(1, 30)}&userid=-1&clientver=&tag=em&filter=2&iscorrection=1&privilege_filter=0&_=${PlatformTime.currentTimeMillis()}"
        val text = HttpClientFactory.getString(
            url,
            headers = mapOf("User-Agent" to HttpClientFactory.UA_ANDROID_SEARCH),
            randomIp = true,
        )
        val lists = JSONObject(text).optJSONObject("data")?.optJSONArray("lists") ?: return emptyList()
        val songs = mutableListOf<Song>()
        lists.forEachObject { item ->
            val fileHash = item.str("FileHash")
            val hqHash = item.str("HQFileHash")
            val sqHash = item.str("SQFileHash")
            val resHash = item.str("ResFileHash")
            val bestHash = listOf(sqHash, hqHash, fileHash, resHash).firstOrNull { it.length == 32 } ?: return@forEachObject
            val duration = item.optInt("Duration")
            val sqSize = item.optLong("SQFileSize")
            val hqSize = item.optLong("HQFileSize")
            val fileSize = item.optLong("FileSize")
            val (size, bitrate, ext) = when {
                sqSize > 0 && sqHash.isNotEmpty() -> Triple(sqSize, if (duration > 0) ((sqSize * 8) / 1000 / duration).toInt() else 900, "flac")
                hqSize > 0 && hqHash.isNotEmpty() -> Triple(hqSize, 320, "mp3")
                else -> Triple(fileSize, 128, "mp3")
            }
            val cover = item.str("Image").replace("{size}", "240").ensureHttps()
            val albumAudioId = item.firstStr("MixSongID", "ID")
            val audioId = item.str("Audioid")
            val albumId = item.str("AlbumID")
            val priv = item.optInt("Privilege")
            songs.add(
                Song(
                    id = bestHash,
                    name = HttpClientFactory.stripHtmlTags(item.str("SongName")),
                    artist = HttpClientFactory.stripHtmlTags(item.str("SingerName")),
                    album = HttpClientFactory.stripHtmlTags(item.str("AlbumName")),
                    albumId = albumId,
                    duration = duration,
                    size = size,
                    bitrate = bitrate,
                    source = source.id,
                    ext = ext,
                    cover = cover,
                    link = "https://www.kugou.com/song/#hash=$bestHash",
                    extra = buildMap {
                        put("hash", bestHash)
                        if (fileHash.isNotEmpty()) put("file_hash", fileHash)
                        if (hqHash.isNotEmpty()) put("hq_hash", hqHash)
                        if (sqHash.isNotEmpty()) put("sq_hash", sqHash)
                        if (resHash.isNotEmpty()) put("res_hash", resHash)
                        if (albumAudioId.isNotEmpty()) put("album_audio_id", albumAudioId)
                        if (audioId.isNotEmpty()) put("audio_id", audioId)
                        if (albumId.isNotEmpty()) put("album_id", albumId)
                        put("privilege", priv.toString())
                    },
                    isVip = priv == 10 || priv == 8,
                )
            )
        }
        return songs
    }

    override fun searchPlaylists(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = HttpClientFactory.urlEncode(keyword)
        val url = "http://mobilecdn.kugou.com/api/v3/search/special?format=json&keyword=$q&page=${page.coerceAtLeast(1)}&pagesize=${limit.coerceIn(1, 20)}"
        val text = HttpClientFactory.getString(url, headers = mobileHeaders(), randomIp = true)
        val arr = JSONObject(text).optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val id = item.optLong("specialid").takeIf { it > 0 }?.toString() ?: return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = HttpClientFactory.stripHtmlTags(item.str("specialname")),
                    cover = item.str("imgurl").replace("{size}", "400").ensureHttps(),
                    trackCount = item.optInt("songcount"),
                    playCount = item.optLong("playcount"),
                    creator = item.str("nickname"),
                    description = item.str("intro"),
                    source = source.id,
                    link = "https://www.kugou.com/yy/special/single/$id.html",
                )
            )
        }
        return out
    }

    override fun searchAlbums(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = HttpClientFactory.urlEncode(keyword)
        val url = "http://mobilecdn.kugou.com/api/v3/search/album?format=json&keyword=$q&page=${page.coerceAtLeast(1)}&pagesize=${limit.coerceIn(1, 20)}"
        val text = HttpClientFactory.getString(url, headers = mobileHeaders(), randomIp = true)
        val arr = JSONObject(text).optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val id = item.optLong("albumid").takeIf { it > 0 }?.toString() ?: return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = HttpClientFactory.stripHtmlTags(item.str("albumname")),
                    cover = item.str("imgurl").replace("{size}", "400").ensureHttps(),
                    trackCount = item.optInt("songcount"),
                    creator = item.str("singername"),
                    description = item.str("intro"),
                    source = source.id,
                    link = "https://www.kugou.com/album/$id.html",
                    isAlbum = true,
                )
            )
        }
        return out
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val cookieMap = HttpClientFactory.parseCookieMap(cookie)
        val hashes = candidateHashes(song, quality)

        // 1. Try Android Lite v5 API if logged in with token + userid + KUGOU_API_MID
        val hasAppCookie = !cookieMap["token"].isNullOrBlank() &&
            !cookieMap["userid"].isNullOrBlank() &&
            cookieMap["userid"] != "0" &&
            !cookieMap["KUGOU_API_MID"].isNullOrBlank()
        if (hasAppCookie) {
            val v5Qualities = when (quality) {
                AudioQuality.AUTO, AudioQuality.MASTER, AudioQuality.HIRES -> listOf("high", "flac", "320", "128")
                AudioQuality.LOSSLESS -> listOf("flac", "320", "128")
                AudioQuality.HIGH -> listOf("320", "128")
                else -> listOf("128")
            }
            for (h in hashes) {
                for (qStr in v5Qualities) {
                    val stream = tryFetchV5Url(song, h, qStr, cookieMap)
                    if (stream != null) return stream
                }
            }
        }

        // 2. Try tracker CDN v2 endpoints (works for many tracks & VIP cookies)
        var previewFallback: ResolvedStream? = null
        for (h in hashes) {
            val stream = tryFetchTrackerUrl(h, song.duration) ?: continue
            if (!stream.isPreview) return stream
            if (previewFallback == null) previewFallback = stream
        }

        // 3. Fallback: mobile getSongInfo.php (free tracks / standard quality)
        val fallbackHashes = listOfNotNull(
            song.extra["file_hash"]?.ifBlank { null },
            song.extra["hq_hash"]?.ifBlank { null },
            song.extra["hash"]?.ifBlank { null },
            song.id.ifBlank { null },
        ).distinct()
        for (h in fallbackHashes) {
            val stream = tryFetchMobilePlayInfo(h, song.duration) ?: continue
            if (!stream.isPreview) return stream
            if (previewFallback == null) previewFallback = stream
        }
        return previewFallback
    }

    private fun candidateHashes(song: Song, quality: AudioQuality): List<String> {
        val res = song.extra["res_hash"]?.ifBlank { null }
        val sq = song.extra["sq_hash"]?.ifBlank { null }
        val hq = song.extra["hq_hash"]?.ifBlank { null }
        val std = song.extra["file_hash"]?.ifBlank { null }
        val primary = song.extra["hash"]?.ifBlank { null } ?: song.id.ifBlank { null }
        val ordered = when (quality) {
            AudioQuality.AUTO, AudioQuality.MASTER, AudioQuality.HIRES -> listOfNotNull(res, sq, hq, primary, std)
            AudioQuality.LOSSLESS -> listOfNotNull(sq, hq, primary, std)
            AudioQuality.HIGH -> listOfNotNull(hq, primary, std)
            else -> listOfNotNull(std, primary, hq)
        }
        return ordered.map { it.lowercase() }.filter { it.length == 32 }.distinct()
    }

    private fun tryFetchV5Url(song: Song, hash: String, quality: String, cookieMap: Map<String, String>): ResolvedStream? {
        return try {
            val token = cookieMap["token"] ?: return null
            val userId = cookieMap["userid"] ?: return null
            val mid = cookieMap["KUGOU_API_MID"] ?: return null
            val dfid = cookieMap["dfid"]?.ifBlank { "-" } ?: "-"
            val clientTime = (PlatformTime.currentTimeMillis() / 1000L).toString()
            val albumId = song.extra["album_id"]?.ifBlank { null } ?: song.albumId.ifBlank { "0" }
            val albumAudioId = song.extra["album_audio_id"]?.ifBlank { null }
                ?: song.extra["audio_id"]?.ifBlank { null } ?: "0"
            val params = linkedMapOf(
                "dfid" to dfid,
                "mid" to mid,
                "uuid" to "-",
                "appid" to LITE_APP_ID,
                "clientver" to LITE_VER,
                "clienttime" to clientTime,
                "token" to token,
                "userid" to userId,
                "album_id" to albumId,
                "area_code" to "1",
                "hash" to hash,
                "ssa_flag" to "is_fromtrack",
                "version" to "11436",
                "page_id" to "967177915",
                "quality" to quality,
                "album_audio_id" to albumAudioId,
                "behavior" to "play",
                "pid" to "411",
                "cmd" to "26",
                "pidversion" to "3001",
                "IsFreePart" to "0",
                "ppage_id" to "356753938,823673182,967485191",
                "cdnBackup" to "1",
                "kcard" to "0",
                "module" to "",
                "key" to CryptoUtils.md5Hex(hash + CryptoUtils.KUGOU_LITE_KEY + LITE_APP_ID + mid + userId),
            )
            params["signature"] = CryptoUtils.kugouSignAndroid(params)
            val query = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
            val text = HttpClientFactory.getString(
                "https://gateway.kugou.com/v5/url?$query",
                headers = mapOf(
                    "User-Agent" to ANDROID_LITE_UA,
                    "x-router" to "trackercdn.kugou.com",
                    "dfid" to dfid,
                    "clienttime" to clientTime,
                    "mid" to mid,
                    "kg-rc" to "1",
                    "kg-thash" to "5d816a0",
                    "kg-rec" to "1",
                    "kg-rf" to "B9EDA08A64250DEFFBCADDEE00F8F25F",
                    "Cookie" to cookie,
                ),
                randomIp = true,
            )
            val obj = JSONObject(text)
            val urlArr = obj.optJSONArray("url")
            val url = urlArr?.optString(0)?.takeIf { it.startsWith("http") }
                ?: obj.str("url").takeIf { it.startsWith("http") }
                ?: return null
            val ext = obj.firstStr("extName", "extname", "fileType").lowercase().ifEmpty { inferExtFromUrl(url, "mp3") }
            val br = obj.optInt("bitRate").takeIf { it > 0 } ?: obj.optInt("bitrate")
            ResolvedStream(
                url = url,
                ext = ext,
                bitrate = if (br > 10000) br / 1000 else br,
                size = obj.optLong("fileSize").takeIf { it > 0 } ?: obj.optLong("filesize"),
                headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun tryFetchTrackerUrl(hash: String, expectedDurationSec: Int): ResolvedStream? {
        val urls = listOf(
            "https://trackercdn.kugou.com/i/v2/?cdnBackup=1&behavior=download&pid=1&cmd=21&appid=1001&hash=$hash&key=${CryptoUtils.md5Hex(hash + "kgcloudv2")}",
            "http://trackercdn.kugou.com/i/?cmd=4&pid=1&forceDown=0&vip=1&hash=$hash&key=${CryptoUtils.md5Hex(hash + "kgcloud")}",
        )
        for (u in urls) {
            try {
                val text = HttpClientFactory.getString(u, headers = pcHeaders(), randomIp = true)
                val obj = JSONObject(text)
                val urlArr = obj.optJSONArray("url")
                val audioUrl = urlArr?.optString(0)?.takeIf { it.startsWith("http") }
                    ?: obj.str("url").takeIf { it.startsWith("http") }
                    ?: continue
                val ext = obj.firstStr("extName", "extname").lowercase().ifEmpty { inferExtFromUrl(audioUrl, "mp3") }
                val br = obj.optInt("bitRate").takeIf { it > 0 } ?: obj.optInt("bitrate")
                val reportedDur = obj.optInt("timeLength")
                val isFreePart = obj.optInt("is_free_part", 0) == 1 || obj.optInt("free_part", 0) == 1
                return ResolvedStream(
                    url = audioUrl,
                    ext = ext,
                    bitrate = if (br > 10000) br / 1000 else br,
                    size = obj.optLong("fileSize"),
                    headers = pcHeaders(),
                    isPreview = isLikelyPreview(reportedDur, expectedDurationSec, isFreePart),
                )
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun tryFetchMobilePlayInfo(hash: String, expectedDurationSec: Int): ResolvedStream? {
        return try {
            val text = HttpClientFactory.getString(
                "http://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=$hash",
                headers = mobileHeaders(),
                randomIp = true,
            )
            val obj = JSONObject(text)
            val url = obj.str("url")
            if (obj.optInt("errcode") != 0 || url.isEmpty()) return null
            val ext = obj.str("extName").lowercase().ifEmpty { inferExtFromUrl(url, "mp3") }
            val br = obj.optInt("bitRate")
            val reportedDur = obj.optInt("timeLength")
            val isFreePart = obj.optInt("is_free_part", 0) == 1 || obj.optInt("privilege", 0) == 10
            ResolvedStream(
                url = url,
                ext = ext,
                bitrate = if (br > 10000) br / 1000 else br,
                size = obj.optLong("fileSize"),
                headers = mobileHeaders(),
                isPreview = isLikelyPreview(reportedDur, expectedDurationSec, isFreePart),
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun isLikelyPreview(
        reportedDurationSec: Int,
        expectedDurationSec: Int,
        isFreePart: Boolean,
    ): Boolean {
        if (isFreePart) return true
        return expectedDurationSec >= 120 &&
            reportedDurationSec in 1..90 &&
            reportedDurationSec < (expectedDurationSec * 0.6).toInt()
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val hash = song.extra["hash"]?.ifBlank { null } ?: song.id
        if (hash.isBlank()) return ParsedLyrics()
        val searchUrl = "http://krcs.kugou.com/search?ver=1&client=mobi&duration=${song.duration * 1000}&hash=$hash&album_audio_id="
        val searchText = HttpClientFactory.getString(searchUrl, headers = mobileHeaders(), randomIp = true)
        val cand = JSONObject(searchText).optJSONArray("candidates")?.optJSONObject(0) ?: return ParsedLyrics()
        val id = cand.str("id")
        val accessKey = cand.str("accesskey")
        if (id.isEmpty() || accessKey.isEmpty()) return ParsedLyrics()
        val dlUrl = "http://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$accessKey&fmt=krc&charset=utf8"
        val dlObj = JSONObject(HttpClientFactory.getString(dlUrl, headers = mobileHeaders(), randomIp = true))
        val content = dlObj.str("content")
        if (content.isEmpty()) return ParsedLyrics()
        return if (dlObj.optInt("contenttype") == 2 || dlObj.str("fmt") == "lrc") {
            val lrc = (CryptoUtils.base64Decode(content)).decodeToString()
            LyricParser.parseAuto(lrc)
        } else {
            val krc = CryptoUtils.decryptKrcBase64(content)
            LyricParser.parseKrc(krc)
        }
    }

    override fun getSongById(songId: String): Song? {
        val text = HttpClientFactory.getString(
            "http://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=$songId",
            headers = mobileHeaders(),
            randomIp = true,
        )
        val obj = JSONObject(text)
        val name = obj.str("songName")
        if (name.isEmpty()) return null
        return Song(
            id = songId,
            name = name,
            artist = obj.str("author_name"),
            duration = obj.optInt("timeLength"),
            size = obj.optLong("fileSize"),
            bitrate = obj.optInt("bitRate"),
            source = source.id,
            url = obj.str("url"),
            ext = obj.str("extName").lowercase().ifEmpty { "mp3" },
            cover = obj.str("album_img").replace("{size}", "240").ensureHttps(),
            link = "https://www.kugou.com/song/#hash=$songId",
            extra = mapOf("hash" to songId),
        )
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val rawId = playlistId.trim()
        if (rawId.isEmpty()) return null

        // 1. Personal cloud playlist encoded as "cloud:<listId>:<type>:<globalCollectionId>"
        if (rawId.startsWith(CLOUD_ID_PREFIX)) {
            val parts = rawId.removePrefix(CLOUD_ID_PREFIX).split(':', limit = 3)
            val listId = parts.getOrNull(0).orEmpty().trim()
            val listType = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val gcid = parts.getOrNull(2).orEmpty().trim()
            val auth = extractKugouAuth()

            if (listId.isNotEmpty() && auth != null) {
                val cloudDetail = fetchCloudListTracks(listId, listType, gcid, auth)
                if (cloudDetail != null && cloudDetail.second.isNotEmpty()) {
                    return cloudDetail
                }
            }
            if (gcid.isNotEmpty()) {
                val pubDetail = fetchPublicCollectionDetail(gcid, auth)
                if (pubDetail != null) return pubDetail
            }
            if (listId.isNotEmpty() && auth != null) {
                val cloudEmpty = fetchCloudListTracks(listId, listType, gcid, auth)
                if (cloudEmpty != null) return cloudEmpty
            }
            return null
        }

        // 2. Global collection ID (e.g. collection_3_1049244401_2005_0 from share link or bound playlist)
        if (rawId.startsWith("collection_") || !rawId.all { it.isDigit() }) {
            val auth = extractKugouAuth()
            val pubDetail = fetchPublicCollectionDetail(rawId, auth)
            if (pubDetail != null && pubDetail.second.isNotEmpty()) return pubDetail

            // If private user collection, extract listid from collection_X_uid_listid_0 and try cloudlist API
            val match = Regex("^collection_\\d+_(\\d+)_(\\d+)_\\d+$").matchEntire(rawId)
            if (match != null && auth != null) {
                val listId = match.groupValues[2]
                val cloudDetail = fetchCloudListTracks(listId, 0, rawId, auth)
                if (cloudDetail != null) return cloudDetail
            }
            return pubDetail
        }

        // 3. Standard public specialid (numeric)
        val specialResult = runCatching {
            val url = "http://mobilecdn.kugou.com/api/v3/special/song?specialid=$rawId&page=1&pagesize=200&version=9108&area_code=1"
            val root = JSONObject(HttpClientFactory.getString(url, headers = mobileHeaders(), randomIp = true))
            val arr = root.optJSONObject("data")?.optJSONArray("info") ?: return@runCatching null
            val songs = parseMobileTrackArray(arr)
            val infoUrl = "http://mobilecdn.kugou.com/api/v3/special/info?specialid=$rawId&version=9108&area_code=1"
            val infoData = runCatching {
                JSONObject(HttpClientFactory.getString(infoUrl, headers = mobileHeaders(), randomIp = true)).optJSONObject("data")
            }.getOrNull()
            val pl = Playlist(
                id = rawId,
                name = infoData?.str("specialname")?.ifBlank { "酷狗歌单 $rawId" } ?: "酷狗歌单 $rawId",
                cover = infoData?.str("imgurl")?.replace("{size}", "400")?.ensureHttps().orEmpty().ifBlank { songs.firstOrNull()?.cover.orEmpty() },
                trackCount = infoData?.optInt("songcount")?.takeIf { it > 0 } ?: songs.size,
                playCount = infoData?.optLong("playcount") ?: 0L,
                creator = infoData?.str("nickname").orEmpty(),
                description = infoData?.str("intro").orEmpty(),
                source = source.id,
                link = "https://www.kugou.com/yy/special/single/$rawId.html",
            )
            pl to songs
        }.getOrNull()
        if (specialResult != null) return specialResult

        // Fallback: numeric id might be a personal cloud listid when logged in
        val auth = extractKugouAuth()
        if (auth != null) {
            return fetchCloudListTracks(rawId, 0, "", auth)
        }
        return null
    }

    override fun getUserPlaylists(page: Int, limit: Int): List<Playlist> {
        val auth = extractKugouAuth() ?: return emptyList()
        val effectiveDfid = resolveDfid(auth)
        val bodyJson = JSONObject().apply {
            put("userid", auth.userid.toLongOrNull() ?: auth.userid)
            put("token", auth.token)
            put("total_ver", 979)
            put("type", 2)
            put("page", page.coerceAtLeast(1))
            put("pagesize", limit.coerceIn(1, 50))
        }.toString()

        // Try Lite client signing first (matches QR login), then Standard Android signing
        val configs = listOf(
            Triple(LITE_APP_ID, LITE_VER, CryptoUtils.KUGOU_LITE_SIGN),
            Triple(STD_APP_ID, STD_VER, CryptoUtils.KUGOU_ANDROID_SIGN),
        )
        for ((appId, clientVer, salt) in configs) {
            val parsed = runCatching {
                val clientTime = (PlatformTime.currentTimeMillis() / 1000L).toString()
                val params = linkedMapOf(
                    "dfid" to effectiveDfid,
                    "mid" to auth.mid,
                    "uuid" to "-",
                    "appid" to appId,
                    "clientver" to clientVer,
                    "clienttime" to clientTime,
                    "token" to auth.token,
                    "userid" to auth.userid,
                    "plat" to "1",
                )
                params["signature"] = CryptoUtils.kugouSignAndroid(params, bodyJson, salt)
                val query = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
                val text = HttpClientFactory.postJson(
                    url = "https://gateway.kugou.com/v7/get_all_list?$query",
                    jsonBody = bodyJson,
                    headers = gatewayHeaders(effectiveDfid, auth.mid, clientTime, router = "cloudlist.service.kugou.com"),
                    randomIp = true,
                )
                parseKugouUserPlaylistsJson(text, auth.userid)
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    override fun getUserListenStat(): PlatformListenStat {
        val nowMs = PlatformTime.currentTimeMillis()
        val auth = extractKugouAuth()
            ?: return PlatformListenStat(
                sourceId = source.id,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.NEED_LOGIN,
                message = "请先使用「扫码登录」酷狗账号，获取客户端凭证后即可同步云端累计听歌时长",
            )
        val effectiveDfid = resolveDfid(auth)
        val uidLong = auth.userid.toLongOrNull() ?: 0L
        if (uidLong <= 0L) {
            return PlatformListenStat(
                sourceId = source.id,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.NEED_LOGIN,
                message = "酷狗账号 ID 无效，请重新扫码登录",
            )
        }
        val clientTime = nowMs / 1000L
        val gradeVer = "10597"
        val key = CryptoUtils.md5Hex(LITE_APP_ID + CryptoUtils.KUGOU_LITE_SIGN + gradeVer + clientTime)
        val proof = JSONObject()
            .put("clienttime", clientTime)
            .put("userid", uidLong)
            .toString()
        val encryptedProof = CryptoUtils.kugouRawRsaEncryptLite(proof)
        val bodyJson = JSONObject().apply {
            put("mid", auth.mid)
            put("type", 1)
            put("uuid", auth.guid.ifBlank { "-" })
            put("userid", uidLong)
            put("p", encryptedProof)
            put("appid", LITE_APP_ID)
            put("clientver", gradeVer)
            put("clienttime", clientTime)
            put("key", key)
        }.toString()

        val url = "https://gateway.kugou.com/v2/get_grade_info?dfid=${HttpClientFactory.urlEncode(effectiveDfid)}"
        val headers = buildMap {
            put("x-router", "userinfo.user.kugou.com")
            put("User-Agent", "Android15-1070-$gradeVer-201-0-get_user_grade_info-wifi")
            put("KG-Rec", "1")
            put("KG-RC", "1")
            if (cookie.isNotBlank()) put("Cookie", cookie)
        }
        return try {
            val rawBytes = HttpClientFactory.postRaw(
                url = url,
                rawBody = bodyJson,
                contentType = "text/plain; charset=ISO-8859-1",
                headers = headers,
                randomIp = true,
            )
            parseKugouGradeInfoJson((rawBytes).decodeToString(), auth.userid, nowMs)
        } catch (e: Exception) {
            PlatformListenStat(
                sourceId = source.id,
                accountName = "酷狗 $uidLong",
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.ERROR,
                message = "酷狗听歌时长同步失败：${e.message ?: "网络异常"}",
            )
        }
    }

    internal fun parseKugouGradeInfoJson(
        raw: String,
        userId: String,
        nowMs: Long = PlatformTime.currentTimeMillis(),
    ): PlatformListenStat {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) {
            return PlatformListenStat(
                sourceId = source.id,
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.ERROR,
                message = "酷狗返回格式异常，请稍后重试或手动校准",
            )
        }
        val root = JSONObject(trimmed)
        val status = root.optInt("status", 0)
        val errCode = root.optInt("error_code", root.optInt("errcode", 0))
        val dataObj = root.optJSONObject("data")
            ?: root.optString("data").trim().takeIf { it.startsWith("{") }?.let(::JSONObject)
        if (status != 1 || errCode != 0 || dataObj == null) {
            val msg = root.firstStr("error", "errmsg", "msg")
            val isAuthError = errCode in setOf(20018, 20019, 10004, 10005, 10006)
            return PlatformListenStat(
                sourceId = source.id,
                accountName = if (userId.isNotBlank()) "酷狗 $userId" else "",
                lastSyncedAtMs = nowMs,
                status = if (isAuthError) PlatformListenSyncStatus.NEED_LOGIN else PlatformListenSyncStatus.ERROR,
                message = if (isAuthError) {
                    "酷狗凭证已过期，请重新扫码登录"
                } else {
                    "酷狗未返回云端时长${if (msg.isNotBlank()) "（$msg）" else ""}，可重试或手动校准"
                },
            )
        }
        val totalSec = dataObj.optLong("d_sec", -1L)
        val grade = dataObj.optInt("p_grade", 0)
        val levelText = if (grade > 0) "Lv.$grade" else ""
        return if (totalSec >= 0L) {
            PlatformListenStat(
                sourceId = source.id,
                syncedSeconds = totalSec,
                levelText = levelText,
                accountName = if (userId.isNotBlank()) "酷狗 $userId" else "",
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.SYNCED,
                message = "已同步酷狗云端累计听歌时长",
            )
        } else {
            PlatformListenStat(
                sourceId = source.id,
                levelText = levelText,
                accountName = if (userId.isNotBlank()) "酷狗 $userId" else "",
                lastSyncedAtMs = nowMs,
                status = PlatformListenSyncStatus.PARTIAL,
                message = "酷狗暂未返回累计时长字段，可点击右侧「校准」手动填入",
            )
        }
    }

    private data class KugouAuth(
        val userid: String,
        val token: String,
        val mid: String,
        val dfid: String,
        val guid: String,
    )

    private fun extractKugouAuth(): KugouAuth? {
        if (cookie.isBlank()) return null
        val map = HttpClientFactory.parseCookieMap(cookie)
        val composite = parseCompositeParam(map["KuGoo"])
        val userid = listOf(map["userid"], composite["KugooID"], map["KugooID"])
            .firstOrNull { !it.isNullOrBlank() && it.trim() != "0" }
            ?.trim()
            .orEmpty()
        val token = listOf(map["token"], composite["t"], map["t"])
            .firstOrNull { !it.isNullOrBlank() && !it.equals("null", ignoreCase = true) }
            ?.trim()
            .orEmpty()
        if (userid.isEmpty() || token.isEmpty()) return null
        val guid = map["KUGOU_API_GUID"]?.trim().orEmpty().ifBlank { "gomusic-$userid" }
        val mid = listOf(map["KUGOU_API_MID"], map["mid"], map["kg_mid"])
            .firstOrNull { !it.isNullOrBlank() }
            ?.trim()
            ?: CryptoUtils.kugouCalculateMid(guid)
        val dfid = listOf(map["dfid"], map["kg_dfid"])
            .firstOrNull { !it.isNullOrBlank() && it.trim() != "-" }
            ?.trim()
            .orEmpty()
        return KugouAuth(userid = userid, token = token, mid = mid, dfid = dfid, guid = guid)
    }

    private fun parseCompositeParam(raw: String?): Map<String, String> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, String>()
        value.split('&').forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0) {
                val k = part.substring(0, idx).trim()
                val v = part.substring(idx + 1).trim()
                if (k.isNotEmpty()) out[k] = v
            }
        }
        return out
    }

    private fun resolveDfid(auth: KugouAuth?): String {
        if (auth != null && auth.dfid.isNotBlank()) return auth.dfid
        val mid = auth?.mid.orEmpty()
        if (cachedDfid.isNotBlank() && cachedDfidMid == mid) return cachedDfid
        if (auth != null) {
            val reg = registerDeviceDfid(auth.mid, auth.guid, auth.userid, auth.token)
            if (!reg.isNullOrBlank()) {
                cachedDfid = reg
                cachedDfidMid = mid
                return reg
            }
        }
        return "-"
    }

    private fun registerDeviceDfid(mid: String, guid: String, userid: String, token: String): String? {
        return runCatching {
            val payload = JSONObject().apply {
                put("availableRamSize", 4983533568L)
                put("availableRomSize", 48114719L)
                put("availableSDSize", 48114717L)
                put("basebandVer", "")
                put("batteryLevel", 100)
                put("batteryStatus", 3)
                put("brand", "Redmi")
                put("buildSerial", "unknown")
                put("device", "marble")
                put("imei", guid)
                put("imsi", "")
                put("manufacturer", "Xiaomi")
                put("uuid", guid)
                put("accelerometer", false)
                put("accelerometerValue", "")
                put("gravity", false)
                put("gravityValue", "")
                put("gyroscope", false)
                put("gyroscopeValue", "")
                put("light", false)
                put("lightValue", "")
                put("magnetic", false)
                put("magneticValue", "")
                put("orientation", false)
                put("orientationValue", "")
                put("pressure", false)
                put("pressureValue", "")
                put("step_counter", false)
                put("step_counterValue", "")
                put("temperature", false)
                put("temperatureValue", "")
            }.toString()
            val (aesKey, aesCipherB64) = CryptoUtils.kugouPlaylistAesEncrypt(payload)
            val rsaPlain = JSONObject().apply {
                put("aes", aesKey)
                put("uid", userid.toLongOrNull() ?: 0L)
                put("token", token)
            }.toString()
            val p = CryptoUtils.kugouEncryptDevRsa(rsaPlain)
            val clientTime = (PlatformTime.currentTimeMillis() / 1000L).toString()
            val params = linkedMapOf(
                "dfid" to "-",
                "mid" to mid,
                "uuid" to "-",
                "appid" to LITE_APP_ID,
                "clientver" to LITE_VER,
                "clienttime" to clientTime,
                "part" to "1",
                "platid" to "1",
                "p" to p,
            )
            if (token.isNotBlank()) params["token"] = token
            if (userid.isNotBlank() && userid != "0") params["userid"] = userid
            params["signature"] = CryptoUtils.kugouSignAndroid(params, aesCipherB64)
            val query = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
            val respBytes = HttpClientFactory.postRaw(
                url = "https://userservice.kugou.com/risk/v3/r_register_dev?$query",
                rawBody = aesCipherB64,
                contentType = "text/plain; charset=utf-8",
                headers = gatewayHeaders("-", mid, clientTime),
                randomIp = true,
            )
            val decrypted = runCatching { CryptoUtils.kugouPlaylistAesDecrypt(respBytes, aesKey) }
                .getOrElse { (respBytes).decodeToString() }
            val obj = JSONObject(decrypted)
            if (obj.optInt("status") == 1) {
                obj.optJSONObject("data")?.str("dfid")?.takeIf { it.isNotBlank() && it != "-" }
            } else null
        }.getOrNull()
    }

    private fun gatewayHeaders(
        dfid: String,
        mid: String,
        clientTime: String,
        router: String = "",
    ): Map<String, String> = buildMap {
        put("User-Agent", ANDROID_LITE_UA)
        put("dfid", dfid)
        put("mid", mid)
        put("clienttime", clientTime)
        put("kg-rc", "1")
        put("kg-thash", "5d816a0")
        put("kg-rec", "1")
        put("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
        if (router.isNotBlank()) put("x-router", router)
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    private fun fetchCloudListTracks(
        listId: String,
        listType: Int,
        gcid: String,
        auth: KugouAuth,
    ): Pair<Playlist, List<Song>>? {
        val effectiveDfid = resolveDfid(auth)
        val bodyJson = JSONObject().apply {
            put("listid", listId.toLongOrNull() ?: listId)
            put("userid", auth.userid)
            put("type", listType)
            put("page", 1)
            put("pagesize", 300)
            put("area_code", 1)
            put("allplatform", 1)
            put("show_cover", 1)
            put("token", auth.token)
        }.toString()

        val configs = listOf(
            Triple(LITE_APP_ID, LITE_VER, CryptoUtils.KUGOU_LITE_SIGN),
            Triple(STD_APP_ID, STD_VER, CryptoUtils.KUGOU_ANDROID_SIGN),
        )
        for ((appId, clientVer, salt) in configs) {
            val result = runCatching {
                val clientTime = (PlatformTime.currentTimeMillis() / 1000L).toString()
                val params = linkedMapOf(
                    "dfid" to effectiveDfid,
                    "mid" to auth.mid,
                    "uuid" to "-",
                    "appid" to appId,
                    "clientver" to clientVer,
                    "clienttime" to clientTime,
                    "token" to auth.token,
                    "userid" to auth.userid,
                )
                params["signature"] = CryptoUtils.kugouSignAndroid(params, bodyJson, salt)
                val query = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
                val text = HttpClientFactory.postJson(
                    url = "https://gateway.kugou.com/v4/get_list_all_file_v3?$query",
                    jsonBody = bodyJson,
                    headers = gatewayHeaders(effectiveDfid, auth.mid, clientTime, router = "cloudlist.service.kugou.com"),
                    randomIp = true,
                )
                val root = JSONObject(text)
                if (root.optInt("status", 1) == 0 && root.optInt("error_code", 0) != 0) return@runCatching null
                val data = root.optJSONObject("data") ?: return@runCatching null
                val arr = data.optJSONArray("info") ?: data.optJSONArray("songs") ?: return@runCatching null
                val songs = parseCloudTrackArray(arr)
                val meta = if (gcid.isNotBlank()) fetchPublicListInfo(gcid, auth, effectiveDfid) else null
                val pl = Playlist(
                    id = "$CLOUD_ID_PREFIX$listId:$listType:$gcid",
                    name = meta?.name?.ifBlank { null } ?: if (listId == "2") "我喜欢" else "酷狗云歌单 $listId",
                    cover = meta?.cover.orEmpty().ifBlank { songs.firstOrNull()?.cover.orEmpty() },
                    trackCount = meta?.trackCount?.takeIf { it > 0 } ?: songs.size,
                    playCount = meta?.playCount ?: 0L,
                    creator = meta?.creator.orEmpty().ifBlank { "酷狗云歌单" },
                    description = meta?.description.orEmpty(),
                    source = source.id,
                    link = if (gcid.isNotBlank()) "https://www.kugou.com/yy/special/single/$gcid.html" else "",
                )
                pl to songs
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    private fun fetchPublicCollectionDetail(gcid: String, auth: KugouAuth?): Pair<Playlist, List<Song>>? {
        return runCatching {
            val mid = auth?.mid ?: CryptoUtils.kugouCalculateMid("gomusic-pub")
            val dfid = resolveDfid(auth)
            val clientTime = (PlatformTime.currentTimeMillis() / 1000L).toString()
            val params = linkedMapOf(
                "dfid" to dfid,
                "mid" to mid,
                "uuid" to "-",
                "appid" to LITE_APP_ID,
                "clientver" to LITE_VER,
                "clienttime" to clientTime,
                "area_code" to "1",
                "begin_idx" to "0",
                "plat" to "1",
                "type" to "1",
                "mode" to "1",
                "personal_switch" to "1",
                "pagesize" to "200",
                "global_collection_id" to gcid,
            )
            if (auth != null) {
                params["token"] = auth.token
                params["userid"] = auth.userid
            }
            params["signature"] = CryptoUtils.kugouSignAndroid(params)
            val query = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
            val text = HttpClientFactory.getString(
                "https://gateway.kugou.com/pubsongs/v2/get_other_list_file_nofilt?$query",
                headers = gatewayHeaders(dfid, mid, clientTime),
                randomIp = true,
            )
            val root = JSONObject(text)
            if (root.optInt("error_code", 0) != 0) return@runCatching null
            val data = root.optJSONObject("data") ?: return@runCatching null
            val arr = data.optJSONArray("songs") ?: data.optJSONArray("info") ?: return@runCatching null
            val listInfo = data.optJSONObject("list_info")
            val cover = listInfo?.str("pic").orEmpty().replace("{size}", "400").ensureHttps()
            val songs = parseCloudTrackArray(arr, fallbackCover = cover)
            val name = listInfo?.firstStr("name", "listname").orEmpty().ifBlank { "酷狗歌单" }
            val pl = Playlist(
                id = gcid,
                name = HttpClientFactory.stripHtmlTags(name),
                cover = cover.ifBlank { songs.firstOrNull()?.cover.orEmpty() },
                trackCount = listInfo?.optInt("count")?.takeIf { it > 0 } ?: data.optInt("count").takeIf { it > 0 } ?: songs.size,
                playCount = listInfo?.optLong("heat") ?: 0L,
                creator = listInfo?.firstStr("list_create_username", "nickname").orEmpty(),
                description = listInfo?.str("intro").orEmpty(),
                source = source.id,
                link = "https://m.kugou.com/share/zlist.html?global_collection_id=$gcid",
            )
            pl to songs
        }.getOrNull()
    }

    private fun fetchPublicListInfo(gcid: String, auth: KugouAuth?, dfid: String): Playlist? {
        return runCatching {
            val mid = auth?.mid ?: CryptoUtils.kugouCalculateMid("gomusic-pub")
            val clientTime = (PlatformTime.currentTimeMillis() / 1000L).toString()
            val bodyJson = JSONObject().apply {
                put("data", JSONArray().put(JSONObject().put("global_collection_id", gcid)))
                put("userid", auth?.userid?.toLongOrNull() ?: 0L)
                put("token", auth?.token.orEmpty())
            }.toString()
            val params = linkedMapOf(
                "dfid" to dfid,
                "mid" to mid,
                "uuid" to "-",
                "appid" to LITE_APP_ID,
                "clientver" to LITE_VER,
                "clienttime" to clientTime,
            )
            params["signature"] = CryptoUtils.kugouSignAndroid(params, bodyJson)
            val query = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
            val text = HttpClientFactory.postJson(
                url = "https://gateway.kugou.com/v3/get_list_info?$query",
                jsonBody = bodyJson,
                headers = gatewayHeaders(dfid, mid, clientTime, router = "pubsongs.kugou.com"),
                randomIp = true,
            )
            val info = JSONObject(text).optJSONArray("data")?.optJSONObject(0) ?: return@runCatching null
            Playlist(
                id = gcid,
                name = info.firstStr("name", "listname"),
                cover = info.firstStr("pic", "imgurl").replace("{size}", "400").ensureHttps(),
                trackCount = info.optInt("count"),
                playCount = info.optLong("heat"),
                creator = info.firstStr("list_create_username", "nickname"),
                description = info.str("intro"),
                source = source.id,
            )
        }.getOrNull()
    }

    internal fun parseKugouUserPlaylistsJson(raw: String, userid: String): List<Playlist> {
        val root = JSONObject(raw)
        if (root.optInt("status", 1) == 0 && root.optInt("error_code", 0) != 0) return emptyList()
        val arr = root.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            if (item.optInt("is_drop", 0) == 1) return@forEachObject
            val listId = item.optLong("listid").takeIf { it > 0L }?.toString()
                ?: item.str("listid").takeIf { it.isNotEmpty() && it != "0" }
                .orEmpty()
            val gcid = item.firstStr("global_collection_id", "list_create_gid")
            val specialId = item.optLong("specialid").takeIf { it > 0L }?.toString().orEmpty()
            val name = HttpClientFactory.stripHtmlTags(item.firstStr("name", "listname"))
            if (name.isEmpty()) return@forEachObject
            val count = item.optInt("count").takeIf { it > 0 } ?: item.optInt("songcount")
            val listType = item.optInt("type", 0)
            val isDefaultSystem = item.optInt("is_def", 0)
            // Skip empty internal buckets like default download/local placeholders if listId == 1/3 with 0 songs
            if (isDefaultSystem == 1 && count == 0 && listId != "2" && !name.contains("喜欢")) return@forEachObject

            val encodedId = when {
                listId.isNotEmpty() -> "$CLOUD_ID_PREFIX$listId:$listType:$gcid"
                gcid.isNotEmpty() -> gcid
                specialId.isNotEmpty() -> specialId
                else -> return@forEachObject
            }
            val cover = item.firstStr("pic", "imgurl").replace("{size}", "400").ensureHttps()
            val creator = item.firstStr("list_create_username", "nickname").ifBlank {
                if (item.optInt("is_mine", 1) == 1 || listId == "2") "我的酷狗歌单" else "收藏歌单"
            }
            out.add(
                Playlist(
                    id = encodedId,
                    name = name,
                    cover = cover,
                    trackCount = count,
                    playCount = item.optLong("heat").takeIf { it > 0L } ?: item.optLong("playcount"),
                    creator = creator,
                    description = item.str("intro"),
                    source = source.id,
                    link = if (gcid.isNotEmpty()) "https://m.kugou.com/share/zlist.html?global_collection_id=$gcid" else "",
                    extra = buildMap {
                        if (listId.isNotEmpty()) put("listid", listId)
                        if (gcid.isNotEmpty()) put("gcid", gcid)
                        if (userid.isNotEmpty()) put("userid", userid)
                    },
                )
            )
        }
        return out
            .distinctBy { it.id }
            .sortedByDescending { it.extra["listid"] == "2" || it.name == "我喜欢" }
    }

    internal fun parseCloudTrackArray(
        arr: JSONArray,
        fallbackAlbum: String = "",
        fallbackCover: String = "",
    ): List<Song> {
        val out = mutableListOf<Song>()
        arr.forEachObject { item ->
            var fileHash = item.firstStr("hash", "origin_hash", "FileHash")
            var hqHash = item.firstStr("320hash", "HQFileHash")
            var sqHash = item.firstStr("sqhash", "SQFileHash")
            var resHash = item.firstStr("high_hash", "ResFileHash")
            var fileSize = item.optLong("size").takeIf { it > 0L } ?: item.optLong("filesize")
            var hqSize = item.optLong("320filesize").takeIf { it > 0L } ?: item.optLong("HQFileSize")
            var sqSize = item.optLong("sqfilesize").takeIf { it > 0L } ?: item.optLong("SQFileSize")

            item.optJSONArray("relate_goods")?.forEachObject { rg ->
                val rh = rg.str("hash")
                if (rh.length != 32) return@forEachObject
                val level = rg.optInt("level")
                val br = rg.optInt("bitrate")
                val sz = rg.optLong("size")
                when {
                    level >= 6 || br >= 1500 -> if (resHash.isEmpty()) resHash = rh
                    level == 5 || br >= 700 -> {
                        if (sqHash.isEmpty()) sqHash = rh
                        if (sz > 0L) sqSize = sz
                    }
                    level == 4 || br >= 280 -> {
                        if (hqHash.isEmpty()) hqHash = rh
                        if (sz > 0L) hqSize = sz
                    }
                    else -> {
                        if (fileHash.isEmpty()) fileHash = rh
                        if (sz > 0L && fileSize <= 0L) fileSize = sz
                    }
                }
            }

            val bestHash = listOf(sqHash, hqHash, fileHash, resHash).firstOrNull { it.length == 32 } ?: return@forEachObject
            var songName = item.firstStr("songname", "SongName")
            var artist = item.firstStr("singername", "SingerName")
            if (artist.isEmpty()) {
                val singers = mutableListOf<String>()
                item.optJSONArray("singerinfo")?.forEachObject { s ->
                    val sn = s.str("name")
                    if (sn.isNotEmpty()) singers.add(sn)
                }
                if (singers.isNotEmpty()) artist = singers.joinToString("、")
            }
            val rawName = item.firstStr("name", "filename")
            if (songName.isEmpty() || artist.isEmpty()) {
                val parts = rawName.split(" - ", limit = 2)
                if (parts.size == 2) {
                    if (artist.isEmpty()) artist = parts[0].trim()
                    if (songName.isEmpty()) songName = parts[1].trim()
                } else if (songName.isEmpty()) {
                    songName = rawName.trim()
                }
            }
            if (songName.isEmpty()) return@forEachObject

            val durationSec = item.optInt("duration").takeIf { it > 0 }
                ?: (item.optLong("timelen") / 1000L).toInt().takeIf { it > 0 }
                ?: 0
            val albumObj = item.optJSONObject("albuminfo")
            val albumName = albumObj?.str("name").orEmpty()
                .ifEmpty { item.firstStr("album_name", "remark") }
                .ifEmpty { fallbackAlbum }
            val albumId = item.firstStr("album_id", "AlbumID").ifEmpty { albumObj?.str("id").orEmpty() }
            val cover = item.str("cover").ifBlank { item.optJSONObject("trans_param")?.str("union_cover").orEmpty() }
                .replace("{size}", "240").ensureHttps().ifBlank { fallbackCover }
            val (size, bitrate, ext) = when {
                sqHash.isNotEmpty() -> Triple(sqSize, 900, "flac")
                hqHash.isNotEmpty() -> Triple(hqSize, 320, "mp3")
                else -> Triple(fileSize, item.optInt("bitrate").takeIf { it > 0 } ?: 128, "mp3")
            }
            val priv = item.optInt("privilege").takeIf { it > 0 } ?: item.optInt("Privilege")
            val audioId = item.firstStr("audio_id", "Audioid")
            val mixSongId = item.firstStr("mixsongid", "add_mixsongid")
            out.add(
                Song(
                    id = bestHash,
                    name = HttpClientFactory.stripHtmlTags(songName),
                    artist = HttpClientFactory.stripHtmlTags(artist),
                    album = HttpClientFactory.stripHtmlTags(albumName),
                    albumId = albumId,
                    duration = durationSec,
                    size = size,
                    bitrate = bitrate,
                    source = source.id,
                    ext = ext,
                    cover = cover,
                    link = "https://www.kugou.com/song/#hash=$bestHash",
                    extra = buildMap {
                        put("hash", bestHash)
                        if (fileHash.isNotEmpty()) put("file_hash", fileHash)
                        if (hqHash.isNotEmpty()) put("hq_hash", hqHash)
                        if (sqHash.isNotEmpty()) put("sq_hash", sqHash)
                        if (resHash.isNotEmpty()) put("res_hash", resHash)
                        if (audioId.isNotEmpty()) put("audio_id", audioId)
                        if (mixSongId.isNotEmpty()) put("album_audio_id", mixSongId)
                        if (albumId.isNotEmpty()) put("album_id", albumId)
                        put("privilege", priv.toString())
                    },
                    isVip = priv == 10 || priv == 8,
                )
            )
        }
        return out
    }

    override fun getAlbumDetail(albumId: String): Pair<Playlist, List<Song>>? {
        val infoUrl = "http://mobilecdn.kugou.com/api/v3/album/info?albumid=$albumId&version=9108&area_code=1"
        val infoData = JSONObject(HttpClientFactory.getString(infoUrl, headers = mobileHeaders(), randomIp = true)).optJSONObject("data") ?: return null
        val songUrl = "http://mobilecdn.kugou.com/api/v3/album/song?albumid=$albumId&page=1&pagesize=200&version=9108&area_code=1"
        val arr = JSONObject(HttpClientFactory.getString(songUrl, headers = mobileHeaders(), randomIp = true))
            .optJSONObject("data")?.optJSONArray("info") ?: return null
        val albumCover = infoData.str("imgurl").replace("{size}", "400").ensureHttps()
        val albumName = infoData.str("albumname")
        val songs = parseMobileTrackArray(arr, fallbackAlbum = albumName, fallbackCover = albumCover)
        val album = Playlist(
            id = albumId,
            name = albumName,
            cover = albumCover,
            trackCount = infoData.optInt("songcount").takeIf { it > 0 } ?: songs.size,
            playCount = infoData.optLong("play_count"),
            creator = infoData.str("singername"),
            description = infoData.str("intro"),
            source = source.id,
            link = "https://www.kugou.com/album/$albumId.html",
            isAlbum = true,
        )
        return album to songs
    }

    override fun getTopLists(): List<TopList> {
        val url = "http://mobilecdn.kugou.com/api/v3/rank/list?version=9108&plat=0&showtype=2&parentid=0&apiver=2&area_code=1&withsong=1&with_res_tag=0&page=1&pagesize=100"
        val arr = JSONObject(HttpClientFactory.getString(url, headers = mobileHeaders(), randomIp = true))
            .optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val out = mutableListOf<TopList>()
        arr.forEachObject { item ->
            val rankId = item.optInt("rankid")
            val name = item.str("rankname")
            if (rankId <= 0 || name.isEmpty()) return@forEachObject
            val cover = item.firstStr("imgurl", "img_9", "album_img_9", "img_cover").replace("{size}", "400").ensureHttps()
            val group = when (item.optInt("classify")) {
                1 -> "热门榜"
                2 -> "地区榜"
                3 -> "特色榜"
                4 -> "全球榜"
                5 -> "曲风榜"
                else -> "其他"
            }
            out.add(
                TopList(
                    id = rankId.toString(),
                    name = name,
                    cover = cover,
                    description = item.str("intro").replace(Regex("\\s+"), " "),
                    updateFrequency = item.str("update_frequency"),
                    trackCount = item.optJSONObject("extra")?.optJSONObject("resp")?.optInt("all_total") ?: 0,
                    playCount = item.optLong("play_times"),
                    source = source.id,
                    link = "https://www.kugou.com/yy/rank/home/1-$rankId.html",
                    group = group,
                )
            )
        }
        return out
    }

    override fun getTopListSongs(topListId: String, limit: Int): List<Song> {
        val pageSize = limit.coerceIn(1, 200)
        val url = "http://mobilecdn.kugou.com/api/v3/rank/song?version=9108&ranktype=1&plat=0&pagesize=$pageSize&area_code=1&page=1&rankid=$topListId&with_res_tag=0"
        val arr = JSONObject(HttpClientFactory.getString(url, headers = mobileHeaders(), randomIp = true))
            .optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        return parseMobileTrackArray(arr).mapIndexed { idx, s ->
            s.copy(extra = s.extra + ("rank" to (idx + 1).toString()))
        }
    }

    override fun getPlaylistCategories(): List<PlaylistCategory> {
        val url = "http://mobilecdn.kugou.com/api/v3/tag/list?pid=0&apiver=2&plat=0"
        val arr = runCatching {
            JSONObject(HttpClientFactory.getString(url, headers = mobileHeaders(), randomIp = true))
                .optJSONObject("data")?.optJSONArray("info")
        }.getOrNull()
        val out = mutableListOf(PlaylistCategory(id = "0", name = "全部", group = "全部", source = source.id, hot = true))
        arr?.forEachObject { group ->
            val groupName = group.str("name")
            group.optJSONArray("children")?.forEachObject { child ->
                val cid = child.optInt("id")
                val name = child.str("name")
                if (cid > 0 && name.isNotEmpty()) {
                    out.add(PlaylistCategory(id = cid.toString(), name = name, group = groupName, source = source.id))
                }
            }
        }
        return out
    }

    override fun getCategoryPlaylists(categoryId: String, page: Int, limit: Int): List<Playlist> {
        val cid = categoryId.trim().ifEmpty { "0" }
        val url = "http://mobilecdn.kugou.com/api/v3/tag/specialList?plat=0&page=${page.coerceAtLeast(1)}&tagid=$cid&pagesize=${limit.coerceIn(1, 30)}&ugc=1&id=$cid&sort=3"
        val arr = JSONObject(HttpClientFactory.getString(url, headers = mobileHeaders(), randomIp = true))
            .optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val id = item.optLong("specialid").takeIf { it > 0 }?.toString() ?: return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = item.str("specialname"),
                    cover = item.str("imgurl").replace("{size}", "400").ensureHttps(),
                    trackCount = item.optInt("songcount"),
                    playCount = item.optLong("playcount"),
                    creator = item.str("nickname"),
                    description = item.str("intro"),
                    source = source.id,
                    link = "https://www.kugou.com/yy/special/single/$id.html",
                )
            )
        }
        return out
    }

    // --- Kugou QR Login ---
    private var qrDeviceCookies: MutableMap<String, String> = linkedMapOf()

    override fun createQrLogin(): QRLoginSession? {
        val guid = PlatformText.randomUuid()
        val mid = CryptoUtils.kugouCalculateMid(guid)
        qrDeviceCookies = linkedMapOf(
            "KUGOU_API_GUID" to guid,
            "KUGOU_API_MID" to mid,
            "KUGOU_API_MAC" to guid.replace("-", "").take(12),
            "KUGOU_API_DEV" to guid.replace("-", "").take(16),
        )
        val params = linkedMapOf(
            "dfid" to "-",
            "mid" to mid,
            "uuid" to "-",
            "appid" to "1001",
            "clientver" to LITE_VER,
            "clienttime" to (PlatformTime.currentTimeMillis() / 1000L).toString(),
            "type" to "1",
            "plat" to "4",
            "qrcode_txt" to "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=$LITE_APP_ID&",
            "srcappid" to "2919",
        )
        params["signature"] = CryptoUtils.kugouSignWeb(params)
        val query = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
        val text = HttpClientFactory.getString(
            "https://login-user.kugou.com/v2/qrcode?$query",
            headers = mapOf("User-Agent" to ANDROID_LITE_UA, "dfid" to "-", "mid" to mid),
            randomIp = true,
        )
        val dataObj = JSONObject(text).optJSONObject("data")
        val qrKey = dataObj?.str("qrcode").orEmpty()
        if (qrKey.isEmpty()) return null
        val qrImgB64 = dataObj?.str("qrcode_img").orEmpty()
            .substringAfter("base64,", "")
            .trim()
        return QRLoginSession(
            source = source.id,
            key = qrKey,
            qrContentUrl = "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=$LITE_APP_ID&qrcode=${HttpClientFactory.urlEncode(qrKey)}",
            imageDataBase64 = qrImgB64,
            expiresAtSec = PlatformTime.currentTimeMillis() / 1000L + 300L,
        )
    }

    override fun checkQrLogin(key: String): QRLoginResult? {
        val mid = qrDeviceCookies["KUGOU_API_MID"] ?: CryptoUtils.kugouCalculateMid(PlatformText.randomUuid())
        val dev = qrDeviceCookies["KUGOU_API_DEV"].orEmpty()
        val clientTime = (PlatformTime.currentTimeMillis() / 1000L).toString()
        val params = linkedMapOf(
            "dfid" to "-",
            "mid" to mid,
            "uuid" to "-",
            "appid" to LITE_APP_ID,
            "clientver" to LITE_VER,
            "clienttime" to clientTime,
            "plat" to "4",
            "srcappid" to "2919",
            "qrcode" to key.trim(),
        )
        if (dev.isNotBlank()) params["dev"] = dev
        params["signature"] = CryptoUtils.kugouSignWeb(params)
        val query = params.entries.joinToString("&") { "${it.key}=${HttpClientFactory.urlEncode(it.value)}" }
        val text = HttpClientFactory.getString(
            "https://login-user.kugou.com/v2/get_userinfo_qrcode?$query",
            headers = mapOf("User-Agent" to ANDROID_LITE_UA, "dfid" to "-", "mid" to mid),
            randomIp = true,
        )
        val obj = JSONObject(text)
        val data = obj.optJSONObject("data") ?: JSONObject()
        val st = data.optInt("status", -1)
        val status = when (st) {
            0 -> QRLoginStatus.EXPIRED
            1 -> QRLoginStatus.WAITING
            2 -> QRLoginStatus.SCANNED
            4 -> QRLoginStatus.SUCCESS
            else -> QRLoginStatus.FAILED
        }
        var finalCookie = ""
        if (status == QRLoginStatus.SUCCESS) {
            val token = data.str("token")
            val userId = data.str("userid")
            if (token.isNotEmpty() && userId.isNotEmpty() && userId != "0") {
                qrDeviceCookies["token"] = token
                qrDeviceCookies["userid"] = userId
                val guid = qrDeviceCookies["KUGOU_API_GUID"].orEmpty().ifBlank { PlatformText.randomUuid() }
                val dfid = registerDeviceDfid(mid, guid, userId, token)
                if (!dfid.isNullOrBlank()) {
                    qrDeviceCookies["dfid"] = dfid
                }
                finalCookie = HttpClientFactory.joinCookieMap(qrDeviceCookies)
                updateCookie(finalCookie)
            }
        }
        return QRLoginResult(source.id, key, status, status.label, finalCookie)
    }

    private fun parseMobileTrackArray(
        arr: JSONArray,
        fallbackAlbum: String = "",
        fallbackCover: String = "",
    ): List<Song> {
        val out = mutableListOf<Song>()
        arr.forEachObject { item ->
            val h = item.firstStr("hash", "sqhash", "320hash", "SQFileHash", "HQFileHash", "FileHash")
            if (h.length != 32) return@forEachObject
            var name = item.firstStr("songname", "SongName")
            var artist = item.firstStr("singername", "SingerName")
            if (name.isEmpty() || artist.isEmpty()) {
                val fn = item.str("filename")
                val parts = fn.split(" - ", limit = 2)
                if (parts.size == 2) {
                    if (artist.isEmpty()) artist = parts[0].trim()
                    if (name.isEmpty()) name = parts[1].trim()
                } else if (name.isEmpty()) {
                    name = fn.trim()
                }
            }
            val duration = item.optInt("duration")
            val sqHash = item.firstStr("sqhash", "SQFileHash")
            val hqHash = item.firstStr("320hash", "HQFileHash")
            val fileHash = item.firstStr("hash", "origin_hash", "FileHash")
            val sqSize = item.optLong("sqfilesize").takeIf { it > 0 } ?: item.optLong("SQFileSize")
            val hqSize = item.optLong("320filesize").takeIf { it > 0 } ?: item.optLong("HQFileSize")
            val size = sqSize.takeIf { it > 0 } ?: hqSize.takeIf { it > 0 } ?: item.optLong("filesize")
            val cover = item.optJSONObject("trans_param")?.str("union_cover").orEmpty()
                .replace("{size}", "240").ensureHttps().ifBlank { fallbackCover }
            out.add(
                Song(
                    id = h,
                    name = name,
                    artist = artist,
                    album = item.firstStr("album_name", "remark").ifEmpty { fallbackAlbum },
                    albumId = item.firstStr("album_id", "AlbumID"),
                    duration = duration,
                    size = size,
                    bitrate = if (sqSize > 0) 900 else if (hqSize > 0) 320 else 128,
                    source = source.id,
                    ext = if (sqSize > 0) "flac" else "mp3",
                    cover = cover,
                    link = "https://www.kugou.com/song/#hash=$h",
                    extra = buildMap {
                        put("hash", h)
                        if (sqHash.isNotEmpty()) put("sq_hash", sqHash)
                        if (hqHash.isNotEmpty()) put("hq_hash", hqHash)
                        if (fileHash.isNotEmpty()) put("file_hash", fileHash)
                        val audioId = item.firstStr("audio_id", "Audioid")
                        if (audioId.isNotEmpty()) put("audio_id", audioId)
                    },
                    isVip = item.optInt("privilege") == 10 || item.optInt("Privilege") == 10,
                )
            )
        }
        return out
    }

    companion object {
        private const val CLOUD_ID_PREFIX = "cloud:"
        private const val LITE_APP_ID = "3116"
        private const val LITE_VER = "11440"
        private const val STD_APP_ID = "1005"
        private const val STD_VER = "20489"
        private const val ANDROID_LITE_UA = "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"
    }
}
