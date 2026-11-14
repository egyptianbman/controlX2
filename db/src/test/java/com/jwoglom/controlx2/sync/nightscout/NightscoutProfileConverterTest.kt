package com.jwoglom.controlx2.sync.nightscout

import org.junit.Assert.*
import org.junit.Test

class NightscoutProfileConverterTest {

    @Test
    fun testFormatMinutesAsTime_midnight() {
        assertEquals("00:00", NightscoutProfileConverter.formatMinutesAsTime(0))
    }

    @Test
    fun testFormatMinutesAsTime_sixAm() {
        assertEquals("06:00", NightscoutProfileConverter.formatMinutesAsTime(360))
    }

    @Test
    fun testFormatMinutesAsTime_withMinutes() {
        assertEquals("08:30", NightscoutProfileConverter.formatMinutesAsTime(510))
    }

    @Test
    fun testFormatMinutesAsTime_endOfDay() {
        assertEquals("23:59", NightscoutProfileConverter.formatMinutesAsTime(1439))
    }

    @Test
    fun testFormatMinutesAsTime_noon() {
        assertEquals("12:00", NightscoutProfileConverter.formatMinutesAsTime(720))
    }

    @Test
    fun testConvertBasalRate_standardRate() {
        // 800 milliunits = 0.8 U/hr
        assertEquals(0.8, NightscoutProfileConverter.convertBasalRate(800), 0.001)
    }

    @Test
    fun testConvertBasalRate_zeroRate() {
        assertEquals(0.0, NightscoutProfileConverter.convertBasalRate(0), 0.001)
    }

    @Test
    fun testConvertBasalRate_highRate() {
        // 2500 milliunits = 2.5 U/hr
        assertEquals(2.5, NightscoutProfileConverter.convertBasalRate(2500), 0.001)
    }

    @Test
    fun testConvertBasalRate_preciseRate() {
        // 1250 milliunits = 1.25 U/hr
        assertEquals(1.25, NightscoutProfileConverter.convertBasalRate(1250), 0.001)
    }

    @Test
    fun testConvert_returnsNull_forIncompleteManager() {
        // A fresh IDPManager is not complete
        val idpManager = com.jwoglom.pumpx2.pump.messages.builders.IDPManager()
        assertNull(NightscoutProfileConverter.convert(idpManager))
    }
    /**
     * Build a complete IDPManager with the given profiles (in slot order). The first profile occupies
     * slot 0, which pumpX2 treats as the active profile. Slot IDs equal each profile's position so
     * they are valid indices -- pumpX2 indexes getIdpSlotIds() by getActiveIdpSlotId().
     */
    private fun completeIdpManagerWithProfiles(vararg names: String): com.jwoglom.pumpx2.pump.messages.builders.IDPManager {
        val idpManager = com.jwoglom.pumpx2.pump.messages.builders.IDPManager()
        val slotIds = (0 until 7).map { i -> if (i < names.size) i else -1 }.toIntArray()
        idpManager.processMessage(
            com.jwoglom.pumpx2.pump.messages.response.currentStatus.ProfileStatusResponse(
                names.size, slotIds[0], slotIds[1], slotIds[2], slotIds[3], slotIds[4], slotIds[5], 0
            )
        )
        val numSegments = 4
        for ((index, name) in names.withIndex()) {
            idpManager.processMessage(
                com.jwoglom.pumpx2.pump.messages.response.currentStatus.IDPSettingsResponse(
                    index, name, numSegments, 120, 500, true
                )
            )
            for (i in 0 until numSegments) {
                idpManager.processMessage(
                    com.jwoglom.pumpx2.pump.messages.response.currentStatus.IDPSegmentResponse(
                        index, i, i * 60, 1000, 1000L, 100, 50, 0
                    )
                )
            }
        }
        return idpManager
    }

    @Test
    fun testConvert_nestsAllProfilesWithActiveDefault() {
        // Two profiles; slot 0 ("Baseline") is the active profile.
        val idpManager = completeIdpManagerWithProfiles(
            "Baseline",
            "Exercise"
        )
        assertTrue(idpManager.isComplete)

        val profile = NightscoutProfileConverter.convert(idpManager)
        assertNotNull(profile)

        // Stable document id -> re-syncs update the same Nocturne doc in place.
        assertEquals("controlx2", profile!!.id)

        // Every pump profile is nested by name in store, not just the active one.
        assertEquals(setOf("Baseline", "Exercise"), profile.store.keys.toSet())

        // defaultProfile names the active profile, which must be a key present in store.
        assertEquals("Baseline", profile.defaultProfile)
        assertTrue("Baseline" in profile.store)

        // mills set for Nocturne version ordering; startDate/createdAt ISO UTC.
        assertNotNull(profile.mills)
        assertNotNull(profile.startDate)
        assertNotNull(profile.createdAt)

        // Each nested profile carries segment rows.
        for (store in profile.store.values) {
            assertFalse(store.basal.isEmpty())
            assertFalse(store.carbRatio.isEmpty())
            assertFalse(store.sensitivity.isEmpty())
            assertFalse(store.targetLow.isEmpty())
            assertFalse(store.targetHigh.isEmpty())
        }
    }

    @Test
    fun testConvert_singleProfileStillNestedWithDefault() {
        val idpManager = completeIdpManagerWithProfiles("Baseline")
        val profile = NightscoutProfileConverter.convert(idpManager)
        assertNotNull(profile)

        assertEquals("controlx2", profile!!.id)
        assertEquals(setOf("Baseline"), profile.store.keys.toSet())
        assertEquals("Baseline", profile.defaultProfile)
        assertTrue("Baseline" in profile.store)
    }
}
