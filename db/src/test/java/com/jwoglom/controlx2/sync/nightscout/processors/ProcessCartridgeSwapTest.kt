package com.jwoglom.controlx2.sync.nightscout.processors

import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.itemLruCache
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutApi
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutAnnouncement
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutDeviceStatus
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutEntry
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutProfile
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutStateSpan
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutTreatment
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CartridgeInsertedHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CartridgeRemovedHistoryLog
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests for the cartridge swap -> Nightscout treatment mapping.
 *
 * Cartridge insertion (typeId 32) and removal (31) are a distinct user event from the fill events
 * ProcessCartridge handles. Nocturne renders them as "Insulin Change". Each record becomes one such
 * treatment with no notes (notes corrupt the Nocturne DB).
 */
class ProcessCartridgeSwapTest {

    @Before
    fun clearCache() = itemLruCache.evictAll()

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

    private fun cartridgeInsert(seq: Long): HistoryLogItem =
        HistoryLogItem(CartridgeInsertedHistoryLog(4_242L, seq))

    private fun cartridgeRemove(seq: Long): HistoryLogItem =
        HistoryLogItem(CartridgeRemovedHistoryLog(4_242L, seq))

    private fun process(logs: List<HistoryLogItem>): List<NightscoutTreatment> {
        val api = CapturingApi()
        val processor = ProcessCartridgeSwap(api, mockk<HistoryLogRepo>(relaxed = true))
        runBlocking { processor.process(logs, com.jwoglom.controlx2.sync.nightscout.NightscoutSyncConfig()) }
        return api.treatments
    }

    @Test
    fun cartridgeInsertion_uploadsAsInsulinChange() {
        val treatments = process(listOf(cartridgeInsert(100L)))

        assertEquals(1, treatments.size)
        assertEquals("Insulin Change", treatments[0].eventType)
    }

    @Test
    fun cartridgeRemoval_uploadsAsInsulinChange() {
        val treatments = process(listOf(cartridgeRemove(101L)))

        assertEquals(1, treatments.size)
        assertEquals("Insulin Change", treatments[0].eventType)
    }

    @Test
    fun bothEndpoints_ofOneSwap_uploadTwoInsulinChangeEvents() {
        val treatments = process(listOf(cartridgeRemove(102L), cartridgeInsert(103L)))

        assertEquals(2, treatments.size)
        assertTrue(treatments.all { it.eventType == "Insulin Change" })
    }

    @Test
    fun emptyInput_uploadsNothing() {
        val treatments = process(emptyList())
        assertTrue(treatments.isEmpty())
    }

    @Test
    fun treatmentsCarryNoNotes() {
        val treatments = process(listOf(cartridgeInsert(104L), cartridgeRemove(105L)))
        assertTrue(treatments.all { it.notes == null })
    }
}
