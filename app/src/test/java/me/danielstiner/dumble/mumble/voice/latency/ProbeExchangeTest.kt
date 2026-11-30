@file:OptIn(ExperimentalCoroutinesApi::class)

package me.danielstiner.dumble.mumble.voice.latency

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val CODEC_DELAY = 312.seconds / 48_000

class ProbeExchangeTest {

    @Test fun packetsGoOutOnAbsoluteDeadlines() = runTest {
        var waits = 0
        val rig = Rig(this) { deadline ->
            delayUntil(deadline)
            if (++waits == 6) delay(15.milliseconds)
        }
        val outcome = rig.start()
        advance(5.seconds)
        assertTrue(outcome.getCompleted().isSuccess)

        val warm = List(50) { n ->
            val at = 20.milliseconds * n + if (n == 5) 15.milliseconds else ZERO
            Sent(2L * n, "warm $n", n == 49, at)
        }
        val spurt = List(33) { m ->
            Sent(200L + 2 * m, "probe $m", m == 32, 2.seconds + 20.milliseconds * m)
        }
        val sent = rig.session.injects.map {
            Sent(it.frame, it.opus.decodeToString(), it.terminator, it.at - rig.origin)
        }
        assertEquals(warm + spurt, sent)
        assertEquals(
            listOf(
                FakeProbeCodec.Silence(1.seconds),
                FakeProbeCodec.Spurt(200.milliseconds, 200.milliseconds),
            ),
            rig.probe.encodes,
        )
    }

    @Test fun theGateOpensWithTheProbeSpurtAndClosesAfterItsReturn() = runTest {
        // The last probe packet goes at 2.64 s: its return plus 1 s, capped at 2 s after it was
        // due.
        val cases = listOf(
            30.milliseconds to 3670.milliseconds,
            1500.milliseconds to 4640.milliseconds,
        )
        for ((echo, closes) in cases) {
            val rig = Rig(this)
            rig.session.echo = echo
            val outcome = rig.start()
            advance(2500.milliseconds)
            val packet = CapturedPacket(250, byteArrayOf(1), rig.clock.markNow())
            rig.exchange.onCaptured(packet)
            advance(3.seconds)

            assertTrue("$echo", outcome.getCompleted().isSuccess)
            assertEquals("$echo", listOf(true to 2.seconds, false to closes), rig.gate())
            assertEquals(
                "$echo",
                List(50) { false } + List(33) { true },
                rig.session.injects.map { it.gateOpen },
            )
            assertEquals("$echo", listOf(listOf(packet)), rig.probe.searches)
        }
    }

    @Test fun theReturnIsTheOnsetPacketFromOurOwnSession() = runTest {
        val rig = Rig(this)
        rig.session.echo = null
        val outcome = rig.start()
        fun arrive(session: Int, frame: Long, queued: Int) =
            ArrivedPacket(session, frame, rig.clock.markNow(), queued).also(rig.exchange::onArrived)

        advance(2300.milliseconds)
        arrive(OTHER, 220, 1)
        arrive(SESSION, 218, 2)
        arrive(SESSION, 222, 2)
        val ours = arrive(SESSION, 220, 3)
        arrive(SESSION, 220, 4)
        advance(400.milliseconds)
        arrive(OTHER, 264, 5)
        advance(100.milliseconds)
        arrive(SESSION, 264, 6)
        advance(1.seconds)

        assertTrue(outcome.getCompleted().isSuccess)
        assertEquals(ours, rig.exchange.returned)
        assertEquals(rig.origin + 2200.milliseconds, rig.exchange.sent)
        assertEquals("told as t0 is marked", listOf(2200.milliseconds), rig.onsets)
        assertEquals(CODEC_DELAY, rig.exchange.codecDelay)
        assertEquals(false to 3800.milliseconds, rig.gate().last())
    }

    @Test fun aMissingReturnTimesOutUnlessTheOnsetCameBack() = runTest {
        // The cap counts from when the spurt's last packet was due, however late it went.
        var waits = 0
        val rig = Rig(this) { deadline ->
            delayUntil(deadline)
            if (++waits == 83) delay(100.milliseconds)
        }
        rig.session.echo = null
        val outcome = rig.start()
        advance(4640.milliseconds - 1.milliseconds)
        assertFalse(outcome.isCompleted)
        advance(1.milliseconds)

        assertEquals(
            "the probe did not come back from the server",
            outcome.getCompleted().exceptionOrNull()?.message,
        )
        assertEquals(rig.origin + 2200.milliseconds, rig.exchange.sent)
        assertNull(rig.exchange.returned)
        assertEquals(false to 4640.milliseconds, rig.gate().last())

        // The onset back but never the spurt's last packet: the run still succeeds once the cap
        // passes.
        val late = Rig(this)
        late.session.echo = null
        val heard = late.start()
        advance(2300.milliseconds)
        val ours = ArrivedPacket(SESSION, 220, late.clock.markNow(), 0)
            .also(late.exchange::onArrived)
        advance(2340.milliseconds)
        assertTrue(heard.getCompleted().isSuccess)
        assertEquals(ours, late.exchange.returned)
        assertEquals(false to 4640.milliseconds, late.gate().last())
    }

    @Test fun theOnsetIsItsPacketsTimePlusItsPlaceInThePacket() = runTest {
        // The onset's real time is fixed. Moving the packet grid 600 samples earlier puts it 600
        // samples into its packet, in the packet's second frame, and the packet leaves that much
        // earlier.
        for (phase in listOf(0, 600)) {
            val packets = (0..4).map { j ->
                100L + 2 * j to 100.milliseconds + (960L * (j + 1) - phase).seconds / 48_000
            }
            val heard = heard(Located((960L * 3 + phase).seconds / 48_000, 0.9, 0.2), packets)
            assertEquals("$phase", Triple(180.milliseconds, 0.9, 0.2), heard)
        }
    }

    @Test fun theOnsetsPacketIsChosenByFrameNumberAcrossAGap() = runTest {
        // Capture skipped frame 104. The onset is 7.5 frames in: its frame is 107, whole frames
        // only, so its packet is frame 106's, the third, and the fourth, where its offset would
        // count to, holds frame 108. 200 ms + 75 ms - 60 ms.
        val gapped = listOf(
            100L to 100.milliseconds,
            102L to 120.milliseconds,
            106L to 200.milliseconds,
            108L to 300.milliseconds,
        )
        val located = Located(3600.seconds / 48_000, 0.9, 0.2)
        assertEquals(215.milliseconds, heard(located, gapped)?.first)
    }

    @Test fun aMatchThatDoesNotCountHasNoTime() = runTest {
        val packets = listOf(100L to 100.milliseconds)
        assertEquals(Triple(null, 0.3, 0.29), heard(Located(offset = null, 0.3, 0.29), packets))
        assertNull("capture produced nothing", heard(Located(ZERO, 0.9, 0.2), emptyList()))
    }

    /** What an exchange hears when capture produced [packets], each a frame number and its time
     *  since the origin, and the codec answers [located]: t2 since the origin, and the two
     *  peaks. */
    private fun TestScope.heard(
        located: Located,
        packets: List<Pair<Long, Duration>>,
    ): Triple<Duration?, Double, Double>? {
        val rig = Rig(this)
        rig.probe.located = located
        for ((frame, at) in packets) {
            rig.exchange.onCaptured(CapturedPacket(frame, ByteArray(0), rig.origin + at))
        }
        val outcome = rig.start()
        advance(5.seconds)
        return outcome.getCompleted().getOrThrow()?.let {
            Triple(it.at?.minus(rig.origin), it.peak, it.nextPeak)
        }
    }

    @Test fun aPacketTheConnectionDoesNotTakeEndsTheExchange() = runTest {
        val rig = Rig(this)
        rig.session.takes = false
        val failure = rig.start().getCompleted().exceptionOrNull()
        assertTrue("$failure", failure is CheckFailure)
        assertEquals(
            "the probe could not be sent: the connection did not take it",
            failure?.message,
        )
        assertEquals(1, rig.session.injects.size)
    }

    @Test fun aProbeThatCannotBeEncodedSendsNothing() = runTest {
        val broken = listOf<FakeProbeCodec.() -> Unit>(
            { delay = null },
            { warmPackets = 0 },
            { spurtPackets = 10 },
        )
        for ((i, breakIt) in broken.withIndex()) {
            val rig = Rig(this)
            rig.probe.breakIt()
            val failure = rig.start().getCompleted().exceptionOrNull()
            assertTrue("row $i", failure is CheckFailure)
            assertEquals("row $i", "the probe could not be encoded", failure?.message)
            assertTrue("row $i", rig.session.injects.isEmpty())
        }
    }

    private fun TestScope.advance(by: Duration) {
        advanceTimeBy(by)
        runCurrent()
    }

    private class Rig(
        private val scope: TestScope,
        waitUntil: suspend (ComparableTimeMark) -> Unit = ::delayUntil,
    ) {
        val clock = scope.testScheduler.timeSource
        val origin = clock.markNow()
        val probe = FakeProbeCodec()
        val exchange = ProbeExchange(probe, waitUntil)
        val session = FakeLatencySession(scope).also { it.arrived = exchange::onArrived }

        /** When [ProbeExchange.run] said the onset went, since [origin]. */
        val onsets = mutableListOf<Duration>()

        /** Each gate change, at its time since [origin]. */
        fun gate() = session.gateChanges.map { (open, at) -> open to at - origin }

        fun start(): Deferred<Result<Heard?>> =
            scope.async {
                runCatching {
                    exchange.run(session, SESSION) { onsets += clock.markNow() - origin }
                }
            }
                .also { scope.runCurrent() }
    }

    private data class Sent(
        val frame: Long,
        val payload: String,
        val terminator: Boolean,
        val at: Duration,
    )

    private companion object {
        const val SESSION = FakeLatencySession.SESSION
        const val OTHER = 8
    }
}

/** A latency session: each injected packet comes back from the server after [echo]. */
class FakeLatencySession(private val scope: TestScope) : LatencySession {
    class Injected(
        val frame: Long,
        val opus: ByteArray,
        val terminator: Boolean,
        val at: ComparableTimeMark,
        val gateOpen: Boolean,
    )

    override val clock = scope.testScheduler.timeSource
    var echo: Duration? = 30.milliseconds

    /** What [inject] answers: false is a connection that could not send it. */
    var takes = true

    /** What the session reports arrivals to. */
    var arrived: (ArrivedPacket) -> Unit = {}
    val injects = mutableListOf<Injected>()
    val gateChanges = mutableListOf<Pair<Boolean, ComparableTimeMark>>()
    private var gateOpen = false

    override fun inject(frameNumber: Long, opusData: ByteArray, terminator: Boolean): Boolean {
        injects += Injected(frameNumber, opusData, terminator, clock.markNow(), gateOpen)
        if (!takes) return false
        echo?.let { after ->
            scope.backgroundScope.launch {
                delay(after)
                arrived(ArrivedPacket(SESSION, frameNumber, clock.markNow(), 0))
            }
        }
        return true
    }

    override fun setGateOpen(open: Boolean) {
        gateOpen = open
        gateChanges += open to clock.markNow()
    }

    companion object {
        /** The session id the fake server gives a check. */
        const val SESSION = 7
    }
}

/** Packets named for what they carry, and one canned search result. */
class FakeProbeCodec : ProbeCodec {
    sealed interface Encode
    data class Silence(val length: Duration) : Encode
    data class Spurt(val lead: Duration, val tail: Duration) : Encode

    var delay: Duration? = CODEC_DELAY
    var warmPackets = 50
    var spurtPackets = 33
    var located = Located(1.seconds, 0.9, 0.2)
    val encodes = mutableListOf<Encode>()
    val searches = mutableListOf<List<CapturedPacket>>()

    override fun probeSpurt(lead: Duration, tail: Duration): List<ByteArray> {
        encodes += Spurt(lead, tail)
        return List(spurtPackets) { "probe $it".encodeToByteArray() }
    }

    override fun silence(length: Duration): List<ByteArray> {
        encodes += Silence(length)
        return List(warmPackets) { "warm $it".encodeToByteArray() }
    }

    override fun codecDelay() = delay

    override fun locate(packets: List<CapturedPacket>): Located {
        searches += packets
        return located
    }
}
