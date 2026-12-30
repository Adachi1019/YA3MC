package org.yaqmc.android.qq

import android.util.Base64
import android.util.Log
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class QqQrChallenge(
    val qrsig: String,
    val ptqrtoken: Int,
    val imageDataUri: String,
    val expiresAtMs: Long,
)

internal sealed interface QqQrPollOutcome {
    data object WaitingForScan : QqQrPollOutcome
    data object WaitingForConfirmation : QqQrPollOutcome
    data object Expired : QqQrPollOutcome
    data object Rejected : QqQrPollOutcome
    data class Confirmed(val code: String, val checkSigUin: String) : QqQrPollOutcome
    data class ProtocolError(val stage: String, val detail: String) : QqQrPollOutcome
    data class NetworkError(val detail: String) : QqQrPollOutcome
}

/**
 * Pure-Kotlin QQ QR -> OAuth authorization-code client, ported from Folia-Android's
 * hardened `src/nativeBridge/api/qq-login-qr.js`.
 *
 * Unlike `qm-api-rs`'s strict desktop QR exchange, this client:
 * - Uses a standard desktop browser User-Agent
 * - Accepts any ptlogin2 `check_sig` host returned by Tencent
 * - Captures `Set-Cookie` on every manual 3xx hop (preventing lost `p_skey`)
 * - Sends `Origin: https://graph.qq.com` on `oauth2.0/authorize`
 * - Follows multi-hop authorize redirects and falls back to extracting `code=` from HTML/JS bodies
 * - Feeds the resulting authorization code straight into YAQMC Rust Core's native `provider_auth_oauth_complete`
 */
internal class QqQrLoginClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    suspend fun createChallenge(nowMs: Long = System.currentTimeMillis()): QqQrChallenge =
        withContext(Dispatchers.IO) {
            val url = buildString {
                append(PTQR_SHOW_URL)
                append("?appid=").append(QQ_PT_APPID)
                append("&e=2&l=M&s=3&d=72&v=4")
                append("&t=").append(Math.random())
                append("&daid=").append(QQ_PT_DAID)
                append("&pt_3rd_aid=").append(QQ_PT_AID)
                append("&u1=").append(encode(QQ_PT_U1))
            }
            val request = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", PTLOGIN_REFERER)
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("ptqrshow HTTP ${response.code}")
                }
                val bytes = response.body?.bytes() ?: throw IOException("ptqrshow empty body")
                if (bytes.isEmpty()) throw IOException("ptqrshow empty image")
                val cookies = linkedMapOf<String, String>()
                absorbSetCookies(cookies, response)
                val qrsig = cookies["qrsig"]?.takeIf(String::isNotBlank)
                    ?: throw IOException("ptqrshow missing qrsig")
                val mime = detectImageMime(response.header("Content-Type"), bytes)
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                Log.i(TAG, "stage=create ok status=${response.code} bytes=${bytes.size} setCookies=${cookies.size}")
                QqQrChallenge(
                    qrsig = qrsig,
                    ptqrtoken = hash33(qrsig, 0),
                    imageDataUri = "data:$mime;base64,$b64",
                    expiresAtMs = nowMs + QR_LIFETIME_MS,
                )
            }
        }

    suspend fun poll(
        challenge: QqQrChallenge,
        expectedState: String,
        nowMs: Long = System.currentTimeMillis(),
    ): QqQrPollOutcome = withContext(Dispatchers.IO) {
        val cookieMap = linkedMapOf("qrsig" to challenge.qrsig)
        val pollUrl = buildString {
            append(PTQR_LOGIN_URL)
            append("?u1=").append(encode(QQ_PT_U1))
            append("&ptqrtoken=").append(challenge.ptqrtoken)
            append("&ptredirect=0&h=1&t=1&g=1&from_ui=1&ptlang=2052")
            append("&action=0-0-").append(nowMs)
            append("&js_ver=23111510&js_type=1&login_sig=&pt_uistyle=40")
            append("&aid=").append(QQ_PT_APPID)
            append("&daid=").append(QQ_PT_DAID)
            append("&pt_3rd_aid=").append(QQ_PT_AID)
        }
        val body = try {
            val request = Request.Builder()
                .url(pollUrl)
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", PTLOGIN_REFERER)
                .header("Accept", "*/*")
                .header("Cookie", cookieHeader(cookieMap))
                .build()
            httpClient.newCall(request).execute().use { response ->
                absorbSetCookies(cookieMap, response)
                if (!response.isSuccessful) {
                    Log.w(TAG, "stage=poll http_error status=${response.code}")
                    return@withContext QqQrPollOutcome.ProtocolError("poll", "HTTP ${response.code}")
                }
                response.body?.string().orEmpty()
            }
        } catch (error: IOException) {
            Log.w(TAG, "stage=poll io_error msg=${error.javaClass.simpleName}")
            return@withContext QqQrPollOutcome.NetworkError(error.message.orEmpty())
        }

        val args = parsePtuiArguments(body)
        val code = args.firstOrNull().orEmpty()
        return@withContext when {
            code == "66" -> QqQrPollOutcome.WaitingForScan
            code == "67" -> QqQrPollOutcome.WaitingForConfirmation
            code == "65" -> QqQrPollOutcome.Expired
            code == "68" -> QqQrPollOutcome.Rejected
            code == "0" -> {
                val checkSigUrl = extractCheckSigUrl(args, body)
                if (checkSigUrl.isBlank()) {
                    Log.w(TAG, "stage=check_sig missing_url")
                    QqQrPollOutcome.ProtocolError("check_sig", "missing check_sig url")
                } else {
                    completeAuthorization(checkSigUrl, cookieMap, expectedState, nowMs)
                }
            }
            body.contains("登录成功") || body.contains("登陆成功") -> {
                val checkSigUrl = extractCheckSigUrl(args, body)
                if (checkSigUrl.isBlank()) {
                    Log.w(TAG, "stage=check_sig missing_url_text")
                    QqQrPollOutcome.ProtocolError("check_sig", "missing check_sig url")
                } else {
                    completeAuthorization(checkSigUrl, cookieMap, expectedState, nowMs)
                }
            }
            body.contains("二维码认证中") || body.contains("扫描成功") || body.contains("已扫描") ->
                QqQrPollOutcome.WaitingForConfirmation
            (body.contains("已失效") || body.contains("已过期")) && !body.contains("未失效") ->
                QqQrPollOutcome.Expired
            body.contains("未失效") || body.contains("等待扫码") ->
                QqQrPollOutcome.WaitingForScan
            else -> {
                Log.w(TAG, "stage=poll unexpected_code code=$code args=${args.size}")
                QqQrPollOutcome.ProtocolError("poll", "unexpected status $code")
            }
        }
    }

    private fun completeAuthorization(
        initialCheckSigUrl: String,
        cookieMap: MutableMap<String, String>,
        expectedState: String,
        nowMs: Long,
    ): QqQrPollOutcome {
        val checkSigUin = queryParam(initialCheckSigUrl, "uin").orEmpty().filter(Char::isDigit)
        var currentUrl = initialCheckSigUrl
        var referer = PTLOGIN_REFERER

        // Step 3: follow check_sig manually while capturing Set-Cookie on every redirect hop.
        try {
            var hop = 0
            while (hop < MAX_CHECK_SIG_HOPS) {
                if (!isTrustedQqHost(currentUrl)) {
                    Log.w(TAG, "stage=check_sig untrusted_host host=${safeHost(currentUrl)}")
                    return QqQrPollOutcome.ProtocolError("check_sig", "untrusted redirect host")
                }
                val host = safeHost(currentUrl)
                val req = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", BROWSER_UA)
                    .header("Referer", referer)
                    .header("Accept", HTML_ACCEPT)
                    .header("Cookie", cookieHeader(cookieMap))
                    .build()
                val nextLocation = httpClient.newCall(req).execute().use { response ->
                    val before = cookieMap.size
                    absorbSetCookies(cookieMap, response)
                    val location = response.header("Location").orEmpty()
                    Log.i(
                        TAG,
                        "stage=check_sig hop=$hop host=$host status=${response.code} " +
                            "hasLocation=${location.isNotBlank()} addedCookies=${cookieMap.size - before} " +
                            "hasPSkey=${!cookieMap["p_skey"].isNullOrBlank()}",
                    )
                    if (response.code in 300..399 && location.isNotBlank()) {
                        resolveUrl(currentUrl, location)
                    } else {
                        null
                    }
                } ?: break
                referer = currentUrl
                currentUrl = nextLocation
                hop++
            }
        } catch (error: IOException) {
            Log.w(TAG, "stage=check_sig io_error msg=${error.javaClass.simpleName}")
            return QqQrPollOutcome.NetworkError(error.message.orEmpty())
        }

        val pSkey = cookieMap["p_skey"].orEmpty()
        if (pSkey.isBlank()) {
            Log.w(TAG, "stage=check_sig missing_p_skey cookieCount=${cookieMap.size} keys=${cookieMap.keys.sorted()}")
            return QqQrPollOutcome.ProtocolError("check_sig", "missing p_skey")
        }
        val gtk = hash33(pSkey, 5381)

        // Step 4: POST graph.qq.com/oauth2.0/authorize with Origin header & manual redirect hops.
        val form = FormBody.Builder(StandardCharsets.UTF_8)
            .add("response_type", "code")
            .add("client_id", QQ_PT_AID)
            .add("redirect_uri", QQ_AUTHORIZE_REDIRECT)
            .add("scope", "get_user_info,get_app_friends")
            .add("state", expectedState)
            .add("switch", "")
            .add("from_ptlogin", "1")
            .add("src", "1")
            .add("update_auth", "1")
            .add("openapi", "1010_1030")
            .add("g_tk", gtk.toString())
            .add("auth_time", nowMs.toString())
            .add("ui", UUID.randomUUID().toString().uppercase())
            .build()

        var authLocation = ""
        var authBody = ""
        var authStatus = 0
        var authBaseUrl = OAUTH_AUTHORIZE_URL
        try {
            val authReq = Request.Builder()
                .url(OAUTH_AUTHORIZE_URL)
                .post(form)
                .header("User-Agent", BROWSER_UA)
                .header("Referer", OAUTH_AUTHORIZE_REFERER)
                .header("Origin", "https://graph.qq.com")
                .header("Accept", HTML_ACCEPT)
                .header("Cookie", cookieHeader(cookieMap))
                .build()
            httpClient.newCall(authReq).execute().use { response ->
                absorbSetCookies(cookieMap, response)
                authStatus = response.code
                authLocation = response.header("Location").orEmpty()
                authBody = if (authLocation.isBlank() || extractCode(authLocation) == null) {
                    response.body?.string().orEmpty()
                } else {
                    ""
                }
            }
            Log.i(
                TAG,
                "stage=authorize hop=0 status=$authStatus hasLocation=${authLocation.isNotBlank()} " +
                    "locationHost=${safeHost(resolveUrl(authBaseUrl, authLocation))} " +
                    "hasCode=${extractCode(authLocation) != null}",
            )

            var authCode = extractCode(authLocation) ?: extractCodeFromBody(authBody)
            var hop = 0
            while (authCode == null && authStatus in 300..399 && authLocation.isNotBlank() && hop < MAX_AUTHORIZE_HOPS) {
                hop++
                val nextUrl = resolveUrl(authBaseUrl, authLocation) ?: break
                if (!isTrustedQqHost(nextUrl)) {
                    Log.w(TAG, "stage=authorize untrusted_host host=${safeHost(nextUrl)}")
                    return QqQrPollOutcome.ProtocolError("authorize", "untrusted redirect host")
                }
                val hopReq = Request.Builder()
                    .url(nextUrl)
                    .get()
                    .header("User-Agent", BROWSER_UA)
                    .header("Referer", OAUTH_AUTHORIZE_REFERER)
                    .header("Accept", HTML_ACCEPT)
                    .header("Cookie", cookieHeader(cookieMap))
                    .build()
                httpClient.newCall(hopReq).execute().use { response ->
                    absorbSetCookies(cookieMap, response)
                    authStatus = response.code
                    authBaseUrl = nextUrl
                    authLocation = response.header("Location").orEmpty()
                    authBody = if (extractCode(authLocation) == null) response.body?.string().orEmpty() else ""
                }
                authCode = extractCode(authLocation) ?: extractCodeFromBody(authBody)
                Log.i(
                    TAG,
                    "stage=authorize hop=$hop host=${safeHost(authBaseUrl)} status=$authStatus " +
                        "hasLocation=${authLocation.isNotBlank()} hasCode=${authCode != null}",
                )
            }

            if (authCode.isNullOrBlank()) {
                val hint = authLocation.ifBlank { authBody.replace(Regex("\\s+"), " ").take(120) }
                Log.w(TAG, "stage=authorize missing_code status=$authStatus hintLen=${hint.length}")
                return QqQrPollOutcome.ProtocolError("authorize", "missing code (HTTP $authStatus)")
            }
            Log.i(TAG, "stage=authorize ok uinTail=${checkSigUin.takeLast(4)} codeLen=${authCode.length}")
            return QqQrPollOutcome.Confirmed(code = authCode, checkSigUin = checkSigUin)
        } catch (error: IOException) {
            Log.w(TAG, "stage=authorize io_error msg=${error.javaClass.simpleName}")
            return QqQrPollOutcome.NetworkError(error.message.orEmpty())
        }
    }

    companion object {
        private const val TAG = "YAQMC.QqQr"
        private const val QQ_PT_APPID = "716027609"
        private const val QQ_PT_DAID = "383"
        private const val QQ_PT_AID = "100497308"
        private const val QQ_PT_U1 = "https://graph.qq.com/oauth2.0/login_jump"
        private const val PTLOGIN_REFERER = "https://xui.ptlogin2.qq.com/"
        private const val PTQR_SHOW_URL = "https://ssl.ptlogin2.qq.com/ptqrshow"
        private const val PTQR_LOGIN_URL = "https://ssl.ptlogin2.qq.com/ptqrlogin"
        private const val OAUTH_AUTHORIZE_URL = "https://graph.qq.com/oauth2.0/authorize"
        private const val OAUTH_AUTHORIZE_REFERER = "https://graph.qq.com/"
        internal const val CALLBACK_PREFIX = "https://y.qq.com/portal/wx_redirect.html"
        internal const val CALLBACK_SURL = "https://y.qq.com/"
        private const val QQ_AUTHORIZE_REDIRECT = "$CALLBACK_PREFIX?login_type=1&surl=$CALLBACK_SURL"
        private const val HTML_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val QR_LIFETIME_MS = 2 * 60 * 1000L
        private const val MAX_CHECK_SIG_HOPS = 4
        private const val MAX_AUTHORIZE_HOPS = 5

        private val quotedUrlRegex = Regex("'((?:https?)://[^']+)'")
        private val bareCheckSigRegex = Regex("https?://[\\w.-]*ptlogin2[\\w.-]*qq\\.com/[^\\s'\"]+")
        private val codeQueryRegex = Regex("[?&]code=([^&\"'\\s<>#]+)")

        internal fun hash33(input: String, seed: Int = 0): Int {
            var h = seed.toLong()
            for (ch in input) {
                h = ((h shl 5) + h + ch.code.toLong()) and 0x7FFFFFFFL
            }
            return h.toInt()
        }

        internal fun parsePtuiArguments(body: String): List<String> {
            val trimmed = body.trim()
            if (!trimmed.startsWith("ptuiCB(")) return emptyList()
            val inner = trimmed.removePrefix("ptuiCB(").let {
                when {
                    it.endsWith(");") -> it.removeSuffix(");")
                    it.endsWith(")") -> it.removeSuffix(")")
                    else -> return emptyList()
                }
            }
            val result = mutableListOf<String>()
            var i = 0
            while (i < inner.length) {
                while (i < inner.length && inner[i].isWhitespace()) i++
                if (i >= inner.length || inner[i] != '\'') break
                i++
                val sb = StringBuilder()
                while (i < inner.length) {
                    val ch = inner[i++]
                    if (ch == '\\' && i < inner.length) {
                        sb.append(inner[i++])
                    } else if (ch == '\'') {
                        break
                    } else {
                        sb.append(ch)
                    }
                }
                result += sb.toString()
                while (i < inner.length && inner[i].isWhitespace()) i++
                if (i < inner.length && inner[i] == ',') i++
            }
            return result
        }

        internal fun extractCheckSigUrl(args: List<String>, rawBody: String): String {
            val fromArgs = args.getOrNull(2)?.trim().orEmpty()
            if (fromArgs.startsWith("http://") || fromArgs.startsWith("https://")) {
                return fromArgs.trimEnd(';', ',', '\'', '"')
            }
            val quoted = quotedUrlRegex.findAll(rawBody)
                .map { it.groupValues[1] }
                .firstOrNull { it.contains("check_sig") || it.contains("ptlogin2") }
            if (!quoted.isNullOrBlank()) return quoted.trimEnd(';', ',', '\'', '"')
            return bareCheckSigRegex.find(rawBody)?.value?.trimEnd(';', ',', '\'', '"').orEmpty()
        }

        internal fun extractCode(location: String): String? {
            if (location.isBlank()) return null
            val match = codeQueryRegex.find(location) ?: return null
            return decode(match.groupValues[1])?.takeIf(String::isNotBlank)
        }

        internal fun extractCodeFromBody(body: String): String? {
            if (body.isBlank()) return null
            val match = codeQueryRegex.find(body) ?: return null
            return decode(match.groupValues[1])?.takeIf(String::isNotBlank)
        }

        internal fun extractExpectedState(urlPrefix: String): String? =
            queryParam(urlPrefix, "state")?.takeIf(String::isNotBlank)

        internal fun buildCallbackUrl(expectedState: String, code: String): String =
            "$CALLBACK_PREFIX?login_type=1&surl=${encode(CALLBACK_SURL)}" +
                "&state=${encode(expectedState)}&code=${encode(code)}"

        internal fun isTrustedQqHost(url: String): Boolean {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (uri.userInfo != null) return false
            val host = uri.host?.lowercase() ?: return false
            return host == "qq.com" || host.endsWith(".qq.com")
        }

        private fun absorbSetCookies(target: MutableMap<String, String>, response: Response) {
            for (header in response.headers("Set-Cookie")) {
                val first = header.substringBefore(';').trim()
                val eq = first.indexOf('=')
                if (eq <= 0) continue
                val name = first.substring(0, eq).trim()
                val value = first.substring(eq + 1).trim()
                // Ignore empty deletion markers so earlier non-empty values survive intermediate hops.
                if (name.isNotBlank() && value.isNotBlank()) {
                    target[name] = value
                }
            }
        }

        private fun cookieHeader(map: Map<String, String>): String =
            map.entries.joinToString("; ") { "${it.key}=${it.value}" }

        private fun detectImageMime(contentType: String?, bytes: ByteArray): String {
            val headerMime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (headerMime == "image/png" || headerMime == "image/jpeg") return headerMime
            if (bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
            ) {
                return "image/png"
            }
            if (bytes.size >= 3 &&
                bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
            ) {
                return "image/jpeg"
            }
            return "image/png"
        }

        private fun queryParam(url: String, key: String): String? {
            val query = runCatching { URI(url).rawQuery }.getOrNull() ?: return null
            for (part in query.split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = decode(part.substring(0, eq)) ?: continue
                if (name == key) return decode(part.substring(eq + 1))
            }
            return null
        }

        private fun resolveUrl(base: String, location: String): String? {
            if (location.isBlank()) return null
            return runCatching { URI(base).resolve(location).toString() }.getOrNull()
        }

        private fun safeHost(url: String?): String =
            url?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()

        private fun encode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        private fun decode(value: String): String? =
            runCatching {
                URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            }.getOrNull()

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}
