@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package com.gomusicdl.shared.platform

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.CoreFoundation.CFStringConvertEncodingToNSStringEncoding
import platform.CoreFoundation.kCFStringEncodingGB_18030_2000
import platform.Foundation.NSCaseInsensitiveSearch
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDiacriticInsensitiveSearch
import platform.Foundation.NSLocale
import platform.Foundation.NSMakeRange
import platform.Foundation.NSRecursiveLock
import platform.Foundation.NSString
import platform.Foundation.compare
import platform.Foundation.NSUUID
import platform.Foundation.NSWidthInsensitiveSearch
import platform.Foundation.create
import platform.Foundation.dataWithBytes
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.localeWithLocaleIdentifier
import platform.Foundation.precomposedStringWithCompatibilityMapping
import platform.Foundation.timeIntervalSince1970

actual object PlatformTime {
    actual fun currentTimeMillis(): Long =
        (NSDate().timeIntervalSince1970 * 1000.0).toLong()

    actual fun formatDateKey(timeMs: Long): String {
        val fmt = NSDateFormatter().apply {
            locale = NSLocale.localeWithLocaleIdentifier("en_US_POSIX")
            dateFormat = "yyyy-MM-dd"
        }
        return fmt.stringFromDate(NSDate.dateWithTimeIntervalSince1970(timeMs / 1000.0))
    }

    actual fun formatDateTimeMinute(timeMs: Long): String {
        val fmt = NSDateFormatter().apply {
            locale = NSLocale.localeWithLocaleIdentifier("en_US_POSIX")
            dateFormat = "yyyy-MM-dd HH:mm"
        }
        return fmt.stringFromDate(NSDate.dateWithTimeIntervalSince1970(timeMs / 1000.0))
    }
}

actual object PlatformText {
    actual fun normalizeNfkc(text: String): String {
        if (text.isEmpty()) return ""
        return NSString.create(string = text).precomposedStringWithCompatibilityMapping
    }

    actual fun compareChinesePinyin(a: String, b: String): Int {
        val nsA = NSString.create(string = a)
        val opts = NSCaseInsensitiveSearch or NSDiacriticInsensitiveSearch or NSWidthInsensitiveSearch
        val locale = NSLocale.localeWithLocaleIdentifier("zh_CN@collation=pinyin")
        return nsA.compare(
            string = b,
            options = opts,
            range = NSMakeRange(0u, nsA.length),
            locale = locale,
        ).toInt()
    }

    actual fun decodeGb18030(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return ""
        val nsData = bytes.usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), bytes.size.toULong())
        }
        val nsEncoding = CFStringConvertEncodingToNSStringEncoding(kCFStringEncodingGB_18030_2000.toUInt())
        return NSString.create(data = nsData, encoding = nsEncoding)?.toString()
    }

    actual fun randomUuid(): String = NSUUID().UUIDString.lowercase()
}

actual class PlatformLock actual constructor() {
    private val lock = NSRecursiveLock()

    actual fun lock() {
        lock.lock()
    }

    actual fun unlock() {
        lock.unlock()
    }
}

actual fun <T> runBlockingIo(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T =
    kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Default, block)
