package com.gomusicdl.shared.player

import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.PlayMode
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.platform.PlatformTime
import kotlin.math.roundToInt

enum class NetworkTransport(val label: String) {
    WIFI("Wi-Fi"),
    CELLULAR("移动网络"),
    OFFLINE("无网络"),
    OTHER("其他网络"),
}

object NetworkQualityPolicy {
    fun effectivePlaybackQuality(
        settings: AppSettings,
        transport: NetworkTransport,
        explicitQuality: AudioQuality? = null,
    ): AudioQuality {
        if (explicitQuality != null) return explicitQuality
        if (!settings.separateNetworkQuality) return settings.defaultQuality
        return when (transport) {
            NetworkTransport.WIFI -> settings.wifiPlayQuality
            NetworkTransport.CELLULAR -> settings.cellularPlayQuality
            NetworkTransport.OFFLINE, NetworkTransport.OTHER -> settings.defaultQuality
        }
    }

    fun shouldBlockDownloadForNetwork(settings: AppSettings, transport: NetworkTransport): Boolean =
        settings.wifiOnlyDownload && transport == NetworkTransport.CELLULAR
}

data class PlaybackUiState(
    val currentSong: Song? = null,
    val resolvedStream: ResolvedStream? = null,
    val activeQuality: AudioQuality? = null,
    val queue: List<Song> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val playRequested: Boolean = false,
    val isBuffering: Boolean = false,
    val isResolving: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playMode: PlayMode = PlayMode.ORDER,
    val playbackSpeed: Float = 1.0f,
    val lyrics: ParsedLyrics = ParsedLyrics(),
    val lyricOffsetMs: Long = 0L,
    val hasCustomLyricOverride: Boolean = false,
    val isPlayingOfflineLocal: Boolean = false,
    val sleepTimerEndMs: Long = 0L,
    val sleepAfterCurrentTrack: Boolean = false,
    val heartLoading: Boolean = false,
    val heartNotice: String = "",
    val statusNotice: String = "",
    val errorMessage: String = "",
) {
    val effectiveLyricPositionMs: Long
        get() = (positionMs + lyricOffsetMs).coerceAtLeast(0L)

    val isSleepTimerActive: Boolean
        get() = sleepAfterCurrentTrack || sleepTimerEndMs > PlatformTime.currentTimeMillis()
}

enum class RepeatMode {
    OFF,
    ONE,
}

object AudioEffectsMath {
    val DEFAULT_BAND_FREQS_HZ: List<Int> = listOf(60, 230, 910, 3600, 14000)

    /**
     * Maps 5-band UI curve levels (milliBels) onto any hardware/engine band count
     * using smooth linear interpolation, clamped to [minMb, maxMb].
     */
    fun mapFiveBandLevelsToDeviceBands(
        fiveBandsMb: List<Int>,
        deviceBandCount: Int,
        minMb: Int,
        maxMb: Int,
    ): List<Short> {
        if (deviceBandCount <= 0) return emptyList()
        val src = List(5) { idx -> (fiveBandsMb.getOrNull(idx) ?: 0).coerceIn(minMb, maxMb) }
        if (deviceBandCount == 5) {
            return src.map { it.toShort() }
        }
        if (deviceBandCount == 1) {
            return listOf(src[2].toShort())
        }
        return List(deviceBandCount) { i ->
            val pos = i.toFloat() * 4f / (deviceBandCount - 1).toFloat()
            val lo = pos.toInt().coerceIn(0, 4)
            val hi = (lo + 1).coerceIn(0, 4)
            val frac = pos - lo
            val interp = src[lo] + (src[hi] - src[lo]) * frac
            interp.roundToInt().coerceIn(minMb, maxMb).toShort()
        }
    }
}

fun effectiveRepeatMode(
    playMode: PlayMode,
    queueSize: Int,
    sleepAfterCurrentTrack: Boolean = false,
): RepeatMode = when {
    sleepAfterCurrentTrack -> RepeatMode.OFF
    playMode == PlayMode.SINGLE -> RepeatMode.ONE
    queueSize == 1 && (playMode == PlayMode.ORDER || playMode == PlayMode.SHUFFLE) -> RepeatMode.ONE
    else -> RepeatMode.OFF
}

fun shouldKeepForegroundOnTrackEnd(
    playMode: PlayMode,
    queueSize: Int,
    currentIndex: Int,
    heartCanAdvance: Boolean,
    sleepAfterCurrentTrack: Boolean = false,
): Boolean {
    if (sleepAfterCurrentTrack || queueSize <= 0) return false
    return when (playMode) {
        PlayMode.SINGLE, PlayMode.ORDER, PlayMode.SHUFFLE -> true
        PlayMode.HEART -> (currentIndex + 1 in 0 until queueSize) || heartCanAdvance
    }
}

fun computePlaybackEnvelopeVolume(
    positionMs: Long,
    durationMs: Long,
    crossfadeSec: Int,
    sleepTimerRemainingMs: Long,
    isRepeatingSameTrack: Boolean,
): Float {
    var vol = 1f
    if (sleepTimerRemainingMs in 1L..10_000L) {
        vol = minOf(vol, (sleepTimerRemainingMs.toFloat() / 10_000f).coerceIn(0.05f, 1f))
    }
    if (crossfadeSec > 0 && !isRepeatingSameTrack && durationMs > 15_000L) {
        val fadeMs = (crossfadeSec * 1000L).coerceAtMost(durationMs / 3L)
        val remaining = (durationMs - positionMs).coerceAtLeast(0L)
        if (remaining < fadeMs) {
            val frac = (remaining.toFloat() / fadeMs.toFloat()).coerceIn(0.06f, 1f)
            vol = minOf(vol, frac)
        }
    }
    return vol.coerceIn(0.05f, 1f)
}
