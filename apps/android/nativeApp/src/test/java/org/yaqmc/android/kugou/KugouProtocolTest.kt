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
    fun krcDecodeAndParseExtractsWordsTranslationAndRomanization() {
        val langObj = org.json.JSONObject()
            .put(
                "content",
                org.json.JSONArray()
                    .put(
                        org.json.JSONObject()
                            .put("type", 1)
                            .put(
                                "lyricContent",
                                org.json.JSONArray()
                                    .put(org.json.JSONArray().put("这是第一句翻译"))
                                    .put(org.json.JSONArray().put(""))
                                    .put(org.json.JSONArray().put("这是第二句翻译")),
                            ),
                    )
                    .put(
                        org.json.JSONObject()
                            .put("type", 0)
                            .put(
                                "lyricContent",
                                org.json.JSONArray()
                                    .put(org.json.JSONArray().put("ko").put("no").put("yo").put("ru"))
                                    .put(org.json.JSONArray())
                                    .put(org.json.JSONArray().put("a").put("ri").put("ga").put("to")),
                            ),
                    ),
            )
        val langB64 = java.util.Base64.getEncoder().encodeToString(langObj.toString().toByteArray(Charsets.UTF_8))
        val krcPlain = buildString {
            appendLine("[id:$00000000]")
            appendLine("[ar:Tester]")
            appendLine("[language:$langB64]")
            appendLine("[1000,2000]<0,500,0>こ<500,500,0>の<1000,500,0>夜")
            appendLine("[3000,500]")
            appendLine("[4000,2000]<0,400,0>あ<400,400,0>り<800,400,0>が<1200,400,0>と")
        }

        // Encode synthetic KRC payload: zlib deflate -> XOR 16-byte key -> prepend "krc1" -> Base64.
        val deflater = java.util.zip.Deflater()
        deflater.setInput(krcPlain.toByteArray(Charsets.UTF_8))
        deflater.finish()
        val deflatedOut = java.io.ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            deflatedOut.write(buf, 0, n)
        }
        deflater.end()
        val deflated = deflatedOut.toByteArray()
        val key = byteArrayOf(
            0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
            0x51, 0x36, 0x31, 0x2D, 0xCE.toByte(), 0xD2.toByte(), 0x6E, 0x69,
        )
        val packed = ByteArray(4 + deflated.size)
        packed[0] = 'k'.code.toByte()
        packed[1] = 'r'.code.toByte()
        packed[2] = 'c'.code.toByte()
        packed[3] = '1'.code.toByte()
        for (i in deflated.indices) {
            packed[4 + i] = (deflated[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        val b64Krc = java.util.Base64.getEncoder().encodeToString(packed)

        val decoded = KugouClient.decodeKugouLyricContent(b64Krc, fmt = "krc", contentType = 0)
        assertTrue(decoded.contains("[language:"))

        val parsed = KugouClient.parseKrcToCoreJson("hash123", decoded)
        assertEquals("word", parsed.getString("syncMode"))
        val lines = parsed.getJSONArray("lines")
        assertEquals(2, lines.length())

        val line0 = lines.getJSONObject(0)
        assertEquals("この夜", line0.getString("text"))
        assertEquals("这是第一句翻译", line0.getString("translation"))
        assertEquals("ko no yo ru", line0.getString("romanization"))
        assertEquals(3, line0.getJSONArray("words").length())
        assertEquals(1000L, line0.getJSONArray("words").getJSONObject(0).getLong("startMs"))
        assertEquals(1500L, line0.getJSONArray("words").getJSONObject(0).getLong("endMs"))

        val line1 = lines.getJSONObject(1)
        assertEquals("ありがと", line1.getString("text"))
        assertEquals("这是第二句翻译", line1.getString("translation"))
        assertEquals("a ri ga to", line1.getString("romanization"))
    }

    @Test
    fun krcEnglishSongWithChineseTranslationInType0MapsToTranslation() {
        val langObj = org.json.JSONObject()
            .put(
                "content",
                org.json.JSONArray().put(
                    org.json.JSONObject()
                        .put("type", 0)
                        .put(
                            "lyricContent",
                            org.json.JSONArray()
                                .put(org.json.JSONArray().put("你好世界"))
                                .put(org.json.JSONArray().put("再见星空")),
                        ),
                ),
            )
        val langB64 = java.util.Base64.getEncoder().encodeToString(langObj.toString().toByteArray(Charsets.UTF_8))
        val krcPlain = buildString {
            appendLine("[language:$langB64]")
            appendLine("[1000,1500]<0,500,0>Hello <500,500,0>world")
            appendLine("[3000,1500]<0,500,0>Goodbye <500,500,0>sky")
        }
        val parsed = KugouClient.parseKrcToCoreJson("en1", krcPlain)
        val lines = parsed.getJSONArray("lines")
        assertEquals(2, lines.length())
        assertEquals("你好世界", lines.getJSONObject(0).getString("translation"))
        assertEquals("", lines.getJSONObject(0).getString("romanization"))
        assertEquals("再见星空", lines.getJSONObject(1).getString("translation"))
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

        // Grade baseline d_sec must persist monotonically per user and ignore regressive values.
        assertEquals(0L, store.getGradeSyncedDsec("123456"))
        store.setGradeSyncedDsec("123456", 5400L)
        assertEquals(5400L, store.getGradeSyncedDsec("123456"))
        store.setGradeSyncedDsec("123456", 3000L)
        assertEquals(5400L, store.getGradeSyncedDsec("123456"))
        store.setGradeSyncedDsec("123456", 5640L)
        assertEquals(5640L, store.getGradeSyncedDsec("123456"))
        assertEquals(0L, store.getGradeSyncedDsec("999999"))
    }
}
