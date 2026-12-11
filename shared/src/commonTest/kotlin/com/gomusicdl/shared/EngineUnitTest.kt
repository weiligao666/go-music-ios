package com.gomusicdl.shared

import com.gomusicdl.shared.data.AudioMetadataTagger
import com.gomusicdl.shared.data.AudioTagMetadata
import com.gomusicdl.shared.engine.CryptoUtils
import com.gomusicdl.shared.engine.KugouProvider
import com.gomusicdl.shared.engine.KuwoProvider
import com.gomusicdl.shared.engine.LyricParser
import com.gomusicdl.shared.engine.MusicAggregator
import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.platform.ByteEncoding
import com.gomusicdl.shared.platform.KmpFile
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EngineUnitTest {

    @Test
    fun testNeteaseWeApiAndEApiEncryption() {
        val (params, encSecKey) = CryptoUtils.neteaseEncryptWeApi("""{"id":"123"}""")
        assertTrue(params.isNotBlank())
        assertEquals(256, encSecKey.length)

        val eapi = CryptoUtils.neteaseEncryptEApi("/eapi/cloudsearch/pc", """{"s":"test","type":1}""")
        assertTrue(eapi.length >= 64)
        assertTrue(eapi.all { it in '0'..'9' || it in 'a'..'f' })
        // Full URL path extraction produces identical EAPI payload as bare path
        val eapiFromUrl = CryptoUtils.neteaseEncryptEApi(
            "https://interface3.music.163.com/eapi/cloudsearch/pc?foo=bar",
            """{"s":"test","type":1}""",
        )
        assertEquals(eapi, eapiFromUrl)
    }

    @Test
    fun testQqAndKugouSignatures() {
        assertTrue(CryptoUtils.qqHash33("test_qrsig") > 0)
        assertTrue(CryptoUtils.qqGtk33("test_pskey") > 0)
        val sign = CryptoUtils.kugouSignWeb(mapOf("appid" to "1001", "mid" to "123"))
        assertEquals(32, sign.length)
        val mid = CryptoUtils.kugouCalculateMid("00000000-0000-0000-0000-000000000000")
        assertTrue(mid.all { it.isDigit() })
    }

    @Test
    fun testLyricParserLrcAndYrc() {
        val lrc = """
            [00:01.50]Hello world
            [00:01.50]你好世界
            [00:05.00]Second line
        """.trimIndent()
        val parsed = LyricParser.parseAuto(lrc)
        assertEquals(2, parsed.lines.size)
        assertEquals("Hello world", parsed.lines[0].text)
        assertEquals("你好世界", parsed.lines[0].translation)
        assertEquals(0, parsed.activeLineIndex(2000L))
        assertEquals(1, parsed.activeLineIndex(5500L))

        val yrc = "[1000,3000](1000,1500,0)Hel(2500,1500,0)lo"
        val yrcLines = LyricParser.parseYrc(yrc)
        assertEquals(1, yrcLines.size)
        assertEquals("Hello", yrcLines[0].text)
        assertEquals(2, yrcLines[0].words.size)
    }

    @Test
    fun testLinkDetectionAndModels() {
        val agg = MusicAggregator()
        assertTrue(agg.looksLikeLink("https://music.163.com/#/song?id=186016"))
        assertTrue(agg.looksLikeLink("分享单曲 https://163cn.tv/abc123"))
        assertTrue(agg.looksLikeLink("BV1xx411c7mD"))
        assertFalse(agg.looksLikeLink("周杰伦 晴天"))
        assertEquals(AudioQuality.LOSSLESS, AudioQuality.normalize("flac"))
        assertEquals(12, MusicSource.onlineSources.size)
    }

    @Test
    fun testMp3Id3v2MetadataEmbeddingPreservesAudio() {
        val tmpIn = KmpFile.createTempFile("test_in_", ".mp3")
        val tmpOut = KmpFile.createTempFile("test_out_", ".mp3")
        try {
            val oldTagPayload = ByteArray(16) { 0x41 }
            val audioPayload = ByteArray(128) { i ->
                if (i == 0) 0xFF.toByte() else if (i == 1) 0xFB.toByte() else (i and 0xFF).toByte()
            }
            val initial = Buffer().apply {
                write(ByteEncoding.encodeAscii("ID3"))
                write(byteArrayOf(3, 0, 0, 0, 0, 0, 16))
                write(oldTagPayload)
                write(audioPayload)
            }.readByteArray()
            tmpIn.writeBytes(initial)

            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
            val ok = AudioMetadataTagger.embedMetadata(
                inputFile = tmpIn,
                outputFile = tmpOut,
                ext = "mp3",
                meta = AudioTagMetadata(
                    title = "晴天",
                    artist = "周杰伦",
                    album = "叶惠美",
                    lyrics = "[00:01.00]故事的小黄花",
                    coverBytes = fakeJpeg,
                    coverMime = "image/jpeg",
                ),
            )
            assertTrue(ok)
            val result = tmpOut.readBytes()
            assertEquals("ID3", ByteEncoding.decodeAscii(result, 0, 3))
            assertEquals(3, result[3].toInt())
            val tagSize = ((result[6].toInt() and 0x7F) shl 21) or
                ((result[7].toInt() and 0x7F) shl 14) or
                ((result[8].toInt() and 0x7F) shl 7) or
                (result[9].toInt() and 0x7F)
            val tagStr = ByteEncoding.decodeIso88591(result, 10, tagSize)
            assertTrue(tagStr.contains("TIT2"))
            assertTrue(tagStr.contains("TPE1"))
            assertTrue(tagStr.contains("TALB"))
            assertTrue(tagStr.contains("USLT"))
            assertTrue(tagStr.contains("APIC"))
            assertContentEquals(audioPayload, result.copyOfRange(10 + tagSize, result.size))
        } finally {
            tmpIn.delete()
            tmpOut.delete()
        }
    }

    @Test
    fun testFlacMetadataAndPictureEmbeddingPreservesAudio() {
        val tmpIn = KmpFile.createTempFile("test_in_", ".flac")
        val tmpOut = KmpFile.createTempFile("test_out_", ".flac")
        try {
            val streamInfo = ByteArray(34) { (it + 1).toByte() }
            val audioFrames = ByteArray(256) { (it * 7 and 0xFF).toByte() }
            val flacBytes = Buffer().apply {
                write(ByteEncoding.encodeAscii("fLaC"))
                write(byteArrayOf(0x80.toByte(), 0, 0, 34))
                write(streamInfo)
                write(audioFrames)
            }.readByteArray()
            tmpIn.writeBytes(flacBytes)

            val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 8, 7)
            val ok = AudioMetadataTagger.embedMetadata(
                inputFile = tmpIn,
                outputFile = tmpOut,
                ext = "flac",
                meta = AudioTagMetadata(
                    title = "夜曲",
                    artist = "周杰伦",
                    album = "十一月的萧邦",
                    lyrics = "[00:02.00]一群嗜血的蚂蚁",
                    coverBytes = fakePng,
                    coverMime = "image/png",
                ),
            )
            assertTrue(ok)
            val out = tmpOut.readBytes()
            assertEquals("fLaC", ByteEncoding.decodeAscii(out, 0, 4))

            var ptr = 4
            val seenTypes = mutableListOf<Int>()
            var isLast = false
            while (!isLast) {
                val b0 = out[ptr].toInt() and 0xFF
                isLast = (b0 and 0x80) != 0
                val type = b0 and 0x7F
                val len = ((out[ptr + 1].toInt() and 0xFF) shl 16) or
                    ((out[ptr + 2].toInt() and 0xFF) shl 8) or
                    (out[ptr + 3].toInt() and 0xFF)
                seenTypes.add(type)
                if (type == 0) {
                    assertContentEquals(streamInfo, out.copyOfRange(ptr + 4, ptr + 4 + len))
                }
                ptr += 4 + len
            }
            assertEquals(listOf(0, 4, 6), seenTypes)
            assertContentEquals(audioFrames, out.copyOfRange(ptr, out.size))
        } finally {
            tmpIn.delete()
            tmpOut.delete()
        }
    }

    @Test
    fun testM4aMetadataEmbeddingShiftsStcoCorrectly() {
        val tmpIn = KmpFile.createTempFile("test_in_", ".m4a")
        val tmpOut = KmpFile.createTempFile("test_out_", ".m4a")
        try {
            val ftyp = mp4Box("ftyp", ByteEncoding.encodeIso88591("M4A \u0000\u0000\u0000\u0000M4A mp42"))
            val mdatPayload = ByteArray(64) { (it + 10).toByte() }
            val mdat = mp4Box("mdat", mdatPayload)

            fun makeMoov(chunkOffset: Int): ByteArray {
                val stcoPayload = Buffer().apply {
                    writeInt(0)
                    writeInt(1)
                    writeInt(chunkOffset)
                }.readByteArray()
                val stbl = mp4Box("stbl", mp4Box("stco", stcoPayload))
                val minf = mp4Box("minf", stbl)
                val mdia = mp4Box("mdia", minf)
                val trak = mp4Box("trak", mdia)
                return mp4Box("moov", trak)
            }

            val dummyMoov = makeMoov(0)
            val initialMdatOffset = ftyp.size + dummyMoov.size
            val initialChunkOffset = initialMdatOffset + 8
            val moov = makeMoov(initialChunkOffset)

            tmpIn.writeBytes(ftyp + moov + mdat)

            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 5, 6, 7, 8)
            val ok = AudioMetadataTagger.embedMetadata(
                inputFile = tmpIn,
                outputFile = tmpOut,
                ext = "m4a",
                meta = AudioTagMetadata(
                    title = "七里香",
                    artist = "周杰伦",
                    album = "七里香",
                    lyrics = "[00:01.00]窗外的麻雀",
                    coverBytes = fakeJpeg,
                    coverMime = "image/jpeg",
                ),
            )
            assertTrue(ok)
            val out = tmpOut.readBytes()
            val newMoovSize = readBeInt(out, ftyp.size)
            val delta = newMoovSize - moov.size
            assertTrue(delta > 40)

            val outStr = ByteEncoding.decodeIso88591(out, ftyp.size, newMoovSize)
            val stcoRelIdx = outStr.indexOf("stco")
            assertTrue(stcoRelIdx > 0)
            val patchedOffset = readBeInt(out, ftyp.size + stcoRelIdx + 12)
            assertEquals(initialChunkOffset + delta, patchedOffset)
            assertContentEquals(mdatPayload, out.copyOfRange(patchedOffset, patchedOffset + mdatPayload.size))
            assertTrue(outStr.contains("ilst"))
            assertTrue(outStr.contains("covr"))
        } finally {
            tmpIn.delete()
            tmpOut.delete()
        }
    }

    @Test
    fun testMiguZ3dStreamingDecryptionMatchesInMemory() {
        val tmpIn = KmpFile.createTempFile("z3d_in_", ".bin")
        val tmpOut = KmpFile.createTempFile("z3d_out_", ".flac")
        try {
            val fileKey = "sample_migu_key_12345"
            val plainFlac = ByteArray(100_000) { i ->
                when (i) {
                    0 -> 'f'.code.toByte()
                    1 -> 'L'.code.toByte()
                    2 -> 'a'.code.toByte()
                    3 -> 'C'.code.toByte()
                    else -> ((i * 31) and 0xFF).toByte()
                }
            }
            val appCodeCt = CryptoUtils.fromHex("AEEAC71705A68955A931A6FE01E728FFF64971E61CEAF00AE3EA43C3E0583383")
            val appCode = CryptoUtils.aesDecryptCbc(
                appCodeCt,
                "308202333082019c".encodeToByteArray(),
                ByteArray(16) { it.toByte() },
                noPadding = true,
            )
            val streamKey = ByteEncoding.encodeAscii(
                CryptoUtils.md5Hex(appCode + fileKey.encodeToByteArray()).uppercase()
            )

            val encrypted = ByteArray(3 + plainFlac.size)
            encrypted[0] = 'Z'.code.toByte()
            encrypted[1] = '3'.code.toByte()
            encrypted[2] = 'D'.code.toByte()
            for (i in plainFlac.indices) {
                encrypted[3 + i] = ((plainFlac[i].toInt() + streamKey[i and 31].toInt()) and 0xFF).toByte()
            }
            tmpIn.writeBytes(encrypted)

            val inMem = CryptoUtils.decryptMiguZ3D(encrypted, fileKey)
            CryptoUtils.decryptMiguZ3DFile(tmpIn, tmpOut, fileKey)
            val streamed = tmpOut.readBytes()

            assertContentEquals(plainFlac, inMem)
            assertContentEquals(plainFlac, streamed)
            assertEquals("flac", CryptoUtils.detectAudioExt(tmpOut, "mp3"))
        } finally {
            tmpIn.delete()
            tmpOut.delete()
        }
    }

    @Test
    fun testKugouAndKuwoUserPlaylistsAndShareLinkParsing() {
        assertTrue(MusicSource.KUGOU.supportsUserPlaylists)
        assertTrue(MusicSource.KUWO.supportsUserPlaylists)

        val (aesKey, cipherB64) = CryptoUtils.kugouPlaylistAesEncrypt("""{"hello":"world"}""")
        val decrypted = CryptoUtils.kugouPlaylistAesDecrypt(CryptoUtils.base64Decode(cipherB64), aesKey)
        assertEquals("""{"hello":"world"}""", decrypted)

        val kugou = KugouProvider()
        val kgUserJson = """
            {
              "status": 1,
              "error_code": 0,
              "data": {
                "info": [
                  {"listid": 100, "name": "通勤摇滚", "type": 0, "count": 18, "global_collection_id": "collection_3_999_100_0", "pic": "http://c1.kgimg.com/{size}/a.jpg", "is_drop": 0},
                  {"listid": 2, "name": "我喜欢", "type": 0, "count": 42, "global_collection_id": "collection_3_999_2_0", "pic": "", "is_drop": 0},
                  {"listid": 101, "name": "已删歌单", "type": 0, "count": 5, "is_drop": 1}
                ]
              }
            }
        """.trimIndent()
        val kgPlaylists = kugou.parseKugouUserPlaylistsJson(kgUserJson, "999")
        assertEquals(2, kgPlaylists.size)
        assertEquals("我喜欢", kgPlaylists[0].name)
        assertEquals("cloud:2:0:collection_3_999_2_0", kgPlaylists[0].id)
        assertEquals("通勤摇滚", kgPlaylists[1].name)
        assertEquals("https://c1.kgimg.com/400/a.jpg", kgPlaylists[1].cover)

        val kgTracksArr = JSONArray(
            """
            [
              {
                "hash": "24E89719264E73D48C1C26AC2A47C5F5",
                "name": "Josh Turner、Ricky Skaggs - For The Love Of God",
                "timelen": 247040,
                "album_id": "965221",
                "albuminfo": {"name": "Punching Bag", "id": 965221},
                "singerinfo": [{"name": "Josh Turner"}, {"name": "Ricky Skaggs"}],
                "cover": "http://imge.kugou.com/stdmusic/{size}/cover.jpg",
                "relate_goods": [
                  {"hash": "24E89719264E73D48C1C26AC2A47C5F5", "size": 3953344, "bitrate": 128, "level": 2},
                  {"hash": "11D6B0AFDD7E8C9FA9F610DEF2C9CF05", "size": 9882931, "bitrate": 320, "level": 4},
                  {"hash": "C9D26628EC808CFD8784B85EEA1AA900", "size": 28908383, "bitrate": 935, "level": 5}
                ]
              }
            ]
            """.trimIndent()
        )
        val kgSongs = kugou.parseCloudTrackArray(kgTracksArr)
        assertEquals(1, kgSongs.size)
        assertEquals("C9D26628EC808CFD8784B85EEA1AA900", kgSongs[0].id)
        assertEquals("For The Love Of God", kgSongs[0].name)
        assertEquals("Josh Turner、Ricky Skaggs", kgSongs[0].artist)
        assertEquals("Punching Bag", kgSongs[0].album)
        assertEquals(247, kgSongs[0].duration)
        assertEquals("flac", kgSongs[0].ext)

        val kuwo = KuwoProvider()
        val kwUserJson = """
            {
              "plist": [
                {"id": 1232153429, "title": "我喜欢听", "type": "MYFAVORITE", "musicnum": 3, "hidden": 0, "pic": ""},
                {"id": 3465662001, "title": "开车歌单", "type": "GENERAL", "musicnum": 20, "hidden": 0, "pic": "http://img1.kuwo.cn/star/albumcover/120/a.jpg"},
                {"id": 1302253973, "title": "", "type": "RADIO", "musicnum": 0, "hidden": 0},
                {"id": 1239687318, "title": "默认列表", "type": "MOBI_DEFAULT", "musicnum": 0, "hidden": 1}
              ]
            }
        """.trimIndent()
        val kwPlaylists = kuwo.parseKuwoUserPlaylistsJson(kwUserJson, "888")
        assertEquals(2, kwPlaylists.size)
        assertEquals("1232153429", kwPlaylists[0].id)
        assertEquals("我喜欢听", kwPlaylists[0].name)
        assertEquals("3465662001", kwPlaylists[1].id)
        assertEquals("https://img1.kuwo.cn/star/albumcover/500/a.jpg", kwPlaylists[1].cover)

        val agg = MusicAggregator()
        assertEquals(
            "collection_3_1049244401_2005_0",
            agg.extractKugouPlaylistIdFromUrl("https://m.kugou.com/share/zlist.html?global_collection_id=collection_3_1049244401_2005_0"),
        )
        assertEquals(
            "collection_3_12345_2_0",
            agg.extractKugouPlaylistIdFromUrl("https://m.kugou.com/share/zlist.html?uid=12345&listid=2"),
        )
        assertEquals(
            "3339907",
            agg.extractKugouPlaylistIdFromUrl("https://www.kugou.com/yy/special/single/3339907.html"),
        )
        assertEquals(
            "1082685104",
            agg.extractKuwoPlaylistIdFromUrl("https://m.kuwo.cn/newh5app/playlist_detail/1082685104"),
        )
        assertEquals(
            "3465662001",
            agg.extractKuwoPlaylistIdFromUrl("https://www.kuwo.cn/playlist_detail/3465662001"),
        )
        assertEquals(
            "910553346",
            agg.extractKuwoPlaylistIdFromUrl("https://m.kuwo.cn/h5app/share?pid=910553346"),
        )
    }
}

internal fun mp4Box(type: String, payload: ByteArray): ByteArray =
    Buffer().apply {
        writeInt(8 + payload.size)
        write(ByteEncoding.encodeAscii(type))
        write(payload)
    }.readByteArray()

internal fun readBeInt(buf: ByteArray, off: Int): Int =
    ((buf[off].toInt() and 0xFF) shl 24) or
        ((buf[off + 1].toInt() and 0xFF) shl 16) or
        ((buf[off + 2].toInt() and 0xFF) shl 8) or
        (buf[off + 3].toInt() and 0xFF)
