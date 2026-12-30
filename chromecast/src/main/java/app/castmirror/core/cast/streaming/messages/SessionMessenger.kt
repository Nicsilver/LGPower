package app.castmirror.core.cast.streaming.messages

import app.castmirror.core.StreamingConstants
import app.castmirror.core.cast.channel.CastChannel
import app.castmirror.core.cast.channel.CastChannelListener
import app.castmirror.core.cast.channel.CastMessage
import app.castmirror.core.cast.channel.Namespaces
import app.castmirror.core.util.Json
import app.castmirror.core.util.jsonObj
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Callbacks for unsolicited streaming-namespace traffic. */
interface SessionMessengerListener {
    /** An `RPC` arrived on the remoting namespace. Mirroring senders ignore these. */
    fun onRpc(rpc: RpcMessage) {}

    /** An `INPUT` arrived. Draft feature, gated behind the `input_events` extension. */
    fun onInput(base64Payload: String) {}

    /** A `STATISTICS` message arrived (GMS parses and discards these). */
    fun onStatistics(payload: Json.Obj) {}

    /** Any streaming-namespace message that was not a reply to an outstanding request. */
    fun onUnhandled(payload: Json.Obj) {}
}

/**
 * OFFER/ANSWER messaging over an established [CastChannel]: session messages ride on
 * `urn:x-cast:com.google.cast.webrtc` (and `...remoting` for RPC/INPUT) from the per-session
 * sender id to the app's `transportId`. libcast asserts nothing else is sent there.
 *
 * Replies match purely on non-negative `seqNum` (Chrome starts large/random); unknown seqNums are
 * dropped. Outgoing messages also carry `requestId` equal to `seqNum`, as GMS's channel adapter
 * puts on the wire; inbound replies are never matched on it. Reply timeout is 4000 ms.
 *
 * @param initialSeqNum GMS starts at **1** and uses the same int as Cast `requestId`; a negative
 *   value means "pick a large random start" (how [OfferProfile.OPENSCREEN_CHROME] expresses it).
 */
class SessionMessenger(
    private val channel: CastChannel,
    private val sourceId: String,
    private val destinationId: String,
    initialSeqNum: Int = 1,
) : AutoCloseable {

    private val seq = AtomicInteger(
        if (initialSeqNum >= 0) initialSeqNum else (1..1_000_000_000).random()
    )
    private val pending = ConcurrentHashMap<Int, Slot>()
    private var listener: SessionMessengerListener? = null

    private val channelListener = object : CastChannelListener {
        override fun onMessage(message: CastMessage) = handle(message)
        override fun onClosed(cause: Throwable?) {
            pending.values.forEach { it.fail(cause) }
            pending.clear()
        }
    }

    init {
        channel.addListener(channelListener)
    }

    /** Registers a listener for unsolicited streaming messages. */
    fun setListener(l: SessionMessengerListener?) { listener = l }

    /**
     * Sends [offer] and waits up to [timeoutMs] for the matching `ANSWER`.
     *
     * @return [AnswerResult.Ok], [AnswerResult.Error] (the receiver refused; terminate unless a
     *   simpler fallback offer exists) or [AnswerResult.Invalid].
     * @throws IOException on timeout, which libcast treats as a fatal session error.
     */
    fun sendOffer(offer: Offer, timeoutMs: Long = StreamingConstants.REPLY_TIMEOUT_MS): AnswerResult {
        val n = nextSeqNum()
        val reply = exchange(Namespaces.WEBRTC, offer.toMessage(n), n, timeoutMs)
        return AnswerParser.parse(reply)
    }

    /**
     * Sends `GET_CAPABILITIES` and waits for `CAPABILITIES_RESPONSE`; timeout or error means "no
     * remoting", irrelevant to mirroring, hence `null` rather than an exception.
     */
    fun getCapabilities(timeoutMs: Long = StreamingConstants.REPLY_TIMEOUT_MS): ReceiverCapabilities? {
        val n = nextSeqNum()
        val payload = jsonObj {
            put("type", StreamingMessageTypes.GET_CAPABILITIES)
            put("seqNum", n)
        }
        val reply = try {
            exchange(Namespaces.WEBRTC, payload, n, timeoutMs)
        } catch (_: IOException) {
            return null
        }
        if (reply["result"]?.asStringOrNull() == StreamingMessageTypes.RESULT_ERROR) return null
        return reply["capabilities"]?.asObjOrNull()?.let(ReceiverCapabilities::parse)
    }

    /** Detaches from the channel. Does not close the channel itself. */
    override fun close() {
        channel.removeListener(channelListener)
        pending.values.forEach { it.fail(null) }
        pending.clear()
    }

    /** Returns the next `seqNum`, wrapping to 1 rather than ever going negative. */
    private fun nextSeqNum(): Int {
        while (true) {
            val cur = seq.get()
            val next = if (cur == Int.MAX_VALUE) 1 else cur + 1
            if (seq.compareAndSet(cur, next)) return cur
        }
    }

    private fun exchange(namespace: String, payload: Json.Obj, seqNum: Int, timeoutMs: Long): Json.Obj {
        val slot = Slot()
        pending[seqNum] = slot
        try {
            // GMS's mirroring envelope has no requestId; its channel adapter stamps Cast v2
            // requestId = seqNum onto the payload (beho.m -> befr.m -> begv.b), so the wire
            // carries both. Stamping here keeps the OFFER body byte-identical to the reference
            // and puts the key at the layer that owns it. Safe for openscreen too:
            // SenderMessage::Parse reads only seqNum, type and the body key by name.
            payload.put("requestId", seqNum)
            channel.sendJson(namespace, destinationId, payload, sourceId)
            return slot.await(timeoutMs)
                ?: throw IOException("no reply within ${timeoutMs}ms for seqNum=$seqNum")
        } finally {
            pending.remove(seqNum)
        }
    }

    private fun handle(message: CastMessage) {
        if (message.namespace != Namespaces.WEBRTC && message.namespace != Namespaces.REMOTING) return
        val payload = message.payloadUtf8?.let { Json.parseOrNull(it) }?.asObjOrNull() ?: return
        // Message types are upper-cased before matching, as receiver_message.cc does.
        val type = payload["type"]?.asStringOrNull()?.uppercase()

        // RPC and INPUT carry no seqNum and no result.
        when (type) {
            StreamingMessageTypes.RPC -> {
                RpcMessage.parse(payload)?.let { r -> listener?.onRpc(r) }
                return
            }
            StreamingMessageTypes.INPUT -> {
                payload["input"]?.asStringOrNull()?.let { listener?.onInput(it) }
                return
            }
            StreamingMessageTypes.STATISTICS -> {
                // Parsed then dropped, exactly as GMS does.
                listener?.onStatistics(payload)
                return
            }
        }

        val seqNum = payload["seqNum"]?.asIntOrNull()
        if (seqNum != null && seqNum >= 0) {
            val slot = pending[seqNum]
            if (slot != null) { slot.complete(payload); return }
        }
        listener?.onUnhandled(payload)
    }

    /** Blocking single-slot future for one outstanding `seqNum`. */
    private class Slot {
        private val lock = ReentrantLock()
        private val changed: Condition = lock.newCondition()
        private var value: Json.Obj? = null
        private var failure: Throwable? = null
        private var dead = false

        fun complete(v: Json.Obj) = lock.withLock { value = v; changed.signalAll() }

        fun fail(cause: Throwable?) = lock.withLock { dead = true; failure = cause; changed.signalAll() }

        fun await(timeoutMs: Long): Json.Obj? = lock.withLock {
            var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (value == null && !dead) {
                if (remaining <= 0) return null
                remaining = changed.awaitNanos(remaining)
            }
            if (dead && value == null) throw IOException("channel closed while awaiting reply", failure)
            return value
        }
    }
}
