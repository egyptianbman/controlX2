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
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CgmStartSessionHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CgmStopSessionHistoryLog
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests for the CGM sensor-session -> Nightscout treatment mapping.
 *
 * Sensor swaps (sensor insertion typeId 212, removal typeId 214) previously had no processor, so
 * they never reached Nocturne. Each record must become a "Sensor Change" device event.
 */
class ProcessCGMSessionTest {

    @Before
    fun clearCache() = itemLruCache.evictAll()

    /** NightscoutApi that records the treatments ProcessCGMSession tries to upload. */
    private class CapturingApi : NightscoutApi {
        val treatments = mutableListOf<NightscoutTreatment>()
        override suspend fun uploadEntries(entries: List<NightscoutEntry>): Result<Int> = Result.success(0)
        override suspend fun uploadTreatments(treatments: List<NightscoutTreatment>): Result<Int> {
            this.treatments.addAll(treatments)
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

    private fun sensorStart(seq: Long): HistoryLogItem =
        HistoryLogItem(CgmStartSessionHistoryLog(4_242L, seq, 0, 0, 0))

    private fun sensorStop(seq: Long): HistoryLogItem =
        HistoryLogItem(CgmStopSessionHistoryLog(4_242L, seq, 0, 0, 0, 0, 0))

    private fun process(logs: List<HistoryLogItem>, config: NightscoutSyncConfig = NightscoutSyncConfig()): List<NightscoutTreatment> {
        val api = CapturingApi()
        val processor = ProcessCGMSession(api, mockk<HistoryLogRepo>(relaxed = true))
        runBlocking { processor.process(logs, config) }
        return api.treatments
    }

    @Test
    fun sensorInsertion_uploadsAsSensorChange() {
        val treatments = process(listOf(sensorStart(100L)))

        assertEquals(1, treatments.size)
        assertEquals("Sensor Change", treatments[0].eventType)
    }

    @Test
    fun sensorRemoval_uploadsAsSensorChange() {
        val treatments = process(listOf(sensorStop(101L)))

        assertEquals(1, treatments.size)
        assertEquals("Sensor Change", treatments[0].eventType)
    }

    @Test
    fun bothEndpoints_ofOneSwap_uploadTwoSensorChangeEvents() {
        val treatments = process(listOf(sensorStop(102L), sensorStart(103L)))

        assertEquals(2, treatments.size)
        assertTrue(treatments.all { it.eventType == "Sensor Change" })
    }

    @Test
    fun emptyInput_uploadsNothing() {
        val treatments = process(emptyList())
        assertTrue(treatments.isEmpty())
    }

    @Test
    fun includeNotesEnabled_notesCarriedOnTreatment() {
        val treatments = process(listOf(sensorStart(104L)), NightscoutSyncConfig(includeNotes = true))

        assertEquals("CGM sensor inserted", treatments[0].notes)
    }
}
