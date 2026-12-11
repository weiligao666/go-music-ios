package com.gomusicdl.shared

import com.gomusicdl.shared.engine.CryptoUtils
import com.gomusicdl.shared.engine.KugouProvider
import com.gomusicdl.shared.engine.KuwoProvider
import com.gomusicdl.shared.engine.NeteaseProvider
import com.gomusicdl.shared.engine.QqProvider
import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.ListeningSessionClock
import com.gomusicdl.shared.model.ListeningStats
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.PlatformListenStat
import com.gomusicdl.shared.model.PlatformListenSyncStatus
import com.gomusicdl.shared.model.formatListenDuration
import com.gomusicdl.shared.model.formatListenDurationDaysHint
import com.gomusicdl.shared.model.parseChineseDurationToSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ListeningStatsTest {

    @Test
    fun listeningStatsAccumulatesLocalAndFourPlatformsWithSwitchesAndManualOverride() {
        var stats = ListeningStats()
            .withLocalDelta(1800L, MusicSource.NETEASE.id, "2026-12-05")
            .withLocalDelta(600L, MusicSource.KUGOU.id, "2026-12-05")
            .withPlatformStat(
                PlatformListenStat(
                    sourceId = MusicSource.NETEASE.id,
                    syncedSeconds = 36_000L,
                    status = PlatformListenSyncStatus.SYNCED,
                )
            )
            .withPlatformStat(
                PlatformListenStat(
                    sourceId = MusicSource.KUGOU.id,
                    syncedSeconds = 72_000L,
                    status = PlatformListenSyncStatus.SYNCED,
                )
            )
            .withPlatformStat(
                PlatformListenStat(
                    sourceId = MusicSource.QQ.id,
                    syncedSeconds = 18_000L,
                    status = PlatformListenSyncStatus.SYNCED,
                )
            )
            .withManualPlatformSeconds(MusicSource.KUWO.id, 14_400L)

        assertEquals(2_400L, stats.localTotalSeconds)
        assertEquals(2_400L, stats.todaySecondsFor("2026-12-05"))
        assertEquals(0L, stats.todaySecondsFor("2026-12-06"))
        assertEquals(140_400L, stats.platformsTotalSeconds)
        assertEquals(142_800L, stats.grandTotalSeconds)

        stats = stats.withPlatformIncluded(MusicSource.QQ.id, false)
            .copy(includeLocalInTotal = false)
        assertEquals(122_400L, stats.grandTotalSeconds)

        stats = stats.withPlatformStat(
            PlatformListenStat(
                sourceId = MusicSource.KUWO.id,
                syncedSeconds = 0L,
                status = PlatformListenSyncStatus.UNSUPPORTED,
            )
        )
        assertEquals(14_400L, stats.platforms[MusicSource.KUWO.id]?.effectiveSeconds)
        assertTrue(stats.platforms[MusicSource.KUWO.id]?.isManualOverride == true)

        stats = stats.withManualPlatformSeconds(MusicSource.KUWO.id, -1L)
        assertEquals(0L, stats.platforms[MusicSource.KUWO.id]?.effectiveSeconds)

        stats = stats.withLocalDelta(120L, MusicSource.QQ.id, "2026-12-06")
        assertEquals(2_520L, stats.localTotalSeconds)
        assertEquals(120L, stats.todaySecondsFor("2026-12-06"))
    }

    @Test
    fun listeningSessionClockCountsOnlyActivePlaybackAndPreservesRemainders() {
        val clock = ListeningSessionClock()
        assertNull(clock.onState(isPlaying = true, sourceId = "netease", elapsedRealtimeMs = 1_000L))
        assertNull(clock.onState(isPlaying = true, sourceId = "netease", elapsedRealtimeMs = 1_700L))
        assertEquals("netease" to 1L, clock.onState(isPlaying = true, sourceId = "netease", elapsedRealtimeMs = 2_500L))
        assertEquals("netease" to 1L, clock.onState(isPlaying = false, sourceId = "netease", elapsedRealtimeMs = 3_100L))
        assertNull(clock.onState(isPlaying = true, sourceId = "netease", elapsedRealtimeMs = 603_100L))
        assertEquals("netease" to 5L, clock.onState(isPlaying = true, sourceId = "kugou", elapsedRealtimeMs = 608_100L))
        assertEquals("kugou" to 3L, clock.onState(isPlaying = false, sourceId = "kugou", elapsedRealtimeMs = 611_100L))
    }

    @Test
    fun formattersAndChineseDurationParserWorkCorrectly() {
        assertEquals("0 分钟", formatListenDuration(0L))
        assertEquals("45 秒", formatListenDuration(45L))
        assertEquals("12 分钟", formatListenDuration(12 * 60L))
        assertEquals("3 小时 15 分钟", formatListenDuration(3 * 3600L + 15 * 60L))
        assertEquals("约 2.5 天", formatListenDurationDaysHint(60 * 3600L))
        assertEquals("", formatListenDurationDaysHint(12 * 3600L))

        assertEquals(128 * 3600L + 30 * 60L, parseChineseDurationToSeconds("累计听歌 128 小时 30 分钟"))
        assertEquals(3560 * 60L, parseChineseDurationToSeconds("已听 3,560 分钟"))
        assertEquals(45_000L, parseChineseDurationToSeconds("12.5小时"))
        assertNull(parseChineseDurationToSeconds("暂无听歌记录"))
    }

    @Test
    fun kugouRawRsaEncryptLiteProduces256CharUppercaseHex() {
        val cipher = CryptoUtils.kugouRawRsaEncryptLite("""{"clienttime":1700000000,"userid":123456}""")
        assertEquals(256, cipher.length)
        assertTrue(cipher.all { it in '0'..'9' || it in 'A'..'F' })
        assertEquals(cipher, CryptoUtils.kugouRawRsaEncryptLite("""{"clienttime":1700000000,"userid":123456}"""))
    }

    @Test
    fun neteaseListenStatParserHandlesTotalAndYearFallback() {
        val provider = NeteaseProvider()
        val totalJson = JSONObject("""{"code":200,"data":{"totalDuration":54000}}""")
        val detailJson = JSONObject("""{"code":200,"level":8,"listenSongs":3210,"profile":{"nickname":"云村听友"}}""")
        val synced = provider.parseNeteaseListenStatJson(totalJson, null, detailJson, nowMs = 1000L)
        assertEquals(PlatformListenSyncStatus.SYNCED, synced.status)
        assertEquals(54_000L, synced.syncedSeconds)
        assertEquals(3210L, synced.listenSongsCount)
        assertEquals("Lv.8", synced.levelText)
        assertEquals("云村听友", synced.accountName)

        val emptyTotal = JSONObject("""{"code":200,"data":{"totalDuration":0}}""")
        val yearReport = JSONObject("""{"code":200,"data":{"yearItems":[{"year":2024,"playDuration":10000},{"year":2025,"playDuration":25000}]}}""")
        val fallback = provider.parseNeteaseListenStatJson(emptyTotal, yearReport, detailJson, nowMs = 1000L)
        assertEquals(PlatformListenSyncStatus.SYNCED, fallback.status)
        assertEquals(35_000L, fallback.syncedSeconds)
    }

    @Test
    fun kugouGradeInfoParserExtractsTotalSecondsAndLevel() {
        val provider = KugouProvider()
        val okJson = """{"status":1,"error_code":0,"data":{"d_sec":198720,"p_grade":7,"p_current_point":5500}}"""
        val stat = provider.parseKugouGradeInfoJson(okJson, userId = "88888", nowMs = 2000L)
        assertEquals(PlatformListenSyncStatus.SYNCED, stat.status)
        assertEquals(198_720L, stat.syncedSeconds)
        assertEquals("Lv.7", stat.levelText)
        assertEquals("酷狗 88888", stat.accountName)

        val expired = provider.parseKugouGradeInfoJson("""{"status":0,"error_code":20018,"error":"token expired"}""", "88888", 2000L)
        assertEquals(PlatformListenSyncStatus.NEED_LOGIN, expired.status)
    }

    @Test
    fun qqListenStatParserHandlesDirectDetailReportTextAndPartialRejection() {
        val provider = QqProvider()
        val directJson = """{"code":0,"listenDetail":{"code":0,"data":{"total_time":90000}},"profileReport":{"code":0,"data":{"UserInfoCard":{"NickName":"企鹅听友"}}}}"""
        val direct = provider.parseQqListenStatJson(directJson, null, uin = "10001", nowMs = 3000L)
        assertEquals(PlatformListenSyncStatus.SYNCED, direct.status)
        assertEquals(90_000L, direct.syncedSeconds)
        assertEquals("企鹅听友", direct.accountName)

        val textReportJson = """{"code":0,"listenDetail":{"code":10007},"profileReport":{"code":0,"data":{"UserInfoCard":{"NickName":"企鹅听友"},"ListeningReport":{"Report":[{"title":"累计听歌 42 小时 15 分钟"}]}}}}"""
        val fromText = provider.parseQqListenStatJson(textReportJson, null, uin = "10001", nowMs = 3000L)
        assertEquals(PlatformListenSyncStatus.SYNCED, fromText.status)
        assertEquals(42 * 3600L + 15 * 60L, fromText.syncedSeconds)

        val partialJson = """{"code":0,"listenDetail":{"code":10007},"profileReport":{"code":0,"data":{"UserInfoCard":{"NickName":"企鹅听友"},"ListeningReport":{"Report":[]}}}}"""
        val partial = provider.parseQqListenStatJson(partialJson, null, uin = "10001", nowMs = 3000L)
        assertEquals(PlatformListenSyncStatus.PARTIAL, partial.status)
        assertEquals(0L, partial.syncedSeconds)
        assertEquals("企鹅听友", partial.accountName)
    }

    @Test
    fun kuwoListenStatParserHandlesSyncedAndHonestUnsupportedFallback() {
        val provider = KuwoProvider()
        val synced = provider.parseKuwoListenStatJson(
            userInfoRaw = """{"code":200,"data":{"nickname":"酷我老友","totalListenTime":43200}}""",
            signListRaw = null,
            uid = "999",
            nowMs = 4000L,
        )
        assertEquals(PlatformListenSyncStatus.SYNCED, synced.status)
        assertEquals(43_200L, synced.syncedSeconds)
        assertEquals("酷我老友", synced.accountName)

        val unsupported = provider.parseKuwoListenStatJson(
            userInfoRaw = """{"code":200,"data":{"nickname":"酷我老友"}}""",
            signListRaw = null,
            uid = "999",
            nowMs = 4000L,
        )
        assertEquals(PlatformListenSyncStatus.UNSUPPORTED, unsupported.status)
        assertEquals(0L, unsupported.syncedSeconds)
        assertEquals("酷我老友", unsupported.accountName)
    }
}
