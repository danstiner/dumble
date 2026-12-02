package me.danielstiner.dumble.mumble.voice.latency

import me.danielstiner.dumble.mumble.net.VoicePath
import me.danielstiner.dumble.mumble.voice.AudioRoute
import me.danielstiner.dumble.mumble.voice.CaptureStats
import me.danielstiner.dumble.mumble.voice.PlayoutStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class LatencyResultsTest {
    private val epoch = TestTimeSource().markNow()
    private val device = DeviceFacts("Phone", "16")
    private val udp = VoicePath.State(onUdp = true, roundTrip = 30.milliseconds)
    private val tcp = VoicePath.State(onUdp = false, roundTrip = 30.milliseconds)

    private fun capture(inputLatency: Double? = 12.5) = CaptureStats(
        encodedPackets = 0, encodeErrors = 0, encodeMicrosMean = 500, encodeMicrosMax = 0,
        ringOverruns = 0, skippedSamples = 0, streamOverruns = 0, framesPerBurst = 192,
        droppedFrames = 0, inputLatencyMillis = inputLatency,
    )

    private fun playout(
        latency: Double? = 25.0,
        // Our session is 1; session 2 is another speaker's.
        targets: Map<Int, Int> = mapOf(1 to 720, 2 to 4800),
    ) = PlayoutStats(
        latencyMs = latency, underruns = 0, concealedGaps = 0, droppedPackets = 0,
        shrunkPackets = 1, catchUpPackets = 2, contendedFills = 0, fillMicrosMax = 0,
        fillMicrosMean = 0, lostSamples = 0, outOfOrderPackets = 0,
        bufferedSamples = emptyMap(), targetSamples = targets,
    )

    /** Probe [i], 1.5 s after the one before: returned after [roundTrip] ms, [jitter] ms of
     *  audio ahead of it, heard [loop] ms after its return. Null [roundTrip]: never returned and
     *  so not heard; null [loop]: returned and not heard; [loop] may be negative. Not [found]:
     *  heard, but the match does not count. */
    private fun probe(
        i: Int,
        roundTrip: Int?,
        jitter: Int = 0,
        loop: Int? = null,
        found: Boolean = true,
    ): Probe {
        val sent = epoch + 1.5.seconds * i
        val returned = roundTrip?.let {
            ArrivedPacket(1, 50L + i, sent + it.milliseconds, aheadSamples = jitter * 48)
        }
        val heard = if (returned == null || loop == null) {
            null
        } else {
            Heard(returned.at + loop.milliseconds, 0.9 - 0.1 * i, i / 100.0)
                .let { if (found) it else Heard(null, it.peak, it.nextPeak) }
        }
        return Probe(sent, returned, heard)
    }

    /** Eight probes returned after 100 ms with no jitter, the first [detected] heard 100 ms on. */
    private fun heardFirst(detected: Int) =
        List(8) { probe(it, 100, loop = if (it < detected) 100 else null) }

    private fun measured(
        probes: List<Probe> = heardFirst(8),
        voicePaths: List<VoicePath.State> = List(8) { udp },
        effectsAllOff: Boolean = true,
        captureStats: CaptureStats? = capture(),
        playoutStats: PlayoutStats? = playout(),
    ) = CheckOutcome.Measured(
        Measurements(
            probes = probes, voicePaths = voicePaths, codecDelay = 312.seconds / 48000,
            effects = listOf("echo canceller", "noise suppressor"), effectsAllOff = effectsAllOff,
            route = AudioRoute("1", AudioRoute.Type.SPEAKER), callVolume = CallVolume(5, 7),
            roundTripTime = 40.milliseconds, captureStats = captureStats,
            playoutStats = playoutStats,
        ),
    )

    private fun text(outcome: CheckOutcome) = LatencyResults.text(outcome, device)

    private fun rows(outcome: CheckOutcome) = text(outcome).lines().filter { it.isNotEmpty() }
        .associate { it.substringBefore(" = ") to it.substringAfter(" = ") }

    @Test fun aMeasuredRunGivesEveryRow() {
        // Eight round trips and jitters, six loops: none has its median at its mean, and the even
        // counts take the mean of the middle two.
        val roundTrips = listOf(80, 85, 90, 100, 120, 200, 95, 110)
        val jitters = listOf(30, 10, 20, 20, 90, 40, 25, 35)
        val loops = listOf(100, 150, 110, 300, 120, 130, null, null)
        val probes = List(8) { probe(it, roundTrips[it], jitters[it], loops[it]) }
        val saved = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            assertEquals(
                """
                result = ok
                device.model = Phone
                device.android = 16
                route = speaker
                voice_path = udp
                voice_call_volume = 5/7
                capture.frames_per_burst = 192
                effects = echo canceller, noise suppressor
                effects_off = true
                probes.sent = 8
                probes.returned = 8
                probes.detected = 6
                end_to_end = 237.50
                end_to_end.min = 180.00
                end_to_end.max = 400.00
                network.round_trip = 97.50
                network.round_trip.min = 80.00
                network.round_trip.max = 200.00
                network.ping = 30.00
                loop.phone = 125.00
                loop.phone.min = 100.00
                loop.phone.max = 300.00
                receive.jitter_buffer = 27.50
                receive.jitter_buffer.min = 10.00
                receive.jitter_buffer.max = 90.00
                loop.phone_less_jitter_buffer = 90.00
                loop.phone_less_jitter_buffer.min = 30.00
                loop.phone_less_jitter_buffer.max = 280.00
                receive.gate.last_probe = 15.00
                receive.catch_up_packets.last_probe = 2
                receive.codec_delay = 6.50
                receive.audio_output = 25.00
                send.input_buffer = 12.50
                send.encode = 20.50
                unaccounted = 25.50
                unaccounted.min = -34.50
                unaccounted.max = 215.50
                detection.peak = 0.90 0.80 0.70 0.60 0.50 0.40 - -
                detection.next_peak = 0.00 0.01 0.02 0.03 0.04 0.05 - -
                """.trimIndent() + "\n",
                text(measured(probes)),
            )
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test fun moreThanHalfDetectedIsOkAndHalfIsNot() {
        assertEquals("ok", rows(measured(heardFirst(5)))["result"])

        val half = rows(measured(heardFirst(4)))
        assertEquals("not_detected", half["result"])
        assertEquals("only 4 of 8 probes were detected", half["reason"])
        assertEquals(
            "volume, background noise, or an echo canceller in the audio hardware",
            half["likely_cause"],
        )
    }

    @Test fun aProbeHeardBeforeItsReturnIsNotDetected() {
        val probes = List(8) { probe(it, 100, loop = if (it == 0) -50 else 100) }
        val rows = rows(measured(probes))
        assertEquals("7", rows["probes.detected"])
        assertEquals("100.00", rows["loop.phone.min"])
        assertEquals("100.00", rows["loop.phone_less_jitter_buffer.min"])
        assertEquals("35.50", rows["unaccounted.min"])
    }

    @Test fun noCapturedPacketsNamesThatAsTheCause() {
        val silent = List(8) { probe(it, 100) }
        val rows = rows(measured(silent))
        assertEquals("not_detected", rows["result"])
        assertEquals("only 0 of 8 probes were detected", rows["reason"])
        assertEquals("capture produced no packets", rows["likely_cause"])
        assertFalse("loop.phone" in rows)

        val weak = List(8) { probe(it, 100, loop = 0, found = false) }
        val on = rows(measured(weak, effectsAllOff = false))
        assertEquals(
            "volume, background noise, or an echo canceller in the audio hardware, " +
                "or effects still on",
            on["likely_cause"],
        )
        assertEquals("0.90 0.80 0.70 0.60 0.50 0.40 0.30 0.20", on["detection.peak"])
    }

    @Test fun likelyCauseNamesWhoLostMoreProbes() {
        val volume =
            "volume, background noise, or an echo canceller in the audio hardware"
        // Returned, detected: the network lost sent - returned, the room returned - detected.
        val cases = listOf(
            Triple(5, 4, "only 5 of 8 probes came back from the server"),
            Triple(8, 4, volume),
            Triple(6, 4, "only 6 of 8 probes came back from the server"),
            Triple(6, 3, volume),
            Triple(3, 3, "only 3 of 8 probes came back from the server"),
        )
        for ((returned, detected, cause) in cases) {
            val probes = List(8) {
                when {
                    it < detected -> probe(it, 100, loop = 100)
                    it < returned -> probe(it, 100)
                    else -> probe(it, null)
                }
            }
            val rows = rows(measured(probes))
            assertEquals("$returned returned, $detected detected", cause, rows["likely_cause"])
            assertEquals("only $detected of 8 probes were detected", rows["reason"])
        }
    }

    @Test fun deadCaptureIsNamedWhateverTheNetworkDid() {
        val probes = List(8) { if (it < 3) probe(it, 100) else probe(it, null) }
        assertEquals("capture produced no packets", rows(measured(probes))["likely_cause"])
    }

    @Test fun roundTripAndJitterAreOverReturnedLoopOverDetected() {
        val probes = List(8) {
            when {
                it < 5 -> probe(it, 100, jitter = 10, loop = listOf(100, 110, 150, 120, 300)[it])
                it == 5 -> probe(it, 500, jitter = 90)
                else -> probe(it, null)
            }
        }
        val rows = rows(measured(probes))
        assertEquals("6", rows["probes.returned"])
        assertEquals("5", rows["probes.detected"])
        assertEquals("500.00", rows["network.round_trip.max"])
        assertEquals("90.00", rows["receive.jitter_buffer.max"])
        // Five loops: the median is neither their mean nor the middle pair's.
        assertEquals("120.00", rows["loop.phone"])
        assertEquals("300.00", rows["loop.phone.max"])
        assertEquals("290.00", rows["loop.phone_less_jitter_buffer.max"])
        assertEquals("225.50", rows["unaccounted.max"])
    }

    @Test fun mixedPathsAreMixedAndOnTcpThePingIsTheControlChannels() {
        val paths = List(8) { if (it == 0) udp else tcp }
        val mixed = rows(measured(voicePaths = paths))
        assertEquals("mixed", mixed["voice_path"])
        // The last probe's path decides; a reply while tunneled still sets the UDP round trip.
        assertEquals("40.00", mixed["network.ping"])

        val tunneled = rows(measured(voicePaths = List(8) { tcp }))
        assertEquals("tcp", tunneled["voice_path"])
        assertEquals("30.00", rows(measured())["network.ping"])
    }

    @Test fun aMissingStreamLatencyLeavesUnaccountedOut() {
        val missing = listOf(
            measured(playoutStats = playout(null)),
            measured(captureStats = capture(null)),
        )
        for (m in missing) {
            val rows = rows(m)
            assertEquals("100.00", rows["loop.phone"])
            assertFalse(rows.keys.any { it.startsWith("unaccounted") })
        }
    }

    @Test fun theGateRowIsLeftOutWithoutOurSessionsTarget() {
        val others = measured(playoutStats = playout(targets = mapOf(2 to 4800)))
        assertFalse("receive.gate.last_probe" in rows(others))
    }

    @Test fun refusedAndFailedPrintTheirReasonAndTheDeviceOnly() {
        assertEquals(
            "result = refused\nreason = disconnect first\n" +
                "device.model = Phone\ndevice.android = 16\n",
            text(CheckOutcome.Refused("disconnect first")),
        )
        assertEquals(
            "result = failed\nreason = no probe came back\n" +
                "device.model = Phone\ndevice.android = 16\n",
            text(CheckOutcome.Failed("no probe came back")),
        )
    }
}
