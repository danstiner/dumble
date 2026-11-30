package me.danielstiner.dumble.mumble.voice

import android.content.Context
import android.os.Process
import android.util.Log
import com.google.protobuf.ByteString
import me.danielstiner.dumble.mumble.proto.MumbleUdpProtos
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One open microphone: pulls encoded packets off the native engine and puts them on the wire. The
 * pump thread blocks in native code (no CPU cost, no GC stall). Cannot be interrupted — [stop]
 * works through the engine.
 *
 * [handle] stays private: setGateOpen reaches `self(h)->engine` in capture_jni.cpp, a member of
 * the native handle that destroy() deletes, so a push-to-talk edge racing a release is a
 * use-after-free. [apply] and [destroy] share this monitor to close that; an exposed handle
 * would let a caller walk around it.
 */
class VoiceSender(
    private val handle: CaptureHandle,
    /** Hands a finished packet, type byte first, to whichever transport carries voice. */
    private val send: (ByteArray) -> Boolean,
    /** Fired once, by the [step] that ends the pump, after its last use of [handle]. */
    private val onExit: (VoiceSender) -> Unit,
    /** Fired on the pump thread when we start or stop speaking. A packet of speech that reaches
     *  the wire raises it; a hangover packet, a terminator, a refused send, [SPEECH_STALL] with no
     *  packet, and the pump's end lower it. */
    private val onSpeaking: (Boolean) -> Unit = {},
    /** Fired on the pump thread every [statsInterval] with the engine's counters, [droppedFrames]
     *  filled in. */
    private val onStats: (CaptureStats) -> Unit = {},
    private val statsInterval: Duration = STATS_INTERVAL,
    /** Seam: the clock of the stats cadence and the speech stall, so a test that steps the pump
     *  can run both on virtual time. */
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    /** Seam so JVM tests can drive the pump without loading native code. */
    interface CaptureHandle {
        fun pollPacket(out: ByteArray, meta: LongArray): Int
        fun setGateOpen(open: Boolean)
        fun setTransmitMode(mode: TransmitMode)
        fun stop()

        /** Releases the engine. Called once no pump can touch it, never by the pump. */
        fun destroy()

        /** Diagnostics for the periodic log line; null when there is nothing to read. */
        fun stats(): CaptureStats?
    }

    /** Why the pump last exited. Set by [step], not [stop], so the real reason survives teardown. */
    enum class StopReason { REQUESTED, UNAVAILABLE }

    @Volatile var droppedFrames = 0; private set
    @Volatile private var thread: Thread? = null
    @Volatile private var stopped = false
    private var destroyed = false
    /** The engine's mode. A fresh engine is push-to-talk; an engine never refuses a mode. */
    private var appliedMode = TransmitMode.PushToTalk

    /** Null while running or before the first [start]; left null by a poll that throws, which the
     *  owner reads as terminal. */
    @Volatile var stopReason: StopReason? = null; private set

    // The pump's own state: touched only by whichever thread steps it.
    private val frame = ByteArray(NativeCapture.MAX_PACKET_BYTES)
    private val meta = LongArray(2)
    private var nextStatsAt = clock.markNow() + statsInterval
    private var readings = 0
    private var speaking = false
    private var lastSpeech = clock.markNow()

    /** Single-shot: the engine's shutdown latch never resets. Build a sender per engine. */
    fun start() {
        if (stopped || thread != null) return
        stopReason = null
        thread = Thread({
            // AUDIO not URGENT_AUDIO: this thread does socket writes, not bounded-time processing.
            // Still needed: the pump drops samples past kHighWaterSamples, so ~100 ms off-CPU loses audio.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                .onFailure { Log.w(TAG, "could not raise send thread priority", it) }
            while (step()) {}
        }, "dumble-voice-send").apply { isDaemon = true; start() }
    }

    /**
     * Requests shutdown and waits, bounded, for the pump to exit: the stream closes on its way
     * out, and the caller's one-microphone invariant needs that to have happened before it opens
     * another. A pump wedged in native code past the bound is left to [onExit] and the
     * capture lifecycle's wedge check. Off the monitor deliberately: this waits on a HAL close,
     * and the UI must not queue behind it.
     */
    fun stop() {
        stopped = true
        handle.stop()
        thread?.join(STOP_JOIN_MILLIS)
    }

    /**
     * Push the levels to the engine: the mode, then the gate. Taken as functions and read under
     * the monitor so concurrent callers agree on the newest values.
     *
     * A direct call from the UI thread, not a lifecycle command: the lifecycle's consumer blocks
     * in the HAL open and in [stop], busiest exactly when the user is pressing Talk, and a gate
     * edge queued behind that clips the start of a spurt. (The hop itself is p50 11 µs.)
     */
    fun apply(mode: () -> TransmitMode, gateOpen: () -> Boolean) {
        synchronized(this) {
            if (destroyed) return
            // Only on a change: every mode write resets the engine's detector, mid-spurt too.
            val wanted = mode()
            if (wanted != appliedMode) {
                handle.setTransmitMode(wanted)
                appliedMode = wanted
            }
            handle.setGateOpen(gateOpen())
        }
    }

    /** Free the engine. Only after the pump has exited; the monitor is what keeps a racing
     *  push-to-talk edge off the freed engine. */
    fun destroy() = synchronized(this) {
        if (!destroyed) { destroyed = true; handle.destroy() }
    }

    /**
     * One poll and what it asks for. False once the pump has ended, [onExit] having fired — on a
     * throw too, which then propagates. [start] loops it on the pump thread; a test calls it
     * directly, and not again after false.
     */
    fun step(): Boolean {
        var running = false
        try {
            running = pollOnce()
        } finally {
            if (!running) {
                speak(false)
                onExit(this)
            }
        }
        return running
    }

    private fun pollOnce(): Boolean {
        val n = handle.pollPacket(frame, meta)
        if (nextStatsAt.hasPassedNow()) {
            nextStatsAt = clock.markNow() + statsInterval
            handle.stats()?.let {
                val stats = it.copy(droppedFrames = droppedFrames)
                onStats(stats)
                if (readings++ % LOG_EVERY_READINGS == 0) Log.d(TAG, stats.summary())
            }
        }
        if (n > 0) {
            transmit(frame, n, meta)
            return true
        }
        if (speaking && lastSpeech.elapsedNow() >= SPEECH_STALL) speak(false)
        when (n) {
            0 -> return true   // not a spin — pollPacket already blocked
            NativeCapture.POLL_RETRY -> return true   // stream down; that poll reopened it or will
            NativeCapture.POLL_SHUTDOWN -> stopReason = StopReason.REQUESTED
            NativeCapture.POLL_UNAVAILABLE -> {
                Log.w(TAG, "capture engine unavailable; transmit stopped for this session")
                stopReason = StopReason.UNAVAILABLE
            }
            NativeCapture.POLL_NO_HANDLE, NativeCapture.POLL_BUFFER_TOO_SMALL -> {
                Log.e(TAG, "pollPacket rejected the call ($n); transmit stopped for this session")
                stopReason = StopReason.UNAVAILABLE
            }
            else -> {
                Log.e(TAG, "unknown pollPacket result $n; transmit stopped for this session")
                stopReason = StopReason.UNAVAILABLE
            }
        }
        return false
    }

    private fun transmit(frame: ByteArray, n: Int, meta: LongArray) {
        val flags = meta[NativeCapture.META_FLAGS]
        val terminator = flags and NativeCapture.FLAG_TERMINATOR != 0L
        val frameNumber = meta[NativeCapture.META_FRAME_NUMBER]
        val sent = send(voicePacket(NORMAL_TALKING_TARGET, frameNumber, terminator, frame, n))
        if (!sent) droppedFrames++
        speak(sent && !terminator && flags and NativeCapture.FLAG_HANGOVER == 0L)
    }

    private fun speak(now: Boolean) {
        if (now) lastSpeech = clock.markNow()
        if (now == speaking) return
        speaking = now
        onSpeaking(now)
    }

    companion object {
        private const val TAG = "VoiceSender"
        const val NORMAL_TALKING_TARGET = 0
        /** Murmur's loopback target: the server sends the audio back to its sender alone. */
        const val SERVER_LOOPBACK_TARGET = 31
        private const val UDP_TYPE_AUDIO: Byte = 0
        /** The sheet refreshes every two seconds; the log line keeps its old ten. */
        private val STATS_INTERVAL = 2.seconds
        private const val LOG_EVERY_READINGS = 5
        private const val STOP_JOIN_MILLIS = 1_000L
        /** Speech goes out every 20 ms and a spurt ends on a terminator; this long with neither,
         *  the spurt has ended without one. */
        internal val SPEECH_STALL = 100.milliseconds

        /** One voice packet in Mumble's layout, type byte first, from `opus[0, length)`. */
        internal fun voicePacket(
            target: Int,
            frameNumber: Long,
            terminator: Boolean,
            opus: ByteArray,
            length: Int = opus.size,
        ): ByteArray {
            val body = MumbleUdpProtos.Audio.newBuilder()
                .setTarget(target)
                .setFrameNumber(frameNumber)
                .setIsTerminator(terminator)
                .setOpusData(ByteString.copyFrom(opus, 0, length))
                .build()
                .toByteArray()
            val payload = ByteArray(body.size + 1)
            payload[0] = UDP_TYPE_AUDIO
            body.copyInto(payload, 1)
            return payload
        }
    }
}

/** Production seam: binds a native engine handle to the pump. */
class NativeCaptureHandle(private val handle: Long) : VoiceSender.CaptureHandle {
    override fun pollPacket(out: ByteArray, meta: LongArray) = NativeCapture.pollPacket(handle, out, meta)
    override fun setGateOpen(open: Boolean) = NativeCapture.setGateOpen(handle, open)
    // The engine's enum is two states, so the boundary carries a boolean rather than an ordinal:
    // an ordinal silently means the other mode if either enum is ever reordered, and this one
    // decides whether the microphone is live.
    override fun setTransmitMode(mode: TransmitMode) =
        NativeCapture.setVoiceActivity(handle, mode == TransmitMode.VoiceActivity)
    override fun stop() = NativeCapture.stop(handle)
    override fun destroy() = NativeCapture.destroy(handle)
    override fun stats() = CaptureStats.read(handle)
}

/** Build a started capture engine, or null on failure. Destroys the engine on a failed start. */
fun openNativeCapture(context: Context): VoiceSender.CaptureHandle? {
    // The blob is packaged in the APK, so a failed read is a broken build. No push-to-talk
    // fallback: it would leave the app's mode and the engine's disagreeing.
    val weights = try {
        context.assets.open("silero_vad_weights.bin").use { it.readBytes() }
    } catch (e: IOException) {
        Log.e("VoiceSender", "Silero weights could not be read", e)
        return null
    }
    val handle = NativeCapture.create(TRANSMIT_BITRATE, weights, CaptureSessionId.get(context))
    if (handle == 0L) {
        Log.e("VoiceSender", "capture engine could not be created")
        return null
    }
    if (!NativeCapture.start(handle)) {
        Log.e("VoiceSender", "capture engine could not be started")
        NativeCapture.destroy(handle)
        return null
    }
    return NativeCaptureHandle(handle)
}
