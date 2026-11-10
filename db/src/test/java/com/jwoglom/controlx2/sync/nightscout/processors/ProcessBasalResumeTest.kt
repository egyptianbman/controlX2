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
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HypoMinimizerResumeHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HypoMinimizerSuspendHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.PumpingResumedHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.PumpingSuspendedHistoryLog
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests for the basal suspend/resume -> Nightscout treatment mapping.
 *
 * Suspend records open a pump-mode span ("Pump Suspend") and resume records close it ("Pump Resume").
 * They MUST be uploaded in a SINGLE Nightscout batch so Nocturne's FoldPumpSuspensions can pair each
 * suspend with its matching resume. A split (two uploadTreatments calls) is the root cause of the
 * ~30-day single-suspension rendering bug, so the same-batch behavior is asserted explicitly.
 */
class ProcessBasalResumeTest {

    @Before
    fun clearCache() = itemLruCache.evictAll()

    private class CapturingApi : NightscoutApi {
        var uploadCallCount = 0
        val batches = mutableListOf<List<NightscoutTreatment>>()
        val treatments: List<NightscoutTreatment> get() = batches.flatten()
        override suspend fun uploadEntries(entries: List<NightscoutEntry>): Result<Int> = Result.success(0)
        override suspend fun uploadTreatments(treatments: List<NightscoutTreatment>): Result<Int> {
            uploadCallCount++
            batches.add(treatments)
            return Result.success(treatments.size)
        }
        override suspend fun uploadDeviceStatus(status: NightscoutDeviceStatus): Result<Boolean> = Result.success(true)
        override suspend fun getLastEntries(count: Int): Result<List<NightscoutEntry>> = Result.success(emptyList())
        override suspend fun getLastTreatment(eventType: String): Result<NightscoutTreatment?> = Result.success(null)
        override suspend fun uploadProfile(profile: NightscoutProfile): Result<Boolean> = Result.success(true)
        override suspend fun getAnnouncements(count: Int): Result<List<NightscoutAnnouncement>> = Result.success(emptyList())
        override suspend fun getAnnouncementsSince(sinceTimestamp: Long?, sinceId: String?, count: Int): Result<List<NightscoutAnnouncement>> =
            Result.success(emptyList())
        override suspend fun getActivePumpModeSpans(): Result<List<NightscoutStateSpan>> = Result.success(emptyList())
        override suspend fun createStateSpan(span: NightscoutStateSpan): Result<NightscoutStateSpan> = Result.success(span)
        override suspend fun closeStateSpan(id: String, endMills: Long): Result<Boolean> = Result.success(true)
    }

    private fun pumpingSuspend(seq: Long): HistoryLogItem =
        HistoryLogItem(PumpingSuspendedHistoryLog(4_242L, seq, 106L, 0, 0, 0))

    private fun hypoSuspend(seq: Long): HistoryLogItem =
        HistoryLogItem(HypoMinimizerSuspendHistoryLog(4_242L, seq))

    private fun pumpingResume(seq: Long): HistoryLogItem =
        HistoryLogItem(PumpingResumedHistoryLog(4_242L, seq, 106L, 0))

    private fun hypoResume(seq: Long): HistoryLogItem =
        HistoryLogItem(HypoMinimizerResumeHistoryLog(4_242L, seq, 0))

    private fun process(logs: List<HistoryLogItem>, config: NightscoutSyncConfig = NightscoutSyncConfig()): CapturingApi {
        val api = CapturingApi()
        val processor = ProcessBasalResume(api, mockk<HistoryLogRepo>(relaxed = true))
        runBlocking { processor.process(logs, config) }
        return api
    }

    @Test
    fun pumpingSuspended_uploadsAsPumpSuspend() {
        val api = process(listOf(pumpingSuspend(100L)))

        assertEquals(1, api.treatments.size)
        assertEquals("Pump Suspend", api.treatments[0].eventType)
        assertEquals("100", api.treatments[0].syncIdentifier)
    }

    @Test
    fun hypoSuspended_uploadsAsPumpSuspend() {
        val api = process(listOf(hypoSuspend(101L)))

        assertEquals(1, api.treatments.size)
        assertEquals("Pump Suspend", api.treatments[0].eventType)
    }

    @Test
    fun pumpingResumed_uploadsAsPumpResume() {
        val api = process(listOf(pumpingResume(110L)))

        assertEquals(1, api.treatments.size)
        assertEquals("Pump Resume", api.treatments[0].eventType)
        assertEquals("110", api.treatments[0].syncIdentifier)
    }

    @Test
    fun hypoResumed_uploadsAsNote() {
        val api = process(listOf(hypoResume(111L)))

        assertEquals(1, api.treatments.size)
        assertEquals("Note", api.treatments[0].eventType)
    }

    @Test
    fun suspendAndResume_uploadedInSingleBatch() {
        // The fix: suspend + resume must land in ONE uploadTreatments() call so Nocturne can pair
        // them. Two calls would let the suspend batch close the whole pending chain first, leaving
        // the resume with "no open span to close" (the ~30-day suspension bug).
        val api = process(listOf(pumpingSuspend(100L), pumpingResume(110L)))

        assertEquals("suspend+resume must be a single batched upload, got ${api.uploadCallCount} calls", 1, api.uploadCallCount)
        assertEquals(2, api.treatments.size)
        assertEquals("Pump Suspend", api.treatments[0].eventType)
        assertEquals("Pump Resume", api.treatments[1].eventType)
    }

    @Test
    fun mixedSuspendAndResume_uploadedInSingleBatch() {
        val api = process(listOf(
            pumpingSuspend(100L),
            hypoSuspend(101L),
            pumpingResume(110L),
            hypoResume(111L)
        ))

        assertEquals(1, api.uploadCallCount)
        assertEquals(4, api.treatments.size)
        assertEquals(listOf("Pump Suspend", "Pump Suspend", "Pump Resume", "Note"),
            api.treatments.map { it.eventType })
    }
}
