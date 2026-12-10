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

/** close() from another thread while evaluations that await an async function are under way. */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class CloseFromAnotherThreadTest {
    @Test
    fun closeFromAnotherThreadEndsEvaluationsThatAwaitAsyncFunctions() = runTest(timeout = TIME_LIMIT) {
        // On real threads and in real time: the test is about what two threads do to each other
        withContext(Dispatchers.Default) {
            val evaluatingThread = newSingleThreadContext("evaluating")
            val closingThread = newSingleThreadContext("closing")
            var stuck: String? = null
            for (round in 0 until ROUNDS) {
                val quickJs = withContext(evaluatingThread) { QuickJs.create(evaluatingThread) }
                // close() waits for an evaluation to get as far as its async function: a round
                // in which the runtime is closed before anything runs on it shows nothing
                val begun = CompletableDeferred<Unit>()
                quickJs.asyncFunction("host") {
                    begun.complete(Unit)
                    7
                }

                val closing = CoroutineScope(closingThread).launch {
                    begun.await()
                    // The moment of close() walks through the evaluations, a little later each round
                    keepThreadFor(CLOSE_DELAY_STEP * round)
                    quickJs.close()
                }
                var failure: Throwable? = null
                val evaluating = CoroutineScope(evaluatingThread).launch {
                    try {
                        while (true) quickJs.evaluate<Any?>("await host()")
                    } catch (e: Throwable) {
                        // The runtime was closed: every way an evaluation ends then is right. An
                        // evaluation that fails before that is not what this round is about
                        if (!quickJs.isClosed) {
                            failure = e
                            // close() waits for an evaluation to get to its async function, and
                            // none will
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
                    // Nothing is stuck: both have ended
                    evaluatingThread.close()
                    closingThread.close()
                    throw AssertionError("In round $round an evaluation failed before close(): $it", it)
                }
            }
            // Threads that are stuck are left alone: closing them would wait for them
            if (stuck == null) {
                evaluatingThread.close()
                closingThread.close()
            }
            assertNull(stuck, "close() from another thread left the runtime stuck")
        }
    }

    /** Waits without giving the thread up, so that the wait is as long as asked and no longer. */
    private fun keepThreadFor(duration: Duration) {
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < duration) {
            // Spin
        }
    }

    private companion object {
        val TIME_LIMIT = 10.minutes

        /** For one round, so that a round that is stuck fails the test instead of hanging the build. */
        val WAIT = 10.seconds

        const val ROUNDS = 1_000
        val CLOSE_DELAY_STEP = 3.microseconds
    }
}
