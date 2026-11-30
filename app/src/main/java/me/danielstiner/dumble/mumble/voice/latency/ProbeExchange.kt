package me.danielstiner.dumble.mumble.voice.latency

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import me.danielstiner.dumble.mumble.voice.TRANSMIT_PACKET_INTERVAL
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.roundToLong
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Ends a check with [message] as its reason. Not a CancellationException: a watcher that throws
 *  it must cancel the check's steps rather than end its own coroutine quietly. */
internal class CheckFailure(override val message: String) : Exception(message)

/** The probe as capture heard it. [at] is t2, null when the match does not count as found. */
data class Heard(val at: ComparableTimeMark?, val peak: Double, val nextPeak: Double)

/**
 * The probe's trip on a check's session: a warm spurt and then the probe spurt go to the server's
 * loopback, the return plays through the speaker, and what capture hears is searched for it.
 *
 * - t0: the packet carrying the probe's onset goes to the connection.
 * - t1: it comes back under our own session, by frame number; t1 − t0 is the network round trip.
 * - t2: the onset is through capture: the time its packet was handed over plus its place in
 *   that packet, so t2 does not move with where the packet boundaries fall; t2 − t1 is the
 *   phone loop.
 *
 * Capture's gate opens with the probe spurt and closes 1 s after the spurt's last packet returns,
 * 2 s after that packet was due at the latest.
 *
 * Made before the session, whose connect call takes [onCaptured] and [onArrived] as the check's
 * callbacks.
 */
internal class ProbeExchange(
    private val probe: ProbeCodec,
    private val waitUntil: suspend (ComparableTimeMark) -> Unit = ::delayUntil,
) {
    /** t0; null until the onset packet goes to the connection. */
    var sent: ComparableTimeMark? = null
        private set

    /** t1's packet: our own session's first return of the onset frame, with what playout held
     *  then. */
    val returned: ArrivedPacket? get() = onsetReturn.value

    var codecDelay: Duration = ZERO
        private set

    // Filled by the session's two callbacks, on the capture pump's and the transport's threads.
    private val captured = ConcurrentLinkedQueue<CapturedPacket>()
    private val onsetReturn = MutableStateFlow<ArrivedPacket?>(null)
    private val lastReturn = MutableStateFlow<ComparableTimeMark?>(null)

    // Ours and the spurt's last frame, known only once connected and encoded: no packet of ours
    // can arrive before both are set.
    @Volatile private var session = -1
    @Volatile private var lastFrame = -1L

    fun onCaptured(packet: CapturedPacket) {
        captured += packet
    }

    fun onArrived(packet: ArrivedPacket) {
        if (packet.session != session) return
        if (packet.frameNumber == ONSET_FRAME) onsetReturn.compareAndSet(null, packet)
        if (packet.frameNumber == lastFrame) lastReturn.compareAndSet(null, packet.at)
    }

    /**
     * Sends both spurts on [check], whose capture is open, listens, and returns the probe as
     * capture heard it, null when capture produced nothing; [session] is ours on the server and
     * [atOnset] runs as t0 is marked. Call it off the main thread: it paces sends on deadlines and
     * decodes capture in [ProbeCodec.locate].
     */
    suspend fun run(
        check: LatencySession,
        session: Int,
        progress: (String) -> Unit = {},
        atOnset: () -> Unit = {},
    ): Heard? {
        val warm = probe.silence(1.seconds)
        val spurt = probe.probeSpurt(PROBE_LEAD, PROBE_TAIL)
        val measured = probe.codecDelay()
        if (warm.isEmpty() || spurt.size <= ONSET_PACKET || measured == null) {
            throw CheckFailure("the probe could not be encoded")
        }
        codecDelay = measured
        val last = SPURT_START + TRANSMIT_PACKET_INTERVAL * spurt.lastIndex
        lastFrame = frameAt(last)
        this.session = session

        progress("sending the probe")
        val epoch = check.clock.markNow()
        suspend fun send(packets: List<ByteArray>, start: Duration, before: (Int) -> Unit = {}) {
            for ((i, packet) in packets.withIndex()) {
                val at = start + TRANSMIT_PACKET_INTERVAL * i
                waitUntil(epoch + at)
                before(i)
                if (!check.inject(frameAt(at), packet, terminator = i == packets.lastIndex)) {
                    throw CheckFailure(
                        "the probe could not be sent: the connection did not take it",
                    )
                }
            }
        }
        send(warm, ZERO)
        send(spurt, SPURT_START) { m ->
            if (m == 0) check.setGateOpen(true)
            if (m == ONSET_PACKET) {
                sent = check.clock.markNow()
                atOnset()
            }
        }

        progress("listening for the probe")
        val cap = epoch + last + RETURN_TIMEOUT
        val back = withTimeoutOrNull(-cap.elapsedNow()) { lastReturn.filterNotNull().first() }
        if (back != null) waitUntil(minOf(back + LISTEN_AFTER_RETURN, cap))
        check.setGateOpen(false)
        if (returned == null) throw CheckFailure("the probe did not come back from the server")
        val packets = captured.toList()
        if (packets.isEmpty()) return null
        val located = probe.locate(packets)
        return Heard(located.offset?.let { onsetAt(packets, it) }, located.peak, located.nextPeak)
    }

    /** The onset's packet's time plus the onset's place in that packet: when the packet would
     *  have been handed over had the onset been its first sample. Capture can skip frames, so
     *  the packet is found by frame number and not by counting. */
    private fun onsetAt(packets: List<CapturedPacket>, offset: Duration): ComparableTimeMark {
        val first = packets.first().frameNumber
        val onsetFrame = first + (offset / FRAME).toLong()
        val carrier = packets.last { it.frameNumber <= onsetFrame }
        return carrier.at + offset - FRAME * (carrier.frameNumber - first).toInt()
    }

    private companion object {
        /** The unit Mumble's `frame_number` counts in. */
        val FRAME = 10.milliseconds

        /** The packet carrying the probe's onset, which marks t0. */
        const val ONSET_PACKET = 10
        val PROBE_LEAD = TRANSMIT_PACKET_INTERVAL * ONSET_PACKET
        val PROBE_TAIL = 200.milliseconds
        val SPURT_START = 2.seconds
        val RETURN_TIMEOUT = 2.seconds
        val LISTEN_AFTER_RETURN = 1.seconds

        val ONSET_FRAME = frameAt(SPURT_START + TRANSMIT_PACKET_INTERVAL * ONSET_PACKET)

        // A wall clock, as the desktop client's: the gap between the spurts advances it, so the
        // playout's jitter estimator rebases on the probe spurt rather than reading it as a second
        // late.
        fun frameAt(at: Duration): Long = (at / FRAME).roundToLong()
    }
}

/** The check's pacing: [delay] until [deadline], read fresh, so a late send never delays the
 *  next. */
internal suspend fun delayUntil(deadline: ComparableTimeMark) = delay(-deadline.elapsedNow())
