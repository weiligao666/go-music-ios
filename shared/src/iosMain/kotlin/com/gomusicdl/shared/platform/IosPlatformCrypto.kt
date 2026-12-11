@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.gomusicdl.shared.platform

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.CC_MD5
import platform.CoreCrypto.CC_MD5_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA1
import platform.CoreCrypto.CC_SHA1_DIGEST_LENGTH
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCBlockSizeAES128
import platform.CoreCrypto.kCCDecrypt
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCOptionECBMode
import platform.CoreCrypto.kCCOptionPKCS7Padding
import platform.CoreCrypto.kCCSuccess
import platform.posix.arc4random_buf
import platform.posix.size_tVar
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2_
import platform.zlib.z_stream
import platform.zlib.zlibVersion

actual object PlatformCrypto {

    actual fun md5(data: ByteArray): ByteArray {
        val digest = UByteArray(CC_MD5_DIGEST_LENGTH)
        digest.usePinned { outPin ->
            if (data.isEmpty()) {
                CC_MD5(null, 0u, outPin.addressOf(0))
            } else {
                data.usePinned { inPin ->
                    CC_MD5(inPin.addressOf(0), data.size.toUInt(), outPin.addressOf(0))
                }
            }
        }
        return digest.asByteArray()
    }

    actual fun sha1(data: ByteArray): ByteArray {
        val digest = UByteArray(CC_SHA1_DIGEST_LENGTH)
        digest.usePinned { outPin ->
            if (data.isEmpty()) {
                CC_SHA1(null, 0u, outPin.addressOf(0))
            } else {
                data.usePinned { inPin ->
                    CC_SHA1(inPin.addressOf(0), data.size.toUInt(), outPin.addressOf(0))
                }
            }
        }
        return digest.asByteArray()
    }

    actual fun aesEncryptCbcPkcs7(plain: ByteArray, key: ByteArray, iv: ByteArray): ByteArray =
        runAes(
            op = kCCEncrypt.toUInt(),
            options = kCCOptionPKCS7Padding.toUInt(),
            input = plain,
            key = key,
            iv = iv,
        )

    actual fun aesDecryptCbc(encrypted: ByteArray, key: ByteArray, iv: ByteArray, noPadding: Boolean): ByteArray =
        runAes(
            op = kCCDecrypt.toUInt(),
            options = if (noPadding) 0u else kCCOptionPKCS7Padding.toUInt(),
            input = encrypted,
            key = key,
            iv = iv,
        )

    actual fun aesEncryptEcbPkcs7(plain: ByteArray, key: ByteArray): ByteArray =
        runAes(
            op = kCCEncrypt.toUInt(),
            options = (kCCOptionPKCS7Padding or kCCOptionECBMode).toUInt(),
            input = plain,
            key = key,
            iv = null,
        )

    actual fun aesEncryptEcbNoPadding(blocks: ByteArray, key: ByteArray): ByteArray {
        require(blocks.size % 16 == 0) { "AES-ECB NoPadding input must be a multiple of 16 bytes" }
        if (blocks.isEmpty()) return ByteArray(0)
        return runAes(
            op = kCCEncrypt.toUInt(),
            options = kCCOptionECBMode.toUInt(),
            input = blocks,
            key = key,
            iv = null,
        )
    }

    private fun runAes(
        op: UInt,
        options: UInt,
        input: ByteArray,
        key: ByteArray,
        iv: ByteArray?,
    ): ByteArray {
        val outCapacity = input.size + kCCBlockSizeAES128.toInt()
        val out = ByteArray(outCapacity.coerceAtLeast(16))
        val safeInput = if (input.isEmpty()) ByteArray(1) else input
        return memScoped {
            val moved = alloc<size_tVar>()
            val status = safeInput.usePinned { inPin ->
                key.usePinned { keyPin ->
                    out.usePinned { outPin ->
                        val inPtr = if (input.isEmpty()) null else inPin.addressOf(0)
                        if (iv != null) {
                            iv.usePinned { ivPin ->
                                CCCrypt(
                                    op,
                                    kCCAlgorithmAES.toUInt(),
                                    options,
                                    keyPin.addressOf(0),
                                    key.size.toULong(),
                                    ivPin.addressOf(0),
                                    inPtr,
                                    input.size.toULong(),
                                    outPin.addressOf(0),
                                    out.size.toULong(),
                                    moved.ptr,
                                )
                            }
                        } else {
                            CCCrypt(
                                op,
                                kCCAlgorithmAES.toUInt(),
                                options,
                                keyPin.addressOf(0),
                                key.size.toULong(),
                                null,
                                inPtr,
                                input.size.toULong(),
                                outPin.addressOf(0),
                                out.size.toULong(),
                                moved.ptr,
                            )
                        }
                    }
                }
            }
            check(status == kCCSuccess) { "CommonCrypto AES failed with status=$status" }
            out.copyOf(moved.value.toInt())
        }
    }

    actual fun zlibInflate(data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        return memScoped {
            val stream = alloc<z_stream>()
            // The K/N zlib binding declares `version` as String? (not CPointer<ByteVar>?).
            // zlib only compares version[0], so the runtime's own version string is the safest value.
            val zlibVer = zlibVersion()?.toKString() ?: "1.2.11"
            val initRc = inflateInit2_(stream.ptr, 15 + 32, zlibVer, sizeOf<z_stream>().toInt())
            check(initRc == Z_OK) { "zlib inflateInit2 failed: $initRc" }
            try {
                val chunks = ArrayList<ByteArray>()
                var totalLen = 0
                val outBuf = ByteArray(4096)
                data.usePinned { inPin ->
                    stream.next_in = inPin.addressOf(0).reinterpret()
                    stream.avail_in = data.size.toUInt()
                    outBuf.usePinned { outPin ->
                        while (true) {
                            stream.next_out = outPin.addressOf(0).reinterpret()
                            stream.avail_out = outBuf.size.toUInt()
                            val rc = inflate(stream.ptr, Z_NO_FLUSH)
                            val produced = outBuf.size - stream.avail_out.toInt()
                            if (produced > 0) {
                                chunks.add(outBuf.copyOf(produced))
                                totalLen += produced
                            }
                            if (rc == Z_STREAM_END) break
                            if (rc != Z_OK) {
                                check(totalLen > 0) { "zlib inflate failed: $rc" }
                                break
                            }
                            if (produced == 0 && stream.avail_in == 0u) break
                        }
                    }
                }
                val result = ByteArray(totalLen)
                var pos = 0
                for (c in chunks) {
                    c.copyInto(result, destinationOffset = pos)
                    pos += c.size
                }
                result
            } finally {
                inflateEnd(stream.ptr)
            }
        }
    }

    actual fun secureRandomBytes(size: Int): ByteArray {
        if (size <= 0) return ByteArray(0)
        val out = ByteArray(size)
        out.usePinned { pin ->
            arc4random_buf(pin.addressOf(0), size.toULong())
        }
        return out
    }
}
