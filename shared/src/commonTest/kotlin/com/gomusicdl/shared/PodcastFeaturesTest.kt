package com.gomusicdl.shared

import com.gomusicdl.shared.engine.BilingualLyricTranslator
import com.gomusicdl.shared.engine.LyricParser
import com.gomusicdl.shared.engine.PodcastProvider
import com.gomusicdl.shared.engine.SourceCircuitBreaker
import com.gomusicdl.shared.engine.TedPodcastResolver
import com.gomusicdl.shared.model.LyricLine
import com.gomusicdl.shared.model.LyricSecondaryMode
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.Song
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PodcastFeaturesTest {

    @Test
    fun srtSubtitlesConvertToSyncedLyricsWithHtmlStripped() {
        val srt = """
            1
            00:00:01,500 --> 00:00:04,200
            <i>Welcome to</i> 6 Minute English!

            2
            00:00:04,500 --> 00:00:08,000
            Today we're talking about
            running &amp; endurance.
        """.trimIndent()

        val parsed = LyricParser.parsePodcastTranscript(srt, "application/srt")
        assertEquals(2, parsed.lines.size)
        assertEquals(1_500L, parsed.lines[0].startMs)
        assertEquals(4_200L, parsed.lines[0].endMs)
        assertEquals("Welcome to 6 Minute English!", parsed.lines[0].text)
        assertEquals(4_500L, parsed.lines[1].startMs)
        assertEquals("Today we're talking about running & endurance.", parsed.lines[1].text)
        assertTrue(parsed.rawLrc.contains("[00:01.50]Welcome to 6 Minute English!"))
    }

    @Test
    fun webVttSubtitlesHandleVoiceTagsAndShortTimestamps() {
        val vtt = """
            WEBVTT

            NOTE auto-generated captions

            00:02.000 --> 00:05.500
            <v Neil>Hello. This is 6 Minute English from BBC Learning English.</v>

            01:02:03.250 --> 01:02:07.750
            <v Beth>I'm Beth, and today we explore AI podcasts.</v>
        """.trimIndent()

        val parsed = LyricParser.parsePodcastTranscript(vtt, "text/vtt")
        assertEquals(2, parsed.lines.size)
        assertEquals(2_000L, parsed.lines[0].startMs)
        assertEquals("Neil: Hello. This is 6 Minute English from BBC Learning English.", parsed.lines[0].text)
        assertEquals(3_723_250L, parsed.lines[1].startMs)
        assertEquals("Beth: I'm Beth, and today we explore AI podcasts.", parsed.lines[1].text)
    }

    @Test
    fun podcastJsonTranscriptParsesSegmentsAndSpeakers() {
        val json = """
            {
              "version": "1.0.0",
              "segments": [
                {"speaker": "Host", "startTime": 1.25, "endTime": 4.5, "body": "Let's warm up your ears."},
                {"speaker": "Guest", "startTime": 5.0, "endTime": 9.2, "body": "Sounds great!"}
              ]
            }
        """.trimIndent()

        val parsed = LyricParser.parsePodcastTranscript(json, "application/json")
        assertEquals(2, parsed.lines.size)
        assertEquals(1_250L, parsed.lines[0].startMs)
        assertEquals("Host: Let's warm up your ears.", parsed.lines[0].text)
        assertEquals(5_000L, parsed.lines[1].startMs)
        assertEquals("Guest: Sounds great!", parsed.lines[1].text)
    }

    @Test
    fun plainShowNotesExtractTimestampsOrStaticSentences() {
        val withChapters = """
            <p>Episode topics:</p>
            <p>00:00 Intro &amp; warm up</p>
            <p>(02:30) Key vocabulary breakdown</p>
            <p>10:15 Listener Q&amp;A</p>
        """.trimIndent()
        val chapterLyrics = LyricParser.parsePlainTextAsLyrics(withChapters, durationSec = 900)
        assertEquals(3, chapterLyrics.lines.size)
        assertEquals(0L, chapterLyrics.lines[0].startMs)
        assertEquals("Intro & warm up", chapterLyrics.lines[0].text)
        assertEquals(150_000L, chapterLyrics.lines[1].startMs)
        assertEquals(615_000L, chapterLyrics.lines[2].startMs)
        assertTrue(chapterLyrics.isTimed)

        val plainOnly = "<p>First sentence for listening practice. Second sentence with useful idioms!</p>"
        val untimed = LyricParser.parsePlainTextAsLyrics(plainOnly, durationSec = 60)
        assertTrue(untimed.lines.isNotEmpty())
        assertTrue(untimed.lines.first().text.contains("First sentence"))
        assertFalse(untimed.isTimed)
        assertEquals(-1, untimed.activeLineIndex(15_000L))
        assertEquals("", untimed.rawLrc)
    }

    @Test
    fun rssFeedParserExtractsEpisodesDurationsAndPreferredTranscript() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:podcast="https://podcastindex.org/namespace/1.0">
              <channel>
                <title>Daily English Lab</title>
                <itunes:author>Coach Alex</itunes:author>
                <description><![CDATA[Practice English listening on the run & stay sharp.]]></description>
                <itunes:image href="https://example.com/show.jpg" />
                <item>
                  <title><![CDATA[Episode 1: Running &amp; Rhythm]]></title>
                  <guid>ep-001</guid>
                  <pubDate>Mon, 21 Dec 2026 08:00:00 GMT</pubDate>
                  <itunes:duration>06:15</itunes:duration>
                  <enclosure url="https://cdn.example.com/ep1.mp3?src=rss" length="4500000" type="audio/mpeg" />
                  <podcast:transcript url="https://cdn.example.com/ep1.html" type="text/html" />
                  <podcast:transcript url="https://cdn.example.com/ep1.vtt" type="text/vtt" />
                  <podcast:transcript url="https://cdn.example.com/ep1.srt" type="application/srt" />
                  <description>Short notes for episode 1.</description>
                </item>
                <item>
                  <title>Episode 2: Long Talk</title>
                  <itunes:duration>1:02:05</itunes:duration>
                  <enclosure url="https://cdn.example.com/ep2.m4a" length="12000000" type="audio/mp4" />
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val result = PodcastProvider.parseRssFeed(xml, "https://example.com/feed.xml")
        assertNotNull(result)
        val (playlist, songs) = result
        assertEquals("Daily English Lab", playlist.name)
        assertEquals("Coach Alex", playlist.creator)
        assertEquals("https://example.com/show.jpg", playlist.cover)
        assertEquals(MusicSource.PODCAST.id, playlist.source)
        assertEquals(2, songs.size)

        val ep1 = songs[0]
        assertEquals("Episode 1: Running & Rhythm", ep1.name)
        assertEquals(375, ep1.duration)
        assertEquals("mp3", ep1.ext)
        assertEquals("https://cdn.example.com/ep1.mp3?src=rss", ep1.url)
        assertEquals("https://cdn.example.com/ep1.srt", ep1.extra[PodcastProvider.EXTRA_TRANSCRIPT_URL])
        assertEquals("application/srt", ep1.extra[PodcastProvider.EXTRA_TRANSCRIPT_TYPE])

        val ep2 = songs[1]
        assertEquals(3_725, ep2.duration)
        assertEquals("m4a", ep2.ext)
    }

    @Test
    fun curatedCatalogAndUrlDetectionAndTrackerUnwrappingAreValid() {
        assertTrue(PodcastProvider.CURATED_PODCASTS.size >= 15)
        val ids = PodcastProvider.CURATED_PODCASTS.map { it.id }.toSet()
        assertEquals(PodcastProvider.CURATED_PODCASTS.size, ids.size)
        PodcastProvider.CURATED_PODCASTS.forEach { p ->
            assertTrue(p.feedUrl.startsWith("https://"), "${p.id} feedUrl must be https")
            assertTrue(p.cover.startsWith("https://"), "${p.id} cover must be https")
        }

        assertEquals(
            "262026947",
            PodcastProvider.extractApplePodcastId("https://podcasts.apple.com/us/podcast/6-minute-english/id262026947"),
        )
        assertTrue(PodcastProvider.looksLikePodcastUrl("https://feeds.npr.org/510318/podcast.xml"))
        assertTrue(PodcastProvider.looksLikePodcastUrl("https://podcasts.files.bbci.co.uk/p02pc9tn.rss"))
        assertTrue(PodcastProvider.looksLikePodcastUrl("https://podcasts.apple.com/gb/podcast/ted-talks-daily/id160904630"))
        assertFalse(PodcastProvider.looksLikePodcastUrl("https://music.163.com/#/song?id=123456"))

        assertEquals(
            "https://api.spreaker.com/download/episode/77201470/23_12_2026greenmp3.mp3",
            PodcastProvider.unwrapPodcastTrackingUrl(
                "https://dts.podtrac.com/redirect.mp3/op3.dev/e/adbarker.com/stream/K1GF85x8/api.spreaker.com/download/episode/77201470/23_12_2026greenmp3.mp3"
            ),
        )
        assertEquals(
            "https://nyt.simplecastaudio.com/3e43d072/audio/128/default.mp3",
            PodcastProvider.unwrapPodcastTrackingUrl(
                "https://dts.podtrac.com/redirect.mp3/pdst.fm/e/pfx.vpixl.com/6qj4J/pscrb.fm/rss/p/nyt.simplecastaudio.com/3e43d072/audio/128/default.mp3"
            ),
        )
    }

    @Test
    fun bilingualLyricTranslatorDetectsEnglishAndPopulatesChineseTranslations() = runTest {
        val englishLyrics = ParsedLyrics(
            lines = listOf(
                LyricLine(0L, 4_000L, "Welcome to today's English listening episode."),
                LyricLine(4_000L, 9_000L, "Running while listening helps build natural fluency."),
            )
        )
        assertTrue(BilingualLyricTranslator.needsChineseTranslation(englishLyrics.lines))

        val chineseLyrics = ParsedLyrics(
            lines = listOf(
                LyricLine(0L, 4_000L, "其实我的执着依然执着"),
                LyricLine(4_000L, 8_000L, "与你无关泪自行吸收"),
            )
        )
        assertFalse(BilingualLyricTranslator.needsChineseTranslation(chineseLyrics.lines))

        val translated = BilingualLyricTranslator.ensureChineseTranslation(
            lyrics = englishLyrics,
            cacheId = "kmp_unit_test_bilingual_1",
            translator = { list ->
                listOf("欢迎收听今天的英语听力节目。", "边跑步边听有助于培养自然语感。").take(list.size)
            },
        )
        assertEquals("欢迎收听今天的英语听力节目。", translated.lines[0].translation)
        assertEquals("边跑步边听有助于培养自然语感。", translated.lines[1].translation)
        assertFalse(BilingualLyricTranslator.needsChineseTranslation(translated.lines))
        assertTrue(translated.rawLrc.contains("[00:00.00]Welcome to today's English listening episode."))
        assertTrue(translated.rawLrc.contains("[00:00.00]欢迎收听今天的英语听力节目。"))

        val googleJson = """[[["欢迎收听播客。\n","Welcome.\n",null,null,3],["开始练习吧。","Let's practice.",null,null,3]],null,"en"]"""
        assertEquals(
            listOf("欢迎收听播客。", "开始练习吧。"),
            BilingualLyricTranslator.parseGoogleSingleResponse(googleJson, 2),
        )
        val youdaoHtml = """<html><body><ul id="translateResult"><li>[1] 欢迎收听播客。 【2】 开始练习吧。</li></ul></body></html>"""
        assertEquals(
            listOf("欢迎收听播客。", "开始练习吧。"),
            BilingualLyricTranslator.parseYoudaoMarkedHtml(youdaoHtml, 2),
        )
    }

    @Test
    fun cdataBoilerplateVoaAndSecondaryModeFallbackWorkAsExpected() {
        val rawNotes = """
            <![CDATA[<p>Today we explore why consistency beats intensity when learning English. You only need fifteen minutes a day during your morning run!</p>
            <p>Learn more about your ad choices. Visit megaphone.fm/adchoices</p>
            <p>https://example.com/sponsor-link</p>]]>
        """.trimIndent()
        val parsed = LyricParser.parsePlainTextAsLyrics(rawNotes, durationSec = 40)
        assertEquals(2, parsed.lines.size)
        assertEquals("Today we explore why consistency beats intensity when learning English.", parsed.lines[0].text)
        assertEquals("You only need fifteen minutes a day during your morning run!", parsed.lines[1].text)

        val html = """
            <div class="wsw">
              <p>The Brooklyn Bridge connects Manhattan and Brooklyn across the East River in New York City.</p>
              <p>Millions of commuters and runners cross the historic bridge every single year.</p>
              <p>Words in This Story</p>
              <p>commuter - n. a person who travels some distance to work on a regular basis</p>
            </div>
        """.trimIndent()
        val extracted = PodcastProvider.extractVoaArticleParagraphs(html)
        assertTrue(extracted.contains("Brooklyn Bridge connects Manhattan"))
        assertTrue(extracted.contains("Millions of commuters and runners"))
        assertFalse(extracted.contains("Words in This Story"))

        assertEquals(
            LyricSecondaryMode.TRANSLATION,
            LyricSecondaryMode.ROMAJI.resolveEffective(hasTranslation = true, hasRomaji = false),
        )
        assertEquals(
            LyricSecondaryMode.OFF,
            LyricSecondaryMode.OFF.resolveEffective(hasTranslation = true, hasRomaji = false),
        )
    }

    @Test
    fun tedOfficialResolverBilingualVttMergeAndCircuitBreakerWorkAccurately() {
        val sampleHtml = """
            <html><head></head><body>
            <script id="__NEXT_DATA__" type="application/json">
            {"props":{"pageProps":{"videoData":{"id":"178768","duration":568,"title":"The wildlife sanctuary"}}}}
            </script>
            <script>var hls = "https://hls.ted.com/project_masters/11709/manifest.m3u8";</script>
            </body></html>
        """.trimIndent()
        val meta = TedPodcastResolver.extractTalkMetadataFromHtml(sampleHtml)
        assertNotNull(meta)
        assertEquals("178768", meta.first)
        assertEquals("https://hls.ted.com/project_masters/11709/manifest.m3u8", meta.second)
        assertEquals(568, meta.third)

        val manifest = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio0",NAME="low",LANGUAGE="en",DEFAULT=NO,URI="index-f5-a1.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio0",NAME="medium",LANGUAGE="en",DEFAULT=YES,URI="index-f8-a1.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio0",NAME="high",LANGUAGE="en",DEFAULT=NO,URI="index-f12-a1.m3u8"
        """.trimIndent()
        assertEquals(
            "https://hls.ted.com/project_masters/11709/index-f12-a1.m3u8",
            TedPodcastResolver.pickAudioPlaylistUrlFromManifest(
                manifest,
                "https://hls.ted.com/project_masters/11709/manifest.m3u8",
            ),
        )

        val slugs = TedPodcastResolver.buildSlugCandidateUrls(
            "Is luck random — or can you cultivate it? | Christian Busch (re-release)"
        )
        assertTrue(
            slugs.contains("https://www.ted.com/talks/christian_busch_is_luck_random_or_can_you_cultivate_it")
        )

        val enVtt = """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000

            00:00:00.664 --> 00:00:02.966
            So my mission is to use the internet

            00:00:03.000 --> 00:00:05.702
            to build our next generation of conservationists.
        """.trimIndent()
        val zhVtt = """
            WEBVTT

            00:00:00.664 --> 00:00:02.966
            因此，我的使命是利用互联网

            00:00:03.000 --> 00:00:05.702
            培养下一代的环保主义者。
        """.trimIndent()
        val merged = LyricParser.mergeBilingualTimedLines(
            LyricParser.parseWebVtt(enVtt),
            LyricParser.parseWebVtt(zhVtt),
        )
        assertEquals(2, merged.size)
        assertEquals("So my mission is to use the internet", merged[0].text)
        assertEquals("因此，我的使命是利用互联网", merged[0].translation)
        assertEquals("培养下一代的环保主义者。", merged[1].translation)

        val cb = SourceCircuitBreaker(failureThreshold = 2)
        repeat(5) { cb.recordFailure(MusicSource.PODCAST, "timeout") }
        assertTrue(cb.allowRequest(MusicSource.PODCAST, isExplicitSingleSource = false))

        val syncedCategory = PodcastProvider().getCategoryPlaylists("synced", page = 1, limit = 20)
        assertTrue(syncedCategory.size >= 5)
        assertTrue(syncedCategory.any { it.name.contains("TED Talks Daily") })
        assertTrue(TedPodcastResolver.isTedEpisode(Song(id = "1", name = "Talk", artist = "TED", source = "podcast")))
    }
}
