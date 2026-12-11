package com.gomusicdl.shared

import com.gomusicdl.shared.engine.heartTrackKey
import com.gomusicdl.shared.engine.recommendHeartTracks
import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.DesktopLyricsCardStep
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.PlayMode
import com.gomusicdl.shared.model.PlaylistSortOrder
import com.gomusicdl.shared.model.PlaylistSorter
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.player.DesktopLyricsCycle
import com.gomusicdl.shared.player.HeartQueue
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlaylistAndHeartTest {

    private fun song(
        id: String,
        name: String = id,
        artist: String = "Artist",
        album: String = "",
        albumId: String = "",
        duration: Int = 180,
        source: String = "netease",
        isVip: Boolean = false,
    ) = Song(
        id = id,
        name = name,
        artist = artist,
        album = album,
        albumId = albumId,
        duration = duration,
        source = source,
        isVip = isVip,
    )

    @Test
    fun sortsByNameArtistAlbumDurationSourceAndReverse() {
        val s1 = song("1", "晴天", artist = "周杰伦", album = "叶惠美", duration = 269, source = "qq")
        val s2 = song("2", "爱在西元前", artist = "周杰伦", album = "范特西", duration = 234, source = "netease")
        val s3 = song("3", "Blue", artist = "", album = "", duration = 0, source = "kugou")
        val s4 = song("4", "夜曲", artist = "阿杜", album = "十一月的萧邦", duration = 226, source = "netease")
        val list = listOf(s1, s2, s3, s4)

        val byNameAsc = PlaylistSorter.sort(list, PlaylistSortOrder.NAME_ASC).map { it.id }
        assertEquals(listOf("3", "2", "1", "4"), byNameAsc)

        val byNameDesc = PlaylistSorter.sort(list, PlaylistSortOrder.NAME_DESC).map { it.id }
        assertEquals(listOf("4", "1", "2", "3"), byNameDesc)

        val byArtist = PlaylistSorter.sort(list, PlaylistSortOrder.ARTIST_ASC).map { it.id }
        assertEquals("3", byArtist.last())
        assertEquals("4", byArtist.first())

        val byDurAsc = PlaylistSorter.sort(list, PlaylistSortOrder.DURATION_ASC).map { it.id }
        assertEquals(listOf("4", "2", "1", "3"), byDurAsc)

        val byDurDesc = PlaylistSorter.sort(list, PlaylistSortOrder.DURATION_DESC).map { it.id }
        assertEquals(listOf("1", "2", "4", "3"), byDurDesc)

        assertEquals(listOf("4", "3", "2", "1"), PlaylistSorter.sort(list, PlaylistSortOrder.REVERSE).map { it.id })

        val shuffled = PlaylistSorter.sort(list, PlaylistSortOrder.SHUFFLE, Random(42)).map { it.id }
        assertEquals(list.map { it.id }.toSet(), shuffled.toSet())
        assertNotEquals(list.map { it.id }, shuffled)
    }

    @Test
    fun movesItemsAndGeneratesStableUniqueRowKeys() {
        val a = song("a", "A")
        val b = song("b", "B")
        val c = song("c", "C")
        val list = listOf(a, b, c)

        assertEquals(listOf(b, a, c), PlaylistSorter.moveItem(list, 0, 1))
        assertEquals(listOf(c, a, b), PlaylistSorter.moveToTop(list, 2))
        assertEquals(list, PlaylistSorter.moveItem(list, -1, 1))
        assertEquals(list, PlaylistSorter.moveItem(list, 1, 1))

        val dupKeys = PlaylistSorter.stableRowKeys(listOf(a, b, a))
        assertEquals(listOf("netease::a#1", "netease::b#1", "netease::a#2"), dupKeys)
    }

    @Test
    fun heartQueueReplacesUnplayedAndRestoresHandoff() {
        val played = song("played")
        val current = song("current")
        val planned = song("planned")
        val manual = song("manual")
        val suggested = song("suggested")
        val original = listOf(played, current, planned)
        val withManual = listOf(played, current, manual, planned)
        val session = HeartQueue(original, 1, PlayMode.ORDER)
        session.preferredNext += manual.uniqueKey
        assertSame(withManual, session.enqueueAfterCurrent(withManual, 1, emptyList()))
        assertFalse(session.appliedRecommendations)
        assertEquals(listOf(played, current, manual, suggested), session.enqueueAfterCurrent(withManual, 1, listOf(suggested, suggested, current)))
        assertTrue(session.appliedRecommendations)
        assertEquals(setOf(suggested.uniqueKey), session.recommendations)
        assertEquals(original to 1, session.restore(current))

        val next = song("next")
        val a = song("a")
        val b = song("b")
        val c = song("c")
        val session2 = HeartQueue(listOf(current, next), 0, PlayMode.SHUFFLE)
        val first = session2.enqueueAfterCurrent(listOf(current, next), 0, listOf(a, b))
        assertEquals(listOf(current, a, b, c), session2.enqueueAfterCurrent(first, 1, listOf(b, c)))
        assertEquals(listOf(current, a, next) to 1, session2.restore(a))
        assertEquals(listOf(current, next) to 1, session2.restore(next))
    }

    @Test
    fun heartRecommendationsNormalizeCreditsFilterBlockedAndDiversify() = runTest {
        val settings = AppSettings(selectedSearchSources = setOf("netease", "kuwo"))
        val a = song("1", name = "Ｈｅｌｌｏ World", artist = "B / A", source = "netease")
        val b = song("x9", name = "hello world", artist = "A、B", source = "kuwo")
        assertEquals(heartTrackKey(a), heartTrackKey(b))
        val c = song("2", name = "Hello World", artist = "未知歌手")
        val d = song("3", name = "Hello World", artist = "")
        assertNotEquals(heartTrackKey(c), heartTrackKey(d))
        assertEquals("source:netease::2", heartTrackKey(c))

        val seed = song("100", name = "Seed", artist = "A")
        val recent = song("r1", name = "Recent", artist = "C")
        val native = listOf(
            song("n1", name = "N1", artist = "Z"),
            song("n2", name = "Seed", artist = "A", source = "kuwo"),
            song("n3", name = "Recent", artist = "C"),
            song("n4", name = "Vip", artist = "Y", isVip = true),
            song("n5", name = "N1", artist = "Z", source = "kuwo"),
        )
        var searched = false
        val result = recommendHeartTracks(
            seed, emptyList(), listOf(recent), settings, emptyList(), 3,
            related = { source, id, _ -> assertEquals(MusicSource.NETEASE, source); assertEquals("100", id); native },
            search = { _, _, _ -> searched = true; listOf(song("s1", name = "S1", artist = "A", source = "kuwo")) },
        )
        assertTrue(searched)
        assertEquals(listOf("n1", "s1"), result.map { it.id })

        // Path credits must never leak into search queries
        val pathSeed = song("9", name = "Local", artist = "C:\\Music\\file.mp3", source = "kuwo")
        var pathSearched = false
        val pathRes = recommendHeartTracks(
            pathSeed, emptyList(), emptyList(), settings, emptyList(), 5,
            related = { _, _, _ -> error("boom") },
            search = { _, _, _ -> pathSearched = true; emptyList() },
        )
        assertTrue(pathRes.isEmpty())
        assertFalse(pathSearched)
    }

    @Test
    fun desktopLyricsCycleTransitionsCleanly() {
        var settings = AppSettings()
        assertEquals(DesktopLyricsCardStep.HIDDEN, settings.desktopLyricsCardStep)
        repeat(2) {
            settings = DesktopLyricsCycle.normalize(settings, DesktopLyricsCycle.applyCardTap(settings))
            assertEquals(DesktopLyricsCardStep.SHOWN, settings.desktopLyricsCardStep)
            settings = DesktopLyricsCycle.normalize(settings, DesktopLyricsCycle.applyCardTap(settings))
            assertEquals(DesktopLyricsCardStep.LOCKED, settings.desktopLyricsCardStep)
            settings = DesktopLyricsCycle.normalize(settings, DesktopLyricsCycle.applyCardTap(settings))
            assertEquals(DesktopLyricsCardStep.UNLOCKED, settings.desktopLyricsCardStep)
            settings = DesktopLyricsCycle.normalize(settings, DesktopLyricsCycle.applyCardTap(settings))
            assertEquals(DesktopLyricsCardStep.HIDDEN, settings.desktopLyricsCardStep)
        }
    }
}
