package com.sza.fastmediasorter.wear.data.wear

import com.sza.fastmediasorter.wear.complication.WearClockStyleFaceEncoder
import com.sza.fastmediasorter.wear.domain.model.PhoneBatteryReport
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlotOption
import com.sza.fastmediasorter.wear.domain.model.WearFaceSlots
import com.sza.fastmediasorter.wear.domain.model.WearFaceSystemItem
import com.sza.fastmediasorter.wear.domain.repository.WearFaceSlotsRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPhoneBatteryRepository
import com.sza.fastmediasorter.wear.domain.usecase.RequestWearComplicationRefreshUseCase
import dagger.Lazy
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S3764 / S5265: applies one phone battery report from the phone.
 */
@Singleton
class PhoneBatteryReportReceiver @Inject constructor(
    private val phoneBatteryRepository: WearPhoneBatteryRepository,
    private val faceSlotsRepository: Lazy<WearFaceSlotsRepository>,
    private val requestComplicationRefresh: RequestWearComplicationRefreshUseCase
) {

    /**
     * An unreadable packet is dropped and the stored report kept: losing one bad message must not
     * empty a bar that still holds a usable charge ([WearClockStyleReceiver]'s rule).
     */
    suspend fun handle(payload: ByteArray) {
        val report = PhoneBatteryReportCodec.decodeEnvelope(payload)
        if (report == null) {
            Timber.w("Dropped an unreadable phone battery packet - keeping the stored report")
            return
        }
        val previous = try {
            phoneBatteryRepository.report.first().also { phoneBatteryRepository.save(report) }
        } catch (e: IOException) {
            Timber.w(e, "Failed to store the phone battery report - the watch keeps the previous one")
            return
        }
        val nowMs = System.currentTimeMillis()
        val changed = changesFaceBand(previous, report, nowMs)
        if (changed) requestComplicationRefresh.refreshPhoneBatteryBand()
        refreshBatterySlotsIfNeeded(previous, report, nowMs)
    }

    private suspend fun refreshBatterySlotsIfNeeded(
        previous: PhoneBatteryReport?,
        report: PhoneBatteryReport,
        nowMs: Long
    ) {
        val ageMs = previous?.let { nowMs - it.timestampMs }
        val prevStale = ageMs == null || ageMs !in 0..WearPhoneBatteryRepository.STALE_AFTER_MS
        if (!prevStale && previous?.percent == report.percent) return
        val slots = faceSlotsRepository.get().slots.first()
        val batterySlots = (1..WearFaceSlots.SLOT_COUNT).filter { slot ->
            slots.optionFor(slot) == WearFaceSlotOption.System(WearFaceSystemItem.BATTERY)
        }
        if (batterySlots.isNotEmpty()) {
            requestComplicationRefresh.refreshFaceSlots(batterySlots)
        }
    }

    // A stale stored report always asks: the face may have been redrawn with the empty track since.
    private fun changesFaceBand(previous: PhoneBatteryReport?, report: PhoneBatteryReport, nowMs: Long): Boolean {
        val stored = WearClockStyleFaceEncoder.phoneBatteryBand(previous, nowMs)
        return stored == WearClockStyleFaceEncoder.BAND_STALE ||
            stored != WearClockStyleFaceEncoder.phoneBatteryBand(report, nowMs)
    }
}
