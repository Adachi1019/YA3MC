package org.yaqmc.android.netease

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NeteaseProtocolTest {
    private class MemoryStorage : NeteaseStorage {
        private val secrets = mutableMapOf<String, String>()
        private val strings = mutableMapOf<String, String>()
        override fun getSecret(key: String): String? = secrets[key]
        override fun putSecret(key: String, value: String) { secrets[key] = value }
        override fun removeSecret(key: String) { secrets.remove(key) }
        override fun getString(key: String): String? = strings[key]
        override fun putString(key: String, value: String) { strings[key] = value }
    }

    @Test fun eapiEncryptProducesUppercaseHexParams() {
        val result = NeteaseCrypto.eapiEncrypt("/api/login/qrcode/unikey", """{"type":3}""")
        val params = result["params"]
        assertNotNull(params)
        assertTrue(params!!.isNotEmpty())
        assertTrue(params.length % 32 == 0)
        assertTrue(params.all { it in '0'..'9' || it in 'A'..'F' })
    }

    @Test fun weapiEncryptProducesStandard256HexEncSecKey() {
        val result = NeteaseCrypto.weapiEncrypt("""{"trackIds":"[12345]"}""")
        val params = result["params"].orEmpty()
        val encSecKey = result["encSecKey"].orEmpty()
        assertTrue(params.isNotEmpty())
        assertEquals(256, encSecKey.length)
        assertTrue(encSecKey.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test fun sessionStorePersistsStableEapiStateAndCookies() {
        val store = NeteaseSessionStore(MemoryStorage())
        val first = store.eapiState()
        val second = store.eapiState()
        assertEquals(first.deviceId, second.deviceId)
        assertEquals(first.nuid, second.nuid)
        assertEquals(first.wnmcid, second.wnmcid)

        assertFalse(store.hasMusicU())
        store.mergeCookies("MUSIC_U=abc123; __csrf=xyz")
        assertTrue(store.hasMusicU())
        assertTrue(store.hasLoginCookie())

        store.rememberNmtidFromSetCookies(listOf("NMTID=tok999; Path=/; HttpOnly"))
        assertEquals("tok999", store.eapiState().nmtid)

        store.clearSession()
        assertFalse(store.hasLoginCookie())
        // Device fingerprint stays stable across sign-out to avoid risk control.
        assertEquals(first.deviceId, store.eapiState().deviceId)
    }

    @Test fun qrEncoderProducesValidPngDataUriForLoginUrl() {
        val uri = NeteaseQrEncoder.toPngDataUri("https://music.163.com/login?codekey=01234567-89ab-cdef-0123-456789abcdef")
        assertTrue(uri.startsWith("data:image/png;base64,"))
        val png = Base64.getDecoder().decode(uri.substringAfter(','))
        assertTrue(png.size > 100)
        // PNG signature: 89 50 4E 47 0D 0A 1A 0A
        assertEquals(0x89.toByte(), png[0])
        assertEquals(0x50.toByte(), png[1])
        assertEquals(0x4E.toByte(), png[2])
        assertEquals(0x47.toByte(), png[3])
    }

    @Test fun lyricParserSupportsWordSyncedYrcAndLineSyncedLrc() {
        val yrc = "[1000,2000](1000,500,0)你(1500,500,0)好"
        val tlyric = "[00:01.00]Hello"
        val doc = parseNeteaseLyricsToYaqmc("42", "", tlyric, "", yrc)
        assertEquals("word", doc.getString("syncMode"))
        val line = doc.getJSONArray("lines").getJSONObject(0)
        assertEquals("你好", line.getString("text"))
        assertEquals("Hello", line.getString("translation"))
        assertEquals(2, line.getJSONArray("words").length())

        val parenYrc = "[1000,2000](1000,500,0)Hi (you)(1500,500,0)!"
        val parenDoc = parseNeteaseLyricsToYaqmc("44", "", "", "", parenYrc)
        assertEquals("Hi (you)!", parenDoc.getJSONArray("lines").getJSONObject(0).getString("text"))

        val lrcDoc = parseNeteaseLyricsToYaqmc("43", "[00:05.50]测试歌词", "[00:05.50]Test lyric", "", "")
        assertEquals("line", lrcDoc.getString("syncMode"))
        assertEquals("测试歌词", lrcDoc.getJSONArray("lines").getJSONObject(0).getString("text"))
        assertEquals("Test lyric", lrcDoc.getJSONArray("lines").getJSONObject(0).getString("translation"))
    }

    @Test fun qualityTierMappingPrefersReturnedLevelAndFallsBackToBitrate() {
        assertEquals("lossless", neteaseLevelToYaqmcTier("lossless", 999000, "flac", "master"))
        assertEquals("high", neteaseLevelToYaqmcTier("EXHIGH", 320000, "mp3", "hi-res"))
        assertEquals("standard", neteaseLevelToYaqmcTier("standard", 128000, "mp3", "lossless"))
        assertEquals("master", neteaseLevelToYaqmcTier("jymaster", 999000, "flac", "lossless"))
        assertEquals("hi-res", neteaseLevelToYaqmcTier("hires", 1999000, "flac", "lossless"))
        assertEquals("standard", neteaseLevelToYaqmcTier("higher", 192000, "mp3", "high"))
        // Legacy endpoint omits `level`: infer from bitrate / format instead of blindly trusting request.
        assertEquals("high", neteaseLevelToYaqmcTier("", 320000, "mp3", "master"))
        assertEquals("standard", neteaseLevelToYaqmcTier("", 128000, "mp3", "high"))
        assertEquals("lossless", neteaseLevelToYaqmcTier("", 900000, "flac", "master"))
        assertEquals("hi-res", neteaseLevelToYaqmcTier("", 1500000, "flac", "master"))
        assertEquals("lossless", neteaseLevelToYaqmcTier("", 0, "", "lossless"))
    }

    @Test fun downloadStoreSanitizesFileNamesAndExtensions() {
        assertEquals("12345_ab-c", NeteaseDownloadStore.sanitizeFileName("12345/ab-c"))
        assertEquals("track", NeteaseDownloadStore.sanitizeFileName("///"))
        assertEquals("flac", NeteaseDownloadStore.sanitizeExtension("FLAC", "https://example.com/a.mp3?token=1"))
        assertEquals("m4a", NeteaseDownloadStore.sanitizeExtension("", "https://example.com/a.m4a?token=1"))
        assertEquals("mp3", NeteaseDownloadStore.sanitizeExtension("unknown", "https://example.com/audio"))
    }

    @Test fun playlistMutationPayloadAndStatusMatchNeteaseManipulateApi() {
        val singleIds = buildNeteaseTrackIdsJson("12345", duplicate = false)
        val dupIds = buildNeteaseTrackIdsJson("12345", duplicate = true)
        assertEquals("[\"12345\"]", singleIds)
        assertEquals("[\"12345\",\"12345\"]", dupIds)

        val addPayload = buildNeteaseManipulatePlaylistPayload("98765", singleIds, add = true)
        assertEquals("add", addPayload.getString("op"))
        assertEquals("98765", addPayload.getString("pid"))
        assertEquals("[\"12345\"]", addPayload.getString("trackIds"))
        assertEquals("true", addPayload.getString("imme"))

        val delPayload = buildNeteaseManipulatePlaylistPayload("98765", "[12345]", add = false)
        assertEquals("del", delPayload.getString("op"))

        // Nested body.code overrides outer 200 wrapper.
        val nested502 = org.json.JSONObject("""{"code":200,"body":{"code":502,"message":"歌单内歌曲重复"}}""")
        assertEquals(502, extractNeteasePlaylistMutationCode(nested502))
        assertEquals("reconciled", classifyNeteasePlaylistMutationStatus(502, add = true))
        assertEquals("rejected", classifyNeteasePlaylistMutationStatus(502, add = false))

        assertEquals("applied", classifyNeteasePlaylistMutationStatus(200, add = true))
        assertEquals("rejected", classifyNeteasePlaylistMutationStatus(400, add = true))
        assertEquals("rejected", classifyNeteasePlaylistMutationStatus(512, add = true))
    }

    @Test fun qualityFallbackStopsEarlyWhenLowerTiersCannotHelp() {
        assertTrue(shouldStopNeteaseQualityFallback(code = 403, fee = 0, hasTrial = false, urlBlank = true, isVip = true, isSvip = true))
        assertTrue(shouldStopNeteaseQualityFallback(code = 404, fee = 1, hasTrial = false, urlBlank = true, isVip = true, isSvip = false))
        assertTrue(shouldStopNeteaseQualityFallback(code = 200, fee = 0, hasTrial = false, urlBlank = true, isVip = false, isSvip = false))
        assertTrue(shouldStopNeteaseQualityFallback(code = 200, fee = 4, hasTrial = false, urlBlank = true, isVip = true, isSvip = false))
        assertTrue(shouldStopNeteaseQualityFallback(code = 200, fee = 1, hasTrial = true, urlBlank = false, isVip = false, isSvip = false))
        assertFalse(shouldStopNeteaseQualityFallback(code = 200, fee = 1, hasTrial = true, urlBlank = false, isVip = true, isSvip = false))
        assertFalse(shouldStopNeteaseQualityFallback(code = 200, fee = 0, hasTrial = false, urlBlank = false, isVip = false, isSvip = false))
    }
}
