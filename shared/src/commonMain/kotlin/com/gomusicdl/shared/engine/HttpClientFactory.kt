package com.gomusicdl.shared.engine

import com.gomusicdl.shared.platform.HttpIoException
import com.gomusicdl.shared.platform.PlatformHttp
import com.gomusicdl.shared.platform.PlatformHttpRequest
import com.gomusicdl.shared.platform.PlatformHttpResponse
import com.gomusicdl.shared.platform.PlatformText
import kotlin.random.Random

object HttpClientFactory {

    const val UA_CHROME =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
    const val UA_CHROME_LEGACY =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/91.0.4472.124 Safari/537.36"
    const val UA_MOBILE_IPHONE =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 9_1 like Mac OS X) AppleWebKit/601.1.46 (KHTML, like Gecko) Version/9.0 Mobile/13B143 Safari/601.1"
    const val UA_MOBILE_KUGOU =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 13_2_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/13.0.3 Mobile/15E148 Safari/604.1"
    const val UA_ANDROID_SEARCH =
        "Mozilla/5.0 (Linux; Android 10; SM-G981B) AppleWebKit/37.36 (KHTML, like Gecko) Chrome/80.0.3987.162 Mobile Safari/537.36"

    private val CHINA_IP_PREFIXES = arrayOf(
        "116.255", "116.228", "218.192", "124.0",
        "14.132", "183.14", "58.14", "113.116", "120.230"
    )

    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()

    fun randomChinaIp(): String {
        val prefix = CHINA_IP_PREFIXES[Random.nextInt(CHINA_IP_PREFIXES.size)]
        val c = Random.nextInt(1, 255)
        val d = Random.nextInt(1, 255)
        return "$prefix.$c.$d"
    }

    fun randomIpHeaders(): Map<String, String> {
        val ip = randomChinaIp()
        return mapOf("X-Forwarded-For" to ip, "X-Real-IP" to ip)
    }

    fun buildHeaders(
        headers: Map<String, String>,
        randomIp: Boolean,
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var hasUa = false
        for ((k, v) in headers) {
            if (v.isBlank() && k.equals("Cookie", ignoreCase = true)) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            out[k] = v
        }
        if (!hasUa) {
            out["User-Agent"] = UA_CHROME_LEGACY
        }
        if (randomIp) {
            val ip = randomChinaIp()
            out["X-Forwarded-For"] = ip
            out["X-Real-IP"] = ip
        }
        return out
    }

    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
        followRedirects: Boolean = true,
        accept2xx: Boolean = false,
    ): ByteArray {
        val resp = PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "GET",
                headers = buildHeaders(headers, randomIp),
                followRedirects = followRedirects,
            )
        )
        val ok = if (accept2xx) resp.code in 200..299 else resp.code == 200
        if (!ok) throw HttpIoException("HTTP ${resp.code} for $url")
        return resp.body
    }

    fun getString(
        url: String,
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
        accept2xx: Boolean = false,
    ): String {
        return getBytes(url, headers, randomIp, accept2xx = accept2xx).decodeToString()
    }

    fun getResponse(
        url: String,
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
        followRedirects: Boolean = true,
        connectTimeoutMs: Long = 15_000L,
        readTimeoutMs: Long = 30_000L,
        maxBodyBytes: Int? = null,
    ): PlatformHttpResponse {
        return PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "GET",
                headers = buildHeaders(headers, randomIp),
                followRedirects = followRedirects,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
                maxBodyBytes = maxBodyBytes,
            )
        )
    }

    fun encodeFormBody(formParams: Map<String, String>): ByteArray {
        if (formParams.isEmpty()) return ByteArray(0)
        val encoded = formParams.entries.joinToString("&") { (k, v) ->
            "${formUrlEncodeComponent(k)}=${formUrlEncodeComponent(v)}"
        }
        return encoded.encodeToByteArray()
    }

    fun postForm(
        url: String,
        formParams: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
    ): Pair<String, List<String>> {
        val resp = PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "POST",
                headers = buildHeaders(headers, randomIp),
                body = encodeFormBody(formParams),
                contentType = "application/x-www-form-urlencoded",
            )
        )
        if (resp.code != 200) throw HttpIoException("HTTP ${resp.code} for $url")
        return resp.bodyString() to resp.headers("Set-Cookie")
    }

    fun postFormResponse(
        url: String,
        formParams: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
        followRedirects: Boolean = true,
    ): PlatformHttpResponse {
        return PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "POST",
                headers = buildHeaders(headers, randomIp),
                body = encodeFormBody(formParams),
                contentType = "application/x-www-form-urlencoded",
                followRedirects = followRedirects,
            )
        )
    }

    suspend fun postFormSuspend(
        url: String,
        formParams: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
        followRedirects: Boolean = true,
        timeoutMs: Long = 6_000L,
    ): PlatformHttpResponse {
        return PlatformHttp.executeSuspend(
            PlatformHttpRequest(
                url = url,
                method = "POST",
                headers = buildHeaders(headers, randomIp),
                body = encodeFormBody(formParams),
                contentType = "application/x-www-form-urlencoded",
                followRedirects = followRedirects,
                connectTimeoutMs = timeoutMs,
                readTimeoutMs = timeoutMs,
            )
        )
    }

    fun postRaw(
        url: String,
        rawBody: String,
        contentType: String = "application/json; charset=utf-8",
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
    ): ByteArray {
        val resp = PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "POST",
                headers = buildHeaders(headers, randomIp),
                body = rawBody.encodeToByteArray(),
                contentType = contentType,
            )
        )
        if (resp.code !in 200..299) throw HttpIoException("HTTP ${resp.code} for $url")
        return resp.body
    }

    fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
    ): String {
        return postRaw(url, jsonBody, "application/json; charset=utf-8", headers, randomIp).decodeToString()
    }

    fun postJsonResponse(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        randomIp: Boolean = false,
        followRedirects: Boolean = true,
    ): PlatformHttpResponse {
        return PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "POST",
                headers = buildHeaders(headers, randomIp),
                body = jsonBody.encodeToByteArray(),
                contentType = "application/json; charset=utf-8",
                followRedirects = followRedirects,
            )
        )
    }

    fun headOk(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        return try {
            val resp = PlatformHttp.execute(
                PlatformHttpRequest(
                    url = url,
                    method = "HEAD",
                    headers = buildHeaders(headers, randomIp = false),
                )
            )
            resp.code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    fun probeRange64(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): Pair<ByteArray, Long>? {
        return try {
            val allHeaders = headers.toMutableMap()
            allHeaders["Range"] = "bytes=0-63"
            val resp = PlatformHttp.execute(
                PlatformHttpRequest(
                    url = url,
                    method = "GET",
                    headers = buildHeaders(allHeaders, randomIp = false),
                    connectTimeoutMs = 8_000L,
                    readTimeoutMs = 10_000L,
                    maxBodyBytes = 64,
                )
            )
            if (resp.code !in 200..299 || resp.body.isEmpty()) return null
            val contentRange = resp.header("Content-Range").orEmpty()
            val totalSize = Regex("/(\\d+)$").find(contentRange)?.groupValues?.get(1)?.toLongOrNull()
                ?: resp.header("Content-Length")?.toLongOrNull()
                ?: 0L
            resp.body.copyOf(minOf(64, resp.body.size)) to totalSize
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Percent-encodes a URL query/path value matching `URLEncoder.encode(v, "UTF-8").replace("+", "%20")`.
     */
    fun urlEncode(value: String): String = percentEncodeUtf8(value, spaceAsPlus = false)

    fun urlDecode(value: String): String {
        if (value.isEmpty() || (!value.contains('%') && !value.contains('+'))) return value
        val inBytes = value.encodeToByteArray()
        val out = ByteArray(inBytes.size)
        var i = 0
        var o = 0
        while (i < inBytes.size) {
            val b = inBytes[i].toInt() and 0xFF
            if (b == '+'.code) {
                out[o++] = ' '.code.toByte()
                i++
            } else if (b == '%'.code && i + 2 < inBytes.size) {
                val hi = hexDigit(inBytes[i + 1].toInt() and 0xFF)
                val lo = hexDigit(inBytes[i + 2].toInt() and 0xFF)
                if (hi >= 0 && lo >= 0) {
                    out[o++] = ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    out[o++] = b.toByte()
                    i++
                }
            } else {
                out[o++] = b.toByte()
                i++
            }
        }
        return out.copyOf(o).decodeToString()
    }

    private fun hexDigit(c: Int): Int = when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }

    private fun formUrlEncodeComponent(value: String): String = percentEncodeUtf8(value, spaceAsPlus = true)

    private fun percentEncodeUtf8(value: String, spaceAsPlus: Boolean): String {
        if (value.isEmpty()) return ""
        val bytes = value.encodeToByteArray()
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val unreserved = (c in 'a'.code..'z'.code) ||
                (c in 'A'.code..'Z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '*'.code
            when {
                unreserved -> sb.append(c.toChar())
                c == ' '.code -> sb.append(if (spaceAsPlus) "+" else "%20")
                else -> {
                    sb.append('%')
                    sb.append(HEX_UPPER[c ushr 4])
                    sb.append(HEX_UPPER[c and 0x0F])
                }
            }
        }
        return sb.toString()
    }

    fun parseCookieMap(cookie: String): MutableMap<String, String> {
        val map = linkedMapOf<String, String>()
        cookie.split(';').forEach { part ->
            val trimmed = part.trim()
            if (trimmed.isEmpty()) return@forEach
            val idx = trimmed.indexOf('=')
            if (idx > 0) {
                val k = trimmed.substring(0, idx).trim()
                val v = trimmed.substring(idx + 1).trim()
                if (k.isNotEmpty()) map[k] = v
            }
        }
        return map
    }

    fun parseSetCookieHeaders(headers: List<String>): MutableMap<String, String> {
        val map = linkedMapOf<String, String>()
        headers.forEach { header ->
            val firstPart = header.substringBefore(';').trim()
            val idx = firstPart.indexOf('=')
            if (idx > 0) {
                val k = firstPart.substring(0, idx).trim()
                val v = firstPart.substring(idx + 1).trim()
                if (k.isNotEmpty()) map[k] = v
            }
        }
        return map
    }

    fun joinCookieMap(map: Map<String, String>): String =
        map.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .sortedBy { it.key }
            .joinToString("; ") { "${it.key}=${it.value}" }

    fun unwrapJsonp(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return trimmed
        val start = trimmed.indexOf('(')
        val end = trimmed.lastIndexOf(')')
        return if (start >= 0 && end > start) trimmed.substring(start + 1, end).trim() else trimmed
    }

    fun htmlUnescape(input: String): String {
        if (input.isEmpty() || !input.contains('&')) return input
        var s = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&#10;", "\n")
            .replace("&#13;", "\r")
        s = Regex("&#(\\d+);").replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 1..0xFFFF) code.toChar().toString() else m.value
        }
        s = Regex("&#[xX]([0-9a-fA-F]+);").replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && code in 1..0xFFFF) code.toChar().toString() else m.value
        }
        return s
    }

    fun stripHtmlTags(input: String): String =
        htmlUnescape(input).replace(Regex("<[^>]*>"), "").trim()

    fun sanitizeFilename(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "_").trim()
        return cleaned.ifEmpty { "unknown" }
    }

    fun decodeUtf8OrGb18030(bytes: ByteArray): String {
        val utf8 = bytes.decodeToString()
        return if (!utf8.contains('\uFFFD')) {
            utf8
        } else {
            PlatformText.decodeGb18030(bytes) ?: utf8
        }
    }
}
