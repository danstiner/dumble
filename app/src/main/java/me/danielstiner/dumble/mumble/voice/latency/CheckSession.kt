package me.danielstiner.dumble.mumble.voice.latency

import kotlin.time.TimeSource

/** The session a latency check runs its probes on. */
interface CheckSession {
    val clock: TimeSource.WithComparableMarks
}
