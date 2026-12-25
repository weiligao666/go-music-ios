package com.gomusicdl.shared

import com.gomusicdl.shared.data.AppRepository
import com.gomusicdl.shared.data.LocalAudioDeleter
import com.gomusicdl.shared.facade.IosBridge
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.AppIconPreset
import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.PlaylistSortOrder
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.SplashCoverMode
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.createPlatformTempFile
import com.gomusicdl.shared.platform.platformFileSystem
import com.gomusicdl.shared.player.movePlaybackQueueItem
import com.gomusicdl.shared.player.prunePlaybackQueue
import com.gomusicdl.shared.player.sortPlaybackQueue
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlaybackQueueAndLocalAudioTest {

    private fun localSong(
        id: String,
        name: String,
        artist: String = "测试歌手",
        duration: Int = 200,
        size: Long = 0L,
        localUri: String = "",
        extra: Map<String, String> = emptyMap(),
    ) = Song(
        id = id,
        name = name,
        artist = artist,
        duration = duration,
        source = MusicSource.LOCAL.id,
        size = size,
        isLocal = true,
        localUri = localUri,
        extra = extra,
    )

    @Test
    fun v185AndV186DefaultsSonicPulseAndAutoPlayOnLaunchRoundTrip() {
        val defaults = AppSettings()
        assertEquals(AppIconPreset.WAVE, defaults.appIconPreset)
        assertEquals(SplashCoverMode.WAVE, defaults.splashCoverMode)
        assertTrue(defaults.autoPlayOnLaunch)

        val disabled = defaults.copy(autoPlayOnLaunch = false)
        val json = AppRepository.settingsToJson(disabled, includeSensitive = false)
        assertFalse(json.optBoolean("autoPlayOnLaunch", true))
        val restored = AppRepository.jsonToSettings(json, fallback = defaults)
        assertFalse(restored.autoPlayOnLaunch)
    }

    @Test
    fun localAudioDeleterFormattingAndMessagesWorkAccurately() {
        assertEquals("", LocalAudioDeleter.formatFileSize(0L))
        assertEquals("1 KB", LocalAudioDeleter.formatFileSize(512L))
        assertEquals("512 KB", LocalAudioDeleter.formatFileSize(512L * 1024L))
        assertEquals("12.5 MB", LocalAudioDeleter.formatFileSize((12.5 * 1024 * 1024).toLong()))
        assertEquals("1.50 GB", LocalAudioDeleter.formatFileSize((1.5 * 1024 * 1024 * 1024).toLong()))

        val single = localSong(
            id = "f1",
            name = "譬如我",
            size = 4L * 1024 * 1024,
            extra = mapOf("display_name" to "譬如我.flac"),
        )
        val singleMsg = LocalAudioDeleter.buildDeleteConfirmMessage(listOf(single))
        assertTrue(singleMsg.contains("譬如我"))
        assertTrue(singleMsg.contains("譬如我.flac"))
        assertTrue(singleMsg.contains("4.0 MB"))

        val batch = listOf(single, localSong(id = "f2", name = "失控", size = 6L * 1024 * 1024))
        val batchMsg = LocalAudioDeleter.buildDeleteConfirmMessage(batch)
        assertTrue(batchMsg.contains("2 个本地音频"))
        assertTrue(batchMsg.contains("10.0 MB"))

        assertEquals("已删除「譬如我」", LocalAudioDeleter.buildDeleteResultToast(listOf(single)))
        assertEquals("已删除 2 个本地音频", LocalAudioDeleter.buildDeleteResultToast(batch))
        assertEquals("删除本地音频失败，请检查文件权限", LocalAudioDeleter.buildDeleteResultToast(emptyList(), failedCount = 1))
    }

    @Test
    fun scanAndDeleteLocalAudioRemovesSidecarAndPurgesLibraryViaBridge() {
        val marker = createPlatformTempFile("gomusic_local_del", ".tmp")
        marker.delete()
        val rootDir = KmpFile("${marker.absolutePath}_dir").mkdirs()
        try {
            val musicDir = rootDir.child("Music").mkdirs()
            val audio = musicDir.child("周杰伦 - 晴天.flac").apply { writeText("fake-flac-payload") }
            val lrc = musicDir.child("周杰伦 - 晴天.lrc").apply { writeText("[00:01.00]故事的小黄花") }
            val keep = musicDir.child("林俊杰 - 江南.mp3").apply { writeText("keep-mp3") }

            val bridge = IosBridge(rootDir.absolutePath)
            val scannedArr = JSONObject(
                bridge.scanLocalAudioJson(JSONArray().put(musicDir.absolutePath).toString())
            ).getJSONArray("data")
            assertEquals(2, scannedArr.length())

            val qingtianObj = (0 until scannedArr.length())
                .map { scannedArr.getJSONObject(it) }
                .first { it.optString("name") == "晴天" }
            assertEquals("周杰伦", qingtianObj.optString("artist"))

            // 加入收藏与自建歌单，测试删除后联动清理
            bridge.toggleFavoriteJson(qingtianObj.toString())
            val col = JSONObject(
                bridge.createCollectionJson("我的本地", JSONArray().put(qingtianObj).toString())
            ).getJSONObject("data")
            val colId = col.optLong("id")
            assertEquals(1, JSONObject(bridge.favoritesJson()).getJSONArray("data").length())
            assertEquals(1, JSONObject(bridge.collectionSongsJson(colId)).getJSONArray("data").length())

            val delOutcome = JSONObject(
                bridge.deleteLocalSongsJson(JSONArray().put(qingtianObj).toString())
            ).getJSONObject("data")
            assertEquals(1, delOutcome.optInt("deletedCount"))
            assertFalse(audio.exists(), "音频文件应被永久删除")
            assertFalse(lrc.exists(), "同名 .lrc 应被联动删除")
            assertTrue(keep.exists(), "未选中文件必须保留")
            assertEquals(0, JSONObject(bridge.favoritesJson()).getJSONArray("data").length(), "收藏应被联动清理")
            assertEquals(0, JSONObject(bridge.collectionSongsJson(colId)).getJSONArray("data").length(), "歌单应被联动清理")
        } finally {
            runCatching { platformFileSystem.deleteRecursively(rootDir.path, mustExist = false) }
        }
    }

    @Test
    fun prunePlaybackQueueUpdatesIndexAndCurrentSongAccurately() {
        val s1 = localSong("1", "A")
        val s2 = localSong("2", "B")
        val s3 = localSong("3", "C")
        val queue = listOf(s1, s2, s3)

        val removeBefore = prunePlaybackQueue(queue, currentIndex = 1, currentSong = s2, removeKeys = setOf(s1.uniqueKey))
        assertEquals(listOf(s2, s3), removeBefore.queue)
        assertEquals(0, removeBefore.currentIndex)
        assertEquals(s2, removeBefore.currentSong)
        assertFalse(removeBefore.currentSongRemoved)
        assertEquals(1, removeBefore.removedCount)

        val removeCurrent = prunePlaybackQueue(queue, currentIndex = 1, currentSong = s2, removeKeys = setOf(s2.uniqueKey))
        assertEquals(listOf(s1, s3), removeCurrent.queue)
        assertEquals(1, removeCurrent.currentIndex)
        assertEquals(s3, removeCurrent.currentSong)
        assertTrue(removeCurrent.currentSongRemoved)

        val removeAll = prunePlaybackQueue(
            queue,
            currentIndex = 0,
            currentSong = s1,
            removeKeys = setOf(s1.uniqueKey, s2.uniqueKey, s3.uniqueKey),
        )
        assertTrue(removeAll.queue.isEmpty())
        assertEquals(-1, removeAll.currentIndex)
        assertNull(removeAll.currentSong)
        assertTrue(removeAll.currentSongRemoved)
        assertEquals(3, removeAll.removedCount)
    }

    @Test
    fun moveAndSortPlaybackQueueTrackCurrentSongWithoutMutatingOriginalList() {
        val a = localSong("1", "Charlie", artist = "Zoe", duration = 240)
        val b = localSong("2", "Alpha", artist = "Amy", duration = 180)
        val c = localSong("3", "Bravo", artist = "Bob", duration = 300)
        val d = localSong("4", "Delta", artist = "Dan", duration = 210)
        val original = listOf(a, b, c, d)

        val r1 = movePlaybackQueueItem(original, currentIndex = 1, fromIndex = 0, toIndex = 2)
        assertEquals(listOf(b, c, a, d), r1.queue)
        assertEquals(0, r1.currentIndex)
        assertSame(b, r1.queue[r1.currentIndex])

        val r2 = movePlaybackQueueItem(original, currentIndex = 1, fromIndex = 1, toIndex = 3)
        assertEquals(listOf(a, c, d, b), r2.queue)
        assertEquals(3, r2.currentIndex)
        assertSame(b, r2.queue[r2.currentIndex])

        val r3 = movePlaybackQueueItem(original, currentIndex = 1, fromIndex = 3, toIndex = 0)
        assertEquals(listOf(d, a, b, c), r3.queue)
        assertEquals(2, r3.currentIndex)
        assertSame(b, r3.queue[r3.currentIndex])

        val snapshot3 = listOf(a, b, c)
        val byName = sortPlaybackQueue(snapshot3, currentIndex = 0, order = PlaylistSortOrder.NAME_ASC)
        assertEquals(listOf(b, c, a), byName.queue)
        assertEquals(2, byName.currentIndex)
        assertSame(a, byName.queue[byName.currentIndex])

        val byDurDesc = sortPlaybackQueue(snapshot3, currentIndex = 1, order = PlaylistSortOrder.DURATION_DESC)
        assertEquals(listOf(c, a, b), byDurDesc.queue)
        assertEquals(2, byDurDesc.currentIndex)
        assertSame(b, byDurDesc.queue[byDurDesc.currentIndex])

        val shuffled = sortPlaybackQueue(snapshot3, currentIndex = 2, order = PlaylistSortOrder.SHUFFLE, random = Random(42))
        assertEquals(3, shuffled.queue.size)
        assertSame(c, shuffled.queue[shuffled.currentIndex])
        assertEquals(listOf(a, b, c), snapshot3)

        // Exact duplicate reference tracking
        val dup1 = localSong("dup", "SameSong", duration = 100)
        val other = localSong("other", "OtherSong", duration = 200)
        val dup2 = localSong("dup", "SameSong", duration = 100)
        val reversed = sortPlaybackQueue(listOf(dup1, other, dup2), currentIndex = 2, order = PlaylistSortOrder.REVERSE)
        assertEquals(0, reversed.currentIndex)
        assertSame(dup2, reversed.queue[reversed.currentIndex])
    }
}
