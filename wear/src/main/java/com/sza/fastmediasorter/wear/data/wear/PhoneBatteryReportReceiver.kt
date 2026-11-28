package com.sza.fastmediasorter.wear.data.wear

import com.sza.fastmediasorter.wear.complication.WearClockStyleFaceEncoder
import com.sza.fastmediasorter.wear.domain.model.PhoneBatteryReport
import com.sza.fastmediasorter.wear.domain.repository.WearPhoneBatteryRepository
import com.sza.fastmediasorter.wear.domain.usecase.RequestWearComplicationRefreshUseCase
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S3764: applies one phone battery report from the phone.
 *
 * Its own class rather than a branch body in the listener service, for [WearClockStyleReceiver]'s
 * reason: the write and the face refresh must outlive that service's callback, which the platform
 * destroys shortly after it returns.
 */
@Singleton
class PhoneBatteryReportReceiver @Inject constructor(
    private val phoneBatteryRepository: WearPhoneBatteryRepository,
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
        // The style provider declares no polling, so only a request makes the face show a new band.
        // S4940: the phone's heartbeat mostly repeats the band already drawn, and asking again only
        // wakes the app.
        val changed = changesFaceBand(previous, report, System.currentTimeMillis())
        Timber.d("S4940: phone battery report applied, face band changed=$changed")
        if (changed) requestComplicationRefresh.refreshPhoneBatteryBand()
    }

    // A stale stored report always asks: the face may have been redrawn with the empty track since.
    private fun changesFaceBand(previous: PhoneBatteryReport?, report: PhoneBatteryReport, nowMs: Long): Boolean {
        val stored = WearClockStyleFaceEncoder.phoneBatteryBand(previous, nowMs)
        return stored == WearClockStyleFaceEncoder.BAND_STALE ||
            stored != WearClockStyleFaceEncoder.phoneBatteryBand(report, nowMs)
    }
}
