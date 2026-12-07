package com.dokar.quickjs

import com.dokar.quickjs.util.withLockSync
import kotlinx.coroutines.sync.Mutex
import kotlin.concurrent.Volatile

/**
 * One evaluation session, as far as waiting is concerned: what it cannot end before.
 *
 * @param session The session of the runtime, which is a class of its own on every platform.
 */
internal class EvaluationWaitNode(val session: Any) {
    /**
     * What the host functions of this session wait for at this moment: a
     * [RootEvaluationLock] for an evaluation of their own on another runtime, from the moment they
     * ask for it until it has ended, or the [EvaluationWaitNode] of the session they evaluate as a
     * part of. The same entry is in here once for every host function that waits for it.
     * Guarded by the lock of [EvaluationWaits].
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
 * What the evaluations of all runtimes wait for, kept so that none of them waits for itself.
 *
 * A runtime runs one root evaluation at a time, and an evaluation that a host function makes on
 * another runtime is a root evaluation there: it waits for the one that is under way. That one
 * may be waiting for the host function in turn. Three runtimes are not needed for it:
 *
 * - A evaluates on B, B on A and A on B again. The last one would wait for the first evaluation
 *   on B, which is waiting for it.
 * - An evaluation on A and one on B, started apart, each evaluate on the other's runtime. Each
 *   would wait for the other to end.
 *
 * So before a host function waits for a runtime, it is asked here whether the evaluation that
 * holds the runtime waits for the host function's own evaluation, directly or through others. If
 * it does, the new evaluation does not wait: it runs as a part of the holder, between the steps of
 * the holder's script, as an evaluation that a host function makes on its own runtime does. The
 * holder cannot end before it, so nothing is taken away from under it.
 *
 * The answer is per session, not per host function: a host function is also taken to be waited
 * for when the holder waits for another host function of the same evaluation. It then runs as a
 * part of the holder where it could have waited. That is never a wait without end.
 */
internal object EvaluationWaits {
    /** Only ever taken with `withLockSync`, for a few statements. */
    private val lock = Mutex()

    /**
     * To be called for a host function of [caller] before it waits for [root].
     *
     * Returns the holder of [root] when the holder waits for [caller]: the caller must then
     * evaluate as a part of the holder and not wait. Otherwise returns null, and the caller may
     * wait. Either way the wait is noted: [waitEnded] must be called with what was returned, or
     * with [root] when that was null, once the evaluation has ended or was given up.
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
