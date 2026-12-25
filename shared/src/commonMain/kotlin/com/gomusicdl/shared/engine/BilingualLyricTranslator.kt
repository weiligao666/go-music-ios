package com.gomusicdl.shared.engine

import com.gomusicdl.shared.json.JSONArray
import com.gomusicdl.shared.model.LyricLine
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.PlatformHttp
import com.gomusicdl.shared.platform.PlatformHttpRequest
import kotlin.concurrent.Volatile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Multiplatform English -> Simplified Chinese bilingual lyric & podcast transcript translator.
 * - Populates [LyricLine.translation] when tracks/episodes provide English original lines without Chinese translations.
 * - Uses multi-endpoint fast batching (Google `dict-chrome-ex` JSON + `clients5` + domestic `m.youdao.com` fallback).
 * - Caches results in memory LRU and persistent disk directory ([KmpFile]) for 0ms repeat playback.
 */
object BilingualLyricTranslator {

    private const val BATCH_MAX_LINES = 18
    private const val BATCH_MAX_CHARS = 1_500
    private const val MAX_TRANSLATED_LINES = 450
    private const val CONCURRENT_BATCHES = 3

    private val memoryCache = TimedLruCache<String, List<String>>(
        maxEntries = 48,
        ttlMs = 60 * 60_000L,
    )

    @Volatile
    private var diskCacheDir: KmpFile? = null

    private val LATIN_WORD_RE = Regex("[A-Za-z]{2,}")
    private val NUMBERED_ITEM_RE = Regex("(?:\\[|\u3010)\\s*(\\d{1,3})\\s*(?:]|\u3011)")
    private val YOUDAO_UL_RE = Regex("<ul\\s+id=[\"']translateResult[\"'][^>]*>([\\s\\S]*?)</ul>", RegexOption.IGNORE_CASE)
    private val YOUDAO_LI_RE = Regex("<li[^>]*>([\\s\\S]*?)</li>", RegexOption.IGNORE_CASE)

    fun initDiskCache(cacheRoot: KmpFile) {
        val dir = cacheRoot.child("bilingual_lyrics_v1")
        runCatching { dir.mkdirs() }
        diskCacheDir = dir
    }

    fun needsChineseTranslation(lines: List<LyricLine>): Boolean {
        if (lines.isEmpty()) return false
        if (lines.any { it.translation.isNotBlank() }) return false
        val meaningful = lines.map { it.text.trim() }.filter { it.length >= 2 }
        if (meaningful.isEmpty()) return false
        val englishCount = meaningful.count { text ->
            LATIN_WORD_RE.containsMatchIn(text) && text.count { c -> c in '\u4E00'..'\u9FFF' } <= 1
        }
        val hanHeavyCount = meaningful.count { text ->
            text.count { c -> c in '\u4E00'..'\u9FFF' } >= 2
        }
        return englishCount * 10 >= meaningful.size * 6 && hanHeavyCount * 4 < meaningful.size
    }

    suspend fun ensureChineseTranslation(
        lyrics: ParsedLyrics,
        cacheId: String = "",
        translator: (suspend (List<String>) -> List<String>)? = null,
    ): ParsedLyrics = withContext(Dispatchers.IO) {
        if (!needsChineseTranslation(lyrics.lines)) return@withContext lyrics
        val targetLines = lyrics.lines.take(MAX_TRANSLATED_LINES)
        val originals = targetLines.map { it.text.trim() }
        val hashKey = buildCacheKey(cacheId, originals)

        val cached = memoryCache.get(hashKey) ?: readDiskCache(hashKey, originals.size)
        val translatedList = if (cached != null && cached.size == originals.size) {
            cached
        } else {
            val fresh = if (translator != null) {
                runCatching { translator(originals) }.getOrDefault(emptyList())
            } else {
                translateLinesParallel(originals)
            }
            if (fresh.size == originals.size && fresh.any { it.isNotBlank() }) {
                memoryCache.put(hashKey, fresh)
                writeDiskCache(hashKey, fresh)
            }
            fresh
        }

        if (translatedList.size != originals.size || translatedList.all { it.isBlank() }) {
            return@withContext lyrics
        }

        val updatedLines = lyrics.lines.mapIndexed { idx, line ->
            val zh = translatedList.getOrNull(idx)?.trim().orEmpty()
            if (zh.isNotBlank() && !zh.equals(line.text.trim(), ignoreCase = true)) {
                line.copy(translation = zh)
            } else {
                line
            }
        }
        ParsedLyrics(
            lines = updatedLines,
            rawLrc = if (lyrics.isTimed) LyricParser.exportStandardLrc(updatedLines) else "",
            isTimed = lyrics.isTimed,
        )
    }

    private suspend fun translateLinesParallel(lines: List<String>): List<String> = coroutineScope {
        val batches = splitIntoBatches(lines)
        if (batches.isEmpty()) return@coroutineScope emptyList()
        val semaphore = Semaphore(CONCURRENT_BATCHES)
        batches.map { batch ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    translateSingleBatch(batch)
                }
            }
        }.awaitAll().flatten()
    }

    internal fun splitIntoBatches(lines: List<String>): List<List<String>> {
        if (lines.isEmpty()) return emptyList()
        val result = mutableListOf<List<String>>()
        val current = mutableListOf<String>()
        var charCount = 0
        for (line in lines) {
            val clean = line.replace('\n', ' ').trim()
            if (current.isNotEmpty() && (current.size >= BATCH_MAX_LINES || charCount + clean.length > BATCH_MAX_CHARS)) {
                result.add(current.toList())
                current.clear()
                charCount = 0
            }
            current.add(clean)
            charCount += clean.length + 4
        }
        if (current.isNotEmpty()) result.add(current.toList())
        return result
    }

    private fun translateSingleBatch(batch: List<String>): List<String> {
        if (batch.isEmpty()) return emptyList()
        val nonBlankIndices = batch.indices.filter { index ->
            val t = batch[index]
            t.isNotBlank() && LATIN_WORD_RE.containsMatchIn(t)
        }
        if (nonBlankIndices.isEmpty()) return List(batch.size) { "" }
        val toTranslate = nonBlankIndices.map { batch[it] }

        val translatedSub = tryGoogleSingleEndpoint(toTranslate)
            ?: tryGoogleClients5Endpoint(toTranslate)
            ?: tryYoudaoMobileEndpoint(toTranslate)
            ?: return List(batch.size) { "" }

        if (translatedSub.size != toTranslate.size) return List(batch.size) { "" }
        val out = MutableList(batch.size) { "" }
        nonBlankIndices.forEachIndexed { subIdx, origIdx ->
            out[origIdx] = translatedSub[subIdx].trim()
        }
        return out
    }

    private fun tryGoogleSingleEndpoint(lines: List<String>): List<String>? = runCatching {
        val joined = lines.joinToString("\n")
        val encoded = HttpClientFactory.urlEncode(joined)
        val url = "https://translate.googleapis.com/translate_a/single?client=dict-chrome-ex&sl=en&tl=zh-CN&dt=t&q=$encoded"
        val resp = PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "GET",
                headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
                connectTimeoutMs = 4_000L,
                readTimeoutMs = 6_000L,
            )
        )
        if (resp.code != 200) return null
        parseGoogleSingleResponse(resp.bodyString(), lines.size)
    }.getOrNull()

    internal fun parseGoogleSingleResponse(rawJson: String, expectedCount: Int): List<String>? = runCatching {
        val outer = JSONArray(rawJson)
        val sentences = outer.optJSONArray(0) ?: return null
        val sb = StringBuilder()
        for (i in 0 until sentences.length()) {
            val seg = sentences.optJSONArray(i)?.optString(0).orEmpty()
            sb.append(seg)
        }
        val split = sb.toString().split('\n').map { it.trim() }
        alignTranslatedCount(split, expectedCount)
    }.getOrNull()

    private fun tryGoogleClients5Endpoint(lines: List<String>): List<String>? = runCatching {
        val joined = lines.joinToString("\n")
        val encoded = HttpClientFactory.urlEncode(joined)
        val url = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=en&tl=zh-CN&q=$encoded"
        val resp = PlatformHttp.execute(
            PlatformHttpRequest(
                url = url,
                method = "GET",
                headers = mapOf("User-Agent" to HttpClientFactory.UA_CHROME),
                connectTimeoutMs = 4_000L,
                readTimeoutMs = 6_000L,
            )
        )
        if (resp.code != 200) return null
        val arr = JSONArray(resp.bodyString())
        val text = if (arr.optJSONArray(0) != null) {
            arr.optJSONArray(0)?.optString(0).orEmpty()
        } else {
            arr.optString(0)
        }
        val split = text.split('\n').map { it.trim() }
        alignTranslatedCount(split, lines.size)
    }.getOrNull()

    private fun tryYoudaoMobileEndpoint(lines: List<String>): List<String>? = runCatching {
        val markedInput = lines.mapIndexed { idx, line -> "[${idx + 1}] $line" }.joinToString("\n")
        val body = HttpClientFactory.encodeFormBody(
            mapOf(
                "inputtext" to markedInput,
                "type" to "EN2ZH_CN",
            )
        )
        val resp = PlatformHttp.execute(
            PlatformHttpRequest(
                url = "https://m.youdao.com/translate",
                method = "POST",
                headers = mapOf("User-Agent" to HttpClientFactory.UA_ANDROID_SEARCH),
                body = body,
                contentType = "application/x-www-form-urlencoded",
                connectTimeoutMs = 4_000L,
                readTimeoutMs = 6_000L,
            )
        )
        if (resp.code != 200) return null
        parseYoudaoMarkedHtml(resp.bodyString(), lines.size)
    }.getOrNull()

    internal fun parseYoudaoMarkedHtml(html: String, expectedCount: Int): List<String>? {
        val ulBody = YOUDAO_UL_RE.find(html)?.groupValues?.get(1) ?: return null
        val combined = YOUDAO_LI_RE.findAll(ulBody)
            .map { LyricParser.cleanTranscriptHtml(it.groupValues[1]).trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        if (combined.isBlank()) return null

        val matches = NUMBERED_ITEM_RE.findAll(combined).toList()
        if (matches.isEmpty()) {
            return if (expectedCount == 1) listOf(combined.trim()) else null
        }
        val byIndex = HashMap<Int, String>(expectedCount)
        for (i in matches.indices) {
            val num = matches[i].groupValues[1].toIntOrNull() ?: continue
            val start = matches[i].range.last + 1
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else combined.length
            if (start <= end && num in 1..expectedCount) {
                byIndex[num - 1] = combined.substring(start, end).trim()
            }
        }
        if (byIndex.isEmpty()) return null
        return List(expectedCount) { idx -> byIndex[idx].orEmpty() }
    }

    private fun alignTranslatedCount(split: List<String>, expectedCount: Int): List<String>? {
        if (split.size == expectedCount) return split
        val trimmedTrailing = if (split.size == expectedCount + 1 && split.last().isEmpty()) {
            split.dropLast(1)
        } else {
            split
        }
        if (trimmedTrailing.size == expectedCount) return trimmedTrailing
        val nonBlank = split.filter { it.isNotBlank() }
        if (nonBlank.size == expectedCount) return nonBlank
        return null
    }

    private fun buildCacheKey(cacheId: String, originals: List<String>): String {
        val payload = buildString {
            if (cacheId.isNotBlank()) append(cacheId).append('\u0000')
            originals.forEach { append(it).append('\n') }
        }
        return (CryptoUtils.md5Hex(payload) + CryptoUtils.sha1Hex(payload).take(8)).take(32)
    }

    private fun readDiskCache(hashKey: String, expectedCount: Int): List<String>? = runCatching {
        val dir = diskCacheDir ?: return null
        val file = dir.child("$hashKey.json")
        if (!file.exists() || file.isDirectory()) return null
        val arr = JSONArray(file.readText())
        if (arr.length() != expectedCount) return null
        List(expectedCount) { idx -> arr.optString(idx) }.also {
            memoryCache.put(hashKey, it)
        }
    }.getOrNull()

    private fun writeDiskCache(hashKey: String, lines: List<String>) {
        runCatching {
            val dir = diskCacheDir ?: return
            dir.mkdirs()
            val arr = JSONArray()
            lines.forEach { arr.put(it) }
            dir.child("$hashKey.json").writeText(arr.toString())
            val files = dir.listChildren().filter { !it.isDirectory() }
            if (files.size > 120) {
                files.sortedByDescending { it.lastModifiedAtMs() }.drop(100).forEach { it.delete() }
            }
        }
    }
}
