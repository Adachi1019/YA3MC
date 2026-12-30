package org.yaqmc.android.netease

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class NeteaseShuffleOrderTest {
    @Test fun rebuildKeepsAnchorFirstAndIncludesAllUniqueIds() {
        val shuffle = NeteaseShuffleOrder()
        val ids = (1..20).map { "e$it" }
        shuffle.rebuild(ids, anchorId = "e7", random = Random(42))
        val result = shuffle.ids()
        assertEquals("e7", result.first())
        assertEquals(ids.toSet(), result.toSet())
        assertEquals(ids.size, result.size)
        // Deterministic seed produces a real permutation, not sequential order.
        assertNotEquals(ids.filter { it != "e7" }, result.drop(1))
    }

    @Test fun appendShuffledMixesNewPagesWithoutDisturbingHeadOrCurrent() {
        val shuffle = NeteaseShuffleOrder()
        val page1 = (1..10).map { "e$it" }
        shuffle.rebuild(page1, anchorId = "e1", random = Random(1))
        val played = shuffle.ids()[1]
        val upcomingBefore = shuffle.upcomingAfter(played)
        val page2 = (11..50).map { "e$it" }
        shuffle.appendShuffled(page2, currentId = played, random = Random(2))

        val after = shuffle.ids()
        assertEquals(50, after.size)
        assertEquals(played, after[1])
        assertEquals("e1", after[0])
        val upcomingAfter = shuffle.upcomingAfter(played)
        assertEquals((upcomingBefore + page2).toSet(), upcomingAfter.toSet())
        // New IDs should be interspersed inside the first half of the upcoming queue, not stuck at the tail.
        val firstTen = upcomingAfter.take(10)
        assertTrue(firstTen.any { it.removePrefix("e").toInt() > 10 })
    }

    @Test fun nextAndPreviousTraverseTheVisibleOrderAndWrapWithoutRepeating() {
        val shuffle = NeteaseShuffleOrder()
        shuffle.rebuild(listOf("a", "b", "c", "d"), anchorId = "b", random = Random(7))
        val seq = shuffle.ids()
        assertEquals(seq[1], shuffle.nextAfter(seq[0], allowWrap = false))
        assertEquals(seq[2], shuffle.nextAfter(seq[1], allowWrap = false))
        assertEquals(seq[1], shuffle.previousBefore(seq[2], allowWrap = false))
        assertNull(shuffle.nextAfter(seq.last(), allowWrap = false))
        assertNull(shuffle.previousBefore(seq.first(), allowWrap = false))

        val wrappedNext = shuffle.nextAfter(seq.last(), allowWrap = true, random = Random(9))
        assertNotNull(wrappedNext)
        assertNotEquals(seq.last(), wrappedNext)
    }

    @Test fun moveNextAndReorderUpdateTraversalOrder() {
        val shuffle = NeteaseShuffleOrder()
        shuffle.rebuild(listOf("a", "b", "c", "d"), anchorId = "a", random = Random(5))
        val last = shuffle.ids().last()
        shuffle.moveNextAfterCurrent(last, currentId = "a")
        assertEquals(last, shuffle.upcomingAfter("a").first())

        val tail = shuffle.ids().last()
        shuffle.moveToIndex(tail, 2)
        assertEquals(tail, shuffle.ids()[2])
    }
}
