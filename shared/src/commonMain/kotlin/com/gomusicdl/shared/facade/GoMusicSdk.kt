package com.gomusicdl.shared.facade

import com.gomusicdl.shared.auth.CapturedCookieResult
import com.gomusicdl.shared.auth.WebLoginCatalog
import com.gomusicdl.shared.auth.WebLoginSpec
import com.gomusicdl.shared.auth.WebNavigationAction
import com.gomusicdl.shared.data.AppRepository
import com.gomusicdl.shared.data.AudioMetadataTagger
import com.gomusicdl.shared.data.AudioTagMetadata
import com.gomusicdl.shared.data.BackupManager
import com.gomusicdl.shared.data.BackupSummary
import com.gomusicdl.shared.data.RestoreMergeMode
import com.gomusicdl.shared.engine.BilingualLyricTranslator
import com.gomusicdl.shared.engine.CryptoUtils
import com.gomusicdl.shared.engine.HeartRecommendations
import com.gomusicdl.shared.engine.MusicAggregator
import com.gomusicdl.shared.engine.ParsedLinkResult
import com.gomusicdl.shared.engine.PodcastProvider
import com.gomusicdl.shared.model.AudioQuality
import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.model.ParsedLyrics
import com.gomusicdl.shared.model.PlatformListenStat
import com.gomusicdl.shared.model.Playlist
import com.gomusicdl.shared.model.PlaylistCategory
import com.gomusicdl.shared.model.QRLoginResult
import com.gomusicdl.shared.model.QRLoginSession
import com.gomusicdl.shared.model.ResolvedStream
import com.gomusicdl.shared.model.Song
import com.gomusicdl.shared.model.TopList
import com.gomusicdl.shared.platform.KmpFile
import com.gomusicdl.shared.platform.PlatformTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

data class ResolvedTrackResult(
    val song: Song,
    val stream: ResolvedStream,
)

data class PlaylistDetailResult(
    val playlist: Playlist,
    val songs: List<Song>,
)

data class M3u8ImportResult(
    val playlistName: String,
    val songs: List<Song>,
)

data class FinalizedDownloadResult(
    val finalPath: String,
    val ext: String,
    val size: Long,
    val embedded: Boolean,
    val lyricPath: String,
)

/**
 * Swift-friendly KMP entry point (`GoMusicSdk`) exposing type-safe `async` APIs.
 */
class GoMusicSdk(
    val repository: AppRepository,
    val aggregator: MusicAggregator = MusicAggregator(),
    storageRootPath: String = "",
) {
    constructor(storageRootPath: String) : this(
        repository = AppRepository(storageRootPath),
        aggregator = MusicAggregator(),
        storageRootPath = storageRootPath,
    )

    private val heartRecommendations = HeartRecommendations(aggregator)

    init {
        if (storageRootPath.isNotBlank()) {
            val cacheDir = KmpFile(storageRootPath).child("cache")
            PodcastProvider.initDiskCache(cacheDir)
            BilingualLyricTranslator.initDiskCache(cacheDir)
        }
        aggregator.updateCookies(repository.cookies.value)
        val curSettings = repository.settings.value
        aggregator.updateSodaSigner(curSettings.sodaSignerUrl, curSettings.sodaSignerToken)
    }

    fun syncSignerFromSettings() {
        val s = repository.settings.value
        aggregator.updateSodaSigner(s.sodaSignerUrl, s.sodaSignerToken)
    }

    fun setPlatformCookie(sourceId: String, cookie: String) {
        repository.setCookie(sourceId, cookie)
        aggregator.updateCookie(sourceId, cookie)
    }

    suspend fun searchSongs(
        keyword: String,
        sourceIds: List<String>,
        limitPerSource: Int,
        page: Int,
    ): List<Song> = aggregator.searchSongs(
        keyword = keyword,
        sourceIds = sourceIds,
        settings = repository.settings.value,
        limitPerSource = limitPerSource,
        page = page,
    )

    suspend fun searchPlaylists(
        keyword: String,
        sourceIds: List<String>,
        limitPerSource: Int,
        page: Int,
    ): List<Playlist> = aggregator.searchPlaylists(keyword, sourceIds, limitPerSource, page)

    suspend fun searchAlbums(
        keyword: String,
        sourceIds: List<String>,
        limitPerSource: Int,
        page: Int,
    ): List<Playlist> = aggregator.searchAlbums(keyword, sourceIds, limitPerSource, page)

    suspend fun resolveStream(
        song: Song,
        quality: AudioQuality,
        allowCrossSourceFallback: Boolean,
        forceRefresh: Boolean,
    ): ResolvedTrackResult? =
        aggregator.resolveStream(song, quality, allowCrossSourceFallback, forceRefresh)
            ?.let { (resolvedSong, stream) -> ResolvedTrackResult(resolvedSong, stream) }

    /** Stage 1 fast lyrics (returns original/native bilingual lyrics immediately without waiting for machine translation). */
    suspend fun getLyricsFast(song: Song): ParsedLyrics {
        val override = repository.getLyricOverride(song.uniqueKey)
        if (override != null) {
            val custom = aggregator.getLyricsExact(override.targetSong)
            if (!custom.isEmpty) return custom
        }
        return aggregator.getLyrics(song)
    }

    /** Full bilingual lyrics (Stage 1 + automatic EN->ZH translation when English lines lack translations). */
    suspend fun getLyrics(song: Song): ParsedLyrics {
        val fast = getLyricsFast(song)
        if (fast.isEmpty) return fast
        return BilingualLyricTranslator.ensureChineseTranslation(fast, cacheId = song.uniqueKey)
    }

    suspend fun translateLyricsIfNeeded(lyrics: ParsedLyrics, cacheId: String): ParsedLyrics {
        if (lyrics.isEmpty) return lyrics
        return BilingualLyricTranslator.ensureChineseTranslation(lyrics, cacheId = cacheId)
    }

    suspend fun prewarmPodcasts(count: Int = 3) {
        aggregator.prewarmPodcasts(count)
    }

    suspend fun searchLyricCandidates(keyword: String, limitPerSource: Int): List<Song> =
        aggregator.searchLyricCandidates(keyword, limitPerSource)

    suspend fun getPlaylistDetail(sourceId: String, playlistId: String): PlaylistDetailResult? =
        aggregator.getPlaylistDetail(sourceId, playlistId)?.let { PlaylistDetailResult(it.first, it.second) }

    suspend fun getAlbumDetail(sourceId: String, albumId: String): PlaylistDetailResult? =
        aggregator.getAlbumDetail(sourceId, albumId)?.let { PlaylistDetailResult(it.first, it.second) }

    suspend fun getTopLists(sourceId: String): List<TopList> = aggregator.getTopLists(sourceId)

    suspend fun getTopListSongs(sourceId: String, topListId: String, limit: Int): List<Song> =
        aggregator.getTopListSongs(sourceId, topListId, limit)

    suspend fun getPlaylistCategories(sourceId: String): List<PlaylistCategory> =
        aggregator.getPlaylistCategories(sourceId)

    suspend fun getCategoryPlaylists(sourceId: String, categoryId: String, page: Int, limit: Int): List<Playlist> =
        aggregator.getCategoryPlaylists(sourceId, categoryId, page, limit)

    suspend fun getUserPlaylists(sourceId: String): List<Playlist> =
        aggregator.getUserPlaylists(sourceId)

    suspend fun parseLink(rawInput: String): ParsedLinkResult? = aggregator.parseLink(rawInput)

    suspend fun parsePlaylistLink(rawInput: String, preferredSource: MusicSource?): PlaylistDetailResult? =
        aggregator.parsePlaylistLink(rawInput, preferredSource)?.let { PlaylistDetailResult(it.first, it.second) }

    suspend fun recommendHeartSongs(seed: Song, excluded: List<Song>, limit: Int): List<Song> =
        heartRecommendations.recommend(
            seed = seed,
            favorites = repository.favorites.value,
            recents = repository.recentPlayed.value,
            settings = repository.settings.value,
            excluded = excluded,
            limit = limit,
        )

    suspend fun createQrLogin(sourceId: String): QRLoginSession? = aggregator.createQrLogin(sourceId)

    suspend fun checkQrLogin(sourceId: String, key: String): QRLoginResult? {
        val res = aggregator.checkQrLogin(sourceId, key)
        if (res != null && res.cookie.isNotBlank()) {
            setPlatformCookie(sourceId, res.cookie)
        }
        return res
    }

    fun webLoginSpec(source: MusicSource): WebLoginSpec = WebLoginCatalog.specFor(source)

    fun classifyWebLoginUrl(rawUrl: String): WebNavigationAction = WebLoginCatalog.classifyUrl(rawUrl)

    fun evaluateWebLoginCookies(source: MusicSource, rawCookieHeaders: List<String>): CapturedCookieResult =
        WebLoginCatalog.evaluateCookies(source, rawCookieHeaders)

    suspend fun syncAllPlatformListenStats(): List<PlatformListenStat> {
        val stats = aggregator.syncAllFourPlatformListenStats()
        stats.forEach { repository.updatePlatformListenStat(it) }
        return stats
    }

    private fun decryptWorkingFile(rawFile: KmpFile, rawFilePath: String, stream: ResolvedStream): KmpFile {
        return when (stream.encryptedMode) {
            "migu_z3d" -> {
                val decTmp = KmpFile("${rawFilePath}.dec")
                CryptoUtils.decryptMiguZ3DFile(rawFile, decTmp, stream.decryptKey)
                decTmp
            }
            "soda_cenc" -> {
                val decTmp = KmpFile("${rawFilePath}.dec")
                val ok = CryptoUtils.decryptSodaMp4File(rawFile, decTmp, stream.decryptKey)
                if (!ok) {
                    decTmp.delete()
                    throw IllegalStateException("汽水加密音频解密失败（缺少有效 CENC 密钥或容器损坏）")
                }
                decTmp
            }
            else -> rawFile
        }
    }

    suspend fun decryptAndTagDownloadedFile(
        rawFilePath: String,
        finalFilePath: String,
        stream: ResolvedStream,
        meta: AudioTagMetadata,
        embedTags: Boolean,
    ): String = withContext(Dispatchers.IO) {
        val rawFile = KmpFile(rawFilePath)
        val workingFile = decryptWorkingFile(rawFile, rawFilePath, stream)
        try {
            val detectedExt = CryptoUtils.detectAudioExt(workingFile, stream.ext.ifBlank { "mp3" })
            val finalFile = KmpFile(finalFilePath)
            if (embedTags) {
                AudioMetadataTagger.embedMetadata(workingFile, finalFile, detectedExt, meta)
            } else {
                AudioMetadataTagger.streamCopy(workingFile, finalFile)
            }
            detectedExt
        } finally {
            if (workingFile.absolutePath != rawFile.absolutePath) {
                workingFile.delete()
            }
        }
    }

    suspend fun finalizeDownloadedTrack(
        rawFilePath: String,
        outputDirPath: String,
        baseFileName: String,
        stream: ResolvedStream,
        meta: AudioTagMetadata,
        embedTags: Boolean,
        exportLrcText: String,
    ): FinalizedDownloadResult = withContext(Dispatchers.IO) {
        val rawFile = KmpFile(rawFilePath)
        val workingFile = decryptWorkingFile(rawFile, rawFilePath, stream)
        try {
            val detectedExt = CryptoUtils.detectAudioExt(workingFile, stream.ext.ifBlank { "mp3" })
            val outDir = KmpFile(outputDirPath).mkdirs()
            val safeBase = baseFileName.ifBlank { "track" }
            val finalFile = outDir.child("$safeBase.$detectedExt")
            val stageOut = outDir.child(".$safeBase.$detectedExt.tmp")
            stageOut.delete()
            val embedded = if (embedTags) {
                AudioMetadataTagger.embedMetadata(workingFile, stageOut, detectedExt, meta)
            } else {
                AudioMetadataTagger.streamCopy(workingFile, stageOut)
                false
            }
            if (!stageOut.renameTo(finalFile)) {
                AudioMetadataTagger.streamCopy(stageOut, finalFile)
                stageOut.delete()
            }
            var lyricPath = ""
            if (exportLrcText.isNotBlank()) {
                val lrcFile = outDir.child("$safeBase.lrc")
                runCatching {
                    lrcFile.writeText(exportLrcText)
                    lyricPath = lrcFile.absolutePath
                }
            }
            FinalizedDownloadResult(
                finalPath = finalFile.absolutePath,
                ext = detectedExt,
                size = finalFile.length(),
                embedded = embedded,
                lyricPath = lyricPath,
            )
        } finally {
            if (workingFile.absolutePath != rawFile.absolutePath) {
                workingFile.delete()
            }
        }
    }

    fun extractEmbeddedLyrics(filePath: String, extHint: String): String? =
        AudioMetadataTagger.extractEmbeddedLyrics(filePath, extHint)

    fun exportBackupJson(appVersion: String, includeSensitive: Boolean): String {
        val snapshot = BackupManager.buildSnapshot(repository, appVersion, includeSensitive)
        return BackupManager.encodeBackupJson(snapshot, includeSensitive)
    }

    fun restoreFromBackupJson(
        rawJson: String,
        mode: RestoreMergeMode,
        restoreCookies: Boolean,
    ): BackupSummary {
        val payload = BackupManager.decodeBackupJson(rawJson, repository.settings.value).getOrThrow()
        val summary = BackupManager.applyRestore(repository, payload, mode, restoreCookies)
        aggregator.updateCookies(repository.cookies.value)
        syncSignerFromSettings()
        return summary
    }

    fun exportPlaylistM3u8(name: String, songs: List<Song>): String =
        BackupManager.exportPlaylistToM3u8(name, songs)

    fun importPlaylistM3u8(rawM3u8: String, fallbackName: String): M3u8ImportResult {
        val (name, songs) = BackupManager.parseM3u8(rawM3u8, fallbackName)
        return M3u8ImportResult(name, songs)
    }

    suspend fun uploadWebDavBackup(appVersion: String, includeSensitive: Boolean): String {
        val cfg = repository.settings.value.webDav
        val json = exportBackupJson(appVersion, includeSensitive)
        val msg = BackupManager.uploadBackupToWebDav(cfg, json).getOrThrow()
        repository.setLastWebDavBackupMs(PlatformTime.currentTimeMillis())
        return msg
    }

    suspend fun restoreWebDavBackup(mode: RestoreMergeMode, restoreCookies: Boolean): BackupSummary {
        val cfg = repository.settings.value.webDav
        val raw = BackupManager.downloadBackupFromWebDav(cfg).getOrThrow()
        return restoreFromBackupJson(raw, mode, restoreCookies)
    }
}
