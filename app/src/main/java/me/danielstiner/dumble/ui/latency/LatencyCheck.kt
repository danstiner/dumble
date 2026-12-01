package me.danielstiner.dumble.ui.latency

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.danielstiner.dumble.mumble.net.InMemoryPinStore
import me.danielstiner.dumble.mumble.net.MumbleEndpoint
import me.danielstiner.dumble.mumble.net.VoicePath
import me.danielstiner.dumble.mumble.voice.AudioRoute
import me.danielstiner.dumble.mumble.voice.latency.CallVolume
import me.danielstiner.dumble.mumble.voice.latency.CheckFailure
import me.danielstiner.dumble.mumble.voice.latency.CheckOutcome
import me.danielstiner.dumble.mumble.voice.latency.Measurements
import me.danielstiner.dumble.mumble.voice.latency.ProbeCodec
import me.danielstiner.dumble.mumble.voice.latency.ProbeExchange
import me.danielstiner.dumble.session.HostedLatencySession
import me.danielstiner.dumble.session.LatencyHost
import me.danielstiner.dumble.session.SessionStatus
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The on-device latency check, through a server: connects a session of its own, takes the
 * speaker, opens capture and runs a [ProbeExchange] on it. The check ends if its session, the
 * route or capture changes under it.
 */
internal class LatencyCheck(
    private val host: LatencyHost,
    private val probe: ProbeCodec,
    /** The voice-call stream's volume now; null when it cannot be read. */
    private val callVolume: () -> CallVolume?,
    /** Where a connect from the UI runs. */
    private val main: CoroutineContext,
) {
    /**
     * Runs on the caller's context, which must not be the main thread ([ProbeExchange.run]);
     * only the connect goes to [main]. [progress] names each step for the page. The server must
     * present the certificate with [fingerprint]: the lowercase hex SHA-256 of its leaf in DER,
     * compared exactly, so not as `openssl x509 -fingerprint -sha256` prints it, uppercase with
     * colons.
     */
    suspend fun run(
        endpoint: MumbleEndpoint, fingerprint: String, progress: (String) -> Unit = {},
    ): CheckOutcome {
        val exchange = ProbeExchange(probe)
        // The session's pin store for this one check, holding the one certificate it was given.
        // Trust is then decided as for any connect, and the user's pins never learn this server.
        val pins = InMemoryPinStore().apply { put(endpoint.address, fingerprint) }
        // Assigned inside the block: a cancel during the hop back discards withContext's result,
        // and the session must still be ended.
        var held: HostedLatencySession? = null
        return try {
            // On the main thread, where a connect from the UI starts: connect reads the app's
            // status and starts the check's call with no lock shared with it.
            withContext(main) {
                held = host.connect(
                    endpoint, USERNAME, pins, exchange::onCaptured, exchange::onArrived,
                )
            }
            val check = held
                ?: return CheckOutcome.Refused("Dumble has a connection open; disconnect first")
            progress("connecting to ${endpoint.label}")
            val answer = withTimeoutOrNull(CONNECT_TIMEOUT) {
                check.state.status.first {
                    it !is SessionStatus.Connecting && it !is SessionStatus.Handshaking
                }
            }
            val connected = when (answer) {
                is SessionStatus.Connected -> answer
                null -> throw CheckFailure("could not connect within $CONNECT_TIMEOUT")
                is SessionStatus.Error -> throw CheckFailure(
                    "could not connect: ${answer.kind}" + answer.detail?.let { " ($it)" }.orEmpty(),
                )
                is SessionStatus.PinMismatch -> throw CheckFailure(
                    "the server's certificate ${answer.presented} is not the one given",
                )
                else -> throw CheckFailure("the connection ended before it was up")
            }
            val session = connected.sessionId
            whileConnected(check, connected) {
                val self = within("our user did not appear on the server") {
                    check.state.channelTree.mapNotNull { it.users[session] }.first()
                }
                if (self.mute || self.suppress || self.selfMute) {
                    return@whileConnected CheckOutcome.Refused(
                        "muted or suppressed on the server: " +
                            "Murmur drops loopback audio from such a user",
                    )
                }

                progress("taking the speaker")
                val speaker = within("no built-in speaker") {
                    check.state.audioRoutes.mapNotNull { routes ->
                        routes.available.firstOrNull { it.type == AudioRoute.Type.SPEAKER }
                    }.first()
                }
                check.requestAudioRoute(speaker.id)
                within("the speaker route was not taken") {
                    check.state.audioRoutes.first { it.current?.type == AudioRoute.Type.SPEAKER }
                }
                // A cleared route is the session ending, which the status watcher reports.
                abortOn(
                    check.state.audioRoutes,
                    "the audio route left the speaker (did a headset connect?)",
                ) { it.current != null && it.current.type != AudioRoute.Type.SPEAKER }

                progress("opening the microphone")
                check.requestCapture()
                val unopened = "capture did not open within $CAPTURE_TIMEOUT: is the microphone " +
                    "permission granted, or is another app using the microphone?"
                within(unopened, CAPTURE_TIMEOUT) { check.captureOpen.first { it } }
                abortOn(check.captureOpen, "capture closed during the check") { !it }

                // The stream's volume is per route, so read it on the speaker. Not at an onset,
                // where a system call would sit between marking t0 and the send.
                val volume = callVolume()
                val voicePaths = ArrayList<VoicePath.State>()
                val probes = exchange.run(check, session, progress) {
                    voicePaths += check.state.voicePath.value
                }
                // Before end() puts back the effects and clears the state.
                val effects = check.effects
                CheckOutcome.Measured(
                    Measurements(
                        probes = probes, voicePaths = voicePaths,
                        codecDelay = exchange.codecDelay,
                        effects = effects?.names.orEmpty(),
                        effectsAllOff = effects?.allOff() ?: false,
                        route = check.state.audioRoutes.value.current, callVolume = volume,
                        roundTripTime = check.state.roundTripTime.value,
                        captureStats = check.state.captureStats.value,
                        playoutStats = check.state.playoutStats.value,
                    ),
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val reason = if (e is CheckFailure) e.message else "the check failed unexpectedly: $e"
            CheckOutcome.Failed(reason)
        } finally {
            held?.end()
        }
    }

    /** Runs [steps] beside watchers that end the check once the status leaves [connected] (a
     *  check's session that ends resets it to idle) or a call takes the microphone; [steps]
     *  adds its own with [abortOn]. */
    private suspend fun whileConnected(
        check: HostedLatencySession,
        connected: SessionStatus.Connected,
        steps: suspend CoroutineScope.() -> CheckOutcome,
    ): CheckOutcome = coroutineScope {
        abortOn(check.state.status, "the connection to the server ended") { it != connected }
        abortOn(check.state.callHeld, "another call took the microphone") { it }
        steps().also { coroutineContext.cancelChildren() }
    }

    private fun <T> CoroutineScope.abortOn(
        flow: Flow<T>, reason: String, ended: suspend (T) -> Boolean,
    ) {
        launch {
            flow.first(ended)
            throw CheckFailure(reason)
        }
    }

    private companion object {
        const val USERNAME = "dumble-latency"
        val CONNECT_TIMEOUT = 10.seconds
        val STEP_TIMEOUT = 2.seconds
        val CAPTURE_TIMEOUT = 5.seconds

        suspend fun <T : Any> within(
            failure: String, timeout: Duration = STEP_TIMEOUT, await: suspend () -> T,
        ): T = withTimeoutOrNull(timeout) { await() } ?: throw CheckFailure(failure)
    }
}
