package com.gomusicdl.shared.auth

import com.gomusicdl.shared.model.MusicSource

enum class WebNavigationAction {
    LOAD_IN_WEBVIEW,
    LAUNCH_EXTERNAL_AUTH,
    BLOCK_HIJACK,
}

data class WebLoginSpec(
    val source: MusicSource,
    val loginUrl: String,
    val alternateUrl: String = "",
    val alternateLabel: String = "",
    val alternateDesktopUa: Boolean? = null,
    val preferDesktopUa: Boolean = false,
    val cookieUrls: List<String>,
    val loginHint: String,
    val authKeyDescription: String,
    val isAuthenticated: (Map<String, String>) -> Boolean,
    val normalizeCapturedCookies: (Map<String, String>) -> Map<String, String> = { it },
)

data class CapturedCookieResult(
    val cookieMap: Map<String, String>,
    val cookieHeader: String,
    val isAuthenticated: Boolean,
)

/**
 * Per-platform mobile WebView / WKWebView login definitions, URL hijack filtering, cookie merging,
 * and strict authentication detection (avoiding false positives on guest/visitor cookies).
 */
object WebLoginCatalog {

    const val MOBILE_CHROME_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    const val MOBILE_SAFARI_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"

    const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val QQ_MOBILE_OAUTH_URL =
        "https://graph.qq.com/oauth2.0/show?which=Login&display=mobile&response_type=code&client_id=100497308" +
            "&redirect_uri=https%3A%2F%2Fy.qq.com%2Fportal%2Fwx_redirect.html%3Flogin_type%3D1%26surl%3Dhttps%253A%252F%252Fy.qq.com%252F" +
            "&state=state&scope=get_user_info%2Cget_app_friends"

    private const val MIGU_PASSPORT_LOGIN_URL =
        "https://passport.migu.cn/login?sourceid=220001&apptype=0&forceAuthn=false&isPassive=false" +
            "&authType=MiguPassport&passwordControl=0&display=web&referer=https://music.migu.cn/v3"

    private val allowedExternalAuthSchemes = setOf(
        "wtloginmqq",
        "mqqapi",
        "mqq",
        "mqqwpa",
        "mqqopensdkapi",
        "timapi",
        "weixin",
        "wechat",
    )

    private val allowedExternalAuthPackages = setOf(
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.tencent.mm",
    )

    private val blockedDownloadHosts = setOf(
        "a.app.qq.com",
        "sj.qq.com",
        "itunes.apple.com",
        "apps.apple.com",
        "app.mi.com",
        "appgallery.huawei.com",
    )

    fun specFor(source: MusicSource): WebLoginSpec = when (source) {
        MusicSource.NETEASE -> WebLoginSpec(
            source = source,
            loginUrl = "https://music.163.com/m/login",
            alternateUrl = "https://music.163.com/#/login",
            alternateLabel = "电脑登录页",
            alternateDesktopUa = true,
            preferDesktopUa = false,
            cookieUrls = listOf(
                "https://music.163.com",
                "https://m.music.163.com",
                "https://interface.music.163.com",
            ),
            loginHint = "支持手机号验证码 / 密码登录；登录成功后自动提取并关闭",
            authKeyDescription = "MUSIC_U",
            isAuthenticated = { map ->
                val musicU = map["MUSIC_U"].orEmpty().trim()
                musicU.length >= 16 && !musicU.equals("null", ignoreCase = true)
            },
            normalizeCapturedCookies = { map ->
                LinkedHashMap(map).apply {
                    if (this["os"].isNullOrBlank()) put("os", "pc")
                    if (this["appver"].isNullOrBlank()) put("appver", "8.9.70")
                }
            },
        )

        MusicSource.QQ -> WebLoginSpec(
            source = source,
            loginUrl = QQ_MOBILE_OAUTH_URL,
            alternateUrl = "https://y.qq.com/",
            alternateLabel = "微信 / 官网登录",
            alternateDesktopUa = true,
            preferDesktopUa = false,
            cookieUrls = listOf(
                "https://y.qq.com",
                "https://u.y.qq.com",
                "https://c.y.qq.com",
                "https://i.y.qq.com",
                "https://i2.y.qq.com",
                "https://qq.com",
            ),
            loginHint = "支持一键拉起手机 QQ 授权或账密登录，如需微信登录可点右侧切换",
            authKeyDescription = "qm_keyst / qqmusic_key + uin",
            isAuthenticated = { map ->
                val key = firstNonBlank(map, "qm_keyst", "qqmusic_key", "musickey")
                val uin = extractValidQqUin(map)
                key.length >= 12 && uin.isNotEmpty()
            },
            normalizeCapturedCookies = { map ->
                LinkedHashMap(map).apply {
                    val key = firstNonBlank(this, "qm_keyst", "qqmusic_key", "musickey")
                    if (key.isNotEmpty()) {
                        if (this["qm_keyst"].isNullOrBlank()) put("qm_keyst", key)
                        if (this["qqmusic_key"].isNullOrBlank()) put("qqmusic_key", key)
                        if (this["musickey"].isNullOrBlank()) put("musickey", key)
                    }
                    val uin = extractValidQqUin(this)
                    if (uin.isNotEmpty() && cleanQqUin(this["uin"]).isEmpty()) {
                        put("uin", uin)
                    }
                }
            },
        )

        MusicSource.BILIBILI -> WebLoginSpec(
            source = source,
            loginUrl = "https://passport.bilibili.com/h5-app/passport/login",
            alternateUrl = "https://passport.bilibili.com/login",
            alternateLabel = "电脑登录页",
            alternateDesktopUa = true,
            preferDesktopUa = false,
            cookieUrls = listOf(
                "https://bilibili.com",
                "https://www.bilibili.com",
                "https://api.bilibili.com",
                "https://m.bilibili.com",
                "https://passport.bilibili.com",
            ),
            loginHint = "支持手机号验证码 / 密码登录；完成后自动提取 SESSDATA 并关闭",
            authKeyDescription = "SESSDATA",
            isAuthenticated = { map ->
                val sess = map["SESSDATA"].orEmpty().trim()
                sess.length >= 10 && !sess.equals("your_sessdata", ignoreCase = true)
            },
        )

        MusicSource.KUGOU -> WebLoginSpec(
            source = source,
            loginUrl = "https://www.kugou.com/",
            alternateUrl = "https://m.kugou.com/",
            alternateLabel = "手机版首页",
            alternateDesktopUa = false,
            preferDesktopUa = true,
            cookieUrls = listOf(
                "https://www.kugou.com",
                "https://m.kugou.com",
                "https://user.kugou.com",
                "https://login.user.kugou.com",
                "https://kugou.com",
            ),
            loginHint = "点击页面右上角「登录」完成后自动提取；也可在设置菜单使用扫码登录",
            authKeyDescription = "KuGoo / token + userid",
            isAuthenticated = { map ->
                val hasDirect = !map["token"].isNullOrBlank() && isValidPositiveId(map["userid"])
                val hasWebT = map["t"].orEmpty().trim().length >= 16
                val sub = parseKugouComposite(map["KuGoo"])
                val hasComposite = isValidPositiveId(sub["KugooID"]) && !sub["t"].isNullOrBlank()
                hasDirect || hasWebT || hasComposite
            },
            normalizeCapturedCookies = { map ->
                LinkedHashMap(map).apply {
                    val sub = parseKugouComposite(this["KuGoo"])
                    val kugooId = sub["KugooID"]
                    val kugooToken = sub["t"]
                    if (!isValidPositiveId(this["userid"]) && isValidPositiveId(kugooId)) {
                        put("userid", kugooId!!.trim())
                    }
                    if (this["token"].isNullOrBlank() && !kugooToken.isNullOrBlank()) {
                        put("token", kugooToken.trim())
                    }
                    val kgMid = this["kg_mid"]?.trim().orEmpty()
                    if (this["KUGOU_API_MID"].isNullOrBlank() && kgMid.isNotEmpty()) {
                        put("KUGOU_API_MID", kgMid)
                    }
                }
            },
        )

        MusicSource.KUWO -> WebLoginSpec(
            source = source,
            loginUrl = "https://www.kuwo.cn/",
            preferDesktopUa = true,
            cookieUrls = listOf(
                "https://www.kuwo.cn",
                "https://m.kuwo.cn",
                "https://kuwo.cn",
            ),
            loginHint = "点击页面右上角「登录」完成后自动提取登录态",
            authKeyDescription = "userid + websid/token",
            isAuthenticated = { map ->
                isValidPositiveId(map["userid"]) &&
                    firstNonBlank(map, "websid", "token", "t3").isNotEmpty()
            },
        )

        MusicSource.MIGU -> WebLoginSpec(
            source = source,
            loginUrl = MIGU_PASSPORT_LOGIN_URL,
            alternateUrl = "https://music.migu.cn/v3",
            alternateLabel = "咪咕主页",
            alternateDesktopUa = true,
            preferDesktopUa = false,
            cookieUrls = listOf(
                "https://music.migu.cn",
                "https://m.music.migu.cn",
                "https://passport.migu.cn",
                "https://migu.cn",
            ),
            loginHint = "支持手机号验证码 / 密码登录，登录跳转后自动提取",
            authKeyDescription = "migu_music_status / migu_music_id",
            isAuthenticated = { map ->
                map["migu_music_status"].equals("true", ignoreCase = true) ||
                    firstNonBlank(map, "migu_music_id", "migu_music_sid", "migu_music_passid").isNotEmpty()
            },
        )

        MusicSource.SODA -> WebLoginSpec(
            source = source,
            loginUrl = "https://music.douyin.com/qishui/",
            alternateUrl = "https://www.qishui.com/",
            alternateLabel = "汽水官网",
            preferDesktopUa = true,
            cookieUrls = listOf(
                "https://music.douyin.com",
                "https://www.qishui.com",
                "https://api.qishui.com",
                "https://qishui.com",
            ),
            loginHint = "点击页面「登录」使用抖音账号登录后自动提取",
            authKeyDescription = "sessionid / sid_tt",
            isAuthenticated = { map ->
                firstNonBlank(map, "sessionid", "sessionid_ss", "sid_tt").length >= 12
            },
        )

        MusicSource.FIVESING -> WebLoginSpec(
            source = source,
            loginUrl = "https://5sing.kugou.com/index.html",
            preferDesktopUa = true,
            cookieUrls = listOf(
                "https://5sing.kugou.com",
                "https://service.5sing.kugou.com",
                "https://kugou.com",
            ),
            loginHint = "点击页面顶部「登录」完成后自动提取",
            authKeyDescription = "5sing_auth / KuGoo",
            isAuthenticated = { map ->
                val sub = parseKugouComposite(map["KuGoo"])
                firstNonBlank(map, "5sing_auth", "5sing_user_info").isNotEmpty() ||
                    (isValidPositiveId(sub["KugooID"]) && !sub["t"].isNullOrBlank())
            },
        )

        MusicSource.QIANQIAN -> WebLoginSpec(
            source = source,
            loginUrl = "https://music.91q.com/",
            preferDesktopUa = true,
            cookieUrls = listOf(
                "https://music.91q.com",
                "https://api-qianqian.taihe.com",
                "https://91q.com",
            ),
            loginHint = "点击页面「登录」完成后自动提取；若未自动关闭可点右下角「完成提取」",
            authKeyDescription = "taihe_token / token",
            isAuthenticated = { map ->
                firstNonBlank(map, "taihe_token", "token", "access_token", "passport_id").length >= 10
            },
        )

        MusicSource.JAMENDO -> WebLoginSpec(
            source = source,
            loginUrl = "https://www.jamendo.com/start",
            preferDesktopUa = false,
            cookieUrls = listOf(
                "https://www.jamendo.com",
                "https://jamendo.com",
            ),
            loginHint = "Jamendo 免登录即可听，如需绑定个人账号请在此登录后点击「完成提取」",
            authKeyDescription = "jamendo_auth / member_id",
            isAuthenticated = { map ->
                firstNonBlank(map, "jamendo_auth", "member_id", "oauth_token").isNotEmpty()
            },
        )

        MusicSource.JOOX -> WebLoginSpec(
            source = source,
            loginUrl = "https://www.joox.com/",
            preferDesktopUa = false,
            cookieUrls = listOf(
                "https://www.joox.com",
                "https://api.joox.com",
                "https://cache.api.joox.com",
                "https://joox.com",
            ),
            loginHint = "登录后将自动提取 wmid 与 session_key",
            authKeyDescription = "wmid + session_key",
            isAuthenticated = { map ->
                !map["wmid"].isNullOrBlank() && map["session_key"].orEmpty().trim().length >= 12
            },
        )

        MusicSource.APPLE -> WebLoginSpec(
            source = source,
            loginUrl = "https://music.apple.com/",
            preferDesktopUa = false,
            cookieUrls = listOf(
                "https://music.apple.com",
                "https://amp-api.music.apple.com",
                "https://apple.com",
            ),
            loginHint = "登录 Apple 账号后自动提取 media-user-token",
            authKeyDescription = "media-user-token",
            isAuthenticated = { map ->
                map["media-user-token"].orEmpty().trim().length >= 16
            },
        )

        MusicSource.PODCAST -> WebLoginSpec(
            source = source,
            loginUrl = "https://podcasts.apple.com/",
            preferDesktopUa = false,
            cookieUrls = listOf("https://podcasts.apple.com"),
            loginHint = "英文播客源完全免登录使用，可在「发现 → 英文播客 → 我的订阅」直接粘贴 RSS 订阅地址",
            authKeyDescription = "无需登录",
            isAuthenticated = { false },
        )

        MusicSource.LOCAL -> WebLoginSpec(
            source = source,
            loginUrl = "",
            cookieUrls = emptyList(),
            loginHint = "",
            authKeyDescription = "",
            isAuthenticated = { false },
        )
    }

    /**
     * Classifies a navigation URL inside the login WebView / WKWebView:
     * - Normal web URLs stay inside the WebView (unless known app-store download redirects).
     * - Known OAuth schemes (QQ / WeChat / TIM) are allowed to launch the external app.
     * - Music-app hijack schemes (orpheus://, qqmusic://, bilibili://, etc.) are blocked cleanly.
     */
    fun classifyUrl(rawUrl: String?): WebNavigationAction {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return WebNavigationAction.BLOCK_HIJACK
        val lower = url.lowercase()
        val colonIdx = lower.indexOf(':')
        if (colonIdx <= 0) return WebNavigationAction.LOAD_IN_WEBVIEW
        val scheme = lower.substring(0, colonIdx)

        return when (scheme) {
            "http", "https" -> {
                if (isAppDownloadHijackUrl(lower)) {
                    WebNavigationAction.BLOCK_HIJACK
                } else {
                    WebNavigationAction.LOAD_IN_WEBVIEW
                }
            }
            "about", "javascript", "data", "blob" -> WebNavigationAction.LOAD_IN_WEBVIEW
            in allowedExternalAuthSchemes -> WebNavigationAction.LAUNCH_EXTERNAL_AUTH
            "intent" -> classifyIntentUri(lower)
            else -> WebNavigationAction.BLOCK_HIJACK
        }
    }

    fun isAppDownloadHijackUrl(rawUrl: String): Boolean {
        val lower = rawUrl.trim().lowercase()
        val noScheme = lower.substringAfter("://", "")
        val host = noScheme.substringBefore('/').substringBefore('?').substringBefore(':')
        if (host in blockedDownloadHosts) return true
        val path = "/" + noScheme.substringAfter('/', "").substringBefore('?').substringBefore('#')
        if (path.endsWith(".apk")) return true
        return false
    }

    private fun classifyIntentUri(lowerIntentUrl: String): WebNavigationAction {
        val fragment = lowerIntentUrl.substringAfter("#intent;", "")
        if (fragment.isEmpty()) return WebNavigationAction.BLOCK_HIJACK
        val parts = fragment.substringBefore(";end").split(';')
        var targetScheme = ""
        var targetPackage = ""
        for (p in parts) {
            when {
                p.startsWith("scheme=") -> targetScheme = p.removePrefix("scheme=").trim()
                p.startsWith("package=") -> targetPackage = p.removePrefix("package=").trim()
            }
        }
        return if (targetScheme in allowedExternalAuthSchemes || targetPackage in allowedExternalAuthPackages) {
            WebNavigationAction.LAUNCH_EXTERNAL_AUTH
        } else {
            WebNavigationAction.BLOCK_HIJACK
        }
    }

    fun parseRawCookieHeader(rawHeader: String?): Map<String, String> {
        val text = rawHeader?.trim().orEmpty()
        if (text.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        text.split(';').forEach { segment ->
            val trimmed = segment.trim()
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx > 0) {
                val key = trimmed.substring(0, eqIdx).trim()
                val value = trimmed.substring(eqIdx + 1).trim()
                if (key.isNotEmpty()) {
                    if (value.isNotEmpty() || !out.containsKey(key)) {
                        out[key] = value
                    }
                }
            }
        }
        return out
    }

    fun formatCookieHeader(cookies: Map<String, String>): String =
        cookies.entries
            .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
            .joinToString("; ") { (k, v) -> "$k=$v" }

    fun evaluateCookies(source: MusicSource, rawCookieHeaders: List<String?>): CapturedCookieResult {
        val spec = specFor(source)
        val merged = LinkedHashMap<String, String>()
        rawCookieHeaders.forEach { raw ->
            parseRawCookieHeader(raw).forEach { (k, v) ->
                if (v.isNotEmpty() || merged[k].isNullOrBlank()) {
                    merged[k] = v
                }
            }
        }
        val normalized = spec.normalizeCapturedCookies(merged)
        val authenticated = spec.isAuthenticated(normalized)
        return CapturedCookieResult(
            cookieMap = normalized,
            cookieHeader = formatCookieHeader(normalized),
            isAuthenticated = authenticated,
        )
    }

    internal fun parseKugouComposite(raw: String?): Map<String, String> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        value.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = pair.substring(0, idx).trim()
                val v = pair.substring(idx + 1).trim()
                if (k.isNotEmpty()) out[k] = v
            }
        }
        return out
    }

    private fun firstNonBlank(map: Map<String, String>, vararg keys: String): String {
        for (k in keys) {
            val v = map[k]?.trim().orEmpty()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true) && !v.equals("undefined", ignoreCase = true)) {
                return v
            }
        }
        return ""
    }

    private fun cleanQqUin(raw: String?): String {
        val trimmed = raw?.trim().orEmpty().trimStart('o', 'O', '0')
        return if (trimmed.length >= 5 && trimmed.all { it.isDigit() }) trimmed else ""
    }

    private fun extractValidQqUin(map: Map<String, String>): String {
        val candidates = listOf(map["uin"], map["musicid"], map["o_cookie"], map["wxuin"], map["ptui_loginuin"])
        for (c in candidates) {
            val v = c?.trim().orEmpty()
            if (v.isEmpty() || v == "0") continue
            val numeric = cleanQqUin(v)
            if (numeric.isNotEmpty()) return numeric
            // WeChat openid/wxuin style non-zero identifier
            if (v.length >= 6 && !v.equals("null", ignoreCase = true)) return v
        }
        return ""
    }

    private fun isValidPositiveId(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "0") return false
        return trimmed.toLongOrNull()?.let { it > 0L } ?: (trimmed.length >= 4)
    }
}
