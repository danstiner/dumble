@file:OptIn(ExperimentalCoroutinesApi::class)

package me.danielstiner.dumble.ui.latency

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.danielstiner.dumble.mumble.channeltree.ChannelTree
import me.danielstiner.dumble.mumble.channeltree.User
import me.danielstiner.dumble.mumble.net.MumbleEndpoint
import me.danielstiner.dumble.mumble.net.PinStore
import me.danielstiner.dumble.mumble.net.VoicePath
import me.danielstiner.dumble.mumble.voice.AudioRoute
import me.danielstiner.dumble.mumble.voice.AudioRoutes
import me.danielstiner.dumble.mumble.voice.CaptureStats
import me.danielstiner.dumble.mumble.voice.PlayoutStats
import me.danielstiner.dumble.mumble.voice.latency.ArrivedPacket
import me.danielstiner.dumble.mumble.voice.latency.CallVolume
import me.danielstiner.dumble.mumble.voice.latency.CapturedPacket
import me.danielstiner.dumble.mumble.voice.latency.CheckEffects
import me.danielstiner.dumble.mumble.voice.latency.CheckOutcome
import me.danielstiner.dumble.mumble.voice.latency.FakeLatencySession
import me.danielstiner.dumble.mumble.voice.latency.FakeProbeCodec
import me.danielstiner.dumble.mumble.voice.latency.LatencySession
import me.danielstiner.dumble.mumble.voice.latency.ProbeExchange
import me.danielstiner.dumble.session.ErrorKind
import me.danielstiner.dumble.session.HostedLatencySession
import me.danielstiner.dumble.session.LatencyHost
import me.danielstiner.dumble.session.SessionState
import me.danielstiner.dumble.session.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val PROBES = ProbeExchange.PROBES

/** Long enough for every probe to be sent and heard back. */
private val RUN = ProbeExchange.start(PROBES - 1) + 5.seconds

class LatencyCheckTest {

    /** The app has a session: nothing was built, so nothing to end. */
    @Test fun aCheckRefusesWhileDumbleIsConnected() = runTest {
        val rig = Rig(this)
        rig.host.grants = false
        assertEquals(CheckOutcome.Refused(CONNECTED), rig.start().getCompleted())
        assertEquals(0, rig.hosted.ends)
    }

    @Test fun aConnectThatDoesNotComeUpFailsWithItsReason() = runTest {
        val answers = mapOf(
            SessionStatus.Error(ErrorKind.CONNECT_FAILED, "refused") to
                "could not connect: CONNECT_FAILED (refused)",
            SessionStatus.PinMismatch(FINGERPRINT, "ff") to
                "the server's certificate ff is not the one given",
            // A session that ends while connecting resets its state to idle.
            SessionStatus.Idle to ENDED,
        )
        for ((answer, reason) in answers) {
            val rig = Rig(this)
            rig.host.onConnect = { rig.state.status.value = answer }
            val outcome = rig.start()
            assertEquals(CheckOutcome.Failed(reason), outcome.getCompleted())
            val (endpoint, pins) = rig.host.connects.single()
            assertEquals(ENDPOINT, endpoint)
            assertEquals(FINGERPRINT, pins.get(ENDPOINT.address))
            assertEquals(emptyList<String>(), rig.hosted.routeRequests)
        }

        val rig = Rig(this)
        rig.host.onConnect = {}
        val outcome = rig.start()
        advance(5.seconds)
        rig.state.status.value = SessionStatus.Handshaking
        advance(5.seconds - 1.milliseconds)
        assertFalse(outcome.isCompleted)
        advance(1.milliseconds)
        assertEquals(CheckOutcome.Failed("could not connect within 10s"), outcome.getCompleted())
    }

    @Test fun aCheckRefusesWhenMutedOrSuppressed() = runTest {
        val selves = listOf(
            SELF.copy(mute = true), SELF.copy(suppress = true), SELF.copy(selfMute = true),
        )
        for (self in selves) {
            val rig = Rig(this)
            rig.state.channelTree.value = ChannelTree(users = mapOf(SESSION to self))
            assertEquals("$self", CheckOutcome.Refused(MUTED), rig.start().getCompleted())
            assertEquals("$self", 0, rig.hosted.captureRequests)
        }
    }

    @Test fun theCheckTakesTheSpeakerRoute() = runTest {
        val rig = Rig(this)
        rig.state.audioRoutes.value = AudioRoutes(listOf(EARPIECE, SPEAKER), current = EARPIECE)
        val outcome = rig.start()
        assertEquals(listOf(SPEAKER.id), rig.hosted.routeRequests)
        assertEquals(0, rig.hosted.captureRequests)
        rig.state.audioRoutes.value = AudioRoutes(listOf(EARPIECE, SPEAKER), current = SPEAKER)
        runCurrent()
        assertEquals(1, rig.hosted.captureRequests)
        // Cleared routes are a session ending, which the status watcher reports; the route
        // watcher must not trip.
        rig.state.audioRoutes.value = AudioRoutes()
        advance(1.seconds)
        assertFalse(outcome.isCompleted)
        advance(RUN)
        val measured = outcome.getCompleted() as CheckOutcome.Measured
        assertEquals(
            "read once the speaker was taken", CallVolume(2, 15), measured.measurements.callVolume,
        )
    }

    @Test fun captureHasFiveSecondsToOpenAndTheOtherStepsTwo() = runTest {
        val rig = Rig(this)
        rig.hosted.captureOpen.value = false
        val outcome = rig.start()
        advance(5.seconds - 1.milliseconds)
        rig.hosted.captureOpen.value = true
        advance(RUN)
        assertTrue(outcome.getCompleted() is CheckOutcome.Measured)

        val slow = mapOf<String, Pair<Duration, Rig.() -> Unit>>(
            UNOPENED to (5.seconds to { hosted.captureOpen.value = false }),
            "no built-in speaker" to (2.seconds to {
                state.audioRoutes.value = AudioRoutes(listOf(EARPIECE), EARPIECE)
            }),
        )
        for ((reason, case) in slow) {
            val (timeout, setup) = case
            val late = Rig(this).apply(setup)
            val failed = late.start()
            advance(timeout - 1.milliseconds)
            assertFalse(reason, failed.isCompleted)
            advance(1.milliseconds)
            assertEquals(CheckOutcome.Failed(reason), failed.getCompleted())
        }
    }

    @Test fun aMeasuredCheckCarriesTheProbesAndWhatTheSessionReportsAtTheEnd() = runTest {
        val rig = Rig(this)
        val stats = CaptureStats(50, 0, 400, 900, 0, 0, 0, 96, 0, 12.0)
        val playout = PlayoutStats(
            20.0, 1, 2, 3, 4, 5, 6, 700, 300, 8, 9, mapOf(SESSION to 960), mapOf(SESSION to 1920),
        )
        rig.state.roundTripTime.value = 40.milliseconds
        val outcome = rig.start()

        // Between the first probe's onset at 2.2 s and the second's at 3.7 s.
        advance(3.seconds)
        rig.state.voicePath.value = VoicePath.State(onUdp = true, roundTrip = 35.milliseconds)
        // One packet inside the second probe's slice: after its t0 at 3.7 s, before the third's.
        advance(1.seconds)
        rig.host.captured(CapturedPacket(370, byteArrayOf(1), rig.clock.markNow()))
        advance(7.seconds)
        rig.state.roundTripTime.value = 50.milliseconds
        rig.state.captureStats.value = stats
        rig.state.playoutStats.value = playout
        advance(RUN)

        val measured = (outcome.getCompleted() as CheckOutcome.Measured).measurements
        assertEquals(PROBES, measured.probes.size)
        assertTrue(measured.probes.all { it.returned != null })
        val udp = VoicePath.State(onUdp = true, roundTrip = 35.milliseconds)
        assertEquals(listOf(VoicePath.State()) + List(PROBES - 1) { udp }, measured.voicePaths)
        assertEquals(312.seconds / 48_000, measured.codecDelay)
        assertEquals(listOf("echo canceller"), measured.effects)
        assertTrue(measured.effectsAllOff)
        assertEquals(SPEAKER, measured.route)
        assertEquals(50.milliseconds, measured.roundTripTime)
        assertEquals(stats, measured.captureStats)
        assertEquals(playout, measured.playoutStats)
        assertEquals(
            listOf(false, true) + List(PROBES - 2) { false },
            measured.probes.map { it.heard != null },
        )
    }

    @Test fun aChangeUnderARunningCheckEndsIt() = runTest {
        val cases = listOf<Pair<String, Rig.() -> Unit>>(
            "another call took the microphone" to { state.callHeld.value = true },
            "the audio route left the speaker (did a headset connect?)" to {
                state.audioRoutes.value = AudioRoutes(listOf(EARPIECE, SPEAKER), current = EARPIECE)
            },
            "the connection to the server ended" to {
                state.status.value = SessionStatus.Reconnecting(clock.markNow(), SESSION)
            },
            "the connection to the server ended" to {
                state.status.value = SessionStatus.Connected(clock.markNow(), OTHER)
            },
            // A session that ends, or that a user's starting ends, resets its state to idle.
            "the connection to the server ended" to { state.status.value = SessionStatus.Idle },
            "capture closed during the check" to { hosted.captureOpen.value = false },
        )
        for ((reason, change) in cases) {
            val rig = Rig(this)
            val outcome = rig.start()
            advance(2500.milliseconds)
            rig.change()
            runCurrent()

            assertEquals(reason, CheckOutcome.Failed(reason), outcome.getCompleted())
            assertEquals(reason, 50 + 26, rig.hosted.session.injects.size)
        }
    }

    @Test fun everyEndingEndsTheSession() = runTest {
        class Ending(
            val ending: String,
            val setup: Rig.() -> Unit,
            val atOneSecond: Rig.(Deferred<CheckOutcome>) -> Unit = {},
            val hop: Boolean = false,
        )
        val rejected = SessionStatus.Error(ErrorKind.SERVER_FULL, null)
        val endings = listOf(
            Ending("measured", {}),
            Ending("could not connect: SERVER_FULL", {
                host.onConnect = { state.status.value = rejected }
            }),
            Ending("could not connect within 10s", { host.onConnect = {} }),
            Ending("our user did not appear on the server", {
                state.channelTree.value = ChannelTree()
            }),
            Ending("refused: $MUTED", {
                state.channelTree.value =
                    ChannelTree(users = mapOf(SESSION to SELF.copy(mute = true)))
            }),
            Ending("no built-in speaker", {
                state.audioRoutes.value = AudioRoutes(listOf(EARPIECE), EARPIECE)
            }),
            Ending("the speaker route was not taken", {
                state.audioRoutes.value = AudioRoutes(listOf(EARPIECE, SPEAKER), EARPIECE)
            }),
            Ending(UNOPENED, { hosted.captureOpen.value = false }),
            Ending("another call took the microphone", {}, { state.callHeld.value = true }),
            Ending("the check failed unexpectedly: java.lang.IllegalStateException: no volume", {
                volume = { error("no volume") }
            }),
            Ending("cancelled", {}, { it.cancel() }),
            // The hop between two dispatchers is what is under test: the cancel comes in the
            // connect, and the session it built must still be ended.
            Ending("cancelled", { host.onConnect = { running.cancel() } }, hop = true),
        )
        for ((i, ending) in endings.withIndex()) {
            val rig = Rig(this).apply(ending.setup)
            val outcome = rig.start(
                if (ending.hop) StandardTestDispatcher(testScheduler) else EmptyCoroutineContext,
            )
            advance(1.seconds)
            ending.atOneSecond(rig, outcome)
            advance(RUN)

            val actual = if (outcome.isCancelled) {
                "cancelled"
            } else {
                when (val o = outcome.getCompleted()) {
                    is CheckOutcome.Measured -> "measured"
                    is CheckOutcome.Failed -> o.reason
                    is CheckOutcome.Refused -> "refused: ${o.reason}"
                }
            }
            assertEquals("row $i", ending.ending, actual)
            // A cancelled check returns nothing: an outcome here would mean the catch turned the
            // cancel into a Failed.
            assertEquals("row $i", outcome.isCancelled, rig.returned == null)
            assertEquals("row $i", 1, rig.hosted.ends)
        }
    }

    /** The connect reads the app's status and starts the check's call with no lock shared with
     *  a connect from the UI, so it runs on the main thread as that does; the steps after it do
     *  not. */
    @Test fun onlyTheConnectRunsOnMain() = runTest {
        val onMain = ThreadLocal.withInitial { false }
        val rig = Rig(this, onMain)
        val outcome = rig.start(main = onMain.asContextElement(true))
        advance(RUN)

        assertTrue(outcome.getCompleted() is CheckOutcome.Measured)
        assertEquals(listOf(true), rig.host.connectsOnMain)
        assertEquals(emptyList<String>(), rig.hosted.calls.filter { it.second }.map { it.first })
        val names = rig.hosted.calls.map { it.first }
        assertTrue(names.containsAll(listOf("inject", "gate", "route", "capture", "end")))
    }

    private fun TestScope.advance(by: Duration) {
        advanceTimeBy(by)
        runCurrent()
    }

    private class Rig(
        private val scope: TestScope,
        onMain: ThreadLocal<Boolean> = ThreadLocal.withInitial { false },
    ) {
        val clock = scope.testScheduler.timeSource
        val state = SessionState().apply {
            status.value = SessionStatus.Connecting
            channelTree.value = ChannelTree(users = mapOf(SESSION to SELF))
            audioRoutes.value = AudioRoutes(listOf(EARPIECE, SPEAKER), current = SPEAKER)
        }
        val hosted = FakeHosted(scope, state, onMain)
        val host = FakeHost(hosted, onMain) {
            state.status.value = SessionStatus.Connected(clock.markNow(), SESSION)
        }
        val probe = FakeProbeCodec()

        /** The fake volume is the current route's id, so a test can tell on which route it was
         *  read. */
        var volume: () -> CallVolume? =
            { CallVolume(state.audioRoutes.value.current?.id?.toInt() ?: 0, 15) }

        /** What run returned; null while it runs and when it was cancelled. */
        var returned: CheckOutcome? = null
            private set

        /** The check's coroutine, set before it first runs so a fake can cancel it. */
        lateinit var running: Deferred<CheckOutcome>
            private set

        fun start(main: CoroutineContext = EmptyCoroutineContext): Deferred<CheckOutcome> =
            scope.async {
                LatencyCheck(host, probe, { volume() }, main)
                    .run(ENDPOINT, FINGERPRINT).also { returned = it }
            }.also { running = it; scope.runCurrent() }
    }

    private companion object {
        const val SESSION = FakeLatencySession.SESSION
        const val OTHER = 8
        val ENDPOINT = MumbleEndpoint.parse("murmur.test")
        val FINGERPRINT = "ab".repeat(32)
        val EARPIECE = AudioRoute("1", AudioRoute.Type.EARPIECE)
        val SPEAKER = AudioRoute("2", AudioRoute.Type.SPEAKER)
        const val ENDED = "the connection ended before it was up"
        const val CONNECTED = "Dumble has a connection open; disconnect first"
        const val UNOPENED =
            "capture did not open within 5s: is the microphone permission granted, " +
                "or is another app using the microphone?"
        const val MUTED =
            "muted or suppressed on the server: Murmur drops loopback audio from such a user"
        val SELF = User(
            SESSION, "dumble-latency", 0, mute = false, deaf = false, selfMute = false,
            selfDeaf = false, suppress = false,
        )
    }
}

/** The app's side of a check: hands out [hosted] unless [grants] is off, after [onConnect]. */
private class FakeHost(
    private val hosted: FakeHosted,
    private val onMain: ThreadLocal<Boolean>,
    var onConnect: () -> Unit,
) : LatencyHost {
    var grants = true
    val connects = mutableListOf<Pair<MumbleEndpoint, PinStore>>()
    val connectsOnMain = mutableListOf<Boolean>()

    /** What the check connected to hear capture's packets. */
    var captured: (CapturedPacket) -> Unit = {}
        private set

    override fun connect(
        endpoint: MumbleEndpoint, username: String, pins: PinStore,
        captured: (CapturedPacket) -> Unit, arrived: (ArrivedPacket) -> Unit,
    ): HostedLatencySession? {
        connectsOnMain += onMain.get()
        if (!grants) return null
        connects += endpoint to pins
        this.captured = captured
        hosted.session.arrived = arrived
        onConnect()
        return hosted
    }
}

/** A check's session: a real state for the test to drive, and [FakeLatencySession]'s clock and
 *  injects. [calls] names each call and whether it ran on the main thread. */
private class FakeHosted(
    scope: TestScope,
    override val state: SessionState,
    private val onMain: ThreadLocal<Boolean>,
    val session: FakeLatencySession = FakeLatencySession(scope),
) : HostedLatencySession, LatencySession by session {
    override val captureOpen = MutableStateFlow(true)
    // allOff is false once end() has restored the effects, as with the real ones.
    override val effects = object : CheckEffects {
        override val names = listOf("echo canceller")
        override fun allOff() = ends == 0
        override fun restore() = true
    }
    val calls = mutableListOf<Pair<String, Boolean>>()
    val routeRequests = mutableListOf<String>()
    var captureRequests = 0
    var ends = 0

    override fun inject(frameNumber: Long, opusData: ByteArray, terminator: Boolean): Boolean {
        calls += "inject" to onMain.get()
        return session.inject(frameNumber, opusData, terminator)
    }

    override fun setGateOpen(open: Boolean) {
        calls += "gate" to onMain.get()
        session.setGateOpen(open)
    }

    override fun requestCapture() {
        calls += "capture" to onMain.get()
        captureRequests++
    }

    override fun requestAudioRoute(routeId: String) {
        calls += "route" to onMain.get()
        routeRequests += routeId
    }

    override fun end() {
        calls += "end" to onMain.get()
        ends++
        state.reset(SessionStatus.Idle)
    }
}
