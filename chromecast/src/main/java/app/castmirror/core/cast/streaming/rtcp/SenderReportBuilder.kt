package app.castmirror.core.cast.streaming.rtcp

import app.castmirror.core.util.ByteWriter

/**
 * The Sender Report a Cast sender periodically emits, and its `StatusReportId`.
 *
 * @property statusReportId middle 32 bits of the SR's NTP timestamp; the receiver echoes it in
 *   `last_status_report_id`, which is how RTT is measured.
 */
class BuiltSenderReport(
    val packet: ByteArray,
    val statusReportId: Long,
    val ntpTimestamp: Long,
)

/**
 * Builds RTCP Sender Reports (`openscreen:cast/streaming/impl/sender_report_builder.cc`).
 *
 * The **only** RTCP packet a Cast sender is required to generate: `0x80|RC`, PT 200, length, then
 * sender SSRC, 64-bit NTP timestamp, RTP timestamp and sender packet/octet counts. Cast restricts
 * SR/RR to zero or one report block (unlike RFC 3550); a sender that has received nothing — as
 * here — sends `RC=0` with none.
 */
class SenderReportBuilder(private val senderSsrc: Long) {

    /**
     * Builds a Sender Report.
     *
     * The `(NTP, RTP)` pair is the receiver's lip-sync anchor: it says "at wall-clock time T the
     * media clock read R". Recompute it at send time via [advanceRtpTimestamp]; using the raw frame
     * timestamp causes drifting A/V sync.
     */
    fun build(
        ntpTimestamp: Long,
        rtpTimestamp: Long,
        packetCount: Long,
        octetCount: Long,
    ): BuiltSenderReport {
        val w = ByteWriter(RtcpDefines.COMMON_HEADER_SIZE + RtcpDefines.SENDER_REPORT_SIZE)
        writeCommonHeader(
            w,
            reportCountOrSubtype = 0,
            packetType = RtcpDefines.PT_SENDER_REPORT,
            payloadSize = RtcpDefines.SENDER_REPORT_SIZE,
        )
        w.u32(senderSsrc and 0xFFFFFFFFL)
        w.u64(ntpTimestamp)
        w.u32(rtpTimestamp and 0xFFFFFFFFL)
        w.u32(packetCount and 0xFFFFFFFFL)
        w.u32(octetCount and 0xFFFFFFFFL)
        return BuiltSenderReport(w.toByteArray(), NtpTime.toStatusReportId(ntpTimestamp), ntpTimestamp)
    }

    companion object {
        /**
         * Writes an RTCP common header.
         *
         * @param reportCountOrSubtype report count (SR/RR) or Cast subtype (APP/PSFB).
         * @param payloadSize payload bytes following this header; must be a multiple of 4.
         */
        fun writeCommonHeader(w: ByteWriter, reportCountOrSubtype: Int, packetType: Int, payloadSize: Int) {
            require(payloadSize % 4 == 0) { "RTCP payload size $payloadSize is not a multiple of 4" }
            require(reportCountOrSubtype in 0..31) { "report count/subtype out of range" }
            w.u8((RtcpDefines.REQUIRED_VERSION_AND_PADDING_BITS shl RtcpDefines.REPORT_COUNT_FIELD_NUM_BITS) or reportCountOrSubtype)
            w.u8(packetType)
            w.u16(payloadSize / 4)
        }

        /**
         * Advances an anchor `(referenceTimeMs, rtpTimestamp)` pair to [sendTimeMs].
         *
         * Per `sender_impl.cc`: move the anchor's reference time to the send instant and its RTP
         * timestamp by the same interval in the RTP timebase.
         */
        fun advanceRtpTimestamp(
            anchorRtpTimestamp: Long,
            anchorTimeMs: Long,
            sendTimeMs: Long,
            rtpTimebase: Int,
        ): Long = anchorRtpTimestamp + (sendTimeMs - anchorTimeMs) * rtpTimebase / 1000L
    }
}
