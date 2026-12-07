package com.dokar.quickjs

import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * An interrupt sets the stack limit of the runtime to 1 byte, and the clean-up after the
 * evaluation restores it. The evaluation used to decide whether there was anything to clean up
 * before it waited for the runtime. A script that one of its host functions was still running
 * could be interrupted during that wait, and then nothing restored the limit: every later
 * evaluation failed with "stack overflow".
 *
 * The order of events is forced here. The host function evaluates on a thread of its own and takes
 * the runtime twice: to load modules, then to run its script. The request takes it twice as well:
 * to run its script, then to run the queued jobs. This is the order:
 *
 * 1. The request, running its script, adds a module that takes a while to load, lets the host
 *    function go and keeps the runtime until the host function has asked for it.
 * 2. The host function loads the module. The request asks for the runtime meanwhile.
 * 3. The request runs its queued jobs and keeps the runtime while it does, until the host
 *    function has asked for it again.
 * 4. The host function runs its script. The request has failed and has only its clean-up left,
 *    for which it waits. Its time limit ends the script of the host function.
 */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
class NativeStackLimitAfterInterruptTest {
    @Test
    fun stackLimitIsRestoredWhenAScriptIsInterruptedWhileItsRequestEnds() = runBlocking {
        val hostCalls = newSingleThreadContext("host-calls")
        val quickJs = QuickJs.create(hostCalls)
        val go = CompletableDeferred<Unit>()
        try {
            quickJs.evaluationTimeoutMillis = TIME_LIMIT_MILLIS

            val nestedEnded = CompletableDeferred<Result<Any?>>()
            quickJs.asyncFunction("nested") {
                // The end of the request cancels this call, and must not keep it from evaluating
                withContext(NonCancellable) {
                    go.await()
                    nestedEnded.complete(runCatching { quickJs.evaluate<Any?>(BUSY) })
                }
                null
            }
            quickJs.function("letNestedAsk") {
                quickJs.addModule("slow", SLOW_MODULE)
                go.complete(Unit)
                keepThread(HOLD)
                null
            }
            quickJs.function("keepRuntime") {
                keepThread(HOLD)
                null
            }

            val request = runCatching {
                quickJs.evaluate<Any?>(
                    """
                        nested();
                        letNestedAsk();
                        Promise.resolve().then(() => { keepRuntime(); throw new Error('the request fails'); });
                        1
                    """.trimIndent()
                )
            }
            assertTrue(request.isFailure, "the request ended with ${request.getOrNull()}")
            val nested = withTimeout(10_000) { nestedEnded.await() }
            assertTrue(
                nested.exceptionOrNull() is QuickJsException,
                "the script of the host function was not interrupted: $nested",
            )

            assertEquals(2, quickJs.evaluate<Int>("1 + 1"))
        } finally {
            go.complete(Unit)
            quickJs.close()
            hostCalls.close()
        }
    }

    private fun keepThread(time: Duration) {
        val mark = TimeSource.Monotonic.markNow()
        while (mark.elapsedNow() < time) continue
    }

    private companion object {
        /** Long enough for the request to get to its clean-up, short enough for a test. */
        const val TIME_LIMIT_MILLIS = 1_000L

        val HOLD = 150.milliseconds

        /** Takes 50 ms to load, in which the request gets to ask for the runtime. */
        const val SLOW_MODULE = "const end = Date.now() + 50; while (Date.now() < end) {} export const loaded = true;"

        /** Ends by itself after 5 seconds, should no interrupt come. */
        const val BUSY = "(function () { const end = Date.now() + 5000; while (Date.now() < end) {} })()"
    }
}
