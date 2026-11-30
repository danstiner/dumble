package me.danielstiner.dumble.mumble.voice.latency

import kotlin.time.Duration

/** The probe as packets and the search for it in packets: [NativeLatencyProbe] on a device, a
 *  fake in JVM tests. */
interface ProbeCodec {
    fun probeSpurt(lead: Duration, tail: Duration): List<ByteArray>
    fun silence(length: Duration): List<ByteArray>
    fun codecDelay(): Duration?
    fun locate(packets: List<CapturedPacket>): Located
}

/** The probe as found in capture's packets. [offset] runs from the first packet's first sample to
 *  the probe's onset in the audio that was encoded, the codec's delay already taken out. It is
 *  never negative, and null when the match does not count as found. [peak] is the match's
 *  normalized correlation, 0 to 1, and [nextPeak] the best one more than 5 ms from it. */
data class Located(val offset: Duration?, val peak: Double, val nextPeak: Double)
