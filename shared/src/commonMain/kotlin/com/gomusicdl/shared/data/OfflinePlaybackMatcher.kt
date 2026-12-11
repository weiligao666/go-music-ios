package com.gomusicdl.shared.data

import com.gomusicdl.shared.engine.HttpClientFactory
import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.DownloadTask
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.platform.KmpFile

data class LocalAudioMatch(
    val uri: String,
    val path: String,
    val ext: String,
    val size: Long,
    val bitrate: Int = 0,
    val lyricPath: String = "",
)

/**
 * Multiplatform matcher binding an online [Song] to an already-downloaded local audio file
 * for zero-data offline playback across Android & iOS sandboxes.
 */
object OfflinePlaybackMatcher {

    private val AUDIO_EXTS = listOf("flac", "wav", "mp3", "m4a", "ogg", "aac")

    fun findLocalMatch(
        song: Song,
        downloadTasks: List<DownloadTask>,
        settings: AppSettings,
        searchDirs: List<KmpFile> = emptyList(),
        isUriReadable: (String) -> Boolean = ::defaultFileReadable,
    ): LocalAudioMatch? {
        if (song.isLocal && song.localUri.isNotBlank()) {
            return LocalAudioMatch(
                uri = song.localUri,
                path = song.extra["file_path"].orEmpty(),
                ext = song.ext.ifBlank { "mp3" },
                size = song.size,
                bitrate = song.bitrate,
            )
        }

        // 1. Exact song uniqueKey in playable download history
        val exactTask = findPlayableTaskMatch(song, downloadTasks, exactOnly = true)
        if (exactTask != null && isUriReadable(exactTask.savedUri.ifBlank { exactTask.savedPath })) {
            return taskToMatch(exactTask, song.duration)
        }

        // 2. Direct sandbox directory lookup by formatted filename
        val candidateBaseNames = linkedSetOf(
            formatFilename(settings.filenameTemplate, song),
            formatFilename("{artist} - {name}", song),
        ).filter { it.isNotBlank() }

        for (dir in searchDirs) {
            for (baseName in candidateBaseNames) {
                for (ext in AUDIO_EXTS) {
                    val f = dir.child("$baseName.$ext")
                    if (f.exists() && f.length() > 0L) {
                        val lrcFile = dir.child("$baseName.lrc")
                        val lrcPath = if (lrcFile.exists()) lrcFile.absolutePath else ""
                        val sz = f.length()
                        return LocalAudioMatch(
                            uri = "file://${f.absolutePath}",
                            path = f.absolutePath,
                            ext = ext,
                            size = sz,
                            bitrate = estimateBitrateKbps(sz, song.duration),
                            lyricPath = lrcPath,
                        )
                    }
                }
            }
        }

        // 3. Cross-platform normalized (title + artist) match in playable download history
        val crossTask = findPlayableTaskMatch(song, downloadTasks, exactOnly = false)
        if (crossTask != null && isUriReadable(crossTask.savedUri.ifBlank { crossTask.savedPath })) {
            return taskToMatch(crossTask, song.duration)
        }

        return null
    }

    fun findPlayableTaskMatch(
        song: Song,
        downloadTasks: List<DownloadTask>,
        exactOnly: Boolean,
    ): DownloadTask? {
        val playable = downloadTasks.filter {
            it.status.isPlayable && (it.savedUri.isNotBlank() || it.savedPath.isNotBlank())
        }
        if (playable.isEmpty()) return null

        playable.firstOrNull { it.song.uniqueKey == song.uniqueKey }?.let { return it }
        if (exactOnly) return null

        val targetName = normalizeKey(song.name)
        val targetArtist = normalizeKey(song.artist)
        if (targetName.isEmpty() || targetArtist.isEmpty()) return null

        return playable.firstOrNull { task ->
            normalizeKey(task.song.name) == targetName &&
                normalizeKey(task.song.artist) == targetArtist
        }
    }

    private fun taskToMatch(task: DownloadTask, fallbackDurationSec: Int): LocalAudioMatch {
        val size = task.totalBytes.takeIf { it > 0L } ?: task.bytesDownloaded
        val dur = task.song.duration.takeIf { it > 0 } ?: fallbackDurationSec
        val ext = task.ext.ifBlank { task.song.ext }.ifBlank { "mp3" }
        val bitrate = task.song.bitrate.takeIf { it > 0 } ?: estimateBitrateKbps(size, dur)
        val uri = task.savedUri.ifBlank {
            if (task.savedPath.startsWith("file://")) task.savedPath else "file://${task.savedPath}"
        }
        return LocalAudioMatch(
            uri = uri,
            path = task.savedPath,
            ext = ext,
            size = size,
            bitrate = bitrate,
            lyricPath = task.lyricPath,
        )
    }

    fun estimateBitrateKbps(sizeBytes: Long, durationSec: Int): Int {
        if (sizeBytes <= 0L || durationSec <= 0) return 0
        return ((sizeBytes * 8L) / 1000L / durationSec.toLong()).toInt().coerceIn(32, 9600)
    }

    fun formatFilename(template: String, song: Song): String {
        val raw = template
            .replace("{name}", song.name)
            .replace("{artist}", song.artist.ifBlank { "Unknown" })
            .replace("{album}", song.album.ifBlank { "Unknown" })
            .replace("{source}", song.source)
        return HttpClientFactory.sanitizeFilename(raw).take(120)
    }

    fun normalizeKey(raw: String): String =
        raw.trim()
            .lowercase()
            .replace(Regex("\\([^)]*\\)|（[^）]*）|\\[[^]]*]"), "")
            .replace(Regex("[^\\p{L}\\p{Nd}]"), "")

    private fun defaultFileReadable(uriOrPath: String): Boolean {
        if (uriOrPath.isBlank()) return false
        val path = uriOrPath.removePrefix("file://")
        val f = KmpFile(path)
        return f.exists() && f.length() > 0L
    }
}
