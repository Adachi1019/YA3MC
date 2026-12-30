package org.yaqmc.android.nativeui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeStatisticsTest {
    @Test
    fun parseNormalizesDailyTrendChronologicallyAndDeduplicates() {
        val daily = JSONArray()
            .put(JSONObject().put("dayStartMs", 3000L).put("listenedMs", 5000L))
            .put(JSONObject().put("dayStartMs", 0L).put("listenedMs", 9000L))
            .put(JSONObject().put("dayStartMs", -100L).put("listenedMs", 9000L))
            .put(JSONObject().put("dayStartMs", 1000L).put("listenedMs", 2000L))
            .put(JSONObject().put("dayStartMs", 2000L).put("listenedMs", -50L))
            .put(JSONObject().put("dayStartMs", 1000L).put("listenedMs", 3000L))

        val snapshot = NativeStatisticsSnapshot.parse(JSONObject().put("daily", daily))

        assertEquals(
            listOf(
                StatisticsDay(0L, 18000L),
                StatisticsDay(1000L, 5000L),
                StatisticsDay(2000L, 0L),
                StatisticsDay(3000L, 5000L),
            ),
            snapshot.daily,
        )
        assertEquals(3000L, snapshot.daily.filter { it.startMs > 0L }.asReversed().first().startMs)
    }
}
