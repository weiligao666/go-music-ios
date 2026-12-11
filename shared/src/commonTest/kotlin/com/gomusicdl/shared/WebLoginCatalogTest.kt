package com.gomusicdl.shared

import com.gomusicdl.shared.auth.WebLoginCatalog
import com.gomusicdl.shared.auth.WebNavigationAction
import com.gomusicdl.shared.model.MusicSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebLoginCatalogTest {

    @Test
    fun everyOnlineSourceHasValidWebLoginSpec() {
        MusicSource.onlineSources.forEach { src ->
            val spec = WebLoginCatalog.specFor(src)
            assertTrue(spec.loginUrl.startsWith("https://"), "${src.id} loginUrl must be https")
            assertTrue(spec.cookieUrls.isNotEmpty(), "${src.id} cookieUrls must not be empty")
            assertTrue(spec.loginHint.isNotBlank(), "${src.id} loginHint must not be blank")
        }
    }

    @Test
    fun visitorCookiesDoNotTriggerFalsePositiveLogin() {
        assertFalse(
            WebLoginCatalog.evaluateCookies(
                MusicSource.NETEASE,
                listOf("NMTID=00Ovisitor; _ntes_nuid=abcdef123456"),
            ).isAuthenticated,
        )
        assertFalse(
            WebLoginCatalog.evaluateCookies(
                MusicSource.QQ,
                listOf("pgv_pvid=123456; uin=0; ts_uid=999999"),
            ).isAuthenticated,
        )
        assertFalse(
            WebLoginCatalog.evaluateCookies(
                MusicSource.BILIBILI,
                listOf("buvid3=2E109C72; SESSDATA=your_sessdata"),
            ).isAuthenticated,
        )
        assertFalse(
            WebLoginCatalog.evaluateCookies(
                MusicSource.KUGOU,
                listOf("kg_mid=deadbeef1234; userid=0"),
            ).isAuthenticated,
        )
        assertFalse(
            WebLoginCatalog.evaluateCookies(
                MusicSource.KUWO,
                listOf("kw_token=secret_token; Hm_Iuvt_cdb=abc"),
            ).isAuthenticated,
        )
        assertFalse(
            WebLoginCatalog.evaluateCookies(
                MusicSource.MIGU,
                listOf("migu_music_status=false; JSESSIONID=guest"),
            ).isAuthenticated,
        )
        assertFalse(
            WebLoginCatalog.evaluateCookies(
                MusicSource.SODA,
                listOf("ttwid=guest_token_1234567890"),
            ).isAuthenticated,
        )
    }

    @Test
    fun neteaseAuthDetectionAndNormalization() {
        val result = WebLoginCatalog.evaluateCookies(
            MusicSource.NETEASE,
            listOf(
                "NMTID=abc",
                "MUSIC_U=0123456789abcdef0123456789abcdef; __csrf=xyz987",
            ),
        )
        assertTrue(result.isAuthenticated)
        assertEquals("pc", result.cookieMap["os"])
        assertEquals("8.9.70", result.cookieMap["appver"])
        assertTrue(result.cookieHeader.contains("MUSIC_U=0123456789abcdef0123456789abcdef"))
        assertTrue(result.cookieHeader.contains("os=pc"))
    }

    @Test
    fun qqAuthDetectionMirrorsKeysAndExtractsUin() {
        val qqResult = WebLoginCatalog.evaluateCookies(
            MusicSource.QQ,
            listOf(
                "o_cookie=o0123456789; p_skey=abc",
                "qm_keyst=Q_H_L_63k3nABCDEF1234567890",
            ),
        )
        assertTrue(qqResult.isAuthenticated)
        assertEquals("123456789", qqResult.cookieMap["uin"])
        assertEquals("Q_H_L_63k3nABCDEF1234567890", qqResult.cookieMap["qqmusic_key"])
        assertEquals("Q_H_L_63k3nABCDEF1234567890", qqResult.cookieMap["musickey"])

        val wxResult = WebLoginCatalog.evaluateCookies(
            MusicSource.QQ,
            listOf("wxuin=1152921504606846976; qqmusic_key=W_X_63k3nABCDEF1234567890"),
        )
        assertTrue(wxResult.isAuthenticated)
        assertEquals("W_X_63k3nABCDEF1234567890", wxResult.cookieMap["qm_keyst"])
    }

    @Test
    fun bilibiliAndKugouCookieMergingAndNormalization() {
        val bili = WebLoginCatalog.evaluateCookies(
            MusicSource.BILIBILI,
            listOf(
                "buvid3=AAA111",
                "SESSDATA=valid_sessdata_token_987654; bili_jct=csrf123; DedeUserID=424242",
            ),
        )
        assertTrue(bili.isAuthenticated)
        assertEquals("valid_sessdata_token_987654", bili.cookieMap["SESSDATA"])
        assertEquals("424242", bili.cookieMap["DedeUserID"])

        val kugou = WebLoginCatalog.evaluateCookies(
            MusicSource.KUGOU,
            listOf(
                "kg_mid=11223344556677889900aabbccddeeff",
                "KuGoo=KugooID=888999&NickName=Demo&t=tok_abcdef1234567890&a_id=1014",
            ),
        )
        assertTrue(kugou.isAuthenticated)
        assertEquals("888999", kugou.cookieMap["userid"])
        assertEquals("tok_abcdef1234567890", kugou.cookieMap["token"])
        assertEquals("11223344556677889900aabbccddeeff", kugou.cookieMap["KUGOU_API_MID"])
        assertTrue(kugou.cookieHeader.contains("KuGoo=KugooID=888999"))
    }

    @Test
    fun otherPlatformsDetectRealAuthCookies() {
        assertTrue(WebLoginCatalog.evaluateCookies(MusicSource.KUWO, listOf("userid=556677; websid=sid_999888777")).isAuthenticated)
        assertTrue(WebLoginCatalog.evaluateCookies(MusicSource.MIGU, listOf("migu_music_status=true; migu_music_id=100200300")).isAuthenticated)
        assertTrue(WebLoginCatalog.evaluateCookies(MusicSource.SODA, listOf("sessionid=soda_session_token_abcdef123456")).isAuthenticated)
        assertTrue(WebLoginCatalog.evaluateCookies(MusicSource.FIVESING, listOf("5sing_auth=auth_token_abc123")).isAuthenticated)
        assertTrue(WebLoginCatalog.evaluateCookies(MusicSource.QIANQIAN, listOf("taihe_token=qianqian_token_1234567890")).isAuthenticated)
        assertTrue(WebLoginCatalog.evaluateCookies(MusicSource.JOOX, listOf("wmid=987654321; session_key=joox_session_key_abcdef")).isAuthenticated)
        assertTrue(WebLoginCatalog.evaluateCookies(MusicSource.APPLE, listOf("media-user-token=apple_media_user_token_1234567890")).isAuthenticated)
    }

    @Test
    fun urlClassifierAllowsOAuthAndBlocksAppHijacks() {
        assertEquals(WebNavigationAction.LOAD_IN_WEBVIEW, WebLoginCatalog.classifyUrl("https://music.163.com/m/login"))
        assertEquals(WebNavigationAction.LOAD_IN_WEBVIEW, WebLoginCatalog.classifyUrl("https://graph.qq.com/oauth2.0/show"))
        assertEquals(WebNavigationAction.LOAD_IN_WEBVIEW, WebLoginCatalog.classifyUrl("about:blank"))

        assertEquals(WebNavigationAction.LAUNCH_EXTERNAL_AUTH, WebLoginCatalog.classifyUrl("wtloginmqq://ptlogin/qlogin"))
        assertEquals(WebNavigationAction.LAUNCH_EXTERNAL_AUTH, WebLoginCatalog.classifyUrl("mqqapi://forward/url"))
        assertEquals(WebNavigationAction.LAUNCH_EXTERNAL_AUTH, WebLoginCatalog.classifyUrl("weixin://dl/business/?t=abc"))
        assertEquals(
            WebNavigationAction.LAUNCH_EXTERNAL_AUTH,
            WebLoginCatalog.classifyUrl("intent://ptlogin#Intent;scheme=wtloginmqq;package=com.tencent.mobileqq;end"),
        )

        assertEquals(WebNavigationAction.BLOCK_HIJACK, WebLoginCatalog.classifyUrl("orpheus://song/123"))
        assertEquals(WebNavigationAction.BLOCK_HIJACK, WebLoginCatalog.classifyUrl("qqmusic://qq.com/ui/openUrl"))
        assertEquals(WebNavigationAction.BLOCK_HIJACK, WebLoginCatalog.classifyUrl("bilibili://login"))
        assertEquals(WebNavigationAction.BLOCK_HIJACK, WebLoginCatalog.classifyUrl("market://details?id=com.netease.cloudmusic"))
        assertEquals(
            WebNavigationAction.BLOCK_HIJACK,
            WebLoginCatalog.classifyUrl("intent://open#Intent;scheme=orpheus;package=com.netease.cloudmusic;end"),
        )
        assertEquals(WebNavigationAction.BLOCK_HIJACK, WebLoginCatalog.classifyUrl("https://a.app.qq.com/o/simple.jsp?pkgname=com.tencent.qqmusic"))
        assertEquals(WebNavigationAction.BLOCK_HIJACK, WebLoginCatalog.classifyUrl("https://dl.example.com/music-client.apk"))
    }
}
