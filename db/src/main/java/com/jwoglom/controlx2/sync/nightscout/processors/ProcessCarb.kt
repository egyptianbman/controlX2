package com.jwoglom.controlx2.sync.nightscout.processors

import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.sync.nightscout.NightscoutSyncConfig
import com.jwoglom.controlx2.sync.nightscout.ProcessorType
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutApi
import com.jwoglom.pumpx2.pump.messages.response.historyLog.CarbEnteredHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HistoryLogParser

/**
 * Process carb entries for Nightscout upload.
 *
 * This processor uploads nothing on its own. A carb intake is only real once a bolus follows it, so
 * carbs are correlated with their funding bolus and uploaded as "Carb Correction" treatments inside
 * [ProcessBolus] at the moment that bolus begins delivery. Keeping carb publication tied to a
 * following bolus is what prevents publishing carbs the user entered but never funded.
 *
 * Its cursor still advances each sync (see [process]), so the coordinator's range keeps moving and
 * the carb logs remain in the repo for [ProcessBolus] to scan back through.
 */
class ProcessCarb(
    nightscoutApi: NightscoutApi,
    historyLogRepo: HistoryLogRepo
) : BaseProcessor(nightscoutApi, historyLogRepo) {

    override fun processorType() = ProcessorType.CARB

    override fun supportedTypeIds(): Set<Int> {
        return setOfNotNull(
            HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[CarbEnteredHistoryLog::class.java]
        )
    }

    override suspend fun process(
        logs: List<HistoryLogItem>,
        config: NightscoutSyncConfig
    ): Int {
        // Publishes nothing: every carb is correlated and uploaded by ProcessBolus. The cursor
        // still advances via the coordinator so the range keeps moving.
        return 0
    }
}
