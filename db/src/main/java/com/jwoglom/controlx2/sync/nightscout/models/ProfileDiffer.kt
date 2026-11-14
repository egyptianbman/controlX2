package com.jwoglom.controlx2.sync.nightscout.models

/**
 * Semantic diff between controlX2's locally-built pump profile and the profiles currently stored
 * on Nightscout/Nocturne. Used to skip redundant uploads (dedup).
 *
 * Nocturne reassembles the profile store from its V4 rows and adds bookkeeping fields
 * (srvModified, srvCreated, mills, startDate, ...), so a raw byte/JSON compare false-positives on
 * every read. Instead we compare only the content controlX2 owns: each owned profile's schedule
 * entries (basal, carbRatio, sensitivity, targetLow, targetHigh) plus dia/timezone/units, and the
 * defaultProfile name. Foreign profiles (present on the server but never uploaded by controlX2)
 * are ignored, so they never force a spurious upload.
 */
object ProfileDiffer {

    // Doubles compare with a small epsilon: JSON round-trips of schedule values are exact in
    // practice, but a tiny tolerance guards against float noise from Nocturne's normalization.
    private const val DELTA = 1e-9

    /**
     * True when the local pump profile differs from what Nightscout currently holds, so an upload
     * is warranted.
     *
     * @param local the profile controlX2 would upload (built from the pump via the IDPManager)
     * @param remote the profiles currently stored on Nightscout
     */
    fun profilesDiffer(local: NightscoutProfile, remote: List<NightscoutProfile>): Boolean {
        // No remote document (read failed / nothing uploaded yet) -> nothing to compare -> upload.
        val remoteDoc = remote.firstOrNull { it.id == local.id } ?: remote.firstOrNull()
        if (remoteDoc == null) return true

        if (local.defaultProfile != remoteDoc.defaultProfile) return true

        // Only diff the profiles controlX2 owns (local.store keys). A foreign profile in the
        // server store is ignored and must not force an upload.
        for ((name, localStore) in local.store) {
            val remoteStore = remoteDoc.store[name] ?: return true
            if (profileStoreDiffer(localStore, remoteStore)) return true
        }
        return false
    }

    private fun profileStoreDiffer(a: ProfileStore, b: ProfileStore): Boolean {
        if (!close(a.dia, b.dia)) return true
        if (a.units != b.units) return true
        if (a.timezone != b.timezone) return true
        if (!timeValuesEqual(a.basal, b.basal)) return true
        if (!timeValuesEqual(a.carbRatio, b.carbRatio)) return true
        if (!timeValuesEqual(a.sensitivity, b.sensitivity)) return true
        if (!timeValuesEqual(a.targetLow, b.targetLow)) return true
        if (!timeValuesEqual(a.targetHigh, b.targetHigh)) return true
        return false
    }

    private fun timeValuesEqual(a: List<TimeValue>, b: List<TimeValue>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i].time != b[i].time) return false
            if (!close(a[i].value, b[i].value)) return false
            if (a[i].timeAsSeconds != b[i].timeAsSeconds) return false
        }
        return true
    }

    private fun close(a: Double, b: Double): Boolean = kotlin.math.abs(a - b) <= DELTA
}
