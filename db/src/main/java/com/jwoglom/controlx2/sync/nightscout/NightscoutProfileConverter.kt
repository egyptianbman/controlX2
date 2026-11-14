package com.jwoglom.controlx2.sync.nightscout

import com.jwoglom.controlx2.sync.nightscout.models.NightscoutProfile
import com.jwoglom.controlx2.sync.nightscout.models.ProfileStore
import com.jwoglom.controlx2.sync.nightscout.models.TimeValue
import com.jwoglom.pumpx2.pump.messages.builders.IDPManager
import com.jwoglom.pumpx2.pump.messages.models.InsulinUnit
import com.jwoglom.pumpx2.pump.messages.response.currentStatus.IDPSegmentResponse
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Converts IDPManager profile data from the pump into a Nightscout-compatible profile.
 */
object NightscoutProfileConverter {

    /**
     * Stable document id for the controlX2-uploaded profile document. Kept constant so re-syncs
     * update the same Nocturne document in place (idempotent) instead of forking new profile docs.
     */
    const val PROFILE_DOCUMENT_ID = "controlx2"

    /**
     * Convert ALL IDPManager profiles into a single Nightscout-compatible document.
     *
     * Nocturne expects one document with a `store` Dictionary keyed by profile name and
     * `defaultProfile` naming the active one; it decomposes each store entry into V4 rows and
     * selects the current profile from the newest document. Sending every profile nested by name
     * (not just the active one) keeps custom profiles visible and keeps `defaultProfile` resolving
     * to a key that actually exists in `store`.
     *
     * @param idpManager A complete IDPManager with profile data
     * @return NightscoutProfile ready for upload, or null if data is insufficient
     */
    fun convert(idpManager: IDPManager): NightscoutProfile? {
        if (!idpManager.isComplete) return null

        val activeProfile = idpManager.activeProfile ?: return null
        val activeSegments = activeProfile.segments ?: return null
        if (activeSegments.isEmpty()) return null

        val timezone = ZoneId.systemDefault().id
        // startDate is Nocturne's authoritative "applies from" (drives version ordering / when-in
        // force); send UTC with a consistent mills so the doc is always in force at sync time.
        val now = ZonedDateTime.now(ZoneOffset.UTC)
        val startDate = now.format(DateTimeFormatter.ISO_INSTANT)
        val mills = now.toInstant().toEpochMilli()

        val store = LinkedHashMap<String, ProfileStore>()
        var activeName = activeProfile.idpSettingsResponse?.name ?: "Default"

        for (profile in idpManager.profiles) {
            val segments = profile.segments ?: continue
            if (segments.isEmpty()) continue
            val name = profile.idpSettingsResponse?.name ?: "Default"
            store[name] = buildProfileStore(segments, timezone)
            if (profile.idpId == activeProfile.idpId) activeName = name
        }

        return NightscoutProfile(
            id = PROFILE_DOCUMENT_ID,
            defaultProfile = activeName,
            store = store,
            startDate = startDate,
            mills = mills,
            createdAt = startDate
        )
    }

    private fun buildProfileStore(
        segments: List<IDPSegmentResponse>,
        timezone: String
    ): ProfileStore {
        val basalRates = mutableListOf<TimeValue>()
        val carbRatios = mutableListOf<TimeValue>()
        val sensitivities = mutableListOf<TimeValue>()
        val targetLows = mutableListOf<TimeValue>()
        val targetHighs = mutableListOf<TimeValue>()

        for (segment in segments) {
            val startMinutes = segment.profileStartTime
            val timeStr = formatMinutesAsTime(startMinutes)
            val timeAsSeconds = startMinutes * 60

            basalRates.add(TimeValue(
                time = timeStr,
                value = InsulinUnit.from1000To1(segment.profileBasalRate.toLong()),
                timeAsSeconds = timeAsSeconds
            ))

            carbRatios.add(TimeValue(
                time = timeStr,
                value = segment.profileCarbRatio.toDouble(),
                timeAsSeconds = timeAsSeconds
            ))

            sensitivities.add(TimeValue(
                time = timeStr,
                value = segment.profileISF.toDouble(),
                timeAsSeconds = timeAsSeconds
            ))

            targetLows.add(TimeValue(
                time = timeStr,
                value = segment.profileTargetBG.toDouble(),
                timeAsSeconds = timeAsSeconds
            ))

            targetHighs.add(TimeValue(
                time = timeStr,
                value = segment.profileTargetBG.toDouble(),
                timeAsSeconds = timeAsSeconds
            ))
        }

        return ProfileStore(
            dia = 5.0,  // Tandem pumps use 5h DIA for Control-IQ
            timezone = timezone,
            units = "mg/dl",
            carbRatio = carbRatios,
            sensitivity = sensitivities,
            basal = basalRates,
            targetLow = targetLows,
            targetHigh = targetHighs
        )
    }

    /**
     * Convert minutes since midnight to "HH:MM" format.
     */
    internal fun formatMinutesAsTime(totalMinutes: Int): String {
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return "%02d:%02d".format(hours, minutes)
    }

    /**
     * Convert a basal rate in milliunits to units per hour.
     */
    internal fun convertBasalRate(milliunits: Long): Double {
        return InsulinUnit.from1000To1(milliunits)
    }
}
