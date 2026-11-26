package com.jwoglom.controlx2.shared.util

import kotlin.math.max

/**
 * Compute the sorted contiguous gaps in [min, max] not covered by [present].
 *
 * [present] must be sorted ascending and unique; returns an empty list when the full range is
 * present. Used by the HistoryLogFetcher backfill to find the seqId bands a reconnect must refetch.
 * Shared by the mobile and wear fetchers so the gap math lives in one place.
 */
fun getMissingIds(present: List<Long>, min: Long, max: Long): List<LongRange> {
    if (present.isEmpty()) {
        return listOf(min..max)
    }
    val missing = mutableListOf<LongRange>()
    if (present[0] > min) {
        missing.add(min until present[0])
    }
    var prev: Long = present[0]
    for ((k, i) in present.withIndex()) {
        if (k == 0) continue
        if (i > prev + 1) {
            missing.add(prev + 1..i - 1)
        }
        prev = i
    }
    if (prev < max) {
        missing.add(prev + 1..max)
    }
    return missing
}

/**
 * Drop gaps that sit entirely at/below the retention floor (terminal — the pump deleted them)
 * and clamp the rest to the floor. An empty/unknown floor (firstSequenceNum <= 0) leaves gaps
 * untouched; retention moves the floor forward over time, so they are re-evaluated next cycle.
 */
fun clampGapsToFloor(gaps: List<LongRange>, firstSequenceNum: Long): List<LongRange> {
    if (firstSequenceNum <= 0) return gaps
    val clamped = ArrayList<LongRange>()
    for (range in gaps) {
        val start = max(range.first, firstSequenceNum)
        if (start <= range.last) clamped.add(start..range.last)
    }
    return clamped
}

/**
 * Start of the backfill window for a reconnect.
 *
 * When the retention floor is known ([floorKnown]), refetch the full [firstSequenceNum, latest]
 * band so every recoverable record is re-fetched and no band below [latest] is silently dropped.
 * Before the first status response the floor is unknown (firstSequenceNum == 0 is ambiguous with a
 * real floor of 0), so bound to the recent [historyCount] records until then.
 */
fun guaranteedFillWindowStart(
    latest: Long,
    firstSequenceNum: Long,
    floorKnown: Boolean,
    historyCount: Long,
): Long = if (floorKnown) firstSequenceNum else max(latest - historyCount + 1, firstSequenceNum)
