package org.yaqmc.android.kugou

import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.netease.NeteaseQrEncoder

internal data class KugouLoginProfile(
    val loggedIn: Boolean = false,
    val userid: String = "",
    val nickname: String = "",
    val avatarUrl: String = "",
    val vipType: Int = 0,
    val vipExpireAtMs: Long? = null,
    val isConceptVip: Boolean = false,
    val isSvip: Boolean = false,
    val secondaryEntitlements: List<String> = emptyList(),
)

internal data class KugouQrState(
    val state: String = "guest",
    val key: String = "",
    val qrDataUri: String = "",
    val expiresAtMs: Long? = null,
)

internal data class KugouVipSignInResult(
    val success: Boolean,
    val alreadySigned: Boolean = false,
    val upgraded: Boolean = false,
    val needsVerification: Boolean = false,
    val message: String,
    val receiveDay: String = "",
    val monthSignedCount: Int? = null,
    val isTodayVip: Boolean = false,
)

internal data class KugouResolvedUrl(
    val url: String,
    val backupUrls: List<String> = emptyList(),
    val requestedQuality: String,
    val resolvedQuality: String,
    val bitrateKbps: Int = 0,
    val extName: String = "",
    val isPreview: Boolean = false,
)

/**
 * Pure-Kotlin client for KuGou Music Concept Edition (appid=3116).
 * Reference protocols: `md3Music/kugou_api_server`, `MakcRe/KuGouMusicApi`, `MoeKoeMusic`, `EchoMusic`.
 */
internal class KugouClient(
    val session: KugouSessionStore,
) {
    private val lock = Any()
    private val qrLock = Any()

    @Volatile var preferredQuality: String = "automatic"
    @Volatile var cachedProfile: KugouLoginProfile = KugouLoginProfile()
        private set
    @Volatile var qrState: KugouQrState = KugouQrState()
        private set
    @Volatile var lastScrobbleStatus: String = "not-sent"
    @Volatile var lastScrobbleError: String = ""
    @Volatile var lastSignInStatus: KugouVipSignInResult? = null
        private set
    private val lyricsCache = object : LinkedHashMap<String, JSONObject>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?): Boolean = size > 24
    }
    val csccReporter: KugouCsccReporter by lazy { KugouCsccReporter(session, sharedHttpClient) }
    private data class CachedTrackMeta(
        val hash: String,
        val title: String,
        val albumId: Long,
        val mixSongId: Long,
        val albumAudioId: Long,
    )
    private val trackMetaCache = java.util.concurrent.ConcurrentHashMap<String, CachedTrackMeta>()
    private val hashToFileId = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val playlistTotalVer = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var favoriteHashes: Set<String> = emptySet()

    @Volatile private var authRevision: Long = 1L

    fun bumpRevision(): Long = synchronized(lock) { ++authRevision }

    // -------------------------------------------------------------------------
    // Device Registration & Server Time
    // -------------------------------------------------------------------------

    fun registerDeviceIfNeeded(): String {
        val current = session.getDevice()
        if (current.dfid.isNotBlank() && current.dfid != "-") return current.dfid
        return runCatching {
            val payload = JSONObject()
                .put("availableRamSize", 4983533568L)
                .put("availableRomSize", 48114719L)
                .put("availableSDSize", 48114717L)
                .put("batteryLevel", 100)
                .put("batteryStatus", 3)
                .put("brand", android.os.Build.BRAND.ifBlank { "Android" })
                .put("buildSerial", "unknown")
                .put("device", android.os.Build.DEVICE.ifBlank { "phone" })
                .put("manufacturer", android.os.Build.MANUFACTURER.ifBlank { "Android" })
                .put("imei", current.guid)
                .put("uuid", current.guid)
            val (shortKey, b64Body) = KugouCrypto.playlistAesEncrypt(payload.toString())
            val tokens = session.getTokens()
            val pJson = JSONObject()
                .put("aes", shortKey)
                .put("uid", tokens.userid.toLongOrNull() ?: 0L)
                .put("token", tokens.token)
            val pHex = KugouCrypto.rsaPkcs1EncryptHex(pJson.toString())
            val raw = requestRaw(
                method = "POST",
                baseUrl = "https://userservice.kugou.com",
                path = "/risk/v2/r_register_dev",
                params = mapOf("part" to "1", "platid" to "1", "p" to pHex),
                body = b64Body,
                encryptType = "android",
                contentType = "text/plain; charset=utf-8",
            )
            val dec = KugouCrypto.playlistAesDecrypt(shortKey, raw.trim())
            val obj = KugouCrypto.parseJsonOrEmpty(dec)
            val dfid = obj.optJSONObject("data")?.optString("dfid").orEmpty()
            if (dfid.isNotBlank() && dfid != "-") {
                session.saveDfid(dfid)
                dfid
            } else {
                current.dfid
            }
        }.getOrDefault(current.dfid)
    }

    fun getServerTimeSecs(): Long {
        val tokens = session.getTokens()
        val body = JSONObject()
            .put("token", tokens.token)
            .put("userid", tokens.userid.toLongOrNull() ?: 0L)
            .toString()
        val resp = runCatching {
            requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/v1/server_now",
                params = mapOf("plat" to "3"),
                body = body,
                encryptType = "android",
                extraHeaders = mapOf("x-router" to "usercenter.kugou.com"),
            )
        }.getOrNull()
        val ts = resp?.optJSONObject("data")?.optLong("timestamp", 0L)
            ?.takeIf { it > 0L }
            ?: resp?.optLong("timestamp", 0L)?.takeIf { it > 0L }
        return ts ?: (System.currentTimeMillis() / 1000L)
    }

    // -------------------------------------------------------------------------
    // Concept Edition Login APIs (QR, Cellphone SMS, Cookie Import, Token Refresh)
    // -------------------------------------------------------------------------

    fun startQrLogin(): JSONObject {
        registerDeviceIfNeeded()
        val qrTxt = "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=${KugouCrypto.APP_ID}&"
        var lastError: Throwable? = null
        var key = ""
        var officialImg: String? = null
        for (attempt in 1..2) {
            val resp = runCatching {
                requestJson(
                    method = "GET",
                    baseUrl = "https://login-user.kugou.com",
                    path = "/v2/qrcode",
                    params = mapOf(
                        "appid" to "1001",
                        "type" to "1",
                        "plat" to "4",
                        "qrcode_txt" to qrTxt,
                        "srcappid" to KugouCrypto.SRC_APP_ID,
                    ),
                    encryptType = "web",
                    skipAuthParams = true,
                    cookieOverride = "",
                )
            }.onFailure { lastError = it }.getOrNull()
            if (resp != null) {
                val qrData = resp.optJSONObject("data") ?: JSONObject()
                val candidate = qrData.optString("qrcode").trim()
                if (candidate.isNotBlank()) {
                    key = candidate
                    officialImg = qrData.optString("qrcode_img").takeIf { it.startsWith("data:image/") }
                    break
                }
                val errCode = resp.optInt("error_code", -1)
                val msg = resp.optString("error_msg")
                    .ifBlank { resp.optString("errmsg") }
                    .ifBlank { "获取酷狗二维码失败 (code=$errCode)" }
                lastError = IllegalStateException(msg)
                android.util.Log.w("KugouQr", "startQrLogin attempt=$attempt empty qrcode err=$errCode msg=$msg")
            }
            if (attempt == 1) {
                // Retry once after ensuring device registration and brief backoff.
                if (session.getDevice().dfid == "-") registerDeviceIfNeeded()
                runCatching { Thread.sleep(300L) }
            }
        }
        if (key.isBlank()) {
            throw (lastError ?: IllegalStateException("获取酷狗二维码失败"))
        }
        val url = "https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode=$key"
        // Match md3Music: encode exact URL locally first so upstream malformed qrcode_img never breaks scanning.
        val qrDataUri = runCatching { NeteaseQrEncoder.toPngDataUri(url) }
            .getOrNull()
            ?.takeIf { it.startsWith("data:image/") }
            ?: officialImg
            ?: throw IllegalStateException("生成酷狗二维码图片失败")
        synchronized(qrLock) {
            qrState = KugouQrState(
                state = "waiting-for-scan",
                key = key,
                qrDataUri = qrDataUri,
                expiresAtMs = System.currentTimeMillis() + 3 * 60_000L,
            )
            bumpRevision()
        }
        android.util.Log.i("KugouQr", "startQrLogin ok keyLen=${key.length}")
        return accountSnapshotJson()
    }

    fun pollQrLogin(expectedKey: String? = null): JSONObject {
        val current = synchronized(qrLock) {
            val snap = qrState
            if (snap.key.isBlank()) return accountSnapshotJson()
            if (expectedKey != null && snap.key != expectedKey) return accountSnapshotJson()
            val exp = snap.expiresAtMs
            if (exp != null && System.currentTimeMillis() >= exp) {
                qrState = KugouQrState(state = "expired")
                bumpRevision()
                return accountSnapshotJson()
            }
            snap
        }
        val resp = runCatching {
            requestJson(
                method = "GET",
                baseUrl = "https://login-user.kugou.com",
                path = "/v2/get_userinfo_qrcode",
                params = mapOf(
                    "plat" to "4",
                    "appid" to KugouCrypto.APP_ID,
                    "srcappid" to KugouCrypto.SRC_APP_ID,
                    "qrcode" to current.key,
                ),
                encryptType = "web",
                skipAuthParams = true,
                cookieOverride = "",
            )
        }.onFailure { err ->
            android.util.Log.w("KugouQr", "pollQrLogin transient error: ${err.message}")
        }.getOrElse {
            return accountSnapshotJson()
        }
        val data = resp.optJSONObject("data") ?: JSONObject()
        val status = data.optInt("status", -1)
        var shouldFetchProfile = false
        synchronized(qrLock) {
            // Never let a stale in-flight poll overwrite a refreshed or cancelled QR attempt.
            if (qrState.key != current.key) return accountSnapshotJson()
            when (status) {
                0 -> {
                    qrState = KugouQrState(state = "expired")
                    bumpRevision()
                    android.util.Log.i("KugouQr", "pollQrLogin expired")
                }
                1 -> {
                    if (qrState.state != "waiting-for-scan") {
                        qrState = qrState.copy(state = "waiting-for-scan")
                        bumpRevision()
                    }
                }
                2 -> {
                    if (qrState.state != "waiting-for-confirmation") {
                        qrState = qrState.copy(state = "waiting-for-confirmation")
                        bumpRevision()
                    }
                }
                3 -> {
                    qrState = KugouQrState(state = "cancelled")
                    bumpRevision()
                    android.util.Log.i("KugouQr", "pollQrLogin cancelled/rejected by app")
                }
                4 -> {
                    val token = data.optString("token").trim()
                    val userid = data.optLong("userid", 0L).takeIf { it > 0L }?.toString()
                        ?: data.opt("userid")?.toString()?.trim().orEmpty()
                    val vipToken = data.optString("vip_token").trim()
                    val vipType = data.optInt("vip_type", 0)
                    val qrNick = data.optString("nickname").trim()
                    val qrPic = normalizeArtworkUrl(data.optString("pic"), "240")
                    if (token.isNotBlank() && userid.toLongOrNull()?.let { it > 0L } == true) {
                        val switchedUser = session.getTokens().userid.isNotBlank() && session.getTokens().userid != userid
                        if (switchedUser) resetAccountCachesLocked()
                        session.saveTokens(
                            token = token,
                            userid = userid,
                            vipType = vipType,
                            vipToken = vipToken.ifBlank { null },
                        )
                        if (qrNick.isNotBlank() || qrPic.isNotBlank()) {
                            session.saveProfile(qrNick, qrPic)
                            cachedProfile = cachedProfile.copy(
                                loggedIn = true,
                                userid = userid,
                                nickname = qrNick.ifBlank { cachedProfile.nickname },
                                avatarUrl = qrPic.ifBlank { cachedProfile.avatarUrl },
                                vipType = vipType,
                            )
                        }
                        qrState = KugouQrState(state = "authenticated")
                        shouldFetchProfile = true
                        bumpRevision()
                        android.util.Log.i("KugouQr", "pollQrLogin authenticated userid=${maskUserId(userid)}")
                    } else {
                        android.util.Log.w(
                            "KugouQr",
                            "pollQrLogin status=4 missing credentials hasToken=${token.isNotBlank()} userid=$userid err=${resp.optInt("error_code", 0)}",
                        )
                    }
                }
                else -> {
                    val errCode = resp.optInt("error_code", 0)
                    if (errCode != 0) {
                        android.util.Log.w("KugouQr", "pollQrLogin status=$status err=$errCode msg=${resp.optString("error_msg")}")
                    }
                }
            }
        }
        if (shouldFetchProfile) {
            runCatching { getUserInfo(forceRefresh = true) }
            bumpRevision()
        }
        return accountSnapshotJson()
    }

    fun cancelQrLogin() {
        synchronized(qrLock) {
            qrState = KugouQrState(state = if (session.hasLoginSession()) "authenticated" else "guest")
            bumpRevision()
        }
    }

    fun sendSmsCode(mobile: String): JSONObject {
        val digits = mobile.filter { it in '0'..'9' }
        if (digits.length < 5) throw IllegalArgumentException("请输入有效的手机号")
        registerDeviceIfNeeded()
        val dev = session.getDevice()
        val body = JSONObject()
            .put("businessid", 5)
            .put("mobile", digits)
            .put("plat", 3)
            .toString()
        val resp = requestJson(
            method = "POST",
            baseUrl = "https://gateway.kugou.com",
            path = "/v7/send_mobile_code",
            body = body,
            encryptType = "android",
            cookieOverride = "mid=${dev.mid}",
            extraHeaders = mapOf("x-router" to "login.user.kugou.com"),
        )
        val status = resp.optInt("status", 0)
        val errCode = resp.optInt("error_code", 0)
        if (status != 1 && errCode != 0) {
            val dataMsg = resp.opt("data") as? String
            val msg = resp.optString("error_msg")
                .ifBlank { resp.optString("errmsg") }
                .ifBlank { dataMsg.orEmpty() }
                .ifBlank { "发送验证码失败 ($errCode)" }
            throw IllegalStateException(msg)
        }
        return resp
    }

    fun loginByCellphone(mobile: String, code: String): JSONObject {
        val digits = mobile.filter { it in '0'..'9' }
        val verify = code.trim()
        if (digits.length < 5 || verify.length < 4) throw IllegalArgumentException("手机号或验证码格式不正确")
        val dfid = registerDeviceIfNeeded().let { if (it == "-" || it.isBlank()) KugouCrypto.randomString(24) else it }
        val dev = session.getDevice()
        val nowMs = System.currentTimeMillis()
        val plain = JSONObject().put("mobile", digits).put("code", verify).toString()
        val (paramsHex, tempKey) = KugouCrypto.aesCbcEncryptAutoKey(plain)
        val masked = buildString {
            if (digits.length > 2) append(digits.substring(0, 2))
            append("*****")
            if (digits.length > 10) append(digits[10])
        }
        val t2 = KugouCrypto.liteT2("${dev.guid}|0f607264fc6318a92b9e13c65db7cd3c|${dev.mac}|${dev.dev}|$nowMs")
        val t1 = KugouCrypto.liteT1("|$nowMs")
        val pk = KugouCrypto.rsaRawEncryptHex(
            JSONObject().put("clienttime_ms", nowMs).put("key", tempKey).toString(),
            useLiteKey = true,
        )
        val body = JSONObject()
            .put("plat", 1)
            .put("support_multi", 1)
            .put("t1", t1)
            .put("t2", t2)
            .put("clienttime_ms", nowMs)
            .put("mobile", masked)
            .put("key", KugouCrypto.signParamsKey(nowMs.toString()))
            .put("pk", pk)
            .put("params", paramsHex)
            .put("dfid", dfid)
            .put("dev", dev.dev)
            .put("gitversion", "5f0b7c4")
            .toString()
        val resp = requestJson(
            method = "POST",
            baseUrl = "https://loginserviceretry.kugou.com",
            path = "/v7/login_by_verifycode",
            body = body,
            encryptType = "android",
            extraHeaders = mapOf(
                "support-calm" to "1",
                "User-Agent" to "Android16-1070-${KugouCrypto.CLIENT_VER}-130-0-LOGIN-wifi",
            ),
        )
        if (resp.optInt("status", 0) != 1) {
            val errCode = resp.optInt("error_code", 0)
            val msg = resp.optString("error_msg").ifBlank { mapAuthError(errCode) }
            throw IllegalStateException(msg)
        }
        val data = resp.optJSONObject("data") ?: JSONObject()
        val secu = data.optString("secu_params")
        val decryptedObj = if (secu.isNotBlank()) {
            KugouCrypto.parseJsonOrEmpty(KugouCrypto.aesCbcDecryptAutoKey(secu, tempKey))
        } else {
            JSONObject()
        }
        val token = decryptedObj.optString("token").ifBlank { data.optString("token") }
        val userid = decryptedObj.opt("userid")?.toString()?.takeIf { it.isNotBlank() && it != "0" }
            ?: data.opt("userid")?.toString().orEmpty()
        val resT1 = decryptedObj.optString("t1").ifBlank { data.optString("t1") }
        val vipToken = decryptedObj.optString("vip_token").ifBlank { data.optString("vip_token") }
        val vipType = if (decryptedObj.has("vip_type")) decryptedObj.optInt("vip_type", 0) else data.optInt("vip_type", 0)
        if (token.isBlank() || userid.toLongOrNull()?.let { it > 0L } != true) {
            throw IllegalStateException("酷狗登录响应缺少凭证")
        }
        val switchedUser = session.getTokens().userid.isNotBlank() && session.getTokens().userid != userid
        synchronized(qrLock) {
            if (switchedUser) resetAccountCachesLocked()
            session.saveTokens(token, userid, resT1.ifBlank { null }, vipType, vipToken.ifBlank { null })
            qrState = KugouQrState(state = "authenticated")
            bumpRevision()
        }
        runCatching { getUserInfo(forceRefresh = true) }
        bumpRevision()
        return accountSnapshotJson()
    }

    fun importCookie(rawCookie: String): JSONObject {
        val (token, userid) = KugouSessionStore.parseImportedCookie(rawCookie)
            ?: throw IllegalArgumentException("未识别到有效的 token/userid 或 KuGoo Cookie")
        val switchedUser = session.getTokens().userid.isNotBlank() && session.getTokens().userid != userid
        synchronized(qrLock) {
            if (switchedUser) resetAccountCachesLocked()
            session.saveTokens(token, userid)
            qrState = KugouQrState(state = "authenticated")
            bumpRevision()
        }
        runCatching { getUserInfo(forceRefresh = true) }
        bumpRevision()
        return accountSnapshotJson()
    }

    private fun resetAccountCachesLocked() {
        cachedProfile = KugouLoginProfile()
        profileFetchedAtMs = 0L
        favoriteHashes = emptySet()
        hashToFileId.clear()
        playlistTotalVer.clear()
        lastSignInStatus = null
    }

    fun refreshToken(): Boolean {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) return false
        return runCatching {
            val dev = session.getDevice()
            val nowMs = System.currentTimeMillis()
            val p3Hex = KugouCrypto.aesCbcEncryptHex(
                JSONObject().put("clienttime", nowMs / 1000L).put("token", tokens.token).toString(),
                KugouCrypto.TOKEN_REFRESH_KEY,
                KugouCrypto.TOKEN_REFRESH_IV,
            )
            val (paramsHex, tempKey) = KugouCrypto.aesCbcEncryptAutoKey("{}")
            val pk = KugouCrypto.rsaRawEncryptHex(
                JSONObject().put("clienttime_ms", nowMs).put("key", tempKey).toString(),
                useLiteKey = true,
            )
            val t2 = KugouCrypto.liteT2("${dev.guid}|0f607264fc6318a92b9e13c65db7cd3c|${dev.mac}|${dev.dev}|$nowMs")
            val t1Src = if (tokens.t1.isNotBlank()) "${tokens.t1}|$nowMs" else "|$nowMs"
            val t1 = KugouCrypto.liteT1(t1Src)
            val body = JSONObject()
                .put("dfid", dev.dfid)
                .put("p3", JSONObject().put("str", p3Hex))
                .put("plat", 1)
                .put("t1", t1)
                .put("t2", t2)
                .put("t3", "MCwwLDAsMCwwLDAsMCwwLDA=")
                .put("pk", pk)
                .put("params", paramsHex)
                .put("userid", tokens.userid)
                .put("clienttime_ms", nowMs)
                .put("dev", dev.dev)
                .toString()
            val resp = requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/v5/login_by_token",
                body = body,
                encryptType = "android",
                extraHeaders = mapOf("x-router" to "login.user.kugou.com"),
            )
            if (resp.optInt("status", 0) != 1) return@runCatching false
            val data = resp.optJSONObject("data") ?: JSONObject()
            val secu = data.optString("secu_params")
            val dec = if (secu.isNotBlank()) {
                KugouCrypto.parseJsonOrEmpty(KugouCrypto.aesCbcDecryptAutoKey(secu, tempKey))
            } else JSONObject()
            val newToken = dec.optString("token").ifBlank { data.optString("token") }.ifBlank { tokens.token }
            val newT1 = dec.optString("t1").ifBlank { data.optString("t1") }.ifBlank { tokens.t1 }
            val newVipToken = dec.optString("vip_token").ifBlank { data.optString("vip_token") }
            val newVipType = if (dec.has("vip_type")) dec.optInt("vip_type", tokens.vipType) else data.optInt("vip_type", tokens.vipType)
            session.saveTokens(newToken, tokens.userid, newT1.ifBlank { null }, newVipType, newVipToken.ifBlank { null })
            true
        }.getOrDefault(false)
    }

    fun signOut() {
        session.clearSession()
        synchronized(qrLock) {
            resetAccountCachesLocked()
            lastScrobbleStatus = "not-sent"
            lastScrobbleError = ""
            trackMetaCache.clear()
            qrState = KugouQrState(state = "guest")
            bumpRevision()
        }
    }

    // -------------------------------------------------------------------------
    // User Info & VIP Entitlement
    // -------------------------------------------------------------------------

    @Volatile private var profileFetchedAtMs: Long = 0L

    fun restoreCachedProfile() {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) return
        val nick = session.getCachedNickname()
        val avatar = session.getCachedAvatar()
        if (nick.isNotBlank() || avatar.isNotBlank()) {
            cachedProfile = KugouLoginProfile(
                loggedIn = true,
                userid = tokens.userid,
                nickname = nick,
                avatarUrl = avatar,
                vipType = tokens.vipType,
            )
        }
    }

    fun getUserInfo(forceRefresh: Boolean = false): KugouLoginProfile {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) {
            cachedProfile = KugouLoginProfile()
            return cachedProfile
        }
        val nowMs = System.currentTimeMillis()
        if (!forceRefresh && cachedProfile.loggedIn && cachedProfile.userid == tokens.userid &&
            cachedProfile.nickname.isNotBlank() && (nowMs - profileFetchedAtMs < 5 * 60_000L)
        ) {
            return cachedProfile
        }
        val uidLong = tokens.userid.toLongOrNull() ?: 0L
        val clientTime = nowMs / 1000L
        val pPlain = JSONObject().put("token", tokens.token).put("clienttime", clientTime).toString()
        // Concept Edition (appid=3116) requires the Lite RSA public key (matches md3Music user.rs).
        val pHex = KugouCrypto.rsaRawEncryptHex(pPlain, useLiteKey = true)
        val body = JSONObject()
            .put("visit_time", clientTime)
            .put("usertype", 1)
            .put("p", pHex)
            .put("userid", uidLong)
            .toString()
        val detail = runCatching {
            requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/v3/get_my_info",
                params = mapOf("plat" to "1"),
                body = body,
                encryptType = "android",
                extraHeaders = mapOf("x-router" to "usercenter.kugou.com"),
            )
        }.onFailure {
            android.util.Log.w("KugouClient", "get_my_info failed: ${it.message}")
        }.getOrNull()
        val data = detail?.optJSONObject("data") ?: JSONObject()
        val nickname = data.optString("nickname")
            .ifBlank { data.optString("k_nickname") }
            .ifBlank { cachedProfile.nickname }
            .ifBlank { session.getCachedNickname() }
            .ifBlank { "酷狗用户" }
        val rawPic = data.optString("pic")
            .ifBlank { data.optString("headimg") }
        val avatar = normalizeArtworkUrl(rawPic, "240")
            .ifBlank { cachedProfile.avatarUrl }
            .ifBlank { session.getCachedAvatar() }
        if (detail != null && data.length() > 0) {
            session.saveProfile(nickname, avatar)
        } else {
            android.util.Log.w("KugouClient", "get_my_info empty/error: status=${detail?.optInt("status")} err=${detail?.optInt("error_code")} msg=${detail?.optString("error_msg")}")
        }

        // Fetch Concept Edition VIP detail
        val vipResp = runCatching {
            requestJson(
                method = "GET",
                baseUrl = "https://kugouvip.kugou.com",
                path = "/v1/get_union_vip",
                params = mapOf(
                    "busi_type" to "concept",
                    "opt_product_types" to "dvip,qvip",
                    "product_type" to "svip",
                ),
                encryptType = "android",
            )
        }.getOrNull()
        val vipData = vipResp?.optJSONObject("data") ?: JSONObject()
        val busiVip = vipData.optJSONArray("busi_vip") ?: JSONArray()
        var vipType = data.optInt("vip_type", tokens.vipType)
        var expireAtMs: Long? = null
        var isConceptVip = false
        var isSvip = false
        val secondary = mutableListOf<String>()

        for (i in 0 until busiVip.length()) {
            val item = busiVip.optJSONObject(i) ?: continue
            val isVip = item.optInt("is_vip", 0) == 1
            val product = item.optString("product_type")
            val endStr = item.optString("vip_end_time")
            val endMs = parseKugouDateMs(endStr)
            if (isVip) {
                if (product.equals("svip", ignoreCase = true)) {
                    isSvip = true
                } else if (product.equals("tvip", ignoreCase = true) || product.equals("concept", ignoreCase = true)) {
                    isConceptVip = true
                }
                if (vipType == 0) vipType = 6
                if (endMs != null && (expireAtMs == null || endMs > expireAtMs)) {
                    expireAtMs = endMs
                }
            }
        }
        val isLegacyVip = vipData.optInt("is_vip", 0) == 1 || data.optInt("vip_type", 0) > 0
        if (isLegacyVip && vipType == 0) vipType = 1
        if (expireAtMs == null) {
            expireAtMs = parseKugouDateMs(vipData.optString("vip_end_time"))
                ?: parseKugouDateMs(data.optString("vip_end_time"))
        }

        val profile = KugouLoginProfile(
            loggedIn = true,
            userid = tokens.userid,
            nickname = nickname,
            avatarUrl = avatar,
            vipType = vipType,
            vipExpireAtMs = expireAtMs,
            isConceptVip = isConceptVip || isLegacyVip,
            isSvip = isSvip,
            secondaryEntitlements = secondary,
        )
        cachedProfile = profile
        profileFetchedAtMs = System.currentTimeMillis()
        return profile
    }

    fun accountSnapshotJson(): JSONObject {
        val tokens = session.getTokens()
        val qr = qrState
        val state = when {
            tokens.isLoggedIn -> "authenticated"
            qr.state in setOf("waiting-for-scan", "waiting-for-confirmation", "expired", "cancelled", "rejected") -> qr.state
            else -> "guest"
        }
        val profile = if (tokens.isLoggedIn) {
            val p = cachedProfile
            JSONObject()
                .put("nickname", p.nickname.ifBlank { "酷狗概念版用户" })
                .put("avatarUrl", p.avatarUrl)
                .put("maskedIdentity", "ID: ${maskUserId(tokens.userid)}")
        } else JSONObject.NULL

        val entitlement = if (tokens.isLoggedIn) {
            val p = cachedProfile
            val tier = when {
                p.isSvip -> "super-vip"
                p.isConceptVip || p.vipType > 0 -> "green-diamond"
                else -> "free"
            }
            val membership = if (p.isSvip || p.isConceptVip || p.vipType > 0) "active" else "inactive"
            JSONObject()
                .put("tier", tier)
                .put("membership", membership)
                .put("expiresAtMs", p.vipExpireAtMs ?: JSONObject.NULL)
                .put("secondaryEntitlements", JSONArray(p.secondaryEntitlements))
        } else JSONObject.NULL

        val capabilities = JSONObject()
            .put("favoriteRead", tokens.isLoggedIn)
            .put("favoriteWrite", tokens.isLoggedIn)
            .put("playlistRead", tokens.isLoggedIn)
            .put("playlistWrite", tokens.isLoggedIn)
            .put("recentHistoryRead", tokens.isLoggedIn)

        val todayKey = formatDay(getLocalTodaySecs())
        val signedToday = tokens.isLoggedIn && session.isSignedToday(tokens.userid, todayKey)

        return JSONObject()
            .put("providerId", PROVIDER_ID)
            .put("profileId", PROFILE_ID)
            .put("state", state)
            .put("revision", authRevision)
            .put("profile", profile)
            .put("entitlement", entitlement)
            .put("capabilities", capabilities)
            .put("qrImageDataUri", if (state in setOf("waiting-for-scan", "waiting-for-confirmation")) qr.qrDataUri else "")
            .put("attemptId", qr.key)
            .put("expiresAtMs", qr.expiresAtMs ?: JSONObject.NULL)
            .put("signedToday", signedToday)
            .put("lastSignInMessage", lastSignInStatus?.message.orEmpty())
    }

    // -------------------------------------------------------------------------
    // One-Click Daily Concept Edition VIP Sign-In (Dual-Step: Claim + Upgrade)
    // -------------------------------------------------------------------------

    /**
     * Executes the two-step KuGou Concept Edition daily VIP check-in:
     * 1. `POST /youth/v1/recharge/receive_vip_listen_song` (receive_day, source_id=90139)
     * 2. `POST /youth/v1/listen_song/upgrade_vip_reward` (kugouid=userid, ad_type=1)
     * Matches `md3Music` & `EchoMusic` strictly: never fakes success when step 2 fails.
     */
    fun claimAndUpgradeDailyVip(): KugouVipSignInResult {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) {
            return KugouVipSignInResult(
                success = false,
                message = "请先登录酷狗音乐概念版账号",
            ).also { lastSignInStatus = it }
        }
        val uidLong = tokens.userid.toLongOrNull() ?: 0L
        val serverSecs = getServerTimeSecs()
        val receiveDay = formatDay(serverSecs)

        // Step 1: Claim listening VIP for the day.
        val claimBody = JSONObject().put("receive_day", receiveDay).toString()
        val claimResp = runCatching {
            requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/youth/v1/recharge/receive_vip_listen_song",
                params = mapOf("source_id" to "90139", "receive_day" to receiveDay),
                body = claimBody,
                encryptType = "android",
            )
        }.getOrElse { err ->
            return KugouVipSignInResult(
                success = false,
                receiveDay = receiveDay,
                message = "签到请求失败：${err.message ?: "网络异常"}",
            ).also { lastSignInStatus = it }
        }

        val claimStatus = claimResp.optInt("status", 0)
        val claimCode = claimResp.optInt("error_code", -1)
        val claimMsg = claimResp.optString("error_msg").ifBlank { claimResp.optString("msg") }
        val claimOk = claimStatus == 1 || claimCode == 0
        val claimAlreadyDone = claimCode == 131001

        if (!claimOk && !claimAlreadyDone) {
            val needsVerify = claimCode == 20028
            val msg = when {
                needsVerify -> "需要安全验证（20028），请先在酷狗概念版官方 App 完成一次验证后重试"
                claimMsg.isNotBlank() -> claimMsg
                else -> mapYouthVipError(claimCode, claimStatus)
            }
            return KugouVipSignInResult(
                success = false,
                needsVerification = needsVerify,
                receiveDay = receiveDay,
                message = msg,
            ).also { lastSignInStatus = it }
        }

        // Step 2: Upgrade to full Concept Edition VIP.
        val upgradeResp = runCatching {
            requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/youth/v1/listen_song/upgrade_vip_reward",
                params = mapOf("kugouid" to uidLong.toString(), "ad_type" to "1"),
                body = "",
                encryptType = "android",
            )
        }.getOrNull()

        if (upgradeResp == null) {
            return KugouVipSignInResult(
                success = false,
                receiveDay = receiveDay,
                message = "畅听VIP已领取，但升级概念版失败：网络无响应",
            ).also { lastSignInStatus = it }
        }

        val upgradeStatus = upgradeResp.optInt("status", 0)
        val upgradeCode = upgradeResp.optInt("error_code", -1)
        val upgradeMsg = upgradeResp.optString("error_msg").ifBlank { upgradeResp.optString("msg") }
        val upgradeAlreadyDone = upgradeCode in setOf(20030, 131001, 297002) ||
            upgradeMsg.contains("已升级") || upgradeMsg.contains("已领取")
        val upgradeOk = upgradeStatus == 1 || upgradeCode == 0 || upgradeAlreadyDone

        if (!upgradeOk) {
            val needsVerify = upgradeCode == 20028
            val tail = when {
                needsVerify -> "需要安全验证（20028）"
                upgradeMsg.isNotBlank() -> upgradeMsg
                else -> mapYouthVipError(upgradeCode, upgradeStatus)
            }
            return KugouVipSignInResult(
                success = false,
                needsVerification = needsVerify,
                receiveDay = receiveDay,
                message = "畅听VIP已领取，但升级概念版失败：$tail",
            ).also { lastSignInStatus = it }
        }

        // Both steps succeeded: persist local record and refresh VIP state + month record.
        session.markSignedDay(tokens.userid, receiveDay)
        runCatching { getUserInfo(forceRefresh = true) }
        val monthCount = runCatching { getYouthMonthSignedCount() }.getOrNull()
        bumpRevision()

        val message = if (claimAlreadyDone && upgradeAlreadyDone) {
            "今日已签到领取概念版 VIP"
        } else {
            "签到成功（概念版会员已到账）"
        }
        return KugouVipSignInResult(
            success = true,
            alreadySigned = claimAlreadyDone && upgradeAlreadyDone,
            upgraded = true,
            receiveDay = receiveDay,
            monthSignedCount = monthCount,
            isTodayVip = true,
            message = message,
        ).also { lastSignInStatus = it }
    }

    fun getYouthMonthSignedCount(): Int? {
        if (!session.hasLoginSession()) return null
        val resp = requestJson(
            method = "GET",
            baseUrl = "https://gateway.kugou.com",
            path = "/youth/v1/activity/get_month_vip_record",
            params = mapOf("latest_limit" to "100"),
            encryptType = "android",
        )
        val list = resp.optJSONObject("data")?.optJSONArray("list") ?: return null
        return list.length()
    }

    fun isSignedToday(): Boolean {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) return false
        return session.isSignedToday(tokens.userid, formatDay(getLocalTodaySecs()))
    }

    // -------------------------------------------------------------------------
    // Play History Reporting (Concept Youth Upload + Standard Fallback)
    // -------------------------------------------------------------------------

    fun uploadPlayHistory(mixsongid: Long, playCount: Int = 1, timestampSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn || mixsongid <= 0L) {
            lastScrobbleStatus = "not-sent"
            return false
        }
        val uidLong = tokens.userid.toLongOrNull() ?: return false
        val dev = session.getDevice()
        val clientTime = System.currentTimeMillis() / 1000L
        val body = JSONObject()
            .put("songs", JSONArray().put(
                JSONObject()
                    .put("mxid", mixsongid)
                    .put("ot", timestampSec)
                    .put("pc", playCount.coerceAtLeast(1))
                    .put("op", 1),
            ))
            .put("userid", uidLong)
            .put("token", tokens.token)
            .put("type", 1)
            .toString()

        val youthOk = runCatching {
            val query = linkedMapOf(
                "dfid" to dev.dfid,
                "mid" to dev.mid,
                "uuid" to "-",
                "appid" to KugouCrypto.APP_ID,
                "clientver" to KugouCrypto.CONCEPT_CLIENT_VER,
                "clienttime" to clientTime.toString(),
            )
            val resp = requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/playhistory/youth/v1/upload_songs",
                params = query,
                body = body,
                encryptType = "android",
                clearDefaultParams = true,
                extraHeaders = mapOf(
                    "User-Agent" to "Android16-1070-${KugouCrypto.CONCEPT_CLIENT_VER}-130-0-HistoryCloudUploadSongsProtocol",
                ),
            )
            val status = resp.optInt("status", -1)
            val errcode = resp.optInt("errcode", resp.optInt("error_code", -1))
            android.util.Log.i(
                "KugouScrobbler",
                "upload_songs youth mxid=$mixsongid status=$status err=$errcode resp=${resp.toString().take(220)}",
            )
            status == 1 || (status != 0 && errcode == 0)
        }.onFailure { err ->
            android.util.Log.w("KugouScrobbler", "upload_songs youth error mxid=$mixsongid: ${err.message}")
        }.getOrDefault(false)

        if (youthOk) {
            lastScrobbleStatus = "reported"
            lastScrobbleError = ""
            return true
        }

        // Fallback to standard playhistory upload endpoint.
        val fallbackBody = JSONObject()
            .put("songs", JSONArray().put(
                JSONObject().put("mxid", mixsongid).put("op", 1).put("ot", timestampSec).put("pc", playCount.coerceAtLeast(1)),
            ))
            .put("token", tokens.token)
            .put("userid", uidLong)
            .toString()
        val fallbackOk = runCatching {
            val resp = requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/playhistory/v1/upload_songs",
                params = mapOf("plat" to "3"),
                body = fallbackBody,
                encryptType = "android",
            )
            val status = resp.optInt("status", -1)
            val errcode = resp.optInt("errcode", resp.optInt("error_code", -1))
            android.util.Log.i(
                "KugouScrobbler",
                "upload_songs std mxid=$mixsongid status=$status err=$errcode resp=${resp.toString().take(220)}",
            )
            status == 1 || (status != 0 && errcode == 0)
        }.getOrElse { err ->
            android.util.Log.w("KugouScrobbler", "upload_songs std error mxid=$mixsongid: ${err.message}")
            lastScrobbleStatus = "unconfirmed"
            lastScrobbleError = err.message.orEmpty().take(64)
            return false
        }
        if (fallbackOk) {
            lastScrobbleStatus = "reported"
            lastScrobbleError = ""
        } else {
            lastScrobbleStatus = "unconfirmed"
            lastScrobbleError = "upload-rejected"
        }
        return fallbackOk
    }

    fun reportCsccStart(mixsongid: Long): Boolean = csccReporter.reportStart(mixsongid)

    fun reportCsccEnd(mixsongid: Long, durationMs: Long, completed: Boolean): Boolean =
        csccReporter.reportEnd(mixsongid, durationMs, completed)

    private val gradeLock = Any()
    private var gradeConsecutiveFailures = 0

    /**
     * Queries or reports cumulative KuGou listening duration & user grade via
     * `POST http://userinfo.user.kugou.com/v2/get_grade_info` (v2/lite protocol matching
     * `md3Music/kugou_api_server/rust/src/modules/user.rs` & `listening_grade_service.dart`).
     */
    fun syncGradeBaseline(): Long = synchronized(gradeLock) {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) return@synchronized 0L
        val resp = callGradeInfo(dSec = null, diffSec = null) ?: return@synchronized 0L
        val data = resp.optJSONObject("data") ?: resp
        val serverDsec = data.optLong("d_sec", data.optLong("duration", 0L)).coerceAtLeast(0L)
        if (serverDsec > 0L) {
            session.setGradeSyncedDsec(tokens.userid, serverDsec)
        }
        maxOf(serverDsec, session.getGradeSyncedDsec(tokens.userid))
    }

    fun reportGradeDuration(diffSec: Long): Boolean = synchronized(gradeLock) {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn || diffSec <= 0L) return@synchronized false
        val clampedDiff = diffSec.coerceIn(1L, 3_600L)
        var synced = session.getGradeSyncedDsec(tokens.userid)
        if (synced == 0L) {
            synced = syncGradeBaseline()
        }
        val nextDsec = synced + clampedDiff
        val resp = callGradeInfo(dSec = nextDsec, diffSec = clampedDiff)
        val status = resp?.optInt("status", 0) ?: 0
        val errcode = resp?.optInt("errcode", resp.optInt("error_code", -1)) ?: -1
        val ok = status == 1 || (status != 0 && errcode == 0)
        if (ok) {
            gradeConsecutiveFailures = 0
            val serverDsec = resp?.optJSONObject("data")?.optLong("d_sec", 0L) ?: 0L
            session.setGradeSyncedDsec(tokens.userid, maxOf(nextDsec, serverDsec))
        } else {
            gradeConsecutiveFailures++
            if (gradeConsecutiveFailures >= 3) {
                gradeConsecutiveFailures = 0
                runCatching { syncGradeBaseline() }
            }
        }
        android.util.Log.i(
            "KugouScrobbler",
            "grade_info diff=${clampedDiff}s d_sec=$nextDsec ok=$ok status=$status err=$errcode",
        )
        ok
    }

    private fun callGradeInfo(dSec: Long?, diffSec: Long?): JSONObject? {
        val tokens = session.getTokens()
        val uidLong = tokens.userid.toLongOrNull() ?: return null
        val dev = session.getDevice()
        val clientTime = System.currentTimeMillis() / 1000L
        val isReport = dSec != null && diffSec != null
        val pPlain = if (isReport) {
            val md5 = KugouCrypto.md5Hex("${dSec}${diffSec}00")
            JSONObject().put("token", tokens.token).put("md5", md5).toString()
        } else {
            JSONObject().put("clienttime", clientTime).put("userid", uidLong).toString()
        }
        val pEnc = KugouCrypto.rsaRawEncryptHex(pPlain, useLiteKey = true).uppercase(Locale.ROOT)
        val key = KugouCrypto.signParamsKey(clientTime.toString(), KugouCrypto.APP_ID, KugouCrypto.CLIENT_VER)
        val bodyObj = JSONObject()
            .put("mid", dev.mid)
            .put("type", 1)
            .put("uuid", dev.uuid.ifBlank { "-" })
            .put("userid", uidLong)
        if (isReport) {
            bodyObj
                .put("d_sec", dSec)
                .put("diff_sec", diffSec)
                .put("y_type", 0)
                .put("m_type", 0)
        }
        bodyObj
            .put("p", pEnc)
            .put("appid", KugouCrypto.APP_ID)
            .put("clientver", KugouCrypto.CLIENT_VER)
            .put("clienttime", clientTime)
            .put("key", key)
        val thash = String.format(Locale.ROOT, "%07x", clientTime and 0x0FFF_FFFFL)
        return runCatching {
            val dfidEnc = URLEncoder.encode(dev.dfid.ifBlank { "-" }, "UTF-8")
            val req = Request.Builder()
                .url("http://userinfo.user.kugou.com/v2/get_grade_info?dfid=$dfidEnc")
                .header("User-Agent", "Android15-1070-${KugouCrypto.CLIENT_VER}-201-0-get_user_grade_info-wifi")
                .header("KG-THash", thash)
                .header("KG-Rec", "1")
                .header("KG-RC", "1")
                .header("Cookie", session.cookieHeader())
                .post(bodyObj.toString().toByteArray(Charsets.UTF_8).toRequestBody("text/plain; charset=ISO-8859-1".toMediaTypeOrNull()))
                .build()
            gradeHttpClient.newCall(req).execute().use { resp ->
                KugouCrypto.parseJsonOrEmpty(resp.body?.string().orEmpty())
            }
        }.onFailure { err ->
            android.util.Log.w("KugouScrobbler", "grade_info error report=$isReport: ${err.message}")
        }.getOrNull()
    }

    private val gradeHttpClient: OkHttpClient by lazy {
        sharedHttpClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    fun reportYouthListenSong(mixsongid: Long): Boolean {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn || mixsongid <= 0L) return false
        val today = formatDay(getLocalTodaySecs())
        if (session.getListenSongDoneDay(tokens.userid) == today) return true
        return runCatching {
            val body = JSONObject().put("mixsongid", mixsongid).toString()
            val resp = requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/youth/v2/report/listen_song",
                params = mapOf("clientver" to "10566"),
                body = body,
                encryptType = "android",
                extraHeaders = mapOf(
                    "User-Agent" to "Android13-1070-10566-201-0-ReportPlaySongToServerProtocol-wifi",
                ),
            )
            val status = resp.optInt("status", -1)
            val errcode = resp.optInt("error_code", resp.optInt("errcode", -1))
            val alreadyDone = errcode == 130012
            if (alreadyDone) session.setListenSongDoneDay(tokens.userid, today)
            android.util.Log.i(
                "KugouScrobbler",
                "listen_song mxid=$mixsongid status=$status err=$errcode alreadyDone=$alreadyDone resp=${resp.toString().take(220)}",
            )
            status == 1 || alreadyDone || (status != 0 && errcode == 0)
        }.onFailure { err ->
            android.util.Log.w("KugouScrobbler", "listen_song error mxid=$mixsongid: ${err.message}")
        }.getOrDefault(false)
    }

    // -------------------------------------------------------------------------
    // Song Playback URL & Quality Resolution
    // -------------------------------------------------------------------------

    fun resolveSongUrl(
        hash: String,
        albumId: Long = 0L,
        albumAudioId: Long = 0L,
        requestedQuality: String = preferredQuality,
    ): KugouResolvedUrl {
        val cleanHash = hash.trim().lowercase(Locale.ROOT)
        require(cleanHash.isNotBlank()) { "缺少歌曲 hash" }
        val mappedQuality = mapYaqmcQualityToKugou(requestedQuality)

        fun collectUrls(target: MutableList<String>, arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val u = arr.optString(i).trim()
                if (u.startsWith("http") && u !in target) target += u
            }
        }

        fun extractDataObject(root: JSONObject?): JSONObject? {
            if (root == null) return null
            root.optJSONObject("data")?.let { return it }
            root.optJSONArray("data")?.optJSONObject(0)?.let { return it }
            return root
        }

        fun tryV5Url(quality: String): Pair<KugouResolvedUrl?, JSONObject?> {
            val dev = session.getDevice()
            val tokens = session.getTokens()
            val key = KugouCrypto.signKey(cleanHash, dev.mid, tokens.userid.ifBlank { "0" }, KugouCrypto.APP_ID)
            val v5 = runCatching {
                requestJson(
                    method = "GET",
                    baseUrl = "https://gateway.kugou.com",
                    path = "/v5/url",
                    params = linkedMapOf(
                        "album_id" to albumId.toString(),
                        "area_code" to "1",
                        "hash" to cleanHash,
                        "ssa_flag" to "is_fromtrack",
                        "version" to "11430",
                        "page_id" to "967177915",
                        "quality" to quality,
                        "album_audio_id" to albumAudioId.toString(),
                        "behavior" to "play",
                        "pid" to KugouCrypto.LITE_PID,
                        "cmd" to "26",
                        "pidversion" to KugouCrypto.LITE_PID_VER,
                        "IsFreePart" to "0",
                        "ppage_id" to "356753938,823673182,967485191",
                        "cdnBackup" to "1",
                        "module" to "",
                        "clientver" to "11430",
                        "key" to key,
                    ),
                    encryptType = "android",
                    extraHeaders = mapOf("x-router" to "trackercdn.kugou.com"),
                )
            }.onFailure { err ->
                android.util.Log.w("KugouPlayer", "v5/url error hash=$cleanHash q=$quality: ${err.message}")
            }.getOrNull()

            val info = extractDataObject(v5)
            val v5Urls = mutableListOf<String>()
            collectUrls(v5Urls, v5?.optJSONArray("url"))
            collectUrls(v5Urls, info?.optJSONArray("url"))
            collectUrls(v5Urls, v5?.optJSONArray("backupUrl"))
            collectUrls(v5Urls, info?.optJSONArray("backupUrl"))
            collectUrls(v5Urls, info?.optJSONArray("backup_url"))
            info?.optString("url")?.trim()?.takeIf { it.startsWith("http") && it !in v5Urls }?.let { v5Urls += it }
            if (v5Urls.isNotEmpty()) {
                val safeInfo = info ?: v5 ?: JSONObject()
                val actualKugou = qualityFromBitrate(safeInfo, quality)
                val ext = safeInfo.optString("extName").ifBlank { safeInfo.optString("extname") }
                val br = estimateBitrateKbps(safeInfo)
                val isPreview = safeInfo.optInt("is_free_part", 0) == 1 || safeInfo.optInt("privilege", 0) == 10
                return KugouResolvedUrl(
                    url = v5Urls.first(),
                    backupUrls = v5Urls.drop(1),
                    requestedQuality = requestedQuality,
                    resolvedQuality = mapKugouQualityToYaqmc(actualKugou),
                    bitrateKbps = br,
                    extName = ext,
                    isPreview = isPreview,
                ) to v5
            }
            return null to v5
        }

        // Primary: /v5/url with automatic token refresh & downward quality fallback (requested -> 320 -> 128).
        val v5Qualities = listOf(mappedQuality, "320", "128").distinct()
        var lastV5: JSONObject? = null
        var refreshedOnce = false
        for (q in v5Qualities) {
            var (resolved, resp) = tryV5Url(q)
            if (resolved != null) return resolved
            lastV5 = resp
            val status = resp?.optInt("status", 0) ?: 0
            val errCode = resp?.opt("errcode")?.toString()?.toIntOrNull()
                ?.takeIf { it != 0 }
                ?: resp?.opt("error_code")?.toString()?.toIntOrNull()
                ?: 0
            if (!refreshedOnce && session.hasLoginSession() && (status == 3 || errCode == 20017)) {
                refreshedOnce = true
                if (refreshToken()) {
                    val (retried, resp2) = tryV5Url(q)
                    if (retried != null) return retried
                    lastV5 = resp2
                }
            }
        }
        android.util.Log.w(
            "KugouPlayer",
            "v5/url empty hash=$cleanHash q=$mappedQuality status=${lastV5?.optInt("status", -1)} err=${lastV5?.optString("error").orEmpty()} fail=${lastV5?.opt("fail_process")}",
        )

        // Fallback: /v6/priv_url (handles both object & array `data`, scans all non-blank slots).
        val dev = session.getDevice()
        val tokens = session.getTokens()
        val v6 = runCatching {
            val dfid = dev.dfid.ifBlank { KugouCrypto.randomString(24) }
            val nowMs = System.currentTimeMillis()
            val uidLong = tokens.userid.toLongOrNull() ?: 0L
            val vipType = if (tokens.vipToken.isNotBlank() && tokens.vipType == 0) 6 else tokens.vipType
            val privBody = JSONObject()
                .put("area_code", "1")
                .put("behavior", "play")
                .put("qualities", JSONArray(V6_QUALITIES))
                .put("resource", JSONObject()
                    .put("album_audio_id", albumAudioId)
                    .put("collect_list_id", "3")
                    .put("collect_time", nowMs)
                    .put("hash", cleanHash)
                    .put("id", 0)
                    .put("page_id", 1)
                    .put("type", "audio"))
                .put("token", tokens.token)
                .put("tracker_param", JSONObject()
                    .put("all_m", 1)
                    .put("auth", "")
                    .put("is_free_part", 0)
                    .put("key", KugouCrypto.signKey(cleanHash, dev.mid, uidLong.toString(), KugouCrypto.APP_ID))
                    .put("module_id", 0)
                    .put("need_climax", 1)
                    .put("need_xcdn", 1)
                    .put("open_time", "")
                    .put("pid", KugouCrypto.LITE_PID)
                    .put("pidversion", KugouCrypto.LITE_PID_VER)
                    .put("priv_vip_type", "6")
                    .put("viptoken", tokens.vipToken))
                .put("userid", uidLong.toString())
                .put("vip", vipType)
                .toString()
            requestJson(
                method = "POST",
                baseUrl = "https://tracker.kugou.com",
                path = "/v6/priv_url",
                body = privBody,
                encryptType = "android",
                cookieOverride = "${session.cookieHeader()}; dfid=$dfid",
            )
        }.onFailure { err ->
            android.util.Log.w("KugouPlayer", "v6/priv_url error hash=$cleanHash: ${err.message}")
        }.getOrNull()

        val v6Data = extractDataObject(v6) ?: JSONObject()
        val urlArr = v6Data.optJSONArray("url")
        var chosenUrl = ""
        var chosenQuality = mappedQuality
        if (urlArr != null && urlArr.length() > 0) {
            val desiredIdx = V6_QUALITIES.indexOf(mappedQuality).let { if (it >= 0) it else 0 }
            var idx = desiredIdx.coerceAtMost(urlArr.length() - 1)
            while (idx > 0 && !urlArr.optString(idx).trim().startsWith("http")) idx--
            if (!urlArr.optString(idx).trim().startsWith("http")) {
                idx = (0 until urlArr.length()).firstOrNull { urlArr.optString(it).trim().startsWith("http") } ?: -1
            }
            if (idx >= 0) {
                chosenUrl = urlArr.optString(idx).trim()
                chosenQuality = if (urlArr.length() > 1) V6_QUALITIES.getOrElse(idx) { mappedQuality } else qualityFromBitrate(v6Data, mappedQuality)
            }
        } else {
            chosenUrl = v6Data.optString("url").trim()
        }
        if (!chosenUrl.startsWith("http")) {
            val errMsg = lastV5?.optString("error").orEmpty()
                .ifBlank { v6?.optString("error").orEmpty() }
                .ifBlank { "未能获取播放地址（可能需要VIP或版权受限）" }
            android.util.Log.w(
                "KugouPlayer",
                "v6/priv_url empty hash=$cleanHash status=${v6?.optInt("status", -1)} err=${v6?.optString("error").orEmpty()}",
            )
            throw IllegalStateException(errMsg)
        }
        val v6Backups = mutableListOf<String>()
        collectUrls(v6Backups, v6Data.optJSONArray("backupUrl"))
        collectUrls(v6Backups, v6Data.optJSONArray("backup_url"))
        v6Backups.remove(chosenUrl)
        return KugouResolvedUrl(
            url = chosenUrl,
            backupUrls = v6Backups,
            requestedQuality = requestedQuality,
            resolvedQuality = mapKugouQualityToYaqmc(chosenQuality),
            bitrateKbps = estimateBitrateKbps(v6Data),
            extName = v6Data.optString("extName"),
        )
    }

    // -------------------------------------------------------------------------
    // Search, Playlists, Favorites, Recent, Lyrics, Comments
    // -------------------------------------------------------------------------

    fun search(query: String, kind: String = "song", page: Int = 1, limit: Int = 30): JSONObject {
        val kw = query.trim()
        if (kw.isEmpty()) {
            return JSONObject().put("items", JSONArray()).put("hasMore", false).put("cursor", JSONObject.NULL)
        }
        val items = JSONArray()
        var total = 0
        when (kind) {
            "artist", "album", "playlist" -> {
                val path = when (kind) {
                    "artist" -> "/v1/search/author"
                    "album" -> "/v1/search/album"
                    else -> "/v1/search/special"
                }
                val resp = requestJson(
                    method = "GET",
                    baseUrl = "https://gateway.kugou.com",
                    path = path,
                    params = mapOf(
                        "keyword" to kw,
                        "page" to page.toString(),
                        "pagesize" to limit.toString(),
                        "platform" to "WebFilter",
                        "iscorrection" to "1",
                    ),
                    encryptType = "android",
                    extraHeaders = mapOf("x-router" to "complexsearch.kugou.com"),
                )
                val data = resp.optJSONObject("data") ?: JSONObject()
                total = data.optInt("total", 0)
                val lists = data.optJSONArray("lists") ?: JSONArray()
                for (i in 0 until lists.length()) {
                    val obj = lists.optJSONObject(i) ?: continue
                    items.put(when (kind) {
                        "artist" -> mapArtistItem(obj)
                        "album" -> mapAlbumItem(obj)
                        else -> mapPlaylistItem(obj)
                    })
                }
            }
            else -> {
                val resp = requestJson(
                    method = "GET",
                    baseUrl = "https://gateway.kugou.com",
                    path = "/song_search_v2",
                    params = mapOf(
                        "keyword" to kw,
                        "page" to page.toString(),
                        "pagesize" to limit.toString(),
                        "platform" to "WebFilter",
                        "iscorrection" to "1",
                        "albumhide" to "0",
                        "nocollect" to "0",
                    ),
                    encryptType = "android",
                    extraHeaders = mapOf("x-router" to "songsearch.kugou.com"),
                )
                val data = resp.optJSONObject("data") ?: JSONObject()
                total = data.optInt("total", 0)
                val lists = data.optJSONArray("lists") ?: JSONArray()
                for (i in 0 until lists.length()) {
                    val song = lists.optJSONObject(i) ?: continue
                    items.put(mapSearchTrack(song))
                }
            }
        }
        val hasMore = page * limit < total && items.length() > 0
        return JSONObject()
            .put("items", items)
            .put("tracks", if (kind == "song") items else JSONArray())
            .put("hasMore", hasMore)
            .put("cursor", if (hasMore) (page + 1).toString() else JSONObject.NULL)
            .put("total", total)
    }

    private fun fetchAllPlaylistsRaw(limit: Int = 50): JSONArray {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) return JSONArray()
        val body = JSONObject()
            .put("userid", tokens.userid)
            .put("token", tokens.token)
            .put("total_ver", 979)
            .put("type", 2)
            .put("page", 1)
            .put("pagesize", limit.coerceIn(1, 50))
            .toString()
        val resp = requestJson(
            method = "POST",
            baseUrl = "https://gateway.kugou.com",
            path = "/v7/get_all_list",
            params = mapOf("plat" to "1", "userid" to tokens.userid, "token" to tokens.token),
            body = body,
            encryptType = "android",
            extraHeaders = mapOf("x-router" to "cloudlist.service.kugou.com"),
        )
        val info = resp.optJSONObject("data")?.optJSONArray("info") ?: JSONArray()
        for (i in 0 until info.length()) {
            val pl = info.optJSONObject(i) ?: continue
            val lid = pl.opt("listid")?.toString().orEmpty()
            if (lid.isNotBlank()) {
                val tv = pl.optLong("list_ver", pl.optLong("total_ver", 0L))
                if (tv > 0L) playlistTotalVer[lid] = tv
            }
        }
        return info
    }

    private fun isFavoriteSystemPlaylist(pl: JSONObject): Boolean {
        val listId = pl.opt("listid")?.toString().orEmpty()
        val name = pl.optString("name").trim()
        val listType = pl.optInt("type", 0)
        return listId == "2" || (listType == 1 && name.contains("喜欢")) || name == "我喜欢" || name == "我喜欢的音乐"
    }

    fun userPlaylists(limit: Int = 50): JSONObject {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) {
            return JSONObject().put("items", JSONArray()).put("nextCursor", JSONObject.NULL)
        }
        val info = fetchAllPlaylistsRaw(limit)
        val items = JSONArray()
        for (i in 0 until info.length()) {
            val pl = info.optJSONObject(i) ?: continue
            val listId = pl.opt("listid")?.toString().orEmpty()
            if (listId.isBlank()) continue
            if (isFavoriteSystemPlaylist(pl)) {
                session.saveFavoriteListId(listId)
                continue
            }
            val owned = pl.optString("list_create_userid", tokens.userid) == tokens.userid
            val cover = normalizeArtworkUrl(pl.optString("pic"), "240")
            items.put(JSONObject()
                .put("id", listId)
                .put("title", pl.optString("name"))
                .put("cover", cover)
                .put("artwork", if (cover.isNotBlank()) JSONObject().put("src", cover) else JSONObject.NULL)
                .put("trackCount", pl.optInt("count", 0))
                .put("ownership", if (owned) "owned" else "collected")
                .put("providerId", PROVIDER_ID)
                .put("profileId", PROFILE_ID)
                .put("capabilities", JSONObject()
                    .put("canRename", owned)
                    .put("canDelete", owned && pl.optInt("type", 0) != 1)
                    .put("canAddTracks", owned)
                    .put("canRemoveTracks", owned)))
        }
        return JSONObject()
            .put("items", items)
            .put("nextCursor", JSONObject.NULL)
            .put("total", items.length())
            .put("authRevision", authRevision)
    }

    private fun fetchPlaylistTracksRaw(listId: String, page: Int, pageSize: Int): JSONObject {
        val tokens = session.getTokens()
        val body = JSONObject()
            .put("listid", listId)
            .put("type", 0)
            .put("page", page)
            .put("pagesize", pageSize)
            .put("area_code", 1)
            .put("allplatform", 1)
            .put("show_cover", 1)
            .put("show_relate_goods", 0)
            .put("userid", tokens.userid)
            .put("token", tokens.token)
            .toString()
        val v4 = runCatching {
            requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/v4/get_list_all_file",
                params = mapOf("plat" to "1"),
                body = body,
                encryptType = "android",
                extraHeaders = mapOf("x-router" to "cloudlist.service.kugou.com"),
            )
        }.getOrNull()
        val v4Info = v4?.optJSONObject("data")?.optJSONArray("info")
        if (v4 != null && v4Info != null && v4Info.length() > 0) return v4
        return requestJson(
            method = "POST",
            baseUrl = "https://gateway.kugou.com",
            path = "/v4/get_list_all_file_v3",
            params = mapOf("plat" to "1"),
            body = body,
            encryptType = "android",
            extraHeaders = mapOf("x-router" to "cloudlist.service.kugou.com"),
        )
    }

    fun playlistDetail(listId: String, cursor: String? = null, limit: Int = 50, summaryHint: JSONObject? = null): JSONObject {
        val page = cursor?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val pageSize = limit.coerceIn(1, 50)
        val resp = fetchPlaylistTracksRaw(listId, page, pageSize)
        val data = resp.optJSONObject("data") ?: JSONObject()
        val info = data.optJSONArray("info") ?: JSONArray()
        val items = JSONArray()
        for (i in 0 until info.length()) {
            val s = info.optJSONObject(i) ?: continue
            val mapped = mapCloudTrack(s)
            val fid = s.optLong("fileid", 0L)
            val h = mapped.optString("id").lowercase(Locale.ROOT)
            if (fid > 0L && h.isNotBlank()) hashToFileId["$listId|$h"] = fid
            items.put(mapped)
        }
        val total = data.optInt("count", items.length())
        val hasMore = ((page - 1) * pageSize + items.length()) < total && items.length() > 0
        val nextCursor = if (hasMore) (page + 1).toString() else ""
        val isFavList = listId == session.getFavoriteListId()
        val summary = JSONObject(summaryHint?.toString() ?: "{}").apply {
            if (optString("id").isBlank()) put("id", listId)
            if (optString("title").isBlank()) put("title", data.optString("name"))
            put("trackCount", if (total > 0) total else items.length())
            if (optString("ownership").isBlank()) put("ownership", "owned")
            if (optString("providerId").isBlank()) put("providerId", PROVIDER_ID)
            if (optString("profileId").isBlank()) put("profileId", PROFILE_ID)
            if (!has("capabilities")) {
                val owned = optString("ownership") == "owned"
                put("capabilities", JSONObject()
                    .put("canRename", owned && !isFavList)
                    .put("canDelete", owned && !isFavList)
                    .put("canAddTracks", owned)
                    .put("canRemoveTracks", owned))
            }
        }
        val tracksPage = JSONObject()
            .put("items", items)
            .put("total", total)
            .put("nextCursor", if (nextCursor.isNotBlank()) nextCursor else JSONObject.NULL)
            .put("authRevision", authRevision)
        return JSONObject()
            .put("summary", summary)
            .put("tracks", tracksPage)
            .put("authRevision", authRevision)
    }

    fun favoriteSongs(cursor: String? = null, limit: Int = 50): JSONObject {
        var favId = session.getFavoriteListId()
        if (favId.isBlank()) {
            val info = fetchAllPlaylistsRaw(limit = 50)
            for (i in 0 until info.length()) {
                val pl = info.optJSONObject(i) ?: continue
                if (isFavoriteSystemPlaylist(pl)) {
                    favId = pl.opt("listid")?.toString().orEmpty()
                    session.saveFavoriteListId(favId)
                    break
                }
            }
        }
        if (favId.isBlank()) {
            return JSONObject().put("items", JSONArray()).put("nextCursor", JSONObject.NULL).put("total", 0)
        }
        val page = cursor?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val pageSize = limit.coerceIn(1, 50)
        val resp = fetchPlaylistTracksRaw(favId, page, pageSize)
        val data = resp.optJSONObject("data") ?: JSONObject()
        val info = data.optJSONArray("info") ?: JSONArray()
        val items = JSONArray()
        val nextFavs = if (page == 1) mutableSetOf<String>() else favoriteHashes.toMutableSet()
        for (i in 0 until info.length()) {
            val s = info.optJSONObject(i) ?: continue
            val mapped = mapCloudTrack(s).put("isFavorite", true)
            val fid = s.optLong("fileid", 0L)
            val h = mapped.optString("id").lowercase(Locale.ROOT)
            if (h.isNotBlank()) {
                nextFavs += h
                if (fid > 0L) hashToFileId["$favId|$h"] = fid
            }
            items.put(mapped)
        }
        favoriteHashes = nextFavs
        val total = data.optInt("count", items.length())
        val hasMore = ((page - 1) * pageSize + items.length()) < total && items.length() > 0
        return JSONObject()
            .put("items", items)
            .put("total", total)
            .put("nextCursor", if (hasMore) (page + 1).toString() else JSONObject.NULL)
            .put("authRevision", authRevision)
    }

    // -------------------------------------------------------------------------
    // Favorites & Playlist Mutations (Concept Edition Cloudlist v4/v5/v6)
    // -------------------------------------------------------------------------

    private fun ensureFavoriteListId(): String {
        val existing = session.getFavoriteListId()
        if (existing.isNotBlank()) return existing
        val info = fetchAllPlaylistsRaw(limit = 50)
        for (i in 0 until info.length()) {
            val pl = info.optJSONObject(i) ?: continue
            if (isFavoriteSystemPlaylist(pl)) {
                val id = pl.opt("listid")?.toString().orEmpty()
                if (id.isNotBlank()) {
                    session.saveFavoriteListId(id)
                    return id
                }
            }
        }
        return "2" // KuGou default system "我喜欢" listid
    }

    private fun resolveTrackMeta(trackIdOrHash: String): CachedTrackMeta {
        val key = trackIdOrHash.trim().lowercase(Locale.ROOT)
        trackMetaCache[key]?.let { if (it.mixSongId > 0L) return it }
        // Check active/restored KuGou queue first so comments & favorites work immediately after cold restart.
        runCatching { KugouRuntime.player.findTrackByHash(trackIdOrHash) }.getOrNull()?.let { queued ->
            val p = queued.optJSONObject("provider") ?: JSONObject()
            val hash = p.optString("trackId").ifBlank { queued.optString("id") }.ifBlank { trackIdOrHash }.trim()
            val title = queued.optString("title").ifBlank { hash }
            val albumId = p.optString("albumId").toLongOrNull() ?: 0L
            val mixId = p.optLong("numericId", p.optLong("albumAudioId", 0L))
            val albumAudioId = p.optLong("albumAudioId", mixId)
            if (mixId > 0L || albumAudioId > 0L) {
                return CachedTrackMeta(hash, title, albumId, mixId, albumAudioId).also {
                    trackMetaCache[hash.lowercase(Locale.ROOT)] = it
                }
            }
        }
        trackMetaCache[key]?.let { return it }
        val detail = runCatching { songDetail(trackIdOrHash) }.getOrNull()
        val p = detail?.optJSONObject("provider") ?: JSONObject()
        val hash = p.optString("trackId").ifBlank { trackIdOrHash }.trim()
        val title = detail?.optString("title").orEmpty().ifBlank { hash }
        val albumId = p.optString("albumId").toLongOrNull() ?: 0L
        val mixId = p.optLong("numericId", p.optLong("albumAudioId", 0L))
        val albumAudioId = p.optLong("albumAudioId", mixId)
        return CachedTrackMeta(hash, title, albumId, mixId, albumAudioId).also {
            trackMetaCache[hash.lowercase(Locale.ROOT)] = it
        }
    }

    private fun resolveMixSongId(idOrHash: String): String {
        val clean = idOrHash.trim()
        if (clean.isEmpty()) return ""
        if (clean.all(Char::isDigit)) return clean
        val meta = resolveTrackMeta(clean)
        return when {
            meta.mixSongId > 0L -> meta.mixSongId.toString()
            meta.albumAudioId > 0L -> meta.albumAudioId.toString()
            else -> ""
        }
    }

    private fun findFileIdInPlaylist(listId: String, hashLower: String): Long {
        hashToFileId["$listId|$hashLower"]?.let { if (it > 0L) return it }
        for (page in 1..5) {
            val resp = runCatching { fetchPlaylistTracksRaw(listId, page, 50) }.getOrNull() ?: break
            val data = resp.optJSONObject("data") ?: break
            val info = data.optJSONArray("info") ?: break
            for (i in 0 until info.length()) {
                val s = info.optJSONObject(i) ?: continue
                val h = s.optString("hash").ifBlank { s.optString("FileHash") }.lowercase(Locale.ROOT)
                val fid = s.optLong("fileid", 0L)
                if (fid > 0L && h.isNotBlank()) hashToFileId["$listId|$h"] = fid
                if (h == hashLower && fid > 0L) return fid
            }
            val total = data.optInt("count", 0)
            if (page * 50 >= total || info.length() == 0) break
        }
        return 0L
    }

    fun setSongFavorite(trackId: String, desired: Boolean): JSONObject {
        if (!session.hasLoginSession()) throw IllegalStateException("authentication-expired")
        val favId = ensureFavoriteListId()
        val result = mutatePlaylistTrack(favId, trackId, add = desired)
        val status = result.optString("status")
        val applied = status == "applied" || status == "reconciled"
        val hashLower = trackId.trim().lowercase(Locale.ROOT)
        if (applied) {
            favoriteHashes = if (desired) favoriteHashes + hashLower else favoriteHashes - hashLower
        }
        return JSONObject()
            .put("status", status)
            .put("favorite", if (applied) desired else !desired)
            .put("authRevision", authRevision)
    }

    fun mutatePlaylistTrack(playlistId: String, trackId: String, add: Boolean): JSONObject {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) throw IllegalStateException("authentication-expired")
        val listIdNum = playlistId.toLongOrNull() ?: playlistId
        val nowSec = System.currentTimeMillis() / 1000L
        val hashLower = trackId.trim().lowercase(Locale.ROOT)
        val params = mapOf(
            "last_time" to nowSec.toString(),
            "last_area" to "gztx",
            "userid" to tokens.userid,
            "token" to tokens.token,
        )
        val resp = if (add) {
            val meta = resolveTrackMeta(trackId)
            val resource = JSONArray().put(
                JSONObject()
                    .put("number", 1)
                    .put("name", meta.title)
                    .put("hash", meta.hash)
                    .put("size", 0)
                    .put("sort", 0)
                    .put("timelen", 0)
                    .put("bitrate", 0)
                    .put("album_id", meta.albumId)
                    .put("mixsongid", meta.mixSongId),
            )
            val body = JSONObject()
                .put("listid", listIdNum)
                .put("userid", tokens.userid.toLongOrNull() ?: 0L)
                .put("token", tokens.token)
                .put("list_ver", 0)
                .put("type", 0)
                .put("slow_upload", 1)
                .put("scene", "false;null")
                .put("data", resource)
                .toString()
            requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/cloudlist.service/v6/add_song",
                params = params,
                body = body,
                encryptType = "android",
            )
        } else {
            val fileId = findFileIdInPlaylist(playlistId, hashLower)
            val entry = JSONObject().put("fileid", fileId).apply {
                if (fileId <= 0L) put("hash", trackId.trim())
            }
            val body = JSONObject()
                .put("listid", listIdNum)
                .put("userid", tokens.userid.toLongOrNull() ?: 0L)
                .put("data", JSONArray().put(entry))
                .put("type", 0)
                .put("token", tokens.token)
                .put("list_ver", 0)
                .toString()
            requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/cloudlist.service/v4/delete_songs",
                params = params,
                body = body,
                encryptType = "android",
            )
        }
        val statusCode = resp.optInt("status", -1)
        val errCode = resp.optInt("error_code", resp.optInt("errcode", -1))
        android.util.Log.i(
            "KugouClient",
            "mutatePlaylistTrack add=$add list=$playlistId track=$trackId status=$statusCode err=$errCode resp=${resp.toString().take(240)}",
        )
        val ok = statusCode == 1 || (statusCode != 0 && errCode == 0)
        if (ok && !add) hashToFileId.remove("$playlistId|$hashLower")
        return JSONObject()
            .put("status", if (ok) "applied" else "rejected")
            .put("authRevision", authRevision)
    }

    fun renamePlaylist(playlistId: String, title: String): JSONObject {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) throw IllegalStateException("authentication-expired")
        val cleanTitle = title.trim()
        val (enckey, encstr) = KugouCrypto.cloudV4EnckeyAndEncstr(tokens.token)
        val body = JSONObject()
            .put("total_ver", playlistTotalVer[playlistId] ?: 0L)
            .put("listid", playlistId.toLongOrNull() ?: 0L)
            .put("type", 0) // 0=owned/fav, 1=collected
            .put("sort", 0)
            .put("tags", "")
            .put("intro", "")
            .put("name", cleanTitle)
            .put("userid", tokens.userid.toLongOrNull() ?: 0L)
            .put("enckey", enckey)
            .put("encstr", encstr)
            .toString()
        val resp = requestJson(
            method = "POST",
            baseUrl = "https://gateway.kugou.com",
            path = "/cloudlist.service/v4/modify_list",
            body = body,
            encryptType = "android",
        )
        val statusCode = resp.optInt("status", -1)
        val errCode = resp.optInt("error_code", resp.optInt("errcode", -1))
        android.util.Log.i(
            "KugouClient",
            "renamePlaylist list=$playlistId status=$statusCode err=$errCode resp=${resp.toString().take(240)}",
        )
        val ok = statusCode == 1 || (statusCode != 0 && errCode == 0)
        val out = JSONObject()
            .put("status", if (ok) "applied" else "rejected")
            .put("authRevision", authRevision)
        if (ok) {
            out.put("playlist", JSONObject()
                .put("id", playlistId)
                .put("title", cleanTitle)
                .put("ownership", "owned")
                .put("providerId", PROVIDER_ID)
                .put("profileId", PROFILE_ID)
                .put("capabilities", JSONObject()
                    .put("canRename", true)
                    .put("canDelete", true)
                    .put("canAddTracks", true)
                    .put("canRemoveTracks", true)))
        }
        return out
    }

    fun deletePlaylist(playlistId: String): JSONObject =
        deletePlaylistInternal(playlistId, type = 1)

    fun collectPlaylist(playlistId: String, collected: Boolean): JSONObject {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) throw IllegalStateException("authentication-expired")
        if (!collected) return deletePlaylistInternal(playlistId, type = 0)
        val nowSec = System.currentTimeMillis() / 1000L
        val body = JSONObject()
            .put("userid", tokens.userid.toLongOrNull() ?: 0L)
            .put("token", tokens.token)
            .put("total_ver", 0)
            .put("name", "")
            .put("type", 1)
            .put("source", 1)
            .put("is_pri", 0)
            .put("list_create_userid", 0)
            .put("list_create_listid", playlistId.toLongOrNull() ?: 0L)
            .put("list_create_gid", "")
            .put("from_shupinmv", 0)
            .toString()
        val resp = requestJson(
            method = "POST",
            baseUrl = "https://gateway.kugou.com",
            path = "/cloudlist.service/v5/add_list",
            params = mapOf(
                "last_time" to nowSec.toString(),
                "last_area" to "gztx",
                "userid" to tokens.userid,
                "token" to tokens.token,
            ),
            body = body,
            encryptType = "android",
        )
        val statusCode = resp.optInt("status", -1)
        val errCode = resp.optInt("error_code", resp.optInt("errcode", -1))
        val ok = statusCode == 1 || (statusCode != 0 && errCode == 0)
        return JSONObject()
            .put("status", if (ok) "applied" else "rejected")
            .put("authRevision", authRevision)
    }

    private fun deletePlaylistInternal(playlistId: String, type: Int): JSONObject {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) throw IllegalStateException("authentication-expired")
        val nowSec = System.currentTimeMillis() / 1000L
        val dataObj = JSONObject()
            .put("listid", playlistId.toLongOrNull() ?: 0L)
            .put("total_ver", 0)
            .put("type", type)
            .put("userid", tokens.userid.toLongOrNull() ?: 0L)
            .put("token", tokens.token)
        val (aesKey, aesBody) = KugouCrypto.playlistAesEncrypt(dataObj.toString())
        val pHex = KugouCrypto.rsaPkcs1EncryptHex(
            JSONObject()
                .put("aes", aesKey)
                .put("uid", tokens.userid.toLongOrNull() ?: 0L)
                .put("token", tokens.token)
                .toString(),
            useLiteKey = true,
        ).uppercase()
        val rawBytes = requestBytes(
            method = "POST",
            baseUrl = "https://gateway.kugou.com",
            path = "/v2/delete_list",
            params = linkedMapOf(
                "last_area" to "gztx",
                "last_time" to nowSec.toString(),
                "userid" to tokens.userid,
                "token" to tokens.token,
                "clienttime" to nowSec.toString(),
                "key" to KugouCrypto.signParamsKey(nowSec.toString(), KugouCrypto.APP_ID, ""),
                "clientver" to KugouCrypto.CLIENT_VER,
                "appid" to KugouCrypto.APP_ID,
                "p" to pHex,
            ),
            body = aesBody,
            encryptType = "android",
            extraHeaders = mapOf("x-router" to "cloudlist.service.kugou.com"),
            contentType = "text/plain; charset=utf-8",
        )
        val utf8Text = String(rawBytes, Charsets.UTF_8).trim()
        val dec = when {
            utf8Text.startsWith("{") -> utf8Text
            else -> KugouCrypto.playlistAesDecryptBytes(aesKey, rawBytes)
                .ifBlank { KugouCrypto.playlistAesDecrypt(aesKey, utf8Text) }
        }
        val resp = KugouCrypto.parseJsonOrEmpty(dec.ifBlank { utf8Text })
        val statusCode = resp.optInt("status", -1)
        val errCode = resp.optInt("error_code", resp.optInt("errcode", -1))
        android.util.Log.i(
            "KugouClient",
            "deletePlaylist list=$playlistId type=$type status=$statusCode err=$errCode resp=${resp.toString().take(240)}",
        )
        val ok = statusCode == 1 || (statusCode != 0 && errCode == 0)
        return JSONObject()
            .put("status", if (ok) "applied" else "rejected")
            .put("authRevision", authRevision)
    }

    fun recentlyPlayed(): JSONObject {
        val tokens = session.getTokens()
        if (!tokens.isLoggedIn) {
            return JSONObject().put("items", JSONArray()).put("nextCursor", JSONObject.NULL).put("total", 0)
        }
        val dev = session.getDevice()
        val clientTime = System.currentTimeMillis() / 1000L
        val resp = runCatching {
            requestJson(
                method = "GET",
                baseUrl = "https://gateway.kugou.com",
                path = "/playhistory/youth/v1/get_songs",
                params = linkedMapOf(
                    "dfid" to dev.dfid,
                    "mid" to dev.mid,
                    "uuid" to "-",
                    "appid" to KugouCrypto.APP_ID,
                    "clientver" to KugouCrypto.CONCEPT_CLIENT_VER,
                    "clienttime" to clientTime.toString(),
                    "type" to "1",
                    "userid" to tokens.userid,
                    "token" to tokens.token,
                ),
                encryptType = "android",
                clearDefaultParams = true,
                extraHeaders = mapOf(
                    "User-Agent" to "Android16-1070-${KugouCrypto.CONCEPT_CLIENT_VER}-130-0-HistoryFetchProtocol",
                ),
            )
        }.getOrElse {
            val body = JSONObject()
                .put("token", tokens.token)
                .put("userid", tokens.userid)
                .put("source_classify", "app")
                .put("to_subdivide_sr", 1)
                .toString()
            requestJson(
                method = "POST",
                baseUrl = "https://gateway.kugou.com",
                path = "/playhistory/v1/get_songs",
                body = body,
                encryptType = "android",
            )
        }
        val songs = resp.optJSONObject("data")?.optJSONArray("songs") ?: JSONArray()
        data class HistoryEntry(val ot: Long, val track: JSONObject)
        val parsed = mutableListOf<HistoryEntry>()
        for (i in 0 until songs.length()) {
            val s = songs.optJSONObject(i) ?: continue
            val info = s.optJSONObject("info")
            val merged = if (info != null) JSONObject(info.toString()) else JSONObject(s.toString())
            val mxid = s.optLong("mxid", merged.optLong("mixsongid", merged.optLong("album_audio_id", 0L)))
            if (mxid > 0L) {
                merged.put("mixsongid", mxid)
                if (!merged.has("album_audio_id")) merged.put("album_audio_id", mxid)
            }
            val ot = s.optLong("ot", 0L)
            val track = mapCloudTrack(merged)
            parsed += HistoryEntry(ot, track)
        }
        val items = JSONArray()
        parsed.sortedByDescending { it.ot }.forEach { entry ->
            items.put(JSONObject().put("song", entry.track))
        }
        return JSONObject()
            .put("items", items)
            .put("total", items.length())
            .put("nextCursor", JSONObject.NULL)
            .put("authRevision", authRevision)
    }

    fun songDetail(hash: String): JSONObject {
        val search = search(hash, kind = "song", page = 1, limit = 1)
        val first = search.optJSONArray("items")?.optJSONObject(0)
        return first ?: JSONObject()
            .put("id", hash)
            .put("title", hash)
            .put("provider", JSONObject()
                .put("providerId", PROVIDER_ID)
                .put("profileId", PROFILE_ID)
                .put("trackId", hash))
    }

    fun lyrics(hash: String): JSONObject {
        val key = hash.trim().lowercase(Locale.ROOT)
        if (key.isBlank()) return emptyLyricsJson(hash)
        synchronized(lyricsCache) {
            lyricsCache[key]?.let { return JSONObject(it.toString()) }
        }
        val meta = trackMetaCache[key]
        val activeTrack = runCatching { KugouRuntime.player.findTrackByHash(key) }.getOrNull()
        val durationMs = activeTrack?.optLong("durationMs", 0L)?.takeIf { it > 0L } ?: 0L
        val titleHint = meta?.title?.takeIf(String::isNotBlank)
            ?: activeTrack?.optString("title")?.takeIf(String::isNotBlank).orEmpty()
        val artistHint = activeTrack?.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
        val keywordHint = listOf(artistHint, titleHint).filter(String::isNotBlank).joinToString(" - ")

        // Search by hash first (without Android auth/signature noise that can drop candidates),
        // then fall back to keyword + duration if hash-only returns empty.
        var candidates = searchLyricCandidates(
            hash = key,
            durationMs = durationMs,
            keyword = "",
        )
        if (candidates.length() == 0 && titleHint.isNotBlank()) {
            candidates = searchLyricCandidates(
                hash = "",
                durationMs = durationMs,
                keyword = keywordHint.ifBlank { titleHint },
            )
        }
        val candidateList = mutableListOf<JSONObject>()
        for (i in 0 until candidates.length()) {
            candidates.optJSONObject(i)?.let { candidateList += it }
        }
        if (candidateList.isEmpty() && titleHint.isNotBlank()) {
            candidates = searchLyricCandidates(
                hash = "",
                durationMs = durationMs,
                keyword = keywordHint.ifBlank { titleHint },
            )
            for (i in 0 until candidates.length()) {
                candidates.optJSONObject(i)?.let { candidateList += it }
            }
        }
        if (candidateList.isEmpty()) {
            android.util.Log.w("KugouLyrics", "no lyric candidate hash=$key kw='$keywordHint'")
            return emptyLyricsJson(hash)
        }

        // Rank by score descending, breaking ties by closest duration match.
        val ranked = candidateList
            .filter { it.optString("id").isNotBlank() && it.optString("accesskey").isNotBlank() }
            .sortedWith(
                compareByDescending<JSONObject> { it.optInt("score", 0) }
                    .thenBy { cand ->
                        val cd = cand.optLong("duration", 0L)
                        if (durationMs > 0L && cd > 0L) kotlin.math.abs(cd - durationMs) else Long.MAX_VALUE
                    },
            )
        if (ranked.isEmpty()) return emptyLyricsJson(hash)

        // Prefer KRC so word-by-word timing, translation, and romanization are all available.
        // Check up to 3 top candidates if the first one lacks translations.
        var bestResult = emptyLyricsJson(hash)
        var bestLines = 0
        var bestTrans = 0
        for (cand in ranked.take(3)) {
            val id = cand.optString("id")
            val accesskey = cand.optString("accesskey")
            var attempt = fetchAndParseLyric(hash, id, accesskey, fmt = "krc")
            if ((attempt.optJSONArray("lines")?.length() ?: 0) == 0) {
                attempt = fetchAndParseLyric(hash, id, accesskey, fmt = "lrc")
            }
            val linesArr = attempt.optJSONArray("lines") ?: continue
            val lc = linesArr.length()
            if (lc == 0) continue
            var tc = 0
            for (i in 0 until lc) {
                if (linesArr.optJSONObject(i)?.optString("translation").orEmpty().isNotBlank()) tc++
            }
            if (bestLines == 0 || tc > bestTrans) {
                bestResult = attempt
                bestLines = lc
                bestTrans = tc
            }
            if (bestTrans > 0) break
        }
        val result = bestResult
        val lineCount = bestLines
        if (lineCount > 0) {
            var romaCount = 0
            result.optJSONArray("lines")?.let { arr ->
                for (i in 0 until arr.length()) {
                    if (arr.optJSONObject(i)?.optString("romanization").orEmpty().isNotBlank()) romaCount++
                }
            }
            android.util.Log.i(
                "KugouLyrics",
                "loaded hash=$key mode=${result.optString("syncMode")} lines=$lineCount trans=$bestTrans roma=$romaCount",
            )
            synchronized(lyricsCache) { lyricsCache[key] = result }
        } else {
            android.util.Log.w("KugouLyrics", "empty lyric after decode hash=$key")
        }
        return result
    }

    private fun searchLyricCandidates(hash: String, durationMs: Long, keyword: String): JSONArray {
        // Primary: unsigned /search endpoint (verified live; /v1/search without signature returns empty 200!).
        val params = linkedMapOf(
            "ver" to "1",
            "man" to "yes",
            "client" to "pc",
        )
        if (hash.isNotBlank()) params["hash"] = hash
        if (durationMs > 0L) params["duration"] = durationMs.toString()
        if (keyword.isNotBlank()) params["keyword"] = keyword
        val resp = runCatching {
            requestJson(
                method = "GET",
                baseUrl = "https://lyrics.kugou.com",
                path = "/search",
                params = params,
                encryptType = "none",
                clearDefaultParams = true,
                cookieOverride = "",
            )
        }.onFailure { err ->
            android.util.Log.w("KugouLyrics", "/search error hash=$hash kw='$keyword': ${err.message}")
        }.getOrNull()
        resp?.optJSONArray("candidates")?.takeIf { it.length() > 0 }?.let { return it }

        // Fallback 1: retry /search without duration constraint (some tracks have mismatched durations).
        if (durationMs > 0L && (hash.isNotBlank() || keyword.isNotBlank())) {
            val noDurParams = LinkedHashMap(params).apply { remove("duration") }
            val noDurResp = runCatching {
                requestJson(
                    method = "GET",
                    baseUrl = "https://lyrics.kugou.com",
                    path = "/search",
                    params = noDurParams,
                    encryptType = "none",
                    clearDefaultParams = true,
                    cookieOverride = "",
                )
            }.getOrNull()
            noDurResp?.optJSONArray("candidates")?.takeIf { it.length() > 0 }?.let { return it }
        }

        // Fallback 2: signed /v1/search matching md3Music/search_more.rs.
        val v1Params = linkedMapOf(
            "album_audio_id" to (trackMetaCache[hash]?.albumAudioId ?: 0L).toString(),
            "duration" to durationMs.toString(),
            "hash" to hash,
            "keyword" to keyword,
            "lrctxt" to "1",
            "man" to "yes",
        )
        val v1Resp = runCatching {
            requestJson(
                method = "GET",
                baseUrl = "https://lyrics.kugou.com",
                path = "/v1/search",
                params = v1Params,
                encryptType = "android",
            )
        }.onFailure { err ->
            android.util.Log.w("KugouLyrics", "/v1/search error hash=$hash kw='$keyword': ${err.message}")
        }.getOrNull()
        return v1Resp?.optJSONArray("candidates") ?: JSONArray()
    }

    private fun fetchAndParseLyric(songId: String, id: String, accesskey: String, fmt: String): JSONObject {
        val dlResp = runCatching {
            requestJson(
                method = "GET",
                baseUrl = "https://lyrics.kugou.com",
                path = "/download",
                params = mapOf(
                    "ver" to "1",
                    "client" to "android",
                    "id" to id,
                    "accesskey" to accesskey,
                    "fmt" to fmt,
                    "charset" to "utf8",
                ),
                encryptType = "none",
                clearDefaultParams = true,
                cookieOverride = "",
            )
        }.onFailure { err ->
            android.util.Log.w("KugouLyrics", "download error fmt=$fmt id=$id: ${err.message}")
        }.getOrNull() ?: return emptyLyricsJson(songId)
        val content = dlResp.optString("content")
        if (content.isBlank()) return emptyLyricsJson(songId)
        val contentType = dlResp.opt("contenttype")?.toString()?.trim()?.toIntOrNull()
        val decoded = decodeKugouLyricContent(content, fmt, contentType)
        if (decoded.isBlank()) return emptyLyricsJson(songId)
        return if (fmt == "krc" && decoded.contains(Regex("""\[\d+,\d+]"""))) {
            parseKrcToCoreJson(songId, decoded)
        } else {
            parseLrcToCoreJson(songId, decoded)
        }
    }

    private fun emptyLyricsJson(songId: String): JSONObject = JSONObject()
        .put("songId", songId)
        .put("syncMode", "unsynchronized")
        .put("metadata", JSONObject().put("offsetMs", 0))
        .put("lines", JSONArray())

    private fun parseLrcToCoreJson(songId: String, rawLrc: String): JSONObject {
        val lineRegex = Regex("""\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?](.*)""")
        val parsed = mutableListOf<Pair<Long, String>>()
        rawLrc.lineSequence().forEach { raw ->
            val match = lineRegex.matchEntire(raw.trim()) ?: return@forEach
            val min = match.groupValues[1].toLongOrNull() ?: 0L
            val sec = match.groupValues[2].toLongOrNull() ?: 0L
            val fracRaw = match.groupValues[3]
            val ms = when (fracRaw.length) {
                0 -> 0L
                1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                else -> fracRaw.take(3).toLongOrNull() ?: 0L
            }
            val text = match.groupValues[4].trim()
            if (text.isNotEmpty()) parsed += (min * 60_000L + sec * 1_000L + ms) to text
        }
        val lines = JSONArray()
        parsed.forEachIndexed { idx, (startMs, text) ->
            val endMs = parsed.getOrNull(idx + 1)?.first
            lines.put(
                JSONObject()
                    .put("startMs", startMs)
                    .put("endMs", endMs ?: JSONObject.NULL)
                    .put("text", text)
                    .put("translation", "")
                    .put("romanization", "")
                    .put("words", JSONArray()),
            )
        }
        return JSONObject()
            .put("songId", songId)
            .put("syncMode", if (lines.length() > 0) "line" else "unsynchronized")
            .put("metadata", JSONObject().put("offsetMs", 0))
            .put("lines", lines)
    }

    fun shareSong(hash: String): JSONObject {
        val song = runCatching { songDetail(hash) }.getOrNull() ?: JSONObject()
        val title = song.optString("title").ifBlank { trackMetaCache[hash.trim().lowercase(Locale.ROOT)]?.title.orEmpty() }
            .ifBlank { hash }
        val mixId = resolveMixSongId(hash)
        if (mixId.isBlank() || mixId == "0") {
            throw org.yaqmc.android.nativeui.CoreFailure("native.share.public", "该歌曲暂无公开分享链接")
        }
        return JSONObject()
            .put("providerId", PROVIDER_ID)
            .put("profileId", PROFILE_ID)
            .put("entityKind", "song")
            .put("entityId", hash)
            .put("title", title)
            .put("canonicalHttpsUrl", "https://www.kugou.com/mixsong/$mixId.html")
    }

    fun comments(mixsongid: String, sort: String = "hot", limit: Int = 20, cursor: String? = null): JSONObject {
        val resolvedMixId = resolveMixSongId(mixsongid)
        if (resolvedMixId.isBlank()) {
            android.util.Log.w("KugouClient", "comments: could not resolve mixsongid for '$mixsongid'")
            return JSONObject()
                .put("items", JSONArray())
                .put("total", 0)
                .put("nextCursor", JSONObject.NULL)
                .put("writesSupported", false)
                .put("repliesSupported", false)
                .put("supportedSorts", JSONArray().put("hot").put("new"))
        }
        val page = cursor?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val pageSize = limit.coerceIn(1, 50)
        val resp = requestJson(
            method = "POST",
            baseUrl = "https://gateway.kugou.com",
            path = "/mcomment/v1/cmtlist",
            params = linkedMapOf(
                "mixsongid" to resolvedMixId,
                "need_show_image" to "1",
                "p" to page.toString(),
                "pagesize" to pageSize.toString(),
                "show_classify" to "1",
                "show_hotword_list" to "1",
                "extdata" to "0",
                "code" to "fc4be23b4e972707f36b8a828a93ba8a",
            ),
            encryptType = "android",
        )
        val root = resp.optJSONObject("data") ?: resp
        val rawList = if (sort == "new") {
            root.optJSONArray("list") ?: resp.optJSONArray("list")
        } else {
            root.optJSONArray("weight_list")?.takeIf { it.length() > 0 }
                ?: resp.optJSONArray("weight_list")?.takeIf { it.length() > 0 }
                ?: root.optJSONArray("list")
                ?: resp.optJSONArray("list")
        }
        val list = rawList ?: JSONArray()
        android.util.Log.i(
            "KugouClient",
            "comments mxid=$resolvedMixId sort=$sort p=$page count=${list.length()} total=${root.optInt("count", resp.optInt("count", -1))} status=${resp.optInt("status", -1)}",
        )
        val out = JSONArray()
        val mappedRows = mutableListOf<JSONObject>()
        for (i in 0 until list.length()) {
            val c = list.optJSONObject(i) ?: continue
            val likeObj = c.optJSONObject("like")
            val likedCount = likeObj?.optLong("count", 0L) ?: c.optLong("likedCount", 0L)
            val isLiked = likeObj?.optBoolean("is_like", false) ?: false
            val addTimeRaw = c.optString("addtime")
            val timeMs = parseKugouDateMs(addTimeRaw)
                ?: c.optLong("addtime", 0L).let { if (it in 1L..9_999_999_999L) it * 1000L else it }
            val location = c.optString("user_ip_location")
                .ifBlank { c.optString("location") }
                .ifBlank { c.optJSONObject("user_info")?.optString("location").orEmpty() }
            mappedRows += JSONObject()
                .put("id", c.opt("id")?.toString().orEmpty().ifBlank { "$resolvedMixId-$page-$i" })
                .put("author", c.optString("user_name").ifBlank { c.optString("nickname") })
                .put("avatarUrl", normalizeArtworkUrl(c.optString("user_pic").ifBlank { c.optString("avatar") }, "100"))
                .put("content", c.optString("content"))
                .put("likedCount", likedCount)
                .put("isLiked", isLiked)
                .put("timeMs", timeMs)
                .put("location", location)
                .put("replyCount", c.optInt("reply_num", 0))
        }
        if (sort == "new") {
            mappedRows.sortByDescending { it.optLong("timeMs", 0L) }
        }
        mappedRows.forEach { out.put(it) }
        val total = root.optInt("count", resp.optInt("count", out.length()))
        val hasMore = page * pageSize < total && out.length() > 0
        return JSONObject()
            .put("items", out)
            .put("total", total)
            .put("nextCursor", if (hasMore) (page + 1).toString() else JSONObject.NULL)
            .put("writesSupported", false)
            .put("repliesSupported", false)
            .put("supportedSorts", JSONArray().put("hot").put("new"))
    }

    // -------------------------------------------------------------------------
    // Mapping Helpers
    // -------------------------------------------------------------------------

    private fun mapSearchTrack(song: JSONObject): JSONObject {
        val hash = song.optString("FileHash").ifBlank { song.optString("HQFileHash") }.ifBlank { song.optString("hash") }
        val mixId = song.optLong("MixSongID", song.optLong("Audioid", 0L))
        val albumId = song.optString("AlbumID").ifBlank { song.optString("album_id") }
        val albumName = song.optString("AlbumName").ifBlank { song.optString("album_name") }
        val title = stripEm(song.optString("SongName").ifBlank { song.optString("FileName") })
        val singer = stripEm(song.optString("SingerName"))
        val durationMs = song.optLong("Duration", 0L) * 1000L
        val cover = normalizeArtworkUrl(song.optString("Image"), "400")
        return buildTrackJson(
            hash = hash,
            title = title,
            artist = singer,
            albumId = albumId,
            albumTitle = albumName,
            coverUrl = cover,
            durationMs = durationMs,
            mixSongId = mixId,
            albumAudioId = song.optLong("AlbumAudioID", mixId),
        )
    }

    private fun mapCloudTrack(song: JSONObject): JSONObject {
        val hash = song.optString("hash").ifBlank { song.optString("FileHash") }
        val mixId = song.optLong("mixsongid", song.optLong("album_audio_id", song.optLong("audio_id", 0L)))
        val nameRaw = song.optString("name").ifBlank { song.optString("filename") }
        val (artist, title) = splitDashTitle(nameRaw)
        val durationMs = song.optLong("timelen", song.optLong("duration", 0L)).let { if (it > 10_000L) it else it * 1000L }
        val cover = normalizeArtworkUrl(song.optString("cover"), "400")
        return buildTrackJson(
            hash = hash,
            title = title,
            artist = song.optString("singer_name").ifBlank { song.optString("singername") }.ifBlank { artist },
            albumId = song.optString("album_id"),
            albumTitle = song.optString("album_name"),
            coverUrl = cover,
            durationMs = durationMs,
            mixSongId = mixId,
            albumAudioId = song.optLong("album_audio_id", mixId),
        )
    }

    private fun buildTrackJson(
        hash: String,
        title: String,
        artist: String,
        albumId: String,
        albumTitle: String,
        coverUrl: String,
        durationMs: Long,
        mixSongId: Long,
        albumAudioId: Long,
    ): JSONObject {
        val hashLower = hash.trim().lowercase(Locale.ROOT)
        if (hashLower.isNotBlank()) {
            trackMetaCache[hashLower] = CachedTrackMeta(
                hash = hash.trim(),
                title = title,
                albumId = albumId.toLongOrNull() ?: 0L,
                mixSongId = mixSongId,
                albumAudioId = albumAudioId,
            )
        }
        val artists = JSONArray()
        artist.split("、", "/", ",").map(String::trim).filter(String::isNotBlank).forEach { name ->
            artists.put(JSONObject().put("id", "").put("name", name))
        }
        return JSONObject()
            .put("id", hash)
            .put("title", title)
            .put("artists", artists)
            .put("album", JSONObject().put("id", albumId).put("title", albumTitle))
            .put("durationMs", durationMs.coerceAtLeast(0L))
            .put("isFavorite", hashLower in favoriteHashes)
            .put("artwork", if (coverUrl.isNotBlank()) JSONObject().put("src", coverUrl) else JSONObject.NULL)
            .put("provider", JSONObject()
                .put("providerId", PROVIDER_ID)
                .put("profileId", PROFILE_ID)
                .put("trackId", hash)
                .put("numericId", mixSongId)
                .put("albumId", albumId)
                .put("albumAudioId", albumAudioId))
    }

    private fun mapArtistItem(obj: JSONObject): JSONObject {
        val cover = normalizeArtworkUrl(obj.optString("Avatar"), "240")
        return JSONObject()
            .put("kind", "artist")
            .put("id", obj.optString("AuthorId").ifBlank { obj.optString("id") })
            .put("title", stripEm(obj.optString("AuthorName")))
            .put("cover", cover)
            .put("artwork", if (cover.isNotBlank()) JSONObject().put("src", cover) else JSONObject.NULL)
            .put("providerId", PROVIDER_ID)
            .put("profileId", PROFILE_ID)
    }

    private fun mapAlbumItem(obj: JSONObject): JSONObject {
        val cover = normalizeArtworkUrl(obj.optString("img"), "240")
        return JSONObject()
            .put("kind", "album")
            .put("id", obj.optString("albumid").ifBlank { obj.optString("AlbumID") })
            .put("title", stripEm(obj.optString("albumname").ifBlank { obj.optString("AlbumName") }))
            .put("subtitle", stripEm(obj.optString("singer").ifBlank { obj.optString("SingerName") }))
            .put("cover", cover)
            .put("artwork", if (cover.isNotBlank()) JSONObject().put("src", cover) else JSONObject.NULL)
            .put("providerId", PROVIDER_ID)
            .put("profileId", PROFILE_ID)
    }

    private fun mapPlaylistItem(obj: JSONObject): JSONObject {
        val cover = normalizeArtworkUrl(obj.optString("img"), "240")
        return JSONObject()
            .put("kind", "playlist")
            .put("id", obj.optString("specialid").ifBlank { obj.optString("gid") })
            .put("title", stripEm(obj.optString("specialname")))
            .put("subtitle", stripEm(obj.optString("nickname")))
            .put("cover", cover)
            .put("artwork", if (cover.isNotBlank()) JSONObject().put("src", cover) else JSONObject.NULL)
            .put("providerId", PROVIDER_ID)
            .put("profileId", PROFILE_ID)
    }

    // -------------------------------------------------------------------------
    // HTTP Transport & Signing
    // -------------------------------------------------------------------------

    private fun requestJson(
        method: String,
        baseUrl: String,
        path: String,
        params: Map<String, String> = emptyMap(),
        body: String = "",
        encryptType: String = "android",
        clearDefaultParams: Boolean = false,
        cookieOverride: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        skipAuthParams: Boolean = false,
    ): JSONObject {
        val raw = requestRaw(
            method, baseUrl, path, params, body, encryptType, clearDefaultParams,
            cookieOverride, extraHeaders, skipAuthParams = skipAuthParams,
        )
        return KugouCrypto.parseJsonOrEmpty(raw)
    }

    private fun requestRaw(
        method: String,
        baseUrl: String,
        path: String,
        params: Map<String, String> = emptyMap(),
        body: String = "",
        encryptType: String = "android",
        clearDefaultParams: Boolean = false,
        cookieOverride: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        contentType: String = "application/json; charset=utf-8",
        skipAuthParams: Boolean = false,
    ): String = String(
        requestBytes(
            method, baseUrl, path, params, body, encryptType, clearDefaultParams,
            cookieOverride, extraHeaders, contentType, skipAuthParams,
        ),
        Charsets.UTF_8,
    )

    private fun requestBytes(
        method: String,
        baseUrl: String,
        path: String,
        params: Map<String, String> = emptyMap(),
        body: String = "",
        encryptType: String = "android",
        clearDefaultParams: Boolean = false,
        cookieOverride: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        contentType: String = "application/json; charset=utf-8",
        skipAuthParams: Boolean = false,
    ): ByteArray {
        val dev = session.getDevice()
        val tokens = session.getTokens()
        val nowSecs = (System.currentTimeMillis() / 1000L).toString()

        val allParams = linkedMapOf<String, String>()
        if (!clearDefaultParams && encryptType != "none") {
            allParams["dfid"] = dev.dfid
            allParams["mid"] = dev.mid
            allParams["uuid"] = "-"
            allParams["appid"] = KugouCrypto.APP_ID
            allParams["clientver"] = KugouCrypto.CLIENT_VER
            allParams["clienttime"] = nowSecs
            if (!skipAuthParams) {
                if (tokens.userid.isNotBlank()) allParams["userid"] = tokens.userid
                if (tokens.token.isNotBlank()) allParams["token"] = tokens.token
            }
        }
        allParams.putAll(params)
        when (encryptType) {
            "android" -> allParams["signature"] = KugouCrypto.signatureAndroidParams(allParams, body)
            "web" -> allParams["signature"] = KugouCrypto.signatureWebParams(allParams, body)
        }

        val query = allParams.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val fullUrl = if (query.isNotEmpty()) "$baseUrl$path?$query" else "$baseUrl$path"
        val reqBuilder = Request.Builder()
            .url(fullUrl)
            .header("User-Agent", "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi")
            .header("dfid", dev.dfid)
            .header("mid", dev.mid)
            .header("clienttime", allParams["clienttime"] ?: nowSecs)
            .header("kg-rc", "1")
            .header("kg-thash", "5d816a0")
            .header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
            .header("Cookie", cookieOverride ?: session.cookieHeader())
            .header("Accept", "application/json")
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
        if (method.equals("POST", ignoreCase = true)) {
            reqBuilder.post(body.toByteArray(Charsets.UTF_8).toRequestBody(contentType.toMediaTypeOrNull()))
        } else {
            reqBuilder.get()
        }
        return sharedHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            resp.body?.bytes() ?: ByteArray(0)
        }
    }

    companion object {
        const val PROVIDER_ID = "kugou"
        const val PROFILE_ID = "default"

        private val KRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)](.*)$""")
        private val KRC_WORD_REGEX = Regex("""<(-?\d+),(-?\d+)(?:,-?\d+)?>([^<]*)""")
        private val KRC_META_REGEX = Regex("""^\[[A-Za-z][A-Za-z0-9]*:""")
        private val KRC_LANGUAGE_REGEX = Regex("""\[language:([^\]]*)]""")

        /**
         * Decodes KuGou lyric download payload matching `md3Music/lyric.rs`:
         * `contenttype == 0` (or `krc1` binary magic) must go through XOR + zlib KRC inflate.
         */
        internal fun decodeKugouLyricContent(content: String, fmt: String, contentType: Int?): String {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) return ""
            val isBinaryKrc = fmt.equals("krc", ignoreCase = true) && (contentType == null || contentType == 0)
            if (isBinaryKrc) {
                val inflated = KugouCrypto.decodeKrc(trimmed)
                if (inflated.isNotBlank()) return inflated
            }
            val b64Bytes = runCatching { java.util.Base64.getMimeDecoder().decode(trimmed) }.getOrNull()
            if (b64Bytes != null && b64Bytes.size >= 4 &&
                b64Bytes[0] == 'k'.code.toByte() && b64Bytes[1] == 'r'.code.toByte() &&
                b64Bytes[2] == 'c'.code.toByte() && b64Bytes[3] == '1'.code.toByte()
            ) {
                val inflated = KugouCrypto.decodeKrc(trimmed)
                if (inflated.isNotBlank()) return inflated
            }
            return b64Bytes?.let { String(it, Charsets.UTF_8) }.orEmpty()
        }

        /**
         * Parses decoded KuGou KRC lyrics including word-by-word timing and
         * `[language:<base64>]` translations (`type == 1`) & romanizations (`type == 0`).
         */
        internal fun parseKrcToCoreJson(songId: String, krcText: String): JSONObject {
            data class RawKrcLine(
                val startMs: Long,
                val durationMs: Long,
                val text: String,
                val words: JSONArray,
                var translation: String = "",
                var romanization: String = "",
            )

            val rawLines = mutableListOf<RawKrcLine>()
            var hasWords = false
            krcText.lineSequence().forEach { lineRaw ->
                val line = lineRaw.trim()
                if (line.isEmpty() || KRC_META_REGEX.containsMatchIn(line)) return@forEach
                val match = KRC_LINE_REGEX.matchEntire(line) ?: return@forEach
                val startMs = match.groupValues[1].toLongOrNull() ?: return@forEach
                val durMs = match.groupValues[2].toLongOrNull() ?: 0L
                val rest = match.groupValues[3]
                val words = JSONArray()
                val textBuilder = StringBuilder()
                val matches = KRC_WORD_REGEX.findAll(rest).toList()
                if (matches.isNotEmpty()) {
                    hasWords = true
                    matches.forEach { w ->
                        val offset = w.groupValues[1].toLongOrNull() ?: 0L
                        val wd = w.groupValues[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        val wt = w.groupValues[3]
                        textBuilder.append(wt)
                        if (wt.isNotEmpty()) {
                            val ws = (startMs + offset).coerceAtLeast(0L)
                            words.put(JSONObject().put("startMs", ws).put("endMs", ws + wd).put("text", wt))
                        }
                    }
                } else {
                    textBuilder.append(rest.replace(Regex("""<[^>]*>"""), ""))
                }
                rawLines += RawKrcLine(startMs, durMs, textBuilder.toString().trim(), words)
            }

            // Parse [language:<base64>] JSON for translation (type==1) and romanization (type==0).
            val langRaw = KRC_LANGUAGE_REGEX.find(krcText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (langRaw.isNotEmpty() && rawLines.isNotEmpty()) {
                val padded = langRaw + "=".repeat((4 - langRaw.length % 4) % 4)
                val langJson = runCatching {
                    JSONObject(String(java.util.Base64.getMimeDecoder().decode(padded), Charsets.UTF_8))
                }.getOrNull()
                val entries = langJson?.optJSONArray("content")
                if (entries != null) {
                    val nonBlankIndices = rawLines.indices.filter { rawLines[it].text.isNotEmpty() }
                    for (i in 0 until entries.length()) {
                        val entry = entries.optJSONObject(i) ?: continue
                        val type = entry.optInt("type", -1)
                        val lc = entry.optJSONArray("lyricContent") ?: continue
                        if (lc.length() == 0) continue

                        val targetIndices: List<Int> = when {
                            lc.length() == rawLines.size -> rawLines.indices.toList()
                            lc.length() == nonBlankIndices.size -> nonBlankIndices
                            else -> continue
                        }
                        for (j in targetIndices.indices) {
                            val parts = lc.optJSONArray(j) ?: continue
                            val tokens = buildList {
                                for (k in 0 until parts.length()) {
                                    val t = parts.optString(k)
                                    if (t.isNotEmpty()) add(t)
                                }
                            }
                            if (tokens.isEmpty()) continue
                            val row = rawLines[targetIndices[j]]
                            when (type) {
                                1 -> {
                                    if (row.translation.isBlank()) {
                                        row.translation = tokens.joinToString("").trim()
                                    }
                                }
                                0 -> {
                                    val joinedRaw = tokens.joinToString("").trim()
                                    val looksLikeChineseTranslation =
                                        joinedRaw.any { it.code in 0x4E00..0x9FFF } &&
                                            joinedRaw.none { it.code in 0x3040..0x30FF }
                                    if (looksLikeChineseTranslation && row.translation.isBlank()) {
                                        row.translation = joinedRaw
                                    } else if (row.romanization.isBlank()) {
                                        val isLatinSyllables = tokens.size > 1 && tokens.all { tok ->
                                            tok.none { ch -> ch.code in 0x2E80..0x9FFF || ch.code in 0xAC00..0xD7AF }
                                        }
                                        row.romanization = if (isLatinSyllables) {
                                            tokens.joinToString(" ").replace(Regex("""\s+"""), " ").trim()
                                        } else {
                                            joinedRaw
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val nonEmpty = rawLines.filter { it.text.isNotEmpty() }
            val lines = JSONArray()
            nonEmpty.forEachIndexed { idx, row ->
                val endMs = if (row.durationMs > 0L) row.startMs + row.durationMs
                else nonEmpty.getOrNull(idx + 1)?.startMs
                lines.put(
                    JSONObject()
                        .put("startMs", row.startMs)
                        .put("endMs", endMs ?: JSONObject.NULL)
                        .put("text", row.text)
                        .put("translation", row.translation)
                        .put("romanization", row.romanization)
                        .put("words", row.words),
                )
            }
            val syncMode = when {
                hasWords && lines.length() > 0 -> "word"
                lines.length() > 0 -> "line"
                else -> "unsynchronized"
            }
            return JSONObject()
                .put("songId", songId)
                .put("syncMode", syncMode)
                .put("metadata", JSONObject().put("offsetMs", 0))
                .put("lines", lines)
        }

        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
                .retryOnConnectionFailure(true)
                .build()
        }

        private val V6_QUALITIES = listOf(
            "128", "320", "flac", "high", "multitrack", "viper_atmos", "viper_tape", "viper_clear", "super",
        )

        fun mapYaqmcQualityToKugou(quality: String): String = when (quality) {
            "standard" -> "128"
            "high" -> "320"
            "lossless" -> "flac"
            "hi-res" -> "high"
            "master" -> "viper_tape"
            else -> "320" // automatic defaults to crisp 320 kbps
        }

        fun mapKugouQualityToYaqmc(kugouQuality: String): String = when (kugouQuality.lowercase(Locale.ROOT)) {
            "128" -> "standard"
            "320" -> "high"
            "flac" -> "lossless"
            "high" -> "hi-res"
            "viper_tape", "viper_clear", "viper_atmos", "super", "multitrack" -> "master"
            else -> "automatic"
        }

        fun qualityFromBitrate(data: JSONObject, fallback: String): String {
            val kbps = estimateBitrateKbps(data)
            if (kbps <= 0) return fallback
            val ext = data.optString("extName").ifBlank { data.optString("extname") }.lowercase(Locale.ROOT)
            if (ext in setOf("ogg", "mp3", "aac", "m4a", "wma")) {
                return if (kbps <= 200) "128" else "320"
            }
            return when {
                kbps <= 200 -> "128"
                kbps <= 500 -> "320"
                kbps > 1500 -> "high"
                else -> "flac"
            }
        }

        private fun estimateBitrateKbps(data: JSONObject): Int {
            val size = data.optDouble("fileSize", data.optDouble("file_size", 0.0))
            val sec = data.optDouble("timeLength", data.optDouble("time_length", 0.0))
            if (size > 0.0 && sec > 0.0) return ((size * 8.0 / sec) / 1000.0).toInt()
            val br = data.optDouble("bitRate", data.optDouble("bit_rate", 0.0))
            return when {
                br <= 0.0 -> 0
                br < 1000.0 -> br.toInt()
                else -> (br / 1000.0).toInt()
            }
        }

        private fun mapYouthVipError(code: Int, status: Int): String = when (code) {
            20017 -> "登录已过期，请重新登录"
            20028 -> "需要安全验证，请在酷狗概念版官方 App 完成后重试"
            131001 -> "今日已领取畅听 VIP"
            20030, 297002 -> "今日已升级为概念版 VIP"
            else -> "签到失败（code=$code, status=$status）"
        }

        private fun mapAuthError(code: Int): String = when (code) {
            34175 -> "验证码错误或已过期"
            20028 -> "需要安全验证，请先使用扫码登录或在官方 App 验证"
            20017 -> "登录状态已失效"
            else -> "登录失败（code=$code）"
        }

        private fun maskUserId(uid: String): String =
            if (uid.length <= 4) uid else "${uid.take(2)}****${uid.takeLast(2)}"

        private fun normalizeArtworkUrl(raw: String, size: String): String {
            val clean = raw.trim().replace("{size}", size)
            return when {
                clean.startsWith("http://") -> "https://${clean.removePrefix("http://")}"
                clean.startsWith("//") -> "https:$clean"
                else -> clean
            }
        }

        private fun stripEm(s: String): String =
            s.replace("<em>", "").replace("</em>", "").trim()

        private fun splitDashTitle(raw: String): Pair<String, String> {
            val clean = stripEm(raw).replace(Regex("""\.(mp3|flac|wav|ogg|m4a|aac|ape)$""", RegexOption.IGNORE_CASE), "").trim()
            val idx = clean.indexOf(" - ")
            return if (idx > 0) {
                clean.substring(0, idx).trim() to clean.substring(idx + 3).trim()
            } else {
                "" to clean
            }
        }

        private fun formatDay(epochSecs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
            fmt.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
            return fmt.format(Date(epochSecs * 1000L))
        }

        private fun getLocalTodaySecs(): Long = System.currentTimeMillis() / 1000L

        private fun parseKugouDateMs(raw: String): Long? {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.startsWith("0000")) return null
            return runCatching {
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                fmt.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
                fmt.parse(clean)?.time
            }.getOrNull()
        }
    }
}
