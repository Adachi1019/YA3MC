package org.yaqmc.android.qq

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QqQrLoginProtocolTest {

    @Test
    fun hash33MatchesPtloginFormula() {
        assertEquals(0, QqQrLoginClient.hash33("", 0))
        assertEquals(5381, QqQrLoginClient.hash33("", 5381))
        // Matches qm-api-rs: h = ((h << 5) + h + ord) & 0x7fffffff
        val sample = "abc123XYZ_-"
        var expected = 0L
        for (ch in sample) {
            expected = ((expected shl 5) + expected + ch.code.toLong()) and 0x7FFFFFFFL
        }
        assertEquals(expected.toInt(), QqQrLoginClient.hash33(sample, 0))

        var expectedGtk = 5381L
        for (ch in sample) {
            expectedGtk = ((expectedGtk shl 5) + expectedGtk + ch.code.toLong()) and 0x7FFFFFFFL
        }
        assertEquals(expectedGtk.toInt(), QqQrLoginClient.hash33(sample, 5381))
    }

    @Test
    fun parsePtuiArgumentsHandlesSemicolonAndMissingSemicolon() {
        val withSemi = "ptuiCB('66','0','','0','二维码未失效。', '');"
        assertEquals(listOf("66", "0", "", "0", "二维码未失效。", ""), QqQrLoginClient.parsePtuiArguments(withSemi))

        val withoutSemi = "ptuiCB('67','0','','0','二维码认证中。', '')"
        assertEquals(listOf("67", "0", "", "0", "二维码认证中。", ""), QqQrLoginClient.parsePtuiArguments(withoutSemi))

        val confirmed = "ptuiCB('0','0','https://ssl.ptlogin2.graph.qq.com/check_sig?pttype=1&uin=123456','0','登录成功！', 'Nick')"
        val parsed = QqQrLoginClient.parsePtuiArguments(confirmed)
        assertEquals("0", parsed[0])
        assertEquals("https://ssl.ptlogin2.graph.qq.com/check_sig?pttype=1&uin=123456", parsed[2])
        assertEquals("Nick", parsed[5])
    }

    @Test
    fun extractCheckSigUrlSupportsAlternateHostAndFallback() {
        val args = listOf("0", "0", "https://ptlogin2.qq.com/check_sig?uin=999", "0", "登录成功", "")
        assertEquals(
            "https://ptlogin2.qq.com/check_sig?uin=999",
            QqQrLoginClient.extractCheckSigUrl(args, ""),
        )

        val bareBody = "ok https://ssl.ptlogin2.qq.com/check_sig?uin=888&ptlang=2052'"
        assertEquals(
            "https://ssl.ptlogin2.qq.com/check_sig?uin=888&ptlang=2052",
            QqQrLoginClient.extractCheckSigUrl(emptyList(), bareBody),
        )
    }

    @Test
    fun extractCodeFromLocationAndBody() {
        assertEquals(
            "ABCDEF123",
            QqQrLoginClient.extractCode("https://y.qq.com/portal/wx_redirect.html?login_type=1&code=ABCDEF123&state=s"),
        )
        assertEquals(
            "XYZ+99",
            QqQrLoginClient.extractCode("https://y.qq.com/portal/wx_redirect.html?code=XYZ%2B99"),
        )
        assertNull(QqQrLoginClient.extractCode("https://graph.qq.com/oauth2.0/login_jump"))
        assertEquals(
            "BODYCODE42",
            QqQrLoginClient.extractCodeFromBody("<script>location.href='https://y.qq.com/portal/wx_redirect.html?code=BODYCODE42&state=st';</script>"),
        )
    }

    @Test
    fun stateExtractionAndCallbackContractRoundTrip() {
        val state = "0123456789abcdef0123456789abcdef"
        val matcher = "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=https%3A%2F%2Fy.qq.com%2F&state=$state"
        assertEquals(state, QqQrLoginClient.extractExpectedState(matcher))

        val callback = QqQrLoginClient.buildCallbackUrl(state, "TEST_CODE_1")
        val uri = URI(callback)
        assertEquals("https", uri.scheme)
        assertEquals("y.qq.com", uri.host)
        assertEquals("/portal/wx_redirect.html", uri.path)
        val params = uri.rawQuery.split('&').associate {
            val (k, v) = it.split('=', limit = 2)
            URLDecoder.decode(k, StandardCharsets.UTF_8.name()) to URLDecoder.decode(v, StandardCharsets.UTF_8.name())
        }
        assertEquals("1", params["login_type"])
        assertEquals("https://y.qq.com/", params["surl"])
        assertEquals(state, params["state"])
        assertEquals("TEST_CODE_1", params["code"])
    }

    @Test
    fun trustedQqHostGuardAllowsOfficialTencentDomainsOnly() {
        org.junit.Assert.assertTrue(QqQrLoginClient.isTrustedQqHost("https://ssl.ptlogin2.qq.com/check_sig?uin=1"))
        org.junit.Assert.assertTrue(QqQrLoginClient.isTrustedQqHost("https://graph.qq.com/oauth2.0/authorize"))
        org.junit.Assert.assertTrue(QqQrLoginClient.isTrustedQqHost("https://y.qq.com/portal/wx_redirect.html"))
        org.junit.Assert.assertTrue(QqQrLoginClient.isTrustedQqHost("https://qq.com/"))

        org.junit.Assert.assertFalse(QqQrLoginClient.isTrustedQqHost("http://ssl.ptlogin2.qq.com/check_sig"))
        org.junit.Assert.assertFalse(QqQrLoginClient.isTrustedQqHost("https://qq.com.evil.example/check_sig"))
        org.junit.Assert.assertFalse(QqQrLoginClient.isTrustedQqHost("https://evil.example/ptlogin2.qq.com"))
        org.junit.Assert.assertFalse(QqQrLoginClient.isTrustedQqHost("https://user@graph.qq.com/oauth2.0/authorize"))
    }
}
