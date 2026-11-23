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
/**
 * Progress of the current history-log sync scope. [target] is the number of records the
 * active fetch is trying to bring into the DB (the records still missing when the scope
 * opened); [synced] is how many of those are now populated. When [target] is 0 there is
 * nothing to sync and the UI should hide the progress bar.
 */
data class HistoryLogSyncProgress(val target: Long, val synced: Long)

const val InitialHistoryLogCount = 5000
const val FetchGroupTimeoutMs = 4000

/**
 * Max records per HistoryLogRequest. numberOfLogs is a single signed byte on the wire: buildCargo
 * stores (byte) count and parse reads it via baload (sign-extended). 256 wraps to 0 and 128-255 read
 * as negative, so the pump returns 0 records for any count above 127. The manual fetcher caps its
 * chunkSize at this ceiling; the auto-fetch already uses 32.
 */
const val MaxHistoryLogRequestCount = 127

/**
 * Size of the recent tier's window. Every poll cycle we pull the most recent [RECENT_WINDOW_LOGS]
 * records so new readings reach nocturne within roughly one poll interval. 100 covers a wide time
 * span (CGM is every 5 min, so ~83 min of pure CGM, more with other record types), which keeps a
 * timed-out chunk inside the window long enough for cross-cycle retry to catch it.
 */
const val RECENT_WINDOW_LOGS = 100L

class HistoryLogFetcher(
    private val historyLogRepo: HistoryLogRepo,
    val pumpSid: Int,
    private val commandSender: suspend (startSeqId: Long, count: Int) -> Unit,
    private val autoFetchEnabled: () -> Boolean = { true },
    private val canRequest: () -> Boolean = { true },
    private val broadcastCallback: ((HistoryLogItem) -> Unit)? = null,
    private val progressCallback: ((HistoryLogSyncProgress) -> Unit)? = null,
    private val requestDelayMs: Long = 1000,
    private val pollIntervalMs: Long = 500,
    private val fetchGroupTimeoutMs: Long = FetchGroupTimeoutMs.toLong(),
    // Called after a fetch completes; null means no post-fetch action.
    private val syncAfterFetchCallback: (() -> Unit)? = null,
) : PumpHistoryLogFetcher {
    private var recentSeqIds = LruCache<Long, Long>(256)
    private var latestSeqId: Long = 0
    @Volatile
    // Retention floor from the latest HistoryLogStatusResponse. Both tiers clamp fetch windows to
    // this: records at/below it have been deleted by the pump and are terminal (unrecoverable).
    // 0 means "unknown yet" (no status response received), so the window is unclamped until then.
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
        broadcastCallback: ((HistoryLogItem) -> Unit)? = null,
        progressCallback: ((HistoryLogSyncProgress) -> Unit)? = null,
        syncAfterFetchCallback: (() -> Unit)? = null
    ) : this(
        historyLogRepo = historyLogRepo,
        pumpSid = pumpSid,
        commandSender = { start, count -> pumpSession.sendCommand(HistoryLogRequest(start, count)) },
        autoFetchEnabled = autoFetchEnabled,
        canRequest = { pumpSession.isActive },
        broadcastCallback = broadcastCallback,
        progressCallback = progressCallback,
        syncAfterFetchCallback = syncAfterFetchCallback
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
        val chunkSize = 32L
        var i = endLog
        while (i >= startLog) {
            if (!shouldContinue()) {
                Timber.i("HistoryLogFetcher.triggerRange stopping early at $i")
                return
            }
            val count = min(chunkSize, i - startLog + 1).toInt()
            val startI = i - count + 1
            Timber.i("HistoryLogFetcher.triggerRangeStart $startI - $i ($count)")

            // HistoryLogRequest returns items backward from the start ID,
            // so we request from the END of the range to get all items in [startI, i]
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
                    // Cross-cycle retry (not RC4): leave this chunk missing. The cursor-based
                    // window on the next status/backfill cycle re-finds it and re-fetches with no
                    // attempt cap. A `break` here used to abandon the chunk permanently.
                    i = startI - 1
                    continue
                }
            }
            Timber.i("HistoryLogFetcher.triggerRangeDone $startI - $i: latest=$latestSeqId")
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
    /**
     * Publish progress for the current sync scope. [target] is the number of records the
     * active fetch is trying to bring into the DB (the records still missing when the scope
     * opened); [baseline] is how many of the window were already populated when it opened.
     * [synced] is how many of the target are now populated (dbInWindow - baseline). A target
     * of 0 means nothing to sync, so the UI should hide the progress bar.
     */
    private suspend fun publishSyncProgress(
        target: Long,
        baseline: Long,
        winStart: Long,
        winEnd: Long,
    ) {
        if (target <= 0) {
            progressCallback?.invoke(HistoryLogSyncProgress(0, 0))
            return
        }
        val dbInWindow = try {
            historyLogRepo.getCount(pumpSid, winStart, winEnd).firstOrNull() ?: 0
        } catch (e: Exception) {
            0
        }
        val synced = (dbInWindow - baseline).coerceIn(0, target)
        progressCallback?.invoke(HistoryLogSyncProgress(target, synced))
    }

    private suspend fun onStatusResponseInternal(message: HistoryLogStatusResponse, scope: CoroutineScope) {
        Timber.i("HistoryLogFetcher.onStatusResponse")
        // Refresh the retention floor; both tiers clamp to it.
        firstSequenceNum = message.firstSequenceNum
        val last = message.lastSequenceNum

        // Recent tier: pull the most recent RECENT_WINDOW_LOGS records every cycle. This is the
        // latency path — new readings reach nocturne within roughly one poll interval. The window
        // is wide enough (see RECENT_WINDOW_LOGS) that a timed-out chunk stays in scope for
        // cross-cycle retry before the window slides past it.
        val recentStart = max(last - RECENT_WINDOW_LOGS + 1, firstSequenceNum)
        val recentEnd = last

        val dbLatest = historyLogRepo.getLatest(pumpSid).firstOrNull()
        Timber.i("HistoryLogFetcher.onStatusResponse: db latest=${dbLatest?.seqId} pump last=$last first=${message.firstSequenceNum} (recent window $recentStart-$recentEnd)")

        scope.launch {
            if (!shouldContinue()) {
                Timber.i("HistoryLogFetcher.onStatusResponse: cancelled before recent tier")
                return@launch
            }
            // Progress reflects the recent window: target = records in the window not yet present.
            val present = historyLogRepo.getAllIds(pumpSid, recentStart, recentEnd)
            val missing = getMissingIds(present, recentStart, recentEnd)
            val windowSize = recentEnd - recentStart + 1
            val target = missing.fold(0L) { acc, r -> acc + (r.last - r.first + 1) }
            publishSyncProgress(target, windowSize - target, recentStart, recentEnd)
            Timber.i("HistoryLogFetcher.onStatusResponse: recent window missing=$missing")
            for (range in missing.reversed()) {
                if (!shouldContinue()) {
                    Timber.i("HistoryLogFetcher.onStatusResponse: cancelled during recent tier")
                    return@launch
                }
                triggerRange(range.first, range.last)
                val inWindow = historyLogRepo.getCount(pumpSid, recentStart, recentEnd).firstOrNull() ?: 0
                publishSyncProgress(target, windowSize - inWindow, recentStart, recentEnd)
            }
            val finalInWindow = historyLogRepo.getCount(pumpSid, recentStart, recentEnd).firstOrNull() ?: 0
            publishSyncProgress(target, windowSize - finalInWindow, recentStart, recentEnd)
            Timber.i("HistoryLogFetcher.onStatusResponse: recent tier done, target=$target")
            syncAfterFetchCallback?.invoke()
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
     * Backfill tier: keep the DB fully contiguous up to its latest seqId. Runs on a slow (10 min)
     * timer. Computes the cursor (lowest seqId with contiguous coverage from the top) and refills
     * any gaps below it, advancing the cursor. Does nothing when already contiguous.
     *
     * On a fresh/small DB (no cursor yet, or the DB spans fewer than InitialHistoryLogCount
     * records) this establishes the floor by fetching up to ~5k records — the pump's default
     * history buffer — then subsequent cycles are incremental. Gaps are retried every cycle with
     * no attempt cap; they are only abandoned when the pump retention-deletes them (below
     * firstSequenceNum), which clampGapsToFloor filters out.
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
            val fillable = clampGapsToFloor(gaps)
            if (fillable.isNotEmpty()) {
                Timber.i("HistoryLogFetcher.runBackfill: floor-fill window=$windowStart-$latest gaps=$fillable")
                for (range in fillable.reversed()) triggerRange(range.first, range.last)
            }
            return
        }

        val gaps = historyLogRepo.missingRanges(pumpSid, cursor).map { it.first..it.second }
        val fillable = clampGapsToFloor(gaps)
        if (fillable.isEmpty()) {
            Timber.v("HistoryLogFetcher.runBackfill: contiguous, cursor=$cursor")
            return
        }
        Timber.i("HistoryLogFetcher.runBackfill: cursor=$cursor gaps=$fillable")
        for (range in fillable.reversed()) triggerRange(range.first, range.last)
    }

    /**
     * Historical backfill triggered by an explicit user download. Refills everything from
     * [fromSeqId] up to the latest seqId — a full sweep the periodic backfill never does on its
     * own. Clamped to the retention floor; gaps below it are terminal and skipped.
     */
    override suspend fun runBackfillToLatest(fromSeqId: Long) {
        if (!shouldContinue()) return
        val latest = historyLogRepo.getLatest(pumpSid).firstOrNull()?.seqId ?: return
        val windowStart = max(fromSeqId, firstSequenceNum)
        if (windowStart > latest) {
            Timber.i("HistoryLogFetcher.runBackfillToLatest: window empty ($windowStart>$latest)")
            return
        }
        val gaps = getMissingIds(
            historyLogRepo.getAllIds(pumpSid, windowStart, latest), windowStart, latest
        )
        if (gaps.isEmpty()) {
            Timber.i("HistoryLogFetcher.runBackfillToLatest: already contiguous $windowStart-$latest")
            return
        }
        Timber.i("HistoryLogFetcher.runBackfillToLatest: window=$windowStart-$latest gaps=$gaps")
        for (range in gaps.reversed()) triggerRange(range.first, range.last)
    }

    /**
     * Drop gaps that sit entirely at/below the retention floor (terminal — the pump deleted them)
     * and clamp the rest to the floor. An empty/unknown floor (firstSequenceNum == 0) leaves gaps
     * untouched; retention moves the floor forward over time, so they are re-evaluated next cycle.
     */
    private fun clampGapsToFloor(gaps: List<LongRange>): List<LongRange> {
        if (firstSequenceNum <= 0) return gaps
        val clamped = ArrayList<LongRange>()
        for (range in gaps) {
            val start = max(range.first, firstSequenceNum)
            if (start <= range.last) clamped.add(start..range.last)
        }
        return clamped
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
