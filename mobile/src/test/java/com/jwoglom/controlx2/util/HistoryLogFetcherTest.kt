package com.jwoglom.controlx2.util

import com.google.common.primitives.UnsignedInts.toLong
import org.junit.Assert
import org.junit.Test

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
}