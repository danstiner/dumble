package me.danielstiner.dumble.mumble.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which check refuses a packet. Through [CryptState] a window refusal and a tag failure both come
 * back as -1, so only here can "refused before any decryption" be told from "decrypted and failed".
 */
class ReplayWindowTest {
    private val nonce = ByteArray(16)

    private fun windowAt(top: Int) =
        ReplayWindow().apply { restartAt(ByteArray(16).also { it[0] = top.toByte() }) }

    @Test
    fun anAcceptedCounterIsRefusedWithoutTouchingTheNonce() {
        val window = windowAt(0)
        assertTrue(window.rebuildNonce(1, nonce))
        assertEquals(1, window.accept(nonce))
        val untouched = ByteArray(16) { 0x55 }
        assertFalse(window.rebuildNonce(1, untouched))
        assertArrayEquals(ByteArray(16) { 0x55 }, untouched)
    }

    @Test
    fun aRestartSpendsItsSeedAndEverythingBehindIt() {
        val window = windowAt(200)
        // The seed and the 63 below it are spent. Further back the window records nothing, and
        // those bytes read as ahead.
        for (hint in 137..200) assertFalse("hint $hint", window.rebuildNonce(hint, nonce))
    }

    @Test
    fun aJumpOfTheWindowDepthKeepsTheOldTopSpent() {
        val window = windowAt(0)
        assertTrue(window.rebuildNonce(1, nonce))
        assertEquals(1, window.accept(nonce))
        assertTrue(window.rebuildNonce(64, nonce))
        assertEquals(63, window.accept(nonce))
        // The old top is now the last slot the window reaches; the one the jump skipped is open.
        assertFalse(window.rebuildNonce(1, nonce))
        assertTrue(window.rebuildNonce(2, nonce))
        assertEquals(-62, window.accept(nonce))
    }

    // The window records nothing past its last slot, so a byte from there can only be honoured
    // as ahead (RFC 4303 A2.2). Read as behind it could not even be looked up: a Long shift masks
    // its count to six bits, so 64 behind would read the bit for the top.
    @Test
    fun aByteFromPastTheWindowReadsAsAhead() {
        val window = windowAt(0)
        assertTrue(window.rebuildNonce(66, nonce))
        assertEquals("a jump past the window, which leaves every slot below it open", 66, window.accept(nonce))
        assertTrue("63 behind", window.rebuildNonce(3, nonce))
        assertArrayEquals("63 behind is the window's last slot", ByteArray(16).also { it[0] = 3 }, nonce)
        assertTrue("64 behind", window.rebuildNonce(2, nonce))
        // 66 + 192 carries into the second byte.
        assertArrayEquals("64 behind is 192 ahead", ByteArray(16).also { it[0] = 2; it[1] = 1 }, nonce)
    }

    @Test
    fun oneNinetyTwoAheadBecomesTheTopAndOneMoreReadsAsBehind() {
        val window = windowAt(200)
        // 193 ahead is the byte of 63 behind, which the restart spent.
        assertFalse(window.rebuildNonce(137, nonce))
        assertTrue(window.rebuildNonce(136, nonce))
        // 200 + 192 carries into the second byte.
        assertArrayEquals(ByteArray(16).also { it[0] = 136.toByte(); it[1] = 1 }, nonce)
        assertEquals(192, window.accept(nonce))
        // A jump that far leaves every slot below the new top open.
        assertTrue(window.rebuildNonce(135, nonce))
        assertEquals(-1, window.accept(nonce))
    }
}
