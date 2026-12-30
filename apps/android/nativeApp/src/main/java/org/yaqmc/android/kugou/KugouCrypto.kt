package org.yaqmc.android.kugou

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin cryptographic and signing helpers for the KuGou Concept Edition (Lite) API.
 * Constants and algorithms match `md3Music/kugou_api_server` and `MakcRe/KuGouMusicApi`.
 */
internal object KugouCrypto {
    const val APP_ID = "3116"
    const val CLIENT_VER = "11440"
    const val CONCEPT_CLIENT_VER = "11621"
    const val SRC_APP_ID = "2919"
    const val LITE_PID = "411"
    const val LITE_PID_VER = "3001"

    const val ROUTE_ANDROID = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"
    const val ROUTE_WEB = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
    const val SIGN_KEY_STR = "185672dd44712f60bb1736df5a377e82"

    const val LITE_T1_KEY = "5e4ef500e9597fe004bd09a46d8add98"
    const val LITE_T1_IV = "04bd09a46d8add98"
    const val LITE_T2_KEY = "fd14b35e3f81af3817a20ae7adae7020"
    const val LITE_T2_IV = "17a20ae7adae7020"

    const val TOKEN_REFRESH_KEY = "c24f74ca2820225badc01946dba4fdf7"
    const val TOKEN_REFRESH_IV = "adc01946dba4fdf7"

    private const val PUBLIC_LITE_RSA_DER_B64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDECi0Np2UR87scwrvTr72L6oO01rBbbBPriSDFPxr3Z5syug0O24QyQO8bg27+0+4kBzTBTBOZ/WWU0WryL1JSXRTXLgFVxtzIY41Pe7lPOgsfTCn5kZcvKhYKJesKnnJDNr5/abvTGf+rHG3YRwsCHcQ08/q6ifSioBszvb3QiwIDAQAB"

    private const val PUBLIC_STANDARD_RSA_DER_B64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDIAG7QOELSYoIJvTFJhMpe1s/gbjDJX51HBNnEl5HXqTW6lQ7LC8jr9fWZTwusknp+sVGzwd40MwP6U5yDE27M/X1+UR4tvOGOqp94TJtQ1EPnWGWXngpeIW5GxoQGao1rmYWAu6oi1z9XkChrsUdC6DJE5E221wf/4WLFxwAtRQIDAQAB"

    private val KRC_XOR_KEY = byteArrayOf(
        0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
        0x51, 0x36, 0x31, 0x2D, 0xCE.toByte(), 0xD2.toByte(), 0x6E, 0x69,
    )

    private const val ALPHANUMERIC_UPPER = "1234567890ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private val random = SecureRandom()

    private val liteRsaKey: RSAPublicKey by lazy { parseRsaPublicKey(PUBLIC_LITE_RSA_DER_B64) }
    private val standardRsaKey: RSAPublicKey by lazy { parseRsaPublicKey(PUBLIC_STANDARD_RSA_DER_B64) }

    private fun parseRsaPublicKey(base64Der: String): RSAPublicKey {
        val der = Base64.getDecoder().decode(base64Der)
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)) as RSAPublicKey
    }

    fun md5Hex(input: String): String = md5Hex(input.toByteArray(Charsets.UTF_8))

    fun md5Hex(input: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(input)
        return bytesToHex(digest)
    }

    fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val len = clean.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            out[i] = (((hi.coerceAtLeast(0)) shl 4) or (lo.coerceAtLeast(0))).toByte()
        }
        return out
    }

    fun randomString(len: Int, lowercase: Boolean = false): String {
        val sb = StringBuilder(len)
        repeat(len) {
            sb.append(ALPHANUMERIC_UPPER[random.nextInt(ALPHANUMERIC_UPPER.length)])
        }
        return if (lowercase) sb.toString().lowercase() else sb.toString()
    }

    /** `calculateMid(guid)`: interprets MD5(guid) hex as a big decimal integer string. */
    fun calculateMid(guid: String): String {
        val hex = md5Hex(guid)
        return BigInteger(hex, 16).toString(10)
    }

    /** `signatureAndroidParams(params, body)` using the Concept Edition salt. */
    fun signatureAndroidParams(params: Map<String, String>, body: String = ""): String =
        signatureWithSalt(ROUTE_ANDROID, params, body)

    /** `signatureWebParams(params, body)` using the web salt. */
    fun signatureWebParams(params: Map<String, String>, body: String = ""): String =
        signatureWithSalt(ROUTE_WEB, params, body)

    private fun signatureWithSalt(salt: String, params: Map<String, String>, body: String): String {
        val joined = params.entries
            .sortedBy { it.key }
            .joinToString("") { "${it.key}=${it.value}" }
        return md5Hex("$salt$joined$body$salt")
    }

    /** `signKey(hash, mid, userid, appid)` for `/v5/url`. */
    fun signKey(hash: String, mid: String, userid: String = "0", appid: String = APP_ID): String {
        val uid = userid.ifBlank { "0" }
        return md5Hex("$hash$SIGN_KEY_STR$appid$mid$uid")
    }

    /** `signParamsKey(data, appid, clientver)` for auth & user endpoints. */
    fun signParamsKey(data: String, appid: String = APP_ID, clientver: String = CLIENT_VER): String =
        md5Hex("$appid$ROUTE_ANDROID$clientver$data")

    /** AES-CBC/PKCS5Padding with explicit UTF-8 key and IV, returning lowercase hex. */
    fun aesCbcEncryptHex(plain: String, keyUtf8: String, ivUtf8: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val keySpec = SecretKeySpec(keyUtf8.toByteArray(Charsets.UTF_8), "AES")
        val ivSpec = IvParameterSpec(ivUtf8.toByteArray(Charsets.UTF_8))
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
        return bytesToHex(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    /** Auto-key AES-CBC matching `cryptoAesEncrypt(str)` -> `(cipherHex, tempKey)`. */
    fun aesCbcEncryptAutoKey(plain: String): Pair<String, String> {
        val tempKey = randomString(16, lowercase = true)
        val md = md5Hex(tempKey)
        val key = md.substring(0, 32)
        val iv = key.substring(key.length - 16)
        return aesCbcEncryptHex(plain, key, iv) to tempKey
    }

    /** Decrypts `secu_params` hex using the tempKey from [aesCbcEncryptAutoKey]. */
    fun aesCbcDecryptAutoKey(cipherHex: String, tempKey: String): String {
        val md = md5Hex(tempKey)
        val key = md.substring(0, 32)
        val iv = key.substring(key.length - 16)
        return aesCbcDecryptHex(cipherHex, key, iv)
    }

    fun aesCbcDecryptHex(cipherHex: String, keyUtf8: String, ivUtf8: String): String {
        val ct = hexToBytes(cipherHex)
        if (ct.isEmpty() || ct.size % 16 != 0) return ""
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val keySpec = SecretKeySpec(keyUtf8.toByteArray(Charsets.UTF_8), "AES")
        val ivSpec = IvParameterSpec(ivUtf8.toByteArray(Charsets.UTF_8))
        cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    /** `playlistAesEncrypt`: random 6-char key -> MD5 -> first 16B key, last 16B IV, Base64 body. */
    fun playlistAesEncrypt(plain: String): Pair<String, String> {
        val shortKey = randomString(6, lowercase = true)
        val md = md5Hex(shortKey)
        val encKey = md.substring(0, 16)
        val iv = md.substring(16, 32)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(encKey.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(iv.toByteArray(Charsets.UTF_8)),
        )
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return shortKey to Base64.getEncoder().encodeToString(ct)
    }

    fun playlistAesDecrypt(shortKey: String, base64Cipher: String): String {
        val ct = runCatching { Base64.getDecoder().decode(base64Cipher.trim()) }.getOrNull() ?: return ""
        return playlistAesDecryptBytes(shortKey, ct)
    }

    fun playlistAesDecryptBytes(shortKey: String, ct: ByteArray): String {
        if (ct.isEmpty() || ct.size % 16 != 0) return ""
        val md = md5Hex(shortKey)
        val encKey = md.substring(0, 16)
        val iv = md.substring(16, 32)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(encKey.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(iv.toByteArray(Charsets.UTF_8)),
        )
        return runCatching { String(cipher.doFinal(ct), Charsets.UTF_8) }.getOrDefault("")
    }

    /**
     * Raw RSA (no padding) matching KuGou's `cryptoRSAEncrypt`:
     * right-pads UTF-8 input with zero bytes to the modulus length and outputs uppercase hex.
     */
    fun rsaRawEncryptHex(plain: String, useLiteKey: Boolean = true): String {
        val key = if (useLiteKey) liteRsaKey else standardRsaKey
        val modBytes = (key.modulus.bitLength() + 7) / 8
        val data = plain.toByteArray(Charsets.UTF_8)
        require(data.size <= modBytes) { "RSA plaintext exceeds modulus size (${data.size} > $modBytes)" }
        val padded = ByteArray(modBytes)
        System.arraycopy(data, 0, padded, 0, data.size)
        val m = BigInteger(1, padded)
        val c = m.modPow(key.publicExponent, key.modulus)
        val raw = c.toByteArray()
        val fixed = ByteArray(modBytes)
        if (raw.size >= modBytes) {
            System.arraycopy(raw, raw.size - modBytes, fixed, 0, modBytes)
        } else {
            System.arraycopy(raw, 0, fixed, modBytes - raw.size, raw.size)
        }
        return bytesToHex(fixed).uppercase()
    }

    /** RSA PKCS#1 v1.5 encrypt using the Lite (or standard) public key, returning lowercase hex. */
    fun rsaPkcs1EncryptHex(plain: String, useLiteKey: Boolean = true): String {
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, if (useLiteKey) liteRsaKey else standardRsaKey)
        return bytesToHex(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    /**
     * Generates `(enckey, encstr)` for Concept Edition cloudlist v4 write APIs
     * (`/cloudlist.service/v4/modify_list`, matching `md3Music/playlist.rs::build_v4_body`).
     */
    fun cloudV4EnckeyAndEncstr(token: String): Pair<String, String> {
        val seed = randomString(6, lowercase = true)
        val md = md5Hex(seed)
        val encKey = md.substring(0, 16)
        val iv = md.substring(16, 32)
        val plain = JSONObject().put("token", token).toString()
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(encKey.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(iv.toByteArray(Charsets.UTF_8)),
        )
        val encstr = Base64.getEncoder().encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
        val enckey = rsaPkcs1EncryptHex(seed, useLiteKey = true).uppercase()
        return enckey to encstr
    }

    fun liteT1(payload: String): String = aesCbcEncryptHex(payload, LITE_T1_KEY, LITE_T1_IV)

    fun liteT2(payload: String): String = aesCbcEncryptHex(payload, LITE_T2_KEY, LITE_T2_IV)

    /** Decodes base64-encoded KRC lyrics (skip 4-byte magic, XOR 16-byte key, zlib inflate). */
    fun decodeKrc(base64Content: String): String {
        val raw = runCatching { Base64.getMimeDecoder().decode(base64Content.trim()) }.getOrNull() ?: return ""
        if (raw.size <= 4) return ""
        val xored = ByteArray(raw.size - 4)
        for (i in xored.indices) {
            xored[i] = (raw[i + 4].toInt() xor KRC_XOR_KEY[i % KRC_XOR_KEY.size].toInt()).toByte()
        }
        return runCatching {
            InflaterInputStream(ByteArrayInputStream(xored)).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
        }.getOrDefault("")
    }

    fun parseJsonOrEmpty(text: String): JSONObject =
        runCatching { JSONObject(text) }.getOrElse { JSONObject() }

    fun parseJsonArrayOrEmpty(text: String): JSONArray =
        runCatching { JSONArray(text) }.getOrElse { JSONArray() }
}
