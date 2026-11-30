package me.danielstiner.dumble.mumble.voice.latency

import kotlin.time.TimeSource

/** The session a latency check runs its probes on. */
interface LatencySession {
    val clock: TimeSource.WithComparableMarks

    /** Sends a prebuilt voice packet to the server's loopback target on the connection this was
     *  first called on. False when there is no such connection or a reconnect has replaced it,
     *  with nothing sent, or when the connection's send fails. */
    fun inject(frameNumber: Long, opusData: ByteArray, terminator: Boolean): Boolean

    /** Opens or shuts the push-to-talk gate; nothing else drives it. */
    fun setGateOpen(open: Boolean)
}

/** The capture effects a check turns off; [CaptureEffects] on a device, a fake in JVM tests. */
interface CheckEffects {
    val names: List<String>
    fun allOff(): Boolean
    fun restore(): Boolean
}
