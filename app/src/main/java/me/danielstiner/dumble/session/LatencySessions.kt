package me.danielstiner.dumble.session

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.danielstiner.dumble.mumble.connection.Connection
import me.danielstiner.dumble.mumble.net.MumbleEndpoint
import me.danielstiner.dumble.mumble.net.PinStore
import me.danielstiner.dumble.mumble.proto.MumbleUdpProtos
import me.danielstiner.dumble.mumble.voice.TransmitMode
import me.danielstiner.dumble.mumble.voice.VoiceSender
import me.danielstiner.dumble.mumble.voice.latency.ArrivedPacket
import me.danielstiner.dumble.mumble.voice.latency.CapturedPacket
import me.danielstiner.dumble.mumble.voice.latency.CheckEffects
import me.danielstiner.dumble.mumble.voice.latency.LatencySession
import me.danielstiner.dumble.mumble.voice.latency.RecordingPlayout
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

internal interface LatencyHost {
    /** Null, with nothing built, unless the app is idle or showing an error. Ends an earlier
     *  check's session first. A user's session starting ends the new check, which can happen
     *  before this returns. Call it on the main thread, as a user's connect is, so the two
     *  cannot interleave. The connect after a trust prompt runs elsewhere, and a check is refused
     *  during the prompt. */
    fun connect(
        endpoint: MumbleEndpoint, username: String, pins: PinStore,
        captured: (CapturedPacket) -> Unit, arrived: (ArrivedPacket) -> Unit,
    ): HostedLatencySession?
}

internal interface HostedLatencySession : LatencySession {
    /** The check's own; nothing else observes it. */
    val state: SessionState
    /** True from the microphone's open until its first close, which ends the check. */
    val captureOpen: StateFlow<Boolean>
    /** Set once, when the microphone opens; null before that and when turning the effects off
     *  threw. Kept after the close, which restores them. */
    val effects: CheckEffects?
    fun requestCapture()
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
    private val captureEffects: () -> CheckEffects,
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
        captured: (CapturedPacket) -> Unit, arrived: (ArrivedPacket) -> Unit,
    ): HostedLatencySession? {
        val status = appStatus.value
        if (!isIdleOrError(status)) return null
        last?.end()
        val state = SessionState().also { it.status.value = SessionStatus.Connecting }
        val publisher = Publisher(state, Any())
        val captureOpen = MutableStateFlow(false)
        val effects = MutableStateFlow<CheckEffects?>(null)
        lateinit var hosted: Hosted
        val session = Session(
            ++lastId, publisher, endpoint, username, null,
            parts.copy(
                pinStore = pins,
                newPlayout = { parts.newPlayout()?.let { RecordingPlayout(it, clock, arrived) } },
                newCapture = {
                    parts.newCapture()?.let {
                        Watched(it, captureOpen, effects, captureEffects) { hosted.end() }
                    }
                },
            ),
            MutableStateFlow(0), parentScope = scope, blockingScope = blockingScope,
            transmitMode = { TransmitMode.PushToTalk }, captureWire = captureWire(captured),
        )
        synchronized(publisher.lock) { session.startCall() }
        session.start()
        hosted = Hosted(session, publisher, captureOpen, effects)
        last = hosted
        return hosted
    }

    private inner class Hosted(
        private val session: Session,
        private val publisher: Publisher,
        override val captureOpen: StateFlow<Boolean>,
        private val heldEffects: StateFlow<CheckEffects?>,
    ) : HostedLatencySession {
        /** The connection the first inject went to; a reconnect makes a new one. */
        private var injectsTo: Connection? = null

        /** Set by the first [end], under the publisher's lock. */
        private var over = false

        /** Ends the check when the app's status leaves idle or error. Lazy so it cannot end the
         *  check before this field is set; [end] cancels it. */
        private val watch = scope.launch(start = CoroutineStart.LAZY) {
            appStatus.first { !isIdleOrError(it) }
            end()
        }

        init { watch.start() }

        override val clock get() = this@LatencySessions.clock
        override val state get() = publisher.state
        override val effects get() = heldEffects.value

        override fun requestCapture() = parts.captures.acquire(session.capture)

        override fun setGateOpen(open: Boolean) = parts.captures.press(session.capture, open)

        @Synchronized
        override fun inject(frameNumber: Long, opusData: ByteArray, terminator: Boolean): Boolean {
            val connection = session.connection ?: return false
            if (injectsTo == null) injectsTo = connection
            if (injectsTo !== connection) return false
            val target = VoiceSender.SERVER_LOOPBACK_TARGET
            val packet = VoiceSender.voicePacket(target, frameNumber, terminator, opusData)
            return connection.sendVoice(packet)
        }

        override fun requestAudioRoute(routeId: String) = synchronized(publisher.lock) {
            // After the end the request would move a user's call.
            if (!over) parts.call.requestRoute(routeId)
        }

        override fun end() {
            watch.cancel()
            val ended = synchronized(publisher.lock) {
                publisher.close()
                val ended = session.end(superseded = false)
                if (ended) state.reset(SessionStatus.Idle)
                if (!over) {
                    over = true
                    // A user's call that superseded this check's keeps the speaker the check took.
                    parts.call.resetRoute()
                }
                ended
            }
            if (ended) session.close()
        }
    }

    /** The pump's wire on a check's session: the packet goes to the check and nowhere else. A
     *  throw from the check must not end the pump, so it is logged once and the packet still
     *  counts as delivered. */
    private fun captureWire(captured: (CapturedPacket) -> Unit): (ByteArray) -> Boolean {
        var failed = false
        return { packet ->
            val at = clock.markNow()
            try {
                val audio = MumbleUdpProtos.Audio.parser().parseFrom(packet, 1, packet.size - 1)
                captured(CapturedPacket(audio.frameNumber, audio.opusData.toByteArray(), at))
            } catch (t: Throwable) {
                // Once: packets come fifty a second.
                if (!failed) Log.e(TAG, "capture record failed", t)
                failed = true
            }
            true
        }
    }

    /**
     * Open from construction until the first close, which the lifecycle makes on every path and
     * which ends the check: a session that is no longer live cannot reopen the microphone, so a
     * late press cannot take it back from a user who preempted it. The effects go off once the
     * stream is open and come back on that first close, not on the pump's later exit: a stream
     * the user opens while the check's effect handles are still held would come up with the
     * effects off. The restore and [closed] both run before the handle's own close, so a handle
     * whose close throws has still ended the check.
     */
    private class Watched(
        private val handle: VoiceSender.CaptureHandle,
        private val open: MutableStateFlow<Boolean>,
        private val effects: MutableStateFlow<CheckEffects?>,
        captureEffects: () -> CheckEffects,
        private val closed: () -> Unit,
    ) : VoiceSender.CaptureHandle by handle {
        /** The lifecycle may stop a handle and later destroy it; both run on its one consumer. */
        private var done = false

        init {
            effects.value = try {
                captureEffects()
            } catch (t: Throwable) {
                Log.e(TAG, "capture effects failed to turn off", t)
                null
            }
            open.value = true
        }

        override fun stop() { close(); handle.stop() }

        override fun destroy() { close(); handle.destroy() }

        private fun close() {
            if (done) return
            done = true
            open.value = false
            try {
                if (effects.value?.restore() == false) {
                    Log.w(TAG, "a capture effect may be left off")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "capture effects failed to restore", t)
            }
            closed()
        }
    }

    private fun isIdleOrError(status: SessionStatus) =
        status == SessionStatus.Idle || status is SessionStatus.Error

    private companion object {
        const val TAG = "LatencySessions"

        const val ID_BASE = 1_000_000
    }
}
