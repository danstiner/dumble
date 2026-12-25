package me.danielstiner.dumble.mumble.net

/**
 * Writes `counter + offset` into [out], which may be [counter] itself. A counter is a little-endian
 * 16-byte block, the form the cipher takes its nonce in, so nothing converts on the way there.
 */
internal fun addToCounter(counter: ByteArray, offset: Int, out: ByteArray) {
    var carry = offset
    for (i in counter.indices) {
        carry += counter[i].toInt() and 0xFF
        out[i] = carry.toByte()
        // An arithmetic shift, so a borrow rides up as -1 the way a carry does as 1.
        carry = carry shr 8
    }
}

/**
 * Which of the peer's counters we have accepted: the sliding window IPsec uses (RFC 4303 §3.4.3).
 *
 * The top is the highest counter accepted. Bit *k* of [bitmap] is set once `top − k` has been
 * accepted, so bit 0 is the top itself.
 */
internal class ReplayWindow {
    private val top = ByteArray(CryptState.NONCE_LEN)
    private var bitmap = 0L

    /**
     * Starts the stream at [peerNonce], with everything at or below it marked accepted, not
     * cleared, so nothing older can be replayed.
     *
     * A key exchange's seed is never a packet: a sender increments before it seals.
     */
    fun restartAt(peerNonce: ByteArray) {
        peerNonce.copyInto(top)
        bitmap = -1L
    }

    /**
     * Restarts the stream at [peerNonce] if that is ahead of the top (docs/mumble-protocol.md,
     * Resync). It is the last packet the peer sent before replying: that packet and the ones
     * before it are dropped if they arrive after the reply.
     *
     * The top never moves back: that would reopen the counters above it, so packets already
     * accepted could be replayed.
     */
    fun advanceTo(peerNonce: ByteArray) {
        // Little-endian, so the last byte that differs decides.
        for (i in top.indices.reversed()) {
            val difference = (peerNonce[i].toInt() and 0xFF) - (top[i].toInt() and 0xFF)
            if (difference > 0) restartAt(peerNonce)
            if (difference != 0) return
        }
    }

    /**
     * Writes to [out] the nonce to try for a packet: the one counter from 63 behind the top to
     * 192 ahead of it whose low byte is [hint], the only byte sent.
     *
     * False, with [out] untouched, when that counter has already been accepted. There is only one
     * guess, so an attacker cannot force a second decrypt.
     */
    fun rebuildNonce(hint: Int, out: ByteArray): Boolean {
        val offset = offsetFor(hint)
        if (offset <= 0 && (bitmap ushr -offset) and 1L != 0L) return false
        addToCounter(top, offset, out)
        return true
    }

    /**
     * Marks [nonce] accepted, once [rebuildNonce] has produced it and its tag has verified.
     * Returns its offset from the old top: positive for a new top, negative for a late packet.
     */
    fun accept(nonce: ByteArray): Int {
        val offset = offsetFor(nonce[0].toInt())
        if (offset > 0) {
            // A jump past MAX_LATE leaves nothing accepted in range, so start empty. The shift
            // cannot do that: Kotlin masks its count to six bits, so `shl 64` shifts by nothing.
            bitmap = if (offset > MAX_LATE) 1L else (bitmap shl offset) or 1L
            nonce.copyInto(top)
        } else {
            bitmap = bitmap or (1L shl -offset)
        }
        return offset
    }

    /**
     * Offset from the top of the counter whose low byte is [hint]: -63 to 192.
     *
     * A counter the bitmap no longer covers can never be accepted, so no byte is spent on one:
     * whatever the window does not claim is ahead. IPsec rebuilds the half of a sequence number
     * it does not send the same way (RFC 4303 appendix A2.2).
     */
    private fun offsetFor(hint: Int): Int {
        val ahead = (hint - top[0]) and 0xFF
        return if (ahead > 0xFF - MAX_LATE) ahead - 0x100 else ahead
    }

    companion object {
        /** How far behind the top a packet is still accepted: a Long holds the top and 63 more. */
        private const val MAX_LATE = 63
    }
}
