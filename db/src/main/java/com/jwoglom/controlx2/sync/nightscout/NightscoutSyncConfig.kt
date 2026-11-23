package com.jwoglom.controlx2.sync.nightscout

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Configuration for Nightscout sync
 *
 * Stored in SharedPreferences and loaded/saved via companion object methods
 */
data class NightscoutSyncConfig(
    val enabled: Boolean = false,
    val nightscoutUrl: String = "",
    val apiSecret: String = "",

    // Enabled processors (stored as serialized string set in SharedPreferences)
    val enabledProcessors: Set<ProcessorType> = ProcessorType.all(),

    // Sync settings
    val syncIntervalMinutes: Int = 15,

    // Initial lookback when first enabled (hours)
    val initialLookbackHours: Int = 24,

    // Pump model name for Nightscout device identification
    val pumpModelName: String = "Tandem Pump",
    // Current pump closed-loop mode for the Nocturne V4 pump snapshot (Automatic/Sleep/Exercise).
    // Populated at sync time from the persisted user mode; null omits the pumpMode field.
    val pumpMode: String? = null,
    // Attach human-readable notes to uploaded treatments. Disabled by default to avoid clutter
    // in Nocturne; enable to mirror NightScout's note behavior.
    val includeNotes: Boolean = false,

    // Phone battery percentage (populated at sync time, not persisted)
    val uploaderBattery: Int? = null,

    // Trigger a Nightscout sync immediately after pump data is fetched into the local DB.
    // Useful for reducing end-to-end latency to NightScout when the pump refresh interval
    // is long.
    val syncAfterFetch: Boolean = false,
) {
    companion object {
        private const val PREF_SYNC_AFTER_FETCH = "nightscout_sync_after_fetch"
        private const val PREF_ENABLED = "nightscout_enabled"
        private const val PREF_URL = "nightscout_url"
        private const val PREF_API_SECRET = "nightscout_api_secret"
        private const val PREF_ENABLED_PROCESSORS = "nightscout_enabled_processors"
        private const val PREF_SYNC_INTERVAL = "nightscout_sync_interval"
        private const val PREF_INITIAL_LOOKBACK = "nightscout_initial_lookback_hours"
        private const val PREF_INCLUDE_NOTES = "nightscout_include_notes"

        /**
         * Load configuration from SharedPreferences
         */
        fun load(prefs: SharedPreferences): NightscoutSyncConfig {
            val enabledProcessorsStr = prefs.getStringSet(
                PREF_ENABLED_PROCESSORS,
                ProcessorType.all().map { it.name }.toSet()
            ) ?: emptySet()

            val enabledProcessors = enabledProcessorsStr
                .mapNotNull { ProcessorType.fromName(it) }
                .toSet()

            return NightscoutSyncConfig(
                enabled = prefs.getBoolean(PREF_ENABLED, false),
                nightscoutUrl = prefs.getString(PREF_URL, "") ?: "",
                apiSecret = prefs.getString(PREF_API_SECRET, "") ?: "",
                enabledProcessors = enabledProcessors,
                syncIntervalMinutes = prefs.getInt(PREF_SYNC_INTERVAL, 15),
                initialLookbackHours = prefs.getInt(PREF_INITIAL_LOOKBACK, 24),
                includeNotes = prefs.getBoolean(PREF_INCLUDE_NOTES, false),
                syncAfterFetch = prefs.getBoolean(PREF_SYNC_AFTER_FETCH, false)
            )
        }

        /**
         * Save configuration to SharedPreferences
         */
        fun save(prefs: SharedPreferences, config: NightscoutSyncConfig) {
            prefs.edit {
                putBoolean(PREF_ENABLED, config.enabled)
                putString(PREF_URL, config.nightscoutUrl)
                putString(PREF_API_SECRET, config.apiSecret)
                putStringSet(
                    PREF_ENABLED_PROCESSORS,
                    config.enabledProcessors.map { it.name }.toSet()
                )
                putInt(PREF_SYNC_INTERVAL, config.syncIntervalMinutes)
                putInt(PREF_INITIAL_LOOKBACK, config.initialLookbackHours)
                putBoolean(PREF_INCLUDE_NOTES, config.includeNotes)
                putBoolean(PREF_SYNC_AFTER_FETCH, config.syncAfterFetch)
            }
        }
    }

    /**
     * Validate configuration
     */
    fun isValid(): Boolean {
        return normalizeNightscoutUrl(nightscoutUrl) != null && apiSecret.isNotBlank()
    }

    /**
     * Get sanitized Nightscout URL (remove trailing slash)
     */
    fun getSanitizedUrl(): String {
        return normalizeNightscoutUrl(nightscoutUrl) ?: nightscoutUrl.trimEnd('/')
    }
    /**
     * Build the human-readable notes attached to an uploaded treatment, or null when notes are
     * disabled by config (Nocturne clutter toggle). The [builder] runs only when notes are
     * enabled, so string construction is skipped for the common disabled case.
     */
    fun buildNotes(builder: StringBuilder.() -> Unit): String? =
        if (includeNotes) buildString(builder) else null

    /**
     * Build human-readable notes that are ALWAYS uploaded regardless of the [includeNotes] toggle.
     * Used for announcements/alarms (eventType="Announcement"), which carry non-redundant
     * information (alert IDs) that must reach Nocturne even when the user disables redundant notes.
     * Redundant notes (structured treatments) still go through [buildNotes] and stay gated by the toggle.
     */
    fun buildAlwaysNotes(builder: StringBuilder.() -> Unit): String = buildString(builder)
}
