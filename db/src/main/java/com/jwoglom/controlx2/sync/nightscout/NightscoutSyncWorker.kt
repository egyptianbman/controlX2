package com.jwoglom.controlx2.sync.nightscout

import android.content.Context
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import com.jwoglom.controlx2.db.historylog.HistoryLogDatabase
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.db.nightscout.NightscoutSyncStateDatabase
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import android.widget.Toast
import java.time.LocalDateTime

/**
 * Worker for periodic Nightscout sync
 *
 * Can be integrated into CommService or run standalone.
 * Handles background sync on a periodic interval.
 */
class NightscoutSyncWorker(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val pumpSid: Int
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    private var syncRunnable: Runnable? = null
    private var isRunning = false
    // True while a syncAll is in flight. Read by sync-after-fetch to avoid launching a
    // concurrent sync; distinct from isRunning, which only tracks the periodic schedule.
    @Volatile
    private var syncing = false

    /**
     * Start periodic sync
     */
    fun start() {
        if (isRunning) {
            Timber.w("NightscoutSyncWorker already running")
            return
        }

        val config = NightscoutSyncConfig.load(prefs)
        if (!config.enabled) {
            Timber.i("Nightscout sync is disabled, not starting worker")
            return
        }

        isRunning = true
        Timber.i("Starting NightscoutSyncWorker with ${config.syncIntervalMinutes}min interval")

        scheduleNextSync(config.syncIntervalMinutes)
    }

    /**
     * Stop periodic sync
     */
    fun stop() {
        if (!isRunning) {
            return
        }

        isRunning = false
        syncRunnable?.let { handler.removeCallbacks(it) }
        Timber.i("Stopped NightscoutSyncWorker")
    }

    /**
     * Whether the periodic sync worker is currently running.
     */
    fun isRunning(): Boolean = isRunning

    /**
     * Whether a syncAll is currently in flight. sync-after-fetch reads this to avoid launching a
     * concurrent sync; the periodic schedule (isRunning) is not a reliable proxy for that.
     */
    fun isSyncing(): Boolean = syncing

    /**
     * Run a single sync, skipping if one is already in flight. [syncing] is set around
     * [withCoordinator] so both sync-after-fetch and the periodic path converge on one guard.
     */
    private fun runSync() {
        if (syncing) return
        syncing = true
        scope.launch {
            try {
                withCoordinator { it.syncAll() }
            } finally {
                syncing = false
            }
        }
    }

    /**
     * Trigger an immediate sync (does not affect periodic schedule). Skips if a sync is in flight.
     */
    fun syncNow() {
        Timber.i("Triggering immediate Nightscout sync")
        runSync()
    }

    /**
     * Upload pump profile to Nightscout.
     * Call when IDPManager profile data becomes complete.
     */
    fun uploadProfile(idpManager: com.jwoglom.pumpx2.pump.messages.builders.IDPManager) {
        scope.launch {
            try {
                val profile = NightscoutProfileConverter.convert(idpManager)
                if (profile == null) {
                    Timber.d("IDPManager data incomplete, skipping profile upload")
                    return@launch
                }

                val config = NightscoutSyncConfig.load(prefs)
                if (!config.enabled || !config.isValid()) {
                    Timber.d("Nightscout sync disabled, skipping profile upload")
                    return@launch
                }

                val normalizedUrl = normalizeNightscoutUrl(config.nightscoutUrl) ?: return@launch
                val nightscoutClient = NightscoutClient(normalizedUrl, config.apiSecret)

                val nsDb = NightscoutSyncStateDatabase.getDatabase(context)
                val configWithModel = config.copy(
                    pumpModelName = readPumpModelName(context) ?: "Tandem Pump",
                    pumpMode = readPumpMode(context)
                )

                val coordinator = NightscoutSyncCoordinator(
                    HistoryLogRepo(HistoryLogDatabase.getDatabase(context).historyLogDao()),
                    nightscoutClient,
                    nsDb.nightscoutSyncStateDao(),
                    nsDb.nightscoutProcessorStateDao(),
                    configWithModel,
                    pumpSid
                )

                coordinator.uploadProfile(profile)
            } catch (e: Exception) {
                Timber.e(e, "Error uploading profile to Nightscout")
            }
        }
    }

    /**
     * Schedule the next sync
     */
    private fun scheduleNextSync(intervalMinutes: Int) {
        if (!isRunning) {
            return
        }

        val runnable = Runnable {
            scope.launch {
                runSync()
                scheduleNextSync(intervalMinutes)
            }
        }

        syncRunnable = runnable
        handler.postDelayed(runnable, intervalMinutes * 60 * 1000L)
    }

    /**
     * Validate config, verify connectivity, build a coordinator, run [action], and record
     * success/failure. Returns true only when [action] produced a SyncResult.Success.
     * Shared by the periodic and retroactive paths so validation and error handling live once.
     */
    private suspend fun withCoordinator(
        action: suspend (NightscoutSyncCoordinator) -> SyncResult
    ): Boolean {
        try {
            val config = NightscoutSyncConfig.load(prefs)

            if (!config.enabled) {
                Timber.d("Nightscout sync is disabled, skipping")
                return false
            }

            if (!config.isValid()) {
                Timber.e("Nightscout configuration is invalid, skipping sync")
                NightscoutSyncStatusStore.recordFailure(prefs, "Nightscout configuration is invalid")
                return false
            }

            val normalizedUrl = normalizeNightscoutUrl(config.nightscoutUrl)
            if (normalizedUrl == null) {
                Timber.e("Nightscout URL is invalid, skipping sync")
                NightscoutSyncStatusStore.recordFailure(prefs, "Nightscout URL is invalid")
                return false
            }

            val connectivityCheck = checkNightscoutConnection(normalizedUrl, config.apiSecret)
            if (connectivityCheck.isFailure) {
                val message = connectivityCheck.exceptionOrNull()?.message ?: "Connection test failed"
                Timber.e("Nightscout connection check failed: $message")
                NightscoutSyncStatusStore.recordFailure(prefs, "Connection failed: $message")
                return false
            }

            // Create coordinator with dependencies
            val historyLogRepo = HistoryLogRepo(
                HistoryLogDatabase.getDatabase(context).historyLogDao()
            )
            val nightscoutClient = NightscoutClient(
                normalizedUrl,
                config.apiSecret
            )
            val nsDb = NightscoutSyncStateDatabase.getDatabase(context)
            val syncStateDao = nsDb.nightscoutSyncStateDao()
            val processorStateDao = nsDb.nightscoutProcessorStateDao()

            val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val phoneBattery = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ?.takeIf { it in 0..100 }

            val configWithModel = config.copy(
                pumpModelName = readPumpModelName(context) ?: "Tandem Pump",
                pumpMode = readPumpMode(context),
                uploaderBattery = phoneBattery
            )

            val coordinator = NightscoutSyncCoordinator(
                historyLogRepo,
                nightscoutClient,
                syncStateDao,
                processorStateDao,
                configWithModel,
                pumpSid
            )

            // Perform sync
            return when (val result = action(coordinator)) {
                is SyncResult.Success -> {
                    NightscoutSyncStatusStore.recordSuccess(prefs)
                    Timber.i(
                        "Nightscout sync completed: " +
                        "processed ${result.processedCount}, " +
                        "uploaded ${result.uploadedCount}, " +
                        "seqId ${result.seqIdRange.first}..${result.seqIdRange.second}"
                    )
                    true
                }
                is SyncResult.NoData -> {
                    NightscoutSyncStatusStore.recordSuccess(prefs)
                    Timber.d("No new data to sync")
                    false
                }
                is SyncResult.Disabled -> {
                    Timber.d("Nightscout sync is disabled")
                    false
                }
                is SyncResult.InvalidConfig -> {
                    NightscoutSyncStatusStore.recordFailure(prefs, "Nightscout configuration is invalid")
                    Timber.e("Nightscout configuration is invalid")
                    false
                }
            }
        } catch (e: Exception) {
            NightscoutSyncStatusStore.recordFailure(
                prefs,
                e.message ?: "Unexpected Nightscout sync error"
            )
            Timber.e(e, "Error during Nightscout sync")
            return false
        }
    }

    /**
     * Retroactively sync the range [startLdt]..[endLdt]; the coordinator maps it to a seqId range.
     * Fires [onProgress] (done, total) per processor on the IO thread for UI progress bars;
     * toasts report start and completion/error on the main thread.
     */
    fun syncRetroactiveRange(
        startLdt: LocalDateTime,
        endLdt: LocalDateTime,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ) {
        Timber.i("Triggering retroactive Nightscout sync: $startLdt to $endLdt")
        toast("Syncing data to NightScout\u2026")
        scope.launch {
            if (withCoordinator { it.syncRetroactive(startLdt, endLdt, onProgress) }) {
                toast("Uploaded to NightScout")
            } else {
                toast("Couldn't send to NightScout")
            }
        }
    }

    /** Show a toast on the main thread (this worker runs on an IO coroutine). */
    private fun toast(message: String) {
        handler.post {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun checkNightscoutConnection(baseUrl: String, apiSecret: String): Result<Unit> {
        return runCatching {
            val statusUrl = URL("$baseUrl/api/v1/verifyauth")
            val connection = (statusUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty(NightscoutApiSecretHeader, hashNightscoutApiSecret(apiSecret))
                connectTimeout = 10000
                readTimeout = 10000
                doInput = true
            }

            try {
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    val errorBody = connection.errorStream?.use { stream ->
                        BufferedReader(InputStreamReader(stream)).readText()
                    } ?: ""
                    throw IllegalStateException("HTTP $responseCode $errorBody".trim())
                }
            } finally {
                connection.disconnect()
            }
        }
    }

    companion object {
        /**
         * Pump model name lives in the legacy "WearX2" SharedPreferences file
         * (see Prefs / WearPrefs in the host apps). Both the mobile and wear
         * apps write to the same file name and key, so the `:db` module reads
         * directly from it instead of depending on the host's Prefs class.
         */
        private const val WEARX2_PREFS_FILE = "WearX2"
        private const val PUMP_MODEL_NAME_KEY = "pump-model-name"

        private fun readPumpModelName(context: Context): String? =
            context.getSharedPreferences(WEARX2_PREFS_FILE, Context.MODE_PRIVATE)
                .getString(PUMP_MODEL_NAME_KEY, null)

        const val PUMP_MODE_KEY = "control-iq-mode"

        private fun readPumpMode(context: Context): String? =
            context.getSharedPreferences(WEARX2_PREFS_FILE, Context.MODE_PRIVATE)
                .getString(PUMP_MODE_KEY, null)

        private var instance: NightscoutSyncWorker? = null

        fun getInstance(context: Context, prefs: SharedPreferences, pumpSid: Int): NightscoutSyncWorker {
            return instance ?: synchronized(this) {
                instance ?: NightscoutSyncWorker(
                    context.applicationContext,
                    prefs,
                    pumpSid
                ).also { instance = it }
            }
        }

        /**
         * Start Nightscout sync worker (if enabled)
         */
        fun startIfEnabled(context: Context, prefs: SharedPreferences, pumpSid: Int) {
            val config = NightscoutSyncConfig.load(prefs)
            if (config.enabled) {
                getInstance(context, prefs, pumpSid).start()
            }
        }

        /**
         * Stop Nightscout sync worker
         */
        fun stopIfRunning() {
            instance?.stop()
        }

        /**
         * Upload pump profile to Nightscout if the worker is running.
         * Safe to call even if the worker hasn't been started.
         */
        fun uploadProfileIfRunning(idpManager: com.jwoglom.pumpx2.pump.messages.builders.IDPManager) {
            instance?.uploadProfile(idpManager)
        }
    }
}
