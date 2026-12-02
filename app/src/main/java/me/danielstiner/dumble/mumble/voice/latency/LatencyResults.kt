package me.danielstiner.dumble.mumble.voice.latency

import me.danielstiner.dumble.mumble.voice.SAMPLE_RATE
import me.danielstiner.dumble.mumble.voice.SendDelay
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/** What only the device can say, read by the caller so the text stays JVM-testable. */
data class DeviceFacts(val model: String, val android: String)

/**
 * A check's outcome, one `name = value` per line; durations in ms. A figure taken per probe is
 * its median with `.min` and `.max` beside it: one probe's spread is larger than the changes the
 * check has to judge. Round trip and jitter buffer are over the probes that returned, the loop
 * rows and `unaccounted` over the probes detected.
 */
object LatencyResults {
    /** A returned probe's figures; [loop] is null when the probe is not detected. */
    private class Reading(val roundTrip: Duration, val jitter: Duration, val loop: Duration?)

    fun text(outcome: CheckOutcome, device: DeviceFacts): String = buildString {
        fun row(name: String, value: Any?) {
            if (value != null) appendLine("$name = $value")
        }
        fun stat(name: String, values: List<Duration>) {
            if (values.isEmpty()) return
            val sorted = values.sorted()
            val median = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
            row(name, median.ms())
            row("$name.min", sorted.first().ms())
            row("$name.max", sorted.last().ms())
        }

        val m = (outcome as? CheckOutcome.Measured)?.measurements
        val readings = m?.probes?.mapNotNull { p ->
            p.returned?.let { r ->
                Reading(
                    r.at - p.sent,
                    r.aheadSamples.toLong().sampleDuration(),
                    // t2 − t1. A probe heard before its own return was another probe's sound.
                    p.heard?.at?.let { it - r.at }?.takeIf { it >= ZERO },
                )
            }
        }.orEmpty()
        val detected = readings.filter { it.loop != null }

        when (outcome) {
            is CheckOutcome.Refused -> {
                row("result", "refused")
                row("reason", outcome.reason)
            }
            is CheckOutcome.Failed -> {
                row("result", "failed")
                row("reason", outcome.reason)
            }
            is CheckOutcome.Measured -> {
                val probes = outcome.measurements.probes
                val effectsAllOff = outcome.measurements.effectsAllOff
                val sent = probes.size
                if (detected.size * 2 > sent) {
                    row("result", "ok")
                } else {
                    row("result", "not_detected")
                    row("reason", "only ${detected.size} of $sent probes were detected")
                    // A return is the onset reaching playout, so a loss on either leg counts.
                    val networkLost = sent - readings.size
                    val roomLost = readings.size - detected.size
                    row(
                        "likely_cause",
                        when {
                            probes.all { it.heard == null } -> "capture produced no packets"
                            networkLost >= roomLost ->
                                "only ${readings.size} of $sent probes came back from the server"
                            else ->
                                "volume, background noise, or an echo canceller in the audio " +
                                    "hardware" + if (effectsAllOff) "" else ", or effects still on"
                        },
                    )
                }
            }
        }
        row("device.model", device.model)
        row("device.android", device.android)
        if (m == null) return@buildString

        val onUdp = m.voicePaths.map { it.onUdp }.distinct()
        row("route", m.route?.type?.name?.lowercase(Locale.ROOT))
        row("voice_path", if (onUdp.size > 1) "mixed" else if (onUdp.single()) "udp" else "tcp")
        row("voice_call_volume", m.callVolume?.let { "${it.index}/${it.max}" })
        row("capture.frames_per_burst", m.captureStats?.framesPerBurst)
        row("effects", m.effects.joinToString().ifEmpty { "none" })
        row("effects_off", m.effectsAllOff)

        val path = m.voicePaths.last()
        val codec = m.codecDelay
        val output = m.playoutStats?.latencyMs?.milliseconds
        val send = SendDelay.of(m.captureStats, path, m.roundTripTime)
        val accounted = if (output != null && send.inputBuffer != null && send.encode != null) {
            codec + output + send.inputBuffer + send.encode
        } else {
            null
        }

        row("probes.sent", m.probes.size)
        row("probes.returned", readings.size)
        row("probes.detected", detected.size)
        // t2 − t0.
        stat("end_to_end", detected.map { it.roundTrip + it.loop!! })
        stat("network.round_trip", readings.map { it.roundTrip })
        row("network.ping", (if (path.onUdp) path.roundTrip else m.roundTripTime)?.ms())
        stat("loop.phone", detected.map { it.loop!! })
        stat("receive.jitter_buffer", readings.map { it.jitter })
        stat("loop.phone_less_jitter_buffer", detected.map { it.loop!! - it.jitter })
        // The depth a spurt waits for before it plays: context for the jitter-buffer rows, and no
        // other row subtracts it. From the stats published as the last played spurt ended.
        val ours = m.probes.firstNotNullOfOrNull { it.returned }?.session
        row(
            "receive.gate.last_probe",
            m.playoutStats?.targetSamples?.get(ours)?.toLong()?.sampleDuration()?.ms(),
        )
        // The count restarts with each spurt, so this is the last played spurt's. Above zero,
        // playout dropped audio to catch up and that probe's onset may have waited less than its
        // jitter-buffer figure says.
        row("receive.catch_up_packets.last_probe", m.playoutStats?.catchUpPackets)
        row("receive.codec_delay", codec.ms())
        row("receive.audio_output", output?.ms())
        row("send.input_buffer", send.inputBuffer?.ms())
        row("send.encode", send.encode?.ms())
        if (accounted != null) {
            stat("unaccounted", detected.map { it.loop!! - it.jitter - accounted })
        }
        row("detection.peak", m.probes.joinToString(" ") { it.heard?.peak.twoDecimals() })
        row("detection.next_peak", m.probes.joinToString(" ") { it.heard?.nextPeak.twoDecimals() })
    }

    private fun Long.sampleDuration() = seconds / SAMPLE_RATE
    private fun Duration.ms() = toDouble(DurationUnit.MILLISECONDS).twoDecimals()
    private fun Double?.twoDecimals() = this?.let { "%.2f".format(Locale.ROOT, it) } ?: "-"
}
