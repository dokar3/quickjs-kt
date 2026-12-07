package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * An async function of one runtime may evaluate a script on another runtime, and both may share
 * one thread. That evaluation is an evaluation of its own: cancelling the caller stops it and its
 * async functions, its time limit applies, and its unhandled rejections are its own failures.
 *
 * It used to be taken for a nested evaluation of the first runtime, because the mark that an
 * evaluation leaves in the coroutine context was not asked which runtime it belongs to. None of
 * the above held then.
 *
 * An evaluation of its own waits for the one that is under way on its runtime. Where that one is
 * waiting for it in turn, it runs as a part of that one instead: no evaluation waits for itself.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class EvaluationNestedInAnotherRuntimeTest {
    @Test
    fun cancellingTheCallerCancelsTheAsyncFunctionsOfTheOtherRuntime() = onOneThread { thread, outer, inner ->
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        inner.asyncFunction("wait") {
            started.complete(Unit)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                cancelled.complete(Unit)
                throw e
            }
        }
        outer.asyncFunction("nested") { inner.evaluate<Any?>("await wait()") }

        val request = CoroutineScope(thread).launch {
            try {
                outer.evaluate<Any?>("await nested()")
            } catch (_: Throwable) {
                // Cancelled
            }
        }
        withTimeout(WAIT) { started.await() }
        request.cancel()
        withTimeout(WAIT) { request.join() }

        assertNotNull(
            withTimeoutOrNull(WAIT) { cancelled.await() },
            "The async function of the other runtime was not cancelled with the caller",
        )
        // Nothing of the cancelled evaluation is left to run in the next one
        assertEquals(2, withTimeout(WAIT) { withContext(thread) { inner.evaluate<Int>("1 + 1") } })
    }

    @Test
    fun cancellingTheCallerInterruptsABusyScriptOfTheOtherRuntime() = onOneThread { thread, outer, inner ->
        val running = CompletableDeferred<Unit>()
        inner.function("running") { running.complete(Unit) }
        outer.asyncFunction("nested") { inner.evaluate<Any?>(busyScript()) }

        val request = CoroutineScope(thread).launch {
            try {
                outer.evaluate<Any?>("await nested()")
            } catch (_: Throwable) {
                // Cancelled
            }
        }
        withTimeout(WAIT) { running.await() }
        val cancelledAt = TimeSource.Monotonic.markNow()
        request.cancel()
        withTimeout(WAIT) { request.join() }

        val took = cancelledAt.elapsedNow()
        assertTrue(took < BUSY / 2, "The busy script ran on for $took after its caller was cancelled")
        assertEquals(2, withTimeout(WAIT) { withContext(thread) { inner.evaluate<Int>("1 + 1") } })
    }

    @Test
    fun timeLimitOfTheOtherRuntimeApplies() = onOneThread { thread, outer, inner ->
        inner.evaluationTimeoutMillis = 200
        var ran = false
        inner.function("running") { ran = true }
        outer.asyncFunction("nested") {
            try {
                inner.evaluate<Any?>(busyScript())
                "returned"
            } catch (_: QuickJsInterruptedException) {
                // Any other failure fails the async function, and the test with it
                "stopped"
            }
        }

        val started = TimeSource.Monotonic.markNow()
        val result = withTimeout(WAIT) { withContext(thread) { outer.evaluate<String>("await nested()") } }

        assertEquals("stopped", result)
        assertTrue(ran, "The script was stopped before it ran")
        val took = started.elapsedNow()
        assertTrue(took < BUSY / 2, "The busy script ran for $took under a time limit of 200 ms")
    }

    @Test
    fun unhandledRejectionFailsTheEvaluationThatLeftIt() = onOneThread { thread, outer, inner ->
        outer.asyncFunction("nested") {
            try {
                "returned " + inner.evaluate<Any?>("Promise.reject(new Error('Rejected in the other runtime')); 5")
            } catch (e: QuickJsException) {
                "failed: " + e.message?.lineSequence()?.firstOrNull()
            }
        }

        val result = withTimeout(WAIT) { withContext(thread) { outer.evaluate<String>("await nested()") } }

        assertEquals("failed: Error: Rejected in the other runtime", result)
    }

    @Test
    fun asyncFunctionOfTheOtherRuntimeCanEvaluateOnTheFirst() = onOneThread { thread, outer, inner ->
        // The evaluation on the first runtime is nested in the one that is under way there. It
        // must be found to be: an evaluation of its own would wait for that one to end, for ever
        inner.asyncFunction("back") { outer.evaluate<Int>("20 + 1") }
        outer.asyncFunction("nested") { inner.evaluate<Int>("await back()") }

        assertEquals(21, withTimeout(WAIT) { withContext(thread) { outer.evaluate<Int>("await nested()") } })
    }

    @Test
    fun evaluationCanGoBackAndForthBetweenTheRuntimes() = onOneThread { thread, outer, inner ->
        // outer -> inner -> outer -> inner. The last evaluation finds the first evaluation on the
        // inner runtime under way, which is waiting for it: it must run as a part of that one
        outer.asyncFunction("nested") { inner.evaluate<Int>("await back()") }
        inner.asyncFunction("back") { outer.evaluate<Int>("await again()") }
        outer.asyncFunction("again") { inner.evaluate<Int>("20 + 1") }

        assertEquals(21, withTimeout(WAIT) { withContext(thread) { outer.evaluate<Int>("await nested()") } })
        assertEquals(2, withTimeout(WAIT) { withContext(thread) { inner.evaluate<Int>("1 + 1") } })
        assertEquals(2, withTimeout(WAIT) { withContext(thread) { outer.evaluate<Int>("1 + 1") } })
    }

    @Test
    fun evaluationsThatEachEvaluateOnTheOtherRuntimeBothEnd() = onOneThread { thread, outer, inner ->
        // Two evaluations that were started apart, one on each runtime. Each has its runtime
        // when its async function asks for the other one: neither may wait for the other to end
        val outerUnderWay = CompletableDeferred<Unit>()
        val innerUnderWay = CompletableDeferred<Unit>()
        outer.asyncFunction("toInner") {
            outerUnderWay.complete(Unit)
            innerUnderWay.await()
            inner.evaluate<Int>("1 + 1")
        }
        inner.asyncFunction("toOuter") {
            innerUnderWay.complete(Unit)
            outerUnderWay.await()
            outer.evaluate<Int>("2 + 2")
        }

        val onOuter = CoroutineScope(thread).async { outer.evaluate<Int>("await toInner()") }
        val onInner = CoroutineScope(thread).async { inner.evaluate<Int>("await toOuter()") }

        assertEquals(2, withTimeout(WAIT) { onOuter.await() })
        assertEquals(4, withTimeout(WAIT) { onInner.await() })
        assertEquals(2, withTimeout(WAIT) { withContext(thread) { inner.evaluate<Int>("1 + 1") } })
        assertEquals(2, withTimeout(WAIT) { withContext(thread) { outer.evaluate<Int>("1 + 1") } })
    }

    @Test
    fun asyncFunctionCanEvaluateOnTheOtherRuntimeAfterItsOwnEvaluationEnded() = onOneThread { thread, outer, inner ->
        // What ended is the evaluation on the first runtime. It is refused another evaluation
        // there, but the other runtime has nothing to do with it
        val entered = CompletableDeferred<Unit>()
        val callerEnded = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Result<Int>>()
        outer.asyncFunction("late") {
            withContext(NonCancellable) {
                entered.complete(Unit)
                callerEnded.await()
                late.complete(runCatching { inner.evaluate<Int>("1 + 1") })
            }
        }

        val request = CoroutineScope(thread).launch {
            try {
                outer.evaluate<Any?>("await late()")
            } catch (_: Throwable) {
                // Cancelled
            }
        }
        withTimeout(WAIT) { entered.await() }
        request.cancel()
        withTimeout(WAIT) { request.join() }
        callerEnded.complete(Unit)

        assertEquals(2, withTimeout(WAIT) { late.await() }.getOrThrow())
    }

    @Test
    fun failureOfTheOtherRuntimeReachesTheScriptOfTheFirst() = onOneThread { thread, outer, inner ->
        outer.asyncFunction("nested") { inner.evaluate<Any?>("throw new Error('Failed in the other runtime')") }

        val failure = assertFailsWith<QuickJsException> {
            withTimeout(WAIT) { withContext(thread) { outer.evaluate<Any?>("await nested()") } }
        }
        assertTrue(
            failure.message.orEmpty().contains("Failed in the other runtime"),
            "The failure was: ${failure.message}",
        )
        assertEquals(2, withTimeout(WAIT) { withContext(thread) { inner.evaluate<Int>("1 + 1") } })
        assertEquals(2, withTimeout(WAIT) { withContext(thread) { outer.evaluate<Int>("1 + 1") } })
    }

    /**
     * Runs [block] with two runtimes whose scripts and async functions all run on one thread,
     * which is how an application that keeps a second runtime for requests made by its host
     * functions uses them. The test itself waits on other threads and in real time.
     */
    private fun onOneThread(
        block: suspend (thread: CoroutineDispatcher, outer: QuickJs, inner: QuickJs) -> Unit,
    ) = runTest(timeout = TIME_LIMIT) {
        withContext(Dispatchers.Default) {
            val thread = newSingleThreadContext("runtimes")
            val outer = withContext(thread) { QuickJs.create(thread) }
            val inner = withContext(thread) { QuickJs.create(thread) }
            try {
                block(thread, outer, inner)
            } finally {
                // After a failure too, so that a test that failed leaves no runtime and no
                // thread behind. Not without an end: a failure may have left the thread busy or
                // stuck, and closing waits for it
                val closing = CoroutineScope(thread).launch {
                    inner.close()
                    outer.close()
                }
                val closed = withContext(NonCancellable) { withTimeoutOrNull(WAIT) { closing.join() } }
                if (closed != null) thread.close()
            }
        }
    }

    /** A script that says it runs and then keeps the thread for [BUSY], unless it is stopped. */
    private fun busyScript(): String =
        "running(); const end = Date.now() + ${BUSY.inWholeMilliseconds}; while (Date.now() < end) {} 1"

    private companion object {
        /** For a whole test. Generous: Kotlin/Native runs these tests as a debug binary. */
        val TIME_LIMIT = 5.minutes

        /** For a single wait, so that a hang fails the test instead of hanging the build. */
        val WAIT = 20.seconds

        /** How long the busy script runs if nothing stops it. */
        val BUSY = 6.seconds
    }
}
