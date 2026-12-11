package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.QRLoginResult
import com.gomusicdl.shared.model.QRLoginSession
import com.gomusicdl.shared.model.QRLoginStatus
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.platform.PlatformText
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.concurrent.Volatile

class BilibiliProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.BILIBILI

    @Volatile
    private var cookie: String = initialCookie.trim().ifEmpty { DEFAULT_COOKIE }

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim().ifEmpty { DEFAULT_COOKIE }
    }

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to HttpClientFactory.UA_CHROME,
        "Referer" to "https://www.bilibili.com/",
        "Cookie" to cookie,
    )

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=$q&page=${page.coerceAtLeast(1)}&page_size=${limit.coerceIn(1, 20)}"
        val arr = JSONObject(HttpClientFactory.getString(url, headers = headers()))
            .optJSONObject("data")?.optJSONArray("result") ?: return emptyList()
        val songs = mutableListOf<Song>()
        arr.forEachObject { item ->
            val bvid = item.str("bvid")
            if (bvid.isEmpty()) return@forEachObject
            val title = HttpClientFactory.stripHtmlTags(item.str("title"))
            val author = item.str("author")
            val cover = item.str("pic").ensureHttps()
            val duration = parseBiliDuration(item.str("duration"))
            songs.add(
                Song(
                    id = bvid,
                    name = title,
                    artist = author,
                    album = bvid,
                    duration = duration,
                    bitrate = 192,
                    source = source.id,
                    ext = "m4a",
                    cover = cover,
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

        val hasSess = cookie.contains("SESSDATA=") && !cookie.contains("SESSDATA=your_sessdata")
        val fnval = if (hasSess) 4048 else 80
        val playUrl = "https://api.bilibili.com/x/player/playurl?fnval=$fnval&qn=127&bvid=$bvid&cid=$cid"
        val data = JSONObject(HttpClientFactory.getString(playUrl, headers = headers()))
            .optJSONObject("data") ?: return null
        val dash = data.optJSONObject("dash")
        val candidates = mutableListOf<Triple<Int, String, String>>() // (bitrateKbps, ext, url)
        if (dash != null) {
            val flacAudio = dash.optJSONObject("flac")?.optJSONObject("audio")
            val flacUrl = flacAudio?.firstStr("baseUrl", "base_url").orEmpty()
            if (flacUrl.isNotEmpty()) candidates.add(Triple(1500, "flac", flacUrl))

            dash.optJSONObject("dolby")?.optJSONArray("audio")?.forEachObject { a ->
                val u = a.firstStr("baseUrl", "base_url")
                if (u.isNotEmpty()) candidates.add(Triple(640, "m4a", u))
            }
            dash.optJSONArray("audio")?.forEachObject { a ->
                val u = a.firstStr("baseUrl", "base_url")
                if (u.isEmpty()) return@forEachObject
                val id = a.optInt("id")
                val br = when (id) {
                    30280 -> 192
                    30232 -> 132
                    30216 -> 64
                    else -> (a.optInt("bandwidth") / 1000).coerceAtLeast(64)
                }
                candidates.add(Triple(br, "m4a", u))
            }
        }
        val picked = when (quality) {
            AudioQuality.LOW -> candidates.minByOrNull { it.first }
            AudioQuality.STANDARD -> candidates.filter { it.first <= 140 }.maxByOrNull { it.first } ?: candidates.minByOrNull { it.first }
            else -> candidates.maxByOrNull { it.first }
        }
        if (picked != null) {
            return ResolvedStream(
                url = picked.third,
                ext = picked.second,
                bitrate = picked.first,
                headers = mapOf("Referer" to "https://www.bilibili.com/", "User-Agent" to HttpClientFactory.UA_CHROME),
            )
        }
        val durl = data.optJSONArray("durl")?.optJSONObject(0)?.str("url").orEmpty()
        if (durl.isNotEmpty()) {
            return ResolvedStream(
                url = durl,
                ext = "mp4",
                bitrate = 128,
                headers = mapOf("Referer" to "https://www.bilibili.com/", "User-Agent" to HttpClientFactory.UA_CHROME),
            )
        }
        return null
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
        // Supports multi-P video or UGC season via BVID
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

    private fun fetchViewData(bvid: String): JSONObject? {
        return try {
            val text = HttpClientFactory.getString("https://api.bilibili.com/x/web-interface/view?bvid=$bvid", headers = headers())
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
        private const val DEFAULT_COOKIE = "buvid3=2E109C72-251F-3827-FA8E-921FA0D7EC5291319infoc;"
    }
}
