package com.dokar.quickjs

import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An interrupt sets the stack limit of the runtime to 1 byte, and the clean-up after the
 * evaluation restores it. The evaluation used to decide whether there was anything to clean up
 * before it waited for the runtime. A script that one of its host functions was still running
 * could be interrupted during that wait, and then nothing restored the limit: every later
 * evaluation failed with "stack overflow".
 *
 * The order of events is forced here. The host function evaluates on a thread of its own and takes
 * the runtime twice: to load modules, then to run its script. The request takes it three times: to
 * run its script, to run the queued jobs, to read its result. This is the order:
 *
 * 1. The request, running its queued jobs, adds a module that takes a while to load, lets the
 *    host function go and keeps the runtime until the host function has asked for it.
 * 2. The host function loads the module. The request asks for the runtime meanwhile.
 * 3. The request reads its result and keeps the runtime while it does, until the host function
 *    has asked for it again.
 * 4. The host function runs its script. The request has failed and has only its clean-up left,
 *    for which it waits. Its time limit ends the script of the host function.
 */
class StackLimitAfterInterruptJvmTest {
    @Test
    fun stackLimitIsRestoredWhenAScriptIsInterruptedWhileItsRequestEnds() = runBlocking {
        val hostCalls = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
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
                Thread.sleep(HOLD_MILLIS)
                null
            }
            // Called from a getter of the result, which is read more than once
            val kept = AtomicBoolean(false)
            quickJs.function("keepRuntime") {
                if (kept.compareAndSet(false, true)) Thread.sleep(HOLD_MILLIS)
                null
            }

            val request = runCatching {
                quickJs.evaluate<Any?>(
                    """
                        nested();
                        Promise.resolve().then(() => { letNestedAsk(); throw new Error('the request fails'); });
                        ({ get result() { keepRuntime(); return 1; } })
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

    private companion object {
        /** Long enough for the request to get to its clean-up, short enough for a test. */
        const val TIME_LIMIT_MILLIS = 1_000L

        const val HOLD_MILLIS = 150L

        /** Takes 50 ms to load, in which the request gets to ask for the runtime. */
        const val SLOW_MODULE = "const end = Date.now() + 50; while (Date.now() < end) {} export const loaded = true;"

        /** Ends by itself after 5 seconds, should no interrupt come. */
        const val BUSY = "(function () { const end = Date.now() + 5000; while (Date.now() < end) {} })()"
    }
}
