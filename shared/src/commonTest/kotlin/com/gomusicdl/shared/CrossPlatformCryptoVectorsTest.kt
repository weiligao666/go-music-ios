package com.gomusicdl.shared

import com.gomusicdl.shared.data.AppRepository
import com.gomusicdl.shared.data.RestoreMergeMode
import com.gomusicdl.shared.engine.CryptoUtils
import com.gomusicdl.shared.engine.LyricParser
import com.gomusicdl.shared.facade.GoMusicSdk
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.platform.AesCtrStream
import com.gomusicdl.shared.platform.ByteEncoding
import com.gomusicdl.shared.platform.KmpFile
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Cross-platform deterministic crypto, codec, GB18030, zlib, CENC AES-CTR, and SDK repository tests
 * designed to run identically on both `jvmTest` and `iosSimulatorArm64Test`.
 */
class CrossPlatformCryptoVectorsTest {

    @Test
    fun fixedHashAndAesVectorsMatchAcrossPlatforms() {
        // Empty input guard (critical for Kotlin/Native usePinned addressOf(0) safety)
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", CryptoUtils.md5Hex(""))
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", CryptoUtils.sha1Hex(""))

        assertEquals("900150983cd24fb0d6963f7d28e17f72", CryptoUtils.md5Hex("abc"))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", CryptoUtils.sha1Hex("abc"))

        // Deterministic NetEase EAPI AES-128-ECB golden vector (ECB + fixed key => stable bytes).
        // The primitive itself is cross-checked against JCE in JvmJceEquivalenceTest.
        val eapiHex = CryptoUtils.neteaseEncryptEApi("/eapi/v1/test", """{"k":"v"}""")
        assertEquals(
            "527d57569335387d67c5819865d54141720e7a1e43433f2adebdcc4c800892a75440ac17734559467682f21b1137294841dfcf69f4a9a89c90984095736123ed5961beb810654dd9c0e42869ad164212",
            eapiHex,
        )

        // AES-128-CBC round-trip (including empty & multi-block UTF-8)
        val key = "0123456789abcdef".encodeToByteArray()
        val iv = "fedcba9876543210".encodeToByteArray()
        for (plainText in listOf("", "短文本", "跨平台 AES-128-CBC PKCS7 多分组一致性测试向量 1234567890!")) {
            val ct = CryptoUtils.aesEncryptCbc(plainText.encodeToByteArray(), key, iv)
            val pt = CryptoUtils.aesDecryptCbc(ct, key, iv)
            assertEquals(plainText, pt.decodeToString())
        }
    }

    @Test
    fun kuwoNewLyricZlibAndGb18030DecryptionVector() {
        // Plain lyric encoded in GB18030: "[00:01.00]晴天 - 周杰伦"
        // 5b30303a30312e30305d = "[00:01.00]"; c7e7 = 晴; ccec = 天; 202d20 = " - ";
        // d6dc = 周; bddc = 杰; c2d7 = 伦
        val gb18030LyricBytes = CryptoUtils.fromHex("5b30303a30312e30305dc7e7ccec202d20d6dcbddcc2d7")
        val yeelion = ByteEncoding.encodeAscii("yeelion")
        val xored = ByteArray(gb18030LyricBytes.size) { i ->
            (gb18030LyricBytes[i].toInt() xor yeelion[i % yeelion.size].toInt()).toByte()
        }
        val b64Ascii = ByteEncoding.encodeAscii(CryptoUtils.base64Encode(xored))
        val zlibPayload = uncompressedZlibWrap(b64Ascii)
        val packet = ByteEncoding.encodeAscii("tp=content\r\n\r\n") + zlibPayload

        val decoded = CryptoUtils.kuwoDecryptNewLyric(packet)
        assertEquals("[00:01.00]晴天 - 周杰伦", decoded)
        val parsed = LyricParser.parseKuwoLrcx(decoded!!)
        assertEquals(1, parsed.lines.size)
        assertEquals("晴天 - 周杰伦", parsed.lines[0].text)
    }

    @Test
    fun kugouKrcDecryptionWithEmbeddedTranslationAndRomaji() {
        val langJson = """{"content":[{"type":1,"lyricContent":[["你好"]]},{"type":0,"lyricContent":[["kon","ni","chi","wa"]]}]}"""
        val krcPlain = """
            [language:${CryptoUtils.base64Encode(langJson.encodeToByteArray())}]
            [1000,2000]<0,1000,0>こん<1000,1000,0>にちは
        """.trimIndent().encodeToByteArray()

        val krcKey = byteArrayOf(
            0x40, 0x47, 0x61, 0x77, 0x5e, 0x32, 0x74, 0x47,
            0x51, 0x36, 0x31, 0x2d, 0xce.toByte(), 0xd2.toByte(), 0x6e, 0x69
        )
        val compressed = uncompressedZlibWrap(krcPlain)
        val rawKrc = ByteArray(4 + compressed.size)
        rawKrc[0] = 'k'.code.toByte(); rawKrc[1] = 'r'.code.toByte(); rawKrc[2] = 'c'.code.toByte(); rawKrc[3] = '1'.code.toByte()
        for (i in compressed.indices) {
            rawKrc[4 + i] = (compressed[i].toInt() xor krcKey[i % krcKey.size].toInt()).toByte()
        }

        val decryptedText = CryptoUtils.decryptKrcBase64(CryptoUtils.base64Encode(rawKrc))
        val parsed = LyricParser.parseKrc(decryptedText)
        assertEquals(1, parsed.lines.size)
        assertEquals("こんにちは", parsed.lines[0].text)
        assertEquals("你好", parsed.lines[0].translation)
        assertEquals("konnichiwa", parsed.lines[0].romaji)
        assertEquals(2, parsed.lines[0].words.size)
    }

    @Test
    fun aesCtrSubsampleStreamIsSymmetricAcrossArbitraryChunkSplits() {
        val key = CryptoUtils.fromHex("00112233445566778899aabbccddeeff")
        val iv = CryptoUtils.fromHex("01020304050607080000000000000000")
        val original = ByteArray(137) { (it * 13 + 7).toByte() }

        // Encrypt in one contiguous call
        val encrypted = original.copyOf()
        AesCtrStream(key, iv).updateInPlace(encrypted, 0, encrypted.size)

        // Decrypt across odd non-16-aligned subsample boundaries (3, 17, 1, 31, 50, 35)
        val decrypted = encrypted.copyOf()
        val decCtr = AesCtrStream(key, iv)
        val splits = listOf(3, 17, 1, 31, 50, 35)
        var pos = 0
        for (len in splits) {
            decCtr.updateInPlace(decrypted, pos, len)
            pos += len
        }
        assertEquals(original.size, pos)
        assertContentEquals(original, decrypted)
    }

    @Test
    fun sodaCencMp4DecryptionPatchesEncaToMp4aAndDecryptsSubsamples() {
        // Build a valid playAuth encoding 16-byte key 00112233445566778899aabbccddeeff
        val rawHexKey = ByteEncoding.encodeAscii("00112233445566778899aabbccddeeff")
        // tmpBuff: first byte '0' (skipBytes = 0), followed by 32-char ASCII hex key
        val tmpBuff = ByteArray(1 + rawHexKey.size)
        tmpBuff[0] = '0'.code.toByte()
        rawHexKey.copyInto(tmpBuff, 1)
        // Reverse innerInput transformation: ((innerInput[i] xor buff[i]) - bitCount(i) - 21) mod 255 == tmpBuff[i]
        val innerInput = ByteArray(tmpBuff.size)
        val buff = ByteArray(2 + innerInput.size)
        buff[0] = 0xFA.toByte()
        buff[1] = 0x55.toByte()
        for (i in tmpBuff.indices) {
            val target = ((tmpBuff[i].toInt() and 0xFF) + i.countOneBits() + 21) % 255
            val b = target xor (buff[i].toInt() and 0xFF)
            innerInput[i] = b.toByte()
            buff[i + 2] = b.toByte()
        }
        // Choose bytesData[0] so paddingLen = (b0 xor b1 xor b2) - 48 == 1
        val b1 = innerInput[0].toInt() and 0xFF
        val b2 = innerInput[1].toInt() and 0xFF
        val b0 = (1 + 48) xor b1 xor b2
        val playAuthBytes = ByteArray(1 + innerInput.size + 1)
        playAuthBytes[0] = b0.toByte()
        innerInput.copyInto(playAuthBytes, 1)
        playAuthBytes[playAuthBytes.lastIndex] = 0x7F
        val playAuth = CryptoUtils.base64Encode(playAuthBytes)

        val expectedKey = CryptoUtils.fromHex("00112233445566778899aabbccddeeff")
        assertContentEquals(expectedKey, CryptoUtils.sodaExtractAesKey(playAuth))

        // Build synthetic CENC MP4 with 1 sample (size=24: 4 clear + 20 encrypted) and stsd "enca" + "frma"="mp4a"
        val plainSample = ByteArray(24) { (it + 0x20).toByte() }
        val iv8 = CryptoUtils.fromHex("1122334455667788")
        val iv16 = ByteArray(16).also { iv8.copyInto(it) }
        val encSample = plainSample.copyOf()
        AesCtrStream(expectedKey, iv16).updateInPlace(encSample, 4, 20)

        val ftyp = mp4Box("ftyp", ByteEncoding.encodeAscii("isom0000isom"))
        val frma = mp4Box("frma", ByteEncoding.encodeAscii("mp4a"))
        val sinf = mp4Box("sinf", frma)
        val encaPayload = ByteArray(28) + sinf
        val stsd = mp4Box("stsd", ByteArray(8) + mp4Box("enca", encaPayload))
        val stsz = mp4Box("stsz", Buffer().apply { writeInt(0); writeInt(24); writeInt(1) }.readByteArray())
        val tenc = mp4Box("tenc", ByteArray(8).also { it[7] = 8 })
        val senc = mp4Box(
            "senc",
            Buffer().apply {
                writeInt(0x00000002) // flags = 0x02 (hasSubsamples)
                writeInt(1)          // sample_count = 1
                write(iv8)
                writeShort(1)        // subsample_count = 1
                writeShort(4)        // clear = 4
                writeInt(20)         // encrypted = 20
            }.readByteArray(),
        )
        val stbl = mp4Box("stbl", stsd + stsz + tenc + senc)
        val moov = mp4Box("moov", mp4Box("trak", mp4Box("mdia", mp4Box("minf", stbl))))
        val mdat = mp4Box("mdat", encSample)
        val encryptedMp4 = ftyp + moov + mdat

        val decryptedMp4 = CryptoUtils.decryptSodaMp4(encryptedMp4, playAuth)
        val decryptedMdatPayload = decryptedMp4.copyOfRange(decryptedMp4.size - 24, decryptedMp4.size)
        assertContentEquals(plainSample, decryptedMdatPayload)
        val moovAscii = ByteEncoding.decodeIso88591(decryptedMp4, ftyp.size, moov.size)
        assertTrue(!moovAscii.contains("enca"), "stsd enca atom must be patched back to mp4a")
        assertTrue(moovAscii.contains("mp4a"))
    }

    @Test
    fun goMusicSdkAndRepositoryPersistAndRestoreCleanly() {
        val tempMarker = KmpFile.createTempFile("repo_dir_", "")
        val dirPath = "${tempMarker.absolutePath}_root"
        tempMarker.delete()
        val rootDir = KmpFile(dirPath).mkdirs()
        try {
            val sdk = GoMusicSdk(dirPath)
            val s1 = Song(id = "101", name = "晴天", artist = "周杰伦", source = "netease", duration = 269)
            val s2 = Song(id = "202", name = "夜曲", artist = "周杰伦", source = "qq", duration = 226)
            assertTrue(sdk.repository.toggleFavorite(s1))
            val col = sdk.repository.createCollection("通勤必听", "测试歌单", listOf(s1, s2))
            sdk.repository.setLyricOffsetMs(s1.uniqueKey, -350L)
            sdk.setPlatformCookie("netease", "MUSIC_U=0123456789abcdef0123456789abcdef")

            // Reload a brand-new AppRepository pointing at the same folder
            val reloaded = AppRepository(dirPath)
            assertEquals(1, reloaded.favorites.value.size)
            assertEquals("101", reloaded.favorites.value[0].id)
            assertEquals(2, reloaded.getCollectionSongs(col.id).size)
            assertEquals(-350L, reloaded.getLyricOffsetMs(s1.uniqueKey))
            assertNotNull(reloaded.cookies.value["netease"])

            // Export backup JSON and restore into empty repository
            val backupJson = sdk.exportBackupJson("1.6.2-ios", includeSensitive = true)
            val dirPath2 = "${dirPath}_restored"
            val sdk2 = GoMusicSdk(dirPath2)
            try {
                val summary = sdk2.restoreFromBackupJson(backupJson, RestoreMergeMode.OVERWRITE, restoreCookies = true)
                assertEquals(1, summary.favoritesCount)
                assertEquals(1, summary.collectionsCount)
                assertEquals(2, summary.collectionSongsCount)
                assertEquals(-350L, sdk2.repository.getLyricOffsetMs(s1.uniqueKey))
                assertTrue(sdk2.repository.cookies.value["netease"].orEmpty().contains("MUSIC_U="))
            } finally {
                deleteDirFlat(KmpFile(dirPath2))
            }
        } finally {
            deleteDirFlat(rootDir)
        }
    }

    /**
     * Wraps raw bytes in a valid RFC 1950 zlib stream using an uncompressed DEFLATE stored block
     * + Adler-32 checksum, allowing deterministic zlib decompression tests with zero platform deflate dependency.
     */
    private fun uncompressedZlibWrap(raw: ByteArray): ByteArray {
        require(raw.size <= 65535)
        val len = raw.size
        val nlen = len.inv() and 0xFFFF
        var s1 = 1
        var s2 = 0
        for (b in raw) {
            s1 = (s1 + (b.toInt() and 0xFF)) % 65521
            s2 = (s2 + s1) % 65521
        }
        val adler = (s2 shl 16) or s1
        return Buffer().apply {
            writeByte(0x78) // CMF: deflate, 32K window
            writeByte(0x01) // FLG: check bits so (0x78*256 + 0x01) % 31 == 0
            writeByte(0x01) // BFINAL=1, BTYPE=00 (stored uncompressed block)
            writeByte(len and 0xFF)
            writeByte((len ushr 8) and 0xFF)
            writeByte(nlen and 0xFF)
            writeByte((nlen ushr 8) and 0xFF)
            write(raw)
            writeInt(adler)
        }.readByteArray()
    }

    private fun deleteDirFlat(dir: KmpFile) {
        runCatching {
            com.gomusicdl.shared.platform.platformFileSystem.deleteRecursively(dir.path, mustExist = false)
        }
    }
}
