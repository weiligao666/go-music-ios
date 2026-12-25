package com.gomusicdl.shared.platform

import java.text.Collator
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.nio.charset.Charset

actual object PlatformTime {
    actual fun currentTimeMillis(): Long = System.currentTimeMillis()

    actual fun formatDateKey(timeMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(timeMs))

    actual fun formatDateTimeMinute(timeMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(timeMs))
}

actual object PlatformText {
    private val gb18030Charset: Charset? = runCatching { Charset.forName("GB18030") }.getOrNull()

    actual fun normalizeNfkc(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)

    actual fun compareChinesePinyin(a: String, b: String): Int {
        val collator = Collator.getInstance(Locale.CHINA).apply {
            strength = Collator.PRIMARY
        }
        return collator.compare(a, b)
    }

    actual fun decodeGb18030(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return ""
        val cs = gb18030Charset ?: return null
        return runCatching { String(bytes, cs) }.getOrNull()
    }

    actual fun randomUuid(): String = UUID.randomUUID().toString()
}

actual class PlatformLock actual constructor() {
    // ReentrantLock (not a bare monitor) because lock()/unlock() are split across two calls.
    private val lock = java.util.concurrent.locks.ReentrantLock()

    actual fun lock() {
        lock.lock()
    }

    actual fun unlock() {
        lock.unlock()
    }
}

actual fun <T> runBlockingIo(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T =
    kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO, block)
