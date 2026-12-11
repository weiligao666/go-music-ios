package com.gomusicdl.shared.platform

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

actual object PlatformCrypto {
    private val secureRandom = SecureRandom()

    actual fun md5(data: ByteArray): ByteArray =
        MessageDigest.getInstance("MD5").digest(data)

    actual fun sha1(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(data)

    actual fun aesEncryptCbcPkcs7(plain: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    actual fun aesDecryptCbc(encrypted: ByteArray, key: ByteArray, iv: ByteArray, noPadding: Boolean): ByteArray {
        val transformation = if (noPadding) "AES/CBC/NoPadding" else "AES/CBC/PKCS5Padding"
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(encrypted)
    }

    actual fun aesEncryptEcbPkcs7(plain: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(plain)
    }

    actual fun aesEncryptEcbNoPadding(blocks: ByteArray, key: ByteArray): ByteArray {
        require(blocks.size % 16 == 0) { "AES-ECB NoPadding input must be a multiple of 16 bytes" }
        if (blocks.isEmpty()) return ByteArray(0)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(blocks)
    }

    actual fun zlibInflate(data: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count > 0) {
                    out.write(buf, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    actual fun secureRandomBytes(size: Int): ByteArray {
        if (size <= 0) return ByteArray(0)
        val out = ByteArray(size)
        secureRandom.nextBytes(out)
        return out
    }
}
