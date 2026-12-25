package com.gomusicdl.shared.data

object DownloadQualityGuards {

    private val LOSSLESS_EXTS = setOf("flac", "wav", "alac", "ape")

    /**
     * Flags corrupt error payloads (< 16KB) and truncated / disguised preview files whose
     * size is implausibly small for the claimed format and track duration.
     */
    fun isSuspiciouslySmallFile(
        fileBytes: Long,
        ext: String,
        expectedDurationSec: Int,
        isPreview: Boolean,
    ): Boolean {
        if (fileBytes < 16 * 1024L) return true
        if (isPreview || expectedDurationSec < 60) return false
        val normExt = ext.trim().lowercase()
        val minBytesPerSec = if (normExt in LOSSLESS_EXTS) 25_000L else 5_000L
        return fileBytes < expectedDurationSec.toLong() * minBytesPerSec
    }

    fun formatDownloadQualityBadge(ext: String, bitrateKbps: Int): String {
        val cleanExt = ext.trim().uppercase()
        if (cleanExt.isEmpty() && bitrateKbps <= 0) return ""
        val isLossless = cleanExt in setOf("FLAC", "WAV", "ALAC", "APE") || bitrateKbps >= 700
        val isHigh = bitrateKbps >= 280
        val brText = if (bitrateKbps > 0) "${bitrateKbps}k" else ""
        return when {
            isLossless && brText.isNotEmpty() -> "无损 ${cleanExt.ifEmpty { "FLAC" }} · $brText"
            isLossless -> "无损 ${cleanExt.ifEmpty { "FLAC" }}"
            isHigh && brText.isNotEmpty() -> "高品 ${cleanExt.ifEmpty { "MP3" }} · $brText"
            cleanExt.isNotEmpty() && brText.isNotEmpty() -> "$cleanExt · $brText"
            cleanExt.isNotEmpty() -> cleanExt
            else -> brText
        }
    }
}
