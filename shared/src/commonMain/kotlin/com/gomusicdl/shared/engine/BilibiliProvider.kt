package com.gomusicdl.shared.engine

import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.QRLoginResult
import com.gomusicdl.shared.model.QRLoginSession
import com.gomusicdl.shared.model.QRLoginStatus
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.concurrent.Volatile

class BilibiliProvider(initialCookie: String = "") : MusicProvider {

    override val source: MusicSource = MusicSource.BILIBILI

    @Volatile
    private var userCookie: String = initialCookie.trim()

    @Volatile
    private var dynamicGuestCookie: String = ""

    override fun updateCookie(cookie: String) {
        this.userCookie = cookie.trim()
    }

    private fun hasSessData(): Boolean =
        userCookie.contains("SESSDATA=") && !userCookie.contains("SESSDATA=your_sessdata")

    private fun guestSearchCookie(): String {
        if (dynamicGuestCookie.isNotBlank()) return dynamicGuestCookie
        val fresh = runCatching {
            val raw = HttpClientFactory.getString(
                "https://api.bilibili.com/x/frontend/finger/spi",
                headers = mapOf(
                    "User-Agent" to HttpClientFactory.UA_CHROME,
                    "Referer" to "https://www.bilibili.com/",
                ),
            )
            val data = JSONObject(raw).optJSONObject("data")
            val b3 = data?.str("b_3").orEmpty()
            val b4 = data?.str("b_4").orEmpty()
            when {
                b3.isNotEmpty() && b4.isNotEmpty() -> "buvid3=$b3; buvid4=$b4;"
                b3.isNotEmpty() -> "buvid3=$b3;"
                else -> ""
            }
        }.getOrDefault("")
        if (fresh.isNotBlank()) {
            dynamicGuestCookie = fresh
            return fresh
        }
        return FALLBACK_SEARCH_COOKIE
    }

    private fun searchHeaders(): Map<String, String> = mapOf(
        "User-Agent" to HttpClientFactory.UA_CHROME,
        "Referer" to "https://www.bilibili.com/",
        "Cookie" to userCookie.ifBlank { guestSearchCookie() },
    )

    private fun playHeaders(includeCookie: Boolean): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_CHROME)
        put("Referer", "https://www.bilibili.com/")
        if (includeCookie && userCookie.isNotBlank()) {
            put("Cookie", userCookie)
        }
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=$q&page=${page.coerceAtLeast(1)}&page_size=${limit.coerceIn(1, 20)}"
        val text = try {
            HttpClientFactory.getString(url, headers = searchHeaders())
        } catch (_: Exception) {
            dynamicGuestCookie = ""
            HttpClientFactory.getString(url, headers = searchHeaders())
        }
        val arr = JSONObject(text)
            .optJSONObject("data")?.optJSONArray("result") ?: return emptyList()
        val songs = mutableListOf<Song>()
        arr.forEachObject { item ->
            val bvid = item.str("bvid")
            if (bvid.isEmpty()) return@forEachObject
            val title = HttpClientFactory.stripHtmlTags(item.str("title"))
            val author = item.str("author")
            val pic = item.str("pic").ensureHttps()
            val durSec = parseBiliDuration(item.str("duration"))
            songs.add(
                Song(
                    id = bvid,
                    name = title,
                    artist = author,
                    album = bvid,
                    duration = durSec,
                    source = source.id,
                    ext = "m4a",
                    cover = pic,
                    link = "https://www.bilibili.com/video/$bvid",
                    extra = mapOf("bvid" to bvid),
                )
            )
        }
        return songs
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val bvid = song.extra["bvid"]?.ifBlank { null } ?: song.id.substringBefore('|')
        if (bvid.isBlank()) return null
        var cid = song.extra["cid"]?.ifBlank { null }
            ?: song.id.substringAfter('|', "").ifBlank { null }
        if (cid.isNullOrBlank()) {
            cid = fetchFirstCid(bvid) ?: return null
        }

        val hasSess = hasSessData()
        val data = fetchPlayUrlData(bvid, cid, useLoginCookie = hasSess)
            ?: (if (hasSess) fetchPlayUrlData(bvid, cid, useLoginCookie = false) else null)
            ?: return null
        val dash = data.optJSONObject("dash")
        val candidates = mutableListOf<Triple<Int, String, List<String>>>()
        if (dash != null) {
            dash.optJSONObject("flac")?.optJSONObject("audio")?.let { flacAudio ->
                val urls = extractCandidateUrls(flacAudio)
                if (urls.isNotEmpty()) candidates.add(Triple(1500, "flac", urls))
            }
            dash.optJSONObject("dolby")?.optJSONArray("audio")?.forEachObject { a ->
                val urls = extractCandidateUrls(a)
                if (urls.isNotEmpty()) candidates.add(Triple(640, "m4a", urls))
            }
            dash.optJSONArray("audio")?.forEachObject { a ->
                val urls = extractCandidateUrls(a)
                if (urls.isEmpty()) return@forEachObject
                val id = a.optInt("id")
                val br = when (id) {
                    30280 -> 192
                    30232 -> 132
                    30216 -> 64
                    else -> (a.optInt("bandwidth") / 1000).coerceAtLeast(64)
                }
                candidates.add(Triple(br, "m4a", urls))
            }
        }
        val picked = when (quality) {
            AudioQuality.LOW -> candidates.minByOrNull { it.first }
            AudioQuality.STANDARD -> candidates.filter { it.first <= 140 }.maxByOrNull { it.first } ?: candidates.minByOrNull { it.first }
            else -> candidates.maxByOrNull { it.first }
        }
        if (picked != null) {
            return ResolvedStream(
                url = picked.third.first(),
                ext = picked.second,
                bitrate = picked.first,
                headers = mapOf("Referer" to "https://www.bilibili.com/", "User-Agent" to HttpClientFactory.UA_CHROME),
                backupUrls = picked.third.drop(1),
            )
        }
        val durlObj = data.optJSONArray("durl")?.optJSONObject(0)
        val durlList = durlObj?.let { extractDurlUrls(it) }.orEmpty()
        if (durlList.isNotEmpty()) {
            return ResolvedStream(
                url = durlList.first(),
                ext = "mp4",
                bitrate = 128,
                headers = mapOf("Referer" to "https://www.bilibili.com/", "User-Agent" to HttpClientFactory.UA_CHROME),
                backupUrls = durlList.drop(1),
            )
        }
        return null
    }

    internal fun extractCandidateUrls(obj: JSONObject): List<String> = buildList {
        val base = obj.firstStr("baseUrl", "base_url")
        if (base.startsWith("http")) add(base)
        for (key in listOf("backupUrl", "backup_url")) {
            val arr = obj.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val u = arr.optString(i).trim()
                if (u.startsWith("http") && u !in this) add(u)
            }
        }
    }

    private fun extractDurlUrls(obj: JSONObject): List<String> = buildList {
        val primary = obj.str("url")
        if (primary.startsWith("http")) add(primary)
        val backups = obj.optJSONArray("backup_url")
        if (backups != null) {
            for (i in 0 until backups.length()) {
                val u = backups.optString(i).trim()
                if (u.startsWith("http") && u !in this) add(u)
            }
        }
    }

    override fun getSongById(songId: String): Song? {
        val bvid = songId.substringBefore('|')
        val data = fetchViewData(bvid) ?: return null
        val pages = data.optJSONArray("pages")
        val page0 = pages?.optJSONObject(0)
        val cid = page0?.optLong("cid")?.toString().orEmpty()
        val title = data.str("title")
        val owner = data.optJSONObject("owner")?.str("name").orEmpty()
        return Song(
            id = if (cid.isNotEmpty()) "$bvid|$cid" else bvid,
            name = title,
            artist = owner,
            album = bvid,
            duration = page0?.optInt("duration") ?: data.optInt("duration"),
            source = source.id,
            ext = "m4a",
            cover = data.str("pic").ensureHttps(),
            link = "https://www.bilibili.com/video/$bvid",
            extra = mapOf("bvid" to bvid, "cid" to cid),
        )
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val bvid = playlistId.substringBefore('?').substringBefore('|')
        val data = fetchViewData(bvid) ?: return null
        val owner = data.optJSONObject("owner")?.str("name").orEmpty()
        val rootTitle = data.str("title")
        val rootCover = data.str("pic").ensureHttps()
        val songs = mutableListOf<Song>()

        val ugcSeason = data.optJSONObject("ugc_season")
        if (ugcSeason != null) {
            val seasonTitle = ugcSeason.str("title").ifEmpty { rootTitle }
            val seasonCover = ugcSeason.str("cover").ensureHttps().ifEmpty { rootCover }
            ugcSeason.optJSONArray("sections")?.forEachObject { sec ->
                sec.optJSONArray("episodes")?.forEachObject { ep ->
                    val epBvid = ep.str("bvid").ifEmpty { bvid }
                    val epCid = ep.optLong("cid").toString()
                    val epTitle = ep.firstStr("title").ifEmpty { ep.optJSONObject("arc")?.str("title").orEmpty() }
                    val epCover = ep.str("cover").ifEmpty { ep.optJSONObject("arc")?.str("pic").orEmpty() }.ensureHttps().ifEmpty { seasonCover }
                    val dur = ep.optInt("duration").takeIf { it > 0 } ?: ep.optJSONObject("arc")?.optInt("duration") ?: 0
                    songs.add(
                        Song(
                            id = "$epBvid|$epCid",
                            name = epTitle,
                            artist = owner,
                            album = seasonTitle,
                            duration = dur,
                            source = source.id,
                            ext = "m4a",
                            cover = epCover,
                            link = "https://www.bilibili.com/video/$epBvid",
                            extra = mapOf("bvid" to epBvid, "cid" to epCid),
                        )
                    )
                }
            }
            if (songs.isNotEmpty()) {
                return Playlist(
                    id = bvid,
                    name = seasonTitle,
                    cover = seasonCover,
                    trackCount = songs.size,
                    creator = owner,
                    description = ugcSeason.str("intro"),
                    source = source.id,
                    link = "https://www.bilibili.com/video/$bvid",
                ) to songs
            }
        }

        val pages = data.optJSONArray("pages")
        pages?.forEachObject { p ->
            val cid = p.optLong("cid").toString()
            val part = p.str("part")
            val display = if (part.isNotEmpty() && part != rootTitle) "$rootTitle - $part" else rootTitle
            songs.add(
                Song(
                    id = "$bvid|$cid",
                    name = display,
                    artist = owner,
                    album = bvid,
                    duration = p.optInt("duration"),
                    source = source.id,
                    ext = "m4a",
                    cover = rootCover,
                    link = "https://www.bilibili.com/video/$bvid",
                    extra = mapOf("bvid" to bvid, "cid" to cid),
                )
            )
        }
        if (songs.isEmpty()) return null
        return Playlist(
            id = bvid,
            name = rootTitle,
            cover = rootCover,
            trackCount = songs.size,
            creator = owner,
            source = source.id,
            link = "https://www.bilibili.com/video/$bvid",
        ) to songs
    }

    override fun createQrLogin(): QRLoginSession? {
        val text = HttpClientFactory.getString(
            "https://passport.bilibili.com/x/passport-login/web/qrcode/generate",
            headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME, "Referer" to "https://www.bilibili.com/"),
            randomIp = true,
        )
        val data = JSONObject(text).optJSONObject("data") ?: return null
        val key = data.str("qrcode_key")
        val url = data.str("url")
        if (key.isEmpty() || url.isEmpty()) return null
        return QRLoginSession(
            source = source.id,
            key = key,
            qrContentUrl = url,
            expiresAtSec = PlatformTime.currentTimeMillis() / 1000L + 180L,
        )
    }

    override fun checkQrLogin(key: String): QRLoginResult? {
        val resp = HttpClientFactory.getResponse(
            "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=${HttpClientFactory.urlEncode(key.trim())}",
            headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME, "Referer" to "https://www.bilibili.com/"),
        )
        val bodyStr = resp.bodyString()
        val data = JSONObject(bodyStr).optJSONObject("data") ?: JSONObject()
        val code = data.optInt("code", -1)
        val status = when (code) {
            0 -> QRLoginStatus.SUCCESS
            86038 -> QRLoginStatus.EXPIRED
            86090 -> QRLoginStatus.SCANNED
            86101 -> QRLoginStatus.WAITING
            else -> QRLoginStatus.FAILED
        }
        var rawCookie = ""
        if (status == QRLoginStatus.SUCCESS) {
            val cookies = HttpClientFactory.parseSetCookieHeaders(resp.headers("Set-Cookie"))
            rawCookie = HttpClientFactory.joinCookieMap(cookies)
            if (rawCookie.isNotBlank()) updateCookie(rawCookie)
        }
        return QRLoginResult(source.id, key, status, data.str("message").ifBlank { status.label }, rawCookie)
    }

    private fun fetchPlayUrlData(bvid: String, cid: String, useLoginCookie: Boolean): JSONObject? {
        return try {
            val fnval = if (useLoginCookie) 4048 else 80
            val playUrl = "https://api.bilibili.com/x/player/playurl?fnval=$fnval&qn=127&fourk=1&bvid=$bvid&cid=$cid"
            JSONObject(HttpClientFactory.getString(playUrl, headers = playHeaders(includeCookie = useLoginCookie)))
                .optJSONObject("data")
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchViewData(bvid: String): JSONObject? {
        return try {
            val text = HttpClientFactory.getString(
                "https://api.bilibili.com/x/web-interface/view?bvid=$bvid",
                headers = playHeaders(includeCookie = hasSessData()),
            )
            JSONObject(text).optJSONObject("data")
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchFirstCid(bvid: String): String? {
        val data = fetchViewData(bvid) ?: return null
        val cid = data.optJSONArray("pages")?.optJSONObject(0)?.optLong("cid") ?: data.optLong("cid")
        return cid.takeIf { it > 0 }?.toString()
    }

    private fun parseBiliDuration(raw: String): Int {
        val parts = raw.split(":")
        return when (parts.size) {
            2 -> (parts[0].toIntOrNull() ?: 0) * 60 + (parts[1].toIntOrNull() ?: 0)
            3 -> (parts[0].toIntOrNull() ?: 0) * 3600 + (parts[1].toIntOrNull() ?: 0) * 60 + (parts[2].toIntOrNull() ?: 0)
            else -> raw.toIntOrNull() ?: 0
        }
    }

    companion object {
        private const val FALLBACK_SEARCH_COOKIE = "buvid3=2E109C72-251F-3827-FA8E-921FA0D7EC5291319infoc;"
    }
}
