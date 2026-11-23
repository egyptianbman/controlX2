package com.jwoglom.controlx2.db.historylog

import androidx.annotation.WorkerThread
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HistoryLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import timber.log.Timber
import java.time.LocalDateTime
import java.time.ZoneId

class HistoryLogRepo(private val historyLogDao: HistoryLogDao) {
    fun getCount(pumpSid: Int): Flow<Long?> = historyLogDao.getCount(pumpSid)
    fun getCount(pumpSid: Int, min: Long, max: Long): Flow<Long?> = historyLogDao.getCount(pumpSid, min, max)
    fun getCountAboveSeqId(pumpSid: Int, minSeqId: Long): Flow<Long?> = historyLogDao.getCountAboveSeqId(pumpSid, minSeqId)
    fun getAllIds(pumpSid: Int, min: Long, max: Long): List<Long> = historyLogDao.getAllIds(pumpSid, min, max)

    /**
     * Lowest seqId with contiguous coverage ending at the DB's max present seqId — the fetch cursor.
     * Every id from the returned value up to the max is present with no holes; the first hole sits
     * just below it. Derived from the persisted table, so it survives service restarts and Doze.
     * Returns null when the DB has no rows for this pump.
     */
    @WorkerThread
    suspend fun contiguousFromTop(pumpSid: Int): Long? {
        val range = historyLogDao.getSeqRange(pumpSid).firstOrNull() ?: return null
        val max = range.maxSeqId ?: return null
        val min = range.minSeqId ?: return null
        return HistoryLogCursorMath.contiguousFromTop(historyLogDao.getAllIds(pumpSid, min, max), max)
    }

    @WorkerThread
    suspend fun missingRanges(pumpSid: Int, cursor: Long?): List<Pair<Long, Long>> {
        if (cursor == null || cursor <= 1) return emptyList()
        val range = historyLogDao.getSeqRange(pumpSid).firstOrNull() ?: return emptyList()
        val min = range.minSeqId ?: return emptyList()
        val holeEnd = cursor - 1
        if (min > holeEnd) return emptyList()
        return HistoryLogCursorMath.missingRanges(
            historyLogDao.getAllIds(pumpSid, min, holeEnd).toSet(), min, holeEnd
        )
    }

    fun getAll(pumpSid: Int): Flow<List<HistoryLogItem>> = historyLogDao.getAll(pumpSid)

    fun getOldest(pumpSid: Int): Flow<HistoryLogItem?> {
        return historyLogDao.getOldest(pumpSid)
    }

    fun getLatest(pumpSid: Int): Flow<HistoryLogItem?> {
        return historyLogDao.getLatest(pumpSid)
    }

    fun getLatestForType(pumpSid: Int, typeId: Int): Flow<HistoryLogItem?> {
        return historyLogDao.getLatestForType(pumpSid, typeId)
    }

    fun getTypeStats(pumpSid: Int): List<HistoryLogTypeStats> {
        return historyLogDao.getTypeStats(pumpSid)
    }

    fun getLatestItemsForType(pumpSid: Int, typeId: Int, maxItems: Int): Flow<List<HistoryLogItem>> {
        return historyLogDao.getLatestItemsForType(pumpSid, typeId, maxItems)
    }

    fun getLatestItemsForTypes(pumpSid: Int, typeIds: List<Int>, maxItems: Int): Flow<List<HistoryLogItem>> {
        return historyLogDao.getLatestItemsForTypes(pumpSid, typeIds, maxItems)
    }

    fun allForType(pumpSid: Int, typeId: Int): Flow<List<HistoryLogItem>> {
        return historyLogDao.getAllForType(pumpSid, typeId)
    }

    fun getRange(pumpSid: Int, seqIdMin: Long, seqIdMax: Long): Flow<List<HistoryLogItem>> {
        return historyLogDao.getRange(pumpSid, seqIdMin, seqIdMax)
    }

    fun getRangeForType(pumpSid: Int, typeId: Int, seqIdMin: Long, seqIdMax: Long): Flow<List<HistoryLogItem>> {
        return historyLogDao.getRangeForType(pumpSid, typeId, seqIdMin, seqIdMax)
    }

    fun getItemsForTypesSince(pumpSid: Int, typeIds: List<Int>, minPumpTimeSec: Long): Flow<List<HistoryLogItem>> {
        return historyLogDao.getItemsForTypesSince(pumpSid, typeIds, minPumpTimeSec)
    }

    @Suppress("RedundantSuspendModifier")
    @WorkerThread
    suspend fun insert(historyLogItem: HistoryLogItem) {
        Timber.d("HistoryLogRepo.insert(${historyLogItem.seqId}, ${historyLogItem.pumpSid}, ${historyLogItem.typeId})")
        historyLogDao.insert(historyLogItem)
    }

    @Suppress("DEPRECATION")
    suspend fun insert(historyLog: HistoryLog, pumpSid: Int) {
        val historyLogItem = HistoryLogItem(
            seqId = historyLog.sequenceNum,
            pumpSid = pumpSid,
            typeId = historyLog.typeId(),
            cargo = historyLog.cargo,
            pumpTimeSec = historyLog.pumpTimeSec,
            pumpTime = LocalDateTime.ofInstant(historyLog.pumpTimeSecInstant, ZoneId.systemDefault()),
            addedTime = LocalDateTime.now()
        )
        insert(historyLogItem)
    }
}

/**
 * Pure cursor/gap math for the two-tier fetch, isolated from Room so it can be unit-tested without a DAO.
 *
 * [contiguousFromTop] returns the lowest seqId with contiguous coverage ending at [maxPresent]
 * (the DB's max present id). [missingRanges] returns the [first,last] hole runs within
 * [min, holeEnd] that the backfill tier must refetch.
 */
object HistoryLogCursorMath {

    fun contiguousFromTop(present: List<Long>, maxPresent: Long): Long {
        var cursor = maxPresent
        var expected = maxPresent
        for (id in present.asReversed()) {
            if (id == expected) {
                cursor = id
                expected--
            } else {
                break // gap: id < expected, contiguous run from the top ends just above it
            }
        }
        return cursor
    }

    fun missingRanges(present: Set<Long>, min: Long, holeEnd: Long): List<Pair<Long, Long>> {
        if (min > holeEnd) return emptyList()
        val gaps = ArrayList<Pair<Long, Long>>()
        var runStart: Long? = null
        for (id in min..holeEnd) {
            if (!present.contains(id)) {
                if (runStart == null) runStart = id
            } else if (runStart != null) {
                gaps.add(runStart to (id - 1))
                runStart = null
            }
        }
        if (runStart != null) gaps.add(runStart to holeEnd)
        return gaps
    }
}