package me.danielstiner.dumble.session

import com.google.protobuf.ByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import me.danielstiner.dumble.hangGuard
import me.danielstiner.dumble.mumble.connection.FakeControlTransport
import me.danielstiner.dumble.mumble.net.InMemoryPinStore
import me.danielstiner.dumble.mumble.net.MumbleEndpoint
import me.danielstiner.dumble.mumble.net.MumbleUdpTransport
import me.danielstiner.dumble.mumble.net.NoNetworkWatch
import me.danielstiner.dumble.mumble.net.PinMismatchException
import me.danielstiner.dumble.mumble.net.PinStore
import me.danielstiner.dumble.mumble.proto.MumbleProtos
import me.danielstiner.dumble.mumble.proto.MumbleUdpProtos
import me.danielstiner.dumble.mumble.protocol.ConnectionStateMachine
import me.danielstiner.dumble.mumble.protocol.TcpFrame
import me.danielstiner.dumble.mumble.protocol.TcpMessageType
import me.danielstiner.dumble.mumble.voice.FakeCaptureHandle
import me.danielstiner.dumble.mumble.voice.FakePlayoutHandle
import me.danielstiner.dumble.mumble.voice.FakeVoiceCall
import me.danielstiner.dumble.mumble.voice.TransmitMode
import me.danielstiner.dumble.mumble.voice.VoiceSender
import me.danielstiner.dumble.mumble.voice.latency.ArrivedPacket
import me.danielstiner.dumble.mumble.voice.latency.CapturedPacket
import me.danielstiner.dumble.mumble.voice.latency.CheckEffects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class LatencySessionsTest {

    @get:Rule val timeout = hangGuard()

    private val endpoint = MumbleEndpoint.parse("localhost")

    private val untouchedPins = object : PinStore {
        override suspend fun get(key: String): String? = error("the app's pins were read")
        override suspend fun put(key: String, fingerprint: String) = error("the app's pins were written")
        override suspend fun remove(key: String) = error("the app's pins were changed")
    }

    private class Setup(
        val parts: SessionParts,
        val transports: CopyOnWriteArrayList<FakeControlTransport>,
        val expectedPins: CopyOnWriteArrayList<String?>,
        val call: FakeVoiceCall,
    )

    private fun Rig.setup(
        pins: PinStore = untouchedPins,
        newCapture: () -> VoiceSender.CaptureHandle? = { null },
        connect: suspend () -> Unit = {},
    ): Setup {
        val transports = CopyOnWriteArrayList<FakeControlTransport>()
        val expectedPins = CopyOnWriteArrayList<String?>()
        val call = FakeVoiceCall()
        val parts = SessionParts(
            pins,
            { pin -> expectedPins += pin; FakeControlTransport { _, _ -> connect() }.also { transports += it } },
            { crypt, listener -> MumbleUdpTransport(crypt, listener, clock) },
            { FakePlayoutHandle() }, newCapture, call,
            CaptureLifecycle(startPump, clock, CaptureLifecycle.STUCK_PUMP_MILLIS, dispatcher, dispatcher),
            clock, ConnectionStateMachine.PING_INTERVAL_MS, { delay(it) }, NoNetworkWatch,
        )
        return Setup(parts, transports, expectedPins, call)
    }

    private class FakeEffects : CheckEffects {
        var restores = 0
        override val names = listOf("fake")
        override fun allOff() = restores == 0
        override fun restore() = true.also { restores++ }
    }

    private fun Rig.checks(
        setup: Setup,
        appStatus: StateFlow<SessionStatus> = MutableStateFlow(SessionStatus.Idle),
        effects: () -> CheckEffects = { FakeEffects() },
    ) = LatencySessions(setup.parts, appStatus, effects, clock, dispatcher, dispatcher)

    /** Feeds the nth transport its ServerSync once its handshake has started, then settles. */
    private fun Rig.handshake(setup: Setup, index: Int = 0): FakeControlTransport =
        startedTransportAt(setup.transports, index).also {
            it.listener!!.onFrame(serverSync())
            settle()
        }

    private fun serverSync() = TcpFrame(
        TcpMessageType.ServerSync.id, MumbleProtos.ServerSync.newBuilder().setSession(1).build().toByteArray(),
    )

    private fun voice(frameNumber: Long) = TcpFrame(
        TcpMessageType.UDPTunnel.id,
        byteArrayOf(0) + MumbleUdpProtos.Audio.newBuilder().setSenderSession(9).setFrameNumber(frameNumber)
            .setOpusData(ByteString.copyFrom(byteArrayOf(1))).build().toByteArray(),
    )

    private fun Rig.connectCheck(
        checks: LatencySessions, pins: PinStore = InMemoryPinStore(),
        captured: (CapturedPacket) -> Unit = {}, arrived: (ArrivedPacket) -> Unit = {},
    ) = checks.connect(endpoint, "user", pins, captured, arrived)!!

    @Test fun aCheckIsRefusedUnlessTheAppIsIdleOrInError() = deterministic {
        val setup = setup()
        for (status in listOf(SessionStatus.Connecting, SessionStatus.AwaitingTrust("aa"))) {
            val refused = checks(setup, MutableStateFlow(status))
            assertNull(refused.connect(endpoint, "user", InMemoryPinStore(), {}) {})
        }
        settle()
        assertTrue(setup.transports.isEmpty())
        assertTrue(setup.call.starts.isEmpty())

        val error = checks(
            setup, MutableStateFlow(SessionStatus.Error(ErrorKind.TIMEOUT, "late")),
        )
        val check = error.connect(endpoint, "user", InMemoryPinStore(), {}) {}
        assertNotNull(check)
        settle()
        assertEquals(1, setup.call.starts.size)
        check!!.end()
    }

    @Test fun aNewChecksStatusIsConnecting() = deterministic {
        val check = connectCheck(checks(setup()))

        assertEquals(SessionStatus.Connecting, check.state.status.value)
        check.end()
    }

    @Test fun aSecondCheckEndsTheFirst() = deterministic {
        val setup = setup()
        val checks = checks(setup)
        val first = connectCheck(checks)
        handshake(setup)
        assertTrue(first.state.status.value is SessionStatus.Connected)

        val second = connectCheck(checks)
        settle()

        assertEquals(SessionStatus.Idle, first.state.status.value)
        assertTrue(setup.transports[0].closed)
        handshake(setup, 1)
        assertTrue(second.state.status.value is SessionStatus.Connected)
        second.end()
    }

    @Test fun aCheckPublishesToItsOwnStateAndUsesItsOwnPins() = deterministic {
        val setup = setup()
        val pins = InMemoryPinStore().also { it.put(endpoint.address, "aa") }
        val check = connectCheck(checks(setup), pins)
        handshake(setup)

        assertTrue(check.state.status.value is SessionStatus.Connected)
        assertEquals(listOf<String?>("aa"), setup.expectedPins)
        check.end()
    }

    @Test fun aMismatchedCertificateShowsOnTheChecksStateAndSurvivesEnd() = deterministic {
        val setup = setup { throw PinMismatchException(stored = "aa", presented = "bb") }
        val pins = InMemoryPinStore().also { it.put(endpoint.address, "aa") }
        val check = connectCheck(checks(setup), pins)
        settle()
        assertEquals(SessionStatus.PinMismatch("aa", "bb"), check.state.status.value)

        check.end()
        settle()

        assertEquals(SessionStatus.PinMismatch("aa", "bb"), check.state.status.value)
        assertEquals(1, setup.call.ends)
    }

    @Test fun anArrivingPacketIsReportedToTheCheck() = deterministic {
        val setup = setup()
        val arrived = CopyOnWriteArrayList<ArrivedPacket>()
        val check = connectCheck(checks(setup), arrived = { arrived += it })
        handshake(setup).listener!!.onFrame(voice(frameNumber = 7))
        settle()

        assertEquals(listOf(7L), arrived.map { it.frameNumber })
        check.end()
    }

    @Test fun endingACheckEndsItsCallAndClosesItsTransport() = deterministic {
        val setup = setup()
        val check = connectCheck(checks(setup))
        handshake(setup)

        check.end()
        settle()
        check.end()
        settle()

        assertEquals(1, setup.call.ends)
        assertTrue(setup.transports[0].closed)
        assertFalse(setup.call.hasLiveCall)
    }

    @Test fun aUsersConnectEndsTheCheckAndKeepsTheUsersCall() = deterministic {
        val handles = CopyOnWriteArrayList<FakeCaptureHandle>()
        val setup = setup(
            pins = InMemoryPinStore(),
            newCapture = { FakeCaptureHandle(blocking = false).also { handles += it } },
        )
        val app = own(AppStateImpl(setup.parts, dispatcher, dispatcher))
        val check = connectCheck(checks(setup, app.status))
        handshake(setup)
        check.requestCapture()
        settle()
        assertTrue(check.captureOpen.value)

        app.connect(endpoint, "user", null)
        settle()

        assertEquals(SessionStatus.Idle, check.state.status.value)
        assertTrue(setup.transports[0].closed)
        assertFalse(check.captureOpen.value)
        assertTrue(setup.call.hasLiveCall)
        assertEquals(0, setup.call.ends)
        assertEquals(1, setup.call.routeResets)

        check.requestCapture()
        settle()
        assertEquals(1, handles.size)
    }

    @Test fun aChecksRouteRequestReachesTheCallOnlyUntilItsEnd() = deterministic {
        val setup = setup()
        val check = connectCheck(checks(setup))
        check.requestAudioRoute("3")
        assertEquals(listOf("3"), setup.call.routeRequests)
        check.end()
        setup.call.start(9, endpoint, onHeld = {}, onRoutes = {})
        check.requestAudioRoute("3")
        assertEquals(listOf("3"), setup.call.routeRequests)
    }

    @Test fun aFinishedChecksWatchStops() = deterministic {
        val appStatus = MutableStateFlow<SessionStatus>(SessionStatus.Idle)
        val check = connectCheck(checks(setup(), appStatus))
        settle()
        assertEquals(1, appStatus.subscriptionCount.value)

        check.end()
        settle()

        assertEquals(0, appStatus.subscriptionCount.value)
    }

    @Test fun effectsAreOffWhileCaptureIsOpen() = deterministic {
        val effects = FakeEffects()
        val setup = setup(newCapture = { FakeCaptureHandle(blocking = false) })
        val check = connectCheck(checks(setup, effects = { effects }))
        handshake(setup)
        assertNull(check.effects)

        check.requestCapture()
        settle()

        assertSame(effects, check.effects)
        assertEquals(0, effects.restores)
        check.end()
    }

    /** A check with its microphone open, then [close]d: the effects must be restored once. */
    private fun Rig.assertRestoredOnce(
        how: String, close: (HostedLatencySession, FakeCaptureHandle) -> Unit,
    ) {
        val effects = FakeEffects()
        val handle = FakeCaptureHandle(blocking = false)
        val setup = setup(newCapture = { handle })
        val check = connectCheck(checks(setup, effects = { effects }))
        handshake(setup)
        check.requestCapture()
        settle()
        close(check, handle)
        settle()
        assertEquals(how, 1, effects.restores)
        assertSame(effects, check.effects)
        check.end()
    }

    @Test fun effectsAreRestoredOnEveryClose() = deterministic {
        assertRestoredOnce("the check ends") { check, _ -> check.end() }
        assertRestoredOnce("the pump exits") { _, handle ->
            handle.script(FakeCaptureHandle.Step.Unavailable)
        }

        val effects = FakeEffects()
        val setup = setup(
            pins = InMemoryPinStore(), newCapture = { FakeCaptureHandle(blocking = false) },
        )
        val app = own(AppStateImpl(setup.parts, dispatcher, dispatcher))
        // Status stays idle so the preemption, not the status watch, closes the check's microphone.
        val check = connectCheck(checks(setup, effects = { effects }))
        handshake(setup)
        check.requestCapture()
        settle()
        app.connect(endpoint, "user", null)
        handshake(setup, 1)
        app.requestCapture()
        scope.runCurrent()   // the check's stream is stopped; its pump has not exited yet
        assertEquals("the app takes the microphone", 1, effects.restores)
        settle()
        assertEquals("the check's pump exits", 1, effects.restores)

        val blocked = FakeEffects()
        lateinit var late: HostedLatencySession
        val lateSetup = setup(newCapture = { late.end(); FakeCaptureHandle(blocking = false) })
        late = connectCheck(checks(lateSetup, effects = { blocked }))
        handshake(lateSetup)
        late.requestCapture()
        settle()
        assertEquals("the session ends during the open", 1, blocked.restores)
    }

    @Test fun aThrowRestoringEffectsStillEndsTheCheckAndClosesTheMicrophone() = deterministic {
        val effects = object : CheckEffects {
            override val names = listOf("fake")
            override fun allOff() = true
            override fun restore(): Boolean = error("refused")
        }
        val handle = FakeCaptureHandle(blocking = false)
        val setup = setup(newCapture = { handle })
        val check = connectCheck(checks(setup, effects = { effects }))
        handshake(setup)
        check.requestCapture()
        settle()

        check.end()
        settle()

        assertTrue(handle.stopped)
        assertTrue(handle.destroyed)
        assertEquals(SessionStatus.Idle, check.state.status.value)
    }

    @Test fun aThrowTurningEffectsOffLeavesCaptureOpen() = deterministic {
        val setup = setup(newCapture = { FakeCaptureHandle(blocking = false) })
        val check = connectCheck(checks(setup, effects = { error("no effects") }))
        handshake(setup)

        check.requestCapture()
        settle()

        assertTrue(check.captureOpen.value)
        assertNull(check.effects)
        check.end()
    }

    private fun voiceSentBy(transport: FakeControlTransport) =
        transport.sentRaw.filter { it.first == TcpMessageType.UDPTunnel }.map {
            MumbleUdpProtos.Audio.parser().parseFrom(it.second, 1, it.second.size - 1)
        }

    @Test fun capturedPacketsReachOnlyTheCheckStampedOnItsClock() = deterministic {
        val handle = FakeCaptureHandle(blocking = false)
        val setup = setup(newCapture = { handle })
        val captured = CopyOnWriteArrayList<CapturedPacket>()
        val check = connectCheck(checks(setup), captured = { captured += it })
        val transport = handshake(setup)
        assertFalse(check.captureOpen.value)

        check.requestCapture()
        settle()
        assertTrue(check.captureOpen.value)
        handle.script(
            FakeCaptureHandle.Step.Frame(byteArrayOf(1, 2, 3), frameNumber = 7, terminator = false),
        )
        settle()

        assertEquals(listOf(7L), captured.map { it.frameNumber })
        assertEquals(listOf<Byte>(1, 2, 3), captured.single().opusData.toList())
        assertEquals(Duration.ZERO, clock.markNow() - captured.single().at)
        assertTrue(voiceSentBy(transport).isEmpty())
        check.end()
    }

    @Test fun theCheckAloneDrivesThePushToTalkGate() = deterministic {
        val handle = FakeCaptureHandle(blocking = false)
        val setup = setup(newCapture = { handle })
        val check = connectCheck(checks(setup))
        handshake(setup)

        check.requestCapture()
        settle()
        assertEquals(TransmitMode.PushToTalk, handle.transmitMode)
        assertFalse(handle.gateOpen)

        check.setGateOpen(true)
        assertTrue(handle.gateOpen)
        check.setGateOpen(false)
        assertFalse(handle.gateOpen)
        check.end()
    }

    @Test fun anInjectedPacketGoesToTheLoopbackTarget() = deterministic {
        val setup = setup()
        val check = connectCheck(checks(setup))
        val transport = handshake(setup)

        assertTrue(check.inject(5, byteArrayOf(9), terminator = true))

        val audio = voiceSentBy(transport).single()
        assertEquals(VoiceSender.SERVER_LOOPBACK_TARGET, audio.target)
        assertEquals(5L, audio.frameNumber)
        assertTrue(audio.isTerminator)
        assertEquals(listOf<Byte>(9), audio.opusData.toByteArray().toList())
        check.end()
    }

    @Test fun injectIsRefusedOnAReplacementConnection() = deterministic {
        val setup = setup()
        val check = connectCheck(checks(setup))
        handshake(setup)
        assertTrue(check.inject(1, byteArrayOf(1), terminator = false))

        setup.transports[0].listener!!.onClosed(IOException("reset"))
        settle()
        val replacement = handshake(setup, 1)

        assertFalse(check.inject(2, byteArrayOf(1), terminator = false))
        assertTrue(voiceSentBy(replacement).isEmpty())
        check.end()
    }

    @Test fun aUsersMicrophoneClosesTheChecksForGood() = deterministic {
        val handles = CopyOnWriteArrayList<FakeCaptureHandle>()
        val setup = setup(
            pins = InMemoryPinStore(),
            newCapture = { FakeCaptureHandle(blocking = false).also { handles += it } },
        )
        val app = own(AppStateImpl(setup.parts, dispatcher, dispatcher))
        // Status stays idle so the preemption, not the status watch, closes the check's microphone.
        val check = connectCheck(checks(setup))
        handshake(setup)
        check.requestCapture()
        settle()
        assertTrue(check.captureOpen.value)

        app.connect(endpoint, "user", null)
        handshake(setup, 1)
        app.requestCapture()
        scope.runCurrent()   // the check's stream is stopped; its pump has not exited yet

        assertFalse(check.captureOpen.value)
        settle()
        assertEquals(2, handles.size)   // the app's open
        assertTrue(handles[0].destroyed)

        check.setGateOpen(true)
        check.requestCapture()
        settle()

        assertEquals(2, handles.size)   // the check did not reopen
        assertFalse(handles[1].stopped)
        assertFalse(check.captureOpen.value)
        assertEquals(SessionStatus.Idle, check.state.status.value)
        check.end()
    }

    @Test fun thePumpsOwnExitEndsTheCheck() = deterministic {
        val handle = FakeCaptureHandle(blocking = false)
        val setup = setup(newCapture = { handle })
        val check = connectCheck(checks(setup))
        handshake(setup)
        check.requestCapture()
        settle()
        assertTrue(check.captureOpen.value)

        handle.script(FakeCaptureHandle.Step.Unavailable)
        settle()

        assertFalse(check.captureOpen.value)
        assertEquals(SessionStatus.Idle, check.state.status.value)
        assertEquals(1, setup.call.ends)
        check.end()
    }
}
