package com.jwoglom.controlx2.pump

import com.jwoglom.pumpx2.pump.messages.response.currentStatus.HistoryLogStatusResponse
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HistoryLog
import kotlinx.coroutines.CoroutineScope

/**
 * Interface for history log fetching, abstracting the concrete HistoryLogFetcher
 * so PumpCommHandler doesn't depend on mobile-app DB classes.
 */
interface PumpHistoryLogFetcher {
    suspend fun onStatusResponse(message: HistoryLogStatusResponse, scope: CoroutineScope)
    suspend fun onStreamResponse(log: HistoryLog)
    fun cancel()
    /** Backfill tier: refill gaps below the contiguous cursor (10 min timer). */
    suspend fun runBackfill()
    /** Historical backfill: refill from [fromSeqId] to the latest seqId (user-triggered download). */
    suspend fun runBackfillToLatest(fromSeqId: Long)
}
