package com.sza.fastmediasorter.wear.data.wear

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** FMSAND-5642: metadata written into `meta.json` inside the watch ticket ZIP bundle. */
data class WearTicketSubmitMeta(
    @SerializedName("requestId") val requestId: String = "",
    @SerializedName("formatVersion") val formatVersion: Int = FORMAT_VERSION,
    @SerializedName("appVersionName") val appVersionName: String = "",
    @SerializedName("appVersionCode") val appVersionCode: Long = 0L,
    @SerializedName("deviceModel") val deviceModel: String = "",
    @SerializedName("androidRelease") val androidRelease: String = "",
    @SerializedName("capturedAtEpochMillis") val capturedAtEpochMillis: Long = 0L,
    @SerializedName("voiceDurationMillis") val voiceDurationMillis: Long = 0L,
    @SerializedName("voiceFileName") val voiceFileName: String = DEFAULT_VOICE_ENTRY
) {
    companion object {
        const val FORMAT_VERSION: Int = 1
        const val META_ENTRY: String = "meta.json"
        const val LOG_ENTRY: String = "watch_log.txt"
        const val DEFAULT_VOICE_ENTRY: String = "watch_voice.m4a"
    }
}

/** FMSAND-5642: phone -> watch acknowledgement for one ticket bundle channel. */
data class WearTicketSubmitAck(
    @SerializedName("requestId") val requestId: String = "",
    @SerializedName("accepted") val accepted: Boolean = false,
    @SerializedName("packetId") val packetId: String? = null,
    @SerializedName("reason") val reason: String? = null
)

/** Outcome of one watch debug ticket submission to the paired phone. */
sealed interface WearTicketSubmitOutcome {
    data class Delivered(val packetId: String?) : WearTicketSubmitOutcome
    data object NoConnectedPhone : WearTicketSubmitOutcome
    data object PhoneDidNotAnswer : WearTicketSubmitOutcome
    data class PhoneRefused(val reason: String) : WearTicketSubmitOutcome
    data object VoiceMissing : WearTicketSubmitOutcome
    data object TooLarge : WearTicketSubmitOutcome
    data object Failed : WearTicketSubmitOutcome
}

/**
 * FMSAND-5642: writes `meta.json`, `watch_log.txt`, and `watch_voice.m4a` into a ZIP stream.
 * Pure JDK I/O so it is directly testable on the JVM.
 */
object WearTicketZipBuilder {

    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val EMPTY_LOG_FALLBACK = "(log buffer empty)"

    private val STAMP_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US).withZone(ZoneId.systemDefault())

    fun writeBundle(
        output: OutputStream,
        meta: WearTicketSubmitMeta,
        logText: String,
        voiceFile: File,
        gson: Gson
    ) {
        val wireGson = gson.newBuilder().disableHtmlEscaping().create()
        val stampedMeta: WearTicketSubmitMeta = meta.copy(formatVersion = WearTicketSubmitMeta.FORMAT_VERSION)
        val stamp = STAMP_FORMAT.format(Instant.ofEpochMilli(stampedMeta.capturedAtEpochMillis))
        val logBody = buildString {
            appendLine("device: ${stampedMeta.deviceModel} (Android ${stampedMeta.androidRelease})")
            appendLine("watch app: ${stampedMeta.appVersionName} (${stampedMeta.appVersionCode})")
            appendLine("captured: $stamp")
            appendLine()
            append(logText.ifBlank { EMPTY_LOG_FALLBACK })
        }

        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(WearTicketSubmitMeta.META_ENTRY))
            zip.write(wireGson.toJson(stampedMeta).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry(WearTicketSubmitMeta.LOG_ENTRY))
            zip.write(logBody.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry(WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY))
            voiceFile.inputStream().use { input ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                var read = input.read(buffer)
                while (read >= 0) {
                    zip.write(buffer, 0, read)
                    read = input.read(buffer)
                }
            }
            zip.closeEntry()
            zip.finish()
        }
    }
}
