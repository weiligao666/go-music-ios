package com.gomusicdl.shared.model

import com.gomusicdl.shared.platform.NumberFormat
import com.gomusicdl.shared.platform.PlatformTime

enum class PlatformListenSyncStatus(val id: String, val label: String) {
    IDLE("idle", "未同步"),
    SYNCED("synced", "云端同步"),
    PARTIAL("partial", "部分同步"),
    NEED_LOGIN("need_login", "需登录"),
    UNSUPPORTED("unsupported", "需手动校准"),
    ERROR("error", "同步失败");

    companion object {
        fun fromId(raw: String?): PlatformListenSyncStatus {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == normalized } ?: IDLE
        }
    }
}

data class PlatformListenStat(
    val sourceId: String,
    val syncedSeconds: Long = 0L,
    val manualSeconds: Long = -1L,
    val includeInTotal: Boolean = true,
    val listenSongsCount: Long = 0L,
    val levelText: String = "",
    val accountName: String = "",
    val lastSyncedAtMs: Long = 0L,
    val status: PlatformListenSyncStatus = PlatformListenSyncStatus.IDLE,
    val message: String = "",
) {
    val isManualOverride: Boolean
        get() = manualSeconds >= 0L

    val effectiveSeconds: Long
        get() = if (manualSeconds >= 0L) manualSeconds else syncedSeconds.coerceAtLeast(0L)
}

data class ListeningStats(
    val localTotalSeconds: Long = 0L,
    val todayDate: String = "",
    val todayLocalSeconds: Long = 0L,
    val localBySourceSeconds: Map<String, Long> = emptyMap(),
    val includeLocalInTotal: Boolean = true,
    val platforms: Map<String, PlatformListenStat> = defaultPlatforms(),
) {
    fun orderedPlatforms(): List<PlatformListenStat> = SYNCED_LISTEN_SOURCES.map { src ->
        platforms[src.id] ?: PlatformListenStat(sourceId = src.id)
    }

    fun todaySecondsFor(dateKey: String): Long =
        if (todayDate == dateKey) todayLocalSeconds.coerceAtLeast(0L) else 0L

    val platformsTotalSeconds: Long
        get() = orderedPlatforms()
            .filter { it.includeInTotal }
            .sumOf { it.effectiveSeconds }

    val grandTotalSeconds: Long
        get() = (if (includeLocalInTotal) localTotalSeconds.coerceAtLeast(0L) else 0L) + platformsTotalSeconds

    fun withLocalDelta(deltaSeconds: Long, sourceId: String, dateKey: String): ListeningStats {
        if (deltaSeconds <= 0L) return this
        val safeSource = sourceId.trim().lowercase().ifEmpty { MusicSource.LOCAL.id }
        val nextToday = if (todayDate == dateKey) todayLocalSeconds + deltaSeconds else deltaSeconds
        val nextBySource = localBySourceSeconds.toMutableMap()
        nextBySource[safeSource] = (nextBySource[safeSource] ?: 0L) + deltaSeconds
        return copy(
            localTotalSeconds = localTotalSeconds.coerceAtLeast(0L) + deltaSeconds,
            todayDate = dateKey,
            todayLocalSeconds = nextToday.coerceAtLeast(0L),
            localBySourceSeconds = nextBySource,
        )
    }

    fun withPlatformStat(stat: PlatformListenStat): ListeningStats {
        val prev = platforms[stat.sourceId]
        val merged = if (prev != null) {
            stat.copy(
                manualSeconds = if (stat.manualSeconds >= 0L) stat.manualSeconds else prev.manualSeconds,
                includeInTotal = prev.includeInTotal,
                syncedSeconds = when {
                    stat.syncedSeconds > 0L -> stat.syncedSeconds
                    stat.status == PlatformListenSyncStatus.SYNCED -> stat.syncedSeconds.coerceAtLeast(0L)
                    else -> prev.syncedSeconds
                },
                listenSongsCount = if (stat.listenSongsCount > 0L) stat.listenSongsCount else prev.listenSongsCount,
                levelText = stat.levelText.ifBlank { prev.levelText },
                accountName = stat.accountName.ifBlank { prev.accountName },
            )
        } else {
            stat
        }
        return copy(platforms = platforms + (merged.sourceId to merged))
    }

    fun withManualPlatformSeconds(sourceId: String, manualSeconds: Long): ListeningStats {
        val current = platforms[sourceId] ?: PlatformListenStat(sourceId = sourceId)
        val normalized = if (manualSeconds < 0L) -1L else manualSeconds
        return copy(platforms = platforms + (sourceId to current.copy(manualSeconds = normalized)))
    }

    fun withPlatformIncluded(sourceId: String, included: Boolean): ListeningStats {
        val current = platforms[sourceId] ?: PlatformListenStat(sourceId = sourceId)
        return copy(platforms = platforms + (sourceId to current.copy(includeInTotal = included)))
    }

    companion object {
        val SYNCED_LISTEN_SOURCES: List<MusicSource> = listOf(
            MusicSource.NETEASE,
            MusicSource.QQ,
            MusicSource.KUGOU,
            MusicSource.KUWO,
        )

        fun defaultPlatforms(): Map<String, PlatformListenStat> =
            SYNCED_LISTEN_SOURCES.associate { it.id to PlatformListenStat(sourceId = it.id) }

        fun dateKeyFor(timeMs: Long = PlatformTime.currentTimeMillis()): String =
            PlatformTime.formatDateKey(timeMs)
    }
}

/**
 * Monotonic active-playback duration accumulator.
 * Only counts real elapsed time while playback is actively running; ignores pauses,
 * seeking jumps, and clock anomalies, and preserves sub-second remainders across ticks.
 */
class ListeningSessionClock(
    private val maxSingleTickMs: Long = 30_000L,
) {
    private var playing: Boolean = false
    private var activeSourceId: String = ""
    private var lastElapsedMs: Long = -1L
    private var remainderMs: Long = 0L

    fun onState(
        isPlaying: Boolean,
        sourceId: String?,
        elapsedRealtimeMs: Long,
    ): Pair<String, Long>? {
        val normalizedSource = sourceId?.trim()?.lowercase().orEmpty()
        var flushed: Pair<String, Long>? = null

        if (playing && lastElapsedMs >= 0L && activeSourceId.isNotEmpty()) {
            val rawDelta = (elapsedRealtimeMs - lastElapsedMs).coerceAtLeast(0L)
            val delta = rawDelta.coerceAtMost(maxSingleTickMs)
            if (delta > 0L) {
                remainderMs += delta
                val wholeSeconds = remainderMs / 1000L
                if (wholeSeconds > 0L) {
                    remainderMs %= 1000L
                    flushed = activeSourceId to wholeSeconds
                }
            }
        }

        val sourceChanged = normalizedSource.isNotEmpty() && activeSourceId.isNotEmpty() && normalizedSource != activeSourceId
        if (sourceChanged) {
            remainderMs = 0L
        }

        if (isPlaying && normalizedSource.isNotEmpty()) {
            playing = true
            activeSourceId = normalizedSource
            lastElapsedMs = elapsedRealtimeMs
        } else {
            playing = false
            lastElapsedMs = -1L
            if (normalizedSource.isNotEmpty()) {
                activeSourceId = normalizedSource
            }
        }
        return flushed
    }

    fun reset() {
        playing = false
        activeSourceId = ""
        lastElapsedMs = -1L
        remainderMs = 0L
    }
}

fun formatListenDuration(totalSeconds: Long, compact: Boolean = false): String {
    val safe = totalSeconds.coerceAtLeast(0L)
    if (safe == 0L) return if (compact) "0 分钟" else "0 分钟"
    if (safe < 60L) return "${safe} 秒"
    val totalMinutes = safe / 60L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours == 0L -> "${minutes} 分钟"
        compact && hours >= 100L -> "${hours} 小时"
        minutes == 0L -> "${hours} 小时"
        else -> "${hours} 小时 ${minutes} 分钟"
    }
}

fun formatListenDurationDaysHint(totalSeconds: Long): String {
    val safe = totalSeconds.coerceAtLeast(0L)
    val totalHours = safe / 3600.0
    if (totalHours < 24.0) return ""
    val days = totalHours / 24.0
    return "约 ${NumberFormat.oneDecimal(days)} 天"
}

/**
 * Extracts a listening duration in seconds from human-readable Chinese text such as:
 * "累计听歌 128 小时 30 分钟" / "已听 3560 分钟" / "12.5小时".
 */
fun parseChineseDurationToSeconds(text: String): Long? {
    val cleaned = text.replace(",", "").replace("，", "").trim()
    if (cleaned.isEmpty()) return null
    var totalSeconds = 0.0
    var matched = false

    Regex("(\\d+(?:\\.\\d+)?)\\s*(?:天|日)").find(cleaned)?.let { m ->
        m.groupValues[1].toDoubleOrNull()?.let {
            totalSeconds += it * 86400.0
            matched = true
        }
    }
    Regex("(\\d+(?:\\.\\d+)?)\\s*(?:小时|时|h|H)").find(cleaned)?.let { m ->
        m.groupValues[1].toDoubleOrNull()?.let {
            totalSeconds += it * 3600.0
            matched = true
        }
    }
    Regex("(\\d+(?:\\.\\d+)?)\\s*(?:分钟|分|min)").find(cleaned)?.let { m ->
        m.groupValues[1].toDoubleOrNull()?.let {
            totalSeconds += it * 60.0
            matched = true
        }
    }
    if (!matched) {
        Regex("(\\d+)\\s*秒").find(cleaned)?.let { m ->
            m.groupValues[1].toDoubleOrNull()?.let {
                totalSeconds += it
                matched = true
            }
        }
    }
    return if (matched && totalSeconds > 0.0) totalSeconds.toLong() else null
}
