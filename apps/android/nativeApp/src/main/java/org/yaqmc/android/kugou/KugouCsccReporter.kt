package org.yaqmc.android.kugou

import android.os.Build
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Pure-Kotlin port of KuGou's official CSCC real play-event reporter
 * (`md3Music/kugou_api_server/rust/src/modules/listen_report.rs` /
 * `MakcRe/KuGouMusicApi/module/user_listen_report.js`).
 *
 * Three-stage flow against `http://d.kugou.com` (session cached 30 min):
 * 1. `POST /v3/qrydid` (`appid=and02`) -> `deviceid`
 * 2. `GET /v2/gen` (`appid=3116`, Lite RSA PKCS#1 v1.5) -> AES-256-CBC `{cookie, clienttime, serverstr}`
 * 3. `POST /v2/post` (`appid=3116`, double zlib-deflate + AES-256-CBC) -> `event=start|end`
 */
internal class KugouCsccReporter(
    private val session: KugouSessionStore,
    private val httpClient: OkHttpClient,
) {
    private data class CsccSession(
        val cookie: String,
        val clientTime: Long,
        val serverStr: String,
        val field2: String,
        val expiresAtSec: Long,
    )

    private val lock = Any()
    private val random = SecureRandom()
    private val sessions = object : LinkedHashMap<String, CsccSession>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CsccSession>?): Boolean = size > 16
    }

    fun reportStart(mixSongId: Long): Boolean = reportEvent(
        mixSongId = mixSongId,
        event = "start",
        durationMs = 0L,
        state = "",
    )

    fun reportEnd(mixSongId: Long, durationMs: Long, completed: Boolean): Boolean = reportEvent(
        mixSongId = mixSongId,
        event = "end",
        durationMs = durationMs.coerceAtLeast(0L),
        state = if (completed) "完整播放" else "切歌",
    )

    private fun reportEvent(
        mixSongId: Long,
        event: String,
        durationMs: Long,
        state: String,
    ): Boolean {
        if (mixSongId <= 0L) return false
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) return false
        val dev = session.getDevice()
        // CSCC strictly requires a 32-char alphanumeric uuid.
        val uuid = dev.uuid.takeIf { it.length == 32 && it.all(Char::isLetterOrDigit) }
            ?: KugouCrypto.md5Hex(dev.mid)
        val mid = dev.mid.ifBlank { return false }
        val userid = tokens.userid
        val deviceModel = Build.MODEL.orEmpty().replace(Regex("[&\t\r\n]"), " ").trim().take(64).ifBlank { "Android" }
        val sysVer = Build.VERSION.RELEASE.orEmpty().takeWhile { it.isDigit() || it == '.' }.trim('.').ifBlank { "14" }
        val cacheKey = KugouCrypto.md5Hex("$uuid|$mid|$userid|${tokens.token}|$deviceModel|$sysVer")

        val csccSession = synchronized(lock) {
            val now = nowSecs()
            sessions[cacheKey]?.takeIf { it.expiresAtSec > now }
        } ?: runCatching {
            buildSession(uuid, mid, deviceModel, 1080, 2400).also { built ->
                synchronized(lock) { sessions[cacheKey] = built }
            }
        }.onFailure { err ->
            android.util.Log.w("KugouCscc", "buildSession failed: ${err.message}")
        }.getOrNull() ?: return false

        val fields = buildEventFields(
            event = event,
            song = mixSongId.toString(),
            state = state,
            durationMs = durationMs,
            mid = mid,
            uuid = uuid,
            systemVersion = sysVer,
            deviceModel = deviceModel,
            userid = userid,
        )
        val eventBytes = fields.toByteArray(Charsets.UTF_8)
        val line1 = listOf(
            "4", "1", uuid, "0", KugouCrypto.APP_ID, CSCC_VERSION, "18",
            sysVer, deviceModel, uuid, mid, "0", "000000000000000000000000000000000000",
        ).joinToString("\t")
        val line2 = listOf(
            eventBytes.size.toString(), "10048", "0", nowSecs().toString(),
            "1", userid, "0", "0",
        ).joinToString("\t")

        val headerBytes = "$line1\r\n$line2\r\n".toByteArray(Charsets.UTF_8)
        val deflatedEvent = deflate(eventBytes)
        val plain = ByteArray(headerBytes.size + deflatedEvent.size).apply {
            System.arraycopy(headerBytes, 0, this, 0, headerBytes.size)
            System.arraycopy(deflatedEvent, 0, this, headerBytes.size, deflatedEvent.size)
        }

        val aesKey = KugouCrypto.md5Hex("$uuid${csccSession.clientTime}${csccSession.field2}${csccSession.serverStr}")
        val iv = uuid.substring(0, 16).toByteArray(Charsets.UTF_8)
        val encrypted = aesCbcEncrypt(aesKey.toByteArray(Charsets.UTF_8), iv, deflate(plain))

        val t = nowSecs().toString()
        val query = sortedMapOf(
            "_t" to t,
            "appid" to KugouCrypto.APP_ID,
            "cookie" to csccSession.cookie,
            "length" to plain.size.toString(),
        )
        val sortedStr = query.entries.joinToString("") { "${it.key}${it.value}" }
        val signInput = ByteArrayOutputStream().apply {
            write(sortedStr.toByteArray(Charsets.UTF_8))
            write(KugouCrypto.ROUTE_ANDROID.toByteArray(Charsets.UTF_8))
            write(encrypted)
        }.toByteArray()
        val sign = KugouCrypto.md5Hex(signInput)
        query["sign"] = sign

        val url = buildUrl("/v2/post", query)
        val req = Request.Builder()
            .url(url)
            .header("KG-Rec", "1")
            .header("User-Agent", "Android$sysVer-1070-$CSCC_VERSION-18-0-CsccPost-wifi")
            .post(encrypted.toRequestBody("application/octet-stream".toMediaType()))
            .build()

        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val obj = KugouCrypto.parseJsonOrEmpty(raw)
                val errcode = obj.opt("errcode")?.toString().orEmpty()
                val benignDuplicate = errcode == "1203"
                val ok = benignDuplicate || (resp.isSuccessful && (errcode.isEmpty() || errcode == "0"))
                android.util.Log.i(
                    "KugouCscc",
                    "post event=$event mxid=$mixSongId dur=$durationMs http=${resp.code} err=$errcode ok=$ok",
                )
                if (!ok) {
                    synchronized(lock) { sessions.remove(cacheKey) }
                }
                ok
            }
        }.onFailure { err ->
            synchronized(lock) { sessions.remove(cacheKey) }
            android.util.Log.w("KugouCscc", "post error event=$event mxid=$mixSongId: ${err.message}")
        }.getOrDefault(false)
    }

    private fun buildSession(
        uuid: String,
        mid: String,
        deviceModel: String,
        width: Int,
        height: Int,
    ): CsccSession {
        // Stage 1: /v3/qrydid
        val deviceData = JSONObject()
            .put("machine", deviceModel)
            .put("mid", mid)
            .put("uuid", uuid)
            .put("wh", org.json.JSONArray().put(width).put(height))
            .toString()
        val t1 = nowSecs().toString()
        val sign1 = KugouCrypto.md5Hex("_t${t1}appidand02${QRYDID_SALT}$deviceData")
        val url1 = buildUrl("/v3/qrydid", linkedMapOf("appid" to "and02", "_t" to t1, "sign" to sign1))
        val req1 = Request.Builder()
            .url(url1)
            .post(deviceData.toByteArray(Charsets.UTF_8).toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val deviceId = httpClient.newCall(req1).execute().use { resp ->
            val obj = KugouCrypto.parseJsonOrEmpty(resp.body?.string().orEmpty())
            obj.optJSONObject("data")?.optString("deviceid").orEmpty()
        }
        check(deviceId.isNotBlank()) { "CSCC qrydid returned empty deviceid" }

        // Stage 2: /v2/gen
        val field2Bytes = ByteArray(16).also { random.nextBytes(it) }
        val field2 = KugouCrypto.bytesToHex(field2Bytes)
        val ms = System.currentTimeMillis()
        val rsaPlain = "$uuid\t$field2\t$ms\t$deviceId"
        val s = java.util.Base64.getEncoder().encodeToString(
            KugouCrypto.hexToBytes(KugouCrypto.rsaPkcs1EncryptHex(rsaPlain, useLiteKey = true)),
        )
        val t2 = nowSecs().toString()
        val sign2 = KugouCrypto.md5Hex("_t${t2}appid${KugouCrypto.APP_ID}s$s${KugouCrypto.ROUTE_ANDROID}")
        val url2 = buildUrl("/v2/gen", linkedMapOf("s" to s, "appid" to KugouCrypto.APP_ID, "_t" to t2, "sign" to sign2))
        val req2 = Request.Builder()
            .url(url2)
            .header("KG-Rec", "1")
            .header("User-Agent", "Android9-1070-$CSCC_VERSION-18-0-CsccGen-wifi")
            .get()
            .build()
        val encB64 = httpClient.newCall(req2).execute().use { resp ->
            val obj = KugouCrypto.parseJsonOrEmpty(resp.body?.string().orEmpty())
            obj.optString("data")
        }
        check(encB64.isNotBlank()) { "CSCC gen returned empty data" }

        val iv = uuid.substring(0, 16).toByteArray(Charsets.UTF_8)
        val decBytes = aesCbcDecrypt(
            field2.toByteArray(Charsets.UTF_8),
            iv,
            java.util.Base64.getDecoder().decode(encB64.trim()),
        )
        val parsed = KugouCrypto.parseJsonOrEmpty(String(decBytes, Charsets.UTF_8))
        val cookie = parsed.optString("cookie")
        val clientTime = parsed.optLong("clienttime", 0L)
        val serverStr = parsed.optString("serverstr")
        check(cookie.isNotBlank() && clientTime > 0L && serverStr.isNotBlank()) { "CSCC gen payload invalid" }

        android.util.Log.i("KugouCscc", "session ready deviceid=${deviceId.take(10)}... clienttime=$clientTime")
        return CsccSession(
            cookie = cookie,
            clientTime = clientTime,
            serverStr = serverStr,
            field2 = field2,
            expiresAtSec = nowSecs() + SESSION_TTL_SECS,
        )
    }

    private fun buildEventFields(
        event: String,
        song: String,
        state: String,
        durationMs: Long,
        mid: String,
        uuid: String,
        systemVersion: String,
        deviceModel: String,
        userid: String,
    ): String {
        val fields = mutableListOf<String>()
        if (event == "start") {
            fields += "type_id=20431"
            fields += "action=play"
            fields += "fo3=$FO3"
            fields += "spt=0"
            fields += "sty=手动"
            fields += "mixsongid=$song"
            fields += "source=46"
            fields += "ivar1=1"
            fields += "fo=/专辑播放页"
        } else {
            fields += "type_id=4"
            fields += "action=play"
            fields += "fo3=$FO3"
            fields += "duration=$durationMs"
            fields += "svar3=0"
            fields += "svar2=0"
            fields += "fo=我的音乐/主态/自建歌单/RU"
            fields += "sty=手动"
            fields += "state=$state"
            fields += "mixsongid=$song"
            fields += "source=46"
            fields += "ivar3=0"
            fields += "type=1"
            fields += "fs=1.0"
            fields += "ivar1=1"
        }
        val randBytes = ByteArray(16).also { random.nextBytes(it) }
        fields += "mid=$mid"
        fields += "uuid=$uuid"
        fields += "ss1=1"
        fields += "ss2=1"
        fields += "sys=$systemVersion"
        fields += "mod=$deviceModel"
        fields += "channelid=18"
        fields += "ip=0.0.0.0"
        fields += "net=1"
        fields += "ver=$CSCC_VERSION"
        fields += "gitversion=7aa8a76"
        fields += "time=${System.currentTimeMillis()}"
        fields += "userid=$userid"
        fields += "ss3=${KugouCrypto.md5Hex(randBytes)}"
        return fields.joinToString("&")
    }

    private fun buildUrl(path: String, params: Map<String, String>): String {
        val query = params.entries.joinToString("&") { (k, v) ->
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }
        return "$CSCC_HOST$path?$query"
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream(input.size)
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    private fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, ct: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(ct)
    }

    private fun nowSecs(): Long = System.currentTimeMillis() / 1000L

    companion object {
        private const val CSCC_HOST = "http://d.kugou.com"
        private const val CSCC_VERSION = "10597"
        private const val QRYDID_SALT = "pbKC7zn{4U*ydo2M1Rir"
        private const val FO3 = "3878,4320,4326,5747,5749,7229,7289,7863"
        private const val SESSION_TTL_SECS = 30 * 60L
    }
}
