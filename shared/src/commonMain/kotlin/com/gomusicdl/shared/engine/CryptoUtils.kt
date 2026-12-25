@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package com.gomusicdl.shared.engine

import com.gomusicdl.shared.platform.AesCtrStream
import com.gomusicdl.shared.platform.ByteEncoding
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.PlatformCrypto
import com.gomusicdl.shared.platform.PlatformText
import com.gomusicdl.shared.platform.PlatformTime
import com.ionspin.kotlin.bignum.integer.BigInteger
import com.ionspin.kotlin.bignum.integer.Sign
import kotlin.io.encoding.Base64
import kotlin.random.Random

object CryptoUtils {

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private const val BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    private val lenientBase64 = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)
    private val lenientUrlBase64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

    // --- Basic Hashing & Encoding ---

    fun md5Bytes(data: ByteArray): ByteArray = PlatformCrypto.md5(data)

    fun md5Hex(input: String): String = toHexLower(md5Bytes(input.encodeToByteArray()))

    fun md5Hex(data: ByteArray): String = toHexLower(md5Bytes(data))

    fun sha1Hex(input: String): String =
        toHexLower(PlatformCrypto.sha1(input.encodeToByteArray()))

    fun toHexLower(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return out.concatToString()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    fun fromHex(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Odd hex string length" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = hexDigit(clean[i * 2])
            val lo = hexDigit(clean[i * 2 + 1])
            require(hi >= 0 && lo >= 0) { "Invalid hex character" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun base64Encode(data: ByteArray): String = Base64.Default.encode(data)

    fun base64Decode(str: String): ByteArray {
        val clean = str.replace(Regex("\\s+"), "")
        if (clean.isEmpty()) return ByteArray(0)
        return lenientBase64.decode(clean)
    }

    fun base64UrlDecode(str: String): ByteArray {
        val clean = str.trim()
        if (clean.isEmpty()) return ByteArray(0)
        return lenientUrlBase64.decode(clean)
    }

    fun zlibInflate(data: ByteArray): ByteArray = PlatformCrypto.zlibInflate(data)

    fun aesEncryptCbc(plain: ByteArray, key: ByteArray, iv: ByteArray): ByteArray =
        PlatformCrypto.aesEncryptCbcPkcs7(plain, key, iv)

    fun aesDecryptCbc(encrypted: ByteArray, key: ByteArray, iv: ByteArray, noPadding: Boolean = false): ByteArray =
        PlatformCrypto.aesDecryptCbc(encrypted, key, iv, noPadding)

    fun aesEncryptEcb(plain: ByteArray, key: ByteArray): ByteArray =
        PlatformCrypto.aesEncryptEcbPkcs7(plain, key)

    private fun randomBase62(length: Int): String {
        val rnd = PlatformCrypto.secureRandomBytes(length)
        return buildString(length) {
            for (i in 0 until length) {
                val idx = (rnd[i].toInt() and 0xFF) % BASE62.length
                append(BASE62[idx])
            }
        }
    }

    private fun bigModPow(base: BigInteger, exponent: BigInteger, modulus: BigInteger): BigInteger {
        if (modulus == BigInteger.ONE) return BigInteger.ZERO
        var result = BigInteger.ONE
        var b = base.mod(modulus)
        var e = exponent
        while (!e.isZero()) {
            if (e.rem(2) != BigInteger.ZERO) {
                result = (result * b).mod(modulus)
            }
            e = e.shr(1)
            if (!e.isZero()) {
                b = (b * b).mod(modulus)
            }
        }
        return result
    }

    private data class RsaPublicKeyNumbers(
        val modulus: BigInteger,
        val exponent: BigInteger,
        val blockSizeBytes: Int,
    )

    private fun parseX509RsaPublicKey(der: ByteArray): RsaPublicKeyNumbers {
        var pos = 0

        fun readLength(): Int {
            val first = der[pos++].toInt() and 0xFF
            if ((first and 0x80) == 0) return first
            val count = first and 0x7F
            require(count in 1..4) { "Unsupported ASN.1 DER length bytes: $count" }
            var len = 0
            repeat(count) {
                len = (len shl 8) or (der[pos++].toInt() and 0xFF)
            }
            return len
        }

        fun expectTag(expected: Int): Int {
            val tag = der[pos++].toInt() and 0xFF
            require(tag == expected) { "Unexpected ASN.1 tag 0x${tag.toString(16)}, expected 0x${expected.toString(16)}" }
            return readLength()
        }

        // SubjectPublicKeyInfo ::= SEQUENCE { algorithm AlgorithmIdentifier, subjectPublicKey BIT STRING }
        expectTag(0x30)
        val algLen = expectTag(0x30)
        pos += algLen // skip AlgorithmIdentifier
        val bitStrLen = expectTag(0x03)
        require(bitStrLen >= 1) { "Empty SubjectPublicKey BIT STRING" }
        val unusedBits = der[pos++].toInt() and 0xFF
        require(unusedBits == 0) { "Non-zero unused bits in RSA SubjectPublicKey" }

        // RSAPublicKey ::= SEQUENCE { modulus INTEGER, publicExponent INTEGER }
        expectTag(0x30)
        val modLen = expectTag(0x02)
        var modBytes = der.copyOfRange(pos, pos + modLen)
        pos += modLen
        while (modBytes.size > 1 && modBytes[0] == 0.toByte()) {
            modBytes = modBytes.copyOfRange(1, modBytes.size)
        }

        val expLen = expectTag(0x02)
        val expBytes = der.copyOfRange(pos, pos + expLen)

        val modulus = BigInteger.fromByteArray(modBytes, Sign.POSITIVE)
        val exponent = BigInteger.fromByteArray(expBytes, Sign.POSITIVE)
        val blockSize = (modulus.bitLength() + 7) / 8
        return RsaPublicKeyNumbers(modulus = modulus, exponent = exponent, blockSizeBytes = blockSize)
    }

    // --- 1. Netease WEAPI & EAPI ---

    private val NETEASE_WEAPI_NONCE = "0CoJUm6Qyw8W8jud".encodeToByteArray()
    private val NETEASE_WEAPI_IV = "0102030405060708".encodeToByteArray()
    private val NETEASE_RSA_PUBKEY = BigInteger.parseString("010001", 16)
    private val NETEASE_RSA_MODULUS = BigInteger.parseString(
        "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725" +
            "152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312" +
            "ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424" +
            "d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7",
        16,
    )
    private val NETEASE_EAPI_KEY = "e82ckenh8dichen8".encodeToByteArray()
    private const val NETEASE_EAPI_SEP = "-36cd479b6b5-"

    fun neteaseEncryptWeApi(jsonText: String): Pair<String, String> {
        val secKey = randomBase62(16)
        val first = base64Encode(
            aesEncryptCbc(jsonText.encodeToByteArray(), NETEASE_WEAPI_NONCE, NETEASE_WEAPI_IV)
        )
        val params = base64Encode(
            aesEncryptCbc(first.encodeToByteArray(), secKey.encodeToByteArray(), NETEASE_WEAPI_IV)
        )
        val reversed = secKey.reversed().encodeToByteArray()
        val biText = BigInteger.fromByteArray(reversed, Sign.POSITIVE)
        val encSecKey = bigModPow(biText, NETEASE_RSA_PUBKEY, NETEASE_RSA_MODULUS)
            .toString(16)
            .lowercase()
            .padStart(256, '0')
        return params to encSecKey
    }

    private fun extractUrlPath(urlOrPath: String): String {
        if (!urlOrPath.startsWith("http://", ignoreCase = true) &&
            !urlOrPath.startsWith("https://", ignoreCase = true)
        ) {
            return urlOrPath
        }
        val afterScheme = urlOrPath.substringAfter("://", "")
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx < 0) return "/"
        return afterScheme.substring(slashIdx).substringBefore('?').substringBefore('#')
    }

    fun neteaseEncryptEApi(urlOrPath: String, payloadJson: String): String {
        val pathOnly = extractUrlPath(urlOrPath)
        val normalized = pathOnly.replace("/eapi/", "/api/")
        val digest = md5Hex("nobody${normalized}use${payloadJson}md5forencrypt")
        val plain = "${normalized}${NETEASE_EAPI_SEP}${payloadJson}${NETEASE_EAPI_SEP}${digest}"
        return toHexLower(aesEncryptEcb(plain.encodeToByteArray(), NETEASE_EAPI_KEY))
    }

    // --- 2. QQ Login Hashes & Non-Standard QRC Triple-DES ---

    fun qqHash33(s: String): Int {
        var h = 0L
        for (c in s) {
            h += (h shl 5) + c.code
        }
        return (h and 0x7FFFFFFFL).toInt()
    }

    fun qqGtk33(s: String): Int {
        var h = 5381L
        for (c in s) {
            h += (h shl 5) + c.code
        }
        return (h and 0x7FFFFFFFL).toInt()
    }

    private val QRC_KEY = ByteEncoding.encodeAscii("!@#)(*$%123ZXC!@!@#)(NHL")

    private val QRC_SBOX = arrayOf(
        intArrayOf(14, 4, 13, 1, 2, 15, 11, 8, 3, 10, 6, 12, 5, 9, 0, 7, 0, 15, 7, 4, 14, 2, 13, 1, 10, 6, 12, 11, 9, 5, 3, 8, 4, 1, 14, 8, 13, 6, 2, 11, 15, 12, 9, 7, 3, 10, 5, 0, 15, 12, 8, 2, 4, 9, 1, 7, 5, 11, 3, 14, 10, 0, 6, 13),
        intArrayOf(15, 1, 8, 14, 6, 11, 3, 4, 9, 7, 2, 13, 12, 0, 5, 10, 3, 13, 4, 7, 15, 2, 8, 15, 12, 0, 1, 10, 6, 9, 11, 5, 0, 14, 7, 11, 10, 4, 13, 1, 5, 8, 12, 6, 9, 3, 2, 15, 13, 8, 10, 1, 3, 15, 4, 2, 11, 6, 7, 12, 0, 5, 14, 9),
        intArrayOf(10, 0, 9, 14, 6, 3, 15, 5, 1, 13, 12, 7, 11, 4, 2, 8, 13, 7, 0, 9, 3, 4, 6, 10, 2, 8, 5, 14, 12, 11, 15, 1, 13, 6, 4, 9, 8, 15, 3, 0, 11, 1, 2, 12, 5, 10, 14, 7, 1, 10, 13, 0, 6, 9, 8, 7, 4, 15, 14, 3, 11, 5, 2, 12),
        intArrayOf(7, 13, 14, 3, 0, 6, 9, 10, 1, 2, 8, 5, 11, 12, 4, 15, 13, 8, 11, 5, 6, 15, 0, 3, 4, 7, 2, 12, 1, 10, 14, 9, 10, 6, 9, 0, 12, 11, 7, 13, 15, 1, 3, 14, 5, 2, 8, 4, 3, 15, 0, 6, 10, 10, 13, 8, 9, 4, 5, 11, 12, 7, 2, 14),
        intArrayOf(2, 12, 4, 1, 7, 10, 11, 6, 8, 5, 3, 15, 13, 0, 14, 9, 14, 11, 2, 12, 4, 7, 13, 1, 5, 0, 15, 10, 3, 9, 8, 6, 4, 2, 1, 11, 10, 13, 7, 8, 15, 9, 12, 5, 6, 3, 0, 14, 11, 8, 12, 7, 1, 14, 2, 13, 6, 15, 0, 9, 10, 4, 5, 3),
        intArrayOf(12, 1, 10, 15, 9, 2, 6, 8, 0, 13, 3, 4, 14, 7, 5, 11, 10, 15, 4, 2, 7, 12, 9, 5, 6, 1, 13, 14, 0, 11, 3, 8, 9, 14, 15, 5, 2, 8, 12, 3, 7, 0, 4, 10, 1, 13, 11, 6, 4, 3, 2, 12, 9, 5, 15, 10, 11, 14, 1, 7, 6, 0, 8, 13),
        intArrayOf(4, 11, 2, 14, 15, 0, 8, 13, 3, 12, 9, 7, 5, 10, 6, 1, 13, 0, 11, 7, 4, 9, 1, 10, 14, 3, 5, 12, 2, 15, 8, 6, 1, 4, 11, 13, 12, 3, 7, 14, 10, 15, 6, 8, 0, 5, 9, 2, 6, 11, 13, 8, 1, 4, 10, 7, 9, 5, 0, 15, 14, 2, 3, 12),
        intArrayOf(13, 2, 8, 4, 6, 15, 11, 1, 10, 9, 3, 14, 5, 0, 12, 7, 1, 15, 13, 8, 10, 3, 7, 4, 12, 5, 6, 11, 0, 14, 9, 2, 7, 11, 4, 1, 9, 12, 14, 2, 0, 6, 10, 13, 15, 3, 5, 8, 2, 1, 14, 7, 4, 10, 8, 13, 15, 12, 9, 0, 3, 5, 6, 11),
    )

    private val QRC_KEY_RND_SHIFT = intArrayOf(1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1)
    private val QRC_KEY_PERM_C = intArrayOf(56, 48, 40, 32, 24, 16, 8, 0, 57, 49, 41, 33, 25, 17, 9, 1, 58, 50, 42, 34, 26, 18, 10, 2, 59, 51, 43, 35)
    private val QRC_KEY_PERM_D = intArrayOf(62, 54, 46, 38, 30, 22, 14, 6, 61, 53, 45, 37, 29, 21, 13, 5, 60, 52, 44, 36, 28, 20, 12, 4, 27, 19, 11, 3)
    private val QRC_KEY_COMP = intArrayOf(13, 16, 10, 23, 0, 4, 2, 27, 14, 5, 20, 9, 22, 18, 11, 3, 25, 7, 15, 6, 26, 19, 12, 1, 40, 51, 30, 36, 46, 54, 29, 39, 50, 44, 32, 47, 43, 48, 38, 55, 33, 52, 45, 41, 49, 35, 28, 31)

    private val qrcSchedules: Array<Array<ByteArray>> by lazy {
        arrayOf(
            qrcKeySchedule(QRC_KEY.copyOfRange(16, 24), 0),
            qrcKeySchedule(QRC_KEY.copyOfRange(8, 16), 1),
            qrcKeySchedule(QRC_KEY.copyOfRange(0, 8), 0),
        )
    }

    fun decryptQrcHex(hexContent: String): String {
        val raw = fromHex(hexContent)
        require(raw.size % 8 == 0) { "Invalid QRC block length" }
        val decrypted = ByteArray(raw.size)
        for (off in raw.indices step 8) {
            var block = raw.copyOfRange(off, off + 8)
            for (k in qrcSchedules) {
                block = qrcDesCrypt(block, k)
            }
            block.copyInto(decrypted, destinationOffset = off, startIndex = 0, endIndex = 8)
        }
        return zlibInflate(decrypted).decodeToString()
    }

    private fun qrcBitNum(a: ByteArray, b: Int, c: Int): Int {
        val idx = (b / 32) * 4 + 3 - (b % 32) / 8
        return (((a[idx].toInt() and 0xFF) ushr (7 - b % 8)) and 1) shl c
    }

    private fun qrcBitNumIntr(a: Int, b: Int, c: Int): Int = ((a ushr (31 - b)) and 1) shl c

    private fun qrcBitNumIntl(a: Int, b: Int, c: Int): Int = ((a shl b) and Int.MIN_VALUE) ushr c

    private fun qrcSBoxBit(a: Int): Int = (a and 32) or ((a and 31) ushr 1) or ((a and 1) shl 4)

    private fun qrcInitialPermutation(input: ByteArray): Pair<Int, Int> {
        val s0 = qrcBitNum(input, 57, 31) or qrcBitNum(input, 49, 30) or qrcBitNum(input, 41, 29) or qrcBitNum(input, 33, 28) or
            qrcBitNum(input, 25, 27) or qrcBitNum(input, 17, 26) or qrcBitNum(input, 9, 25) or qrcBitNum(input, 1, 24) or
            qrcBitNum(input, 59, 23) or qrcBitNum(input, 51, 22) or qrcBitNum(input, 43, 21) or qrcBitNum(input, 35, 20) or
            qrcBitNum(input, 27, 19) or qrcBitNum(input, 19, 18) or qrcBitNum(input, 11, 17) or qrcBitNum(input, 3, 16) or
            qrcBitNum(input, 61, 15) or qrcBitNum(input, 53, 14) or qrcBitNum(input, 45, 13) or qrcBitNum(input, 37, 12) or
            qrcBitNum(input, 29, 11) or qrcBitNum(input, 21, 10) or qrcBitNum(input, 13, 9) or qrcBitNum(input, 5, 8) or
            qrcBitNum(input, 63, 7) or qrcBitNum(input, 55, 6) or qrcBitNum(input, 47, 5) or qrcBitNum(input, 39, 4) or
            qrcBitNum(input, 31, 3) or qrcBitNum(input, 23, 2) or qrcBitNum(input, 15, 1) or qrcBitNum(input, 7, 0)
        val s1 = qrcBitNum(input, 56, 31) or qrcBitNum(input, 48, 30) or qrcBitNum(input, 40, 29) or qrcBitNum(input, 32, 28) or
            qrcBitNum(input, 24, 27) or qrcBitNum(input, 16, 26) or qrcBitNum(input, 8, 25) or qrcBitNum(input, 0, 24) or
            qrcBitNum(input, 58, 23) or qrcBitNum(input, 50, 22) or qrcBitNum(input, 42, 21) or qrcBitNum(input, 34, 20) or
            qrcBitNum(input, 26, 19) or qrcBitNum(input, 18, 18) or qrcBitNum(input, 10, 17) or qrcBitNum(input, 2, 16) or
            qrcBitNum(input, 60, 15) or qrcBitNum(input, 52, 14) or qrcBitNum(input, 44, 13) or qrcBitNum(input, 36, 12) or
            qrcBitNum(input, 28, 11) or qrcBitNum(input, 20, 10) or qrcBitNum(input, 12, 9) or qrcBitNum(input, 4, 8) or
            qrcBitNum(input, 62, 7) or qrcBitNum(input, 54, 6) or qrcBitNum(input, 46, 5) or qrcBitNum(input, 38, 4) or
            qrcBitNum(input, 30, 3) or qrcBitNum(input, 22, 2) or qrcBitNum(input, 14, 1) or qrcBitNum(input, 6, 0)
        return s0 to s1
    }

    private fun qrcInversePermutation(s0: Int, s1: Int): ByteArray {
        val data = ByteArray(8)
        data[3] = (qrcBitNumIntr(s1, 7, 7) or qrcBitNumIntr(s0, 7, 6) or qrcBitNumIntr(s1, 15, 5) or qrcBitNumIntr(s0, 15, 4) or qrcBitNumIntr(s1, 23, 3) or qrcBitNumIntr(s0, 23, 2) or qrcBitNumIntr(s1, 31, 1) or qrcBitNumIntr(s0, 31, 0)).toByte()
        data[2] = (qrcBitNumIntr(s1, 6, 7) or qrcBitNumIntr(s0, 6, 6) or qrcBitNumIntr(s1, 14, 5) or qrcBitNumIntr(s0, 14, 4) or qrcBitNumIntr(s1, 22, 3) or qrcBitNumIntr(s0, 22, 2) or qrcBitNumIntr(s1, 30, 1) or qrcBitNumIntr(s0, 30, 0)).toByte()
        data[1] = (qrcBitNumIntr(s1, 5, 7) or qrcBitNumIntr(s0, 5, 6) or qrcBitNumIntr(s1, 13, 5) or qrcBitNumIntr(s0, 13, 4) or qrcBitNumIntr(s1, 21, 3) or qrcBitNumIntr(s0, 21, 2) or qrcBitNumIntr(s1, 29, 1) or qrcBitNumIntr(s0, 29, 0)).toByte()
        data[0] = (qrcBitNumIntr(s1, 4, 7) or qrcBitNumIntr(s0, 4, 6) or qrcBitNumIntr(s1, 12, 5) or qrcBitNumIntr(s0, 12, 4) or qrcBitNumIntr(s1, 20, 3) or qrcBitNumIntr(s0, 20, 2) or qrcBitNumIntr(s1, 28, 1) or qrcBitNumIntr(s0, 28, 0)).toByte()
        data[7] = (qrcBitNumIntr(s1, 3, 7) or qrcBitNumIntr(s0, 3, 6) or qrcBitNumIntr(s1, 11, 5) or qrcBitNumIntr(s0, 11, 4) or qrcBitNumIntr(s1, 19, 3) or qrcBitNumIntr(s0, 19, 2) or qrcBitNumIntr(s1, 27, 1) or qrcBitNumIntr(s0, 27, 0)).toByte()
        data[6] = (qrcBitNumIntr(s1, 2, 7) or qrcBitNumIntr(s0, 2, 6) or qrcBitNumIntr(s1, 10, 5) or qrcBitNumIntr(s0, 10, 4) or qrcBitNumIntr(s1, 18, 3) or qrcBitNumIntr(s0, 18, 2) or qrcBitNumIntr(s1, 26, 1) or qrcBitNumIntr(s0, 26, 0)).toByte()
        data[5] = (qrcBitNumIntr(s1, 1, 7) or qrcBitNumIntr(s0, 1, 6) or qrcBitNumIntr(s1, 9, 5) or qrcBitNumIntr(s0, 9, 4) or qrcBitNumIntr(s1, 17, 3) or qrcBitNumIntr(s0, 17, 2) or qrcBitNumIntr(s1, 25, 1) or qrcBitNumIntr(s0, 25, 0)).toByte()
        data[4] = (qrcBitNumIntr(s1, 0, 7) or qrcBitNumIntr(s0, 0, 6) or qrcBitNumIntr(s1, 8, 5) or qrcBitNumIntr(s0, 8, 4) or qrcBitNumIntr(s1, 16, 3) or qrcBitNumIntr(s0, 16, 2) or qrcBitNumIntr(s1, 24, 1) or qrcBitNumIntr(s0, 24, 0)).toByte()
        return data
    }

    private fun qrcF(stateIn: Int, key: ByteArray): Int {
        val t1 = qrcBitNumIntl(stateIn, 31, 0) or ((stateIn and 0xf0000000.toInt()) ushr 1) or qrcBitNumIntl(stateIn, 4, 5) or
            qrcBitNumIntl(stateIn, 3, 6) or ((stateIn and 0x0f000000) ushr 3) or qrcBitNumIntl(stateIn, 8, 11) or
            qrcBitNumIntl(stateIn, 7, 12) or ((stateIn and 0x00f00000) ushr 5) or qrcBitNumIntl(stateIn, 12, 17) or
            qrcBitNumIntl(stateIn, 11, 18) or ((stateIn and 0x000f0000) ushr 7) or qrcBitNumIntl(stateIn, 16, 23)
        val t2 = qrcBitNumIntl(stateIn, 15, 0) or ((stateIn and 0x0000f000) shl 15) or qrcBitNumIntl(stateIn, 20, 5) or
            qrcBitNumIntl(stateIn, 19, 6) or ((stateIn and 0x00000f00) shl 13) or qrcBitNumIntl(stateIn, 24, 11) or
            qrcBitNumIntl(stateIn, 23, 12) or ((stateIn and 0x000000f0) shl 11) or qrcBitNumIntl(stateIn, 28, 17) or
            qrcBitNumIntl(stateIn, 27, 18) or ((stateIn and 0x0000000f) shl 9) or qrcBitNumIntl(stateIn, 0, 23)
        val lrg = intArrayOf(
            ((t1 ushr 24) and 0xFF) xor (key[0].toInt() and 0xFF),
            ((t1 ushr 16) and 0xFF) xor (key[1].toInt() and 0xFF),
            ((t1 ushr 8) and 0xFF) xor (key[2].toInt() and 0xFF),
            ((t2 ushr 24) and 0xFF) xor (key[3].toInt() and 0xFF),
            ((t2 ushr 16) and 0xFF) xor (key[4].toInt() and 0xFF),
            ((t2 ushr 8) and 0xFF) xor (key[5].toInt() and 0xFF),
        )
        val state = (QRC_SBOX[0][qrcSBoxBit(lrg[0] ushr 2)] shl 28) or
            (QRC_SBOX[1][qrcSBoxBit(((lrg[0] and 0x03) shl 4) or (lrg[1] ushr 4))] shl 24) or
            (QRC_SBOX[2][qrcSBoxBit(((lrg[1] and 0x0f) shl 2) or (lrg[2] ushr 6))] shl 20) or
            (QRC_SBOX[3][qrcSBoxBit(lrg[2] and 0x3f)] shl 16) or
            (QRC_SBOX[4][qrcSBoxBit(lrg[3] ushr 2)] shl 12) or
            (QRC_SBOX[5][qrcSBoxBit(((lrg[3] and 0x03) shl 4) or (lrg[4] ushr 4))] shl 8) or
            (QRC_SBOX[6][qrcSBoxBit(((lrg[4] and 0x0f) shl 2) or (lrg[5] ushr 6))] shl 4) or
            QRC_SBOX[7][qrcSBoxBit(lrg[5] and 0x3f)]
        return qrcBitNumIntl(state, 15, 0) or qrcBitNumIntl(state, 6, 1) or qrcBitNumIntl(state, 19, 2) or
            qrcBitNumIntl(state, 20, 3) or qrcBitNumIntl(state, 28, 4) or qrcBitNumIntl(state, 11, 5) or
            qrcBitNumIntl(state, 27, 6) or qrcBitNumIntl(state, 16, 7) or qrcBitNumIntl(state, 0, 8) or
            qrcBitNumIntl(state, 14, 9) or qrcBitNumIntl(state, 22, 10) or qrcBitNumIntl(state, 25, 11) or
            qrcBitNumIntl(state, 4, 12) or qrcBitNumIntl(state, 17, 13) or qrcBitNumIntl(state, 30, 14) or
            qrcBitNumIntl(state, 9, 15) or qrcBitNumIntl(state, 1, 16) or qrcBitNumIntl(state, 7, 17) or
            qrcBitNumIntl(state, 23, 18) or qrcBitNumIntl(state, 13, 19) or qrcBitNumIntl(state, 31, 20) or
            qrcBitNumIntl(state, 26, 21) or qrcBitNumIntl(state, 2, 22) or qrcBitNumIntl(state, 8, 23) or
            qrcBitNumIntl(state, 18, 24) or qrcBitNumIntl(state, 12, 25) or qrcBitNumIntl(state, 29, 26) or
            qrcBitNumIntl(state, 5, 27) or qrcBitNumIntl(state, 21, 28) or qrcBitNumIntl(state, 10, 29) or
            qrcBitNumIntl(state, 3, 30) or qrcBitNumIntl(state, 24, 31)
    }

    private fun qrcDesCrypt(input: ByteArray, key: Array<ByteArray>): ByteArray {
        var (s0, s1) = qrcInitialPermutation(input)
        for (i in 0 until 15) {
            val prev = s1
            s1 = qrcF(s1, key[i]) xor s0
            s0 = prev
        }
        s0 = qrcF(s1, key[15]) xor s0
        return qrcInversePermutation(s0, s1)
    }

    private fun qrcKeySchedule(key: ByteArray, mode: Int): Array<ByteArray> {
        val schedule = Array(16) { ByteArray(6) }
        var c = 0
        var d = 0
        for (i in 0 until 28) {
            c += qrcBitNum(key, QRC_KEY_PERM_C[i], 31 - i)
            d += qrcBitNum(key, QRC_KEY_PERM_D[i], 31 - i)
        }
        for (i in 0 until 16) {
            val shift = QRC_KEY_RND_SHIFT[i]
            c = ((c shl shift) or (c ushr (28 - shift))) and 0xfffffff0.toInt()
            d = ((d shl shift) or (d ushr (28 - shift))) and 0xfffffff0.toInt()
            val toGen = if (mode == 0) 15 - i else i
            for (j in 0 until 24) {
                val b = schedule[toGen][j / 8].toInt() or qrcBitNumIntr(c, QRC_KEY_COMP[j], 7 - (j % 8))
                schedule[toGen][j / 8] = b.toByte()
            }
            for (j in 24 until 48) {
                val b = schedule[toGen][j / 8].toInt() or qrcBitNumIntr(d, QRC_KEY_COMP[j] - 27, 7 - (j % 8))
                schedule[toGen][j / 8] = b.toByte()
            }
        }
        return schedule
    }

    // --- 3. Kugou KRC & Signing & RSA ---

    const val KUGOU_SIGN_KEY = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
    const val KUGOU_LITE_SIGN = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"
    const val KUGOU_ANDROID_SIGN = "OIlwieks28dk2k092lksi2UIkp"
    const val KUGOU_LITE_KEY = "185672dd44712f60bb1736df5a377e82"

    private val KRC_KEY = byteArrayOf(
        0x40, 0x47, 0x61, 0x77, 0x5e, 0x32, 0x74, 0x47,
        0x51, 0x36, 0x31, 0x2d, 0xce.toByte(), 0xd2.toByte(), 0x6e, 0x69
    )

    private const val KUGOU_DEV_RSA_PUBKEY =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDECi0Np2UR87scwrvTr72L6oO01rBbbBPriSDFPxr3Z5syug0O24QyQO8bg27+0+4kBzTBTBOZ/WWU0WryL1JSXRTXLgFVxtzIY41Pe7lPOgsfTCn5kZcvKhYKJesKnnJDNr5/abvTGf+rHG3YRwsCHcQ08/q6ifSioBszvb3QiwIDAQAB"

    private val kugouRsaPubKey: RsaPublicKeyNumbers by lazy {
        parseX509RsaPublicKey(base64Decode(KUGOU_DEV_RSA_PUBKEY))
    }

    fun kugouSignWeb(params: Map<String, String>): String {
        val joined = params.entries
            .filter { it.key != "signature" }
            .map { "${it.key}=${it.value}" }
            .sorted()
            .joinToString("")
        return md5Hex(KUGOU_SIGN_KEY + joined + KUGOU_SIGN_KEY)
    }

    fun kugouSignAndroid(params: Map<String, String>, rawBody: String = "", salt: String = KUGOU_LITE_SIGN): String {
        val joined = params.entries
            .filter { it.key != "signature" }
            .map { "${it.key}=${it.value}" }
            .sorted()
            .joinToString("")
        return md5Hex(salt + joined + rawBody + salt)
    }

    fun kugouPlaylistAesEncrypt(plainJson: String): Pair<String, String> {
        val key = randomBase62(6).lowercase()
        val digest = md5Hex(key)
        val aesKey = digest.substring(0, 16).encodeToByteArray()
        val aesIv = digest.substring(16, 32).encodeToByteArray()
        val cipherBytes = aesEncryptCbc(plainJson.encodeToByteArray(), aesKey, aesIv)
        return key to base64Encode(cipherBytes)
    }

    fun kugouPlaylistAesDecrypt(rawBytes: ByteArray, key: String): String {
        val digest = md5Hex(key)
        val aesKey = digest.substring(0, 16).encodeToByteArray()
        val aesIv = digest.substring(16, 32).encodeToByteArray()
        val plain = aesDecryptCbc(rawBytes, aesKey, aesIv)
        return plain.decodeToString()
    }

    fun kugouCalculateMid(guid: String): String =
        BigInteger.fromByteArray(md5Bytes(guid.encodeToByteArray()), Sign.POSITIVE).toString(10)

    /**
     * KuGou RSA/ECB/PKCS1Padding encryption (PKCS#1 v1.5 Type 2 block -> 256-char uppercase hex).
     */
    fun kugouEncryptDevRsa(plainJson: String): String {
        val pubKey = kugouRsaPubKey
        val source = plainJson.encodeToByteArray()
        val blockSize = pubKey.blockSizeBytes
        require(source.size <= blockSize - 11) { "KuGou PKCS#1 RSA payload too long: ${source.size}" }

        val psLen = blockSize - source.size - 3
        val em = ByteArray(blockSize)
        em[0] = 0x00
        em[1] = 0x02
        val rnd = PlatformCrypto.secureRandomBytes(psLen * 2)
        var rIdx = 0
        for (i in 0 until psLen) {
            var b = 0
            while (b == 0) {
                if (rIdx < rnd.size) {
                    b = rnd[rIdx++].toInt() and 0xFF
                } else {
                    b = Random.nextInt(1, 256)
                }
            }
            em[2 + i] = b.toByte()
        }
        em[2 + psLen] = 0x00
        source.copyInto(em, destinationOffset = 3 + psLen)

        return bigModPow(BigInteger.fromByteArray(em, Sign.POSITIVE), pubKey.exponent, pubKey.modulus)
            .toString(16)
            .padStart(blockSize * 2, '0')
            .uppercase()
    }

    /**
     * KuGou Lite raw RSA encryption (zero-padded 128-byte block -> m^e mod n, 256-char uppercase hex).
     * Used by userinfo.user.kugou.com/v2/get_grade_info and usercenter endpoints.
     */
    fun kugouRawRsaEncryptLite(plainJson: String): String {
        val pubKey = kugouRsaPubKey
        val source = plainJson.encodeToByteArray()
        val blockSize = pubKey.blockSizeBytes
        require(source.size <= blockSize) { "KuGou RSA payload too long: ${source.size}" }
        val padded = ByteArray(blockSize)
        source.copyInto(padded)
        return bigModPow(BigInteger.fromByteArray(padded, Sign.POSITIVE), pubKey.exponent, pubKey.modulus)
            .toString(16)
            .padStart(blockSize * 2, '0')
            .uppercase()
    }

    fun decryptKrcBase64(b64: String): String {
        val raw = base64Decode(b64)
        require(raw.size >= 4) { "KRC payload too short" }
        val enc = raw.copyOfRange(4, raw.size)
        for (i in enc.indices) {
            enc[i] = (enc[i].toInt() xor KRC_KEY[i % KRC_KEY.size].toInt()).toByte()
        }
        return zlibInflate(enc).decodeToString()
    }

    // --- 4. Kuwo NewLyric ("yeelion" XOR + zlib + GB18030) ---

    private val KUWO_YEELION = ByteEncoding.encodeAscii("yeelion")

    fun kuwoEncryptNewLyricParam(plain: String): String {
        val bytes = plain.encodeToByteArray()
        for (i in bytes.indices) {
            bytes[i] = (bytes[i].toInt() xor KUWO_YEELION[i % KUWO_YEELION.size].toInt()).toByte()
        }
        return base64Encode(bytes)
    }

    fun kuwoDecryptNewLyric(rawResp: ByteArray): String? {
        val headerPrefix = ByteEncoding.encodeAscii("tp=content")
        if (rawResp.size < headerPrefix.size) return null
        for (i in headerPrefix.indices) {
            if (rawResp[i] != headerPrefix[i]) return null
        }
        var sepIdx = -1
        for (i in 0 until rawResp.size - 3) {
            if (rawResp[i] == 13.toByte() && rawResp[i + 1] == 10.toByte() &&
                rawResp[i + 2] == 13.toByte() && rawResp[i + 3] == 10.toByte()
            ) {
                sepIdx = i
                break
            }
        }
        if (sepIdx < 0) return null
        val inflated = zlibInflate(rawResp.copyOfRange(sepIdx + 4, rawResp.size))
        val decoded = base64Decode(ByteEncoding.decodeAscii(inflated))
        for (i in decoded.indices) {
            decoded[i] = (decoded[i].toInt() xor KUWO_YEELION[i % KUWO_YEELION.size].toInt()).toByte()
        }
        return PlatformText.decodeGb18030(decoded) ?: decoded.decodeToString()
    }

    // --- 5. Migu Audio Magic & Z3D Decryption ---

    private val MIGU_Z3D_KEY = "308202333082019c".encodeToByteArray()
    private val MIGU_Z3D_IV = ByteArray(16) { it.toByte() }
    private val MIGU_Z3D_APPCODE_CT = fromHex("AEEAC71705A68955A931A6FE01E728FFF64971E61CEAF00AE3EA43C3E0583383")

    fun isAudioMagic(data: ByteArray): Boolean {
        if (data.size < 4) return false
        if (data[0] == 'f'.code.toByte() && data[1] == 'L'.code.toByte() && data[2] == 'a'.code.toByte() && data[3] == 'C'.code.toByte()) return true
        if (data.size >= 12 &&
            data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
            data[8] == 'W'.code.toByte() && data[9] == 'A'.code.toByte() && data[10] == 'V'.code.toByte() && data[11] == 'E'.code.toByte()
        ) return true
        if (data[0] == 'O'.code.toByte() && data[1] == 'g'.code.toByte() && data[2] == 'g'.code.toByte() && data[3] == 'S'.code.toByte()) return true
        if (data[0] == 'I'.code.toByte() && data[1] == 'D'.code.toByte() && data[2] == '3'.code.toByte()) return true
        if (data.size >= 8 && data[4] == 'f'.code.toByte() && data[5] == 't'.code.toByte() && data[6] == 'y'.code.toByte() && data[7] == 'p'.code.toByte()) return true
        if ((data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xE0) == 0xE0) return true
        return false
    }

    fun detectAudioExt(data: ByteArray, fallback: String = "mp3"): String {
        if (data.size >= 4) {
            if (data[0] == 'f'.code.toByte() && data[1] == 'L'.code.toByte() && data[2] == 'a'.code.toByte() && data[3] == 'C'.code.toByte()) return "flac"
            if (data.size >= 12 &&
                data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
                data[8] == 'W'.code.toByte() && data[9] == 'A'.code.toByte() && data[10] == 'V'.code.toByte() && data[11] == 'E'.code.toByte()
            ) return "wav"
            if (data[0] == 'O'.code.toByte() && data[1] == 'g'.code.toByte() && data[2] == 'g'.code.toByte() && data[3] == 'S'.code.toByte()) return "ogg"
            if (data[0] == 'I'.code.toByte() && data[1] == 'D'.code.toByte() && data[2] == '3'.code.toByte()) return "mp3"
            if (data.size >= 8 && data[4] == 'f'.code.toByte() && data[5] == 't'.code.toByte() && data[6] == 'y'.code.toByte() && data[7] == 'p'.code.toByte()) return "m4a"
            if ((data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xE0) == 0xE0) return "mp3"
        }
        return fallback.ifBlank { "mp3" }
    }

    fun detectAudioExt(file: KmpFile, fallback: String = "mp3"): String {
        if (!file.exists() || file.length() < 4L) return fallback.ifBlank { "mp3" }
        val head = ByteArray(16)
        val n = file.useSource { src -> src.read(head) }
        if (n <= 0) return fallback.ifBlank { "mp3" }
        return detectAudioExt(head.copyOf(n), fallback)
    }

    fun decryptMiguZ3D(data: ByteArray, fileKey: String): ByteArray {
        if (isAudioMagic(data)) return data
        val payload = if (data.size > 3 && data[0] == 'Z'.code.toByte() && data[1] == '3'.code.toByte() && data[2] == 'D'.code.toByte()) {
            data.copyOfRange(3, data.size)
        } else {
            data
        }
        val appCode = aesDecryptCbc(MIGU_Z3D_APPCODE_CT, MIGU_Z3D_KEY, MIGU_Z3D_IV, noPadding = true)
        val combined = appCode + fileKey.trim().encodeToByteArray()
        val streamKey = ByteEncoding.encodeAscii(md5Hex(combined).uppercase())
        val plain = ByteArray(payload.size)
        for (i in payload.indices) {
            plain[i] = ((payload[i].toInt() - streamKey[i and 31].toInt()) and 0xFF).toByte()
        }
        require(isAudioMagic(plain)) { "Migu Z3D decrypt failed magic check" }
        return plain
    }

    /**
     * Streaming file-to-file Migu Z3D decryption (constant ~64 KB RAM even for 100MB+ Master FLAC).
     */
    fun decryptMiguZ3DFile(inFile: KmpFile, outFile: KmpFile, fileKey: String) {
        val head = ByteArray(16)
        val headLen = inFile.useSource { it.read(head) }.coerceAtLeast(0)
        if (headLen >= 4 && isAudioMagic(head.copyOf(headLen))) {
            inFile.useSource { inp ->
                outFile.useSink { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            return
        }
        val hasZ3dPrefix = headLen >= 3 &&
            head[0] == 'Z'.code.toByte() && head[1] == '3'.code.toByte() && head[2] == 'D'.code.toByte()
        val appCode = aesDecryptCbc(MIGU_Z3D_APPCODE_CT, MIGU_Z3D_KEY, MIGU_Z3D_IV, noPadding = true)
        val combined = appCode + fileKey.trim().encodeToByteArray()
        val streamKey = ByteEncoding.encodeAscii(md5Hex(combined).uppercase())

        inFile.useSource { inp ->
            if (hasZ3dPrefix) {
                inp.skip(3L)
            }
            outFile.useSink { out ->
                val buf = ByteArray(64 * 1024)
                var pos = 0L
                var checkedMagic = false
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    for (i in 0 until n) {
                        val keyByte = streamKey[((pos + i) and 31L).toInt()].toInt()
                        buf[i] = ((buf[i].toInt() - keyByte) and 0xFF).toByte()
                    }
                    if (!checkedMagic) {
                        checkedMagic = true
                        require(isAudioMagic(buf.copyOf(minOf(n, 16)))) { "Migu Z3D decrypt failed magic check" }
                    }
                    out.write(buf, 0, n)
                    pos += n
                }
            }
        }
    }

    // --- 6. Soda (汽水音乐) CENC AES-128-CTR Audio Decryption ---

    fun sodaExtractAesKey(playAuth: String): ByteArray {
        val bytesData = base64Decode(playAuth)
        require(bytesData.size >= 3) { "Invalid Soda playAuth" }
        val paddingLen = ((bytesData[0].toInt() and 0xFF) xor
            (bytesData[1].toInt() and 0xFF) xor
            (bytesData[2].toInt() and 0xFF)) - 48
        require(paddingLen >= 0 && bytesData.size >= paddingLen + 2) { "Invalid Soda playAuth padding" }
        val innerInput = bytesData.copyOfRange(1, bytesData.size - paddingLen)
        val buff = ByteArray(2 + innerInput.size)
        buff[0] = 0xFA.toByte()
        buff[1] = 0x55.toByte()
        innerInput.copyInto(buff, destinationOffset = 2)
        val tmpBuff = ByteArray(innerInput.size)
        for (i in innerInput.indices) {
            var v = ((innerInput[i].toInt() and 0xFF) xor (buff[i].toInt() and 0xFF)) - i.countOneBits() - 21
            while (v < 0) v += 255
            tmpBuff[i] = v.toByte()
        }
        val firstChar = (tmpBuff[0].toInt() and 0xFF).toChar()
        val skipBytes = when (firstChar) {
            in '0'..'9' -> firstChar - '0'
            in 'a'..'z' -> firstChar - 'a' + 10
            else -> 0xFF
        }
        val endIndex = 1 + (bytesData.size - paddingLen - 2) - skipBytes
        require(endIndex > 1 && endIndex <= tmpBuff.size) { "Invalid Soda key bounds" }
        val hexKey = ByteEncoding.decodeAscii(tmpBuff, 1, endIndex - 1)
        return fromHex(hexKey)
    }

    private data class Mp4Box(val type: String, val offset: Int, val headerSize: Int, val size: Int) {
        val dataStart: Int get() = offset + headerSize
        val end: Int get() = offset + size
    }

    private fun readU32BE(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFFL) shl 24) or
            ((buf[off + 1].toLong() and 0xFFL) shl 16) or
            ((buf[off + 2].toLong() and 0xFFL) shl 8) or
            (buf[off + 3].toLong() and 0xFFL)

    private fun readI64BE(buf: ByteArray, off: Int): Long =
        (readU32BE(buf, off) shl 32) or readU32BE(buf, off + 4)

    private fun readU16BE(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun iterMp4Boxes(buf: ByteArray, start: Int, end: Int): List<Mp4Box> {
        val boxes = mutableListOf<Mp4Box>()
        var ptr = start
        while (ptr + 8 <= end) {
            var sz = readU32BE(buf, ptr)
            val type = ByteEncoding.decodeIso88591(buf, ptr + 4, 4)
            var hdr = 8
            if (sz == 1L && ptr + 16 <= end) {
                sz = readI64BE(buf, ptr + 8)
                hdr = 16
            } else if (sz == 0L) {
                sz = (end - ptr).toLong()
            }
            if (sz < hdr || ptr + sz > end) break
            boxes.add(Mp4Box(type, ptr, hdr, sz.toInt()))
            ptr += sz.toInt()
        }
        return boxes
    }

    private fun findMp4BoxRecursive(buf: ByteArray, start: Int, end: Int, targetType: String): Mp4Box? {
        for (box in iterMp4Boxes(buf, start, end)) {
            if (box.type == targetType) return box
            val childStart = when (box.type) {
                "moov", "trak", "mdia", "minf", "stbl", "sinf", "schi" -> box.dataStart
                "stsd" -> box.dataStart + 8
                "enca", "mp4a", "alac", "fLaC" -> box.dataStart + 28
                else -> -1
            }
            if (childStart in box.dataStart until box.end) {
                val found = findMp4BoxRecursive(buf, childStart, box.end, targetType)
                if (found != null) return found
            }
        }
        return null
    }

    fun decryptSodaMp4(mp4Bytes: ByteArray, playAuth: String): ByteArray {
        if (playAuth.isBlank()) return mp4Bytes
        val key = sodaExtractAesKey(playAuth)
        val out = mp4Bytes.copyOf()
        val topBoxes = iterMp4Boxes(out, 0, out.size)
        val moov = topBoxes.firstOrNull { it.type == "moov" } ?: return out
        val mdat = topBoxes.firstOrNull { it.type == "mdat" } ?: return out
        val stbl = findMp4BoxRecursive(out, moov.dataStart, moov.end, "stbl") ?: return out
        val stsz = findMp4BoxRecursive(out, stbl.dataStart, stbl.end, "stsz") ?: return out
        val tenc = findMp4BoxRecursive(out, stbl.dataStart, stbl.end, "tenc")
        val senc = findMp4BoxRecursive(out, moov.dataStart, moov.end, "senc")
            ?: findMp4BoxRecursive(out, stbl.dataStart, stbl.end, "senc")
            ?: return out

        val sampleSizeFixed = readU32BE(out, stsz.dataStart + 4).toInt()
        val sampleCount = readU32BE(out, stsz.dataStart + 8).toInt()
        val sampleSizes = IntArray(sampleCount) { idx ->
            if (sampleSizeFixed != 0) sampleSizeFixed else readU32BE(out, stsz.dataStart + 12 + idx * 4).toInt()
        }

        val ivSize = if (tenc != null && tenc.dataStart + 7 < tenc.end) {
            val v = out[tenc.dataStart + 7].toInt() and 0xFF
            if (v == 8 || v == 16) v else 8
        } else 8

        val sencFlags = readU32BE(out, senc.dataStart).toInt() and 0x00FFFFFF
        val hasSubsamples = (sencFlags and 0x02) != 0
        val sencCount = readU32BE(out, senc.dataStart + 4).toInt()
        var sPtr = senc.dataStart + 8
        val sencIvs = ArrayList<ByteArray>(sencCount)
        val sencSubs = ArrayList<List<Pair<Int, Int>>>(sencCount)
        for (i in 0 until sencCount) {
            if (sPtr + ivSize > senc.end) break
            val iv = out.copyOfRange(sPtr, sPtr + ivSize)
            sPtr += ivSize
            sencIvs.add(iv)
            if (hasSubsamples && sPtr + 2 <= senc.end) {
                val subCount = readU16BE(out, sPtr)
                sPtr += 2
                val subs = ArrayList<Pair<Int, Int>>(subCount)
                for (j in 0 until subCount) {
                    if (sPtr + 6 > senc.end) break
                    val clear = readU16BE(out, sPtr)
                    val enc = readU32BE(out, sPtr + 2).toInt()
                    sPtr += 6
                    subs.add(clear to enc)
                }
                sencSubs.add(subs)
            } else {
                sencSubs.add(emptyList())
            }
        }

        var readPtr = mdat.dataStart
        for (i in sampleSizes.indices) {
            val len = sampleSizes[i]
            if (readPtr + len > mdat.end) break
            if (i < sencIvs.size) {
                val fullIv = ByteArray(16)
                sencIvs[i].copyInto(fullIv, destinationOffset = 0, startIndex = 0, endIndex = minOf(16, sencIvs[i].size))
                val ctr = AesCtrStream(key, fullIv)
                val subs = sencSubs[i]
                if (subs.isEmpty()) {
                    ctr.updateInPlace(out, readPtr, len)
                } else {
                    var pos = readPtr
                    val sampleEnd = readPtr + len
                    for ((clear, enc) in subs) {
                        pos = minOf(pos + clear, sampleEnd)
                        val encLen = minOf(enc, sampleEnd - pos)
                        if (encLen > 0) {
                            ctr.updateInPlace(out, pos, encLen)
                            pos += encLen
                        }
                    }
                }
            }
            readPtr += len
        }

        // Patch stsd: replace "enca" with original format from frma (or "mp4a")
        val stsd = findMp4BoxRecursive(out, stbl.dataStart, stbl.end, "stsd")
        if (stsd != null) {
            val enca = ByteEncoding.encodeAscii("enca")
            val frma = ByteEncoding.encodeAscii("frma")
            var encaPos = -1
            var origFmt = ByteEncoding.encodeAscii("mp4a")
            for (p in stsd.dataStart..stsd.end - 4) {
                if (encaPos < 0 && out[p] == enca[0] && out[p + 1] == enca[1] && out[p + 2] == enca[2] && out[p + 3] == enca[3]) {
                    encaPos = p
                }
                if (out[p] == frma[0] && out[p + 1] == frma[1] && out[p + 2] == frma[2] && out[p + 3] == frma[3] && p + 8 <= stsd.end) {
                    origFmt = out.copyOfRange(p + 4, p + 8)
                }
            }
            if (encaPos >= 0) {
                origFmt.copyInto(out, destinationOffset = encaPos, startIndex = 0, endIndex = 4)
            }
        }
        return out
    }

    private data class FileMp4Box(
        val type: String,
        val start: Long,
        val headerSize: Int,
        val size: Long,
    ) {
        val dataStart: Long get() = start + headerSize
        val end: Long get() = start + size
    }

    private fun readFullyAt(handle: okio.FileHandle, offset: Long, dst: ByteArray, length: Int = dst.size): Boolean {
        var done = 0
        while (done < length) {
            val n = handle.read(offset + done, dst, done, length - done)
            if (n <= 0) return false
            done += n
        }
        return true
    }

    private fun readFileBoxHeader(handle: okio.FileHandle, pos: Long, limit: Long): FileMp4Box? {
        if (pos + 8 > limit) return null
        val hdr = ByteArray(16)
        if (!readFullyAt(handle, pos, hdr, 8)) return null
        var size = readU32BE(hdr, 0)
        var headerSize = 8
        if (size == 1L) {
            if (pos + 16 > limit || !readFullyAt(handle, pos + 8, hdr, 8)) return null
            val hi = readU32BE(hdr, 0)
            val lo = readU32BE(hdr, 4)
            size = (hi shl 32) or lo
            headerSize = 16
        } else if (size == 0L) {
            size = limit - pos
        }
        if (size < headerSize || pos + size > limit) return null
        return FileMp4Box(ByteEncoding.decodeIso88591(hdr, 4, 4), pos, headerSize, size)
    }

    private fun iterFileBoxes(handle: okio.FileHandle, start: Long, end: Long): List<FileMp4Box> {
        val boxes = ArrayList<FileMp4Box>()
        var ptr = start
        var guard = 0
        while (ptr + 8 <= end && guard++ < 100_000) {
            val box = readFileBoxHeader(handle, ptr, end) ?: break
            boxes.add(box)
            if (box.size <= 0) break
            ptr = box.end
        }
        return boxes
    }

    private fun findFileBoxRecursive(
        handle: okio.FileHandle,
        start: Long,
        end: Long,
        targetType: String,
        depth: Int = 0,
    ): FileMp4Box? {
        if (depth > 8) return null
        for (box in iterFileBoxes(handle, start, end)) {
            if (box.type == targetType) return box
            val childStart = when (box.type) {
                "moov", "trak", "mdia", "minf", "stbl", "sinf", "schi" -> box.dataStart
                "stsd" -> box.dataStart + 8
                "enca", "mp4a", "alac", "fLaC" -> box.dataStart + 28
                else -> -1L
            }
            if (childStart in box.dataStart until box.end) {
                val found = findFileBoxRecursive(handle, childStart, box.end, targetType, depth + 1)
                if (found != null) return found
            }
        }
        return null
    }

    private fun decryptFileRange(
        handle: okio.FileHandle,
        ctr: AesCtrStream,
        start: Long,
        length: Long,
        inBuf: ByteArray,
    ): Boolean {
        var off = start
        val end = start + length
        while (off < end) {
            val n = minOf(inBuf.size.toLong(), end - off).toInt()
            if (!readFullyAt(handle, off, inBuf, n)) return false
            ctr.updateInPlace(inBuf, 0, n)
            handle.write(off, inBuf, 0, n)
            off += n
        }
        return true
    }

    fun decryptSodaMp4File(input: com.gomusicdl.shared.platform.KmpFile, output: com.gomusicdl.shared.platform.KmpFile, playAuth: String): Boolean {
        if (!input.exists() || input.length() < 16L || playAuth.isBlank()) return false
        val ok = try {
            val key = sodaExtractAesKey(playAuth)
            output.delete()
            com.gomusicdl.shared.data.AudioMetadataTagger.streamCopy(input, output)
            output.useReadWriteHandle { handle ->
                val fileLen = handle.size()
                val topBoxes = iterFileBoxes(handle, 0L, fileLen)
                val moov = topBoxes.firstOrNull { it.type == "moov" } ?: return@useReadWriteHandle false
                val mdat = topBoxes.firstOrNull { it.type == "mdat" } ?: return@useReadWriteHandle false
                val stbl = findFileBoxRecursive(handle, moov.dataStart, moov.end, "stbl") ?: return@useReadWriteHandle false
                val stsd = findFileBoxRecursive(handle, stbl.dataStart, stbl.end, "stsd") ?: return@useReadWriteHandle false
                val stsz = findFileBoxRecursive(handle, stbl.dataStart, stbl.end, "stsz") ?: return@useReadWriteHandle false

                if (stsd.end - stsd.dataStart > 8L * 1024 * 1024) return@useReadWriteHandle false
                val stsdBytes = ByteArray((stsd.end - stsd.dataStart).toInt())
                if (!readFullyAt(handle, stsd.dataStart, stsdBytes)) return@useReadWriteHandle false
                var encaPos = -1
                var origFmt: ByteArray? = null
                for (p in 0..stsdBytes.size - 4) {
                    if (encaPos < 0 && stsdBytes[p] == 'e'.code.toByte() && stsdBytes[p + 1] == 'n'.code.toByte() &&
                        stsdBytes[p + 2] == 'c'.code.toByte() && stsdBytes[p + 3] == 'a'.code.toByte()
                    ) {
                        encaPos = p
                    }
                    if (p + 8 <= stsdBytes.size && stsdBytes[p] == 'f'.code.toByte() && stsdBytes[p + 1] == 'r'.code.toByte() &&
                        stsdBytes[p + 2] == 'm'.code.toByte() && stsdBytes[p + 3] == 'a'.code.toByte()
                    ) {
                        origFmt = stsdBytes.copyOfRange(p + 4, p + 8)
                    }
                }
                val senc = findFileBoxRecursive(handle, moov.dataStart, moov.end, "senc")
                if (encaPos < 0) return@useReadWriteHandle senc == null
                if (senc == null) return@useReadWriteHandle false

                if (stsz.dataStart + 12 > stsz.end) return@useReadWriteHandle false
                val stszHead = ByteArray(12)
                if (!readFullyAt(handle, stsz.dataStart, stszHead)) return@useReadWriteHandle false
                val sampleSizeFixed = readU32BE(stszHead, 4).toInt()
                val sampleCount = readU32BE(stszHead, 8).toInt()
                if (sampleCount < 0 || sampleCount > 1_000_000) return@useReadWriteHandle false
                val sampleSizes = IntArray(sampleCount)
                if (sampleSizeFixed != 0) {
                    if (sampleSizeFixed < 0) return@useReadWriteHandle false
                    sampleSizes.fill(sampleSizeFixed)
                } else {
                    val sizeBytes = ByteArray(sampleCount * 4)
                    if (stsz.dataStart + 12 + sizeBytes.size > stsz.end) return@useReadWriteHandle false
                    if (!readFullyAt(handle, stsz.dataStart + 12, sizeBytes)) return@useReadWriteHandle false
                    for (i in 0 until sampleCount) {
                        val sz = readU32BE(sizeBytes, i * 4).toInt()
                        if (sz < 0) return@useReadWriteHandle false
                        sampleSizes[i] = sz
                    }
                }

                val tenc = findFileBoxRecursive(handle, stbl.dataStart, stbl.end, "tenc")
                var ivSize = 8
                if (tenc != null && tenc.dataStart + 7 < tenc.end) {
                    val b = ByteArray(1)
                    if (readFullyAt(handle, tenc.dataStart + 7, b)) {
                        val v = b[0].toInt() and 0xFF
                        if (v == 8 || v == 16) ivSize = v
                    }
                }

                if (senc.end - senc.dataStart > 32L * 1024 * 1024) return@useReadWriteHandle false
                val sencBytes = ByteArray((senc.end - senc.dataStart).toInt())
                if (!readFullyAt(handle, senc.dataStart, sencBytes)) return@useReadWriteHandle false
                if (sencBytes.size < 8) return@useReadWriteHandle false
                val sencFlags = readU32BE(sencBytes, 0).toInt() and 0x00FFFFFF
                val hasSubsamples = (sencFlags and 0x02) != 0
                val sencCount = readU32BE(sencBytes, 4).toInt()
                if (sencCount <= 0 || sencCount > 1_000_000) return@useReadWriteHandle false
                var sPtr = 8
                val sencIvs = ArrayList<ByteArray>(minOf(sencCount, sampleCount))
                val sencSubs = ArrayList<List<Pair<Int, Int>>>(minOf(sencCount, sampleCount))
                for (i in 0 until sencCount) {
                    if (sPtr + ivSize > sencBytes.size) break
                    val iv = sencBytes.copyOfRange(sPtr, sPtr + ivSize)
                    sPtr += ivSize
                    sencIvs.add(iv)
                    if (hasSubsamples && sPtr + 2 <= sencBytes.size) {
                        val subCount = readU16BE(sencBytes, sPtr)
                        sPtr += 2
                        val subs = ArrayList<Pair<Int, Int>>(subCount)
                        for (j in 0 until subCount) {
                            if (sPtr + 6 > sencBytes.size) break
                            val clear = readU16BE(sencBytes, sPtr)
                            val enc = readU32BE(sencBytes, sPtr + 2).toInt()
                            sPtr += 6
                            subs.add(clear to enc)
                        }
                        sencSubs.add(subs)
                    } else {
                        sencSubs.add(emptyList())
                    }
                }
                if (sencIvs.isEmpty()) return@useReadWriteHandle false

                val inBuf = ByteArray(64 * 1024)
                var readPtr = mdat.dataStart
                for (i in sampleSizes.indices) {
                    val len = sampleSizes[i]
                    if (readPtr + len > mdat.end) return@useReadWriteHandle false
                    if (i < sencIvs.size && len > 0) {
                        val fullIv = ByteArray(16)
                        sencIvs[i].copyInto(fullIv, destinationOffset = 0, startIndex = 0, endIndex = minOf(16, sencIvs[i].size))
                        val ctr = AesCtrStream(key, fullIv)
                        val subs = sencSubs[i]
                        if (subs.isEmpty()) {
                            if (!decryptFileRange(handle, ctr, readPtr, len.toLong(), inBuf)) return@useReadWriteHandle false
                        } else {
                            var pos = readPtr
                            val sampleEnd = readPtr + len
                            for ((clear, enc) in subs) {
                                pos = minOf(pos + clear, sampleEnd)
                                val encLen = minOf(enc.toLong(), sampleEnd - pos).toInt()
                                if (encLen > 0) {
                                    if (!decryptFileRange(handle, ctr, pos, encLen.toLong(), inBuf)) return@useReadWriteHandle false
                                    pos += encLen
                                }
                            }
                        }
                    }
                    readPtr += len
                }

                val orig = origFmt ?: ByteEncoding.encodeAscii("mp4a")
                handle.write(stsd.dataStart + encaPos, orig, 0, 4)
                handle.flush()
                true
            }
        } catch (_: Exception) {
            false
        }
        if (!ok) runCatching { output.delete() }
        return ok
    }

    // --- 7. Qianqian, Jamendo, JOOX Signing ---

    const val QIANQIAN_APP_ID = "16073360"
    private const val QIANQIAN_SECRET = "0b50b02fd0d73a9c4c8c3a781c30845f"

    fun qianqianSignParams(params: MutableMap<String, String>): String {
        params["appid"] = QIANQIAN_APP_ID
        params["timestamp"] = (PlatformTime.currentTimeMillis() / 1000L).toString()
        val raw = params.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" } + QIANQIAN_SECRET
        val sign = md5Hex(raw)
        params["sign"] = sign
        return sign
    }

    fun jamendoXJamCall(apiPath: String): String {
        val r = Random.nextDouble().toString()
        val digest = sha1Hex(apiPath + r)
        return "$$digest*$r~"
    }

    fun jooxPercentEncode(input: String): String {
        val bytes = input.encodeToByteArray()
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val keep = (c in 'a'.code..'z'.code) || (c in 'A'.code..'Z'.code) || (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code ||
                c == '!'.code || c == '*'.code || c == '\''.code || c == '('.code || c == ')'.code
            if (keep) sb.append(c.toChar())
            else sb.append('%').append(HEX_CHARS[c ushr 4].uppercaseChar()).append(HEX_CHARS[c and 0x0F].uppercaseChar())
        }
        return sb.toString()
    }

    fun jooxTrackSecret(orderedParams: List<Pair<String, String>>): String {
        val query = orderedParams.joinToString("&") { (k, v) -> "$k=${jooxPercentEncode(v)}" }
        return md5Hex("Jo0x@t3Nc3nT$query")
    }
}
