package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A call of an async function binding must leave nothing in the runtime once it is over, however
 * it ends: settled, abandoned with its evaluation, or refused for lack of memory.
 *
 * Each call used to keep its promise, both resolving functions and its result until the runtime
 * was closed, so a runtime with a memory limit ran out of memory after enough awaited calls.
 */
class AsyncFunctionMemoryTest {
    @Test
    fun settledCallsLeaveNothingBehind() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            asyncFunction("host") { "result of call ${it[0]}" }

            assertNothingLeftBehindByAwaiting("host")
        }
    }

    @Test
    fun settledCallsOfAnObjectFunctionLeaveNothingBehind() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            define("api") {
                asyncFunction("host") { "result of call ${it[0]}" }
            }

            assertNothingLeftBehindByAwaiting("api.host")
        }
    }

    @Test
    fun failedCallsLeaveNothingBehind() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            asyncFunction("host") { error("Call ${it[0]} failed") }

            suspend fun catchFailures(calls: Int): Int = evaluate(
                """
                await (async () => {
                    let caught = 0;
                    for (let i = 0; i < $calls; i++) {
                        try {
                            await host(i);
                        } catch (e) {
                            caught++;
                        }
                    }
                    return caught;
                })()
                """.trimIndent()
            )

            catchFailures(WARM_UP_CALLS)
            val before = footprint()
            assertEquals(FAILED_CALLS, catchFailures(FAILED_CALLS))
            assertNothingLeftBehind(before, footprint())
        }
    }

    @Test
    fun errorThatCannotBePassedToTheScriptFailsTheEvaluation() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            // Kotlin/Native has no name for the class of this error, and without the name it
            // cannot make the JavaScript error to reject the call with
            asyncFunction("fail") { throw object : RuntimeException("Unnamed") {} }
            asyncFunction("host") { "result" }

            suspend fun failWhileHolding() {
                val failure = assertFails {
                    withTimeout(WAIT_MILLIS) {
                        evaluate<Any?>(
                            """
                            await (async () => {
                                const held = 'h'.repeat($HELD_LENGTH);
                                await fail();
                                return held.length;
                            })()
                            """.trimIndent()
                        )
                    }
                }
                assertFalse(failure is TimeoutCancellationException, "The evaluation did not end")
            }

            repeat(WARM_UP_ROUNDS) { failWhileHolding() }
            val before = footprint()
            repeat(ROUNDS) { failWhileHolding() }
            val after = footprint()
            // Only what the waiting function held is looked for. The conversion that fails on
            // Kotlin/Native leaves the JavaScript error it started to build, a small object for
            // each failure: another defect, which the bound allows for
            assertTrue(
                after.heapSize - before.heapSize < HELD_LENGTH,
                "Heap size went from ${before.heapSize} to ${after.heapSize}",
            )
            assertEquals("result", withTimeout(WAIT_MILLIS) { evaluate<String>("await host()") })
        }
    }

    @Test
    fun callsAbandonedByCancellingTheCallerLeaveNothingBehind() = assertAbandonedCallsLeaveNothingBehind {
        it.cancel()
    }

    @Test
    fun callsAbandonedByAnInterruptLeaveNothingBehind() = assertAbandonedCallsLeaveNothingBehind {
        interruptEvaluation()
    }

    @Test
    fun callsAbandonedByAFailedEvaluationLeaveNothingBehind() {
        val failures = Channel<Unit>(Channel.UNLIMITED)
        assertAbandonedCallsLeaveNothingBehind(
            setUp = {
                asyncFunction("fail") {
                    failures.receive()
                    error("Failed")
                }
            },
            script = "fail(); await Promise.all([${pendingCalls()}])",
            abandon = { failures.send(Unit) },
        )
    }

    @Test
    fun callsThatNeverStartedLeaveNothingBehind() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            var started = 0
            asyncFunction("never") {
                started++
                awaitCancellation()
            }

            // The host functions run on the dispatcher of this test, and the script fails
            // before the test lets go of it: none of them gets to start
            suspend fun failWithPendingCalls() {
                assertFailsWith<QuickJsException> {
                    evaluate<Any?>("${pendingCalls()}; throw new Error('Failed')")
                }
            }

            // A call that was abandoned is released at the end of the first evaluation after
            // its job has ended, and these jobs end when the dispatcher of the test gets to them
            suspend fun releaseAbandonedCalls() {
                yield()
                assertEquals(2, evaluate<Int>("1 + 1"))
            }

            repeat(WARM_UP_ROUNDS) { failWithPendingCalls() }
            releaseAbandonedCalls()
            val before = footprint()
            repeat(ROUNDS) { failWithPendingCalls() }
            releaseAbandonedCalls()
            assertNothingLeftBehind(before, footprint())
            assertEquals(0, started)
        }
    }

    @Test
    fun resultsThatExhaustTheMemoryFailTheEvaluation() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            memoryLimit = MEMORY_LIMIT
            val result = "r".repeat(LARGE_RESULT_LENGTH)
            asyncFunction("large") { result }

            suspend fun keepResults(calls: Int): Int = evaluate(
                """
                await (async () => {
                    const kept = [];
                    for (let i = 0; i < $calls; i++) kept.push(await large());
                    return kept.length;
                })()
                """.trimIndent()
            )

            assertEquals(2, keepResults(2))
            val before = footprint()
            assertFailsWith<QuickJsException> {
                // A hang ends here: with nothing left to run, the test's virtual time moves on
                withTimeout(WAIT_MILLIS) { keepResults(LARGE_RESULTS) }
            }
            assertNothingLeftBehind(before, footprint())
            assertEquals(2, keepResults(2))
        }
    }

    @Test
    fun resultThatDoesNotFitInMemoryRejectsTheCall() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            // A small limit, for a result that is quick to make: it is larger than the limit
            memoryLimit = MEMORY_LIMIT / 4
            val result = "r".repeat(MEMORY_LIMIT.toInt() / 4 + LARGE_RESULT_LENGTH)
            asyncFunction("tooLarge") { result }
            asyncFunction("small") { "small" }

            suspend fun catchRejections(calls: Int): String = withTimeout(WAIT_MILLIS) {
                evaluate(
                    """
                    await (async () => {
                        let rejected = 0;
                        let other = '';
                        for (let i = 0; i < $calls; i++) {
                            // Not in the try: the call itself must return, with a promise
                            const call = tooLarge();
                            try {
                                await call;
                                other = other || 'a call returned';
                            } catch (e) {
                                // Rejected for the memory, and not for anything else
                                if (/out of memory/.test(String(e && e.message))) {
                                    rejected++;
                                } else {
                                    other = other || 'rejected with ' + String(e && e.message).slice(0, 200);
                                }
                            }
                        }
                        return rejected + ' rejected, ' + await small() + (other && ', ' + other);
                    })()
                    """.trimIndent()
                )
            }

            assertEquals("1 rejected, small", catchRejections(1))
            val before = footprint()
            assertEquals("$REJECTED_RESULTS rejected, small", catchRejections(REJECTED_RESULTS))
            assertNothingLeftBehind(before, footprint())
        }
    }

    @Test
    fun errorThatDoesNotFitInMemoryStillRejectsTheCall() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            memoryLimit = MEMORY_LIMIT / 4
            // The message alone is larger than the limit
            val message = "m\u0000" + "m".repeat(MEMORY_LIMIT.toInt() / 4 + LARGE_RESULT_LENGTH)
            asyncFunction("fails") { throw IllegalStateException(message) }
            asyncFunction("small") { "small" }

            // A call that is left pending keeps the script waiting. A hang ends here: with
            // nothing left to run, the test's virtual time moves on
            val caught = withTimeout(WAIT_MILLIS) {
                evaluate<String>(
                    """
                    await (async () => {
                        const call = fails();
                        try {
                            await call;
                            return 'the call returned';
                        } catch (e) {
                            return String(e && e.message).slice(0, 400) + ', ' + await small();
                        }
                    })()
                    """.trimIndent()
                )
            }

            // The error arrives with the beginning of its message, which does not end at a
            // zero character
            assertTrue(caught.startsWith("m\u0000mmm"), "The call was rejected with: $caught")
            assertTrue(
                "did not fit in the memory of the runtime" in caught,
                "The call was rejected with: $caught",
            )
            assertTrue(caught.endsWith(", small"), "The call was rejected with: $caught")
        }
    }

    @Test
    fun callWithoutMemoryForItsPromiseIsRefused() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            memoryLimit = MEMORY_LIMIT
            var started = 0
            asyncFunction("host") { started++ }

            val refused = withTimeout(WAIT_MILLIS) {
                evaluate<Int>(
                    """
                    await (async () => {
                        // Use the memory up, to the point where a call cannot get its promise
                        let chain = null;
                        try {
                            for (;;) chain = { next: chain };
                        } catch (e) {}
                        let refused = 0;
                        for (let i = 0; i < $REFUSED_CALLS; i++) {
                            try {
                                host();
                            } catch (e) {
                                refused++;
                            }
                        }
                        chain = null;
                        for (let i = 0; i < $CALLS_AFTER_REFUSAL; i++) await host();
                        return refused;
                    })()
                    """.trimIndent()
                )
            }

            assertTrue(refused > 0, "No call was refused, the memory was not used up")
            // A refused call must not start its host function
            assertEquals(REFUSED_CALLS - refused + CALLS_AFTER_REFUSAL, started)
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun lateResultOfAnAbandonedCallIsDropped() = runTest(timeout = TIME_LIMIT) {
        withContext(Dispatchers.Default) {
            val quickJs = QuickJs.create(Dispatchers.Default)
            try {
                val abandonedHostJob = CompletableDeferred<Job>()
                val finishAbandoned = CompletableDeferred<Unit>()
                quickJs.asyncFunction("abandoned") {
                    abandonedHostJob.complete(currentCoroutineContext().job)
                    // A host function that finishes its work no matter what
                    withContext(NonCancellable) { finishAbandoned.await() }
                    "abandoned"
                }
                val nextCallPending = CompletableDeferred<Unit>()
                val finishNext = CompletableDeferred<Unit>()
                quickJs.asyncFunction("next") {
                    nextCallPending.complete(Unit)
                    finishNext.await()
                    "next"
                }

                val abandoned = launch { quickJs.evaluate<Any?>("await abandoned()") }
                val hostJob = withTimeout(WAIT_MILLIS) { abandonedHostJob.await() }
                abandoned.cancel()
                withTimeout(WAIT_MILLIS) { abandoned.join() }

                // This call takes the place of the abandoned one
                val next = async { quickJs.evaluate<String>("await next()") }
                withTimeout(WAIT_MILLIS) { nextCallPending.await() }
                finishAbandoned.complete(Unit)
                withTimeout(WAIT_MILLIS) { hostJob.join() }
                finishNext.complete(Unit)
                assertEquals("next", withTimeout(WAIT_MILLIS) { next.await() })
            } finally {
                quickJs.close()
            }
        }
    }

    /** Awaits [function] many times in one evaluation and checks that the calls left nothing. */
    private suspend fun QuickJs.assertNothingLeftBehindByAwaiting(function: String) {
        suspend fun awaitCalls(calls: Int): Int = evaluate(
            """
            await (async () => {
                let length = 0;
                for (let i = 0; i < $calls; i++) length += (await $function(i)).length;
                return length;
            })()
            """.trimIndent()
        )

        awaitCalls(WARM_UP_CALLS)
        val before = footprint()
        assertEquals((0 until CALLS).sumOf { "result of call $it".length }, awaitCalls(CALLS))
        assertNothingLeftBehind(before, footprint())
    }

    /**
     * Runs many evaluations that wait for host functions which never return, each ended by
     * [abandon] once all its calls are waiting, and checks that the calls left nothing.
     */
    private fun assertAbandonedCallsLeaveNothingBehind(
        setUp: QuickJs.() -> Unit = {},
        script: String = "await Promise.all([${pendingCalls()}])",
        abandon: suspend QuickJs.(evaluation: Job) -> Unit,
    ) = runTest(timeout = TIME_LIMIT) {
        // On real threads: the caller, the script and the host functions run side by side
        withContext(Dispatchers.Default) {
            val quickJs = QuickJs.create(Dispatchers.Default)
            try {
                val waiting = Channel<Job>(Channel.UNLIMITED)
                quickJs.asyncFunction("never") {
                    waiting.send(currentCoroutineContext().job)
                    awaitCancellation()
                }
                quickJs.setUp()

                suspend fun abandonEvaluation() {
                    val evaluation = launch {
                        try {
                            quickJs.evaluate<Any?>(script)
                        } catch (_: Exception) {
                            // Every way of abandoning the evaluation makes it fail
                        }
                    }
                    val hostJobs = withTimeout(WAIT_MILLIS) {
                        List(PENDING_CALLS) { waiting.receive() }
                    }
                    quickJs.abandon(evaluation)
                    withTimeout(WAIT_MILLIS) { evaluation.join() }
                    // An abandoned call is released at the end of the first evaluation after
                    // its host function has ended
                    withTimeout(WAIT_MILLIS) { hostJobs.joinAll() }
                    assertEquals(2, quickJs.evaluate<Int>("1 + 1"))
                }

                repeat(WARM_UP_ROUNDS) { abandonEvaluation() }
                val before = quickJs.footprint()
                repeat(ROUNDS) { abandonEvaluation() }
                assertNothingLeftBehind(before, quickJs.footprint())
                assertEquals(2, quickJs.evaluate<Int>("1 + 1"))
            } finally {
                quickJs.close()
            }
        }
    }

    /** What the engine holds after a collection. */
    private class Footprint(val heapSize: Long, val objects: Long)

    private fun QuickJs.footprint(): Footprint {
        gc()
        return memoryUsage.let { Footprint(heapSize = it.mallocSize, objects = it.objCount) }
    }

    private fun assertNothingLeftBehind(before: Footprint, after: Footprint) {
        // The slack is for what the engine keeps for itself. It does not depend on the number
        // of calls: one object kept per hundred calls is more than it allows
        assertTrue(
            after.objects - before.objects <= OBJECT_SLACK,
            "Live objects went from ${before.objects} to ${after.objects}",
        )
        assertTrue(
            after.heapSize - before.heapSize <= HEAP_SLACK,
            "Heap size went from ${before.heapSize} to ${after.heapSize}",
        )
    }

    private companion object {
        /** For a whole test. Generous: Kotlin/Native runs these tests as a debug binary. */
        val TIME_LIMIT = 10.minutes

        /** For a single wait, so that a hang fails the test instead of hanging the build. */
        const val WAIT_MILLIS = 60_000L

        const val CALLS = 20_000
        const val WARM_UP_CALLS = 100

        /** Fewer: Kotlin/Native takes long to read the stack trace of each failure. */
        const val FAILED_CALLS = 1_000

        const val ROUNDS = 300
        const val WARM_UP_ROUNDS = 5
        const val PENDING_CALLS = 8
        const val HELD_LENGTH = 1024 * 1024

        const val MEMORY_LIMIT = 4L * 1024 * 1024
        const val LARGE_RESULT_LENGTH = 256 * 1024
        const val LARGE_RESULTS = 1_000
        const val REJECTED_RESULTS = 5
        const val REFUSED_CALLS = 100
        const val CALLS_AFTER_REFUSAL = 10

        const val OBJECT_SLACK = 16L
        const val HEAP_SLACK = 64L * 1024

        fun pendingCalls(): String = List(PENDING_CALLS) { "never()" }.joinToString()
    }
}
