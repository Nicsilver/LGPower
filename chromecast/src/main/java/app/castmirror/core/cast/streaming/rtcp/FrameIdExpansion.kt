package app.castmirror.core.cast.streaming.rtcp

/**
 * Re-expansion of truncated sequence values (`openscreen:cast/streaming/impl/expanded_value_base.h`).
 *
 * Cast puts only the **low 8 bits** of a 32-bit frame id on the wire, so the sender reconstructs
 * the full id from context. openscreen admits the spec flaw: a very late RTCP packet can be
 * misread as a higher-numbered frame. It is baked into the spec and deployed widely; the
 * mitigation is `kMaxUnackedFrames = 120`, less than half the 8-bit range.
 */
object FrameIdExpansion {

    /**
     * Greatest value <= [reference] whose low 8 bits equal [truncated] (Cast feedback checkpoint,
     * which never exceeds the highest enqueued frame).
     */
    fun expandLessThanOrEqual(reference: Int, truncated: Int): Int {
        var result = (reference and 0xFFFFFF00.toInt()) or (truncated and 0xFF)
        if (result > reference) result -= 0x100
        return result
    }

    /**
     * Smallest value > [reference] whose low 8 bits equal [truncated] (NACK "within frame id"
     * fields, always above the checkpoint).
     */
    fun expandGreaterThan(reference: Int, truncated: Int): Int =
        expandLessThanOrEqual(reference + 0x100, truncated)

    /** Value closest to [reference] whose low [bits] bits equal [truncated] (event-log RTP timestamps). */
    fun expandNearest(reference: Long, truncated: Long, bits: Int): Long {
        val span = 1L shl bits
        val mask = span - 1
        // Openscreen's max_distance_for_expansion() is mask / 2 - 1 (one less than half the span).
        val maxPossible = reference + mask / 2
        var result = (maxPossible and mask.inv()) or (truncated and mask)
        if (result > maxPossible) result -= span
        return result
    }
}
