package me.danielstiner.dumble.mumble.voice.latency

import me.danielstiner.dumble.mumble.voice.SAMPLE_RATE
import me.danielstiner.dumble.mumble.voice.TRANSMIT_BITRATE
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.seconds

/** The probe as found in capture's packets. [offset] runs from the first packet's first sample to
 *  the probe's onset, and is null when the match does not count as found. [peak] is the match's
 *  normalized correlation, 0 to 1, and [nextPeak] the best one more than 5 ms from it. */
data class Located(val offset: Duration?, val peak: Double, val nextPeak: Double)

/**
 * The latency check's probe as Dumble's capture would encode it, and the search for it in the
 * packets capture produced. Binds `core/LatencyPackets` through `latency_jni.cpp` by symbol name;
 * R8 keeps native methods by AGP's default rule.
 */
object NativeLatencyProbe {
    init { System.loadLibrary("dumble") }

    private val LONGEST = 10.seconds

    /** [lead] of silence, the probe, then [tail] of silence, as 20 ms Opus packets from a new
     *  encoder. Neither may be negative or longer than 10 s. Empty if the encoder could not be
     *  built or failed. */
    fun probeSpurt(lead: Duration, tail: Duration): List<ByteArray> = spurt(lead, true, tail)

    /** [length] of silence, encoded as [probeSpurt] encodes. */
    fun silence(length: Duration): List<ByteArray> = spurt(length, false, ZERO)

    /** How much later the probe comes out of Opus than it went in. [locate] has taken it out of
     *  its offset already. Null if the probe was not found through Opus. */
    fun codecDelay(): Duration? =
        codecDelaySamples(TRANSMIT_BITRATE).takeIf { it >= 0 }?.let { it.seconds / SAMPLE_RATE }

    /** Decodes [packets], which must be in the order capture produced them, and finds the
     *  probe. */
    fun locate(packets: List<CapturedPacket>): Located {
        val (offset, peak, nextPeak) = locateSamples(
            LongArray(packets.size) { packets[it].frameNumber },
            Array(packets.size) { packets[it].opusData },
            TRANSMIT_BITRATE,
        )
        return Located(offset.takeIf { it >= 0 }?.let { it.seconds / SAMPLE_RATE }, peak, nextPeak)
    }

    private fun spurt(lead: Duration, withProbe: Boolean, tail: Duration): List<ByteArray> {
        // Unbounded, the native side would size an allocation from them and abort the app.
        require(lead in ZERO..LONGEST && tail in ZERO..LONGEST) { "a spurt of $lead and $tail" }
        return encode(lead.samples(), withProbe, tail.samples(), TRANSMIT_BITRATE).asList()
    }

    private fun Duration.samples(): Int = (this / 1.seconds * SAMPLE_RATE).roundToInt()

    private external fun encode(
        leadSamples: Int, withProbe: Boolean, tailSamples: Int, bitrate: Int,
    ): Array<ByteArray>

    private external fun codecDelaySamples(bitrate: Int): Int

    /** The offset in samples, or -1 when the probe was not found, then the peak and next peak. */
    private external fun locateSamples(
        frames: LongArray, packets: Array<ByteArray>, bitrate: Int,
    ): DoubleArray
}
