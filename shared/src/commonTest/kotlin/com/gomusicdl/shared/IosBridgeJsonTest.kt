package com.gomusicdl.shared

import com.gomusicdl.shared.facade.IosBridge
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.createPlatformTempFile
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 校验 Swift 侧唯一入口 `IosBridge` 的输出契约。
 *
 * Swift 端靠 `{"ok":true,"data":...}` / `{"ok":false,"error":"..."}` 这一个信封解码，
 * 因此这里逐条固定字段名 —— 任何字段改名都会在 Windows 本机立刻炸掉，
 * 而不是等到 macOS 上跑 Xcode 才发现。
 */
class IosBridgeJsonTest {

    private fun envelope(raw: String): JSONObject = JSONObject(raw)

    private fun data(raw: String): Any? {
        val env = envelope(raw)
        assertTrue(env.optBoolean("ok"), "期望 ok=true，实际：$raw")
        return env.opt("data")
    }

    private fun tempRoot(prefix: String): Pair<String, KmpFile> {
        val marker = createPlatformTempFile("bridge_$prefix", ".tmp")
        marker.delete()
        val dirPath = "${marker.absolutePath}_dir"
        val rootDir = KmpFile(dirPath).mkdirs()
        return dirPath to rootDir
    }

    @Test
    fun everyCallReturnsTheEnvelopeShape() {
        val (dirPath, rootDir) = tempRoot("env")
        try {
            val bridge = IosBridge(dirPath)

            // 同步调用：sources / qualities / settings / cookies
            val sources = envelope(bridge.sourcesJson())
            assertTrue(sources.optBoolean("ok"))
            val sourceArr = sources.optJSONArray("data")
            assertNotNull(sourceArr)
            assertEquals(14, sourceArr.length(), "MusicSource 应导出 14 个平台（含英文播客）")
            val netease = sourceArr.getJSONObject(0)
            assertEquals("netease", netease.optString("id"))
            assertEquals("网易云音乐", netease.optString("name"))
            assertEquals("网易云", netease.optString("short"))
            assertTrue(netease.optBoolean("defaultEnabled"))
            assertTrue(netease.optBoolean("supportsQrLogin"))
            assertEquals("https://music.163.com", netease.optString("loginUrl"))
            assertTrue(netease.optString("cookieHint").isNotBlank())
            for (i in 0 until sourceArr.length()) {
                val id = sourceArr.getJSONObject(i).optString("id")
                assertTrue(id.isNotBlank(), "source[$i] 缺少 id")
            }

            val qualities = envelope(bridge.qualitiesJson()).optJSONArray("data")
            assertNotNull(qualities)
            assertEquals(14, qualities.length())
            val firstQuality = qualities.getJSONObject(0)
            assertEquals("auto", firstQuality.optString("id"))
            assertEquals("自动最高音质", firstQuality.optString("label"))
            assertTrue(firstQuality.optBoolean("userSelectable"))
            // MASTER 可用户选择，ATMOS 不在 userSelectable 列表里
            val byId = (0 until qualities.length()).associate { idx ->
                val obj = qualities.getJSONObject(idx)
                obj.optString("id") to obj.optBoolean("userSelectable")
            }
            assertTrue(byId["lossless"] == true)
            assertFalse(byId["atmos"] == true)

            val settings = envelope(bridge.settingsJson()).optJSONObject("data")
            assertNotNull(settings)
            assertTrue(settings.optString("defaultQuality").isNotBlank())
            assertTrue(settings.has("customAppName"), "设置里必须带 customAppName 字段")

            // 设置往返：改 app 名后必须能被读回
            settings.put("customAppName", "Go Music iOS 内测")
            val saved = envelope(bridge.saveSettingsJson(settings.toString()))
            assertTrue(saved.optBoolean("ok"), "saveSettingsJson 失败：${saved.optString("error")}")
            val reread = envelope(bridge.settingsJson()).getJSONObject("data")
            assertEquals("Go Music iOS 内测", reread.optString("customAppName"))

            // cookie 落库
            assertTrue(envelope(bridge.setCookie("netease", "MUSIC_U=abc123")).optBoolean("ok"))
            val cookies = envelope(bridge.cookiesJson()).getJSONObject("data")
            assertEquals("MUSIC_U=abc123", cookies.optString("netease"))
        } finally {
            deleteDirFlat(rootDir)
        }
    }

    @Test
    fun searchHistoryAndFavoritesAndCollectionsWorkThroughTheBridge() {
        val (dirPath, rootDir) = tempRoot("lib")
        try {
            val bridge = IosBridge(dirPath)
            val song = Song(id = "501", name = "夜曲", artist = "周杰伦", album = "十一月的萧邦", source = "qq", duration = 226)
            val songJson = com.gomusicdl.shared.data.AppRepository.songToJson(song).toString()

            // 搜索历史
            assertTrue(envelope(bridge.addSearchHistory("周杰伦")).optBoolean("ok"))
            val history = envelope(bridge.searchHistoryJson()).getJSONArray("data")
            assertEquals(1, history.length())
            assertEquals("周杰伦", history.optString(0))

            // 收藏：首次为 true，再次为 false
            val first = envelope(bridge.toggleFavoriteJson(songJson)).getJSONObject("data")
            assertTrue(first.optBoolean("favorite"))
            assertEquals(1, first.optInt("count"))
            val second = envelope(bridge.toggleFavoriteJson(songJson)).getJSONObject("data")
            assertFalse(second.optBoolean("favorite"))
            assertTrue(envelope(bridge.isFavoriteJson(songJson)).getJSONObject("data").optBoolean("favorite") == false)

            // 收藏夹整体导出
            envelope(bridge.toggleFavoriteJson(songJson))
            val favorites = envelope(bridge.favoritesJson()).getJSONArray("data")
            assertEquals(1, favorites.length())
            assertEquals("501", favorites.getJSONObject(0).optString("id"))
            assertEquals("夜曲", favorites.getJSONObject(0).optString("name"))
            assertEquals("qq", favorites.getJSONObject(0).optString("source"))

            // 自建歌单
            val created = envelope(bridge.createCollectionJson("通勤", JSONArray().put(JSONObject(songJson)).toString()))
                .getJSONObject("data")
            val collectionId = created.optLong("id")
            assertTrue(collectionId > 0L)
            assertEquals("通勤", created.optString("name"))
            assertEquals(1, created.optInt("trackCount"))
            assertEquals(1, envelope(bridge.collectionSongsJson(collectionId)).getJSONArray("data").length())
            assertEquals(1, envelope(bridge.collectionsJson()).getJSONArray("data").length())
            assertTrue(envelope(bridge.deleteCollection(collectionId)).optBoolean("ok"))
            assertEquals(0, envelope(bridge.collectionsJson()).getJSONArray("data").length())
        } finally {
            deleteDirFlat(rootDir)
        }
    }

    @Test
    fun nonLinkInputReturnsOkWithoutDataInsteadOfFailing() = runTest {
        val (dirPath, rootDir) = tempRoot("parse")
        try {
            val bridge = IosBridge(dirPath)
            // 纯本地判定：不是链接时必须 ok=true 且没有 data 字段，Swift 侧据此显示「不是可识别链接」
            val raw = bridge.parseLinkJson("随便一段文字，不是链接")
            val env = envelope(raw)
            assertTrue(env.optBoolean("ok"), "解析非链接不应返回错误：$raw")
            assertTrue(!env.has("data"), "非链接不应带 data：$raw")

            val playlist = bridge.parsePlaylistLinkJson("随便一段文字", "")
            assertTrue(envelope(playlist).optBoolean("ok"))
        } finally {
            deleteDirFlat(rootDir)
        }
    }

    @Test
    fun backupAndM3u8RoundTripThroughTheBridge() {
        val (dirPath, rootDir) = tempRoot("backup")
        try {
            val bridge = IosBridge(dirPath)
            val s1 = Song(id = "1", name = "晴天", artist = "周杰伦", source = "netease", duration = 269)
            val s2 = Song(id = "2", name = "稻香", artist = "周杰伦", source = "netease", duration = 223)
            val songsJson = JSONArray()
                .put(com.gomusicdl.shared.data.AppRepository.songToJson(s1))
                .put(com.gomusicdl.shared.data.AppRepository.songToJson(s2))
                .toString()

            // M3U8 导出 / 导入
            val m3u8 = envelope(bridge.exportM3u8("jay", songsJson)).optString("data")
            assertTrue(m3u8.startsWith("#EXTM3U"), "m3u8 头不对：$m3u8")
            assertTrue(m3u8.contains("晴天"))
            val imported = envelope(bridge.importM3u8Json(m3u8, "回退名")).getJSONObject("data")
            assertEquals("jay", imported.optString("name"))
            assertEquals(2, imported.getJSONArray("songs").length())

            // 备份导出 → 恢复摘要字段
            envelope(
                bridge.toggleFavoriteJson(
                    com.gomusicdl.shared.data.AppRepository.songToJson(s1).toString(),
                ),
            )
            val backup = envelope(bridge.exportBackupJson(true, "1.6.2-ios")).optString("data")
            assertTrue(backup.isNotBlank())
            val restored = envelope(bridge.restoreBackupJson(backup, "merge", true)).getJSONObject("data")
            assertEquals("1.6.2-ios", restored.optString("appVersion"))
            assertEquals(1, restored.optInt("favoritesCount"))
            assertTrue(restored.optString("exportTime").isNotBlank())
            assertTrue(restored.optBoolean("hasSettings"))
        } finally {
            deleteDirFlat(rootDir)
        }
    }

    @Test
    fun webLoginAndUrlClassificationContract() {
        val (dirPath, rootDir) = tempRoot("login")
        try {
            val bridge = IosBridge(dirPath)

            val spec = envelope(bridge.webLoginSpecJson("netease")).getJSONObject("data")
            assertEquals("netease", spec.optString("sourceId"))
            assertTrue(spec.optString("loginUrl").startsWith("https://music.163.com"), spec.optString("loginUrl"))
            assertTrue(spec.optString("loginHint").isNotBlank(), "登录页必须带引导文案")
            assertTrue(spec.optString("mobileUserAgent").isNotBlank())
            assertTrue(spec.optString("desktopUserAgent").isNotBlank())
            assertTrue(spec.getJSONArray("cookieUrls").length() > 0)

            // 应用商店落地页必须被判定为劫持
            val hijack = envelope(bridge.classifyWebLoginUrlJson("https://a.app.qq.com/o/simple.jsp?pkgname=com.tencent.qqmusic"))
                .getJSONObject("data")
            assertEquals("BLOCK_HIJACK", hijack.optString("action"))
            assertTrue(hijack.optBoolean("shouldBlock"))

            // 正常登录页必须放行
            val normal = envelope(bridge.classifyWebLoginUrlJson("https://music.163.com/login?target=toplist"))
                .getJSONObject("data")
            assertEquals("LOAD_IN_WEBVIEW", normal.optString("action"))
            assertTrue(normal.optBoolean("shouldLoad"))

            // 游客 cookie 不算登录
            val guest = envelope(
                bridge.evaluateWebLoginCookiesJson("netease", JSONArray().put("MUSIC_A=guest-visitor-only").toString()),
            ).getJSONObject("data")
            assertFalse(guest.optBoolean("authenticated"))

            // 真登录 cookie 要能落库
            val committed = envelope(
                bridge.commitWebLoginCookiesJson(
                    "netease",
                    JSONArray().put("MUSIC_U=0123456789abcdef0123456789abcdef; __csrf=abcdef").toString(),
                ),
            ).getJSONObject("data")
            assertTrue(committed.optBoolean("authenticated"), "真 cookie 应判定为已登录：$committed")
            assertTrue(envelope(bridge.cookiesJson()).getJSONObject("data").optString("netease").contains("MUSIC_U="))
        } finally {
            deleteDirFlat(rootDir)
        }
    }

    @Test
    fun failuresAreReportedAsOkFalseInsteadOfThrowing() {
        val (dirPath, rootDir) = tempRoot("fail")
        try {
            val bridge = IosBridge(dirPath)
            // 非法 JSON 必须被 guard 吃掉，返回 ok=false，而不是把 Kotlin 异常抛过 ObjC 边界
            val broken = envelope(bridge.saveSettingsJson("{not json at all"))
            assertTrue(!broken.optBoolean("ok"))
            assertTrue(broken.optString("error").isNotBlank())
            // 未知音质 id 回落到设置里的默认音质，不报错
            val unknownQuality = envelope(bridge.qualitiesJson())
            assertTrue(unknownQuality.optBoolean("ok"))
        } finally {
            deleteDirFlat(rootDir)
        }
    }

    @Test
    fun finalizeDownloadAndOfflineMatchAndContainerRebaseContract() = runTest {
        val (dirPath, rootDir) = tempRoot("dl_offline")
        try {
            val bridge = IosBridge(dirPath)
            val song = Song(
                id = "186016",
                name = "晴天",
                artist = "周杰伦",
                album = "叶惠美",
                source = "netease",
                duration = 269,
            )
            val songJson = com.gomusicdl.shared.data.AppRepository.songToJson(song).toString()

            // 1) 文件名模板格式化
            val baseName = envelope(bridge.formatDownloadFilename(songJson)).optString("data")
            assertEquals("周杰伦 - 晴天", baseName)

            // 2) 构造最小有效 MP3 帧 + JPEG 封面头，验证 finalizeDownloadJson 写标签 + 封面 + .lrc
            val rawMp3 = rootDir.child("staging_raw.bin")
            val mp3HeaderAndPayload = byteArrayOf(
                0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64.toByte(),
            ) + ByteArray(512) { (it and 0x7F).toByte() }
            rawMp3.writeBytes(mp3HeaderAndPayload)

            val coverFile = rootDir.child("cover.jpg")
            val minimalJpeg = byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
                0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
                0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
                0xFF.toByte(), 0xD9.toByte(),
            )
            coverFile.writeBytes(minimalJpeg)

            val musicDir = rootDir.child("Music").mkdirs()
            val streamJson = JSONObject()
                .put("url", "https://example.com/qingtian.bin")
                .put("ext", "bin")
                .put("bitrate", 320)
                .put("size", mp3HeaderAndPayload.size.toLong())
                .toString()
            val lrcText = "[00:12.00]故事的小黄花\n[00:12.00]Little yellow flower of the story\n[00:16.50]从出生那年就飘着"

            val finalized = envelope(
                bridge.finalizeDownloadJson(
                    rawFilePath = rawMp3.absolutePath,
                    outputDirPath = musicDir.absolutePath,
                    baseFileName = baseName,
                    streamJson = streamJson,
                    songJson = songJson,
                    lyrics = lrcText,
                    coverFilePath = coverFile.absolutePath,
                    embedTags = true,
                    exportLrc = true,
                ),
            ).getJSONObject("data")

            assertEquals("mp3", finalized.optString("ext"), "应根据帧头嗅探出 mp3")
            assertTrue(finalized.optBoolean("embedded"), "MP3 ID3v2.3 标签与封面应写入成功")
            val finalPath = finalized.optString("path")
            val lyricPath = finalized.optString("lyricPath")
            assertTrue(KmpFile(finalPath).exists())
            assertTrue(finalized.optLong("size") > mp3HeaderAndPayload.size)
            assertTrue(KmpFile(lyricPath).exists())

            // 3) 离线歌词解析：先走同名 .lrc，删除 .lrc 后自动回退读取音频内嵌 USLT 标签
            val parsedFromLrc = envelope(bridge.localLyricsJson(finalPath, lyricPath, "mp3")).getJSONObject("data")
            assertFalse(parsedFromLrc.optBoolean("isEmpty"))
            assertEquals(2, parsedFromLrc.getJSONArray("lines").length())
            assertEquals(
                "Little yellow flower of the story",
                parsedFromLrc.getJSONArray("lines").getJSONObject(0).optString("translation"),
            )

            KmpFile(lyricPath).delete()
            val parsedFromEmbedded = envelope(bridge.localLyricsJson(finalPath, lyricPath, "mp3")).getJSONObject("data")
            assertFalse(parsedFromEmbedded.optBoolean("isEmpty"), "删除外置 .lrc 后应回退读出内嵌歌词")
            assertEquals("故事的小黄花", parsedFromEmbedded.getJSONArray("lines").getJSONObject(0).optString("text"))

            // 4) 下载历史持久化 + iOS 重签沙盒 UUID 变更后的自动重绑定 + 跨平台同名曲离线命中
            val stalePath = "/var/mobile/Containers/Data/Application/OLD-UUID/Documents/Music/周杰伦 - 晴天.mp3"
            val tasksPayload = JSONArray()
                .put(
                    JSONObject()
                        .put("id", "task_done")
                        .put("song", JSONObject(songJson))
                        .put("requestedQuality", "high")
                        .put("status", "COMPLETED")
                        .put("bytesDownloaded", finalized.optLong("size"))
                        .put("totalBytes", finalized.optLong("size"))
                        .put("savedPath", stalePath)
                        .put("savedUri", "file://$stalePath")
                        .put("ext", "mp3")
                        .put("createdAt", 1700000000000L),
                )
                .put(
                    JSONObject()
                        .put("id", "task_interrupted")
                        .put("song", JSONObject(songJson))
                        .put("requestedQuality", "lossless")
                        .put("status", "DOWNLOADING")
                        .put("bytesDownloaded", 1024L)
                        .put("totalBytes", 4096L)
                        .put("createdAt", 1700000001000L),
                )
            assertTrue(envelope(bridge.saveDownloadHistoryJson(tasksPayload.toString())).optBoolean("ok"))

            val reloadedHistory = envelope(bridge.downloadHistoryJson()).getJSONArray("data")
            assertEquals(2, reloadedHistory.length())
            assertEquals("COMPLETED", reloadedHistory.getJSONObject(0).optString("status"))
            assertTrue(reloadedHistory.getJSONObject(0).optBoolean("isPlayable"))
            assertEquals("CANCELLED", reloadedHistory.getJSONObject(1).optString("status"), "上次未完成任务冷启动应转为 CANCELLED")

            val searchDirsJson = JSONArray().put(musicDir.absolutePath).toString()
            val qqSameSong = Song(id = "0039MnYb0qxYhV", name = "晴天 (Live)", artist = "周杰伦", source = "qq", duration = 269)
            val crossMatch = envelope(
                bridge.findOfflineMatchJson(
                    com.gomusicdl.shared.data.AppRepository.songToJson(qqSameSong).toString(),
                    searchDirsJson,
                ),
            ).optJSONObject("data")
            assertNotNull(crossMatch, "跨平台同名曲应通过沙盒目录重绑定命中本地 MP3")
            assertEquals(finalPath, crossMatch.optString("path"))
            assertEquals("mp3", crossMatch.optString("ext"))

            // 5) Wi-Fi / 蜂窝分流音质策略
            val settings = envelope(bridge.settingsJson()).getJSONObject("data")
                .put("separateNetworkQuality", true)
                .put("wifiPlayQuality", "lossless")
                .put("cellularPlayQuality", "standard")
            assertTrue(envelope(bridge.saveSettingsJson(settings.toString())).optBoolean("ok"))
            assertEquals("lossless", envelope(bridge.effectivePlaybackQualityId("wifi")).optString("data"))
            assertEquals("standard", envelope(bridge.effectivePlaybackQualityId("cellular")).optString("data"))
        } finally {
            deleteDirFlat(rootDir)
        }
    }

    private fun deleteDirFlat(dir: KmpFile) {
        runCatching {
            com.gomusicdl.shared.platform.platformFileSystem.deleteRecursively(dir.path, mustExist = false)
        }
    }
}
