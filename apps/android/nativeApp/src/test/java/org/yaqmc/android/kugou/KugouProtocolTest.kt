package org.yaqmc.android.kugou

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KugouProtocolTest {

    @Test
    fun androidSignatureMatchesConceptEditionSalt() {
        val params = linkedMapOf(
            "appid" to "3116",
            "clientver" to "11440",
            "clienttime" to "1700000000",
        )
        val expected = KugouCrypto.md5Hex(
            "${KugouCrypto.ROUTE_ANDROID}appid=3116clienttime=1700000000clientver=11440${KugouCrypto.ROUTE_ANDROID}",
        )
        assertEquals(expected, KugouCrypto.signatureAndroidParams(params))
    }

    @Test
    fun signKeyUsesConceptSaltAndDefaultUserId() {
        val expected = KugouCrypto.md5Hex("abcdef${KugouCrypto.SIGN_KEY_STR}3116123450")
        assertEquals(expected, KugouCrypto.signKey("abcdef", "12345", "", "3116"))
    }

    @Test
    fun aesAutoKeyRoundTripsSecuParams() {
        val payload = """{"token":"abc123","userid":42}"""
        val (cipherHex, tempKey) = KugouCrypto.aesCbcEncryptAutoKey(payload)
        val plain = KugouCrypto.aesCbcDecryptAutoKey(cipherHex, tempKey)
        assertEquals(payload, plain)
    }

    @Test
    fun playlistAesRoundTrips() {
        val payload = """{"brand":"Redmi","device":"marble"}"""
        val (key, b64) = KugouCrypto.playlistAesEncrypt(payload)
        assertEquals(6, key.length)
        assertEquals(payload, KugouCrypto.playlistAesDecrypt(key, b64))
    }

    @Test
    fun rsaRawEncryptProducesFixed128ByteUppercaseHex() {
        val hexLite = KugouCrypto.rsaRawEncryptHex("""{"clienttime_ms":1700000000,"key":"abcdef"}""", useLiteKey = true)
        val hexStd = KugouCrypto.rsaRawEncryptHex("""{"token":"synthetic","clienttime":1700000000}""", useLiteKey = false)
        assertEquals(256, hexLite.length)
        assertEquals(256, hexStd.length)
        assertEquals(hexLite.uppercase(), hexLite)
        assertEquals(hexStd.uppercase(), hexStd)
    }

    @Test
    fun parseImportedCookieSupportsDirectAndWebKuGooFormat() {
        val direct = KugouSessionStore.parseImportedCookie("userid=2489811067; token=tok_xyz; vip_type=6")
        assertEquals("tok_xyz" to "2489811067", direct)

        val web = KugouSessionStore.parseImportedCookie("KuGoo=KugooID=42&NickName=test&t=web_tok")
        assertEquals("web_tok" to "42", web)

        assertNull(KugouSessionStore.parseImportedCookie("token=missing_uid"))
        assertNull(KugouSessionStore.parseImportedCookie("KuGoo=KugooID=0&t=bad"))
    }

    @Test
    fun qualityMappingAndBitrateEstimationWorkHonestly() {
        assertEquals("128", KugouClient.mapYaqmcQualityToKugou("standard"))
        assertEquals("320", KugouClient.mapYaqmcQualityToKugou("high"))
        assertEquals("flac", KugouClient.mapYaqmcQualityToKugou("lossless"))
        assertEquals("high", KugouClient.mapYaqmcQualityToKugou("hi-res"))
        assertEquals("viper_tape", KugouClient.mapYaqmcQualityToKugou("master"))

        assertEquals("standard", KugouClient.mapKugouQualityToYaqmc("128"))
        assertEquals("high", KugouClient.mapKugouQualityToYaqmc("320"))
        assertEquals("lossless", KugouClient.mapKugouQualityToYaqmc("flac"))
        assertEquals("hi-res", KugouClient.mapKugouQualityToYaqmc("high"))
        assertEquals("master", KugouClient.mapKugouQualityToYaqmc("viper_tape"))

        val mp3Low = JSONObject().put("fileSize", 3_194_531.0).put("timeLength", 259.0).put("extName", "mp3")
        assertEquals("128", KugouClient.qualityFromBitrate(mp3Low, "high"))

        val flacHiRes = JSONObject().put("fileSize", 49_649_577.0).put("timeLength", 233.0).put("extName", "flac")
        assertEquals("high", KugouClient.qualityFromBitrate(flacHiRes, "flac"))
    }

    @Test
    fun sessionStorePersistsSignedDaysPerUser() {
        val mem = object : KugouStorage {
            private val s = mutableMapOf<String, String>()
            private val v = mutableMapOf<String, String>()
            override fun getSecret(key: String) = s[key]
            override fun putSecret(key: String, value: String) { s[key] = value }
            override fun removeSecret(key: String) { s.remove(key) }
            override fun getString(key: String) = v[key]
            override fun putString(key: String, value: String) { v[key] = value }
        }
        val store = KugouSessionStore(mem)
        assertFalse(store.hasLoginSession())
        store.saveTokens("tok", "123456")
        assertTrue(store.hasLoginSession())
        assertFalse(store.isSignedToday("123456", "2026-12-29"))
        store.markSignedDay("123456", "2026-12-29")
        assertTrue(store.isSignedToday("123456", "2026-12-29"))
        assertFalse(store.isSignedToday("999999", "2026-12-29"))
        assertNotNull(store.getDevice().mid)
        store.clearSession()
        assertFalse(store.hasLoginSession())
    }

    @Test
    fun playbackModeMappingRoundTripsAllFourModes() {
        val modes = listOf("sequential", "shuffle", "repeat-one", "repeat-all")
        for (mode in modes) {
            val (order, repeat) = org.yaqmc.android.media.PlaybackPersistence.splitMode(mode)
            assertEquals(mode, org.yaqmc.android.media.PlaybackPersistence.deriveMode(order, repeat))
        }
    }

    @Test
    fun cloudV4EnckeyAndEncstrShapesAreValid() {
        val (enckey, encstr) = KugouCrypto.cloudV4EnckeyAndEncstr("sample-token")
        assertTrue(enckey.isNotEmpty() && enckey == enckey.uppercase() && enckey.all { it in '0'..'9' || it in 'A'..'F' })
        assertTrue(encstr.isNotEmpty())
        val decoded = java.util.Base64.getDecoder().decode(encstr)
        assertEquals(0, decoded.size % 16)
    }

    @Test
    fun playlistAesDecryptBytesHandlesRawBinaryCiphertext() {
        val plain = """{"status":1,"error_code":0}"""
        val (shortKey, b64) = KugouCrypto.playlistAesEncrypt(plain)
        val rawBytes = java.util.Base64.getDecoder().decode(b64)
        assertEquals(plain, KugouCrypto.playlistAesDecryptBytes(shortKey, rawBytes))
    }

    @Test
    fun kugouPlaylistCacheReuseMatchesNetease() {
        assertTrue(
            org.yaqmc.android.media.shouldReuseNeteasePlaylistCache(
                engine = "kugou",
                ownerGeneration = 3L,
                playlistEngine = "kugou",
                playlistGeneration = 3L,
                playlistNotEmpty = true,
                queueVersion = 5L,
                lastQueueVersion = 5L,
                nextIndex = 2,
                lastIndex = 2,
                nextDuration = 180_000L,
                lastDuration = 180_000L,
            ),
        )
        assertFalse(
            org.yaqmc.android.media.shouldReuseNeteasePlaylistCache(
                engine = "kugou",
                ownerGeneration = 3L,
                playlistEngine = "netease",
                playlistGeneration = 3L,
                playlistNotEmpty = true,
                queueVersion = 5L,
                lastQueueVersion = 5L,
                nextIndex = 2,
                lastIndex = 2,
                nextDuration = 180_000L,
                lastDuration = 180_000L,
            ),
        )
    }

    @Test
    fun sessionStorePersistsDailyListenSongDoneFlag() {
        val mem = object : KugouStorage {
            val s = mutableMapOf<String, String>()
            val v = mutableMapOf<String, String>()
            override fun getSecret(key: String) = s[key]
            override fun putSecret(key: String, value: String) { s[key] = value }
            override fun removeSecret(key: String) { s.remove(key) }
            override fun getString(key: String) = v[key]
            override fun putString(key: String, value: String) { v[key] = value }
        }
        val store = KugouSessionStore(mem)
        assertEquals("", store.getListenSongDoneDay("123456"))
        store.setListenSongDoneDay("123456", "2026-12-29")
        assertEquals("2026-12-29", store.getListenSongDoneDay("123456"))
        assertEquals("", store.getListenSongDoneDay("999999"))
    }
}
