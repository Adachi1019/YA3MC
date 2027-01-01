package org.yaqmc.android.netease

import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal data class NeteaseHttpResult(
    val status: Int,
    val body: JSONObject,
    val setCookies: List<String>,
)

internal data class NeteaseLoginInfo(
    val loggedIn: Boolean,
    val userId: String = "",
    val nickname: String = "",
    val avatar: String = "",
    val vipType: Int = 0,
    val vipLevel: String = "none",
    val isVip: Boolean = false,
    val isSvip: Boolean = false,
    val vipLabel: String = "无VIP",
    val vipExpireMs: Long? = null,
    val pendingProfile: Boolean = false,
)

internal data class NeteaseResolvedUrl(
    val url: String?,
    val playable: Boolean,
    val trial: Boolean,
    val requestedQuality: String,
    val resolvedQuality: String,
    val level: String,
    val format: String,
    val br: Long,
    val code: Int,
    val fee: Int,
    val message: String,
    val capabilities: JSONArray,
)

/**
 * Native Kotlin NetEase Cloud Music API client.
 * Protocol, crypto, VIP detection, like verification, QR login and listening record scrobbling
 * are ported from Folia-Android (`src/nativeBridge/api/netease.js`, `eapi.js`, `weapi.js`,
 * `android/netease/listeningRecord.js`).
 */
internal class NeteaseClient(
    val session: NeteaseSessionStore,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    @Volatile var cachedLogin: NeteaseLoginInfo = NeteaseLoginInfo(loggedIn = false)
        private set
    @Volatile var authRevision: Long = 1L
        private set
    @Volatile var preferredQuality: String = "automatic"
    @Volatile var lastScrobbleStatus: String = "waiting"
    @Volatile var lastScrobbleError: String = ""

    private var qrKey: String = ""
    private var qrAttemptId: String = ""
    private var qrState: String = "guest"
    private var qrImageDataUri: String = ""
    private var qrExpiresAtMs: Long? = null
    private var qrUpstreamCode: Int? = null
    private var likedCacheIds: Set<String> = emptySet()
    private var likedCacheRev: Long = -1L
    private var likedPlaylistId: String = ""
    private var likedPlaylistIdRev: Long = -1L
    private data class CachedPlaylistDetail(
        val playlistId: String,
        val authRevision: Long,
        val fetchedAtMs: Long,
        val playlist: JSONObject,
        val rawTracks: JSONArray,
        val allIds: List<Long>,
    )
    private val playlistDetailCache = java.util.concurrent.ConcurrentHashMap<String, CachedPlaylistDetail>()

    private fun buildEapiHeader(
        parsed: Map<String, String>,
        headerOverrides: Map<String, String> = emptyMap(),
    ): JSONObject {
        val state = session.eapiState()
        val now = System.currentTimeMillis()
        val reqRand = (0..999).random().toString().padStart(4, '0')
        val header = JSONObject().apply {
            put("osver", headerOverrides["osver"] ?: parsed["osver"] ?: "16.2")
            put("deviceId", headerOverrides["deviceId"] ?: parsed["deviceId"] ?: state.deviceId)
            put("appver", headerOverrides["appver"] ?: parsed["appver"] ?: "9.0.90")
            put("versioncode", headerOverrides["versioncode"] ?: parsed["versioncode"] ?: "140")
            put("mobilename", headerOverrides["mobilename"] ?: parsed["mobilename"] ?: "")
            put("buildver", headerOverrides["buildver"] ?: parsed["buildver"] ?: (now / 1000).toString())
            put("resolution", headerOverrides["resolution"] ?: parsed["resolution"] ?: "1920x1080")
            put("__csrf", parsed["__csrf"].orEmpty())
            put("os", headerOverrides["os"] ?: parsed["os"] ?: "iPhone OS")
            put("channel", headerOverrides["channel"] ?: parsed["channel"] ?: "distribution")
            put("requestId", "${now}_$reqRand")
            val nuid = parsed["_ntes_nuid"].takeUnless { it.isNullOrBlank() } ?: state.nuid
            put("_ntes_nuid", nuid)
            put("_ntes_nnid", parsed["_ntes_nnid"].takeUnless { it.isNullOrBlank() } ?: "$nuid,$now")
            put("WNMCID", parsed["WNMCID"].takeUnless { it.isNullOrBlank() } ?: state.wnmcid)
            put("WEVNSM", parsed["WEVNSM"].takeUnless { it.isNullOrBlank() } ?: "1.0.0")
            put("__remember_me", "true")
            put("ntes_kaola_ad", "1")
            val nmtid = parsed["NMTID"].takeUnless { it.isNullOrBlank() } ?: state.nmtid
            if (nmtid.isNotBlank()) put("NMTID", nmtid)
            parsed["MUSIC_U"]?.takeIf(String::isNotBlank)?.let { put("MUSIC_U", it) }
            parsed["MUSIC_A"]?.takeIf(String::isNotBlank)?.let { put("MUSIC_A", it) }
            EAPI_COOKIE_KEYS.forEach { key ->
                val value = parsed[key]
                if (!value.isNullOrBlank() && !has(key)) put(key, value)
            }
        }
        return header
    }

    private fun formatEapiCookieHeader(header: JSONObject): String = buildString {
        val keys = header.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = header.optString(key, "")
            if (value.isBlank()) continue
            if (isNotEmpty()) append("; ")
            append(NeteaseSessionStore.encodeCookiePair(key, value))
        }
    }

    suspend fun eapiRequest(
        path: String,
        data: JSONObject = JSONObject(),
        cookieOverride: String? = null,
        baseUrl: String = EAPI_BASE,
        userAgent: String = EAPI_UA,
        headerOverrides: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 20L,
    ): NeteaseHttpResult = withContext(Dispatchers.IO) {
        val uri = if (path.startsWith("/api/")) path else "/api/${path.trimStart('/')}"
        val apiPath = uri.removePrefix("/api/")
        val cookieHeader = cookieOverride ?: session.getCookieHeader()
        val parsedCookies = NeteaseSessionStore.parseCookieString(cookieHeader)
        val header = buildEapiHeader(parsedCookies, headerOverrides)
        val payload = JSONObject(data.toString()).put("header", header)
        val encrypted = NeteaseCrypto.eapiEncrypt(uri, payload.toString())
        val formBody = FormBody.Builder()
            .add("params", encrypted.getValue("params"))
            .build()
        val url = "${baseUrl.trimEnd('/')}/eapi/$apiPath"
        val request = Request.Builder()
            .url(url)
            .post(formBody)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("User-Agent", userAgent)
            .header("Cookie", formatEapiCookieHeader(header))
            .build()
        val client = if (timeoutSeconds == 20L) httpClient else httpClient.newBuilder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
        client.newCall(request).execute().use { response ->
            val rawText = response.body?.string().orEmpty()
            val body = runCatching { JSONObject(rawText) }.getOrElse { JSONObject() }
            val setCookies = response.headers("Set-Cookie")
            session.rememberNmtidFromSetCookies(setCookies)
            NeteaseHttpResult(response.code, body, setCookies)
        }
    }

    suspend fun weapiRequest(
        path: String,
        data: JSONObject = JSONObject(),
        cookieOverride: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val apiPath = path.trimStart('/').removePrefix("weapi/").removePrefix("api/")
        val cookieHeader = cookieOverride ?: session.getCookieHeader()
        val cookies = NeteaseSessionStore.parseCookieString(cookieHeader)
        val payload = JSONObject(data.toString()).apply {
            if (!has("csrf_token")) put("csrf_token", cookies["__csrf"].orEmpty())
        }
        val encrypted = NeteaseCrypto.weapiEncrypt(payload.toString())
        val formBody = FormBody.Builder()
            .add("params", encrypted.getValue("params"))
            .add("encSecKey", encrypted.getValue("encSecKey"))
            .build()
        val request = Request.Builder()
            .url("https://music.163.com/weapi/$apiPath")
            .post(formBody)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("User-Agent", WEAPI_UA)
            .header("Referer", "https://music.163.com/")
            .header("Cookie", cookieHeader)
            .build()
        httpClient.newCall(request).execute().use { response ->
            val rawText = response.body?.string().orEmpty()
            runCatching { JSONObject(rawText) }.getOrElse { JSONObject() }
        }
    }

    private suspend fun api(path: String, data: JSONObject = JSONObject()): JSONObject {
        val cookies = session.getCookieMap()
        val payload = JSONObject(data.toString()).apply {
            if (!has("csrf_token")) put("csrf_token", cookies["__csrf"].orEmpty())
        }
        val result = eapiRequest(path, payload)
        if (result.setCookies.isNotEmpty() && session.hasLoginCookie()) {
            session.mergeSetCookies(result.setCookies)
        }
        val body = result.body
        val code = body.optInt("code", 200)
        val hasPayload = body.has("result") || body.has("playlist") || body.has("playlists") ||
            body.has("songs") || body.has("profile") || body.has("account") ||
            body.has("unikey") || body.has("data") || body.has("comments") ||
            body.has("hotComments") || body.has("recommend") || body.has("dailySongs")
        if (code != 200 && code != 0 && !hasPayload) {
            throw IllegalStateException(
                body.optString("msg").ifBlank { body.optString("message").ifBlank { "NetEase API $path failed ($code)" } },
            )
        }
        return body
    }

    private suspend fun weapi(path: String, data: JSONObject = JSONObject()): JSONObject {
        val body = weapiRequest(path, data)
        val code = body.optInt("code", 200)
        if (code != 200 && code != 0 && !body.has("data") && !body.has("result") && !body.has("ids")) {
            throw IllegalStateException(
                body.optString("msg").ifBlank { body.optString("message").ifBlank { "NetEase WeAPI $path failed ($code)" } },
            )
        }
        return body
    }

    // region Account & Login

    suspend fun getLoginInfo(forceRefresh: Boolean = false): NeteaseLoginInfo {
        if (!session.hasLoginCookie()) {
            cachedLogin = NeteaseLoginInfo(loggedIn = false)
            return cachedLogin
        }
        if (!forceRefresh && cachedLogin.loggedIn && !cachedLogin.pendingProfile) {
            return cachedLogin
        }
        val endpoints = listOf("/api/w/nuser/account/get", "/api/nuser/account/get")
        for (endpoint in endpoints) {
            val acc = runCatching { api(endpoint) }.getOrNull() ?: continue
            val (profile, account, root) = extractAccountPayload(acc)
            val parsed = normalizeLoginInfo(profile, account, root)
            if (parsed.loggedIn) {
                if (parsed.userId.isNotBlank()) session.lastKnownUserId = parsed.userId
                val enriched = enrichVip(parsed)
                cachedLogin = enriched
                return enriched
            }
        }
        if (session.hasLoginCookie()) {
            val fallback = NeteaseLoginInfo(
                loggedIn = true,
                userId = session.lastKnownUserId,
                nickname = "网易云用户",
                pendingProfile = true,
            )
            cachedLogin = enrichVip(fallback)
            return cachedLogin
        }
        cachedLogin = NeteaseLoginInfo(loggedIn = false)
        return cachedLogin
    }

    private suspend fun enrichVip(info: NeteaseLoginInfo): NeteaseLoginInfo {
        if (!info.loggedIn) return info
        val vipBody = runCatching {
            api("/api/music-vip-membership/front/vip/info", JSONObject().put("userId", info.userId))
        }.getOrNull() ?: return info
        val data = vipBody.optJSONObject("data") ?: vipBody
        val vip = normalizeVip(JSONObject(), JSONObject(), JSONObject(data.toString()).put("vipInfo", data))
        val uid = info.userId.ifBlank {
            data.optString("userId").ifBlank { data.optString("uid").ifBlank { data.optString("accountId") } }
        }
        if (uid.isNotBlank()) session.lastKnownUserId = uid
        return info.copy(
            userId = uid,
            vipType = vip.vipType,
            vipLevel = vip.vipLevel,
            isVip = vip.isVip,
            isSvip = vip.isSvip,
            vipLabel = vip.vipLabel,
            vipExpireMs = vip.vipExpireMs ?: info.vipExpireMs,
        )
    }

    suspend fun startQrLogin(): JSONObject {
        var lastError: Throwable? = null
        var unikey = ""
        repeat(2) {
            try {
                val res = eapiRequest(
                    "/api/login/qrcode/unikey",
                    JSONObject().put("type", 3),
                    cookieOverride = "",
                    timeoutSeconds = 10L,
                )
                val body = res.body
                val candidate = body.optString("unikey")
                    .ifBlank { body.optString("uniKey") }
                    .ifBlank { body.optJSONObject("data")?.optString("unikey").orEmpty() }
                if (candidate.isNotBlank()) {
                    unikey = candidate
                    return@repeat
                }
                val hint = body.optString("message").ifBlank { body.optString("msg") }
                    .ifBlank { "code=${body.optInt("code", 0)}" }
                lastError = IllegalStateException("获取二维码失败（$hint）")
            } catch (error: Exception) {
                lastError = error
            }
        }
        if (unikey.isBlank()) throw (lastError ?: IllegalStateException("获取二维码失败"))
        val loginUrl = "https://music.163.com/login?codekey=${URLEncoder.encode(unikey, Charsets.UTF_8.name())}"
        qrKey = unikey
        qrAttemptId = "ne-qr-${System.currentTimeMillis()}"
        qrState = "waiting-for-scan"
        qrImageDataUri = NeteaseQrEncoder.toSvgDataUri(loginUrl)
        qrExpiresAtMs = System.currentTimeMillis() + 180_000L
        qrUpstreamCode = 801
        return accountSnapshotJson()
    }

    suspend fun pollQrLogin(): JSONObject {
        val key = qrKey
        if (key.isBlank()) return accountSnapshotJson()
        val res = runCatching {
            eapiRequest(
                "/api/login/qrcode/client/login",
                JSONObject().put("key", key).put("type", 3),
                cookieOverride = "",
                timeoutSeconds = 12L,
            )
        }.getOrNull() ?: return accountSnapshotJson()
        val body = res.body
        val code = body.optInt("code", 0)
        qrUpstreamCode = code
        when (code) {
            801 -> qrState = "waiting-for-scan"
            802 -> qrState = "waiting-for-confirmation"
            800 -> {
                qrState = "expired"
                qrKey = ""
            }
            803 -> {
                val cookieText = extractCookieText(body, res.setCookies)
                if (cookieText.isNotBlank()) {
                    session.mergeCookies(cookieText)
                }
                if (res.setCookies.isNotEmpty()) {
                    session.mergeSetCookies(res.setCookies)
                }
                clearQrState()
                authRevision++
                likedCacheRev = -1L
                val info = getLoginInfo(forceRefresh = true)
                if (!info.loggedIn && cookieText.isNotBlank()) {
                    val profile = body.optJSONObject("profile") ?: body.optJSONObject("data")?.optJSONObject("profile")
                    cachedLogin = NeteaseLoginInfo(
                        loggedIn = true,
                        nickname = profile?.optString("nickname").orEmpty().ifBlank { "网易云用户" },
                        avatar = normalizeHttps(profile?.optString("avatarUrl").orEmpty()),
                        pendingProfile = true,
                    )
                }
            }
        }
        return accountSnapshotJson()
    }

    suspend fun importCookie(rawCookie: String): JSONObject {
        val normalized = rawCookie.trim()
            .removePrefix("Cookie:")
            .removePrefix("cookie:")
            .trim()
        require(normalized.contains("MUSIC_U=") || normalized.contains("__csrf=")) {
            "Cookie 需包含 MUSIC_U"
        }
        clearQrState()
        session.replaceCookie(normalized)
        authRevision++
        likedCacheRev = -1L
        getLoginInfo(forceRefresh = true)
        return accountSnapshotJson()
    }

    fun cancelQrLogin() {
        clearQrState()
        qrState = "cancelled"
    }

    fun signOut() {
        clearQrState()
        session.clearSession()
        cachedLogin = NeteaseLoginInfo(loggedIn = false)
        likedCacheIds = emptySet()
        likedCacheRev = -1L
        likedPlaylistId = ""
        likedPlaylistIdRev = -1L
        playlistDetailCache.clear()
        authRevision++
        qrState = "guest"
    }

    private fun clearQrState() {
        qrKey = ""
        qrAttemptId = ""
        qrImageDataUri = ""
        qrExpiresAtMs = null
        qrUpstreamCode = null
        qrState = "guest"
    }

    fun accountSnapshotJson(): JSONObject {
        val info = cachedLogin
        val state = when {
            info.loggedIn -> "authenticated"
            qrAttemptId.isNotBlank() && qrState in setOf("starting-login", "waiting-for-scan", "waiting-for-confirmation") -> qrState
            qrState in setOf("expired", "cancelled", "rejected", "network-error", "protocol-error") -> qrState
            session.hasLoginCookie() -> "restoring-session"
            else -> "guest"
        }
        val profile = JSONObject().apply {
            if (info.loggedIn) {
                put("nickname", info.nickname.ifBlank { "网易云用户" })
                put("avatarUrl", info.avatar)
                val uid = info.userId.ifBlank { session.lastKnownUserId }
                val masked = if (uid.length > 4) "UID ${uid.take(2)}***${uid.takeLast(2)}" else if (uid.isNotBlank()) "UID $uid" else ""
                put("maskedIdentity", listOf(masked, info.vipLabel).filter(String::isNotBlank).joinToString(" · "))
            }
        }
        val capabilities = JSONObject().apply {
            val ok = info.loggedIn
            put("favoriteRead", ok)
            put("favoriteWrite", ok)
            put("playlistRead", ok)
            put("playlistWrite", ok)
            put("recentHistoryRead", ok)
        }
        val entitlement = if (info.loggedIn) {
            JSONObject().apply {
                put("tier", when {
                    info.isSvip -> "super-vip"
                    info.isVip -> "green-diamond"
                    else -> "free"
                })
                put("membership", if (info.isVip || info.isSvip) "active" else "inactive")
                put("label", info.vipLabel)
                info.vipExpireMs?.let { put("expiresAtMs", it) }
            }
        } else JSONObject.NULL

        return JSONObject().apply {
            put("providerId", PROVIDER_ID)
            put("profileId", PROFILE_ID)
            put("state", state)
            put("revision", authRevision)
            put("profile", profile)
            put("capabilities", capabilities)
            put("entitlement", entitlement)
            put("qrImageDataUri", qrImageDataUri)
            put("attemptId", qrAttemptId)
            qrExpiresAtMs?.let { put("expiresAtMs", it) }
            qrUpstreamCode?.let { put("upstreamCode", it) }
            put("vipLabel", info.vipLabel)
            put("isVip", info.isVip)
            put("isSvip", info.isSvip)
            put("userId", info.userId)
        }
    }

    // endregion

    // region Search & Catalog

    suspend fun search(query: String, kind: String, page: Int, limit: Int): JSONObject {
        val kw = query.trim()
        if (kw.isEmpty()) return JSONObject().put("items", JSONArray()).put("hasMore", false)
        val safeLimit = limit.coerceIn(4, 50)
        val offset = ((page - 1).coerceAtLeast(0)) * safeLimit
        val searchType = when (kind) {
            "album" -> 10
            "artist" -> 100
            "playlist" -> 1000
            else -> 1
        }
        val paths = if (searchType == 1) {
            listOf(
                "/api/cloudsearch/pc" to JSONObject().put("s", kw).put("type", 1).put("limit", safeLimit).put("offset", offset).put("total", true),
                "/api/search/pc" to JSONObject().put("s", kw).put("type", 1).put("limit", safeLimit).put("offset", offset),
                "/api/search/get" to JSONObject().put("s", kw).put("type", 1).put("limit", safeLimit).put("offset", offset),
                "/api/v1/search/song" to JSONObject().put("s", kw).put("limit", safeLimit).put("offset", offset),
            )
        } else {
            listOf(
                "/api/cloudsearch/pc" to JSONObject().put("s", kw).put("type", searchType).put("limit", safeLimit).put("offset", offset).put("total", true),
                "/api/search/pc" to JSONObject().put("s", kw).put("type", searchType).put("limit", safeLimit).put("offset", offset),
            )
        }
        var resultObj = JSONObject()
        for ((path, payload) in paths) {
            val body = runCatching { api(path, payload) }.getOrNull() ?: continue
            val res = body.optJSONObject("result") ?: body
            val found = when (kind) {
                "album" -> res.optJSONArray("albums")
                "artist" -> res.optJSONArray("artists")
                "playlist" -> res.optJSONArray("playlists")
                else -> res.optJSONArray("songs")
            }
            if (found != null && found.length() > 0) {
                resultObj = res
                break
            }
        }
        val items = JSONArray()
        val hasMore: Boolean
        when (kind) {
            "album" -> {
                val arr = resultObj.optJSONArray("albums") ?: JSONArray()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { items.put(mapAlbumCard(it)) }
                hasMore = offset + arr.length() < resultObj.optInt("albumCount", arr.length())
            }
            "artist" -> {
                val arr = resultObj.optJSONArray("artists") ?: JSONArray()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { items.put(mapArtistCard(it)) }
                hasMore = offset + arr.length() < resultObj.optInt("artistCount", arr.length())
            }
            "playlist" -> {
                val arr = resultObj.optJSONArray("playlists") ?: JSONArray()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { items.put(mapPlaylistCard(it)) }
                hasMore = offset + arr.length() < resultObj.optInt("playlistCount", arr.length())
            }
            else -> {
                val arr = resultObj.optJSONArray("songs") ?: JSONArray()
                val songs = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { songs.add(mapSong(it)) }
                val filled = backfillCovers(songs)
                filled.forEach { items.put(it) }
                hasMore = offset + arr.length() < resultObj.optInt("songCount", arr.length())
            }
        }
        return JSONObject().put("items", items).put("hasMore", hasMore)
    }

    suspend fun songDetail(id: String): JSONObject {
        val body = api(
            "/api/v3/song/detail",
            JSONObject().put("c", JSONArray().put(JSONObject().put("id", id.toLongOrNull() ?: id)).toString()),
        )
        val raw = body.optJSONArray("songs")?.optJSONObject(0)
            ?: throw IllegalStateException("Song not found: $id")
        return mapSong(raw)
    }

    suspend fun playlistDetail(id: String, cursor: String? = null, limit: Int = 50): JSONObject {
        val now = System.currentTimeMillis()
        val cached = if (cursor != null) {
            playlistDetailCache[id]?.takeIf { it.authRevision == authRevision && now - it.fetchedAtMs < 120_000L }
        } else {
            null
        }
        val pl: JSONObject
        val rawTracks: JSONArray
        val allIds: List<Long>
        if (cached != null) {
            pl = cached.playlist
            rawTracks = cached.rawTracks
            allIds = cached.allIds
        } else {
            var body = runCatching {
                api("/api/v6/playlist/detail", JSONObject().put("id", id).put("n", 1000).put("s", 8))
            }.getOrNull() ?: JSONObject()
            var loadedPl = body.optJSONObject("playlist") ?: body.optJSONObject("data")?.optJSONObject("playlist") ?: JSONObject()
            var loadedTracks = loadedPl.optJSONArray("tracks") ?: body.optJSONArray("tracks") ?: JSONArray()
            if (loadedTracks.length() == 0) {
                body = runCatching {
                    api("/api/v3/playlist/detail", JSONObject().put("id", id).put("n", 1000).put("s", 8))
                }.getOrNull() ?: body
                loadedPl = body.optJSONObject("playlist") ?: body.optJSONObject("data")?.optJSONObject("playlist") ?: loadedPl
                loadedTracks = loadedPl.optJSONArray("tracks") ?: body.optJSONArray("tracks") ?: loadedTracks
            }
            val trackIdArr = loadedPl.optJSONArray("trackIds") ?: JSONArray()
            val parsedIds = mutableListOf<Long>()
            for (i in 0 until trackIdArr.length()) {
                val tid = trackIdArr.optJSONObject(i)?.optLong("id", 0L) ?: 0L
                if (tid > 0L) parsedIds.add(tid)
            }
            pl = loadedPl
            rawTracks = loadedTracks
            allIds = parsedIds
            if (allIds.isNotEmpty() || rawTracks.length() > 0) {
                if (playlistDetailCache.size > 16) playlistDetailCache.clear()
                playlistDetailCache[id] = CachedPlaylistDetail(id, authRevision, now, pl, rawTracks, allIds)
            }
        }
        val startOffset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val mappedTracks = JSONArray()
        val totalCount: Int
        val nextCursor: String?

        if (allIds.size > rawTracks.length()) {
            totalCount = allIds.size
            val slice = allIds.drop(startOffset).take(limit.coerceIn(10, 200))
            val fetched = fetchSongsByIds(slice)
            fetched.forEach { mappedTracks.put(it) }
            nextCursor = if (startOffset + slice.size < allIds.size) (startOffset + slice.size).toString() else null
        } else {
            val all = mutableListOf<JSONObject>()
            for (i in 0 until rawTracks.length()) rawTracks.optJSONObject(i)?.let { all.add(mapSong(it)) }
            totalCount = pl.optInt("trackCount", all.size)
            val slice = if (cursor == null && all.size <= limit) all else all.drop(startOffset).take(limit.coerceIn(10, 200))
            slice.forEach { mappedTracks.put(it) }
            nextCursor = if (startOffset + slice.size < all.size) (startOffset + slice.size).toString() else null
        }

        val info = if (cachedLogin.loggedIn && cachedLogin.userId.isNotBlank()) cachedLogin else getLoginInfo()
        val creatorObj = pl.optJSONObject("creator") ?: JSONObject()
        val creatorUid = creatorObj.optString("userId", "")
        val isOwned = info.userId.isNotBlank() && creatorUid == info.userId
        val specialType = pl.optInt("specialType", 0)
        val ownership = when {
            isOwned && specialType == 5 -> "favorite"
            isOwned -> "owned"
            pl.optBoolean("subscribed") -> "collected"
            else -> "public"
        }
        val summary = JSONObject().apply {
            put("id", pl.optString("id", id))
            put("title", pl.optString("name", ""))
            put("description", pl.optString("description", ""))
            put("artwork", artworkObj(pl.optString("coverImgUrl", "")))
            put("trackCount", totalCount)
            put("ownership", ownership)
            put("owner", JSONObject().put("displayName", creatorObj.optString("nickname", "")))
            put("capabilities", JSONObject().apply {
                put("canRename", isOwned && specialType != 5)
                put("canDelete", isOwned && specialType != 5)
                put("canAddTracks", isOwned)
                put("canRemoveTracks", isOwned)
            })
        }
        val tracksPage = JSONObject().apply {
            put("items", mappedTracks)
            put("total", totalCount)
            put("authRevision", authRevision)
            put("nextCursor", nextCursor ?: JSONObject.NULL)
            put("stale", false)
        }
        return JSONObject().put("summary", summary).put("tracks", tracksPage)
    }

    suspend fun albumDetail(id: String): JSONObject {
        val body = api("/api/v1/album/$id")
        val album = body.optJSONObject("album") ?: JSONObject()
        val rawSongs = body.optJSONArray("songs") ?: JSONArray()
        val tracks = JSONArray()
        val cover = normalizeHttps(album.optString("picUrl", ""))
        for (i in 0 until rawSongs.length()) {
            val raw = rawSongs.optJSONObject(i) ?: continue
            val mapped = mapSong(raw)
            if (mapped.optJSONObject("artwork")?.optString("src").isNullOrBlank() && cover.isNotBlank()) {
                mapped.put("artwork", artworkObj(cover))
            }
            tracks.put(mapped)
        }
        val artist = album.optJSONObject("artist") ?: JSONObject()
        val publishTime = album.optLong("publishTime", 0L)
        val releaseYear = if (publishTime > 0L) {
            java.util.Calendar.getInstance().apply { timeInMillis = publishTime }.get(java.util.Calendar.YEAR)
        } else 0
        val summary = JSONObject().apply {
            put("id", album.optString("id", id))
            put("title", album.optString("name", ""))
            put("description", album.optString("description", ""))
            put("artwork", artworkObj(cover))
            put("trackCount", tracks.length())
        }
        return JSONObject().apply {
            put("summary", summary)
            put("releaseYear", releaseYear)
            put("artist", JSONObject().put("id", artist.optString("id", "")).put("name", artist.optString("name", "")))
            put("tracks", JSONObject().put("items", tracks).put("total", tracks.length()).put("nextCursor", JSONObject.NULL))
        }
    }

    suspend fun artistDetail(id: String): JSONObject {
        val head = runCatching { api("/api/artist/head/info/get", JSONObject().put("id", id)) }.getOrNull() ?: JSONObject()
        val data = head.optJSONObject("data") ?: head
        val artistObj = head.optJSONObject("artist") ?: data.optJSONObject("artist") ?: data
        var rawSongs = runCatching {
            api("/api/v1/artist/songs", JSONObject().put("id", id).put("order", "hot").put("limit", 30).put("offset", 0))
                .optJSONArray("songs")
        }.getOrNull() ?: JSONArray()
        if (rawSongs.length() == 0) {
            rawSongs = runCatching {
                api("/api/artist/top/song", JSONObject().put("id", id)).optJSONArray("songs")
            }.getOrNull() ?: JSONArray()
        }
        val tracks = JSONArray()
        for (i in 0 until rawSongs.length()) rawSongs.optJSONObject(i)?.let { tracks.put(mapSong(it)) }
        val albumsBody = runCatching {
            api("/api/artist/albums/$id", JSONObject().put("limit", 20).put("offset", 0))
        }.getOrNull() ?: JSONObject()
        val hotAlbums = albumsBody.optJSONArray("hotAlbums") ?: JSONArray()
        val albums = JSONArray()
        for (i in 0 until hotAlbums.length()) hotAlbums.optJSONObject(i)?.let { albums.put(mapAlbumCard(it)) }
        val cover = normalizeHttps(
            artistObj.optString("img1v1Url").ifBlank { artistObj.optString("picUrl").ifBlank { artistObj.optString("avatar") } },
        )
        val summary = JSONObject().apply {
            put("id", artistObj.optString("id", id))
            put("title", artistObj.optString("name", ""))
            put("description", artistObj.optString("briefDesc", ""))
            put("artwork", artworkObj(cover))
        }
        return JSONObject().put("summary", summary).put("topSongs", tracks).put("albums", albums)
    }

    suspend fun artistCatalog(id: String, kind: String, page: Int, limit: Int): JSONObject {
        val safeLimit = limit.coerceIn(10, 50)
        val offset = ((page - 1).coerceAtLeast(0)) * safeLimit
        return if (kind == "album") {
            val body = api("/api/artist/albums/$id", JSONObject().put("limit", safeLimit).put("offset", offset))
            val arr = body.optJSONArray("hotAlbums") ?: JSONArray()
            val items = JSONArray()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { items.put(mapAlbumCard(it)) }
            JSONObject().put("items", items).put("hasMore", body.optBoolean("more", false))
        } else {
            val body = api("/api/v1/artist/songs", JSONObject().put("id", id).put("order", "hot").put("limit", safeLimit).put("offset", offset))
            val arr = body.optJSONArray("songs") ?: JSONArray()
            val items = JSONArray()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { items.put(mapSong(it)) }
            JSONObject().put("items", items).put("hasMore", body.optBoolean("more", false))
        }
    }

    suspend fun userPlaylists(limit: Int = 60): JSONObject {
        val info = getLoginInfo()
        if (!info.loggedIn || info.userId.isBlank()) {
            return JSONObject().put("items", JSONArray()).put("nextCursor", JSONObject.NULL).put("authRevision", authRevision)
        }
        val body = api("/api/user/playlist", JSONObject().put("uid", info.userId).put("limit", limit).put("offset", 0))
        val raw = body.optJSONArray("playlist") ?: body.optJSONArray("playlists") ?: JSONArray()
        val items = JSONArray()
        for (i in 0 until raw.length()) {
            val pl = raw.optJSONObject(i) ?: continue
            val creator = pl.optJSONObject("creator") ?: JSONObject()
            val creatorUid = creator.optString("userId", "")
            val isOwned = creatorUid == info.userId
            val specialType = pl.optInt("specialType", 0)
            // NetEase's "我喜欢的音乐" already has a dedicated Favorites entry in YAQMC's Library.
            if (specialType == 5 && (isOwned || creatorUid.isBlank())) {
                likedPlaylistId = pl.optString("id", "")
                likedPlaylistIdRev = authRevision
                continue
            }
            val ownership = if (isOwned) "owned" else "collected"
            items.put(JSONObject().apply {
                put("id", pl.optString("id", ""))
                put("title", pl.optString("name", ""))
                put("artwork", artworkObj(pl.optString("coverImgUrl", "")))
                put("trackCount", pl.optInt("trackCount", 0))
                put("ownership", ownership)
                put("owner", JSONObject().put("displayName", creator.optString("nickname", "")))
                put("capabilities", JSONObject().apply {
                    put("canRename", isOwned && specialType != 5)
                    put("canDelete", isOwned && specialType != 5)
                    put("canAddTracks", isOwned)
                    put("canRemoveTracks", isOwned)
                })
            })
        }
        return JSONObject().apply {
            put("items", items)
            put("total", items.length())
            put("authRevision", authRevision)
            put("nextCursor", JSONObject.NULL)
            put("stale", false)
        }
    }

    suspend fun favoriteSongs(cursor: String? = null, limit: Int = 50): JSONObject {
        val info = getLoginInfo()
        if (!info.loggedIn || info.userId.isBlank()) {
            return JSONObject().put("items", JSONArray()).put("nextCursor", JSONObject.NULL).put("authRevision", authRevision)
        }
        // Prefer the user's real "我喜欢的音乐" playlist (specialType == 5) so both membership and order
        // match the official NetEase client; `/api/song/like/get` can return IDs in non-playlist order.
        val playlistId = if (likedPlaylistIdRev == authRevision && likedPlaylistId.isNotBlank()) {
            likedPlaylistId
        } else {
            runCatching {
                val body = api("/api/user/playlist", JSONObject().put("uid", info.userId).put("limit", 200).put("offset", 0))
                val raw = body.optJSONArray("playlist") ?: body.optJSONArray("playlists") ?: JSONArray()
                var found = ""
                for (i in 0 until raw.length()) {
                    val pl = raw.optJSONObject(i) ?: continue
                    val creatorUid = pl.optJSONObject("creator")?.optString("userId", "").orEmpty()
                    val isOwned = creatorUid == info.userId || creatorUid.isBlank()
                    if (isOwned && pl.optInt("specialType", 0) == 5) {
                        found = pl.optString("id", "")
                        break
                    }
                }
                if (found.isNotBlank()) {
                    likedPlaylistId = found
                    likedPlaylistIdRev = authRevision
                }
                found
            }.getOrDefault("")
        }
        if (playlistId.isNotBlank()) {
            val detail = runCatching { playlistDetail(playlistId, cursor = cursor, limit = limit) }.getOrNull()
            val tracksPage = detail?.optJSONObject("tracks")
            if (tracksPage != null) {
                val arr = tracksPage.optJSONArray("items") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.put("isFavorite", true)
                }
                return tracksPage
            }
        }
        val ids = if (likedCacheRev == authRevision && likedCacheIds.isNotEmpty() && cursor != null) {
            likedCacheIds.mapNotNull(String::toLongOrNull)
        } else {
            val body = weapi("/api/song/like/get", JSONObject().put("uid", info.userId))
            val arr = body.optJSONArray("ids") ?: body.optJSONObject("data")?.optJSONArray("ids") ?: JSONArray()
            val list = (0 until arr.length()).mapNotNull { arr.optLong(it, 0L).takeIf { id -> id > 0L } }
            likedCacheIds = list.map(Long::toString).toSet()
            likedCacheRev = authRevision
            list
        }
        val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val slice = ids.drop(offset).take(limit.coerceIn(10, 100))
        val tracks = fetchSongsByIds(slice)
        val items = JSONArray()
        tracks.forEach { items.put(it.put("isFavorite", true)) }
        val next = if (offset + slice.size < ids.size) (offset + slice.size).toString() else null
        return JSONObject().apply {
            put("items", items)
            put("total", ids.size)
            put("authRevision", authRevision)
            put("nextCursor", next ?: JSONObject.NULL)
            put("stale", false)
        }
    }

    /**
     * Fetches NetEase's real chronological "最近播放" history (`/api/play-record/song/list`, newest first),
     * instead of `/api/v1/play/record` which is a play-count ranking.
     */
    suspend fun recentlyPlayed(limit: Int = 100): JSONObject {
        val info = getLoginInfo()
        if (!info.loggedIn || info.userId.isBlank()) {
            return JSONObject().put("items", JSONArray()).put("nextCursor", JSONObject.NULL).put("authRevision", authRevision)
        }
        val safeLimit = limit.coerceIn(10, 300)
        val params = JSONObject().put("limit", safeLimit)
        val recentBody = runCatching {
            weapi("/api/play-record/song/list", params)
        }.getOrNull()?.takeIf { (it.optJSONObject("data")?.optJSONArray("list")?.length() ?: 0) > 0 }
            ?: runCatching {
                api("/api/play-record/song/list", params)
            }.getOrNull()?.takeIf { (it.optJSONObject("data")?.optJSONArray("list")?.length() ?: 0) > 0 }

        val items = JSONArray()
        if (recentBody != null) {
            val list = recentBody.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
            for (i in 0 until list.length()) {
                val row = list.optJSONObject(i) ?: continue
                val song = row.optJSONObject("data") ?: row.optJSONObject("song") ?: continue
                val playTime = row.optLong("playTime", 0L).takeIf { it > 0L }
                items.put(JSONObject().apply {
                    put("song", mapSong(song))
                    if (playTime != null) put("playedAtMs", playTime)
                })
            }
        } else {
            val uidLong = info.userId.toLongOrNull() ?: 0L
            if (uidLong > 0L) {
                val body = weapiRequest("/api/v1/play/record", JSONObject().put("uid", uidLong).put("type", 1))
                val raw = body.optJSONArray("weekData") ?: body.optJSONArray("allData") ?: JSONArray()
                for (i in 0 until raw.length()) {
                    val row = raw.optJSONObject(i) ?: continue
                    val song = row.optJSONObject("song") ?: continue
                    items.put(JSONObject().put("song", mapSong(song)))
                }
            }
        }
        return JSONObject().apply {
            put("items", items)
            put("total", items.length())
            put("authRevision", authRevision)
            put("nextCursor", JSONObject.NULL)
            put("stale", false)
        }
    }

    // endregion

    // region Mutations (Like / Playlist)

    private suspend fun checkSongLiked(trackId: Long): Boolean? {
        val body = runCatching {
            // Parameter name MUST be `trackIds` (per Folia-Android: `ids` returns code=400).
            weapi("/api/song/like/check", JSONObject().put("trackIds", JSONArray().put(trackId).toString()))
        }.getOrNull() ?: return null
        val data = body.optJSONObject("data") ?: body
        val key = trackId.toString()
        if (data.has(key)) return data.optBoolean(key)
        val ids = body.optJSONArray("ids") ?: data.optJSONArray("ids")
        if (ids != null) {
            for (i in 0 until ids.length()) {
                if (ids.optString(i) == key) return true
            }
            return false
        }
        return null
    }

    /** Read-before / write / read-after verification ported from Folia-Android `handleSongLike`. */
    suspend fun setSongFavorite(trackIdStr: String, desired: Boolean): JSONObject {
        val info = getLoginInfo()
        if (!info.loggedIn) throw IllegalStateException("authentication-expired")
        val trackId = trackIdStr.toLongOrNull() ?: throw IllegalArgumentException("invalid track id")
        val before = checkSongLiked(trackId)
        if (before == desired) {
            updateLikedCache(trackIdStr, desired)
            return JSONObject().put("status", "reconciled").put("favorite", desired).put("authRevision", authRevision)
        }
        val attempts = listOf(
            "/api/song/like" to JSONObject().put("trackId", trackId).put("like", desired),
            "/api/radio/like" to JSONObject().put("alg", "itembased").put("trackId", trackId).put("like", desired).put("time", "3"),
        )
        for ((path, payload) in attempts) {
            val res = runCatching { weapi(path, payload) }.getOrNull() ?: continue
            val code = res.optInt("code", 0)
            if (code != 0 && code != 200) continue
            val after = checkSongLiked(trackId)
            if (after == desired) {
                updateLikedCache(trackIdStr, desired)
                return JSONObject().put("status", "applied").put("favorite", desired).put("authRevision", authRevision)
            }
        }
        return JSONObject().put("status", "outcome-unknown").put("favorite", before == true).put("authRevision", authRevision)
    }

    private fun updateLikedCache(id: String, liked: Boolean) {
        if (likedPlaylistId.isNotBlank()) playlistDetailCache.remove(likedPlaylistId)
        if (likedCacheRev != authRevision) return
        likedCacheIds = if (liked) likedCacheIds + id else likedCacheIds - id
    }

    suspend fun mutatePlaylistTrack(playlistId: String, trackId: String, add: Boolean): JSONObject {
        val op = if (add) "add" else "del"
        val singleTrackIds = buildNeteaseTrackIdsJson(trackId, duplicate = false)
        val dupTrackIds = buildNeteaseTrackIdsJson(trackId, duplicate = true)
        suspend fun eapiWithCsrf(path: String, data: JSONObject): JSONObject {
            val cookies = session.getCookieMap()
            val payload = JSONObject(data.toString()).apply {
                if (!has("csrf_token")) put("csrf_token", cookies["__csrf"].orEmpty())
            }
            val result = eapiRequest(path, payload)
            if (result.setCookies.isNotEmpty() && session.hasLoginCookie()) {
                session.mergeSetCookies(result.setCookies)
            }
            return result.body
        }
        val attempts: List<Pair<String, suspend () -> JSONObject>> = listOf(
            "eapi:/api/playlist/manipulate/tracks" to {
                eapiWithCsrf(
                    "/api/playlist/manipulate/tracks",
                    buildNeteaseManipulatePlaylistPayload(playlistId, singleTrackIds, add),
                )
            },
            "eapi:/api/playlist/manipulate/tracks(dup)" to {
                eapiWithCsrf(
                    "/api/playlist/manipulate/tracks",
                    buildNeteaseManipulatePlaylistPayload(playlistId, dupTrackIds, add),
                )
            },
            "weapi:/api/playlist/manipulate/tracks" to {
                weapiRequest(
                    "/api/playlist/manipulate/tracks",
                    buildNeteaseManipulatePlaylistPayload(playlistId, singleTrackIds, add),
                )
            },
            "weapi:/api/playlist/manipulate/tracks(dup)" to {
                weapiRequest(
                    "/api/playlist/manipulate/tracks",
                    buildNeteaseManipulatePlaylistPayload(playlistId, dupTrackIds, add),
                )
            },
            "eapi:/api/playlist/tracks" to {
                eapiWithCsrf(
                    "/api/playlist/tracks",
                    JSONObject().put("op", op).put("pid", playlistId).put("tracks", trackId),
                )
            },
        )
        var lastStatus = "rejected"
        var lastCode = -1
        for ((label, call) in attempts) {
            val isDupAttempt = label.endsWith("(dup)")
            if (isDupAttempt && lastCode != 512) continue
            val body = runCatching { call() }.getOrElse { err ->
                lastCode = -1
                android.util.Log.w("YAQMC.NeteasePlaylist", "$label op=$op pid=$playlistId tid=$trackId error=${err.message}")
                continue
            }
            val effectiveCode = extractNeteasePlaylistMutationCode(body)
            val status = classifyNeteasePlaylistMutationStatus(effectiveCode, add)
            android.util.Log.i(
                "YAQMC.NeteasePlaylist",
                "$label op=$op pid=$playlistId tid=$trackId code=$effectiveCode status=$status msg=${body.optString("message").ifBlank { body.optString("msg") }}",
            )
            lastCode = effectiveCode
            lastStatus = status
            if (status == "applied" || status == "reconciled") {
                playlistDetailCache.remove(playlistId)
                if (likedPlaylistId.isNotBlank() && playlistId == likedPlaylistId) {
                    updateLikedCache(trackId, add)
                }
                return JSONObject().put("status", status).put("authRevision", authRevision)
            }
        }
        return JSONObject().put("status", lastStatus).put("authRevision", authRevision)
    }

    suspend fun collectPlaylist(playlistId: String, collected: Boolean): JSONObject {
        val path = if (collected) "/api/playlist/subscribe" else "/api/playlist/unsubscribe"
        val res = api(path, JSONObject().put("id", playlistId))
        playlistDetailCache.remove(playlistId)
        val status = if (res.optInt("code", 200) == 200) "applied" else "rejected"
        return JSONObject().put("status", status).put("authRevision", authRevision)
    }

    suspend fun renamePlaylist(playlistId: String, title: String): JSONObject {
        val res = api("/api/playlist/name/update", JSONObject().put("id", playlistId).put("name", title.trim()))
        playlistDetailCache.remove(playlistId)
        val status = if (res.optInt("code", 200) == 200) "applied" else "rejected"
        return JSONObject().put("status", status).put("authRevision", authRevision)
    }

    suspend fun deletePlaylist(playlistId: String): JSONObject {
        val res = api("/api/playlist/delete", JSONObject().put("ids", "[$playlistId]"))
        playlistDetailCache.remove(playlistId)
        val status = if (res.optInt("code", 200) == 200) "applied" else "rejected"
        return JSONObject().put("status", status).put("authRevision", authRevision)
    }

    // endregion

    // region Playback URL & Lyrics & Comments

    suspend fun resolveSongUrl(songId: String, requestedQuality: String = preferredQuality): NeteaseResolvedUrl {
        val info = getLoginInfo()
        val svipReady = info.isSvip
        val candidates = qualityCandidates(requestedQuality, svipReady)
        val capabilities = JSONArray().apply {
            NETEASE_QUALITIES.forEach { q ->
                put(JSONObject().apply {
                    put("quality", q.yaqmcTier)
                    put("entitlement", if (q.svip && !svipReady) "denied" else "unknown")
                    put("resource", "unknown")
                    put("client", "supported")
                })
            }
        }
        var trialFallback: NeteaseResolvedUrl? = null
        var lastCode = 0
        var lastFee = 0
        for (q in candidates) {
            val d = runCatching {
                val v1 = api(
                    "/api/song/enhance/player/url/v1",
                    JSONObject().put("ids", "[$songId]").put("level", q.level).put("encodeType", "flac"),
                )
                v1.optJSONArray("data")?.optJSONObject(0)
            }.getOrNull() ?: runCatching {
                val legacy = api(
                    "/api/song/enhance/player/url",
                    JSONObject().put("ids", "[$songId]").put("br", q.br),
                )
                legacy.optJSONArray("data")?.optJSONObject(0)
            }.getOrNull()
            if (d == null) continue
            lastCode = d.optInt("code", lastCode)
            lastFee = d.optInt("fee", lastFee)
            val rawUrl = d.optString("url", "")
            val url = normalizeHttps(rawUrl)
            val hasTrial = d.has("freeTrialInfo") && !d.isNull("freeTrialInfo")
            val format = d.optString("type", "mp3").ifBlank { "mp3" }
            val br = d.optLong("br", q.br.toLong())
            val returnedLevel = d.optString("level").trim().lowercase()
            val actualLevel = returnedLevel.ifBlank { q.level }
            val actualQuality = neteaseLevelToYaqmcTier(returnedLevel, br, format, q.yaqmcTier)
            if (url.isNotBlank() && !hasTrial) {
                return NeteaseResolvedUrl(
                    url = url,
                    playable = true,
                    trial = false,
                    requestedQuality = requestedQuality,
                    resolvedQuality = actualQuality,
                    level = actualLevel,
                    format = format,
                    br = br,
                    code = lastCode,
                    fee = lastFee,
                    message = "",
                    capabilities = capabilities,
                )
            }
            if (url.isNotBlank() && hasTrial && trialFallback == null) {
                trialFallback = NeteaseResolvedUrl(
                    url = url,
                    playable = true,
                    trial = true,
                    requestedQuality = requestedQuality,
                    resolvedQuality = actualQuality,
                    level = actualLevel,
                    format = format,
                    br = br,
                    code = lastCode,
                    fee = lastFee,
                    message = "试听片段",
                    capabilities = capabilities,
                )
            }
            if (shouldStopNeteaseQualityFallback(
                    code = lastCode,
                    fee = lastFee,
                    hasTrial = hasTrial,
                    urlBlank = url.isBlank(),
                    isVip = info.isVip,
                    isSvip = info.isSvip,
                )
            ) {
                break
            }
        }
        if (trialFallback != null) return trialFallback
        val message = when {
            !info.loggedIn -> "网易云需要登录后获取播放地址"
            lastFee == 1 -> "此歌曲需要网易云 VIP 权限"
            lastFee == 4 || lastFee == 8 -> "此歌曲需要单曲或专辑购买"
            lastCode == 403 || lastCode == 404 -> "网易云版权暂不可播"
            else -> "网易云未返回可播放地址"
        }
        return NeteaseResolvedUrl(
            url = null,
            playable = false,
            trial = false,
            requestedQuality = requestedQuality,
            resolvedQuality = "",
            level = "",
            format = "",
            br = 0L,
            code = lastCode,
            fee = lastFee,
            message = message,
            capabilities = capabilities,
        )
    }

    suspend fun lyrics(songId: String): JSONObject {
        val body = runCatching {
            api(
                "/api/song/lyric/v1",
                JSONObject().put("id", songId).put("cp", false)
                    .put("tv", 0).put("lv", 0).put("rv", 0).put("kv", 0)
                    .put("yv", 0).put("ytv", 0).put("yrv", 0),
            )
        }.getOrElse {
            api("/api/song/lyric", JSONObject().put("id", songId).put("lv", -1).put("tv", -1))
        }
        val yrc = body.optJSONObject("yrc")?.optString("lyric").orEmpty()
        val lrc = body.optJSONObject("lrc")?.optString("lyric").orEmpty()
        val tlyric = body.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        val roma = body.optJSONObject("romalrc")?.optString("lyric").orEmpty()
        return parseNeteaseLyricsToYaqmc(songId, lrc, tlyric, roma, yrc)
    }

    suspend fun comments(songId: String, sort: String, limit: Int, cursor: String?): JSONObject {
        val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val body = runCatching {
            if (sort == "hot" && offset == 0) {
                api("/api/v1/resource/hotcomments/R_SO_4_$songId", JSONObject().put("limit", limit).put("offset", 0))
            } else {
                api("/api/v1/resource/comments/R_SO_4_$songId", JSONObject().put("limit", limit).put("offset", offset).put("beforeTime", 0))
            }
        }.getOrElse {
            weapi("/api/comment/hot", JSONObject().put("id", songId).put("type", 0).put("limit", limit).put("offset", offset))
        }
        val root = body.optJSONObject("data") ?: body
        val rawList = if (sort == "hot" && offset == 0) {
            root.optJSONArray("hotComments")?.takeIf { it.length() > 0 } ?: root.optJSONArray("comments")
        } else {
            root.optJSONArray("comments")
        } ?: JSONArray()
        val items = JSONArray()
        for (i in 0 until rawList.length()) {
            val c = rawList.optJSONObject(i) ?: continue
            val user = c.optJSONObject("user") ?: JSONObject()
            val location = c.optJSONObject("ipLocation")?.optString("location").orEmpty()
            items.put(JSONObject().apply {
                put("id", c.optString("commentId", c.optString("id", "$i")))
                put("author", user.optString("nickname", ""))
                put("avatarUrl", normalizeHttps(user.optString("avatarUrl", "")))
                put("content", c.optString("content", ""))
                put("likedCount", c.optLong("likedCount", 0L))
                put("isLiked", c.optBoolean("liked", false))
                put("timeMs", c.optLong("time", 0L))
                put("location", location)
                put("replyCount", 0)
            })
        }
        val total = root.optLong("total", body.optLong("total", items.length().toLong()))
        val hasMore = root.optBoolean("more", offset + items.length() < total)
        val nextCursor = if (hasMore && items.length() > 0) (offset + items.length()).toString() else null
        return JSONObject().apply {
            put("items", items)
            put("total", total)
            put("nextCursor", nextCursor ?: JSONObject.NULL)
            put("writesSupported", false)
            put("repliesSupported", false)
            put("supportedSorts", JSONArray().put("hot").put("new"))
        }
    }

    /**
     * Phase 1 (`startplay`) sent when playback actually begins so NetEase clientlog sees realistic
     * elapsed time between `startplay` and `play` (matching official Android client & Folia-Android).
     */
    suspend fun reportStartPlay(
        songId: Long,
        sourceId: String? = null,
    ): Boolean {
        if (!session.hasMusicU() || songId <= 0L) return false
        val resolvedSourceId = sourceId?.trim()?.takeIf(String::isNotEmpty) ?: songId.toString()
        val startLog = JSONArray().put(
            JSONObject()
                .put("action", "startplay")
                .put(
                    "json",
                    JSONObject()
                        .put("id", songId.toString())
                        .put("type", "song")
                        .put("mainsite", "1")
                        .put("mainsiteWeb", "1")
                        .put("content", "id=$resolvedSourceId"),
                ),
        )
        val startPayload = JSONObject().put("e_r", false).put("logs", startLog.toString())
        return sendWeblogStep("startplay", startPayload)
    }

    /**
     * Android listening record transport matching Folia-Android & NeteaseCloudMusicApi:
     * two-phase EAPI `/api/feedback/weblog` against `https://clientlog.music.163.com`
     * with `startplay` (skipped if already dispatched at track start) followed by `play`.
     */
    suspend fun reportListeningRecord(
        songId: Long,
        playedSeconds: Long,
        totalSeconds: Long?,
        sourceId: String? = null,
        source: String = "list",
        completed: Boolean = true,
        skipStartPlay: Boolean = false,
    ): Boolean {
        if (!session.hasMusicU()) {
            lastScrobbleStatus = "unconfirmed"
            lastScrobbleError = "missing MUSIC_U"
            return false
        }
        if (songId <= 0L || playedSeconds <= 0L) return false
        val effectivePlayed = if (totalSeconds != null && totalSeconds > 0L) {
            minOf(playedSeconds, totalSeconds)
        } else {
            playedSeconds
        }
        val resolvedSourceId = sourceId?.trim()?.takeIf(String::isNotEmpty) ?: songId.toString()
        val resolvedSource = source.trim().ifBlank { "list" }

        if (!skipStartPlay) {
            val startOk = reportStartPlay(songId, resolvedSourceId)
            if (!startOk) return false
        }

        val playLog = JSONArray().put(
            JSONObject()
                .put("action", "play")
                .put(
                    "json",
                    JSONObject()
                        .put("download", 0)
                        .put("end", if (completed) "playend" else "ui")
                        .put("id", songId.toString())
                        .put("sourceId", resolvedSourceId)
                        .put("time", effectivePlayed)
                        .put("type", "song")
                        .put("wifi", 0)
                        .put("source", resolvedSource)
                        .put("mainsite", "1")
                        .put("mainsiteWeb", "1")
                        .put("content", "id=$resolvedSourceId"),
                ),
        )
        val playPayload = JSONObject().put("e_r", false).put("logs", playLog.toString())
        val playOk = sendWeblogStep("play", playPayload)
        if (playOk) {
            lastScrobbleStatus = "reported"
            lastScrobbleError = ""
        }
        return playOk
    }

    private suspend fun sendWeblogStep(step: String, payload: JSONObject): Boolean {
        val result = runCatching {
            eapiRequest(
                path = "/api/feedback/weblog",
                data = payload,
                baseUrl = WEBLOG_BASE_URL,
                userAgent = WEBLOG_UA,
                headerOverrides = WEBLOG_HEADER_OVERRIDES,
            )
        }.getOrElse { error ->
            lastScrobbleStatus = "unconfirmed"
            lastScrobbleError = "$step: ${error.message.orEmpty()}"
            return false
        }
        if (result.status >= 400) {
            lastScrobbleStatus = "unconfirmed"
            lastScrobbleError = "$step HTTP ${result.status}"
            return false
        }
        val bodyCode = result.body.optInt("code", -1)
        if (bodyCode != 200) {
            lastScrobbleStatus = "unconfirmed"
            lastScrobbleError = "$step code=$bodyCode"
            return false
        }
        return true
    }

    // endregion

    // region Mapping & helpers

    private suspend fun fetchSongsByIds(ids: List<Long>): List<JSONObject> {
        if (ids.isEmpty()) return emptyList()
        val byId = LinkedHashMap<String, JSONObject>(ids.size)
        ids.chunked(200).forEach { chunk ->
            val cArr = JSONArray()
            chunk.forEach { cArr.put(JSONObject().put("id", it)) }
            val body = runCatching {
                api("/api/v3/song/detail", JSONObject().put("c", cArr.toString()))
            }.getOrNull() ?: return@forEach
            val songs = body.optJSONArray("songs") ?: return@forEach
            for (i in 0 until songs.length()) {
                songs.optJSONObject(i)?.let { raw ->
                    val mapped = mapSong(raw)
                    val idKey = mapped.optString("id")
                    if (idKey.isNotBlank()) byId[idKey] = mapped
                }
            }
        }
        // Preserve the exact requested trackIds order (song/detail may return items out of order).
        return ids.mapNotNull { byId[it.toString()] }
    }

    private suspend fun backfillCovers(songs: List<JSONObject>): List<JSONObject> {
        val missing = songs.filter {
            it.optJSONObject("artwork")?.optString("src").isNullOrBlank()
        }.mapNotNull { it.optString("id").toLongOrNull() }.take(12)
        if (missing.isEmpty()) return songs
        val byId = runCatching {
            val cArr = JSONArray()
            missing.forEach { cArr.put(JSONObject().put("id", it)) }
            val dd = api("/api/v3/song/detail", JSONObject().put("c", cArr.toString()))
            val arr = dd.optJSONArray("songs") ?: JSONArray()
            buildMap<String, String> {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val pic = normalizeHttps(
                        s.optJSONObject("al")?.optString("picUrl").orEmpty()
                            .ifBlank { s.optJSONObject("album")?.optString("picUrl").orEmpty() },
                    )
                    if (pic.isNotBlank()) put(s.optString("id"), pic)
                }
            }
        }.getOrDefault(emptyMap())
        if (byId.isEmpty()) return songs
        return songs.map { song ->
            val current = song.optJSONObject("artwork")?.optString("src").orEmpty()
            val fill = byId[song.optString("id")].orEmpty()
            if (current.isBlank() && fill.isNotBlank()) song.put("artwork", artworkObj(fill)) else song
        }
    }

    private fun mapSong(raw: JSONObject): JSONObject {
        val id = raw.optString("id", "")
        val artistsArr = JSONArray()
        val rawArtists = raw.optJSONArray("ar") ?: raw.optJSONArray("artists") ?: JSONArray()
        for (i in 0 until rawArtists.length()) {
            val a = rawArtists.optJSONObject(i) ?: continue
            val name = a.optString("name", "")
            if (name.isBlank()) continue
            artistsArr.put(JSONObject().put("id", a.optString("id", "")).put("name", name))
        }
        val album = raw.optJSONObject("al") ?: raw.optJSONObject("album") ?: JSONObject()
        val cover = normalizeHttps(album.optString("picUrl").ifBlank { album.optString("coverUrl") })
        val duration = raw.optLong("dt", raw.optLong("duration", 0L)).coerceAtLeast(0L)
        return JSONObject().apply {
            put("id", id)
            put("title", raw.optString("name", ""))
            put("subtitle", "")
            put("artists", artistsArr)
            put("album", JSONObject().put("id", album.optString("id", "")).put("title", album.optString("name", "")))
            put("artwork", artworkObj(cover))
            put("durationMs", duration)
            put("isFavorite", likedCacheRev == authRevision && id in likedCacheIds)
            put("isOriginal", false)
            put("fee", raw.optInt("fee", 0))
            put("provider", JSONObject()
                .put("providerId", PROVIDER_ID)
                .put("profileId", PROFILE_ID)
                .put("trackId", id))
        }
    }

    private fun mapAlbumCard(raw: JSONObject): JSONObject {
        val artist = raw.optJSONObject("artist") ?: JSONObject()
        return JSONObject().apply {
            put("id", raw.optString("id", ""))
            put("title", raw.optString("name", ""))
            put("artwork", artworkObj(raw.optString("picUrl", "")))
            put("artist", JSONObject().put("name", artist.optString("name", "")))
        }
    }

    private fun mapArtistCard(raw: JSONObject): JSONObject {
        val pic = raw.optString("img1v1Url").ifBlank { raw.optString("picUrl") }
        return JSONObject().apply {
            put("id", raw.optString("id", ""))
            put("title", raw.optString("name", ""))
            put("artwork", artworkObj(pic))
        }
    }

    private fun mapPlaylistCard(raw: JSONObject): JSONObject {
        val creator = raw.optJSONObject("creator") ?: JSONObject()
        return JSONObject().apply {
            put("id", raw.optString("id", ""))
            put("title", raw.optString("name", ""))
            put("artwork", artworkObj(raw.optString("coverImgUrl").ifBlank { raw.optString("picUrl") }))
            put("creator", creator.optString("nickname", ""))
            put("trackCount", raw.optInt("trackCount", 0))
        }
    }

    private fun artworkObj(url: String): JSONObject =
        JSONObject().put("src", normalizeHttps(url))

    private fun extractAccountPayload(body: JSONObject): Triple<JSONObject, JSONObject, JSONObject> {
        var root = body
        val data = body.optJSONObject("data")
        if (data != null) {
            if (data.has("profile") || data.has("account")) root = data
            else if (data.has("userId") || data.has("id") || data.has("nickname")) {
                root = JSONObject().put("profile", data).put("account", data)
            }
        }
        val profile = root.optJSONObject("profile")
            ?: body.optJSONObject("profile")
            ?: data?.optJSONObject("profile")
            ?: root.optJSONObject("account")
            ?: body.optJSONObject("account")
            ?: JSONObject()
        val account = root.optJSONObject("account")
            ?: body.optJSONObject("account")
            ?: data?.optJSONObject("account")
            ?: profile
        return Triple(profile, account, root)
    }

    private data class VipFields(
        val vipType: Int,
        val vipLevel: String,
        val isVip: Boolean,
        val isSvip: Boolean,
        val vipLabel: String,
        val vipExpireMs: Long?,
    )

    private fun normalizeVip(profile: JSONObject, account: JSONObject, extra: JSONObject): VipFields {
        val vipInfo = profile.optJSONObject("vipInfo")
            ?: account.optJSONObject("vipInfo")
            ?: extra.optJSONObject("vipInfo")
            ?: JSONObject()
        val objects = listOf(account, profile, vipInfo, extra)
        val vipTypeKeys = listOf(
            "vipType", "vip_type", "viptype", "musicVipType", "redVipLevel", "blackVipLevel", "svipType",
        )
        val vipType = objects.firstNotNullOfOrNull { obj ->
            vipTypeKeys.firstNotNullOfOrNull { key -> obj.optInt(key, 0).takeIf { it > 0 } }
        } ?: 0
        val redplus = extra.optJSONObject("redplus") ?: vipInfo.optJSONObject("redplus")
        val redplusExpire = redplus?.optLong("expireTime", 0L) ?: 0L
        val redplusActive = (redplusExpire > System.currentTimeMillis()) ||
            ((redplus?.optInt("vipLevel", 0) ?: 0) > 0) ||
            (redplus?.optBoolean("isSign") == true)
        val associator = vipInfo.optJSONObject("associator") ?: extra.optJSONObject("associator")
        val expireMs = listOfNotNull(
            redplusExpire.takeIf { it > System.currentTimeMillis() },
            associator?.optLong("expireTime", 0L)?.takeIf { it > 0L },
        ).maxOrNull()
        val rawText = extra.toString().lowercase()
        val isSvip = redplusActive || vipType == 11 || rawText.contains("svip") || rawText.contains("黑胶svip") || rawText.contains("redplus")
        val isVip = isSvip || vipType >= 10 || vipType > 0 || (associator?.optLong("expireTime", 0L) ?: 0L) > System.currentTimeMillis()
        val vipLevel = if (isSvip) "svip" else if (isVip) "vip" else "none"
        val vipLabel = when {
            isSvip -> "黑胶SVIP"
            vipType == 10 -> "黑胶VIP"
            isVip -> "VIP"
            else -> "无VIP"
        }
        return VipFields(vipType, vipLevel, isVip, isSvip, vipLabel, expireMs)
    }

    private fun normalizeLoginInfo(profile: JSONObject, account: JSONObject, root: JSONObject): NeteaseLoginInfo {
        val userId = profile.optString("userId")
            .ifBlank { profile.optString("id") }
            .ifBlank { account.optString("userId") }
            .ifBlank { account.optString("id") }
            .ifBlank { root.optJSONObject("account")?.optString("id").orEmpty() }
        if (userId.isBlank() || userId == "0") return NeteaseLoginInfo(loggedIn = false)
        val vip = normalizeVip(profile, account, root)
        return NeteaseLoginInfo(
            loggedIn = true,
            userId = userId,
            nickname = profile.optString("nickname").ifBlank { account.optString("userName").ifBlank { "网易云用户" } },
            avatar = normalizeHttps(profile.optString("avatarUrl").ifBlank { account.optString("avatarUrl") }),
            vipType = vip.vipType,
            vipLevel = vip.vipLevel,
            isVip = vip.isVip,
            isSvip = vip.isSvip,
            vipLabel = vip.vipLabel,
            vipExpireMs = vip.vipExpireMs,
        )
    }

    private fun extractCookieText(body: JSONObject, setCookies: List<String>): String {
        val raw = body.opt("cookie")
        val fromBody = when (raw) {
            is JSONArray -> (0 until raw.length()).map { raw.optString(it) }.filter(String::isNotBlank).joinToString("; ")
            is String -> raw.trim()
            else -> body.optJSONObject("data")?.optString("cookie").orEmpty().trim()
        }
        if (fromBody.isNotBlank()) return fromBody
        val map = linkedMapOf<String, String>()
        setCookies.forEach { entry ->
            val first = entry.substringBefore(';')
            val eq = first.indexOf('=')
            if (eq > 0) {
                val k = first.substring(0, eq).trim()
                val v = first.substring(eq + 1).trim()
                if (k.isNotBlank() && v.isNotBlank()) map[k] = v
            }
        }
        return NeteaseSessionStore.formatCookieMap(map)
    }

    private data class QualitySpec(
        val level: String,
        val yaqmcTier: String,
        val br: Int,
        val svip: Boolean,
    )

    private fun qualityCandidates(pref: String, svipReady: Boolean): List<QualitySpec> {
        val startIndex = when (pref.lowercase()) {
            "master", "jymaster", "svip" -> 0
            "hi-res", "hires", "highres", "automatic", "" -> 1
            "lossless", "flac", "sq" -> 2
            "high", "exhigh", "320k", "hq" -> 3
            "standard", "normal", "std" -> 4
            else -> 1
        }
        return NETEASE_QUALITIES.drop(startIndex).filter { !it.svip || svipReady }
    }

    // endregion

    companion object {
        const val PROVIDER_ID = "netease"
        const val PROFILE_ID = "default"
        const val STREAM_USER_AGENT = "NeteaseMusic 9.0.90/5038 (iPhone; iOS 16.2; zh_CN)"
        private const val EAPI_BASE = "https://interface.music.163.com"
        private const val EAPI_UA = STREAM_USER_AGENT
        private const val WEAPI_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        // Exact listening record constants from Folia-Android `android/netease/listeningRecord.js`.
        private const val WEBLOG_BASE_URL = "https://clientlog.music.163.com"
        private const val WEBLOG_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val WEBLOG_HEADER_OVERRIDES = mapOf(
            "os" to "osx",
            "appver" to "3.1.10.5100",
            "osver" to "15.5",
            "channel" to "netease",
        )

        private val EAPI_COOKIE_KEYS = listOf(
            "MUSIC_U", "MUSIC_A", "__csrf", "NMTID", "WNMCID", "WEVNSM",
            "_ntes_nuid", "_ntes_nnid", "MUSIC_R_U", "deviceId", "sDeviceId",
            "WM_TID", "WM_NI", "WM_NIKE",
        )

        private val NETEASE_QUALITIES = listOf(
            QualitySpec("jymaster", "master", 999000, svip = true),
            QualitySpec("hires", "hi-res", 1999000, svip = true),
            QualitySpec("lossless", "lossless", 999000, svip = false),
            QualitySpec("exhigh", "high", 320000, svip = false),
            QualitySpec("standard", "standard", 128000, svip = false),
        )

        fun normalizeHttps(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true)) {
                "https://" + trimmed.substring(7)
            } else trimmed
        }

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}

/** Maps NetEase's returned `level` (or bitrate/format on legacy responses) to YAQMC's quality tier ID. */
internal fun shouldStopNeteaseQualityFallback(
    code: Int,
    fee: Int,
    hasTrial: Boolean,
    urlBlank: Boolean,
    isVip: Boolean,
    isSvip: Boolean,
): Boolean = when {
    code == 403 || code == 404 -> true
    urlBlank && (fee == 0 || fee == 4 || fee == 8) -> true
    urlBlank && fee == 1 && !isVip && !isSvip -> true
    hasTrial && fee == 1 && !isVip && !isSvip -> true
    else -> false
}

internal fun buildNeteaseTrackIdsJson(trackId: String, duplicate: Boolean = false): String =
    JSONArray().apply {
        put(trackId)
        if (duplicate) put(trackId)
    }.toString()

internal fun buildNeteaseManipulatePlaylistPayload(
    playlistId: String,
    trackIdsJson: String,
    add: Boolean,
): JSONObject = JSONObject()
    .put("op", if (add) "add" else "del")
    .put("pid", playlistId)
    .put("trackIds", trackIdsJson)
    .put("imme", "true")

internal fun extractNeteasePlaylistMutationCode(body: JSONObject): Int {
    val outer = body.optInt("code", -1)
    val nested = body.optJSONObject("body")?.optInt("code", -1) ?: -1
    return if (outer == 200 && nested != -1) nested else outer
}

internal fun classifyNeteasePlaylistMutationStatus(code: Int, add: Boolean): String = when {
    code == 200 -> "applied"
    add && code == 502 -> "reconciled" // Already present in playlist.
    else -> "rejected"
}

internal fun neteaseLevelToYaqmcTier(
    returnedLevel: String,
    br: Long,
    format: String,
    fallbackTier: String,
): String = when (returnedLevel.trim().lowercase()) {
    "jymaster" -> "master"
    "hires" -> "hi-res"
    "lossless", "flac" -> "lossless"
    "exhigh", "320k", "hq" -> "high"
    "standard", "higher", "normal", "std" -> "standard"
    else -> when {
        br >= 1_200_000L -> "hi-res"
        format.equals("flac", ignoreCase = true) || br >= 500_000L -> "lossless"
        br >= 256_000L -> "high"
        br > 0L -> "standard"
        else -> fallbackTier
    }
}

/** Parses NetEase LRC / TLYRIC / ROMALRC / YRC into YAQMC's native Lyrics JSON document. */
internal fun parseNeteaseLyricsToYaqmc(
    songId: String,
    lrc: String,
    tlyric: String,
    romalrc: String,
    yrc: String,
): JSONObject {
    val translations = parseTimedLrcMap(tlyric)
    val romans = parseTimedLrcMap(romalrc)
    val lines = JSONArray()
    val hasYrc = yrc.isNotBlank() && yrc.contains('[')

    if (hasYrc) {
        val lineRegex = Regex("^\\[(\\d+),(\\d+)](.*)$")
        val wordRegex = Regex("\\((\\d+),(\\d+),\\d+\\)(.*?)(?=\\(\\d+,\\d+,\\d+\\)|$)")
        yrc.lineSequence().forEach { rawLine ->
            val match = lineRegex.find(rawLine.trim()) ?: return@forEach
            val startMs = match.groupValues[1].toLongOrNull() ?: return@forEach
            val durationMs = match.groupValues[2].toLongOrNull() ?: 0L
            val content = match.groupValues[3]
            val words = JSONArray()
            val textBuilder = StringBuilder()
            wordRegex.findAll(content).forEach { w ->
                val ws = w.groupValues[1].toLongOrNull() ?: startMs
                val wd = w.groupValues[2].toLongOrNull() ?: 0L
                val wt = w.groupValues[3]
                textBuilder.append(wt)
                words.put(JSONObject().put("startMs", ws).put("endMs", ws + wd).put("text", wt))
            }
            val text = textBuilder.toString()
            if (text.isBlank()) return@forEach
            val trans = findNearestLyric(translations, startMs)
            val roma = findNearestLyric(romans, startMs)
            lines.put(JSONObject().apply {
                put("startMs", startMs)
                put("endMs", startMs + durationMs)
                put("text", text)
                put("translation", trans)
                put("romanization", roma)
                put("words", words)
            })
        }
    }

    val syncMode = when {
        lines.length() > 0 -> "word"
        lrc.isNotBlank() -> {
            val lrcLines = parseTimedLrcLines(lrc)
            if (lrcLines.isNotEmpty()) {
                lrcLines.forEachIndexed { idx, (timeMs, text) ->
                    val endMs = lrcLines.getOrNull(idx + 1)?.first
                    lines.put(JSONObject().apply {
                        put("startMs", timeMs)
                        if (endMs != null) put("endMs", endMs) else put("endMs", JSONObject.NULL)
                        put("text", text)
                        put("translation", findNearestLyric(translations, timeMs))
                        put("romanization", findNearestLyric(romans, timeMs))
                        put("words", JSONArray())
                    })
                }
                "line"
            } else {
                lrc.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { text ->
                    lines.put(JSONObject().apply {
                        put("startMs", JSONObject.NULL)
                        put("endMs", JSONObject.NULL)
                        put("text", text)
                        put("translation", "")
                        put("romanization", "")
                        put("words", JSONArray())
                    })
                }
                "unsynchronized"
            }
        }
        else -> "unsynchronized"
    }

    return JSONObject().apply {
        put("songId", songId)
        put("syncMode", syncMode)
        put("metadata", JSONObject().put("offsetMs", 0))
        put("lines", lines)
    }
}

private val LRC_TAG_REGEX = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?]")

private fun parseTimedLrcLines(raw: String): List<Pair<Long, String>> {
    if (raw.isBlank()) return emptyList()
    val out = mutableListOf<Pair<Long, String>>()
    raw.lineSequence().forEach { line ->
        val matches = LRC_TAG_REGEX.findAll(line).toList()
        if (matches.isEmpty()) return@forEach
        val text = line.replace(LRC_TAG_REGEX, "").trim()
        if (text.isEmpty()) return@forEach
        matches.forEach { m ->
            val min = m.groupValues[1].toLongOrNull() ?: 0L
            val sec = m.groupValues[2].toLongOrNull() ?: 0L
            val fracRaw = m.groupValues[3]
            val ms = when (fracRaw.length) {
                0 -> 0L
                1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                else -> fracRaw.take(3).toLongOrNull() ?: 0L
            }
            out.add((min * 60_000L + sec * 1_000L + ms) to text)
        }
    }
    return out.sortedBy { it.first }
}

private fun parseTimedLrcMap(raw: String): List<Pair<Long, String>> = parseTimedLrcLines(raw)

private fun findNearestLyric(map: List<Pair<Long, String>>, targetMs: Long): String {
    if (map.isEmpty()) return ""
    val hit = map.minByOrNull { kotlin.math.abs(it.first - targetMs) } ?: return ""
    return if (kotlin.math.abs(hit.first - targetMs) <= 600L) hit.second else ""
}
