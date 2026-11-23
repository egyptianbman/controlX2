package com.jwoglom.controlx2.db.historylog

import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryLogCursorMathTest {

    @Test
    fun contiguousFromTop_fullyContiguousReturnsMin() {
        assertEquals(10L, HistoryLogCursorMath.contiguousFromTop((10L..15L).toList(), 15L))
    }

    @Test
    fun contiguousFromTop_singleElementReturnsItself() {
        assertEquals(42L, HistoryLogCursorMath.contiguousFromTop(listOf(42L), 42L))
    }

    @Test
    fun contiguousFromTop_gapStopsRunJustAboveHole() {
        // 13 missing: contiguous run from the top (15) ends at 14.
        assertEquals(14L, HistoryLogCursorMath.contiguousFromTop(listOf(10L, 11L, 12L, 14L, 15L), 15L))
    }

    @Test
    fun contiguousFromTop_gapAtTopYieldsOnlyTop() {
        // 14 missing: only 15 is contiguous from the top.
        assertEquals(15L, HistoryLogCursorMath.contiguousFromTop(listOf(10L, 11L, 12L, 13L, 15L), 15L))
    }

    @Test
    fun missingRanges_emptyWhenFullyContiguous() {
        assertEquals(
            emptyList<Pair<Long, Long>>(),
            HistoryLogCursorMath.missingRanges((10L..15L).toSet(), 10L, 14L)
        )
    }

    @Test
    fun missingRanges_singleMiddleHole() {
        val present = (10L..15L).toSet() - 13L
        assertEquals(
            listOf(13L to 13L),
            HistoryLogCursorMath.missingRanges(present, 10L, 14L)
        )
    }

    @Test
    fun missingRanges_multipleDiscreteHoles() {
        val present = (10L..20L).toSet() - setOf(12L, 13L, 17L)
        assertEquals(
            listOf(12L to 13L, 17L to 17L),
            HistoryLogCursorMath.missingRanges(present, 10L, 19L)
        )
    }

    @Test
    fun missingRanges_holeAtBottomEdge() {
        val present = (10L..20L).toSet() - 10L
        assertEquals(
            listOf(10L to 10L),
            HistoryLogCursorMath.missingRanges(present, 10L, 19L)
        )
    }

    @Test
    fun missingRanges_emptyRangeReturnsNothing() {
        assertEquals(
            emptyList<Pair<Long, Long>>(),
            HistoryLogCursorMath.missingRanges(emptySet(), 15, 10)
        )
    }
}
