package app.castmirror.core.cast.streaming.rtcp

/**
 * NTP timestamp conversions (`openscreen:cast/streaming/impl/ntp_time.{h,cc}`): high 32 bits are
 * seconds since 1900-01-01, low 32 bits a fraction of a second in units of 2^-32 s.
 */
object NtpTime {
    /** Seconds between the NTP epoch (1900-01-01) and the Unix epoch (1970-01-01). */
    const val EPOCH_OFFSET_SECONDS = 2_208_988_800L

    /** Converts Unix milliseconds to a 64-bit NTP timestamp. */
    fun fromUnixMillis(unixMillis: Long): Long {
        val seconds = Math.floorDiv(unixMillis, 1000L) + EPOCH_OFFSET_SECONDS
        val millisPart = Math.floorMod(unixMillis, 1000L)
        val fraction = (millisPart shl 32) / 1000L
        return (seconds shl 32) or (fraction and 0xFFFFFFFFL)
    }

    /**
     * "Status report id": the **middle 32 bits** of an NTP timestamp
     * (`0x0192a3b4c5d6e7f8 -> 0xa3b4c5d6`), echoed in `last_status_report_id` for RTT.
     */
    fun toStatusReportId(ntp: Long): Long = (ntp ushr 16) and 0xFFFFFFFFL

}
