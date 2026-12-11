package com.gomusicdl.shared

import com.gomusicdl.shared.engine.CryptoUtils
import com.gomusicdl.shared.platform.AesCtrStream
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * JVM cross-check proving our KMP pure-Kotlin RSA (X.509 ASN.1 DER + BigInteger modPow)
 * and stateful [AesCtrStream] match Oracle/Temurin JCE `javax.crypto.Cipher` bit-for-bit.
 */
class JvmJceEquivalenceTest {

    @Test
    fun aesEcbAndCbcPrimitivesMatchJceExactly() {
        // AES-128-ECB/PKCS7 (NetEase EAPI + KuGou playlist) must be byte-identical to JCE.
        val eapiKey = "e82ckenh8dichen8".toByteArray(Charsets.US_ASCII)
        val plain = """{"k":"v"}""".toByteArray(Charsets.UTF_8)

        val jceEcb = Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(eapiKey, "AES"))
        }.doFinal(plain)
        assertContentEquals(jceEcb, CryptoUtils.aesEncryptEcb(plain, eapiKey))

        // AES-128-CBC/PKCS7 (KuGou playlist upload, Migu Z3D appcode) must match JCE too.
        val key = "0123456789abcdef".toByteArray(Charsets.US_ASCII)
        val iv = "fedcba9876543210".toByteArray(Charsets.US_ASCII)
        val cbcPlain = "跨平台 CBC 一致性向量 abcdefghijklmnop".toByteArray(Charsets.UTF_8)

        val jceCbc = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(cbcPlain)
        assertContentEquals(jceCbc, CryptoUtils.aesEncryptCbc(cbcPlain, key, iv))

        // AES-128-CBC/NoPadding decrypt (used for the Migu Z3D appcode block) must match too.
        val noPadPlain = ByteArray(32) { (it * 3).toByte() }
        val noPadCt = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(noPadPlain)
        val jceNoPadDec = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(noPadCt)
        val kmpNoPadDec = CryptoUtils.aesDecryptCbc(noPadCt, key, iv, noPadding = true)
        assertContentEquals(noPadPlain, jceNoPadDec)
        assertContentEquals(jceNoPadDec, kmpNoPadDec)
    }

    @Test
    fun neteaseEapiMatchesManualJceConstruction() {
        // Independently rebuild the EAPI ciphertext with JCE to prove the pinned golden vector.
        val key = "e82ckenh8dichen8".toByteArray(Charsets.US_ASCII)
        val sep = "-36cd479b6b5-"
        val path = "/api/v1/test"
        val payload = """{"k":"v"}"""

        fun md5Hex(s: String): String =
            java.security.MessageDigest.getInstance("MD5")
                .digest(s.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        val digest = md5Hex("nobody${path}use${payload}md5forencrypt")
        val plain = "$path$sep$payload$sep$digest"
        val expected = Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }.doFinal(plain.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        assertEquals(expected, CryptoUtils.neteaseEncryptEApi("/eapi/v1/test", payload))
    }

    @Test
    fun aesCtrStreamMatchesJceCipherUpdateAcrossOddSubsamples() {
        val key = CryptoUtils.fromHex("2b7e151628aed2a6abf7158809cf4f3c")
        val iv = CryptoUtils.fromHex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        val input = ByteArray(200) { (it * 37 xor 0x5A).toByte() }

        val jceOut = input.copyOf()
        val jce = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }
        val kmpOut = input.copyOf()
        val kmp = AesCtrStream(key, iv)

        // Interleave clear gaps and non-16-aligned encrypted subsample chunks just like CENC senc boxes
        val subsamples = listOf(5 to 3, 2 to 17, 0 to 1, 7 to 31, 4 to 64, 11 to 49)
        var pos = 0
        for ((clear, enc) in subsamples) {
            pos += clear
            val jceDec = jce.update(jceOut, pos, enc)
            if (jceDec != null) System.arraycopy(jceDec, 0, jceOut, pos, jceDec.size)
            kmp.updateInPlace(kmpOut, pos, enc)
            pos += enc
        }
        assertContentEquals(jceOut, kmpOut)
    }

    @Test
    fun kugouRsaMatchesJcePublicKeyModulusAndPkcs1BlockStructure() {
        val pubB64 =
            "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDECi0Np2UR87scwrvTr72L6oO01rBbbBPriSDFPxr3Z5syug0O24QyQO8bg27+0+4kBzTBTBOZ/WWU0WryL1JSXRTXLgFVxtzIY41Pe7lPOgsfTCn5kZcvKhYKJesKnnJDNr5/abvTGf+rHG3YRwsCHcQ08/q6ifSioBszvb3QiwIDAQAB"
        val pubKey = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(CryptoUtils.base64Decode(pubB64))) as RSAPublicKey

        val payload = """{"clienttime":1730000000,"userid":987654}"""
        val source = payload.toByteArray(Charsets.UTF_8)
        val blockSize = (pubKey.modulus.bitLength() + 7) / 8
        val padded = ByteArray(blockSize).also { source.copyInto(it) }
        val expectedRawHex = java.math.BigInteger(1, padded)
            .modPow(pubKey.publicExponent, pubKey.modulus)
            .toString(16)
            .padStart(blockSize * 2, '0')
            .uppercase()

        assertEquals(expectedRawHex, CryptoUtils.kugouRawRsaEncryptLite(payload))

        // Also verify PKCS#1 v1.5 Type 2 cipher length & hex format
        val pkcs1Hex = CryptoUtils.kugouEncryptDevRsa("""{"aes":"abcdef","uid":123,"token":"tok"}""")
        assertEquals(256, pkcs1Hex.length)
        assertTrue(pkcs1Hex.all { it in '0'..'9' || it in 'A'..'F' })
    }
}
