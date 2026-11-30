package me.danielstiner.dumble.mumble.voice.latency

import me.danielstiner.dumble.mumble.voice.FakePlayoutHandle
import me.danielstiner.dumble.mumble.voice.NativePlayout
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class RecordingPlayoutTest {
    private val clock = TestTimeSource()
    private val handle = FakePlayoutHandle()
    private val arrived = mutableListOf<ArrivedPacket>()

    @Test
    fun anAcceptedPacketIsReportedWithItsMarkAndWhatWasAheadOfIt() {
        val recording = RecordingPlayout(handle, clock) { arrived += it }
        val start = clock.markNow()
        clock += 30.milliseconds
        handle.aheadSamples = 960

        val offered = recording.offer(5, byteArrayOf(1), 42, terminator = false)

        assertEquals(NativePlayout.OFFER_ACCEPTED, offered.code)
        val packet = arrived.single()
        assertEquals(5, packet.session)
        assertEquals(42L, packet.frameNumber)
        assertEquals(960, packet.aheadSamples)
        assertEquals(30.milliseconds, packet.at - start)
        assertEquals("the handle took the packet", 1, handle.offered.size)
    }

    @Test
    fun aRefusedPacketIsNotReported() {
        val recording = RecordingPlayout(handle, clock) { arrived += it }
        handle.offerResult = NativePlayout.OFFER_SPEAKER_CAP

        assertEquals(NativePlayout.OFFER_SPEAKER_CAP, recording.offer(5, byteArrayOf(1), 42, terminator = false).code)

        assertEquals(emptyList<ArrivedPacket>(), arrived)
    }

    /** It runs on the transport's reader. */
    @Test
    fun aCheckThatThrowsStillGetsThePacketPlayed() {
        val recording = RecordingPlayout(handle, clock) { error("a check's bug") }

        assertEquals(NativePlayout.OFFER_ACCEPTED, recording.offer(5, byteArrayOf(1), 42, terminator = false).code)

        assertEquals(1, handle.offered.size)
    }
}
