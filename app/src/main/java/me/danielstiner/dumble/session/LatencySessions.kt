package me.danielstiner.dumble.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.danielstiner.dumble.mumble.net.MumbleEndpoint
import me.danielstiner.dumble.mumble.net.PinStore
import me.danielstiner.dumble.mumble.voice.TransmitMode
import me.danielstiner.dumble.mumble.voice.latency.ArrivedPacket
import me.danielstiner.dumble.mumble.voice.latency.LatencySession
import me.danielstiner.dumble.mumble.voice.latency.RecordingPlayout
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

internal interface LatencyHost {
    /** Null, with nothing built, unless the app is idle or showing an error. Ends an earlier
     *  check's session first. */
    fun connect(
        endpoint: MumbleEndpoint, username: String, pins: PinStore,
        arrived: (ArrivedPacket) -> Unit,
    ): HostedLatencySession?
}

internal interface HostedLatencySession : LatencySession {
    /** The check's own; nothing else observes it. */
    val state: SessionState
    fun requestAudioRoute(routeId: String)
    /** Ends and closes the session; a second call does nothing. */
    fun end()
}

/**
 * Opens latency checks as [Session]s of their own, from the app's [SessionParts]: each check has
 * its own state, pins and arrival hook, so it never touches the app's. Only the last check stays
 * open.
 */
internal class LatencySessions(
    private val parts: SessionParts,
    private val appStatus: StateFlow<SessionStatus>,
    private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    context: CoroutineContext = Dispatchers.Default,
    blocking: CoroutineDispatcher = Dispatchers.IO,
) : LatencyHost {
    private val scope = CoroutineScope(context + SupervisorJob())
    private val blockingScope = CoroutineScope(SupervisorJob() + blocking)

    /** Above the app state's id range, so a log line shows whose session it is. */
    private var lastId = ID_BASE
    private var last: Hosted? = null

    @Synchronized
    override fun connect(
        endpoint: MumbleEndpoint, username: String, pins: PinStore,
        arrived: (ArrivedPacket) -> Unit,
    ): HostedLatencySession? {
        val status = appStatus.value
        if (status != SessionStatus.Idle && status !is SessionStatus.Error) return null
        last?.end()
        val publisher = Publisher(SessionState(), Any())
        val session = Session(
            ++lastId, publisher, endpoint, username, null,
            parts.copy(
                pinStore = pins,
                newPlayout = { parts.newPlayout()?.let { RecordingPlayout(it, clock, arrived) } },
            ),
            MutableStateFlow(0), parentScope = scope, blockingScope = blockingScope,
            transmitMode = { TransmitMode.PushToTalk },
        )
        synchronized(publisher.lock) { session.startCall() }
        session.start()
        return Hosted(session, publisher).also { last = it }
    }

    private inner class Hosted(
        private val session: Session,
        private val publisher: Publisher,
    ) : HostedLatencySession {
        override val clock get() = this@LatencySessions.clock
        override val state get() = publisher.state

        override fun requestAudioRoute(routeId: String) = parts.call.requestRoute(routeId)

        override fun end() {
            val ended = synchronized(publisher.lock) {
                publisher.close()
                session.end(superseded = false).also { if (it) state.reset(SessionStatus.Idle) }
            }
            if (ended) session.close()
        }
    }

    private companion object {
        const val ID_BASE = 1_000_000
    }
}
