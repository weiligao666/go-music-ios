package com.gomusicdl.shared.data

import com.gomusicdl.shared.engine.CryptoUtils
import com.gomusicdl.shared.engine.HttpClientFactory
import com.gomusicdl.shared.model.DownloadTask
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.NumberFormat
import kotlin.math.roundToLong

data class LocalAudioDeleteResult(
    val deletedSongs: List<Song> = emptyList(),
    val failedSongs: List<Song> = emptyList(),
    val toastMessage: String = "",
)

/**
 * Multiplatform local audio scanner and direct sandbox file deleter:
 * - Scans iOS `Documents/Music` (and root `Documents` files imported from the Files app)
 *   for audio files, enriching track metadata from download history when matched.
 * - Deletes audio files and sidecar `.lrc` files atomically without Android `MediaStore` dialogs.
 */
object LocalAudioDeleter {

    private val SUPPORTED_AUDIO_EXTS = setOf("mp3", "flac", "m4a", "mp4", "aac", "wav", "ogg", "oga", "alac")

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = bytes / 1024.0
        if (kb < 1024.0) {
            val roundedKb = kb.coerceAtLeast(1.0).roundToLong()
            return "$roundedKb KB"
        }
        val mb = kb / 1024.0
        if (mb < 1024.0) return "${NumberFormat.oneDecimal(mb)} MB"
        val gb = mb / 1024.0
        return "${NumberFormat.twoDecimals(gb)} GB"
    }

    fun buildDeleteConfirmMessage(songs: List<Song>): String {
        if (songs.isEmpty()) return ""
        val totalSize = formatFileSize(songs.sumOf { it.size.coerceAtLeast(0L) })
        return if (songs.size == 1) {
            val song = songs.first()
            val fileLabel = song.extra["display_name"]?.takeIf { it.isNotBlank() }
            val meta = listOfNotNull(
                fileLabel?.takeIf { it != song.name },
                totalSize.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (meta.isNotBlank()) {
                "将从设备存储中永久删除「${song.name}」（$meta），同时移出本地列表与播放队列，删除后无法恢复。"
            } else {
                "将从设备存储中永久删除「${song.name}」，同时移出本地列表与播放队列，删除后无法恢复。"
            }
        } else {
            val sizeHint = if (totalSize.isNotBlank()) "（共 $totalSize）" else ""
            "将从设备存储中永久删除选中的 ${songs.size} 个本地音频文件$sizeHint，同时移出本地列表与播放队列，删除后无法恢复。"
        }
    }

    fun buildDeleteResultToast(
        deletedSongs: List<Song>,
        failedCount: Int = 0,
        cancelledCount: Int = 0,
    ): String {
        val deletedCount = deletedSongs.size
        return when {
            deletedCount == 0 && cancelledCount > 0 -> "已取消删除"
            deletedCount == 0 && failedCount > 0 -> "删除本地音频失败，请检查文件权限"
            deletedCount == 0 -> "未找到可删除的本地音频"
            deletedCount == 1 && failedCount == 0 && cancelledCount == 0 ->
                "已删除「${deletedSongs.first().name}」"
            failedCount == 0 && cancelledCount == 0 ->
                "已删除 $deletedCount 个本地音频"
            cancelledCount > 0 && failedCount == 0 ->
                "已删除 $deletedCount 个，其余 $cancelledCount 个已取消"
            cancelledCount == 0 ->
                "已删除 $deletedCount 个，$failedCount 个删除失败"
            else ->
                "已删除 $deletedCount 个，$failedCount 个失败，$cancelledCount 个已取消"
        }
    }

    fun resolveDirectFile(localUri: String, explicitFilePath: String): KmpFile? {
        val explicit = explicitFilePath.trim()
        if (explicit.isNotBlank() && !explicit.startsWith("content://", ignoreCase = true)) {
            return KmpFile(explicit)
        }
        val uri = localUri.trim()
        if (uri.isEmpty() || uri.startsWith("content://", ignoreCase = true)) return null
        if (uri.startsWith("file://", ignoreCase = true)) {
            var rawPath = uri.substring(7)
            // Windows file:///D:/... leaves leading slash before drive letter
            if (rawPath.length >= 3 && rawPath[0] == '/' && rawPath[2] == ':') {
                rawPath = rawPath.substring(1)
            }
            val decoded = HttpClientFactory.urlDecode(rawPath)
            if (decoded.isNotBlank()) return KmpFile(decoded)
        }
        if (uri.startsWith("/") || (uri.length >= 2 && uri[1] == ':')) {
            return KmpFile(uri)
        }
        return null
    }

    fun deleteDirectFileAndAdjacentLrc(
        localUri: String,
        explicitFilePath: String,
        additionalLyricPath: String = "",
    ): Boolean {
        val file = resolveDirectFile(localUri, explicitFilePath) ?: return false
        val removed = !file.exists() || file.delete()
        if (removed) {
            val parent = file.parent
            val stem = file.nameWithoutExtension
            if (parent != null && stem.isNotBlank()) {
                val adjacentLrc = parent.child("$stem.lrc")
                if (adjacentLrc.exists() && !adjacentLrc.isDirectory()) {
                    adjacentLrc.delete()
                }
            }
            if (additionalLyricPath.isNotBlank()) {
                val extraLrc = KmpFile(additionalLyricPath)
                if (extraLrc.exists() && !extraLrc.isDirectory()) {
                    extraLrc.delete()
                }
            }
        }
        return removed
    }

    fun deleteLocalSongs(songs: List<Song>): LocalAudioDeleteResult {
        val uniqueSongs = songs.distinctBy { it.uniqueKey }
        if (uniqueSongs.isEmpty()) {
            return LocalAudioDeleteResult(toastMessage = buildDeleteResultToast(emptyList()))
        }
        val deleted = ArrayList<Song>()
        val failed = ArrayList<Song>()
        for (song in uniqueSongs) {
            val explicitPath = song.extra["file_path"].orEmpty().trim()
            val sidecarLrc = song.extra["lyric_path"].orEmpty().trim()
            if (deleteDirectFileAndAdjacentLrc(song.localUri, explicitPath, sidecarLrc)) {
                deleted.add(song)
            } else {
                failed.add(song)
            }
        }
        return LocalAudioDeleteResult(
            deletedSongs = deleted,
            failedSongs = failed,
            toastMessage = buildDeleteResultToast(deleted, failedCount = failed.size),
        )
    }

    /**
     * Scans one or more local directories for supported audio files, enriching matched downloads
     * with original cover/duration/album/bitrate metadata and returning newest files first.
     */
    fun scanLocalAudioDirectories(
        directories: List<KmpFile>,
        downloadHistory: List<DownloadTask> = emptyList(),
    ): List<Song> {
        if (directories.isEmpty()) return emptyList()
        val taskByFileName = HashMap<String, DownloadTask>()
        for (task in downloadHistory) {
            if (!task.status.isPlayable || task.savedPath.isBlank()) continue
            val nameKey = KmpFile(task.savedPath).name.lowercase()
            if (nameKey.isNotEmpty() && !taskByFileName.containsKey(nameKey)) {
                taskByFileName[nameKey] = task
            }
        }

        val seenPaths = HashSet<String>()
        val entries = ArrayList<Pair<Long, Song>>()

        for (dir in directories) {
            if (!dir.exists() || !dir.isDirectory()) continue
            for (child in dir.listChildren()) {
                if (child.isDirectory()) continue
                val fileName = child.name
                if (fileName.startsWith(".")) continue
                val ext = child.extension.lowercase()
                if (ext !in SUPPORTED_AUDIO_EXTS) continue
                val absPath = child.absolutePath
                if (!seenPaths.add(absPath)) continue
                val size = child.length()
                if (size <= 0L) continue

                val matchedTask = taskByFileName[fileName.lowercase()]
                val stem = child.nameWithoutExtension
                val siblingLrc = dir.child("$stem.lrc").takeIf { it.exists() && !it.isDirectory() }?.absolutePath
                    ?: matchedTask?.lyricPath?.takeIf { it.isNotBlank() && KmpFile(it).exists() }
                    ?: ""

                val (parsedArtist, parsedTitle) = parseArtistAndTitleFromStem(stem)
                val baseSong = matchedTask?.song
                val localId = "file_${CryptoUtils.md5Hex(fileName.lowercase()).take(16)}"
                val bitrate = when {
                    (matchedTask?.resolvedBitrate ?: 0) > 0 -> matchedTask!!.resolvedBitrate
                    (baseSong?.bitrate ?: 0) > 0 -> baseSong!!.bitrate
                    ext in setOf("flac", "wav", "alac") -> 900
                    else -> 0
                }
                val fileUri = if (absPath.startsWith("/")) "file://$absPath" else "file:///$absPath"
                val modifiedAt = child.lastModifiedAtMs().takeIf { it > 0L } ?: (matchedTask?.createdAt ?: 0L)

                val song = Song(
                    id = localId,
                    name = baseSong?.name?.ifBlank { null } ?: parsedTitle,
                    artist = baseSong?.artist?.ifBlank { null } ?: parsedArtist,
                    album = baseSong?.album.orEmpty(),
                    albumId = baseSong?.albumId.orEmpty(),
                    duration = baseSong?.duration ?: 0,
                    size = size,
                    bitrate = bitrate,
                    source = MusicSource.LOCAL.id,
                    url = fileUri,
                    ext = ext,
                    cover = baseSong?.cover.orEmpty(),
                    link = baseSong?.link.orEmpty(),
                    isVip = false,
                    isLocal = true,
                    localUri = fileUri,
                    extra = buildMap {
                        put("file_path", absPath)
                        put("display_name", fileName)
                        if (siblingLrc.isNotBlank()) put("lyric_path", siblingLrc)
                        if (baseSong != null && !baseSong.isLocal) {
                            put("origin_source", baseSong.source)
                            put("origin_id", baseSong.id)
                        }
                    },
                )
                entries.add(modifiedAt to song)
            }
        }

        return entries
            .sortedWith(compareByDescending<Pair<Long, Song>> { it.first }.thenBy { it.second.name })
            .map { it.second }
    }

    private fun parseArtistAndTitleFromStem(stem: String): Pair<String, String> {
        val cleaned = stem.trim()
        val sepIdx = cleaned.indexOf(" - ")
        if (sepIdx > 0 && sepIdx + 3 < cleaned.length) {
            val artist = cleaned.substring(0, sepIdx).trim()
            val title = cleaned.substring(sepIdx + 3).trim()
            if (artist.isNotEmpty() && title.isNotEmpty()) {
                return artist to title
            }
        }
        return "本地音频" to cleaned.ifEmpty { "未知曲目" }
    }
}
