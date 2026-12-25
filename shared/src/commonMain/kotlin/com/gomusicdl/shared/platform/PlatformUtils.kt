package com.gomusicdl.shared.platform

expect object PlatformTime {
    fun currentTimeMillis(): Long
    fun formatDateKey(timeMs: Long): String
    fun formatDateTimeMinute(timeMs: Long): String
}

expect object PlatformText {
    fun normalizeNfkc(text: String): String
    fun compareChinesePinyin(a: String, b: String): Int
    fun decodeGb18030(bytes: ByteArray): String?
    fun randomUuid(): String
}

expect class PlatformLock() {
    fun lock()
    fun unlock()
}

/**
 * Inline so that a non-local `return` / `return@withLock` inside [block] is legal on every target.
 * Keeping [PlatformLock] itself non-inline (plain lock/unlock pair) avoids expect/actual inline limits.
 */
inline fun <T> PlatformLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}

object ByteEncoding {
    fun decodeIso88591(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String {
        if (length <= 0) return ""
        val chars = CharArray(length)
        for (i in 0 until length) {
            chars[i] = (bytes[offset + i].toInt() and 0xFF).toChar()
        }
        return chars.concatToString()
    }

    fun encodeIso88591(text: String): ByteArray {
        val out = ByteArray(text.length)
        for (i in text.indices) {
            out[i] = (text[i].code and 0xFF).toByte()
        }
        return out
    }

    fun encodeAscii(text: String): ByteArray {
        val out = ByteArray(text.length)
        for (i in text.indices) {
            val c = text[i].code
            out[i] = (if (c <= 0x7F) c else '?'.code).toByte()
        }
        return out
    }

    fun decodeAscii(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String =
        decodeIso88591(bytes, offset, length)

    fun encodeUtf16Le(text: String): ByteArray {
        val out = ByteArray(text.length * 2)
        for (i in text.indices) {
            val code = text[i].code
            out[i * 2] = (code and 0xFF).toByte()
            out[i * 2 + 1] = ((code ushr 8) and 0xFF).toByte()
        }
        return out
    }

    fun decodeUtf16Le(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String {
        val charCount = length / 2
        if (charCount <= 0) return ""
        val chars = CharArray(charCount)
        for (i in 0 until charCount) {
            val lo = bytes[offset + i * 2].toInt() and 0xFF
            val hi = bytes[offset + i * 2 + 1].toInt() and 0xFF
            chars[i] = ((hi shl 8) or lo).toChar()
        }
        return chars.concatToString()
    }

    fun decodeUtf16Be(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String {
        val charCount = length / 2
        if (charCount <= 0) return ""
        val chars = CharArray(charCount)
        for (i in 0 until charCount) {
            val hi = bytes[offset + i * 2].toInt() and 0xFF
            val lo = bytes[offset + i * 2 + 1].toInt() and 0xFF
            chars[i] = ((hi shl 8) or lo).toChar()
        }
        return chars.concatToString()
    }
}

object NumberFormat {
    fun pad2(value: Int): String = value.toString().padStart(2, '0')

    fun pad2(value: Long): String = value.toString().padStart(2, '0')

    fun oneDecimal(value: Double): String {
        val negative = value < 0.0
        val absTenths = kotlin.math.round(kotlin.math.abs(value) * 10.0).toLong()
        val whole = absTenths / 10L
        val frac = absTenths % 10L
        return (if (negative && (whole > 0L || frac > 0L)) "-" else "") + "$whole.$frac"
    }

    fun twoDecimals(value: Double): String {
        val negative = value < 0.0
        val absHundredths = kotlin.math.round(kotlin.math.abs(value) * 100.0).toLong()
        val whole = absHundredths / 100L
        val frac = absHundredths % 100L
        return (if (negative && (whole > 0L || frac > 0L)) "-" else "") + "$whole.${pad2(frac)}"
    }
}

expect fun <T> runBlockingIo(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T
