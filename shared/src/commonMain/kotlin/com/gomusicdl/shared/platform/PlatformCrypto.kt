package com.gomusicdl.shared.platform

expect object PlatformCrypto {
    fun md5(data: ByteArray): ByteArray
    fun sha1(data: ByteArray): ByteArray
    fun aesEncryptCbcPkcs7(plain: ByteArray, key: ByteArray, iv: ByteArray): ByteArray
    fun aesDecryptCbc(encrypted: ByteArray, key: ByteArray, iv: ByteArray, noPadding: Boolean = false): ByteArray
    fun aesEncryptEcbPkcs7(plain: ByteArray, key: ByteArray): ByteArray
    fun aesEncryptEcbNoPadding(blocks: ByteArray, key: ByteArray): ByteArray
    fun zlibInflate(data: ByteArray): ByteArray
    fun secureRandomBytes(size: Int): ByteArray
}

/**
 * Stateful AES-128-CTR stream cipher matching JCE `AES/CTR/NoPadding` (big-endian 128-bit counter)
 * across multi-subsample `update(...)` calls (required by Soda CENC MP4 subsample decryption).
 */
class AesCtrStream(
    private val key: ByteArray,
    initialIv16: ByteArray,
) {
    private val counter = ByteArray(16).also { dst ->
        initialIv16.copyInto(dst, 0, 0, minOf(16, initialIv16.size))
    }
    private var keystream = ByteArray(0)
    private var keystreamPos = 0

    fun updateInPlace(buffer: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        var pos = offset
        var remaining = length

        // 1. Drain any leftover bytes from the active 16-byte keystream block
        while (remaining > 0 && keystreamPos < keystream.size) {
            buffer[pos] = (buffer[pos].toInt() xor keystream[keystreamPos].toInt()).toByte()
            pos++
            keystreamPos++
            remaining--
        }
        if (remaining <= 0) return

        // 2. Process full/partial blocks in batches of up to 256 blocks (4 KB) per native AES call
        val batchBlocksMax = 256
        while (remaining > 0) {
            val blocksNeeded = ((remaining + 15) / 16).coerceAtMost(batchBlocksMax)
            val counterBatch = ByteArray(blocksNeeded * 16)
            for (b in 0 until blocksNeeded) {
                counter.copyInto(counterBatch, destinationOffset = b * 16)
                incrementCounterBigEndian(counter)
            }
            val generated = PlatformCrypto.aesEncryptEcbNoPadding(counterBatch, key)
            val toConsume = minOf(remaining, generated.size)
            for (i in 0 until toConsume) {
                buffer[pos + i] = (buffer[pos + i].toInt() xor generated[i].toInt()).toByte()
            }
            pos += toConsume
            remaining -= toConsume

            if (toConsume < generated.size) {
                // Retain the partially consumed trailing 16-byte block for subsequent subsample updates
                val blockStart = (toConsume / 16) * 16
                keystream = generated.copyOfRange(blockStart, blockStart + 16)
                keystreamPos = toConsume - blockStart
            } else {
                keystream = ByteArray(0)
                keystreamPos = 0
            }
        }
    }

    private fun incrementCounterBigEndian(ctr: ByteArray) {
        for (i in 15 downTo 0) {
            val next = (ctr[i].toInt() and 0xFF) + 1
            ctr[i] = next.toByte()
            if ((next and 0xFF) != 0) break
        }
    }
}
