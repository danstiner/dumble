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
private const val PROBES = ProbeExchange.PROBES
private const val SPURT_PACKETS = 33

/** When the last spurt's last packet goes out. */
private val LAST_SENT =
    2.seconds + 1500.milliseconds * (PROBES - 1) + 20.milliseconds * (SPURT_PACKETS - 1)

/** The latest the gate closes: 2 s after that packet was due. */
private val CAP = LAST_SENT + 2.seconds

/** Past the end of any run. */
private val RUN = CAP + 1.seconds

class ProbeExchangeTest {

    @Test fun packetsGoOutOnAbsoluteDeadlines() = runTest {
        var waits = 0
        val rig = Rig(this) { deadline ->
            delayUntil(deadline)
            if (++waits == 6 || waits == 50 + SPURT_PACKETS) delay(15.milliseconds)
        }
        val outcome = rig.start()
        advance(RUN)
        assertTrue(outcome.getCompleted().isSuccess)

        // Spurts start 1.5 s apart, and their frame numbers run on across the gaps.
        val warm = List(50) { n ->
            val at = 20.milliseconds * n + if (n == 5) 15.milliseconds else ZERO
            Sent(2L * n, "warm $n", n == 49, at)
        }
        val spurts = (0 until PROBES).flatMap { i ->
            List(SPURT_PACKETS) { m ->
                val late = if (i == 0 && m == SPURT_PACKETS - 1) 15.milliseconds else ZERO
                val at = 2.seconds + 1500.milliseconds * i + 20.milliseconds * m + late
                Sent(200L + 150 * i + 2 * m, "probe $m", m == SPURT_PACKETS - 1, at)
            }
        }
        val sent = rig.session.injects.map {
            Sent(it.frame, it.opus.decodeToString(), it.terminator, it.at - rig.origin)
        }
        assertEquals(warm + spurts, sent)
        assertEquals(
            listOf(
                FakeProbeCodec.Silence(1.seconds),
                FakeProbeCodec.Spurt(200.milliseconds, 200.milliseconds),
            ),
            rig.probe.encodes,
        )
    }

    @Test fun theGateOpensWithTheFirstSpurtAndClosesAfterTheLastReturn() = runTest {
        // The gate closes 1 s after the last probe packet's return, and 2 s after it was due at
        // the latest.
        val cases = listOf(
            30.milliseconds to LAST_SENT + 30.milliseconds + 1.seconds,
            1500.milliseconds to CAP,
        )
        for ((echo, closes) in cases) {
            val rig = Rig(this)
            rig.session.echo = echo
            val outcome = rig.start()
            advance(2500.milliseconds)
            val packet = CapturedPacket(250, byteArrayOf(1), rig.clock.markNow())
            rig.exchange.onCaptured(packet)
            advance(RUN)

            assertTrue("$echo", outcome.getCompleted().isSuccess)
            assertEquals("$echo", listOf(true to 2.seconds, false to closes), rig.gate())
            assertEquals(
                "$echo",
                List(50) { false } + List(PROBES * SPURT_PACKETS) { true },
                rig.session.injects.map { it.gateOpen },
            )
            assertEquals("$echo", listOf(listOf(packet)), rig.probe.searches)
        }
    }

    @Test fun eachProbeHasItsOwnOnsetTimeAndIsToldItsIndex() = runTest {
        val rig = Rig(this)
        val outcome = rig.start()
        advance(RUN)

        val probes = outcome.getCompleted().getOrThrow()
        val sent = probes.map { it.sent - rig.origin }
        assertEquals(List(PROBES) { 2200.milliseconds + 1500.milliseconds * it }, sent)
        assertEquals(sent, rig.onsets.map { it.second })
        val indexes = rig.onsets.map { it.first }
        assertEquals("told as t0 is marked, in order", List(PROBES) { it }, indexes)
        assertEquals(CODEC_DELAY, rig.exchange.codecDelay)
        assertEquals(
            listOf("warming up") + List(PROBES) { "sending probe ${it + 1} of $PROBES" } +
                "listening for the last probe",
            rig.progress,
        )
    }

    @Test fun aReturnIsMatchedToItsProbeByOnsetFrameFromOurOwnSession() = runTest {
        val rig = Rig(this)
        rig.session.echo = null
        val outcome = rig.start()
        fun arrive(session: Int, frame: Long, queued: Int) =
            ArrivedPacket(session, frame, rig.clock.markNow(), queued).also(rig.exchange::onArrived)

        // Probe 3's onset frame is 220 + 3 * 150.
        advance(6.seconds)
        arrive(OTHER, 670, 1)
        arrive(SESSION, 668, 2)
        arrive(SESSION, 672, 2)
        val ours = arrive(SESSION, 670, 3)
        arrive(SESSION, 670, 4)
        advance(LAST_SENT - 40.milliseconds - 6.seconds)
        arrive(OTHER, LAST_FRAME, 5)
        advance(100.milliseconds)
        arrive(SESSION, LAST_FRAME, 5)
        advance(2.seconds)

        val probes = outcome.getCompleted().getOrThrow()
        assertEquals(List(PROBES) { if (it == 3) ours else null }, probes.map { it.returned })
        assertEquals(
            false to LAST_SENT + 60.milliseconds + 1.seconds,
            rig.gate().last(),
        )
    }

    @Test fun onlyNoProbeReturningEndsTheExchange() = runTest {
        // The cap counts from when the last spurt's last packet was due, however late it went.
        var waits = 0
        val rig = Rig(this) { deadline ->
            delayUntil(deadline)
            if (++waits == 50 + PROBES * SPURT_PACKETS) delay(100.milliseconds)
        }
        rig.session.echo = null
        val outcome = rig.start()
        advance(CAP - 1.milliseconds)
        assertFalse(outcome.isCompleted)
        advance(1.milliseconds)

        assertEquals(
            "no probe came back from the server",
            outcome.getCompleted().exceptionOrNull()?.message,
        )
        assertEquals(false to CAP, rig.gate().last())

        // One onset back, and never the last spurt's last packet: the run still returns every probe
        // once the cap passes.
        val late = Rig(this)
        late.session.echo = null
        val heard = late.start()
        advance(2300.milliseconds)
        val ours = ArrivedPacket(SESSION, 220, late.clock.markNow(), 0)
            .also(late.exchange::onArrived)
        advance(CAP - 2300.milliseconds)
        val probes = heard.getCompleted().getOrThrow()
        assertEquals(List(PROBES) { if (it == 0) ours else null }, probes.map { it.returned })
        assertEquals(false to CAP, late.gate().last())
    }

    @Test fun captureIsCutIntoOneSlicePerProbeAtEachOnset() = runTest {
        val rig = Rig(this)
        rig.probe.located = Located(25.milliseconds, 0.9, 0.2)
        // A slice starts at its probe's t0 and ends where the next begins; the last has no end.
        // What was handed over between the gate opening and the first t0 is in none. The slices
        // between the second and the last are empty.
        val early = CapturedPacket(50, ByteArray(0), rig.origin + 2100.milliseconds)
        val first = listOf(100L to 2200.milliseconds, 102L to 3699.milliseconds)
        val second = listOf(300L to 3700.milliseconds, 302L to 4000.milliseconds)
        val last = listOf(900L to LAST_T0, 902L to LAST_T0 + 1300.milliseconds)
        val slices = listOf(first, second, last).map { slice ->
            slice.map { (frame, at) -> CapturedPacket(frame, ByteArray(0), rig.origin + at) }
        }
        for (packet in listOf(early) + slices.flatten()) rig.exchange.onCaptured(packet)
        val outcome = rig.start()
        advance(RUN)

        val probes = outcome.getCompleted().getOrThrow()
        val heard = probes.map { it.heard?.at?.minus(rig.origin) }
        assertEquals(slices, rig.probe.searches)
        assertEquals(
            listOf(3704.milliseconds, 4005.milliseconds) + List(PROBES - 3) { null } +
                (LAST_T0 + 1305.milliseconds),
            heard,
        )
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
     *  since the first probe was sent, and the codec answers [located]: t2 since then, and the
     *  two peaks. */
    private fun TestScope.heard(
        located: Located,
        packets: List<Pair<Long, Duration>>,
    ): Triple<Duration?, Double, Double>? {
        val rig = Rig(this)
        rig.probe.located = located
        for ((frame, at) in packets) {
            val packet = CapturedPacket(frame, ByteArray(0), rig.origin + FIRST_ONSET + at)
            rig.exchange.onCaptured(packet)
        }
        val outcome = rig.start()
        advance(RUN)
        return outcome.getCompleted().getOrThrow().first().heard?.let {
            Triple(it.at?.minus(rig.origin + FIRST_ONSET), it.peak, it.nextPeak)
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

        /** Each onset [ProbeExchange.run] reported: the probe's index, and its time since
         *  [origin]. */
        val onsets = mutableListOf<Pair<Int, Duration>>()
        val progress = mutableListOf<String>()

        /** Each gate change, at its time since [origin]. */
        fun gate() = session.gateChanges.map { (open, at) -> open to at - origin }

        fun start(): Deferred<Result<List<Probe>>> =
            scope.async {
                runCatching {
                    exchange.run(session, SESSION, progress::add) {
                        onsets += it to clock.markNow() - origin
                    }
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
        val FIRST_ONSET = 2200.milliseconds
        val LAST_T0 = FIRST_ONSET + 1500.milliseconds * (PROBES - 1)
        const val LAST_FRAME = 200L + 150 * (PROBES - 1) + 2 * (SPURT_PACKETS - 1)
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
