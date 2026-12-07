package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * An interrupt sets the stack limit of the runtime to 1 byte, and the clean-up after the
 * evaluation restores it. Here the script that is interrupted is not the one of the request but
 * one that a host function of the request runs on a thread of its own, and the interrupt is the
 * time limit of the request. The request finds out that it was interrupted only afterwards, and
 * has to restore the limit all the same: otherwise every later evaluation fails with
 * "stack overflow".
 *
 * No order of events is forced with waits. The script of the host function says that it runs
 * before it gets busy, and the test asserts that it did.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class StackLimitAfterInterruptTest {
    @Test
    fun stackLimitIsRestoredWhenTheTimeLimitStopsAScriptOfAHostFunction() = runTest(timeout = TIME_LIMIT) {
        withContext(Dispatchers.Default) {
            val hostCalls = newSingleThreadContext("host calls")
            val quickJs = QuickJs.create(hostCalls)
            var returned = false
            try {
                quickJs.evaluationTimeoutMillis = REQUEST_TIME_LIMIT.inWholeMilliseconds

                val busyStarted = CompletableDeferred<Unit>()
                quickJs.function("busyStarted") { busyStarted.complete(Unit) }
                val nestedEnded = CompletableDeferred<Result<Any?>>()
                quickJs.asyncFunction("nested") {
                    // The end of the request cancels this call. The outcome is wanted all the same
                    withContext(NonCancellable) {
                        nestedEnded.complete(runCatching { quickJs.evaluate<Any?>(BUSY_SCRIPT) })
                    }
                    null
                }

                val started = TimeSource.Monotonic.markNow()
                val request = runCatching { quickJs.evaluate<Any?>("await nested()") }
                val nested = withTimeout(WAIT) { nestedEnded.await() }
                val took = started.elapsedNow()
                // Both have returned: the runtime is idle, whatever is found below
                returned = true

                assertTrue(busyStarted.isCompleted, "The script of the host function never ran: $nested")
                assertTrue(
                    nested.exceptionOrNull() is QuickJsException,
                    "The script of the host function was not interrupted: $nested",
                )
                assertTrue(took < BUSY / 2, "The script of the host function ran for $took")
                assertTrue(
                    request.exceptionOrNull() is QuickJsException,
                    "The request was not ended by its time limit: $request",
                )

                assertEquals(2, quickJs.evaluate<Int>("1 + 1"))
            } finally {
                // A wait that ran out may have left the runtime busy: closing would wait
                if (returned) {
                    quickJs.close()
                    hostCalls.close()
                }
            }
        }
    }

    private companion object {
        /** For the whole test. Generous: Kotlin/Native runs it as a debug binary. */
        val TIME_LIMIT = 2.minutes

        /** For a single wait, so that a hang fails the test instead of hanging the build. */
        val WAIT = 30.seconds

        /** Long enough for the host function to get to its script on a slow machine. */
        val REQUEST_TIME_LIMIT = 2.seconds

        /** How long the script of the host function runs if nothing stops it. */
        val BUSY = 20.seconds

        val BUSY_SCRIPT =
            "busyStarted(); (function () { const end = Date.now() + ${BUSY.inWholeMilliseconds}; while (Date.now() < end) {} })()"
    }
}
