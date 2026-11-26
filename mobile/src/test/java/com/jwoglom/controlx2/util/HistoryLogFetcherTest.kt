package com.jwoglom.controlx2.util

import com.google.common.primitives.UnsignedInts.toLong
import org.junit.Assert
import org.junit.Test
import com.jwoglom.controlx2.shared.util.clampGapsToFloor
import com.jwoglom.controlx2.shared.util.getMissingIds
import com.jwoglom.controlx2.shared.util.guaranteedFillWindowStart

class HistoryLogFetcherTest {
    fun rng(x: IntRange): LongRange {
        return LongRange(toLong(x.first), toLong(x.last))
    }
    @Test
    fun getMissingIds_allFull() {
        Assert.assertEquals(listOf<LongRange>(), getMissingIds(listOf(100), 100, 100))
        Assert.assertEquals(listOf<LongRange>(), getMissingIds(listOf(100,101,102), 100, 102))
    }

    @Test
    fun getMissingIds_singleMissing() {
        Assert.assertEquals(listOf(rng(101..101)), getMissingIds(listOf(100,102), 100, 102))
        Assert.assertEquals(listOf(rng(103..103)), getMissingIds(listOf(100,101,102,104,105), 100, 105))
    }

    @Test
    fun getMissingIds_missingAtStart() {
        Assert.assertEquals(listOf(rng(100..100)), getMissingIds(listOf(101,102,103), 100, 103))
        Assert.assertEquals(listOf(rng(100..101)), getMissingIds(listOf(102,103), 100, 103))
    }

    @Test
    fun getMissingIds_missingAtEnd() {
        Assert.assertEquals(listOf(rng(103..103)), getMissingIds(listOf(100,101,102), 100, 103))
        Assert.assertEquals(listOf(rng(103..104)), getMissingIds(listOf(100,101,102), 100, 104))
    }

    @Test
    fun getMissingIds_missingStartAndEnd() {
        Assert.assertEquals(listOf(rng(100..100), rng(105..105)), getMissingIds(listOf(101,102,103,104), 100, 105))
        Assert.assertEquals(listOf(rng(100..101), rng(105..106)), getMissingIds(listOf(102,103,104), 100, 106))
    }
    @Test
    fun getMissingIds_missingStartEndAndMiddle() {
        Assert.assertEquals(listOf(rng(100..100), rng(103..103), rng(105..105)), getMissingIds(listOf(101,102,104), 100, 105))
        Assert.assertEquals(listOf(rng(100..101), rng(103..103), rng(105..106)), getMissingIds(listOf(102,104), 100, 106))
        Assert.assertEquals(listOf(rng(100..110), rng(115..120), rng(125..130)), getMissingIds(listOf(111,112,113,114,121,122,123,124), 100, 130))
        Assert.assertEquals(listOf(rng(100..110), rng(115..120), rng(125..130), rng(135..140)), getMissingIds(listOf(111,112,113,114,121,122,123,124,131,132,133,134), 100, 140))
    }
    @Test
    fun clampGapsToFloor_unknownFloorLeavesGaps() {
        // firstSequenceNum <= 0 means "unknown yet" — nothing is terminal, return as-is.
        val gaps = listOf(rng(100..101), rng(105..106))
        Assert.assertEquals(gaps, clampGapsToFloor(gaps, 0))
        Assert.assertEquals(gaps, clampGapsToFloor(gaps, -1))
    }

    @Test
    fun clampGapsToFloor_dropsGapsEntirelyBelowFloor() {
        // A gap at/below the retention floor was deleted by the pump — terminal, skip it.
        val gaps = listOf(rng(100..101), rng(105..106))
        Assert.assertEquals(listOf(rng(105..106)), clampGapsToFloor(gaps, 102))
        Assert.assertEquals(listOf(rng(105..106)), clampGapsToFloor(gaps, 103))
    }

    @Test
    fun clampGapsToFloor_clampsGapStartingBelowFloor() {
        // Gap straddling the floor: keep it but start the fetch at the floor.
        val gaps = listOf(rng(100..104))
        Assert.assertEquals(listOf(rng(102..104)), clampGapsToFloor(gaps, 102))
    }

    @Test
    fun clampGapsToFloor_gapAtFloorKept() {
        // Gap starting exactly at the floor is kept (start == last is valid).
        val gaps = listOf(rng(100..100), rng(105..106))
        Assert.assertEquals(listOf(rng(100..100), rng(105..106)), clampGapsToFloor(gaps, 100))
    }

    @Test
    fun clampGapsToFloor_gapAboveFloorUnchanged() {
        val gaps = listOf(rng(105..106))
        Assert.assertEquals(gaps, clampGapsToFloor(gaps, 100))
    }

    @Test
    fun clampGapsToFloor_mixedGaps() {
        val gaps = listOf(rng(100..101), rng(102..104), rng(110..115))
        // floor 103: drop 100-101, clamp 102-104 -> 103-104, keep 110-115.
        Assert.assertEquals(
            listOf(rng(103..104), rng(110..115)),
            clampGapsToFloor(gaps, 103)
        )
    }

    @Test
    fun guaranteedFillWindowStart_unknownFloorBoundsToRecentWindow() {
        // Before the first status response the floor is unknown: bound to the recent 5k, never
        // blast the whole retention. This is the pre-fix behaviour we must keep.
        val latest = 167_525L
        Assert.assertEquals(latest - InitialHistoryLogCount + 1, guaranteedFillWindowStart(latest, 0, floorKnown = false, InitialHistoryLogCount.toLong()))
        // Even with a real low floor, unknown floor must not start the fill from 0 yet.
        Assert.assertEquals(latest - InitialHistoryLogCount + 1, guaranteedFillWindowStart(latest, 0, floorKnown = false, 5000L))
    }

    @Test
    fun guaranteedFillWindowStart_knownFloorFillsFromFloor() {
        // Once the floor is known, fill from it so no recoverable band below latest-5000 is
        // silently dropped on reconnect — the regression the fix closes.
        val latest = 167_525L
        Assert.assertEquals(0L, guaranteedFillWindowStart(latest, 0, floorKnown = true, InitialHistoryLogCount.toLong()))
    }

    @Test
    fun guaranteedFillWindowStart_knownFloorAboveZero() {
        val latest = 200_000L
        Assert.assertEquals(130_000L, guaranteedFillWindowStart(latest, 130_000, floorKnown = true, 5000L))
        // Unknown floor with a DB already near the top bounds to the recent 5k, above the floor.
        Assert.assertEquals(195_001L, guaranteedFillWindowStart(latest, 130_000, floorKnown = false, 5000L))
    }
}