package com.jwoglom.controlx2.util

import android.util.LruCache
import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.pump.PumpHistoryLogFetcher
import com.jwoglom.controlx2.pump.PumpSession
import com.jwoglom.pumpx2.pump.messages.request.currentStatus.HistoryLogRequest
import com.jwoglom.pumpx2.pump.messages.response.currentStatus.HistoryLogStatusResponse
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HistoryLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.lang.Long.max
import java.lang.Long.min
import java.time.LocalDateTime
import java.time.ZoneId

const val InitialHistoryLogCount = 5000
const val FetchGroupTimeoutMs = 4000
// Recent tier window size: records pulled every status-response cycle. Same value as the mobile HistoryLogFetcher.
const val RECENT_WINDOW_LOGS = 100L

class HistoryLogFetcher(
    private val historyLogRepo: HistoryLogRepo,
    val pumpSid: Int,
    private val commandSender: suspend (startSeqId: Long, count: Int) -> Unit,
    private val autoFetchEnabled: () -> Boolean = { true },
    private val canRequest: () -> Boolean = { true },
    private val broadcastCallback: ((HistoryLogItem) -> Unit)? = null,
    private val requestDelayMs: Long = 1000,
    private val pollIntervalMs: Long = 500,
    private val fetchGroupTimeoutMs: Long = FetchGroupTimeoutMs.toLong()
) : PumpHistoryLogFetcher {
    private var recentSeqIds = LruCache<Long, Long>(256)
    private var latestSeqId: Long = 0
    // Retention floor from the latest HistoryLogStatusResponse. Both tiers clamp fetch windows to
    // it: records at/below it were retention-deleted by the pump and are terminal. 0 = unknown yet.
    @Volatile
    private var firstSequenceNum: Long = 0

    private val triggerRangeMutex = Mutex()
    private val statusResponseLock = Mutex()
    private val streamResponseLock = Mutex()
    @Volatile
    private var cancelled = false

    constructor(
        historyLogRepo: HistoryLogRepo,
        pumpSid: Int,
        pumpSession: PumpSession,
        autoFetchEnabled: () -> Boolean = { true },
        broadcastCallback: ((HistoryLogItem) -> Unit)? = null
    ) : this(
        historyLogRepo = historyLogRepo,
        pumpSid = pumpSid,
        commandSender = { start, count -> pumpSession.sendCommand(HistoryLogRequest(start, count)) },
        autoFetchEnabled = autoFetchEnabled,
        canRequest = { pumpSession.isActive },
        broadcastCallback = broadcastCallback
    )

    override fun cancel() {
        cancelled = true
    }

    private fun shouldContinue(): Boolean {
        return !cancelled && autoFetchEnabled() && canRequest()
    }

    private suspend fun request(start: Long, count: Int) {
        if (!shouldContinue()) {
            Timber.i("HistoryLogFetcher.request skipped start=$start count=$count")
            return
        }
        commandSender(start, count)
    }

    private suspend fun triggerRange(startLog: Long, endLog: Long) {
        triggerRangeMutex.withLock {
            Timber.i("HistoryLogFetcher.triggerRange<lock>")
            triggerRangeInternal(startLog, endLog)
            Timber.i("HistoryLogFetcher.triggerRange<unlock>")
        }
    }

    private suspend fun triggerRangeInternal(
        startLog: Long,
        endLog: Long
    )  {
        if (!shouldContinue()) {
            Timber.i("HistoryLogFetcher.triggerRange skipped $startLog - $endLog")
            return
        }
        Timber.i("HistoryLogFetcher.triggerRange($startLog, $endLog)")
        val chunkSize = 32
        var num = 1
        var totalNums = 1
        for (i in startLog..endLog step chunkSize.toLong()) {
            totalNums++
        }

        var i = endLog
        outer@ while (i >= startLog) {
            if (!shouldContinue()) {
                Timber.i("HistoryLogFetcher.triggerRange stopping early at $i")
                return
            }
            val count = min(chunkSize.toLong(), i - startLog + 1).toInt()
            val startI = i - count + 1
            Timber.i("HistoryLogFetcher.triggerRangeStart $startI - $i ($count)")

            request(i, count)

            delay(requestDelayMs)

            var waitTimeMs = 0L
            while (true) {
                if (!shouldContinue()) {
                    Timber.i("HistoryLogFetcher.triggerRange poll stopping early at $startI - $i")
                    return
                }
                delay(pollIntervalMs)
                waitTimeMs += pollIntervalMs
                val dbCount = historyLogRepo.getCount(pumpSid, startI, i).firstOrNull() ?: 0
                Timber.d("HistoryLogFetcher dbCount=${dbCount} / count=$count")
                if (dbCount >= count) {
                    break
                }
                if (waitTimeMs >= fetchGroupTimeoutMs) {
                    Timber.i("HistoryLogFetcher subset $startI - $i timed out: latest=$latestSeqId waitTime=$waitTimeMs")
                    i = startI - 1
                    continue@outer
                }
            }
            Timber.i("HistoryLogFetcher.triggerRangeDone $startI - $i: latest=$latestSeqId")
            num++
            i = startI - 1
        }
    }
    override suspend fun onStatusResponse(message: HistoryLogStatusResponse, scope: CoroutineScope) {
        if (!shouldContinue()) return
        statusResponseLock.withLock {
            Timber.i("HistoryLogFetcher.onStatusResponse<lock>")
            onStatusResponseInternal(message, scope)
            Timber.i("HistoryLogFetcher.onStatusResponse<unlock>")
        }
    }

    private suspend fun onStatusResponseInternal(message: HistoryLogStatusResponse, scope: CoroutineScope) {
        Timber.i("HistoryLogFetcher.onStatusResponse")
        // Refresh the retention floor; both tiers clamp to it.
        firstSequenceNum = message.firstSequenceNum
        val last = message.lastSequenceNum

        // Recent tier: pull the most recent RECENT_WINDOW_LOGS records every cycle. This is the
        // latency path on the watch. The window is wide enough that a timed-out chunk stays in
        // scope for cross-cycle retry before the window slides past it.
        val recentStart = max(last - RECENT_WINDOW_LOGS + 1, firstSequenceNum)
        val recentEnd = last

        val dbLatest = historyLogRepo.getLatest(pumpSid).firstOrNull()
        Timber.i("HistoryLogFetcher.onStatusResponse: db latest=${dbLatest?.seqId} pump last=$last first=${message.firstSequenceNum} (recent window $recentStart-$recentEnd)")

        scope.launch {
            if (!shouldContinue()) {
                Timber.i("HistoryLogFetcher.onStatusResponse: cancelled before recent tier")
                return@launch
            }
            val present = historyLogRepo.getAllIds(pumpSid, recentStart, recentEnd)
            val missing = getMissingIds(present, recentStart, recentEnd)
            Timber.i("HistoryLogFetcher.onStatusResponse: recent window missing=$missing")
            for (range in missing.reversed()) {
                if (!shouldContinue()) {
                    Timber.i("HistoryLogFetcher.onStatusResponse: cancelled during recent tier")
                    return@launch
                }
                triggerRange(range.first, range.last)
            }
            Timber.i("HistoryLogFetcher.onStatusResponse: recent tier done")
        }
    }

    override suspend fun onStreamResponse(log: HistoryLog) {
        streamResponseLock.withLock {
            if (recentSeqIds.get(log.sequenceNum) != null) {
                Timber.d("HistoryLogFetcher onStreamResponse skip duplicate ${log.sequenceNum}")
                return@withLock
            }
            Timber.d("HistoryLogFetcher onStreamResponse ${log.sequenceNum}")
            val item = HistoryLogItem(
                seqId = log.sequenceNum,
                pumpSid = pumpSid,
                typeId = log.typeId(),
                cargo = log.cargo,
                pumpTimeSec = log.pumpTimeSec,
                pumpTime = LocalDateTime.ofInstant(log.pumpTimeSecInstant, ZoneId.systemDefault()),
                addedTime = LocalDateTime.now()
            )
            historyLogRepo.insert(item)
            latestSeqId = max(latestSeqId, log.sequenceNum)
            recentSeqIds.put(log.sequenceNum, log.sequenceNum)
            broadcastCallback?.invoke(item)
        }
    }
    /**
     * Backfill tier: keep the DB contiguous up to its latest seqId. Runs on a slow (10 min) timer
     * (see WearPumpCommService). Computes the cursor (lowest contiguous seqId from the top) and
     * refills any gaps below it, advancing the cursor. Does nothing when already contiguous.
     *
     * On a fresh/small DB this establishes the floor by fetching ~5k records; subsequent cycles
     * are incremental. Gaps are retried every cycle with no attempt cap; only records the pump
     * retention-deleted (below firstSequenceNum) are terminal and skipped. No progress bar on the
     * watch — the periodic sync worker handles nocturne uploads on its own cadence.
     */
    override suspend fun runBackfill() {
        if (!shouldContinue()) return
        val latest = historyLogRepo.getLatest(pumpSid).firstOrNull()?.seqId ?: return
        val cursor = historyLogRepo.contiguousFromTop(pumpSid)
        val span = cursor?.let { latest - it + 1 } ?: 0L

        if (cursor == null || span < InitialHistoryLogCount) {
            val windowStart = max(latest - InitialHistoryLogCount + 1, firstSequenceNum)
            val gaps = getMissingIds(
                historyLogRepo.getAllIds(pumpSid, windowStart, latest), windowStart, latest
            )
            val fillable = clampGapsToFloor(gaps, firstSequenceNum)
            if (fillable.isNotEmpty()) {
                Timber.i("HistoryLogFetcher.runBackfill: floor-fill window=$windowStart-$latest gaps=$fillable")
                for (range in fillable.reversed()) triggerRange(range.first, range.last)
            }
            return
        }

        val gaps = historyLogRepo.missingRanges(pumpSid, cursor).map { it.first..it.second }
        val fillable = clampGapsToFloor(gaps, firstSequenceNum)
        if (fillable.isEmpty()) {
            Timber.v("HistoryLogFetcher.runBackfill: contiguous, cursor=$cursor")
            return
        }
        Timber.i("HistoryLogFetcher.runBackfill: cursor=$cursor gaps=$fillable")
        for (range in fillable.reversed()) triggerRange(range.first, range.last)
    }
}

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
            missing.add(prev+1..i-1)
        }
        prev = i
    }
    if (prev < max) {
        missing.add(prev+1..max)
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
    val clamped = mutableListOf<LongRange>()
    for (range in gaps) {
        val start = max(range.first, firstSequenceNum)
        if (start <= range.last) clamped.add(start..range.last)
    }
    return clamped
}
