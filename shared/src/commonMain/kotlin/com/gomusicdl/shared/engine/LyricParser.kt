package com.gomusicdl.shared.engine

import com.gomusicdl.shared.json.JSONObject
import com.gomusicdl.shared.model.LyricLine
import com.gomusicdl.shared.model.LyricWord
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.platform.NumberFormat
import kotlin.math.abs

object LyricParser {

    private val LRC_TAG_RE = Regex("^\\[([A-Za-z]+):([^\\]]*)\\]$")
    private val LRC_LINE_RE = Regex("^\\[(\\d+):(\\d+)\\.(\\d+)\\](.*)$")
    private val LRC_INLINE_RE = Regex("\\[(\\d+):(\\d+)\\.(\\d+)\\]")
    private val VERBATIM_LINE_RE = Regex("^\\[(\\d+),(\\d+)\\](.*)$")
    private val YRC_WORD_RE = Regex("(?:\\[\\d+,\\d+\\])?\\((\\d+),(\\d+),\\d+\\)([^(\\[]*)")
    private val QRC_WORD_RE = Regex("(?:\\[\\d+,\\d+\\])?([^()]*)\\((\\d+),(\\d+)\\)")
    private val QRC_XML_RE = Regex("<Lyric_1[^>]*LyricContent=\"([\\s\\S]*?)\"\\s*/>")
    private val KRC_WORD_RE = Regex("(?:\\[\\d+,\\d+\\])?<(\\d+),(\\d+),\\d+>([^<]*)")
    private val KUWO_WORD_RE = Regex("<(-?\\d+),(-?\\d+)>([^<]*)")
    private val SODA_WORD_TAG_RE = Regex("<[^>]+>")
    private val SUBTITLE_CUE_RE = Regex(
        "(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})\\s*-->\\s*(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})"
    )
    private val SHOWNOTE_TIME_RE = Regex(
        "^\\s*[\\[\\(]?(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})[\\]\\)]?\\s*[-–—:|]?\\s*(.+)$",
        RegexOption.MULTILINE,
    )
    private val VTT_VOICE_TAG_RE = Regex("<v\\s+([^>]+)>", RegexOption.IGNORE_CASE)
    private val CDATA_BLOCK_RE = Regex("<!\\[CDATA\\[([\\s\\S]*?)]]>")
    private val HTML_TAG_RE = Regex("<[^>]+>")
    private val HTML_BREAK_RE = Regex("<(?:br\\s*/?|/p|/div|/li|/h[1-6]|tr)>", RegexOption.IGNORE_CASE)
    private val HTML_NUMERIC_ENTITY_RE = Regex("&#(x?[0-9a-fA-F]+);")
    private val BARE_URL_RE = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val PODCAST_BOILERPLATE_RE = Regex(
        "(learn more about your ad choices|learn more about sponsor message|hosted on acast|hosted by simplecast|" +
            "acast\\.com/privacy|omnystudio\\.com/listener|omny\\.fm/listener|privacy information|" +
            "megaphone\\.fm/adchoices|podcastchoices\\.com|privacy policy at|visit our website|follow us on|" +
            "subscribe to our|support the show|patreon\\.com|buymeacoffee\\.com|for transcript and|check out our sponsor|" +
            "take our free [a-z -]*quiz|try our other podcasts|sign up for our newsletter|leave us a review|click here to)",
        RegexOption.IGNORE_CASE,
    )

    private fun parseLrcTimeMs(minStr: String, secStr: String, fracStr: String): Long {
        val m = minStr.toLongOrNull() ?: 0L
        val s = secStr.toLongOrNull() ?: 0L
        val ms = when (fracStr.length) {
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            3 -> fracStr.toLongOrNull() ?: 0L
            else -> fracStr.take(3).toLongOrNull() ?: 0L
        }
        return m * 60_000L + s * 1_000L + ms
    }

    fun formatLrcTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val min = safe / 60_000L
        val sec = (safe % 60_000L) / 1_000L
        val cs = (safe % 1_000L) / 10L
        return "[${NumberFormat.pad2(min)}:${NumberFormat.pad2(sec)}.${NumberFormat.pad2(cs)}]"
    }

    fun parseLrc(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val result = mutableListOf<LyricLine>()
        for (rawLine in raw.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || LRC_TAG_RE.matches(line)) continue
            val timestamps = LRC_INLINE_RE.findAll(line).toList()
            if (timestamps.isEmpty()) continue
            val lastMatch = timestamps.last()
            val firstContentAfterPrefix = run {
                var pos = 0
                val prefixTimes = mutableListOf<Long>()
                for (m in timestamps) {
                    if (m.range.first == pos) {
                        prefixTimes.add(parseLrcTimeMs(m.groupValues[1], m.groupValues[2], m.groupValues[3]))
                        pos = m.range.last + 1
                    } else break
                }
                prefixTimes to line.substring(pos)
            }
            val (prefixTimes, remainder) = firstContentAfterPrefix
            if (prefixTimes.isNotEmpty() && !LRC_INLINE_RE.containsMatchIn(remainder)) {
                val text = remainder.trim()
                for (t in prefixTimes) {
                    result.add(LyricLine(startMs = t, endMs = 0L, text = text))
                }
            } else {
                val startMs = parseLrcTimeMs(
                    timestamps.first().groupValues[1],
                    timestamps.first().groupValues[2],
                    timestamps.first().groupValues[3]
                )
                val words = mutableListOf<LyricWord>()
                val sb = StringBuilder()
                for (i in timestamps.indices) {
                    val tStart = parseLrcTimeMs(
                        timestamps[i].groupValues[1],
                        timestamps[i].groupValues[2],
                        timestamps[i].groupValues[3]
                    )
                    val textStart = timestamps[i].range.last + 1
                    val textEnd = if (i + 1 < timestamps.size) timestamps[i + 1].range.first else line.length
                    val tEnd = if (i + 1 < timestamps.size) {
                        parseLrcTimeMs(
                            timestamps[i + 1].groupValues[1],
                            timestamps[i + 1].groupValues[2],
                            timestamps[i + 1].groupValues[3]
                        )
                    } else tStart + 500L
                    val seg = line.substring(textStart, textEnd)
                    if (seg.isNotEmpty()) {
                        words.add(LyricWord(tStart, tEnd, seg))
                        sb.append(seg)
                    }
                }
                val endMs = parseLrcTimeMs(lastMatch.groupValues[1], lastMatch.groupValues[2], lastMatch.groupValues[3])
                result.add(LyricLine(startMs = startMs, endMs = endMs, text = sb.toString().trim(), words = words))
            }
        }
        return inferLineEnds(result)
    }

    fun parseYrc(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val result = mutableListOf<LyricLine>()
        for (rawLine in raw.lines()) {
            val line = rawLine.trim()
            val m = VERBATIM_LINE_RE.matchEntire(line) ?: continue
            val start = m.groupValues[1].toLongOrNull() ?: continue
            val dur = m.groupValues[2].toLongOrNull() ?: 0L
            val content = m.groupValues[3]
            val words = mutableListOf<LyricWord>()
            for (wm in YRC_WORD_RE.findAll(content)) {
                val ws = wm.groupValues[1].toLongOrNull() ?: continue
                val wd = wm.groupValues[2].toLongOrNull() ?: 0L
                val wt = wm.groupValues[3]
                if (wt.isNotEmpty()) words.add(LyricWord(ws, ws + wd, wt))
            }
            val text = if (words.isNotEmpty()) words.joinToString("") { it.text }.trim() else content.trim()
            if (text.isNotEmpty()) {
                result.add(LyricLine(startMs = start, endMs = start + dur, text = text, words = words))
            }
        }
        return inferLineEnds(result)
    }

    fun parseQrc(rawXmlOrText: String): List<LyricLine> {
        if (rawXmlOrText.isBlank()) return emptyList()
        val body = QRC_XML_RE.find(rawXmlOrText)?.groupValues?.get(1)
            ?.let { HttpClientFactory.htmlUnescape(it) }
            ?: rawXmlOrText
        val result = mutableListOf<LyricLine>()
        for (rawLine in body.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || LRC_TAG_RE.matches(line)) continue
            val m = VERBATIM_LINE_RE.matchEntire(line)
            if (m != null) {
                val start = m.groupValues[1].toLongOrNull() ?: continue
                val dur = m.groupValues[2].toLongOrNull() ?: 0L
                val content = m.groupValues[3]
                val words = mutableListOf<LyricWord>()
                for (wm in QRC_WORD_RE.findAll(content)) {
                    val wt = wm.groupValues[1]
                    if (wt.isEmpty() || wt == "\r") continue
                    val ws = wm.groupValues[2].toLongOrNull() ?: continue
                    val wd = wm.groupValues[3].toLongOrNull() ?: 0L
                    words.add(LyricWord(ws, ws + wd, wt))
                }
                val text = if (words.isNotEmpty()) words.joinToString("") { it.text }.trim() else content.trim()
                if (text.isNotEmpty()) {
                    result.add(LyricLine(startMs = start, endMs = start + dur, text = text, words = words))
                }
            }
        }
        return if (result.isNotEmpty()) inferLineEnds(result) else parseLrc(body)
    }

    fun parseKrc(krcText: String): ParsedLyrics {
        if (krcText.isBlank()) return ParsedLyrics()
        val orig = mutableListOf<LyricLine>()
        var languageB64 = ""
        for (rawLine in krcText.lines()) {
            val line = rawLine.trim()
            val tagMatch = LRC_TAG_RE.matchEntire(line)
            if (tagMatch != null) {
                if (tagMatch.groupValues[1].equals("language", ignoreCase = true)) {
                    languageB64 = tagMatch.groupValues[2].trim()
                }
                continue
            }
            val m = VERBATIM_LINE_RE.matchEntire(line) ?: continue
            val start = m.groupValues[1].toLongOrNull() ?: continue
            val dur = m.groupValues[2].toLongOrNull() ?: 0L
            val content = m.groupValues[3]
            val words = mutableListOf<LyricWord>()
            for (wm in KRC_WORD_RE.findAll(content)) {
                val relStart = wm.groupValues[1].toLongOrNull() ?: continue
                val wd = wm.groupValues[2].toLongOrNull() ?: 0L
                val wt = wm.groupValues[3]
                if (wt.isNotEmpty()) words.add(LyricWord(start + relStart, start + relStart + wd, wt))
            }
            val text = if (words.isNotEmpty()) words.joinToString("") { it.text }.trim() else content.trim()
            orig.add(LyricLine(startMs = start, endMs = start + dur, text = text, words = words))
        }

        val tsByIdx = mutableMapOf<Int, String>()
        val romaByIdx = mutableMapOf<Int, String>()
        if (languageB64.isNotBlank()) {
            try {
                val json = JSONObject(CryptoUtils.base64Decode(languageB64).decodeToString())
                val arr = json.optJSONArray("content")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val type = obj.optInt("type", -1)
                        val lc = obj.optJSONArray("lyricContent") ?: continue
                        if (type == 1) {
                            for (lineIdx in 0 until minOf(lc.length(), orig.size)) {
                                val sub = lc.optJSONArray(lineIdx)
                                val trans = sub?.optString(0)?.trim().orEmpty()
                                if (trans.isNotEmpty()) tsByIdx[lineIdx] = trans
                            }
                        } else if (type == 0) {
                            var nonEmptyIdx = 0
                            for (lineIdx in orig.indices) {
                                if (orig[lineIdx].text.isBlank()) continue
                                if (nonEmptyIdx < lc.length()) {
                                    val sub = lc.optJSONArray(nonEmptyIdx)
                                    val roma = buildString {
                                        if (sub != null) {
                                            for (w in 0 until sub.length()) append(sub.optString(w))
                                        }
                                    }.trim()
                                    if (roma.isNotEmpty()) romaByIdx[lineIdx] = roma
                                }
                                nonEmptyIdx++
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val merged = orig.mapIndexedNotNull { idx, line ->
            if (line.text.isBlank()) null
            else line.copy(translation = tsByIdx[idx].orEmpty(), romaji = romaByIdx[idx].orEmpty())
        }
        val finalized = inferLineEnds(merged)
        return ParsedLyrics(lines = finalized, rawLrc = exportStandardLrc(finalized))
    }

    fun parseKuwoLrcx(decodedText: String): ParsedLyrics {
        if (decodedText.isBlank()) return ParsedLyrics()
        val lines = mutableListOf<LyricLine>()
        var lastLine: LyricLine? = null
        for (raw in decodedText.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || LRC_TAG_RE.matches(line)) continue
            val m = LRC_LINE_RE.matchEntire(line) ?: continue
            val startMs = parseLrcTimeMs(m.groupValues[1], m.groupValues[2], m.groupValues[3])
            val payload = m.groupValues[4]
            val cleaned = if (KUWO_WORD_RE.containsMatchIn(payload)) {
                KUWO_WORD_RE.findAll(payload).joinToString("") { it.groupValues[3] }.trim()
            } else {
                payload.trim()
            }
            if (cleaned.isEmpty()) continue
            if (payload.startsWith("<0,0>") && lastLine != null && lastLine.startMs == startMs) {
                val hasHan = cleaned.any { it in '\u4E00'..'\u9FFF' }
                val hasKana = cleaned.any { it in '\u3040'..'\u30FF' || it in '\uFF66'..'\uFF9F' }
                val hasLatin = cleaned.any { it in 'a'..'z' || it in 'A'..'Z' }
                val updated = when {
                    hasHan && !hasKana -> lastLine.copy(translation = cleaned)
                    hasLatin && !hasHan && !hasKana -> lastLine.copy(romaji = cleaned)
                    else -> lastLine.copy(translation = if (lastLine.translation.isEmpty()) cleaned else lastLine.translation)
                }
                lines[lines.lastIndex] = updated
                lastLine = updated
            } else {
                val entry = LyricLine(startMs = startMs, endMs = 0L, text = cleaned)
                lines.add(entry)
                lastLine = entry
            }
        }
        val finalized = inferLineEnds(lines)
        return ParsedLyrics(lines = finalized, rawLrc = exportStandardLrc(finalized))
    }

    fun parseSodaLyric(raw: String): ParsedLyrics {
        if (raw.isBlank()) return ParsedLyrics()
        val lines = mutableListOf<LyricLine>()
        for (rawLine in raw.lines()) {
            val line = rawLine.trim()
            val m = VERBATIM_LINE_RE.matchEntire(line)
            if (m != null) {
                val start = m.groupValues[1].toLongOrNull() ?: continue
                val dur = m.groupValues[2].toLongOrNull() ?: 0L
                val text = SODA_WORD_TAG_RE.replace(m.groupValues[3], "").trim()
                if (text.isNotEmpty()) lines.add(LyricLine(start, start + dur, text))
            }
        }
        val finalized = if (lines.isNotEmpty()) inferLineEnds(lines) else parseLrc(raw)
        return ParsedLyrics(lines = finalized, rawLrc = exportStandardLrc(finalized))
    }

    fun mergeTracks(
        orig: List<LyricLine>,
        translation: List<LyricLine> = emptyList(),
        romaji: List<LyricLine> = emptyList(),
    ): ParsedLyrics {
        if (orig.isEmpty()) return ParsedLyrics()
        val tsMap = translation.groupBy { it.startMs }
        val romaMap = romaji.groupBy { it.startMs }
        val sortedTrans = translation.filter { it.text.isNotBlank() }.sortedBy { it.startMs }
        val sortedRoma = romaji.filter { it.text.isNotBlank() }.sortedBy { it.startMs }

        fun findMatch(
            exactMap: Map<Long, List<LyricLine>>,
            sortedList: List<LyricLine>,
            targetMs: Long,
            origText: String,
        ): String {
            exactMap[targetMs]?.firstOrNull { it.text.isNotBlank() && it.text != origText }?.text?.let { return it }
            if (sortedList.isEmpty()) return ""
            var best: LyricLine? = null
            var bestDiff = 181L
            for (cand in sortedList) {
                val diff = abs(cand.startMs - targetMs)
                if (diff < bestDiff && cand.text != origText) {
                    best = cand
                    bestDiff = diff
                } else if (cand.startMs > targetMs + 180L) {
                    break
                }
            }
            return best?.text.orEmpty()
        }

        val merged = orig.map { line ->
            val ts = findMatch(tsMap, sortedTrans, line.startMs, line.text)
            val rm = findMatch(romaMap, sortedRoma, line.startMs, line.text)
            line.copy(
                translation = line.translation.ifBlank { ts },
                romaji = line.romaji.ifBlank { rm },
            )
        }
        val finalized = inferLineEnds(merged)
        return ParsedLyrics(lines = finalized, rawLrc = exportStandardLrc(finalized))
    }

    fun parseAuto(raw: String): ParsedLyrics {
        if (raw.isBlank()) return ParsedLyrics()
        val lines = parseLrc(raw)
        val grouped = linkedMapOf<Long, MutableList<LyricLine>>()
        for (line in lines) {
            if (line.text.isBlank()) continue
            grouped.getOrPut(line.startMs) { mutableListOf() }.add(line)
        }
        val merged = grouped.values.map { list ->
            val primary = list.first()
            val extras = list.drop(1).map { it.text }.filter { it.isNotBlank() && it != primary.text }
            var trans = primary.translation
            var roma = primary.romaji
            if (extras.size >= 2) {
                for (ex in extras) {
                    val hasHan = ex.any { it in '\u4E00'..'\u9FFF' }
                    val hasKana = ex.any { it in '\u3040'..'\u30FF' || it in '\uFF66'..'\uFF9F' }
                    val hasLatin = ex.any { it in 'a'..'z' || it in 'A'..'Z' }
                    when {
                        hasLatin && !hasHan && !hasKana && roma.isBlank() -> roma = ex
                        trans.isBlank() -> trans = ex
                        roma.isBlank() -> roma = ex
                    }
                }
            } else if (extras.size == 1 && trans.isBlank()) {
                trans = extras.first()
            }
            primary.copy(translation = trans, romaji = roma)
        }
        val finalized = inferLineEnds(merged)
        return ParsedLyrics(lines = finalized, rawLrc = exportStandardLrc(finalized))
    }

    fun exportStandardLrc(lines: List<LyricLine>, title: String = "", artist: String = "", album: String = ""): String {
        val sb = StringBuilder()
        if (title.isNotBlank()) sb.append("[ti:").append(title).append("]\n")
        if (artist.isNotBlank()) sb.append("[ar:").append(artist).append("]\n")
        if (album.isNotBlank()) sb.append("[al:").append(album).append("]\n")
        for (line in lines) {
            val ts = formatLrcTimestamp(line.startMs)
            sb.append(ts).append(line.text).append('\n')
            if (line.translation.isNotBlank() && line.translation != line.text) {
                sb.append(ts).append(line.translation).append('\n')
            }
        }
        return sb.toString()
    }

    private fun inferLineEnds(lines: List<LyricLine>): List<LyricLine> {
        val sorted = lines.sortedBy { it.startMs }
        return sorted.mapIndexed { idx, line ->
            if (line.endMs > line.startMs) line
            else {
                val nextStart = sorted.getOrNull(idx + 1)?.startMs ?: (line.startMs + 5_000L)
                line.copy(endMs = maxOf(nextStart, line.startMs + 500L))
            }
        }
    }

    private fun parseSubtitleTimeMs(hourStr: String, minStr: String, secStr: String, fracStr: String): Long {
        val h = hourStr.toLongOrNull() ?: 0L
        val m = minStr.toLongOrNull() ?: 0L
        val s = secStr.toLongOrNull() ?: 0L
        val ms = when (fracStr.length) {
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            3 -> fracStr.toLongOrNull() ?: 0L
            else -> fracStr.take(3).toLongOrNull() ?: 0L
        }
        return h * 3_600_000L + m * 60_000L + s * 1_000L + ms
    }

    private fun codePointToString(cp: Int): String {
        return when {
            cp in 32..0xFFFF -> cp.toChar().toString()
            cp in 0x10000..0x10FFFF -> {
                val u = cp - 0x10000
                val hi = (0xD800 + (u ushr 10)).toChar()
                val lo = (0xDC00 + (u and 0x3FF)).toChar()
                charArrayOf(hi, lo).concatToString()
            }
            else -> ""
        }
    }

    private fun splitAfterDelimiters(text: String, delimiters: Set<Char>): List<String> {
        if (text.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            if (text[i] in delimiters && i + 1 < text.length && text[i + 1].isWhitespace()) {
                val segment = text.substring(start, i + 1).trim()
                if (segment.isNotEmpty()) result.add(segment)
                i++
                while (i < text.length && text[i].isWhitespace()) i++
                start = i
            } else {
                i++
            }
        }
        if (start < text.length) {
            val tail = text.substring(start).trim()
            if (tail.isNotEmpty()) result.add(tail)
        }
        return result
    }

    internal fun cleanTranscriptHtml(raw: String): String {
        if (raw.isBlank()) return ""
        val unwrappedCdata = CDATA_BLOCK_RE.replace(raw) { it.groupValues[1] }
            .replace("<![CDATA[", "")
            .replace("]]>", "")
        val withSpeaker = VTT_VOICE_TAG_RE.replace(unwrappedCdata) { m ->
            val speaker = m.groupValues[1].trim()
            if (speaker.isNotEmpty()) "$speaker: " else ""
        }
        val withBreaks = HTML_BREAK_RE.replace(withSpeaker, "\n")
        val stripped = HTML_TAG_RE.replace(withBreaks, "")
        val decoded = stripped
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
        return HTML_NUMERIC_ENTITY_RE.replace(decoded) { m ->
            val token = m.groupValues[1]
            val cp = if (token.startsWith("x", ignoreCase = true)) {
                token.substring(1).toIntOrNull(16)
            } else {
                token.toIntOrNull(10)
            }
            if (cp != null && cp in 32..0x10FFFF) codePointToString(cp) else ""
        }
    }

    /** Parses SubRip (.srt) subtitles into synced [LyricLine] entries. */
    fun parseSrt(raw: String): List<LyricLine> = parseCueSubtitles(raw)

    /** Parses WebVTT (.vtt) subtitles into synced [LyricLine] entries. */
    fun parseWebVtt(raw: String): List<LyricLine> = parseCueSubtitles(raw)

    private fun parseCueSubtitles(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val normalized = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("\n\\s*\n"))
        val result = mutableListOf<LyricLine>()
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val firstUpper = lines.first().uppercase()
            if (firstUpper.startsWith("WEBVTT") || firstUpper.startsWith("NOTE") ||
                firstUpper.startsWith("STYLE") || firstUpper.startsWith("REGION")
            ) continue
            val cueIdx = lines.indexOfFirst { SUBTITLE_CUE_RE.containsMatchIn(it) }
            if (cueIdx < 0) continue
            val m = SUBTITLE_CUE_RE.find(lines[cueIdx]) ?: continue
            val startMs = parseSubtitleTimeMs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val endMs = parseSubtitleTimeMs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            val text = lines.drop(cueIdx + 1)
                .joinToString(" ") { cleanTranscriptHtml(it).trim() }
                .replace(Regex("\\s+"), " ")
                .trim()
            if (text.isEmpty()) continue
            result.add(
                LyricLine(
                    startMs = startMs.coerceAtLeast(0L),
                    endMs = maxOf(endMs, startMs + 500L),
                    text = text,
                )
            )
        }
        return inferLineEnds(result)
    }

    fun parsePodcastJsonTranscript(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val root = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return emptyList()
        val segments = root.optJSONArray("segments") ?: root.optJSONArray("transcript") ?: return emptyList()
        val result = mutableListOf<LyricLine>()
        for (i in 0 until segments.length()) {
            val seg = segments.optJSONObject(i) ?: continue
            val body = cleanTranscriptHtml(seg.optString("body").ifBlank { seg.optString("text") })
                .replace(Regex("\\s+"), " ")
                .trim()
            if (body.isEmpty()) continue
            val speaker = seg.optString("speaker").trim()
            val startSec = seg.optDouble("startTime", Double.NaN).takeIf { !it.isNaN() }
                ?: seg.optDouble("start", 0.0)
            val endSec = seg.optDouble("endTime", Double.NaN).takeIf { !it.isNaN() }
                ?: seg.optDouble("end", startSec + 3.0)
            val startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L)
            val endMs = maxOf((endSec * 1000.0).toLong(), startMs + 500L)
            val text = if (speaker.isNotEmpty() && !body.startsWith("$speaker:")) "$speaker: $body" else body
            result.add(LyricLine(startMs = startMs, endMs = endMs, text = text))
        }
        return inferLineEnds(result)
    }

    fun mergeBilingualTimedLines(
        primary: List<LyricLine>,
        translation: List<LyricLine>,
    ): List<LyricLine> {
        if (primary.isEmpty() || translation.isEmpty()) return primary
        return primary.map { en ->
            val enStart = en.startMs
            val enEnd = maxOf(en.endMs, enStart + 800L)
            val enMid = (enStart + enEnd) / 2L

            val exact = translation.firstOrNull { abs(it.startMs - enStart) <= 350L }
            val matchedText = if (exact != null) {
                val extras = translation.filter { zh ->
                    zh !== exact &&
                        zh.startMs > exact.startMs &&
                        ((zh.startMs + maxOf(zh.endMs, zh.startMs + 500L)) / 2L) in (enStart + 250L) until (enEnd - 150L)
                }
                (listOf(exact) + extras).joinToString(" ") { it.text.trim() }.trim()
            } else {
                val overlapping = translation.mapNotNull { zh ->
                    val zhStart = zh.startMs
                    val zhEnd = maxOf(zh.endMs, zhStart + 500L)
                    val overlap = minOf(enEnd, zhEnd) - maxOf(enStart, zhStart)
                    if (overlap > 0L) zh to overlap else null
                }
                if (overlapping.isNotEmpty()) {
                    val primaryDur = (enEnd - enStart).coerceAtLeast(500L)
                    val inside = overlapping.filter { (zh, ov) ->
                        val zhMid = (zh.startMs + maxOf(zh.endMs, zh.startMs + 500L)) / 2L
                        zhMid in (enStart - 200L)..(enEnd + 200L) || ov * 2L >= primaryDur
                    }
                    val chosen = if (inside.isNotEmpty()) inside.map { it.first } else listOf(overlapping.maxBy { it.second }.first)
                    chosen.distinct().sortedBy { it.startMs }.joinToString(" ") { it.text.trim() }.trim()
                } else {
                    translation.minByOrNull { zh ->
                        val zhMid = (zh.startMs + maxOf(zh.endMs, zh.startMs + 500L)) / 2L
                        abs(zhMid - enMid)
                    }?.takeIf { zh ->
                        abs(zh.startMs - enStart) <= 1_100L
                    }?.text?.trim().orEmpty()
                }
            }
            if (matchedText.isNotBlank()) en.copy(translation = matchedText) else en
        }
    }

    fun parsePodcastTranscript(raw: String, mimeType: String = "", durationSec: Int = 0): ParsedLyrics {
        val text = raw.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return ParsedLyrics()
        val mime = mimeType.lowercase()
        val lines = when {
            mime.contains("json") || text.startsWith("{") -> parsePodcastJsonTranscript(text)
            mime.contains("vtt") || text.startsWith("WEBVTT", ignoreCase = true) -> parseWebVtt(text)
            mime.contains("srt") || mime.contains("subrip") || SUBTITLE_CUE_RE.containsMatchIn(text.take(600)) -> parseSrt(text)
            LRC_INLINE_RE.containsMatchIn(text.take(600)) -> parseAuto(text).lines
            else -> emptyList()
        }
        if (lines.isNotEmpty()) {
            return ParsedLyrics(lines = lines, rawLrc = exportStandardLrc(lines), isTimed = true)
        }
        return parsePlainTextAsLyrics(text, durationSec)
    }

    private val SENTENCE_DELIMS = setOf('.', '!', '?', '。', '！', '？')
    private val CLAUSE_DELIMS = setOf(',', ';', '—', '–', ':')

    fun parsePlainTextAsLyrics(raw: String, durationSec: Int = 0): ParsedLyrics {
        val cleaned = cleanTranscriptHtml(raw)
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
        if (cleaned.isEmpty()) return ParsedLyrics()

        val timed = mutableListOf<LyricLine>()
        for (m in SHOWNOTE_TIME_RE.findAll(cleaned)) {
            val h = m.groupValues[1].toLongOrNull() ?: 0L
            val min = m.groupValues[2].toLongOrNull() ?: continue
            val sec = m.groupValues[3].toLongOrNull() ?: continue
            if (min > 59 && h == 0L) continue
            if (sec > 59) continue
            val body = BARE_URL_RE.replace(m.groupValues[4], "").replace(Regex("\\s+"), " ").trim()
            if (body.isEmpty()) continue
            val ms = (h * 3600L + min * 60L + sec) * 1000L
            timed.add(LyricLine(startMs = ms, endMs = 0L, text = body))
        }
        val nonTimestampChars = SHOWNOTE_TIME_RE.replace(cleaned, "").trim().length
        if (timed.size >= 5 || (timed.size >= 2 && nonTimestampChars < 240)) {
            val finalized = inferLineEnds(timed)
            return ParsedLyrics(lines = finalized, rawLrc = exportStandardLrc(finalized), isTimed = true)
        }

        val chunks = mutableListOf<String>()
        for (rawLine in cleaned.lines()) {
            val withoutUrls = BARE_URL_RE.replace(rawLine, "")
                .replace(Regex("\\(\\s*\\)|\\[\\s*]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (withoutUrls.length < 3) continue
            if (PODCAST_BOILERPLATE_RE.containsMatchIn(withoutUrls)) continue

            val sentences = splitAfterDelimiters(withoutUrls, SENTENCE_DELIMS)
            for (sentence in sentences) {
                val s = sentence.trim()
                if (s.isEmpty() || PODCAST_BOILERPLATE_RE.containsMatchIn(s)) continue
                if (s.length <= 140) {
                    chunks.add(s)
                } else {
                    val clauses = splitAfterDelimiters(s, CLAUSE_DELIMS)
                    val buf = StringBuilder()
                    for (clause in clauses) {
                        val c = clause.trim()
                        if (c.isEmpty()) continue
                        if (buf.isNotEmpty() && buf.length + 1 + c.length > 130) {
                            chunks.add(buf.toString())
                            buf.setLength(0)
                        }
                        if (buf.isNotEmpty()) buf.append(' ')
                        buf.append(c)
                    }
                    if (buf.isNotEmpty()) chunks.add(buf.toString())
                }
                if (chunks.size >= 160) break
            }
            if (chunks.size >= 160) break
        }
        if (chunks.isEmpty()) {
            if (timed.isNotEmpty()) {
                val finalized = inferLineEnds(timed)
                return ParsedLyrics(lines = finalized, rawLrc = exportStandardLrc(finalized), isTimed = true)
            }
            return ParsedLyrics()
        }

        val staticLines = chunks.map { chunk ->
            LyricLine(startMs = 0L, endMs = 0L, text = chunk)
        }
        return ParsedLyrics(lines = staticLines, rawLrc = "", isTimed = false)
    }
}
