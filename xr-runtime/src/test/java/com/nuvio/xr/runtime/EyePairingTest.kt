package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EyePairingTest {
    private val left = EyeTagRing.LEFT
    private val right = EyeTagRing.RIGHT

    /**
     * Mirrors `XrExternalTexture.latch`: each display frame takes the next buffer, then completes the pair with the
     * following one if [EyePairing.mayComplete]. Returns the displayed frames, a pair as "first+second".
     */
    private fun display(queue: List<Pair<Int, String>>, leadEye: Int): List<String> {
        val frames = ArrayDeque(queue)
        val shown = mutableListOf<String>()
        while (frames.isNotEmpty()) {
            val (eye, name) = frames.removeFirst()
            if (EyePairing.mayComplete(eye, leadEye) && frames.isNotEmpty() && frames.first().first != eye) {
                shown += "$name+${frames.removeFirst().second}"
            } else {
                shown += name
            }
        }
        return shown
    }

    @Test
    fun alignedQueuePairsBaseWithSecond() {
        val queue = listOf(left to "L0", right to "R0", left to "L1", right to "R1")
        assertEquals(listOf("L0+R0", "L1+R1"), display(queue, left))
    }

    @Test
    fun aSecondViewFrameLeadingTheQueueShowsAloneThenPairsRealign() {
        val queue = listOf(left to "L0", right to "R0", left to "L1", right to "R1", left to "L2", right to "R2")
        // The first display frame had only L0 (shown alone, nothing queued); the rest arrives as R0 L1 R1 L2 R2.
        val afterAlone = queue.drop(1)
        assertEquals(listOf("R0", "L1+R1", "L2+R2"), display(afterAlone, left))
    }

    @Test
    fun rightBaseLeadsWithTheRightEye() {
        val queue = listOf(left to "L0", right to "R0", left to "L1", right to "R1")
        assertEquals(listOf("L0", "R0+L1", "R1"), display(queue, right))
        assertEquals(listOf("R0+L1", "R1"), display(queue.drop(1), right))
        assertEquals(listOf("L1", "R1+L2", "R2"), display(listOf(left to "L1", right to "R1", left to "L2", right to "R2"), right))
    }

    @Test
    fun ruleOnlyPairsLeadEyeFrames() {
        assertTrue(EyePairing.mayComplete(left, left))
        assertFalse(EyePairing.mayComplete(right, left))
        assertFalse(EyePairing.mayComplete(EyeTagRing.NONE, left))
    }
}
