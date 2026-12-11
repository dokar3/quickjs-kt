package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class CloseFromAnotherThreadTest {
    @Test
    fun closeFromAnotherThreadEndsEvaluationsThatAwaitAsyncFunctions() = runTest(timeout = TIME_LIMIT) {
        withContext(Dispatchers.Default) {
            val evaluatingThread = newSingleThreadContext("evaluating")
            val closingThread = newSingleThreadContext("closing")
            var stuck: String? = null
            for (round in 0 until ROUNDS) {
                val quickJs = withContext(evaluatingThread) { QuickJs.create(evaluatingThread) }
                val begun = CompletableDeferred<Unit>()
                quickJs.asyncFunction("host") {
                    begun.complete(Unit)
                    7
                }

                val closing = CoroutineScope(closingThread).launch {
                    begun.await()
                    keepThreadFor(CLOSE_DELAY_STEP * round)
                    quickJs.close()
                }
                var failure: Throwable? = null
                val evaluating = CoroutineScope(evaluatingThread).launch {
                    try {
                        while (true) quickJs.evaluate<Any?>("await host()")
                    } catch (e: Throwable) {
                        if (!quickJs.isClosed) {
                            failure = e
                            closing.cancel()
                        }
                    }
                }

                val ended = withTimeoutOrNull(WAIT) {
                    closing.join()
                    evaluating.join()
                }
                if (ended == null) {
                    stuck = "In round $round of $ROUNDS: close() returned: ${closing.isCompleted}, " +
                            "the evaluations ended: ${evaluating.isCompleted}"
                    break
                }
                failure?.let {
                    evaluatingThread.close()
                    closingThread.close()
                    throw AssertionError("In round $round an evaluation failed before close(): $it", it)
                }
            }
            // Closing a stuck thread dispatcher would block indefinitely.
            if (stuck == null) {
                evaluatingThread.close()
                closingThread.close()
            }
            assertNull(stuck, "close() from another thread left the runtime stuck")
        }
    }

    private fun keepThreadFor(duration: Duration) {
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < duration) {
            // Busy-wait for sub-millisecond timing precision.
        }
    }

    private companion object {
        val TIME_LIMIT = 10.minutes
        val WAIT = 10.seconds
        const val ROUNDS = 1_000
        val CLOSE_DELAY_STEP = 3.microseconds
    }
}
