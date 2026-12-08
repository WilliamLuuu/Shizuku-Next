package moe.shizuku.manager.service

internal class LockedBootStartHandoff {
    data class Request(val id: Long, val method: Int, val preferred: Boolean)

    enum class Outcome { COMPLETE, TERMINAL, RETRY, WIRELESS_FALLBACK, DISPATCHED }

    enum class DispatchResult { DISPATCHED, DEFERRED, NOT_NEEDED }

    enum class UnlockResult { STILL_RUNNING, HANDLED, ORDINARY }

    private var generation = 0L
    private var request: Request? = null
    private var outcome: Outcome? = null

    @Synchronized
    fun begin(method: Int, preferred: Boolean): Request =
        Request(++generation, method, preferred).also {
            request = it
            outcome = null
        }

    @Synchronized
    fun running(id: Long? = null): Request? =
        request?.takeIf { outcome == null && (id == null || it.id == id) }

    @Synchronized
    fun finish(id: Long, result: Outcome): Boolean {
        if (running(id) == null) return false
        if (result == Outcome.COMPLETE) {
            request = null
        } else {
            outcome = result
        }
        return true
    }

    @Synchronized
    fun handleUnlock(unlocked: Boolean, dispatch: (Request, Outcome) -> DispatchResult): UnlockResult {
        val active = request ?: return UnlockResult.ORDINARY
        when (val result = outcome) {
            null -> return if (active.preferred) UnlockResult.STILL_RUNNING else UnlockResult.ORDINARY
            Outcome.RETRY, Outcome.WIRELESS_FALLBACK -> if (unlocked) {
                when (dispatch(active, result)) {
                    DispatchResult.DISPATCHED -> outcome = Outcome.DISPATCHED
                    // Keep the pending outcome when WorkManager is not ready yet so BOOT_COMPLETED
                    // can still hand off the continuation.
                    DispatchResult.DEFERRED -> Unit
                    DispatchResult.NOT_NEEDED -> {
                        request = null
                        outcome = null
                        return UnlockResult.ORDINARY
                    }
                }
            }
            Outcome.COMPLETE, Outcome.TERMINAL, Outcome.DISPATCHED -> Unit
        }
        return UnlockResult.HANDLED
    }

    @Synchronized
    fun cancel(): Long {
        request = null
        outcome = null
        return ++generation
    }

    @Synchronized
    fun isCurrent(id: Long): Boolean = generation == id

    @Synchronized
    fun wasDispatched(): Boolean = outcome == Outcome.DISPATCHED
}
