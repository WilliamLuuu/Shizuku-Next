package moe.shizuku.manager.service

import moe.shizuku.manager.service.LockedBootStartHandoff.DispatchResult
import moe.shizuku.manager.service.LockedBootStartHandoff.Outcome
import moe.shizuku.manager.service.LockedBootStartHandoff.UnlockResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockedBootStartHandoffTest {
    private val handoff = LockedBootStartHandoff()

    @Test
    fun `boot can check the binder after a preferred attempt completes`() {
        val attempt = handoff.begin(method = 1, preferred = true)
        assertEquals(UnlockResult.STILL_RUNNING, handoff.handleUnlock(true) { _, _ -> error("Attempt is active") })
        assertTrue(handoff.finish(attempt.id, Outcome.COMPLETE))
        assertEquals(UnlockResult.ORDINARY, handoff.handleUnlock(true) { _, _ -> error("Completion has no retry") })
    }

    @Test
    fun `preferred retry waits for unlock and is handed off once`() {
        val attempt = handoff.begin(method = 1, preferred = true)
        assertTrue(handoff.finish(attempt.id, Outcome.RETRY))
        assertEquals(UnlockResult.HANDLED, handoff.handleUnlock(false) { _, _ -> error("Credential storage is locked") })
        var dispatches = 0
        val dispatch: (LockedBootStartHandoff.Request, Outcome) -> DispatchResult = { request, outcome ->
            dispatches++
            assertEquals(attempt, request)
            assertEquals(Outcome.RETRY, outcome)
            DispatchResult.DISPATCHED
        }
        assertEquals(UnlockResult.HANDLED, handoff.handleUnlock(true, dispatch))
        assertEquals(1, dispatches)
        assertEquals(UnlockResult.HANDLED, handoff.handleUnlock(true, dispatch))
        assertEquals(1, dispatches)
    }

    @Test
    fun `deferred handoff stays pending until a later boot signal dispatches it`() {
        val attempt = handoff.begin(method = 1, preferred = true)
        assertTrue(handoff.finish(attempt.id, Outcome.WIRELESS_FALLBACK))
        var dispatches = 0
        assertEquals(
            UnlockResult.HANDLED,
            handoff.handleUnlock(true) { _, _ ->
                dispatches++
                DispatchResult.DEFERRED
            }
        )
        assertFalse(handoff.wasDispatched())
        assertEquals(
            UnlockResult.HANDLED,
            handoff.handleUnlock(true) { _, outcome ->
                dispatches++
                assertEquals(Outcome.WIRELESS_FALLBACK, outcome)
                DispatchResult.DISPATCHED
            }
        )
        assertEquals(2, dispatches)
        assertTrue(handoff.wasDispatched())
    }

    @Test
    fun `terminal failure keeps its result across the boot signals`() {
        val attempt = handoff.begin(method = 1, preferred = true)
        assertTrue(handoff.finish(attempt.id, Outcome.TERMINAL))
        repeat(2) {
            assertEquals(UnlockResult.HANDLED, handoff.handleUnlock(true) { _, _ -> error("Terminal result must not retry") })
        }
    }

    @Test
    fun `cancel removes a fallback that was waiting for unlock`() {
        val attempt = handoff.begin(method = 1, preferred = true)
        assertTrue(handoff.finish(attempt.id, Outcome.WIRELESS_FALLBACK))
        handoff.cancel()
        assertEquals(UnlockResult.ORDINARY, handoff.handleUnlock(true) { _, _ -> error("Fallback was cancelled") })
    }

    @Test
    fun `an old attempt cannot publish its result after replacement`() {
        val old = handoff.begin(method = 1, preferred = true)
        val cancellation = handoff.cancel()
        val replacement = handoff.begin(method = 2, preferred = true)
        assertFalse(handoff.isCurrent(cancellation))
        assertFalse(handoff.finish(old.id, Outcome.WIRELESS_FALLBACK))
        assertEquals(replacement, handoff.running())
        assertEquals(UnlockResult.STILL_RUNNING, handoff.handleUnlock(true) { _, _ -> error("Replacement is active") })
    }

    @Test
    fun `an already running server releases a continuation that did not enqueue`() {
        val attempt = handoff.begin(method = 1, preferred = true)
        assertTrue(handoff.finish(attempt.id, Outcome.WIRELESS_FALLBACK))
        assertEquals(UnlockResult.ORDINARY, handoff.handleUnlock(true) { _, _ -> DispatchResult.NOT_NEEDED })
        assertEquals(UnlockResult.ORDINARY, handoff.handleUnlock(true) { _, _ -> error("Continuation already considered") })
    }

    @Test
    fun `replacement can identify an already dispatched handoff`() {
        val attempt = handoff.begin(method = 1, preferred = true)
        handoff.finish(attempt.id, Outcome.WIRELESS_FALLBACK)
        assertFalse(handoff.wasDispatched())
        assertEquals(
            UnlockResult.HANDLED,
            handoff.handleUnlock(true) { _, outcome ->
                assertEquals(Outcome.WIRELESS_FALLBACK, outcome)
                DispatchResult.DISPATCHED
            }
        )
        assertTrue(handoff.wasDispatched())
        handoff.cancel()
        assertFalse(handoff.wasDispatched())
    }
}
