package com.jwoglom.controlx2.sync.nightscout.processors

import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.sync.nightscout.NightscoutSyncConfig
import com.jwoglom.controlx2.sync.nightscout.ProcessorType
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutApi
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutTreatment
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CartridgeInsertedHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CartridgeRemovedHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HistoryLogParser
import timber.log.Timber

/**
 * Cartridge swap: a new cartridge inserted (typeId 32) or the empty one removed (31).
 *
 * ProcessCartridge already handles the fill events (tubing/cannula -> "Site Change"); the
 * insert/remove pair is a distinct user event that Nocturne renders as "Insulin Change". No prior
 * processor declared those typeIds, so swaps never reached Nocturne.
 *
 * NOTE: treatments carry no notes -- notes have been observed to corrupt the Nocturne DB, so only
 * eventType + timestamp + seqId are emitted.
 */
class ProcessCartridgeSwap(
    nightscoutApi: NightscoutApi,
    historyLogRepo: HistoryLogRepo
) : BaseProcessor(nightscoutApi, historyLogRepo) {

    override fun processorType() = ProcessorType.CARTRIDGE_SWAP

    override fun supportedTypeIds(): Set<Int> = setOfNotNull(
        HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[CartridgeInsertedHistoryLog::class.java],
        HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[CartridgeRemovedHistoryLog::class.java]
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
                swapToTreatment(item)
            } catch (e: Exception) {
                Timber.e(e, "Failed to convert cartridge swap seqId=${item.seqId}")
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

    private fun swapToTreatment(item: HistoryLogItem): NightscoutTreatment? =
        when (item.parse()) {
            is CartridgeInsertedHistoryLog -> NightscoutTreatment.fromTimestamp(
                eventType = "Insulin Change",
                timestamp = item.pumpTimeLocal(),
                seqId = item.seqId
            )
            is CartridgeRemovedHistoryLog -> NightscoutTreatment.fromTimestamp(
                eventType = "Insulin Change",
                timestamp = item.pumpTimeLocal(),
                seqId = item.seqId
            )
            else -> {
                Timber.w("Unexpected cartridge swap type: ${item.parse().javaClass.simpleName}")
                null
            }
        }
}
