package com.jwoglom.controlx2.sync.nightscout

import com.jwoglom.controlx2.db.historylog.HistoryLogDummyDao
import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.db.nightscout.NightscoutProcessorState
import com.jwoglom.controlx2.db.nightscout.NightscoutProcessorStateDao
import com.jwoglom.controlx2.db.nightscout.NightscoutSyncState
import com.jwoglom.controlx2.db.nightscout.NightscoutSyncStateDao
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutApi
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutAnnouncement
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutDeviceStatus
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutEntry
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutProfile
import com.jwoglom.controlx2.sync.nightscout.models.ProfileStore
import com.jwoglom.controlx2.sync.nightscout.models.TimeValue
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutStateSpan
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutTreatment
import com.jwoglom.pumpx2.pump.messages.helpers.Dates
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CgmStartSessionHistoryLog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Coordinator-level tests for the two sync-correctness fixes:
 *  1. A processor whose upload FAILS must NOT advance its cursor (so the event retries next sync
 *     instead of being silently skipped and lost).
 *  2. A retroactive re-send must reset cursors to one BELOW the range start, so the oldest event in
 *     the range (the one most likely to have been lost) is re-processed, not dropped by the
 *     `seqId > cursor` candidate filter.
 */
class NightscoutSyncCoordinatorTest {

    // --- In-memory fakes ---

    private class FakeProcessorStateDao : NightscoutProcessorStateDao {
        val states = mutableMapOf<String, NightscoutProcessorState>()
        val upserted = mutableListOf<NightscoutProcessorState>()

        override suspend fun getByType(type: String): NightscoutProcessorState? = states[type]
        override suspend fun getAll(): List<NightscoutProcessorState> = states.values.toList()
        override suspend fun upsert(state: NightscoutProcessorState) {
            states[state.processorType] = state
            upserted.add(state)
        }
        override suspend fun getMinLastProcessedSeqId(): Long? =
            states.values.map { it.lastProcessedSeqId }.minOrNull()
    }

    private class FakeSyncStateDao : NightscoutSyncStateDao {
        var state: NightscoutSyncState? = null
        override suspend fun getState(): NightscoutSyncState? = state
        override suspend fun upsert(state: NightscoutSyncState) { this.state = state }
        override suspend fun updateLastProcessed(seqId: Long, time: LocalDateTime) {
            state = state?.copy(lastProcessedSeqId = seqId, lastSyncTime = time)
                ?: NightscoutSyncState(lastProcessedSeqId = seqId, lastSyncTime = time)
        }
        override suspend fun updateLookbackHours(hours: Int) {
            state = state?.copy(lookbackHours = hours)
        }
        override suspend fun setRetroactiveRange(start: LocalDateTime?, end: LocalDateTime?) {
            state = state?.copy(retroactiveStartTime = start, retroactiveEndTime = end)
        }
        override suspend fun deleteAll() { state = null }
    }

    private class CapturingApi(
        var treatResult: (List<NightscoutTreatment>) -> Result<Int> = { Result.success(it.size) }
    ) : NightscoutApi {
        override var onChunkProgress: ((items: Int) -> Unit)? = null
        val treatments = mutableListOf<NightscoutTreatment>()

        // Profile-dedup test hooks: the profiles Nocturne's GET /api/v1/profile returns, and how
        // many times the coordinator attempted a PUT.
        var profilesResult: Result<List<NightscoutProfile>> = Result.success(emptyList())
        var uploadAttempts = 0

        override suspend fun uploadEntries(entries: List<NightscoutEntry>): Result<Int> = Result.success(0)
        override suspend fun uploadTreatments(treatments: List<NightscoutTreatment>): Result<Int> {
            this.treatments.addAll(treatments)
            return treatResult(treatments)
        }
        override suspend fun uploadDeviceStatus(status: NightscoutDeviceStatus): Result<Boolean> = Result.success(true)
        override suspend fun getLastEntries(count: Int): Result<List<NightscoutEntry>> = Result.success(emptyList())
        override suspend fun getLastTreatment(eventType: String): Result<NightscoutTreatment?> = Result.success(null)
        override suspend fun uploadProfile(profile: NightscoutProfile): Result<Boolean> {
            uploadAttempts++
            return Result.success(true)
        }
        override suspend fun getProfiles(): Result<List<NightscoutProfile>> =
            profilesResult
        override suspend fun getAnnouncements(count: Int): Result<List<NightscoutAnnouncement>> = Result.success(emptyList())
        override suspend fun getAnnouncementsSince(sinceTimestamp: Long?, sinceId: String?, count: Int): Result<List<NightscoutAnnouncement>> =
            Result.success(emptyList())
        override suspend fun getActivePumpModeSpans(): Result<List<NightscoutStateSpan>> = Result.success(emptyList())
        override suspend fun createStateSpan(span: NightscoutStateSpan): Result<NightscoutStateSpan> = Result.success(span)
        override suspend fun closeStateSpan(id: String, endMills: Long): Result<Boolean> = Result.success(true)
    }

    // --- Helpers ---

    /** Sensor-insertion log whose local time is exactly [local] (UTC), so time-range lookups are exact. */
    private fun sensorLog(seq: Long, local: LocalDateTime): HistoryLogItem {
        val pumpTimeSec = local.toEpochSecond(ZoneOffset.UTC) - Dates.JANUARY_1_2008_UNIX_EPOCH
        return HistoryLogItem(CgmStartSessionHistoryLog(pumpTimeSec, seq, 0, 0, 0))
    }

    private fun coordinator(
        logs: List<HistoryLogItem>,
        api: NightscoutApi,
        processorDao: NightscoutProcessorStateDao,
        syncStateDao: NightscoutSyncStateDao,
        config: NightscoutSyncConfig = enabledConfig()
    ): NightscoutSyncCoordinator = NightscoutSyncCoordinator(
        historyLogRepo = HistoryLogRepo(HistoryLogDummyDao(logs.toMutableList())),
        nightscoutApi = api,
        syncStateDao = syncStateDao,
        processorStateDao = processorDao,
        config = config,
        pumpSid = 0
    )

    private fun enabledConfig() = NightscoutSyncConfig(
        enabled = true,
        nightscoutUrl = "http://example.nightscout.local",
        apiSecret = "secret"
    )

    // --- Tests ---

    @Test
    fun uploadFailure_doesNotAdvanceProcessorCursor() {
        val logs = listOf(
            sensorLog(101L, LocalDateTime.of(2026, 11, 1, 9, 0)),
            sensorLog(102L, LocalDateTime.of(2026, 11, 2, 9, 0))
        )
        val api = CapturingApi { Result.failure(IllegalStateException("upload down")) }
        val processorDao = FakeProcessorStateDao().apply {
            // CGM_SESSION already has a cursor from prior successful syncs.
            states["CGM_SESSION"] = NightscoutProcessorState("CGM_SESSION", lastProcessedSeqId = 100L)
        }
        val syncStateDao = FakeSyncStateDao().apply { state = NightscoutSyncState(lastProcessedSeqId = 100L) }

        runBlocking { coordinator(logs, api, processorDao, syncStateDao).syncAll() }

        // The upload failed, so the cursor must stay put (100) and the processor is NOT re-upserted.
        assertNull("CGM_SESSION cursor must not advance on upload failure", processorDao.upserted.firstOrNull {
            it.processorType == "CGM_SESSION"
        })
        assertEquals(100L, processorDao.states["CGM_SESSION"]?.lastProcessedSeqId)
        // ...but the upload was genuinely attempted (and failed), so the event is still queued for retry.
        assertEquals(2, api.treatments.size)
    }

    @Test
    fun failedProcessor_backlogRetriedOnNextSync() {
        val logs = mutableListOf(
            sensorLog(101L, LocalDateTime.of(2026, 11, 1, 9, 0)),
            sensorLog(102L, LocalDateTime.of(2026, 11, 2, 9, 0))
        )
        val api = CapturingApi()
        val processorDao = FakeProcessorStateDao().apply {
            states["CGM_SESSION"] = NightscoutProcessorState("CGM_SESSION", lastProcessedSeqId = 100L)
        }
        val syncStateDao = FakeSyncStateDao().apply { state = NightscoutSyncState(lastProcessedSeqId = 100L) }

        // Run 1: upload fails -> CGM_SESSION cursor held at 100, global advances to 102.
        api.treatResult = { Result.failure(IllegalStateException("upload down")) }
        runBlocking { coordinator(logs, api, processorDao, syncStateDao).syncAll() }
        assertEquals(102L, syncStateDao.state?.lastProcessedSeqId)
        assertEquals(100L, processorDao.states["CGM_SESSION"]?.lastProcessedSeqId)

        // Run 2: a new log arrives and the upload works. The failed backlog (101, 102) must be
        // re-included in the range and re-uploaded, not stranded by the advanced global cursor.
        api.treatments.clear()
        api.treatResult = { Result.success(it.size) }
        logs.add(sensorLog(103L, LocalDateTime.of(2026, 11, 3, 9, 0)))
        runBlocking { coordinator(logs, api, processorDao, syncStateDao).syncAll() }

        val synced = api.treatments.map { it.syncIdentifier }.toSet()
        assertTrue("Failed backlog must be retried, got: $synced", synced.containsAll(listOf("101", "102")))
        assertTrue("New log must sync too, got: $synced", "103" in synced)
        assertEquals(103L, processorDao.states["CGM_SESSION"]?.lastProcessedSeqId)
    }

    @Test
    fun retroactiveRange_includesOldestEvent() {
        val t1 = LocalDateTime.of(2026, 11, 1, 9, 0)
        val t3 = LocalDateTime.of(2026, 11, 8, 9, 0)
        val logs = listOf(
            sensorLog(101L, t1),
            sensorLog(102L, LocalDateTime.of(2026, 11, 5, 9, 0)),
            sensorLog(103L, t3)
        )
        val api = CapturingApi()
        val processorDao = FakeProcessorStateDao()
        val syncStateDao = FakeSyncStateDao()

        runBlocking {
            coordinator(logs, api, processorDao, syncStateDao).syncRetroactive(t1, t3)
        }

        // Oldest event (seqId 101) sits at the range start; the off-by-one fix sets the cursor to
        // start-1 so the `seqId > cursor` filter still includes it.
        assertTrue(
            "Oldest event in retroactive range must be re-uploaded",
            api.treatments.any { it.syncIdentifier == "101" && it.eventType == "Sensor Start" }
        )
        assertEquals(3, api.treatments.size)
    }

    private fun pumpProfile(
        basalRate: Double = 0.8,
        defaultProfile: String = "Default",
    ): NightscoutProfile = NightscoutProfile(
        id = "controlx2",
        defaultProfile = defaultProfile,
        store = mapOf(
            "Default" to ProfileStore(
                dia = 5.0,
                timezone = "America/New_York",
                units = "mg/dl",
                carbRatio = listOf(TimeValue("00:00", 15.0, 0)),
                sensitivity = listOf(TimeValue("00:00", 50.0, 0)),
                basal = listOf(TimeValue("00:00", basalRate, 0)),
                targetLow = listOf(TimeValue("00:00", 100.0, 0)),
                targetHigh = listOf(TimeValue("00:00", 120.0, 0))
            )
        ),
        startDate = "2024-01-01T00:00:00Z"
    )

    @Test
    fun uploadProfile_skipsUploadWhenNocturneAlreadyHasSameProfile() = runBlocking {
        val local = pumpProfile()
        val api = CapturingApi().apply { profilesResult = Result.success(listOf(local)) }
        val coordinator = coordinator(emptyList(), api, FakeProcessorStateDao(), FakeSyncStateDao())

        val uploaded = coordinator.uploadProfile(local)

        assertFalse("Profile unchanged on Nocturne must not upload", uploaded)
        assertEquals("No PUT should be attempted when profiles match", 0, api.uploadAttempts)
    }

    @Test
    fun uploadProfile_uploadsWhenNocturneProfileDiffers() = runBlocking {
        val local = pumpProfile()
        val api = CapturingApi().apply { profilesResult = Result.success(listOf(pumpProfile(basalRate = 0.9))) }
        val coordinator = coordinator(emptyList(), api, FakeProcessorStateDao(), FakeSyncStateDao())

        val uploaded = coordinator.uploadProfile(local)

        assertTrue("Profile differs on Nocturne must upload", uploaded)
        assertEquals("One PUT should be attempted when profiles differ", 1, api.uploadAttempts)
    }

    @Test
    fun uploadProfile_uploadsWhenProfileReadFails() = runBlocking {
        val local = pumpProfile()
        val api = CapturingApi().apply {
            profilesResult = Result.failure(IllegalStateException("profile read down"))
        }
        val coordinator = coordinator(emptyList(), api, FakeProcessorStateDao(), FakeSyncStateDao())

        val uploaded = coordinator.uploadProfile(local)

        // Fail open: a failed read must never drop a needed profile upload.
        assertTrue("A failed profile read must not suppress the upload", uploaded)
        assertEquals("One PUT should still be attempted on read failure", 1, api.uploadAttempts)
    }
}
