package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.platform.PlatformText
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.concurrent.Volatile

class MiguProvider(initialCookie: String = "") : MusicProvider {
    override val source: MusicSource = MusicSource.MIGU

    @Volatile
    private var cookie: String = initialCookie.trim()

    override fun updateCookie(cookie: String) {
        this.cookie = cookie.trim()
    }

    private fun headers(): Map<String, String> = buildMap {
        put("User-Agent", HttpClientFactory.UA_MOBILE_IPHONE)
        put("Referer", "http://music.migu.cn/")
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    override fun searchSongs(keyword: String, limit: Int, page: Int): List<Song> {
        val q = HttpClientFactory.urlEncode(keyword)
        val sw = HttpClientFactory.urlEncode("""{"song":1,"album":0,"singer":0,"tagSong":0,"mvSong":0,"songlist":0,"bestShow":1}""")
        val url = "http://pd.musicapp.migu.cn/MIGUM2.0/v1.0/content/search_all.do?ua=Android_migu&version=5.0.1&text=$q&pageNo=${page.coerceAtLeast(1)}&pageSize=${limit.coerceIn(1, 30)}&searchSwitch=$sw"
        val arr = JSONObject(HttpClientFactory.getString(url, headers = headers()))
            .optJSONObject("songResultData")?.optJSONArray("result") ?: return emptyList()
        val songs = mutableListOf<Song>()
        arr.forEachObject { item ->
            convertSongItem(item)?.let { songs.add(it) }
        }
        return songs
    }

    override fun searchPlaylists(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = HttpClientFactory.urlEncode(keyword)
        val sw = HttpClientFactory.urlEncode("""{"song":0,"album":0,"singer":0,"tagSong":0,"mvSong":0,"songlist":1,"bestShow":1}""")
        val url = "http://pd.musicapp.migu.cn/MIGUM2.0/v1.0/content/search_all.do?ua=Android_migu&version=5.0.1&text=$q&pageNo=${page.coerceAtLeast(1)}&pageSize=${limit.coerceIn(1, 20)}&searchSwitch=$sw"
        val arr = JSONObject(HttpClientFactory.getString(url, headers = headers()))
            .optJSONObject("songListResultData")?.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val id = item.str("id")
            if (id.isEmpty()) return@forEachObject
            out.add(
                Playlist(
                    id = id,
                    name = item.str("name"),
                    cover = item.str("musicListPicUrl").ensureHttps(),
                    trackCount = item.optInt("musicNum"),
                    playCount = item.optLong("playNum"),
                    creator = item.str("userName"),
                    description = item.str("intro"),
                    source = source.id,
                    link = "https://music.migu.cn/v5/#/playlist?playlistId=$id&playlistType=ordinary",
                )
            )
        }
        return out
    }

    override fun searchAlbums(keyword: String, limit: Int, page: Int): List<Playlist> {
        val q = HttpClientFactory.urlEncode(keyword)
        val sw = HttpClientFactory.urlEncode("""{"song":0,"album":1,"singer":0,"tagSong":0,"mvSong":0,"songlist":0,"bestShow":1}""")
        val url = "http://pd.musicapp.migu.cn/MIGUM2.0/v1.0/content/search_all.do?ua=Android_migu&version=5.0.1&text=$q&pageNo=${page.coerceAtLeast(1)}&pageSize=${limit.coerceIn(1, 20)}&searchSwitch=$sw"
        val arr = JSONObject(HttpClientFactory.getString(url, headers = headers()))
            .optJSONObject("albumResultData")?.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<Playlist>()
        arr.forEachObject { item ->
            val id = item.str("id")
            if (id.isEmpty()) return@forEachObject
            val singers = mutableListOf<String>()
            item.optJSONArray("singer")?.forEachObject { s -> singers.add(s.str("name")) }
            val cover = item.optJSONArray("imgItems")?.optJSONObject(0)?.str("img").orEmpty().ensureHttps()
            out.add(
                Playlist(
                    id = id,
                    name = item.str("name"),
                    cover = cover,
                    creator = singers.joinToString(" / "),
                    source = source.id,
                    link = "https://music.migu.cn/v3/music/album/$id",
                    isAlbum = true,
                )
            )
        }
        return out
    }

    override fun resolveStream(song: Song, quality: AudioQuality): ResolvedStream? {
        val contentId = song.extra["content_id"]?.ifBlank { null } ?: song.id.substringBefore('|')
        if (contentId.isBlank()) return null
        val resourceType = song.extra["resource_type"]?.ifBlank { null } ?: "2"
        val copyrightId = song.extra["copyright_id"].orEmpty()
        val songId = song.extra["song_id"].orEmpty()
        val albumId = song.extra["album_id"]?.ifBlank { null } ?: song.albumId

        val hasCookie = cookie.isNotBlank()
        val tones = when (quality) {
            AudioQuality.AUTO, AudioQuality.MASTER ->
                if (hasCookie) listOf("ZQ32", "ZQ24", "SQ", "HQ", "PQ") else listOf("SQ", "HQ", "PQ")
            AudioQuality.HIRES ->
                if (hasCookie) listOf("ZQ24", "SQ", "HQ", "PQ") else listOf("SQ", "HQ", "PQ")
            AudioQuality.LOSSLESS -> listOf("SQ", "HQ", "PQ")
            AudioQuality.HIGH -> listOf("HQ", "PQ")
            else -> listOf("PQ", "LQ")
        }
        for (tone in tones) {
            val stream = tryListenTone(contentId, copyrightId, songId, albumId, resourceType, tone)
            if (stream != null) return stream
        }
        return null
    }

    private fun tryListenTone(
        contentId: String,
        copyrightId: String,
        songId: String,
        albumId: String,
        resourceType: String,
        tone: String,
    ): ResolvedStream? {
        return try {
            val sb = StringBuilder("https://c.musicapp.migu.cn/MIGUM2.0/v2.1/content/listen-url?netType=01&resourceType=$resourceType&contentId=$contentId&toneFlag=$tone")
            if (copyrightId.isNotEmpty()) sb.append("&copyrightId=").append(copyrightId)
            if (songId.isNotEmpty()) sb.append("&songId=").append(songId)
            if (albumId.isNotEmpty()) sb.append("&albumId=").append(albumId)
            val hdrs = buildMap {
                put("User-Agent", MIGU_ANDROID_UA)
                put("channel", "0146832")
                put("version", "7.41.13")
                put("Referer", "https://music.migu.cn/")
                if (cookie.isNotBlank()) put("Cookie", cookie)
            }
            val obj = JSONObject(HttpClientFactory.getString(sb.toString(), headers = hdrs))
            val data = obj.optJSONObject("data") ?: return null
            var audioUrl = data.str("url").ensureHttps()
            val fmtType = data.str("formatType").ifEmpty { tone }.uppercase()

            // Check if Z3D encrypted URL or normal audio URL
            if (audioUrl.isNotEmpty() && !audioUrl.contains(".z3d", ignoreCase = true)) {
                val ext = when (fmtType) {
                    "ZQ32" -> "wav"
                    "ZQ24", "ZQ", "SQ" -> "flac"
                    else -> inferExtFromUrl(audioUrl, "mp3")
                }
                val br = when (fmtType) {
                    "ZQ32" -> 2300
                    "ZQ24", "ZQ" -> 1500
                    "SQ" -> 900
                    "HQ" -> 320
                    "PQ" -> 128
                    else -> 128
                }
                return ResolvedStream(
                    url = audioUrl,
                    ext = ext,
                    bitrate = br,
                    headers = mapOf("Referer" to "https://music.migu.cn/", "User-Agent" to HttpClientFactory.UA_CHROME),
                )
            }

            // Check embedded Z3D in songItem if direct URL was encrypted
            val z3d = data.optJSONObject("songItem")?.optJSONObject("z3dCode")
            if (z3d != null && audioUrl.isNotEmpty()) {
                val fileKey = z3d.firstStr("androidFileKey", "iosFileKey", "fileKey")
                if (fileKey.isNotEmpty()) {
                    return ResolvedStream(
                        url = audioUrl,
                        ext = "wav",
                        bitrate = 1411,
                        headers = mapOf("Referer" to "https://music.migu.cn/", "User-Agent" to MIGU_ANDROID_UA),
                        encryptedMode = "migu_z3d",
                        decryptKey = fileKey,
                    )
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    override fun getLyrics(song: Song): ParsedLyrics {
        val contentId = song.extra["content_id"]?.ifBlank { null } ?: song.id.substringBefore('|')
        if (contentId.isBlank()) return ParsedLyrics()
        val info = JSONObject(
            HttpClientFactory.getString(
                "http://c.musicapp.migu.cn/MIGUM2.0/v1.0/content/resourceinfo.do?resourceId=$contentId&resourceType=2",
                headers = headers(),
            )
        )
        val res = info.optJSONArray("resource")?.optJSONObject(0) ?: return ParsedLyrics()
        val lrcUrl = res.firstStr("lrcUrl", "lyricUrl").ensureHttps()
        if (lrcUrl.isEmpty()) return ParsedLyrics()
        val lrc = HttpClientFactory.getString(
            lrcUrl,
            headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME, "Referer" to "https://y.migu.cn/"),
        )
        return LyricParser.parseAuto(lrc)
    }

    override fun getSongById(songId: String): Song? {
        val info = JSONObject(
            HttpClientFactory.getString(
                "http://c.musicapp.migu.cn/MIGUM2.0/v1.0/content/resourceinfo.do?resourceId=$songId&resourceType=2",
                headers = headers(),
            )
        )
        val res = info.optJSONArray("resource")?.optJSONObject(0) ?: return null
        return convertSongItem(res)
    }

    override fun getPlaylistDetail(playlistId: String): Pair<Playlist, List<Song>>? {
        val infoObj = JSONObject(
            HttpClientFactory.getString(
                "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/content/resourceinfo.do?needSimple=00&resourceType=2021&resourceId=$playlistId",
                headers = headers(),
            )
        ).optJSONArray("resource")?.optJSONObject(0)
        val songUrl = "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/user/queryMusicListSongs.do?musicListId=$playlistId&pageNo=1&pageSize=100"
        val songArr = JSONObject(HttpClientFactory.getString(songUrl, headers = headers())).optJSONArray("list")
        val songs = mutableListOf<Song>()
        songArr?.forEachObject { item -> convertSongItem(item)?.let { songs.add(it) } }
        val pl = Playlist(
            id = playlistId,
            name = infoObj?.str("title")?.ifBlank { "咪咕歌单 $playlistId" } ?: "咪咕歌单 $playlistId",
            cover = infoObj?.firstStr("originalImgUrl")?.ensureHttps().orEmpty().ifBlank { songs.firstOrNull()?.cover.orEmpty() },
            trackCount = infoObj?.optInt("musicNum")?.takeIf { it > 0 } ?: songs.size,
            playCount = infoObj?.optJSONObject("opNumItem")?.optLong("playNum") ?: 0L,
            creator = infoObj?.str("ownerName").orEmpty(),
            description = infoObj?.str("summary").orEmpty(),
            source = source.id,
            link = "https://music.migu.cn/v5/#/playlist?playlistId=$playlistId&playlistType=ordinary",
        )
        return pl to songs
    }

    override fun getAlbumDetail(albumId: String): Pair<Playlist, List<Song>>? {
        val songUrl = "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/content/queryAlbumSongs.do?albumId=$albumId&pageNo=1&pageSize=100"
        val songArr = JSONObject(HttpClientFactory.getString(songUrl, headers = headers())).optJSONArray("songList")
        val songs = mutableListOf<Song>()
        songArr?.forEachObject { item -> convertSongItem(item)?.let { songs.add(it) } }
        val infoObj = runCatching {
            JSONObject(
                HttpClientFactory.getString(
                    "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/content/resourceinfo.do?needSimple=00&resourceType=2003&resourceId=$albumId",
                    headers = headers(),
                )
            ).optJSONArray("resource")?.optJSONObject(0)
        }.getOrNull()
        val album = Playlist(
            id = albumId,
            name = infoObj?.str("title")?.ifBlank { "咪咕专辑 $albumId" } ?: "咪咕专辑 $albumId",
            cover = infoObj?.optJSONArray("imgItems")?.optJSONObject(0)?.str("img")?.ensureHttps().orEmpty().ifBlank { songs.firstOrNull()?.cover.orEmpty() },
            trackCount = songs.size,
            creator = infoObj?.str("singer").orEmpty(),
            description = infoObj?.str("summary").orEmpty(),
            source = source.id,
            link = "https://music.migu.cn/v3/music/album/$albumId",
            isAlbum = true,
        )
        return album to songs
    }

    override fun getTopLists(): List<TopList> {
        val apis = listOf(
            "https://app.u.nf.migu.cn/bmw/rank/rank-index/v2.0",
            "https://app.c.nf.migu.cn/pc/bmw/rank/rank-index/v1.0",
        )
        for (api in apis) {
            try {
                val root = JSONObject(HttpClientFactory.getString(api, headers = headers()))
                val groups = root.optJSONObject("data")?.optJSONArray("contents") ?: continue
                val seen = hashSetOf<String>()
                val out = mutableListOf<TopList>()
                groups.forEachObject { group ->
                    val style = group.str("style").ifEmpty { "咪咕榜单" }
                    group.optJSONArray("contents")?.forEachObject { item ->
                        val rankId = item.str("rankId")
                        val rankName = item.str("rankName")
                        if (rankId.isEmpty() || rankName.isEmpty() || !seen.add(rankId)) return@forEachObject
                        out.add(
                            TopList(
                                id = rankId,
                                name = rankName,
                                cover = normalizeMiguCover(item.str("imageUrl")),
                                description = "咪咕音乐 · $style",
                                source = source.id,
                                link = "https://music.migu.cn/v3/music/top/$rankId",
                                group = style,
                            )
                        )
                    }
                }
                if (out.isNotEmpty()) return out
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    override fun getTopListSongs(topListId: String, limit: Int): List<Song> {
        val url = "https://app.c.nf.migu.cn/bmw/rank/rank-info/v1.0?rankId=$topListId&pageNo=1&pageSize=50"
        val contents = JSONObject(HttpClientFactory.getString(url, headers = headers()))
            .optJSONObject("data")?.optJSONArray("contents") ?: return emptyList()
        val songs = mutableListOf<Song>()
        var rank = 0
        contents.forEachObject { entry ->
            val songDataStr = entry.str("songData")
            if (songDataStr.isNotEmpty()) {
                runCatching { JSONObject(songDataStr) }.getOrNull()?.let { sd ->
                    convertSongItem(sd)?.let { song ->
                        rank++
                        songs.add(song.copy(extra = song.extra + ("rank" to rank.toString())))
                    }
                }
            }
        }
        return songs.take(limit)
    }

    override fun getPlaylistCategories(): List<PlaylistCategory> {
        val names = listOf("华语", "欧美", "日语", "韩语", "粤语", "流行", "摇滚", "民谣", "电子", "说唱", "古风", "轻音乐", "影视", "ACG", "治愈", "运动", "睡前")
        return listOf(PlaylistCategory("", "全部", "全部", source.id, hot = true)) +
            names.map { PlaylistCategory(it, it, "风格", source.id) }
    }

    override fun getCategoryPlaylists(categoryId: String, page: Int, limit: Int): List<Playlist> {
        val kw = categoryId.trim().ifEmpty { "华语" }
        return searchPlaylists(kw, limit)
    }

    private fun convertSongItem(item: JSONObject): Song? {
        val contentId = item.firstStr("contentId", "songId", "id")
        val name = item.firstStr("songName", "name", "title")
        if (contentId.isEmpty() || name.isEmpty()) return null
        val artists = mutableListOf<String>()
        (item.optJSONArray("singers") ?: item.optJSONArray("singerList") ?: item.optJSONArray("artists"))?.forEachObject { s ->
            val n = s.str("name")
            if (n.isNotEmpty()) artists.add(n)
        }
        val artist = if (artists.isNotEmpty()) artists.joinToString(" / ") else item.str("singer").replace("|", " / ")
        val albums = item.optJSONArray("albums")
        val albumName = albums?.optJSONObject(0)?.str("name").orEmpty().ifBlank { item.str("album") }
        val albumId = albums?.optJSONObject(0)?.str("id").orEmpty().ifBlank { item.str("albumId") }
        val cover = normalizeMiguCover(
            item.optJSONArray("imgItems")?.optJSONObject(0)?.str("img").orEmpty()
                .ifBlank { item.firstStr("img3", "img2", "img1", "picM", "picL") }
        )
        val formats = item.optJSONArray("newRateFormats") ?: item.optJSONArray("rateFormats")
        var bestFormat = "PQ"
        var bestSize = 0L
        var bestBr = 128
        var bestExt = "mp3"
        var pqSize = 0L
        var hqSize = 0L
        formats?.forEachObject { f ->
            val ft = f.str("formatType").uppercase()
            val sz = f.str("androidSize").toLongOrNull() ?: f.str("size").toLongOrNull() ?: 0L
            if (ft == "PQ" && sz > 0L) pqSize = sz
            if (ft == "HQ" && sz > 0L) hqSize = sz
            val rank = when (ft) {
                "ZQ32" -> 5
                "ZQ24", "ZQ" -> 4
                "SQ" -> 3
                "HQ" -> 2
                else -> 1
            }
            val curRank = when (bestFormat) {
                "ZQ32" -> 5
                "ZQ24", "ZQ" -> 4
                "SQ" -> 3
                "HQ" -> 2
                else -> 1
            }
            if (rank >= curRank) {
                bestFormat = ft
                bestSize = sz
                bestBr = when (ft) {
                    "ZQ32" -> 2300
                    "ZQ24", "ZQ" -> 1500
                    "SQ" -> 900
                    "HQ" -> 320
                    else -> 128
                }
                bestExt = when (ft) {
                    "ZQ32" -> "wav"
                    "ZQ24", "ZQ", "SQ" -> "flac"
                    else -> "mp3"
                }
            }
        }
        val explicitDuration = item.optInt("duration").takeIf { it > 0 }
            ?: item.str("length").let(::parseColonDuration).takeIf { it > 0 }
        val estimatedDuration = when {
            hqSize > 0L -> ((hqSize * 8L) / 320_000L).toInt()
            pqSize > 0L -> ((pqSize * 8L) / 128_000L).toInt()
            else -> 0
        }
        val copyrightId = item.str("copyrightId")
        val songId = item.firstStr("songId", "id")
        return Song(
            id = "$contentId|2|$bestFormat",
            name = name,
            artist = artist,
            album = albumName,
            albumId = albumId,
            duration = explicitDuration ?: estimatedDuration,
            size = bestSize,
            bitrate = bestBr,
            source = source.id,
            ext = bestExt,
            cover = cover,
            link = "https://music.migu.cn/v3/music/song/$contentId",
            extra = buildMap {
                put("content_id", contentId)
                put("resource_type", "2")
                put("format_type", bestFormat)
                if (copyrightId.isNotEmpty()) put("copyright_id", copyrightId)
                if (songId.isNotEmpty()) put("song_id", songId)
                if (albumId.isNotEmpty()) put("album_id", albumId)
            },
        )
    }

    private fun parseColonDuration(raw: String): Int {
        val parts = raw.trim().split(":")
        return when (parts.size) {
            2 -> (parts[0].toIntOrNull() ?: 0) * 60 + (parts[1].toIntOrNull() ?: 0)
            3 -> (parts[0].toIntOrNull() ?: 0) * 3600 + (parts[1].toIntOrNull() ?: 0) * 60 + (parts[2].toIntOrNull() ?: 0)
            else -> raw.toIntOrNull() ?: 0
        }
    }

    private fun normalizeMiguCover(raw: String): String {
        val s = raw.trim()
        return when {
            s.isEmpty() -> ""
            s.startsWith("http") -> s.ensureHttps()
            s.startsWith("//") -> "https:$s"
            s.startsWith("/") -> "https://d.musicapp.migu.cn$s"
            else -> s
        }
    }

    companion object {
        private const val MIGU_ANDROID_UA = "Android_migu/7.41.13 okhttp/3.12.13"
    }
}
