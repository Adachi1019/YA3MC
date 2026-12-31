package org.yaqmc.android.kugou

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID
import org.yaqmc.android.core.CredentialStore

internal data class KugouDeviceIdentity(
    val guid: String,
    val mid: String,
    val dfid: String,
    val uuid: String,
    val mac: String,
    val dev: String,
)

internal data class KugouAuthTokens(
    val token: String = "",
    val userid: String = "",
    val t1: String = "",
    val vipType: Int = 0,
    val vipToken: String = "",
) {
    val isLoggedIn: Boolean get() = token.isNotBlank() && userid.toLongOrNull()?.let { it > 0L } == true
}

internal interface KugouStorage {
    fun getSecret(key: String): String?
    fun putSecret(key: String, value: String)
    fun removeSecret(key: String)
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

internal class AndroidKugouStorage(context: Context) : KugouStorage {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("kugou_client", Context.MODE_PRIVATE)
    private val credentials: CredentialStore? = runCatching {
        CredentialStore(context.applicationContext)
    }.getOrNull()

    override fun getSecret(key: String): String? =
        runCatching { credentials?.get(key) }.getOrNull() ?: prefs.getString("sec_$key", null)

    override fun putSecret(key: String, value: String) {
        val saved = runCatching { credentials?.put(key, value); true }.getOrDefault(false)
        if (saved) {
            prefs.edit().remove("sec_$key").apply()
        } else {
            prefs.edit().putString("sec_$key", value).apply()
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
 * Persists KuGou Concept Edition credentials, stable device identity (`dfid`/`mid`/`uuid`/`guid`),
 * and daily VIP sign-in records so the device never spams `/risk/v2/r_register_dev`.
 */
internal class KugouSessionStore(private val storage: KugouStorage) {
    private val lock = Any()

    @Volatile private var cachedTokens: KugouAuthTokens? = null
    @Volatile private var cachedDevice: KugouDeviceIdentity? = null

    fun getTokens(): KugouAuthTokens = synchronized(lock) {
        cachedTokens ?: loadTokensLocked().also { cachedTokens = it }
    }

    private fun loadTokensLocked(): KugouAuthTokens {
        val token = storage.getSecret(KEY_TOKEN).orEmpty()
        val userid = storage.getSecret(KEY_USERID).orEmpty()
        val t1 = storage.getSecret(KEY_T1).orEmpty()
        val vipToken = storage.getSecret(KEY_VIP_TOKEN).orEmpty()
        val vipType = storage.getString(KEY_VIP_TYPE)?.toIntOrNull() ?: 0
        return KugouAuthTokens(token, userid, t1, vipType, vipToken)
    }

    fun hasLoginSession(): Boolean = getTokens().isLoggedIn

    fun saveTokens(
        token: String,
        userid: String,
        t1: String? = null,
        vipType: Int? = null,
        vipToken: String? = null,
    ) = synchronized(lock) {
        val prev = cachedTokens ?: loadTokensLocked()
        val next = KugouAuthTokens(
            token = token.trim(),
            userid = userid.trim(),
            t1 = t1?.takeIf(String::isNotBlank) ?: prev.t1,
            vipType = vipType ?: prev.vipType,
            vipToken = vipToken ?: prev.vipToken,
        )
        storage.putSecret(KEY_TOKEN, next.token)
        storage.putSecret(KEY_USERID, next.userid)
        if (next.t1.isNotBlank()) storage.putSecret(KEY_T1, next.t1)
        if (next.vipToken.isNotBlank()) storage.putSecret(KEY_VIP_TOKEN, next.vipToken)
        storage.putString(KEY_VIP_TYPE, next.vipType.toString())
        cachedTokens = next
    }

    fun getCachedNickname(): String = storage.getString(KEY_NICKNAME).orEmpty()

    fun getCachedAvatar(): String = storage.getString(KEY_AVATAR).orEmpty()

    fun saveProfile(nickname: String, avatarUrl: String) {
        if (nickname.isNotBlank()) storage.putString(KEY_NICKNAME, nickname)
        if (avatarUrl.isNotBlank()) storage.putString(KEY_AVATAR, avatarUrl)
    }

    fun getFavoriteListId(): String = storage.getString(KEY_FAV_LIST_ID).orEmpty()

    fun saveFavoriteListId(listId: String) {
        if (listId.isNotBlank()) storage.putString(KEY_FAV_LIST_ID, listId)
    }

    fun clearSession() {
        synchronized(lock) {
            storage.removeSecret(KEY_TOKEN)
            storage.removeSecret(KEY_USERID)
            storage.removeSecret(KEY_T1)
            storage.removeSecret(KEY_VIP_TOKEN)
            storage.putString(KEY_VIP_TYPE, "0")
            storage.putString(KEY_NICKNAME, "")
            storage.putString(KEY_AVATAR, "")
            storage.putString(KEY_FAV_LIST_ID, "")
            cachedTokens = KugouAuthTokens()
        }
    }

    fun getDevice(): KugouDeviceIdentity = synchronized(lock) {
        cachedDevice ?: loadOrCreateDeviceLocked().also { cachedDevice = it }
    }

    private fun loadOrCreateDeviceLocked(): KugouDeviceIdentity {
        val guid = storage.getString(KEY_GUID)?.takeIf(String::isNotBlank)
            ?: UUID.randomUUID().toString().replace("-", "").also { storage.putString(KEY_GUID, it) }
        val mid = storage.getString(KEY_MID)?.takeIf(String::isNotBlank)
            ?: KugouCrypto.calculateMid(guid).also { storage.putString(KEY_MID, it) }
        val dfid = storage.getString(KEY_DFID)?.takeIf(String::isNotBlank) ?: "-"
        val uuid = storage.getString(KEY_UUID)?.takeIf(String::isNotBlank)
            ?: KugouCrypto.md5Hex("$dfid$mid").also { storage.putString(KEY_UUID, it) }
        val mac = storage.getString(KEY_MAC)?.takeIf(String::isNotBlank)
            ?: generateRandomMac().also { storage.putString(KEY_MAC, it) }
        val dev = storage.getString(KEY_DEV)?.takeIf(String::isNotBlank)
            ?: "YAQMC-Android".also { storage.putString(KEY_DEV, it) }
        return KugouDeviceIdentity(guid, mid, dfid, uuid, mac, dev)
    }

    fun saveDfid(dfid: String) {
        synchronized(lock) {
            val clean = dfid.trim()
            if (clean.isBlank() || clean == "-") return
            val current = cachedDevice ?: loadOrCreateDeviceLocked()
            val uuid = KugouCrypto.md5Hex("$clean${current.mid}")
            storage.putString(KEY_DFID, clean)
            storage.putString(KEY_UUID, uuid)
            cachedDevice = current.copy(dfid = clean, uuid = uuid)
        }
    }

    fun cookieHeader(): String {
        val tokens = getTokens()
        val dev = getDevice()
        val parts = mutableListOf<String>()
        if (tokens.token.isNotBlank()) parts += "token=${tokens.token}"
        if (tokens.userid.isNotBlank()) parts += "userid=${tokens.userid}"
        if (tokens.t1.isNotBlank()) parts += "t1=${tokens.t1}"
        if (tokens.vipToken.isNotBlank()) parts += "vip_token=${tokens.vipToken}"
        parts += "vip_type=${tokens.vipType}"
        parts += "dfid=${dev.dfid}"
        parts += "mid=${dev.mid}"
        parts += "uuid=${dev.uuid}"
        return parts.joinToString("; ")
    }

    fun isSignedToday(userid: String, day: String): Boolean {
        if (userid.isBlank() || day.isBlank()) return false
        return getSignedDays(userid).contains(day)
    }

    fun markSignedDay(userid: String, day: String) {
        synchronized(lock) {
            if (userid.isBlank() || day.isBlank()) return
            val current = getSignedDays(userid).toMutableList()
            if (!current.contains(day)) {
                current.add(day)
                while (current.size > 62) current.removeAt(0)
                storage.putString("$KEY_SIGNED_DAYS_PREFIX$userid", current.joinToString(","))
            }
            storage.putString("$KEY_LAST_SIGN_DAY_PREFIX$userid", day)
        }
    }

    fun getSignedDays(userid: String): Set<String> {
        if (userid.isBlank()) return emptySet()
        return storage.getString("$KEY_SIGNED_DAYS_PREFIX$userid")
            .orEmpty()
            .split(',')
            .map(String::trim)
            .filter(String::isNotBlank)
            .toSet()
    }

    fun getListenSongDoneDay(userid: String): String =
        if (userid.isBlank()) "" else storage.getString("$KEY_LISTEN_DONE_DAY_PREFIX$userid").orEmpty()

    fun setListenSongDoneDay(userid: String, day: String) {
        if (userid.isBlank()) return
        storage.putString("$KEY_LISTEN_DONE_DAY_PREFIX$userid", day)
    }

    private fun generateRandomMac(): String {
        val hex = KugouCrypto.randomString(12, lowercase = true)
            .map { if (it in '0'..'9' || it in 'a'..'f') it else 'a' + (it.code % 6) }
            .joinToString("")
        return hex.chunked(2).joinToString(":")
    }

    fun getGradeSyncedDsec(userid: String): Long {
        if (userid.isBlank()) return 0L
        return storage.getString("$KEY_GRADE_DSEC_PREFIX$userid")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    }

    fun setGradeSyncedDsec(userid: String, dsec: Long) {
        if (userid.isBlank() || dsec <= 0L) return
        val prev = getGradeSyncedDsec(userid)
        if (dsec > prev) {
            storage.putString("$KEY_GRADE_DSEC_PREFIX$userid", dsec.toString())
        }
    }

    companion object {
        private const val KEY_TOKEN = "kugou_token"
        private const val KEY_USERID = "kugou_userid"
        private const val KEY_T1 = "kugou_t1"
        private const val KEY_VIP_TOKEN = "kugou_vip_token"
        private const val KEY_VIP_TYPE = "kugou_vip_type"
        private const val KEY_GUID = "kugou_guid"
        private const val KEY_MID = "kugou_mid"
        private const val KEY_DFID = "kugou_dfid"
        private const val KEY_UUID = "kugou_uuid"
        private const val KEY_MAC = "kugou_mac"
        private const val KEY_DEV = "kugou_dev"
        private const val KEY_SIGNED_DAYS_PREFIX = "kugou_signed_days_"
        private const val KEY_LAST_SIGN_DAY_PREFIX = "kugou_last_sign_day_"
        private const val KEY_LISTEN_DONE_DAY_PREFIX = "kugou_listen_done_day_"
        private const val KEY_GRADE_DSEC_PREFIX = "kugou_grade_dsec_"
        private const val KEY_NICKNAME = "kugou_nickname"
        private const val KEY_AVATAR = "kugou_avatar"
        private const val KEY_FAV_LIST_ID = "kugou_fav_list_id"

        /** Parses `token=...; userid=...` or KuGoo web cookie (`KuGoo=KugooID=...&t=...`). */
        fun parseImportedCookie(raw: String): Pair<String, String>? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val fields = linkedMapOf<String, String>()
            for (part in trimmed.split(';')) {
                val seg = part.trim()
                val idx = seg.indexOf('=')
                if (idx <= 0) continue
                val key = seg.substring(0, idx).trim()
                val value = seg.substring(idx + 1).trim()
                fields[key] = value
            }
            val directToken = fields["token"].orEmpty()
            val directUid = fields["userid"].orEmpty()
            if (directToken.isNotBlank() && directUid.toLongOrNull()?.let { it > 0L } == true) {
                return directToken to directUid
            }
            val webCookie = fields["KuGoo"].orEmpty()
            if (webCookie.isNotBlank()) {
                val webFields = linkedMapOf<String, String>()
                for (pair in webCookie.split('&')) {
                    val idx = pair.indexOf('=')
                    if (idx <= 0) continue
                    val k = pair.substring(0, idx).trim()
                    val v = java.net.URLDecoder.decode(pair.substring(idx + 1).trim(), Charsets.UTF_8.name())
                    webFields[k] = v
                }
                val t = webFields["t"].orEmpty()
                val uid = webFields["KugooID"].orEmpty()
                if (t.isNotBlank() && uid.toLongOrNull()?.let { it > 0L } == true) {
                    return t to uid
                }
            }
            return null
        }
    }
}
