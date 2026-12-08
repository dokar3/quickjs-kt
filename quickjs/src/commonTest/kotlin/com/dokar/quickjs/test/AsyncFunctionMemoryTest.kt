package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Async function bindings whose result or error does not fit in the memory of the runtime. */
class AsyncFunctionMemoryTest {
    @Test
    fun resultThatDoesNotFitInMemoryRejectsTheCall() = runTest(timeout = TIME_LIMIT) {
        quickJs {
            memoryLimit = MEMORY_LIMIT
            // Larger than the limit
            val result = "r".repeat(MEMORY_LIMIT.toInt() + LARGE_RESULT_LENGTH)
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
            memoryLimit = MEMORY_LIMIT
            // The message alone is larger than the limit
            val message = "m\u0000" + "m".repeat(MEMORY_LIMIT.toInt() + LARGE_RESULT_LENGTH)
            asyncFunction("fails") { throw IllegalStateException(message) }
            asyncFunction("small") { "small" }

            // A call that is left pending keeps the script waiting: the timeout ends it, as
            // the test's virtual time moves on when nothing is left to run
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

            // The beginning of the message arrives, and it does not end at a zero character
            assertTrue(caught.startsWith("m\u0000mmm"), "The call was rejected with: $caught")
            assertTrue(
                "did not fit in the memory of the runtime" in caught,
                "The call was rejected with: $caught",
            )
            assertTrue(caught.endsWith(", small"), "The call was rejected with: $caught")
        }
    }

    /** What the engine holds after a collection. */
    private class Footprint(val heapSize: Long, val objects: Long)

    private fun QuickJs.footprint(): Footprint {
        gc()
        return memoryUsage.let { Footprint(heapSize = it.mallocSize, objects = it.objCount) }
    }

    private fun assertNothingLeftBehind(before: Footprint, after: Footprint) {
        // The slack is for what the engine keeps for itself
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
        val TIME_LIMIT = 2.minutes

        /** For a single wait, so that a hang fails the test instead of hanging the build. */
        const val WAIT_MILLIS = 60_000L

        /** Small, so that a result larger than it is quick to make. */
        const val MEMORY_LIMIT = 1L * 1024 * 1024
        const val LARGE_RESULT_LENGTH = 256 * 1024
        const val REJECTED_RESULTS = 5

        const val OBJECT_SLACK = 16L
        const val HEAP_SLACK = 64L * 1024
    }
}
