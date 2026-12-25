package com.gomusicdl.shared.model

import com.gomusicdl.shared.platform.NumberFormat
import com.gomusicdl.shared.platform.PlatformTime

enum class MusicSource(
    val id: String,
    val displayName: String,
    val shortName: String,
    val defaultEnabled: Boolean = false,
    val supportsPlaylist: Boolean = true,
    val supportsAlbum: Boolean = true,
    val supportsTopList: Boolean = false,
    val supportsCategories: Boolean = false,
    val supportsUserPlaylists: Boolean = false,
    val supportsQrLogin: Boolean = false,
    val loginUrl: String = "",
    val cookieDomain: String = "",
    val cookieHint: String = "",
) {
    NETEASE(
        id = "netease",
        displayName = "网易云音乐",
        shortName = "网易云",
        defaultEnabled = true,
        supportsTopList = true,
        supportsCategories = true,
        supportsUserPlaylists = true,
        supportsQrLogin = true,
        loginUrl = "https://music.163.com",
        cookieDomain = "music.163.com",
        cookieHint = "登录后提取 Cookie（含 MUSIC_U），或直接使用下方扫码登录；程序会自动补齐 os=pc; appver=8.9.70 解锁高音质。",
    ),
    QQ(
        id = "qq",
        displayName = "QQ 音乐",
        shortName = "QQ",
        defaultEnabled = true,
        supportsTopList = true,
        supportsCategories = true,
        supportsUserPlaylists = true,
        supportsQrLogin = true,
        loginUrl = "https://y.qq.com",
        cookieDomain = "u.y.qq.com",
        cookieHint = "QQ 音乐下载高音质或个人歌单需有效 Cookie（含 uin/qqmusic_key），可使用 QQ 扫码登录或手动粘贴。",
    ),
    KUGOU(
        id = "kugou",
        displayName = "酷狗音乐",
        shortName = "酷狗",
        defaultEnabled = true,
        supportsTopList = true,
        supportsCategories = true,
        supportsUserPlaylists = true,
        supportsQrLogin = true,
        loginUrl = "https://www.kugou.com",
        cookieDomain = "www.kugou.com",
        cookieHint = "支持免登录播放普通音质；推荐使用「扫码登录」获取完整客户端凭证以拉取个人云歌单与无损音质，也可在「我的平台歌单」直接绑定分享链接。",
    ),
    KUWO(
        id = "kuwo",
        displayName = "酷我音乐",
        shortName = "酷我",
        defaultEnabled = true,
        supportsTopList = true,
        supportsCategories = true,
        supportsUserPlaylists = true,
        loginUrl = "https://www.kuwo.cn",
        cookieDomain = "www.kuwo.cn",
        cookieHint = "免登录即可搜索、试听与下载（含无损与逐字歌词）；登录账号或在「发现 → 我的平台歌单」绑定分享链接即可查看个人歌单。",
    ),
    MIGU(
        id = "migu",
        displayName = "咪咕音乐",
        shortName = "咪咕",
        defaultEnabled = true,
        supportsTopList = true,
        supportsCategories = true,
        loginUrl = "https://music.migu.cn",
        cookieDomain = "music.migu.cn",
        cookieHint = "免登录支持热歌榜、无损/320k 试听下载与歌词。",
    ),
    BILIBILI(
        id = "bilibili",
        displayName = "Bilibili",
        shortName = "B站",
        defaultEnabled = true,
        supportsPlaylist = false,
        supportsAlbum = false,
        supportsQrLogin = true,
        loginUrl = "https://www.bilibili.com",
        cookieDomain = "api.bilibili.com",
        cookieHint = "支持 BV/合集/分P 音频解析；登录（含 SESSDATA）或扫码可解锁 Hi-Res 无损音轨。",
    ),
    SODA(
        id = "soda",
        displayName = "汽水音乐",
        shortName = "汽水",
        defaultEnabled = false,
        supportsTopList = false,
        supportsCategories = false,
        supportsUserPlaylists = false,
        loginUrl = "https://www.qishui.com",
        cookieDomain = "api.qishui.com",
        cookieHint = "免登录可搜索、试听公开曲目与提取分享页音频；完整无损需配置 Cookie 与远程签名服务。",
    ),
    FIVESING(
        id = "fivesing",
        displayName = "5sing",
        shortName = "5sing",
        defaultEnabled = false,
        supportsPlaylist = false,
        supportsAlbum = false,
        loginUrl = "https://5sing.kugou.com",
        cookieDomain = "5sing.kugou.com",
        cookieHint = "原创/翻唱/伴奏音乐库，免登录可下载 320k/192k/128k。",
    ),
    QIANQIAN(
        id = "qianqian",
        displayName = "千千音乐",
        shortName = "千千",
        defaultEnabled = false,
        supportsPlaylist = false,
        supportsCategories = false,
        loginUrl = "https://music.91q.com",
        cookieDomain = "music.91q.com",
        cookieHint = "太合千千音乐，支持歌曲/专辑搜索、专辑/歌单/单曲解析与试听下载。",
    ),
    JAMENDO(
        id = "jamendo",
        displayName = "Jamendo",
        shortName = "Jamendo",
        defaultEnabled = false,
        supportsAlbum = false,
        loginUrl = "https://www.jamendo.com",
        cookieDomain = "www.jamendo.com",
        cookieHint = "独立音乐与 CC 协议免费曲库，无需登录即可直接流式播放与下载；可选配置 Jamendo 会话 Cookie。",
    ),
    JOOX(
        id = "joox",
        displayName = "JOOX",
        shortName = "JOOX",
        defaultEnabled = false,
        supportsPlaylist = false,
        supportsAlbum = false,
        supportsCategories = false,
        loginUrl = "https://www.joox.com",
        cookieDomain = "www.joox.com",
        cookieHint = "海外流行曲库，内置默认会话，必要时可手动填入 wmid/session_key Cookie。",
    ),
    APPLE(
        id = "apple",
        displayName = "Apple Music",
        shortName = "Apple",
        defaultEnabled = false,
        supportsPlaylist = false,
        supportsTopList = true,
        supportsCategories = false,
        loginUrl = "https://music.apple.com",
        cookieDomain = "amp-api.music.apple.com",
        cookieHint = "免登录支持全球 8 地区 Top 100 榜单、专辑搜索与公开片段试听；公开接口仅返回 30 秒试听。",
    ),
    PODCAST(
        id = "podcast",
        displayName = "英文播客",
        shortName = "播客",
        defaultEnabled = false,
        supportsPlaylist = true,
        supportsAlbum = false,
        supportsTopList = true,
        supportsCategories = true,
        supportsUserPlaylists = true,
        supportsQrLogin = false,
        loginUrl = "https://podcasts.apple.com",
        cookieDomain = "podcasts.apple.com",
        cookieHint = "免登录直接收听与下载：内置精选英文听力播客、Apple Podcasts 搜索与手动 RSS 订阅，支持 SRT/VTT 字幕与节目文稿转同步歌词。",
    ),
    LOCAL(
        id = "local",
        displayName = "本地音乐",
        shortName = "本地",
        defaultEnabled = false,
        supportsPlaylist = false,
        supportsAlbum = false,
    );

    companion object {
        val onlineSources: List<MusicSource> = entries.filter { it != LOCAL && it != PODCAST }
        val searchableSources: List<MusicSource> = entries.filter { it != LOCAL }
        val defaultSearchSources: List<MusicSource> = onlineSources.filter { it.defaultEnabled }
        val topListSources: List<MusicSource> = searchableSources.filter { it.supportsTopList }
        val categorySources: List<MusicSource> = searchableSources.filter { it.supportsCategories }
        val qrLoginSources: List<MusicSource> = onlineSources.filter { it.supportsQrLogin }
        val userPlaylistSources: List<MusicSource> = searchableSources.filter { it.supportsUserPlaylists }

        fun fromId(id: String?): MusicSource? {
            val normalized = id?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.id == normalized }
        }
    }
}

enum class AudioQuality(val value: String, val label: String, val rank: Int) {
    AUTO("auto", "自动最高音质", 99),
    MASTER("master", "超清母带", 90),
    ATMOS_51("atmos_51", "全景声 5.1", 85),
    ATMOS("atmos", "杜比全景声", 80),
    SPATIAL("spatial", "沉浸环绕声", 75),
    VIVID("vivid", "臻音全景声", 72),
    ULTRA("ultra", "超高品质 640k+", 70),
    HIRES("hires", "Hi-Res 无损", 65),
    LOSSLESS("lossless", "无损 FLAC", 60),
    HIGH("high", "高品质 320k", 40),
    HIGHER("higher", "较高品质 192k", 30),
    STANDARD("standard", "标准 128k", 20),
    LOW("low", "流畅 64k", 10),
    PREVIEW("preview", "试听片段", 5);

    companion object {
        val userSelectable: List<AudioQuality> = listOf(
            AUTO, MASTER, HIRES, LOSSLESS, HIGH, HIGHER, STANDARD, LOW
        )

        fun inferFromStream(ext: String, bitrate: Int, isPreview: Boolean = false): AudioQuality? {
            if (isPreview) return PREVIEW
            val e = ext.trim().lowercase()
            return when {
                bitrate >= 2200 -> MASTER
                bitrate >= 1200 -> HIRES
                e in setOf("flac", "wav", "ape", "alac") || bitrate >= 600 -> LOSSLESS
                bitrate >= 260 -> HIGH
                bitrate >= 160 -> HIGHER
                bitrate >= 96 -> STANDARD
                bitrate > 0 -> LOW
                else -> null
            }
        }

        fun normalize(raw: String?): AudioQuality {
            return when (raw?.trim()?.lowercase()) {
                "", "auto" -> AUTO
                "master", "ai00", "zq32", "jymaster" -> MASTER
                "atmos_51", "spatial_51", "5.1", "q001" -> ATMOS_51
                "atmos", "q000", "dolby" -> ATMOS
                "spatial", "sky", "jyeffect" -> SPATIAL
                "vivid" -> VIVID
                "ultra", "640", "640k", "ogg", "o801" -> ULTRA
                "hires", "hi_res", "hi-res", "24bit", "sq", "zq", "zq24" -> HIRES
                "lossless", "flac", "f000" -> LOSSLESS
                "high", "320", "320k", "m800", "hq", "exhigh", "highest" -> HIGH
                "higher", "192", "192k", "medium" -> HIGHER
                "standard", "128", "128k", "m500", "pq" -> STANDARD
                "low", "64", "64k", "lq" -> LOW
                "preview", "sample", "trial", "try" -> PREVIEW
                else -> AUTO
            }
        }
    }
}

data class Song(
    val id: String,
    val name: String,
    val artist: String,
    val album: String = "",
    val albumId: String = "",
    val duration: Int = 0, // seconds
    val size: Long = 0L,   // bytes
    val bitrate: Int = 0,  // kbps
    val source: String,
    val url: String = "",
    val ext: String = "",
    val cover: String = "",
    val link: String = "",
    val extra: Map<String, String> = emptyMap(),
    val isVip: Boolean = false,
    val isLocal: Boolean = false,
    val localUri: String = "",
) {
    val uniqueKey: String get() = "$source::$id"

    fun formatDuration(): String {
        if (duration <= 0) return "--:--"
        val m = duration / 60
        val s = duration % 60
        return "${NumberFormat.pad2(m)}:${NumberFormat.pad2(s)}"
    }

    fun formatSize(): String {
        if (size <= 0L) return ""
        return "${NumberFormat.oneDecimal(size.toDouble() / (1024.0 * 1024.0))} MB"
    }

    fun qualityTag(): String {
        val e = ext.lowercase()
        return when {
            e == "wav" -> "WAV"
            e == "flac" || bitrate >= 700 -> "FLAC"
            bitrate >= 280 -> "320k"
            bitrate >= 160 -> "192k"
            bitrate >= 96 -> "128k"
            e.isNotBlank() -> e.uppercase()
            else -> ""
        }
    }

    fun sourceEnum(): MusicSource = MusicSource.fromId(source) ?: MusicSource.NETEASE
}

data class ResolvedStream(
    val url: String,
    val ext: String = "mp3",
    val bitrate: Int = 0,
    val size: Long = 0L,
    val headers: Map<String, String> = emptyMap(),
    val backupUrls: List<String> = emptyList(),
    val encryptedMode: String = "", // "" | "soda_cenc" | "migu_z3d"
    val decryptKey: String = "",
    val isPreview: Boolean = false,
)

data class Playlist(
    val id: String,
    val name: String,
    val cover: String = "",
    val trackCount: Int = 0,
    val playCount: Long = 0L,
    val creator: String = "",
    val description: String = "",
    val source: String,
    val link: String = "",
    val isAlbum: Boolean = false,
    val extra: Map<String, String> = emptyMap(),
)

data class TopList(
    val id: String,
    val name: String,
    val cover: String = "",
    val description: String = "",
    val updateFrequency: String = "",
    val trackCount: Int = 0,
    val playCount: Long = 0L,
    val source: String,
    val link: String = "",
    val group: String = "",
    val extra: Map<String, String> = emptyMap(),
)

data class PlaylistCategory(
    val id: String,
    val name: String,
    val group: String = "",
    val source: String,
    val count: Int = 0,
    val hot: Boolean = false,
)

data class LyricWord(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

data class LyricLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val translation: String = "",
    val romaji: String = "",
    val words: List<LyricWord> = emptyList(),
)

data class ParsedLyrics(
    val lines: List<LyricLine> = emptyList(),
    val rawLrc: String = "",
    val isTimed: Boolean = true,
) {
    val isEmpty: Boolean get() = lines.isEmpty()

    fun activeLineIndex(positionMs: Long): Int {
        if (lines.isEmpty() || !isTimed) return -1
        var low = 0
        var high = lines.lastIndex
        var ans = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].startMs <= positionMs) {
                ans = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return ans
    }
}

enum class DownloadStatus(val label: String) {
    QUEUED("排队中"),
    WAITING_NETWORK("等待网络"),
    RESOLVING("解析音质"),
    DOWNLOADING("下载中"),
    DECRYPTING("解密处理"),
    TAGGING("写入封面与标签"),
    SYNCING_WEBDAV("同步 WebDAV"),
    COMPLETED("已完成"),
    COMPLETED_WITH_WARNING("已完成(有警告)"),
    SKIPPED("本地已存在"),
    FAILED("失败"),
    CANCELLED("已取消");

    val isActive: Boolean
        get() = this == QUEUED || this == WAITING_NETWORK || this == RESOLVING || this == DOWNLOADING ||
            this == DECRYPTING || this == TAGGING || this == SYNCING_WEBDAV

    val isPlayable: Boolean
        get() = this == COMPLETED || this == COMPLETED_WITH_WARNING || this == SKIPPED
}

data class DownloadTask(
    val id: String,
    val song: Song,
    val requestedQuality: String = "auto",
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val progress: Float = 0f,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val savedPath: String = "",
    val savedUri: String = "",
    val lyricPath: String = "",
    val ext: String = "",
    val resolvedBitrate: Int = 0,
    val resolvedSource: String = "",
    val message: String = "",
    val warning: String = "",
    val createdAt: Long = PlatformTime.currentTimeMillis(),
)

data class LocalCollection(
    val id: Long,
    val name: String,
    val description: String = "",
    val cover: String = "",
    val trackCount: Int = 0,
    val createdAt: Long = PlatformTime.currentTimeMillis(),
)

enum class QRLoginStatus(val value: String, val label: String) {
    WAITING("waiting", "等待扫码"),
    SCANNED("scanned", "已扫码，请在手机上确认"),
    SUCCESS("success", "登录成功"),
    EXPIRED("expired", "二维码已过期"),
    FAILED("failed", "登录失败"),
}

data class QRLoginSession(
    val source: String,
    val key: String,
    val qrContentUrl: String = "",
    val imageDataBase64: String = "",
    val expiresAtSec: Long = 0L,
    val extra: Map<String, String> = emptyMap(),
)

data class QRLoginResult(
    val source: String,
    val key: String,
    val status: QRLoginStatus,
    val message: String = "",
    val cookie: String = "",
)

enum class PlayMode(val label: String) {
    ORDER("顺序播放"),
    SINGLE("单曲循环"),
    SHUFFLE("随机播放"),
    HEART("心动模式");
}

enum class ThemeMode(val value: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色模式"),
    DARK("dark", "深色模式");

    companion object {
        fun fromValue(v: String?): ThemeMode = entries.firstOrNull { it.value == v } ?: SYSTEM
    }
}

enum class AppIconPreset(
    val value: String,
    val label: String,
    val aliasClassName: String,
    val iosAlternateIconName: String?,
) {
    WAVE("wave", "电蓝声波", "com.gomusic.android.LauncherWave", null),
    GIRL("girl", "猫耳少女", "com.gomusic.android.LauncherGirl", "AppIconGirl"),
    BOY("boy", "猫耳少年", "com.gomusic.android.LauncherBoy", "AppIconBoy"),
    CLASSIC("classic", "经典耳机", "com.gomusic.android.LauncherClassic", "AppIconClassic");

    companion object {
        fun fromValue(v: String?): AppIconPreset = entries.firstOrNull { it.value == v } ?: WAVE
    }
}

enum class SplashCoverMode(val value: String, val label: String) {
    WAVE("wave", "电蓝声波"),
    GIRL("girl", "猫耳少女"),
    BOY("boy", "猫耳少年"),
    CUSTOM("custom", "相册自选");

    companion object {
        fun fromValue(v: String?): SplashCoverMode = entries.firstOrNull { it.value == v } ?: WAVE
    }
}

data class WebDavConfig(
    val enabled: Boolean = false,
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val remoteDir: String = "music-dl",
) {
    val isConfigured: Boolean get() = enabled && url.isNotBlank()
}

enum class DownloadDirMode(val value: String, val label: String, val displayPath: String) {
    MUSIC("music", "Music/GoMusic", "Music/GoMusic"),
    DOWNLOADS("downloads", "Download/GoMusic（音词同目录）", "Download/GoMusic");

    companion object {
        fun fromValue(v: String?): DownloadDirMode = entries.firstOrNull { it.value == v } ?: MUSIC
    }
}

data class SavedPlaybackState(
    val queue: List<Song> = emptyList(),
    val currentIndex: Int = -1,
    val positionMs: Long = 0L,
    val playMode: PlayMode = PlayMode.ORDER,
    val playbackSpeed: Float = 1.0f,
)

enum class DesktopLyricsCardStep {
    HIDDEN,
    SHOWN,
    LOCKED,
    UNLOCKED,
}

enum class LyricSecondaryMode(val value: String, val label: String, val shortLabel: String) {
    OFF("off", "仅原文", "原"),
    TRANSLATION("translation", "显示翻译", "译"),
    ROMAJI("romaji", "显示罗马音", "音"),
    BOTH("both", "译文 + 罗马音", "全");

    fun next(hasTranslation: Boolean, hasRomaji: Boolean): LyricSecondaryMode {
        val available = buildList {
            add(OFF)
            if (hasTranslation) add(TRANSLATION)
            if (hasRomaji) add(ROMAJI)
            if (hasTranslation && hasRomaji) add(BOTH)
        }
        if (available.size <= 1) return this
        val idx = available.indexOf(this)
        return available[(idx + 1) % available.size]
    }

    fun resolveEffective(hasTranslation: Boolean, hasRomaji: Boolean): LyricSecondaryMode = when (this) {
        OFF -> OFF
        TRANSLATION -> if (hasTranslation) TRANSLATION else if (hasRomaji) ROMAJI else OFF
        ROMAJI -> if (hasRomaji) ROMAJI else if (hasTranslation) TRANSLATION else OFF
        BOTH -> when {
            hasTranslation && hasRomaji -> BOTH
            hasTranslation -> TRANSLATION
            hasRomaji -> ROMAJI
            else -> OFF
        }
    }

    companion object {
        fun fromValue(v: String?): LyricSecondaryMode =
            entries.firstOrNull { it.value == v } ?: TRANSLATION
    }
}

enum class EqPreset(val value: String, val label: String, val bandLevelsMb: List<Int>) {
    FLAT("flat", "纯净原声", listOf(0, 0, 0, 0, 0)),
    POP("pop", "流行", listOf(150, 300, 100, 250, 300)),
    VOCAL("vocal", "清澈人声", listOf(-150, 100, 450, 350, 100)),
    BASS("bass", "重低音", listOf(550, 400, 100, 0, 100)),
    ROCK("rock", "摇滚现场", listOf(400, 200, -100, 250, 450)),
    ACG("acg", "ACG", listOf(200, 150, 250, 350, 400)),
    CLASSICAL("classical", "古典厅堂", listOf(300, 150, -100, 200, 350)),
    JAZZ("jazz", "爵士", listOf(250, 100, 200, 150, 300)),
    CUSTOM("custom", "自定义", listOf(0, 0, 0, 0, 0));

    companion object {
        fun fromValue(v: String?): EqPreset =
            entries.firstOrNull { it.value == v } ?: FLAT
    }
}

enum class SurroundPreset(
    val value: String,
    val label: String,
    val subtitle: String,
    val centerGain: Float,
    val frontGain: Float,
    val surroundGain: Float,
    val lfeBoost: Float,
    val airGain: Float,
    val decayFactor: Float,
) {
    SURROUND_51(
        value = "surround_51",
        label = "沉浸环绕 5.1",
        subtitle = "均衡 5.1 声场，中置人声凝实、后环绕自然包围",
        centerGain = 1.00f,
        frontGain = 1.02f,
        surroundGain = 1.00f,
        lfeBoost = 0.34f,
        airGain = 1.00f,
        decayFactor = 1.00f,
    ),
    VOCAL_STAGE(
        value = "vocal_stage",
        label = "人声剧场",
        subtitle = "强化中置人声聚光感与高频空气细节，伴奏环绕外展",
        centerGain = 1.18f,
        frontGain = 0.96f,
        surroundGain = 0.88f,
        lfeBoost = 0.20f,
        airGain = 1.25f,
        decayFactor = 0.88f,
    ),
    CONCERT_LIVE(
        value = "concert_live",
        label = "现场全景",
        subtitle = "拉大前后声场纵深与早期反射包络，营造音乐厅临场感",
        centerGain = 0.94f,
        frontGain = 1.08f,
        surroundGain = 1.24f,
        lfeBoost = 0.32f,
        airGain = 1.10f,
        decayFactor = 1.28f,
    ),
    CINEMA_BASS(
        value = "cinema_bass",
        label = "影院低音 5.1",
        subtitle = "强化 .1 超低音声道下潜与宽银幕环绕动态",
        centerGain = 0.98f,
        frontGain = 1.04f,
        surroundGain = 1.12f,
        lfeBoost = 0.62f,
        airGain = 0.95f,
        decayFactor = 1.10f,
    );

    companion object {
        fun fromValue(v: String?): SurroundPreset =
            entries.firstOrNull { it.value.equals(v?.trim(), ignoreCase = true) } ?: SURROUND_51
    }
}

data class LyricOverride(
    val targetSong: Song,
    val updatedAtMs: Long = PlatformTime.currentTimeMillis(),
)

data class AppSettings(
    val defaultQuality: AudioQuality = AudioQuality.AUTO,
    val preferLocalDownloadedPlayback: Boolean = true,
    val separateNetworkQuality: Boolean = false,
    val wifiPlayQuality: AudioQuality = AudioQuality.AUTO,
    val cellularPlayQuality: AudioQuality = AudioQuality.STANDARD,
    val wifiOnlyDownload: Boolean = false,
    val audioCacheMaxMb: Int = 256,
    val filenameTemplate: String = "{artist} - {name}",
    val exportLyricsLrc: Boolean = true,
    val embedMetadata: Boolean = true,
    val skipExistingFiles: Boolean = true,
    val allowPreviewDownload: Boolean = false,
    val downloadDirMode: DownloadDirMode = DownloadDirMode.MUSIC,
    val autoSwitchSource: Boolean = true,
    val filterVersionKeywords: Boolean = false,
    val versionFilterKeywords: String = "Live, Remix, Demo, DJ, 伴奏",
    val filterShortTracks: Boolean = false,
    val maxConcurrentDownloads: Int = 3,
    val lyricFontSizeSp: Int = 18,
    val lyricSecondaryMode: LyricSecondaryMode = LyricSecondaryMode.TRANSLATION,
    val desktopLyricsEnabled: Boolean = false,
    val desktopLyricsLocked: Boolean = false,
    val desktopLyricsCloseOnNextTap: Boolean = false,
    val desktopLyricsFontSizeSp: Int = 20,
    val desktopLyricsColor: Long = 0xFFEF4444L,
    val desktopLyricsShowTranslation: Boolean = true,
    val desktopLyricsSecondaryMode: LyricSecondaryMode = LyricSecondaryMode.TRANSLATION,
    val desktopLyricsYOffset: Int = 180,
    val eqEnabled: Boolean = false,
    val eqPreset: EqPreset = EqPreset.FLAT,
    val eqBandLevelsMb: List<Int> = EqPreset.FLAT.bandLevelsMb,
    val bassBoostStrength: Int = 0,
    val surroundEnabled: Boolean = false,
    val surroundPreset: SurroundPreset = SurroundPreset.SURROUND_51,
    val surroundStrength: Int = DEFAULT_SURROUND_STRENGTH,
    val volumeLevelingEnabled: Boolean = false,
    val smoothFadeEnabled: Boolean = true,
    val autoPlayOnLaunch: Boolean = true,
    val crossfadeDurationSec: Int = 0,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val appIconPreset: AppIconPreset = AppIconPreset.WAVE,
    val splashCoverMode: SplashCoverMode = SplashCoverMode.WAVE,
    val customSplashPath: String = "",
    val customAppName: String = "",
    val webDav: WebDavConfig = WebDavConfig(),
    val sodaSignerUrl: String = "",
    val sodaSignerToken: String = "",
    val selectedSearchSources: Set<String> = MusicSource.defaultSearchSources.map { it.id }.toSet(),
    val autoCheckUpdates: Boolean = true,
    val ignoredUpdateVersion: String = "",
) {
    val effectiveAppName: String
        get() = customAppName.trim().ifBlank { DEFAULT_APP_NAME }

    val desktopLyricsCardStep: DesktopLyricsCardStep
        get() = when {
            !desktopLyricsEnabled -> DesktopLyricsCardStep.HIDDEN
            desktopLyricsLocked -> DesktopLyricsCardStep.LOCKED
            desktopLyricsCloseOnNextTap -> DesktopLyricsCardStep.UNLOCKED
            else -> DesktopLyricsCardStep.SHOWN
        }

    val normalizedEqBands: List<Int>
        get() = List(5) { idx -> (eqBandLevelsMb.getOrNull(idx) ?: 0).coerceIn(-1200, 1200) }

    val normalizedSurroundStrength: Int
        get() = surroundStrength.coerceIn(0, 100)

    companion object {
        const val DEFAULT_APP_NAME = "Go Music"
        const val DEFAULT_SURROUND_STRENGTH = 70
        val CACHE_LIMIT_OPTIONS_MB: List<Int> = listOf(256, 512, 1024, 2048)
        val CROSSFADE_OPTIONS_SEC: List<Int> = listOf(0, 2, 4, 6, 8)
    }
}
