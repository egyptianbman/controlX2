package com.jwoglom.controlx2.sync.nightscout.processors

import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.itemLruCache
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.db.nightscout.NightscoutProcessorStateDao
import com.jwoglom.controlx2.sync.nightscout.NightscoutSyncConfig
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutApi
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutAnnouncement
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutDeviceStatus
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutEntry
import io.mockk.mockk
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutProfile
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutStateSpan
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutTreatment
import com.jwoglom.pumpx2.pump.messages.response.historyLog.BolusDeliveryHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CarbEnteredHistoryLog
import io.mockk.every
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests for the bolus -> Nightscout treatment mapping.
 *
 * These run on the host (no instrumented device, no network server) and verify the field
 * computation in ProcessBolus directly: most importantly that an extended/combo bolus uploads
 * insulin = the TOTAL programmed dose (immediate + extended), not the immediate portion — the
 * bug these fields exist to fix — and that the nocturne combo markers (type, programmed,
 * syncIdentifier) are set correctly for each bolus kind.
 */
class ProcessBolusTest {

    @Before
    fun clearCache() = itemLruCache.evictAll()

    /** NightscoutApi that records the treatments ProcessBolus tries to upload. */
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

    /**
     * Build a HistoryLogItem wrapping a real BolusDeliveryHistoryLog.
     * Constructor field order: pumpTimeSec, sequenceNum, bolusID, statusId, types, source,
     * reserved, requestedNow, requestedLater, correction, extendedDurationRequested, deliveredTotal.
     */
    private fun bolus(
        seqNum: Long,
        bolusID: Int,
        requestedNow: Int,
        requestedLater: Int,
        duration: Int,
        deliveredTotal: Int
    ): HistoryLogItem {
        val message = BolusDeliveryHistoryLog(
            4_242L,       // pumpTimeSec (arbitrary; not asserted)
            seqNum,         // sequenceNum -> HistoryLogItem.seqId -> clientTreatmentId
            bolusID,
            2,
            setOf(BolusDeliveryHistoryLog.BolusType.NOW),
            BolusDeliveryHistoryLog.BolusSource.QUICK_BOLUS,
            0,
            requestedNow,
            requestedLater,
            0,
            duration,
            deliveredTotal
        )
        return HistoryLogItem(message)
    }

    /** Run ProcessBolus over [logs] and return the treatments it attempted to upload. */
    private fun process(logs: List<HistoryLogItem>): List<NightscoutTreatment> {
        val api = CapturingApi()
        val processor = ProcessBolus(api, mockk<HistoryLogRepo>(relaxed = true), mockk<NightscoutProcessorStateDao>(relaxed = true))
        runBlocking { processor.process(logs, NightscoutSyncConfig()) }
        return api.treatments
    }

    @Test
    fun standardBolus_uploadsInsulinOnly_noComboFields() {
        val treatments = process(listOf(bolus(3000L, 1, 3000, 0, 0, 3000)))

        assertEquals(1, treatments.size)
        val t = treatments[0]
        assertEquals("Bolus", t.eventType)
        assertEquals(3.0, t.insulin!!, 0.001)
        // Non-extended boluses carry no combo/dual markers.
        assertNull(t.type)
        assertNull(t.programmed)
        assertNull(t.enteredInsulin)
        assertNull(t.splitNow)
        assertNull(t.duration)
        // syncIdentifier defaults to the seqId for standard boluses.
        assertEquals("3000", t.syncIdentifier)
        // Nocturne identity fields are present on every treatment.
        assertEquals("ControlX2", t.dataSource)
        assertEquals("ControlX2", t.device)
    }

    @Test
    fun comboDualBolus_uploadsTotalProgrammedDose() {
        // 10U total: 5U now (50%) + 5U over 120 min (50%).
        val treatments = process(listOf(bolus(25001L, 1, 5000, 5000, 120, 10000)))

        assertEquals(1, treatments.size)
        val t = treatments[0]
        assertEquals("Combo Bolus", t.eventType)
        // The fix: insulin is the TOTAL programmed dose, not the 5U immediate portion.
        assertEquals(10.0, t.insulin!!, 0.001)
        assertEquals(10.0, t.programmed!!, 0.001)
        assertEquals(10.0, t.enteredInsulin!!, 0.001)
        assertEquals("dual", t.type) // immediate > 0
        assertEquals(50, t.splitNow)
        assertEquals(50, t.splitExt)
        assertEquals(120, t.duration)
        assertEquals(2.5, t.relative!!, 0.001) // 5U / 120min * 60
        // Stable dedup key is the pump bolusID, not the seqId.
        assertEquals("1", t.syncIdentifier)
        assertEquals("25001", t.clientTreatmentId)
    }

    @Test
    fun squareBolus_uploadsAsSquareType() {
        // Pure extended: 0U now + 6U over 120 min.
        val treatments = process(listOf(bolus(27001L, 1, 0, 6000, 120, 6000)))

        assertEquals(1, treatments.size)
        val t = treatments[0]
        assertEquals("Combo Bolus", t.eventType)
        assertEquals(6.0, t.insulin!!, 0.001)
        assertEquals(6.0, t.programmed!!, 0.001)
        assertEquals("square", t.type) // immediate == 0
        assertEquals(0, t.splitNow)
        assertEquals(100, t.splitExt)
        assertEquals(3.0, t.relative!!, 0.001) // 6U / 120min * 60
        assertEquals("1", t.syncIdentifier)
    }

    /** Build a carb HistoryLogItem with a controlled pump clock [pumpTimeSec]. */
    private fun carbItem(seqNum: Long, pumpTimeSec: Long, carbs: Float): HistoryLogItem =
        HistoryLogItem(CarbEnteredHistoryLog(pumpTimeSec, seqNum, carbs))

    /** Build a BolusDeliveryHistoryLog item with a controlled pump clock [pumpTimeSec]. */
    private fun delivery(
        seqNum: Long,
        pumpTimeSec: Long,
        bolusID: Int,
        deliveredTotal: Int
    ): HistoryLogItem = HistoryLogItem(
        BolusDeliveryHistoryLog(
            pumpTimeSec,
            seqNum,
            bolusID,
            2,
            setOf(BolusDeliveryHistoryLog.BolusType.NOW),
            BolusDeliveryHistoryLog.BolusSource.QUICK_BOLUS,
            0,
            0,
            0,
            0,
            0,
            deliveredTotal
        )
    )

    /**
     * Run ProcessBolus over [boluses] with [repoLogs] available to the scan-back repo query. The
     * repo simulates the pump-time window: it returns only logs at or after the queried
     * minPumpTimeSec, exactly as the Room query does.
     */
    private fun processWithRepo(boluses: List<HistoryLogItem>, repoLogs: List<HistoryLogItem>): List<NightscoutTreatment> {
        val api = CapturingApi()
        val repo = mockk<HistoryLogRepo>(relaxed = true)
        val minPumpTimeSec = slot<Long>()
        every { repo.getItemsForTypesSince(any(), any(), capture(minPumpTimeSec)) } answers {
            flowOf(repoLogs.filter { it.pumpTimeSec >= minPumpTimeSec.captured }.sortedBy { it.seqId })
        }
        val processor = ProcessBolus(api, repo, mockk<NightscoutProcessorStateDao>(relaxed = true))
        runBlocking { processor.process(boluses, NightscoutSyncConfig()) }
        return api.treatments
    }

    /** A carb inside the window before a bolus is uploaded as a "Carb Correction" alongside the bolus. */
    @Test
    fun carbWithinWindow_correlatesWithBolus() {
        val repo = listOf(
            carbItem(seqNum = 2990, pumpTimeSec = 4995, carbs = 30f),
            delivery(seqNum = 3000, pumpTimeSec = 5000, bolusID = 1, deliveredTotal = 3000)
        )
        val treatments = processWithRepo(
            boluses = listOf(delivery(seqNum = 3000, pumpTimeSec = 5000, bolusID = 1, deliveredTotal = 3000)),
            repoLogs = repo
        )

        assertEquals(2, treatments.size)
        assertEquals("Carb Correction", treatments[0].eventType)
        assertEquals(30.0, treatments[0].carbs!!, 0.001)
        assertEquals("2990", treatments[0].syncIdentifier)
        assertEquals("Bolus", treatments[1].eventType)
        assertEquals(3.0, treatments[1].insulin!!, 0.001)
    }

    /** A carb older than the window is not correlated; only the bolus uploads. */
    @Test
    fun carbOutsideWindow_notCorrelated() {
        val repo = listOf(
            carbItem(seqNum = 2990, pumpTimeSec = 4000, carbs = 30f), // ~16 min before the bolus
            delivery(seqNum = 3000, pumpTimeSec = 5000, bolusID = 1, deliveredTotal = 3000)
        )
        val treatments = processWithRepo(
            boluses = listOf(delivery(seqNum = 3000, pumpTimeSec = 5000, bolusID = 1, deliveredTotal = 3000)),
            repoLogs = repo
        )

        assertEquals(1, treatments.size)
        assertEquals("Bolus", treatments[0].eventType)
        assertEquals(3.0, treatments[0].insulin!!, 0.001)
    }

    /** Each carb attaches to exactly one bolus (the first that begins after it): never twice. */
    @Test
    fun eachCarbAttachesToExactlyOneBolus() {
        val repo = listOf(
            carbItem(seqNum = 100, pumpTimeSec = 1100, carbs = 20f), // before bolus 1
            delivery(seqNum = 200, pumpTimeSec = 1200, bolusID = 1, deliveredTotal = 2000),
            carbItem(seqNum = 300, pumpTimeSec = 1300, carbs = 25f), // between bolus 1 and 2
            delivery(seqNum = 400, pumpTimeSec = 1400, bolusID = 2, deliveredTotal = 4000)
        )
        val treatments = processWithRepo(
            boluses = listOf(
                delivery(seqNum = 200, pumpTimeSec = 1200, bolusID = 1, deliveredTotal = 2000),
                delivery(seqNum = 400, pumpTimeSec = 1400, bolusID = 2, deliveredTotal = 4000)
            ),
            repoLogs = repo
        )

        val carbTreatments = treatments.filter { it.eventType == "Carb Correction" }
        assertEquals(2, carbTreatments.size)
        assertEquals(1, carbTreatments.count { it.syncIdentifier == "100" })
        assertEquals(20.0, carbTreatments.first { it.syncIdentifier == "100" }.carbs!!, 0.001)
        assertEquals(1, carbTreatments.count { it.syncIdentifier == "300" })
        assertEquals(25.0, carbTreatments.first { it.syncIdentifier == "300" }.carbs!!, 0.001)
    }
}
