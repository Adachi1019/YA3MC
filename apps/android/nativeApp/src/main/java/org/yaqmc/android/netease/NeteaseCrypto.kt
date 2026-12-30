package org.yaqmc.android.netease

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives for NetEase Cloud Music EAPI and WEAPI requests.
 * Ported directly from Folia-Android's `src/nativeBridge/api/eapi.js` and `weapi.js`.
 */
internal object NeteaseCrypto {
    private const val EAPI_KEY = "e82ckenh8dichen8"
    private const val WEAPI_IV = "0102030405060708"
    private const val WEAPI_PRESET_KEY = "0CoJUm6Qyw8W8jud"
    private const val BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    // Standard 1024-bit RSA modulus for NetEase weapi (encSecKey must be 256 hex chars).
    private val RSA_MODULUS = BigInteger(
        "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7",
        16,
    )
    private val RSA_EXP = BigInteger.valueOf(65537L)
    private val random = SecureRandom()

    fun eapiEncrypt(uri: String, jsonPayload: String): Map<String, String> {
        val message = "nobody${uri}use${jsonPayload}md5forencrypt"
        val digest = md5Hex(message)
        val payload = "${uri}-36cd479b6b5-${jsonPayload}-36cd479b6b5-${digest}"
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(EAPI_KEY.toByteArray(Charsets.UTF_8), "AES"))
        val encrypted = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
        return mapOf("params" to encrypted.toHexUpper())
    }

    fun weapiEncrypt(jsonPayload: String): Map<String, String> {
        val secretKey = buildString(16) {
            repeat(16) { append(BASE62[random.nextInt(BASE62.length)]) }
        }
        val first = aesCbcBase64(jsonPayload, WEAPI_PRESET_KEY, WEAPI_IV)
        val second = aesCbcBase64(first, secretKey, WEAPI_IV)
        return mapOf(
            "params" to second,
            "encSecKey" to rsaEncrypt(secretKey),
        )
    }

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.toHexLower()
    }

    private fun aesCbcBase64(text: String, key: String, iv: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(iv.toByteArray(Charsets.UTF_8)),
        )
        val bytes = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return java.util.Base64.getEncoder().encodeToString(bytes)
    }

    private fun rsaEncrypt(text: String): String {
        val reversed = text.reversed()
        var value = BigInteger.ZERO
        for (ch in reversed) {
            value = value.shiftLeft(8).add(BigInteger.valueOf(ch.code.toLong()))
        }
        val encrypted = value.modPow(RSA_EXP, RSA_MODULUS)
        return encrypted.toString(16).padStart(256, '0')
    }

    private fun ByteArray.toHexLower(): String {
        val hex = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    private fun ByteArray.toHexUpper(): String {
        val hex = "0123456789ABCDEF"
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }
}
