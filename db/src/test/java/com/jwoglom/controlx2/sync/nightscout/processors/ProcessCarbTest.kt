package com.jwoglom.controlx2.sync.nightscout.processors

import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.itemLruCache
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.sync.nightscout.NightscoutSyncConfig
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutApi
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutAnnouncement
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutDeviceStatus
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutEntry
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutProfile
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutStateSpan
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutTreatment
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CarbEnteredHistoryLog
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests for ProcessCarb.
 *
 * ProcessCarb uploads nothing on its own: a carb intake is only real once a bolus follows it, so
 * carbs are correlated with their funding bolus and uploaded as "Carb Correction" treatments inside
 * ProcessBolus. This class locks that behavior — no matter the inputs, ProcessCarb publishes zero
 * treatments. Its cursor still advances so the coordinator's range keeps moving and the carb logs
 * stay in the repo for ProcessBolus to scan back through.
 */
class ProcessCarbTest {

    @Before
    fun clearCache() = itemLruCache.evictAll()

    /** NightscoutApi that records the treatments ProcessCarb tries to upload. */
    private class CapturingApi : NightscoutApi {
        val treatments = mutableListOf<NightscoutTreatment>()
        override suspend fun uploadEntries(entries: List<NightscoutEntry>): Result<Int> =
            Result.success(0)

        override suspend fun uploadTreatments(treatments: List<NightscoutTreatment>): Result<Int> {
            this.treatments.addAll(treatments)
            return Result.success(treatments.size)
        }

        override suspend fun uploadDeviceStatus(status: NightscoutDeviceStatus): Result<Boolean> =
            Result.success(true)

        override suspend fun getLastEntries(count: Int): Result<List<NightscoutEntry>> =
            Result.success(emptyList())

        override suspend fun getLastTreatment(eventType: String): Result<NightscoutTreatment?> =
            Result.success(null)

        override suspend fun uploadProfile(profile: NightscoutProfile): Result<Boolean> =
            Result.success(true)

        override suspend fun getAnnouncements(count: Int): Result<List<NightscoutAnnouncement>> =
            Result.success(emptyList())

        override suspend fun getAnnouncementsSince(
            sinceTimestamp: Long?,
            sinceId: String?,
            count: Int
        ): Result<List<NightscoutAnnouncement>> = Result.success(emptyList())
        override suspend fun getActivePumpModeSpans(): Result<List<NightscoutStateSpan>> = Result.success(emptyList())
        override suspend fun createStateSpan(span: NightscoutStateSpan): Result<NightscoutStateSpan> = Result.success(span)
        override suspend fun closeStateSpan(id: String, endMills: Long): Result<Boolean> = Result.success(true)
    }

    /** Build a HistoryLogItem wrapping a real CarbEnteredHistoryLog with [seqNum] as seqId and pump clock. */
    private fun carb(seqNum: Long, carbs: Float): HistoryLogItem =
        HistoryLogItem(CarbEnteredHistoryLog(seqNum, seqNum, carbs))

    /** Run ProcessCarb over [logs] and return the treatments it attempted to upload. */
    private fun process(logs: List<HistoryLogItem>): List<NightscoutTreatment> {
        val api = CapturingApi()
        val processor = ProcessCarb(api, mockk<HistoryLogRepo>(relaxed = true))
        runBlocking { processor.process(logs.sortedBy { it.seqId }, NightscoutSyncConfig()) }
        return api.treatments
    }

    /** No carb logs: nothing to upload. */
    @Test
    fun emptyLogs_uploadNothing() {
        assertTrue(process(emptyList()).isEmpty())
    }

    /** A single carb with no following bolus is not published by ProcessCarb. */
    @Test
    fun singleCarb_uploadNothing() {
        assertTrue(process(listOf(carb(200L, 45f))).isEmpty())
    }

    /** Even a tight cluster of carb edits before a bolus approval uploads nothing here. */
    @Test
    fun carbCluster_uploadNothing() {
        val edits = listOf(101L, 102L, 103L, 104L, 105L, 106L).mapIndexed { i, seq -> carb(seq, (12 + i * 2).toFloat()) }
        assertTrue(process(edits).isEmpty())
    }

    /** Carbs after the last bolus (never funded) are not published by ProcessCarb. */
    @Test
    fun trailingCarbs_uploadNothing() {
        val logs = listOf(carb(101L, 10f), carb(102L, 12f), carb(104L, 30f))
        assertTrue(process(logs).isEmpty())
    }
}
