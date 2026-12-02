package me.danielstiner.dumble.mumble.voice.latency

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import me.danielstiner.dumble.mumble.voice.TRANSMIT_PACKET_INTERVAL
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReferenceArray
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

/** One probe's marks. [returned] is null when its onset packet never came back; [heard] is null
 *  when capture produced nothing in its slice. */
data class Probe(val sent: ComparableTimeMark, val returned: ArrivedPacket?, val heard: Heard?)

/**
 * The probe's trip on a check's session: a warm spurt and then [PROBES] probe spurts go to the
 * server's loopback, the return plays through the speaker, and what capture hears after each
 * is searched for the probe.
 *
 * - t0: the packet carrying the probe's onset goes to the connection.
 * - t1: it comes back under our own session, by frame number; t1 − t0 is the network round trip.
 * - t2: the onset is through capture: the time its packet was handed over plus its place in
 *   that packet, so t2 does not move with where the packet boundaries fall; t2 − t1 is the
 *   phone loop.
 *
 * Capture's gate opens with the first probe spurt and closes 1 s after the last spurt's last
 * packet returns, 2 s after that packet was due at the latest. Capture is cut into one slice per
 * probe, from its t0 to the next probe's and for the last to the gate's close. A probe heard
 * more than [PROBE_EVERY] less the chirp's 250 ms after its t0 has its chirp cut off at the
 * slice's end and may go undetected. Past [PROBE_EVERY] it falls in the next probe's slice:
 * beside that probe's own chirp the search rejects both, and alone it is taken for that probe.
 *
 * Made before the session, whose connect call takes [onCaptured] and [onArrived] as the check's
 * callbacks.
 */
internal class ProbeExchange(
    private val probe: ProbeCodec,
    private val waitUntil: suspend (ComparableTimeMark) -> Unit = ::delayUntil,
) {
    var codecDelay: Duration = ZERO
        private set

    // Filled by the session's two callbacks, on the capture pump's and the transport's threads.
    private val captured = ConcurrentLinkedQueue<CapturedPacket>()
    private val onsetReturns = AtomicReferenceArray<ArrivedPacket>(PROBES)
    private val lastReturn = MutableStateFlow<ComparableTimeMark?>(null)

    // Ours and the last spurt's last frame, known only once connected and encoded: no packet of
    // ours can arrive before both are set.
    @Volatile private var session = -1
    @Volatile private var lastFrame = -1L

    fun onCaptured(packet: CapturedPacket) {
        captured += packet
    }

    /** Keeps our own session's first return of each probe's onset frame, with what playout held
     *  then, and when the last spurt's last frame first returned. */
    fun onArrived(packet: ArrivedPacket) {
        if (packet.session != session) return
        val i = ONSET_FRAMES.indexOf(packet.frameNumber)
        if (i >= 0) onsetReturns.compareAndSet(i, null, packet)
        if (packet.frameNumber == lastFrame) lastReturn.compareAndSet(null, packet.at)
    }

    /**
     * Sends the warm spurt and then the probe spurts on [check], whose capture is open, listens,
     * and returns each probe as sent, returned and heard; [session] is ours on the server and
     * [atOnset] runs with the probe's index as its t0 is marked. Call it off the main thread: it
     * paces sends on deadlines and decodes capture in [ProbeCodec.locate].
     */
    suspend fun run(
        check: LatencySession,
        session: Int,
        progress: (String) -> Unit = {},
        atOnset: (Int) -> Unit = {},
    ): List<Probe> {
        val warm = probe.silence(1.seconds)
        val spurt = probe.probeSpurt(PROBE_LEAD, PROBE_TAIL)
        val measured = probe.codecDelay()
        if (warm.isEmpty() || spurt.size <= ONSET_PACKET || measured == null) {
            throw CheckFailure("the probe could not be encoded")
        }
        codecDelay = measured
        val last = start(PROBES - 1) + TRANSMIT_PACKET_INTERVAL * spurt.lastIndex
        lastFrame = frameAt(last)
        this.session = session

        val epoch = check.clock.markNow()
        suspend fun send(packets: List<ByteArray>, from: Duration, before: (Int) -> Unit = {}) {
            for ((i, packet) in packets.withIndex()) {
                val at = from + TRANSMIT_PACKET_INTERVAL * i
                waitUntil(epoch + at)
                before(i)
                if (!check.inject(frameAt(at), packet, terminator = i == packets.lastIndex)) {
                    throw CheckFailure(
                        "the probe could not be sent: the connection did not take it",
                    )
                }
            }
        }
        progress("warming up")
        send(warm, ZERO)
        val sent = ArrayList<ComparableTimeMark>(PROBES)
        for (n in 0 until PROBES) {
            send(spurt, start(n)) { m ->
                if (m == 0) progress("sending probe ${n + 1} of $PROBES")
                if (n == 0 && m == 0) check.setGateOpen(true)
                if (m == ONSET_PACKET) {
                    sent += check.clock.markNow()
                    atOnset(n)
                }
            }
        }

        progress("listening for the last probe")
        val cap = epoch + last + RETURN_TIMEOUT
        val back = withTimeoutOrNull(-cap.elapsedNow()) { lastReturn.filterNotNull().first() }
        if (back != null) waitUntil(minOf(back + LISTEN_AFTER_RETURN, cap))
        check.setGateOpen(false)
        val returns = List(PROBES) { onsetReturns[it] }
        if (returns.all { it == null }) {
            throw CheckFailure("no probe came back from the server")
        }
        val packets = captured.toList()
        return List(PROBES) { n ->
            val slice = packets.filter {
                it.at >= sent[n] && (n == PROBES - 1 || it.at < sent[n + 1])
            }
            val heard = if (slice.isEmpty()) {
                null
            } else {
                val located = probe.locate(slice)
                Heard(located.offset?.let { onsetAt(slice, it) }, located.peak, located.nextPeak)
            }
            Probe(sent[n], returns[n], heard)
        }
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

    internal companion object {
        /** The unit Mumble's `frame_number` counts in. */
        val FRAME = 10.milliseconds

        /** The packet carrying the probe's onset, which marks t0. */
        const val ONSET_PACKET = 10
        val PROBE_LEAD = TRANSMIT_PACKET_INTERVAL * ONSET_PACKET
        val PROBE_TAIL = 200.milliseconds
        val SPURT_START = 2.seconds
        val RETURN_TIMEOUT = 2.seconds
        val LISTEN_AFTER_RETURN = 1.seconds

        const val PROBES = 20
        val PROBE_EVERY = 1.5.seconds

        /** Probe spurt [n]'s start since the run's epoch. */
        fun start(n: Int) = SPURT_START + PROBE_EVERY * n

        val ONSET_FRAMES = List(PROBES) { frameAt(start(it) + PROBE_LEAD) }

        // A wall clock, as the desktop client's: the gaps advance it, so the playout's jitter
        // estimator rebases on each probe spurt.
        fun frameAt(at: Duration): Long = (at / FRAME).roundToLong()
    }
}

/** The check's pacing: [delay] until [deadline], read fresh, so a late send never delays the
 *  next. */
internal suspend fun delayUntil(deadline: ComparableTimeMark) = delay(-deadline.elapsedNow())
