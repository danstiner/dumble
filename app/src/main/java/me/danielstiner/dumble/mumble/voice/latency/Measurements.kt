package me.danielstiner.dumble.mumble.voice.latency

import me.danielstiner.dumble.mumble.net.VoicePath
import me.danielstiner.dumble.mumble.voice.AudioRoute
import me.danielstiner.dumble.mumble.voice.CaptureStats
import me.danielstiner.dumble.mumble.voice.PlayoutStats
import kotlin.time.Duration

sealed interface CheckOutcome {
    data class Refused(val reason: String) : CheckOutcome
    data class Failed(val reason: String) : CheckOutcome
    data class Measured(val measurements: Measurements) : CheckOutcome
}

/** The voice-call stream's volume, as an index out of [max]. */
data class CallVolume(val index: Int, val max: Int)

/** What a check measured, raw; times on the check's clock. */
data class Measurements(
    val probes: List<Probe>,
    /** Each probe's voice path as it was sent: UDP can be promoted between two probes. */
    val voicePaths: List<VoicePath.State>,
    val codecDelay: Duration,
    val effects: List<String>, val effectsAllOff: Boolean,
    val route: AudioRoute?,
    /** Read on the speaker, before the first probe. */
    val callVolume: CallVolume?,
    val roundTripTime: Duration?, val captureStats: CaptureStats?, val playoutStats: PlayoutStats?,
)
