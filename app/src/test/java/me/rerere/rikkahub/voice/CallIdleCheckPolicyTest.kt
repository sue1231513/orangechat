package me.rerere.rikkahub.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallIdleCheckPolicyTest {

    @Test
    fun triggersAfterOneMinuteSilenceInAnsweredCall() {
        assertFalse(
            CallIdleCheckPolicy.shouldTrigger(
                nowMs = 59_999L, lastUserInputAtMs = 0L,
                answered = true, ended = false,
                alreadyTriggeredForThisSilence = false,
            )
        )
        assertTrue(
            CallIdleCheckPolicy.shouldTrigger(
                nowMs = 60_000L, lastUserInputAtMs = 0L,
                answered = true, ended = false,
                alreadyTriggeredForThisSilence = false,
            )
        )
    }

    @Test
    fun neverTriggersRingingEndedOrTwiceForSameSilence() {
        // 响铃未接通不查岗
        assertFalse(
            CallIdleCheckPolicy.shouldTrigger(120_000L, 0L, answered = false, ended = false, false)
        )
        // 挂断后不查岗
        assertFalse(
            CallIdleCheckPolicy.shouldTrigger(120_000L, 0L, answered = true, ended = true, false)
        )
        // 同一段沉默只触发一次，她回话重置后才再计
        assertFalse(
            CallIdleCheckPolicy.shouldTrigger(120_000L, 0L, answered = true, ended = false, true)
        )
    }

    @Test
    fun remainingCountsDownFromLastUserInput() {
        assertEquals(60_000L, CallIdleCheckPolicy.remainingMs(0L, 0L))
        assertEquals(30_000L, CallIdleCheckPolicy.remainingMs(90_000L, 60_000L))
        assertEquals(0L, CallIdleCheckPolicy.remainingMs(200_000L, 60_000L))
    }
}
