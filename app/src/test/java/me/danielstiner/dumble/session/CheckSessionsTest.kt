package me.danielstiner.dumble.session

import com.google.protobuf.ByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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
import me.danielstiner.dumble.mumble.voice.FakePlayoutHandle
import me.danielstiner.dumble.mumble.voice.FakeVoiceCall
import me.danielstiner.dumble.mumble.voice.latency.ArrivedPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class CheckSessionsTest {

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
        connect: suspend () -> Unit = {},
    ): Setup {
        val transports = CopyOnWriteArrayList<FakeControlTransport>()
        val expectedPins = CopyOnWriteArrayList<String?>()
        val call = FakeVoiceCall()
        val parts = SessionParts(
            pins,
            { pin -> expectedPins += pin; FakeControlTransport { _, _ -> connect() }.also { transports += it } },
            { crypt, listener -> MumbleUdpTransport(crypt, listener, clock) },
            { FakePlayoutHandle() }, { null }, call,
            CaptureLifecycle(startPump, clock, CaptureLifecycle.STUCK_PUMP_MILLIS, dispatcher, dispatcher),
            clock, ConnectionStateMachine.PING_INTERVAL_MS, { delay(it) }, NoNetworkWatch,
        )
        return Setup(parts, transports, expectedPins, call)
    }

    private fun Rig.checks(
        setup: Setup,
        appStatus: SessionStatus = SessionStatus.Idle,
    ) = CheckSessions(setup.parts, MutableStateFlow(appStatus), clock, dispatcher, dispatcher)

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
        checks: CheckSessions, pins: PinStore = InMemoryPinStore(),
        arrived: (ArrivedPacket) -> Unit = {},
    ) = checks.connectForCheck(endpoint, "user", pins, arrived)!!

    @Test fun aCheckIsRefusedUnlessTheAppIsIdleOrInError() = deterministic {
        val setup = setup()
        for (status in listOf(SessionStatus.Connecting, SessionStatus.AwaitingTrust("aa"))) {
            assertNull(checks(setup, status).connectForCheck(endpoint, "user", InMemoryPinStore()) {})
        }
        settle()
        assertTrue(setup.transports.isEmpty())
        assertTrue(setup.call.starts.isEmpty())

        val error = checks(setup, SessionStatus.Error(ErrorKind.TIMEOUT, "late"))
        val check = error.connectForCheck(endpoint, "user", InMemoryPinStore()) {}
        assertNotNull(check)
        settle()
        assertEquals(1, setup.call.starts.size)
        check!!.end()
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

    @Test fun aUsersConnectDuringACheckKeepsTheUsersCall() = deterministic {
        val setup = setup(pins = InMemoryPinStore())
        val app = own(AppStateImpl(setup.parts, dispatcher, dispatcher))
        val checks = CheckSessions(setup.parts, app.status, clock, dispatcher, dispatcher)
        val check = connectCheck(checks)
        settle()
        app.connect(endpoint, "user", null)
        settle()

        check.end()
        settle()

        assertTrue(setup.call.hasLiveCall)
        assertEquals(0, setup.call.ends)
    }
}
