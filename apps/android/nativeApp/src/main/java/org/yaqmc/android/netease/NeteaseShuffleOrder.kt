package org.yaqmc.android.netease

import kotlin.random.Random

/**
 * Maintains a stable, deterministic traversal order of entry IDs while NetEase shuffle mode is on,
 * so the visible queue (`upcomingQueueEntryIds`), `MediaSession`, `Next`/`Previous`, drag reorder,
 * and background playlist expansion all agree on the exact shuffled order.
 */
internal class NeteaseShuffleOrder {
    private val order = mutableListOf<String>()

    val isEmpty: Boolean get() = order.isEmpty()

    fun ids(): List<String> = order.toList()

    fun clear() {
        order.clear()
    }

    /** Rebuilds the shuffled list over [allIds], placing [anchorId] at index 0 when present. */
    fun rebuild(allIds: List<String>, anchorId: String?, random: Random = Random.Default) {
        order.clear()
        val unique = allIds.distinct()
        if (unique.isEmpty()) return
        if (anchorId != null && anchorId in unique) {
            order.add(anchorId)
            order.addAll(unique.filter { it != anchorId }.shuffled(random))
        } else {
            order.addAll(unique.shuffled(random))
        }
    }

    /**
     * Splices newly appended track IDs (e.g. background expansion from 50 -> 370 songs) into the
     * upcoming portion after [currentId] and shuffles that upcoming segment so later pages are
     * mixed evenly instead of clustered at the tail.
     */
    fun appendShuffled(newIds: List<String>, currentId: String?, random: Random = Random.Default) {
        if (newIds.isEmpty()) return
        val existing = order.toHashSet()
        val fresh = newIds.filter { it !in existing }.distinct()
        if (fresh.isEmpty()) return
        if (order.isEmpty()) {
            rebuild(fresh, currentId, random)
            return
        }
        val pos = if (currentId != null) order.indexOf(currentId) else -1
        if (pos < 0) {
            val mixed = (order + fresh).shuffled(random)
            order.clear()
            order.addAll(mixed)
            return
        }
        val keepHead = order.subList(0, pos + 1).toList()
        val mixedTail = (order.subList(pos + 1, order.size) + fresh).shuffled(random)
        order.clear()
        order.addAll(keepHead)
        order.addAll(mixedTail)
    }

    /** Keeps existing order for tracks still present and mixes in any missing IDs after [currentId]. */
    fun syncWith(allIds: List<String>, currentId: String?, random: Random = Random.Default) {
        val valid = allIds.toHashSet()
        order.retainAll(valid)
        appendShuffled(allIds, currentId, random)
    }

    fun remove(entryId: String) {
        order.remove(entryId)
    }

    fun moveNextAfterCurrent(entryId: String, currentId: String?) {
        if (entryId == currentId) return
        val from = order.indexOf(entryId)
        val cur = if (currentId != null) order.indexOf(currentId) else -1
        if (from < 0 || cur < 0) return
        order.removeAt(from)
        val newCur = order.indexOf(currentId)
        val insertAt = (newCur + 1).coerceIn(0, order.size)
        order.add(insertAt, entryId)
    }

    fun moveToIndex(entryId: String, targetIndex: Int) {
        val from = order.indexOf(entryId)
        if (from < 0) return
        val clamped = targetIndex.coerceIn(0, order.lastIndex)
        order.removeAt(from)
        order.add(clamped, entryId)
    }

    fun upcomingAfter(currentId: String?): List<String> {
        if (order.isEmpty()) return emptyList()
        val pos = if (currentId != null) order.indexOf(currentId) else -1
        return if (pos >= 0) order.subList(pos + 1, order.size).toList() else order.toList()
    }

    fun nextAfter(currentId: String?, allowWrap: Boolean, random: Random = Random.Default): String? {
        if (order.isEmpty()) return null
        val pos = if (currentId != null) order.indexOf(currentId) else -1
        if (pos >= 0 && pos + 1 < order.size) return order[pos + 1]
        if (!allowWrap) return null
        // End of cycle: reshuffle and avoid immediately repeating the just-finished song.
        val all = order.toList()
        order.clear()
        order.addAll(all.shuffled(random))
        if (order.size > 1 && order.first() == currentId) {
            val swapWith = 1 + random.nextInt(order.size - 1)
            val tmp = order[0]
            order[0] = order[swapWith]
            order[swapWith] = tmp
        }
        return order.first()
    }

    fun previousBefore(currentId: String?, allowWrap: Boolean): String? {
        if (order.isEmpty()) return null
        val pos = if (currentId != null) order.indexOf(currentId) else -1
        if (pos > 0) return order[pos - 1]
        return if (allowWrap) order.last() else null
    }
}
