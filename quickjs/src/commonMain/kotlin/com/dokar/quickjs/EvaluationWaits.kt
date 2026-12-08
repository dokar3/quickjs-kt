package com.dokar.quickjs

import com.dokar.quickjs.util.withLockSync
import kotlinx.coroutines.sync.Mutex
import kotlin.concurrent.Volatile

/** One evaluation session in the wait graph. [session] is the platform's session object. */
internal class EvaluationWaitNode(val session: Any) {
    /**
     * What this session's host functions wait for: a [RootEvaluationLock], or the node they
     * evaluate as a part of. One entry per waiting call, guarded by the lock of [EvaluationWaits].
     */
    val waitsFor = ArrayList<Any>()
}

/** Who holds the lock on the root evaluations of one runtime. */
internal class RootEvaluationLock {
    /** The session of the root evaluation that is under way, set by that evaluation alone. */
    @Volatile
    var holder: EvaluationWaitNode? = null
}

/**
 * What the evaluations of all runtimes wait for, kept so that none of them waits for itself:
 * a host function that the holder of a runtime waits for evaluates there as a part of the
 * holder instead of waiting.
 *
 * The answer is per session, not per host function: a host function may run as a part of the
 * holder where it could have waited. That is never a wait without end.
 */
internal object EvaluationWaits {
    /** Only ever taken with `withLockSync`, for a few statements. */
    private val lock = Mutex()

    /**
     * Returns the holder of [root] if it waits for [caller], which must then join it; else null.
     * Call [waitEnded] afterwards with what was returned, or with [root] when that was null.
     */
    fun waitOrJoin(caller: EvaluationWaitNode, root: RootEvaluationLock): EvaluationWaitNode? {
        return lock.withLockSync {
            val holder = root.holder
            if (holder != null && waitsFor(holder, caller, ArrayList())) {
                caller.waitsFor += holder
                holder
            } else {
                caller.waitsFor += root
                null
            }
        }
    }

    /** Takes back what [waitOrJoin] noted for [caller]. */
    fun waitEnded(caller: EvaluationWaitNode, target: Any) {
        lock.withLockSync {
            val index = caller.waitsFor.indexOfFirst { it === target }
            if (index >= 0) caller.waitsFor.removeAt(index)
        }
    }

    /** Whether [from] waits for [target], directly or through other sessions. */
    private fun waitsFor(
        from: EvaluationWaitNode,
        target: EvaluationWaitNode,
        seen: ArrayList<EvaluationWaitNode>,
    ): Boolean {
        if (seen.any { it === from }) return false
        seen += from
        for (waitedFor in from.waitsFor) {
            val next = when (waitedFor) {
                is EvaluationWaitNode -> waitedFor
                is RootEvaluationLock -> waitedFor.holder
                else -> null
            } ?: continue
            if (next === target || waitsFor(next, target, seen)) return true
        }
        return false
    }
}
