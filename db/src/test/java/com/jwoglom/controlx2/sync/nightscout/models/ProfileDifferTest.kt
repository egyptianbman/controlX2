package com.jwoglom.controlx2.sync.nightscout.models

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for ProfileDiffer: semantic diff of controlX2-owned profiles + defaultProfile, used
 * to skip redundant uploads. Nocturne reassembles the store and adds bookkeeping fields, so the
 * diff compares content only (schedule entries + dia/timezone/units + defaultProfile name).
 */
class ProfileDifferTest {

    private fun store(
        basal: List<TimeValue> = listOf(TimeValue("00:00", 0.8, 0)),
        carbRatio: List<TimeValue> = listOf(TimeValue("00:00", 15.0, 0)),
        sensitivity: List<TimeValue> = listOf(TimeValue("00:00", 50.0, 0)),
        targetLow: List<TimeValue> = listOf(TimeValue("00:00", 100.0, 0)),
        targetHigh: List<TimeValue> = listOf(TimeValue("00:00", 120.0, 0)),
        dia: Double = 5.0,
        units: String = "mg/dl",
        timezone: String = "America/New_York",
    ) = ProfileStore(
        dia = dia, timezone = timezone, units = units,
        carbRatio = carbRatio, sensitivity = sensitivity, basal = basal,
        targetLow = targetLow, targetHigh = targetHigh
    )

    private fun profile(
        defaultProfile: String = "Default",
        store: Map<String, ProfileStore> = mapOf("Default" to store()),
    ) = NightscoutProfile(id = "controlx2", defaultProfile = defaultProfile, store = store, startDate = "2024-01-01T00:00:00Z")

    @Test
    fun identicalProfiles_doNotDiffer() {
        val local = profile()
        val remote = listOf(profile())
        assertEquals(false, ProfileDiffer.profilesDiffer(local, remote))
    }

    @Test
    fun emptyRemote_differBecauseNothingUploaded() {
        val local = profile()
        assertEquals(true, ProfileDiffer.profilesDiffer(local, emptyList()))
    }

    @Test
    fun differentBasalEntry_differ() {
        val local = profile()
        val remote = listOf(profile(store = mapOf("Default" to store(basal = listOf(TimeValue("00:00", 0.9, 0))))))
        assertEquals(true, ProfileDiffer.profilesDiffer(local, remote))
    }

    @Test
    fun differentDefaultProfileName_differ() {
        val local = profile(defaultProfile = "Default")
        val remote = listOf(profile(defaultProfile = "Work"))
        assertEquals(true, ProfileDiffer.profilesDiffer(local, remote))
    }

    @Test
    fun differentDia_differ() {
        val local = profile()
        val remote = listOf(profile(store = mapOf("Default" to store(dia = 4.5))))
        assertEquals(true, ProfileDiffer.profilesDiffer(local, remote))
    }

    @Test
    fun differentUnits_differ() {
        val local = profile()
        val remote = listOf(profile(store = mapOf("Default" to store(units = "mmol/L"))))
        assertEquals(true, ProfileDiffer.profilesDiffer(local, remote))
    }

    @Test
    fun changeToNonActiveOwnedProfile_differ() {
        // Two owned profiles; only the non-active one changes. Must still report a diff so the
        // upload is not skipped.
        val local = profile(store = mapOf(
            "Default" to store(),
            "Work" to store(basal = listOf(TimeValue("00:00", 1.1, 0)))
        ))
        val remote = listOf(profile(store = mapOf(
            "Default" to store(),
            "Work" to store(basal = listOf(TimeValue("00:00", 1.2, 0)))
        )))
        assertEquals(true, ProfileDiffer.profilesDiffer(local, remote))
    }

    @Test
    fun foreignProfileOnServer_isIgnored() {
        // Server holds a profile controlX2 never uploaded (added via UI/another client). It must
        // not force a spurious upload.
        val local = profile(store = mapOf("Default" to store()))
        val remote = listOf(profile(store = mapOf(
            "Default" to store(),
            "Foreign" to store()
        )))
        assertEquals(false, ProfileDiffer.profilesDiffer(local, remote))
    }

    @Test
    fun ownedProfileMissingFromServer_differ() {
        // controlX2 owns "Default" but the server store is empty -> must upload.
        val local = profile(store = mapOf("Default" to store()))
        assertEquals(true, ProfileDiffer.profilesDiffer(local, emptyList()))
    }
}
