package com.sza.fastmediasorter.domain.remoteschedule

/**
 * How the phone answers incoming `DEVICE-EXCHANGE` 1.15 `schedule-request` frames (`item FT`):
 * ask every time (default), always allow, or never allow.
 */
enum class RemoteScheduleConsentPolicy(val wire: String) {
    ASK("ask"),
    ALWAYS("always"),
    NEVER("never"),
    ;

    companion object {
        fun fromWire(raw: String?): RemoteScheduleConsentPolicy =
            entries.firstOrNull { it.wire == raw } ?: ASK
    }
}
