package com.jwoglom.controlx2.sync.nightscout.processors

import com.jwoglom.controlx2.db.historylog.HistoryLogItem
import com.jwoglom.controlx2.db.historylog.HistoryLogRepo
import com.jwoglom.controlx2.sync.nightscout.NightscoutSyncConfig
import com.jwoglom.controlx2.sync.nightscout.ProcessorType
import com.jwoglom.controlx2.sync.nightscout.api.NightscoutApi
import com.jwoglom.controlx2.sync.nightscout.models.NightscoutTreatment
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HistoryLogParser
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HypoMinimizerSuspendHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.PumpingSuspendedHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.HypoMinimizerResumeHistoryLog
import com.jwoglom.pumpx2.pump.messages.response.historyLog.PumpingResumedHistoryLog
import timber.log.Timber

/**
 * Process basal suspend/resume events for Nightscout upload.
 *
 * Suspend records ("Pump Suspend") open a pump-mode span and resume records close it.
 * They MUST be uploaded in the SAME Nightscout batch (a single uploadTreatments call) so
 * Nocturne's FoldPumpSuspensions can pair each suspend with the matching resume.
 * See INTENTIONAL in process().
 */
class ProcessBasalResume(
    nightscoutApi: NightscoutApi,
    historyLogRepo: HistoryLogRepo
) : BaseProcessor(nightscoutApi, historyLogRepo) {

    override fun processorType() = ProcessorType.BASAL_RESUME

    override fun supportedTypeIds(): Set<Int> {
        return setOfNotNull(
            HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[PumpingSuspendedHistoryLog::class.java],
            HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[HypoMinimizerSuspendHistoryLog::class.java],
            HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[PumpingResumedHistoryLog::class.java],
            HistoryLogParser.LOG_MESSAGE_CLASS_TO_ID[HypoMinimizerResumeHistoryLog::class.java]
        )
    }

    override suspend fun process(
        logs: List<HistoryLogItem>,
        config: NightscoutSyncConfig
    ): Int {
        if (logs.isEmpty()) {
            return 0
        }

        // Convert history logs to Nightscout treatments
        val treatments = logs.mapNotNull { item ->
            try {
                basalStateToNightscoutTreatment(item, config)
            } catch (e: Exception) {
                Timber.e(e, "Failed to convert basal state seqId=${item.seqId}")
                null
            }
        }

        if (treatments.isEmpty()) {
            Timber.d("${processorName()}: No treatments to upload")
            return 0
        }

        // INTENTIONAL: suspend + resume MUST upload in ONE batch (single uploadTreatments call).
        //
        // Nocturne's FoldPumpSuspensions pairs a "Pump Suspend" with the next "Pump Resume"
        // within a single ingest batch. If they arrive in separate batches (two uploadTreatments
        // calls), the suspend batch closes the whole pending chain into one span before the
        // resume is seen, so every resume reports "no open span to close" and the suspension
        // renders as one continuous ~30-day event instead of discrete suspend/resume pairs.
        // This was the root cause of the ~30-day suspension bug; the fix lives in this upload
        // path because Nocturne's fold contract assumes same-batch suspend+resume.
        // Upload to Nightscout
        val result = nightscoutApi.uploadTreatments(treatments)
        return result.getOrElse {
            Timber.e(it, "${processorName()}: Upload failed")
            throw it
        }
    }

    private fun basalStateToNightscoutTreatment(item: HistoryLogItem, config: NightscoutSyncConfig): NightscoutTreatment? {
        val parsed = item.parse()

        return when (parsed) {
            is PumpingSuspendedHistoryLog -> {
                val insulinAmount = parsed.insulinAmount / 1000.0
                NightscoutTreatment.fromTimestamp(
                    eventType = "Pump Suspend",
                    timestamp = item.pumpTimeLocal(),
                    seqId = item.seqId,
                    reason = "Pumping suspended (reason: ${parsed.reasonId})",
                    notes = config.buildNotes { append("Pumping suspended, IOB: ${insulinAmount}U, reason code: ${parsed.reasonId}") }
                )
            }
            is HypoMinimizerSuspendHistoryLog -> {
                NightscoutTreatment.fromTimestamp(
                    eventType = "Pump Suspend",
                    timestamp = item.pumpTimeLocal(),
                    seqId = item.seqId,
                    reason = "Hypo Minimizer suspend"
                )
            }
            is PumpingResumedHistoryLog -> {
                NightscoutTreatment.fromTimestamp(
                    eventType = "Pump Resume",
                    timestamp = item.pumpTimeLocal(),
                    seqId = item.seqId,
                    reason = "Pumping resumed"
                )
            }
            is HypoMinimizerResumeHistoryLog -> {
                NightscoutTreatment.fromTimestamp(
                    eventType = "Note",
                    timestamp = item.pumpTimeLocal(),
                    seqId = item.seqId,
                    reason = "Hypo Minimizer resume",
                    notes = config.buildNotes { append("Hypo Minimizer resume, reason code: ${parsed.reason}") }
                )
            }
            else -> {
                Timber.w("Unexpected basal state type: ${parsed.javaClass.simpleName}")
                null
            }
        }
    }
}
