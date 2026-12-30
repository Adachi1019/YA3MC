package org.yaqmc.android.netease

import android.content.Context
import android.content.SharedPreferences
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import org.yaqmc.android.core.CredentialStore

internal data class NeteaseEapiState(
    val deviceId: String,
    val nuid: String,
    val wnmcid: String,
    val nmtid: String,
)

internal interface NeteaseStorage {
    fun getSecret(key: String): String?
    fun putSecret(key: String, value: String)
    fun removeSecret(key: String)
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

internal class AndroidNeteaseStorage(context: Context) : NeteaseStorage {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("netease_client", Context.MODE_PRIVATE)
    private val credentials: CredentialStore? = runCatching {
        CredentialStore(context.applicationContext)
    }.getOrNull()

    override fun getSecret(key: String): String? =
        runCatching { credentials?.get(key) }.getOrNull() ?: prefs.getString("sec_$key", null)

    override fun putSecret(key: String, value: String) {
        val saved = runCatching { credentials?.put(key, value); true }.getOrDefault(false)
        if (!saved) {
            prefs.edit().putString("sec_$key", value).apply()
        } else {
            prefs.edit().remove("sec_$key").apply()
        }
    }

    override fun removeSecret(key: String) {
        runCatching { credentials?.remove(key) }
        prefs.edit().remove("sec_$key").apply()
    }

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

/**
 * Manages persistent NetEase cookies and cross-request stable EAPI device identifiers.
 * Mirrors Folia-Android's `cookies.js`, `eapi.js` (`readEapiState` / `rememberEapiNmtid`),
 * and `android/netease/session.js`.
 */
internal class NeteaseSessionStore(private val storage: NeteaseStorage) {
    private val lock = Any()
    private val random = SecureRandom()

    @Volatile private var cachedCookie: String? = null
    @Volatile private var cachedEapiState: NeteaseEapiState? = null
    @Volatile var lastKnownUserId: String = ""
        get() = field.ifBlank { storage.getString(KEY_LAST_UID).orEmpty() }
        set(value) {
            field = value
            storage.putString(KEY_LAST_UID, value)
        }

    fun getCookieHeader(): String = synchronized(lock) {
        cachedCookie ?: storage.getSecret(KEY_COOKIE).orEmpty().also { cachedCookie = it }
    }

    fun getCookieMap(): Map<String, String> = parseCookieString(getCookieHeader())

    fun hasLoginCookie(): Boolean {
        val map = getCookieMap()
        return !map["MUSIC_U"].isNullOrBlank() || !map["MUSIC_A"].isNullOrBlank() || !map["__csrf"].isNullOrBlank()
    }

    fun hasMusicU(): Boolean = !getCookieMap()["MUSIC_U"].isNullOrBlank()

    fun mergeCookies(rawCookieHeader: String) {
        if (rawCookieHeader.isBlank()) return
        synchronized(lock) {
            val current = parseCookieString(getCookieHeader()).toMutableMap()
            parseCookieString(rawCookieHeader).forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) current[k] = v
            }
            val merged = formatCookieMap(current)
            cachedCookie = merged
            storage.putSecret(KEY_COOKIE, merged)
            current["NMTID"]?.takeIf(String::isNotBlank)?.let { saveNmtidLocked(it) }
        }
    }

    fun mergeSetCookies(setCookies: List<String>) {
        if (setCookies.isEmpty()) return
        synchronized(lock) {
            val current = parseCookieString(getCookieHeader()).toMutableMap()
            var changed = false
            for (entry in setCookies) {
                val first = entry.substringBefore(';').trim()
                val eq = first.indexOf('=')
                if (eq <= 0) continue
                val key = first.substring(0, eq).trim()
                val value = first.substring(eq + 1).trim()
                if (key.isBlank()) continue
                if (value.isBlank()) {
                    if (current.remove(key) != null) changed = true
                } else {
                    if (current[key] != value) {
                        current[key] = value
                        changed = true
                    }
                    if (key == "NMTID") saveNmtidLocked(value)
                }
            }
            if (changed) {
                val merged = formatCookieMap(current)
                cachedCookie = merged
                storage.putSecret(KEY_COOKIE, merged)
            }
        }
    }

    fun replaceCookie(rawCookieHeader: String) {
        synchronized(lock) {
            val parsed = parseCookieString(rawCookieHeader)
            val normalized = formatCookieMap(parsed)
            cachedCookie = normalized
            if (normalized.isBlank()) storage.removeSecret(KEY_COOKIE)
            else storage.putSecret(KEY_COOKIE, normalized)
            parsed["NMTID"]?.takeIf(String::isNotBlank)?.let { saveNmtidLocked(it) }
        }
    }

    fun clearSession() {
        synchronized(lock) {
            cachedCookie = ""
            storage.removeSecret(KEY_COOKIE)
            lastKnownUserId = ""
        }
    }

    fun eapiState(): NeteaseEapiState = synchronized(lock) {
        cachedEapiState?.let { return it }
        var deviceId = storage.getString(KEY_DEVICE_ID).orEmpty().trim()
        if (deviceId.isBlank()) {
            deviceId = randomChars(16, "abcdefghijklmnopqrstuvwxyz0123456789")
            storage.putString(KEY_DEVICE_ID, deviceId)
        }
        var nuid = storage.getString(KEY_NUID).orEmpty().trim()
        if (nuid.isBlank()) {
            nuid = randomChars(32, "0123456789abcdef")
            storage.putString(KEY_NUID, nuid)
        }
        var wnmcid = storage.getString(KEY_WNMCID).orEmpty().trim()
        if (wnmcid.isBlank()) {
            wnmcid = "${randomChars(6, "abcdefghijklmnopqrstuvwxyz")}.${System.currentTimeMillis()}.01.0"
            storage.putString(KEY_WNMCID, wnmcid)
        }
        val nmtid = storage.getString(KEY_NMTID).orEmpty().trim()
        NeteaseEapiState(deviceId = deviceId, nuid = nuid, wnmcid = wnmcid, nmtid = nmtid)
            .also { cachedEapiState = it }
    }

    fun rememberNmtidFromSetCookies(setCookies: List<String>) {
        val pattern = Regex("(?:^|;\\s*)NMTID=([^;]+)")
        for (entry in setCookies) {
            val match = pattern.find(entry) ?: continue
            val value = match.groupValues[1].trim()
            if (value.isNotEmpty()) {
                synchronized(lock) { saveNmtidLocked(value) }
                return
            }
        }
    }

    private fun saveNmtidLocked(value: String) {
        storage.putString(KEY_NMTID, value)
        cachedEapiState = cachedEapiState?.copy(nmtid = value)
    }

    private fun randomChars(length: Int, alphabet: String): String = buildString(length) {
        repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) }
    }

    companion object {
        private const val KEY_COOKIE = "netease.cookie"
        private const val KEY_DEVICE_ID = "netease_device_id"
        private const val KEY_NUID = "netease_nuid"
        private const val KEY_WNMCID = "netease_wnmcid"
        private const val KEY_NMTID = "netease_nmtid"
        private const val KEY_LAST_UID = "netease_last_uid"

        fun parseCookieString(header: String): Map<String, String> {
            if (header.isBlank()) return emptyMap()
            val out = linkedMapOf<String, String>()
            header.split(';').forEach { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) return@forEach
                val key = part.substring(0, idx).trim()
                val value = part.substring(idx + 1).trim()
                if (key.isNotEmpty() && key.lowercase() !in COOKIE_ATTRIBUTES) {
                    out[key] = value
                }
            }
            return out
        }

        fun formatCookieMap(cookies: Map<String, String>): String =
            cookies.entries
                .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
                .joinToString("; ") { (k, v) -> "$k=$v" }

        fun encodeCookiePair(key: String, value: String): String {
            // Preserve literal '+' (unlike URLDecoder, JS decodeURIComponent leaves '+' intact).
            val decoded = runCatching {
                URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8.name())
            }.getOrDefault(value)
            val encKey = URLEncoder.encode(key, Charsets.UTF_8.name()).replace("+", "%20")
            val encVal = URLEncoder.encode(decoded, Charsets.UTF_8.name()).replace("+", "%20")
            return "$encKey=$encVal"
        }

        private val COOKIE_ATTRIBUTES = setOf(
            "path", "domain", "expires", "max-age", "samesite", "secure", "httponly",
        )
    }
}
