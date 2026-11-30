package me.danielstiner.dumble.mumble.voice.latency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The binding on a real ABI: the host tests cover the search; this covers the arrays crossing JNI
 *  and the device's own Opus build. */
class NativeLatencyProbeTest {
    private val lead = 200.milliseconds
    private val tail = 200.milliseconds

    @Test
    fun aProbeSpurtIsFoundExactlyWhereItWasPlaced() {
        val spurt = NativeLatencyProbe.probeSpurt(lead, tail)
        assertEquals("200 ms, the 250 ms probe, 200 ms, in 20 ms packets", 33, spurt.size)
        // The host harness pins 310 samples; another ABI's Opus build may be a sample or two off.
        val delay = checkNotNull(NativeLatencyProbe.codecDelay())
        assertTrue("codec delay $delay", delay in 6.milliseconds..7.milliseconds)

        val located = NativeLatencyProbe.locate(captured(spurt))

        assertEquals(lead, located.offset)
        assertTrue(
            "peak ${located.peak} next ${located.nextPeak}",
            located.peak in 0.1..1.0 && located.peak >= 5 * located.nextPeak,
        )
    }

    @Test
    fun silenceIsNotFound() {
        val silence = NativeLatencyProbe.silence(1.seconds)
        assertEquals(50, silence.size)
        assertNull(NativeLatencyProbe.locate(captured(silence)).offset)
    }

    @Test
    fun aLengthOutsideZeroToTenSecondsIsRefused() {
        for (length in listOf((-1).seconds, 11.seconds)) {
            assertThrows(IllegalArgumentException::class.java) {
                NativeLatencyProbe.silence(length)
            }
        }
    }

    private fun captured(packets: List<ByteArray>): List<CapturedPacket> {
        val at = TimeSource.Monotonic.markNow()
        return packets.mapIndexed { i, opus -> CapturedPacket(5_000L + 2L * i, opus, at) }
    }
}
