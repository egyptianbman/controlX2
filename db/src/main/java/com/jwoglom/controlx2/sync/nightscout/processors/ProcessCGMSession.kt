package com.jwoglom.controlx2.sync.nightscout.processors

import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.sync.nightscout.NightscoutSyncConfig
import com.jwoglom.controlx2.sync.nightscout.ProcessorType
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutApi
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutTreatment
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CgmStartSessionHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CgmStopSessionHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HistoryLogParser
import timber.log.Timber

/**
 * CGM sensor session lifecycle: sensor insertion (typeId 212) and removal (214) -- i.e. sensor swaps.
 *
 * No prior processor declared those typeIds, so sensor swaps never reached Nightscout/Nocturne;
 * retroactive re-upload could not recover them because there was nothing to re-process. Nocturne
 * recognizes "Sensor Change" as a device event, so each record becomes one such treatment.
 */
class ProcessCGMSession(
    nightscoutApi: NightscoutApi,
    historyLogRepo: HistoryLogRepo
) : BaseProcessor(nightscoutApi, historyLogRepo) {

    override fun processorType() = ProcessorType.CGM_SESSION

    override fun supportedTypeIds(): Set<Int> = setOfNotNull(
        HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[CgmStartSessionHistoryLog::class.java],
        HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[CgmStopSessionHistoryLog::class.java]
    )

    override suspend fun process(
        logs: List<HistoryLogItem>,
        config: NightscoutSyncConfig
    ): Int {
        if (logs.isEmpty()) {
            return 0
        }

        val treatments = logs.mapNotNull { item ->
            try {
                sessionToTreatment(item, config)
            } catch (e: Exception) {
                Timber.e(e, "Failed to convert CGM session seqId=${item.seqId}")
                null
            }
        }

        if (treatments.isEmpty()) {
            Timber.d("${processorName()}: No treatments to upload")
            return 0
        }

        val result = nightscoutApi.uploadTreatments(treatments)
        return result.getOrElse {
            Timber.e(it, "${processorName()}: Upload failed")
            throw it
        }
    }

    private fun sessionToTreatment(item: HistoryLogItem, config: NightscoutSyncConfig): NightscoutTreatment? =
        when (item.parse()) {
            is CgmStartSessionHistoryLog -> NightscoutTreatment.fromTimestamp(
                eventType = "Sensor Change",
                timestamp = item.pumpTimeLocal(),
                seqId = item.seqId,
                notes = config.buildNotes { append("CGM sensor inserted") }
            )
            is CgmStopSessionHistoryLog -> NightscoutTreatment.fromTimestamp(
                eventType = "Sensor Change",
                timestamp = item.pumpTimeLocal(),
                seqId = item.seqId,
                notes = config.buildNotes { append("CGM sensor removed") }
            )
            else -> {
                Timber.w("Unexpected CGM session type: ${item.parse().javaClass.simpleName}")
                null
            }
        }
}
