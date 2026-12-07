package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * An evaluation that a host function makes on the runtime that called it belongs to the
 * evaluation that called the host function: its time limit and its cancellation are what stop it.
 * When that evaluation has ended, its host functions are cancelled. One that takes no notice and
 * evaluates all the same used to be let in: its script ran with no time limit and with nothing to
 * cancel it, and held the runtime against the next evaluation, which then failed in its place.
 */
class EvaluationAfterItsRequestEndedTest {
    @Test
    fun evaluationOfAHostFunctionIsRefusedOnceItsRequestHasEnded() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        val laterStarted = CompletableDeferred<Unit>()
        val requestEnded = CompletableDeferred<Unit>()
        val laterEvaluation = CompletableDeferred<Result<Any?>>()
        try {
            quickJs.asyncFunction("later") {
                // The end of the request cancels this call. It goes on all the same, as code does
                // that takes no notice of being cancelled.
                withContext(NonCancellable) {
                    laterStarted.complete(Unit)
                    requestEnded.await()
                    laterEvaluation.complete(
                        runCatching { quickJs.evaluate<Any?>("globalThis.ranAfterItsRequest = true; 1 + 1") }
                    )
                }
                null
            }

            // The request fails once the host function is under way: a host function that is
            // cancelled before it has started never runs at all.
            quickJs.asyncFunction("laterHasStarted") { laterStarted.await() }

            assertFails {
                quickJs.evaluate<Any?>("later(); await laterHasStarted(); throw new Error('the request fails')")
            }
            requestEnded.complete(Unit)

            val later = laterEvaluation.await()
            assertTrue(
                later.exceptionOrNull() is CancellationException,
                "the evaluation of the host function ended with $later",
            )
            assertEquals(false, quickJs.evaluate<Boolean>("globalThis.ranAfterItsRequest === true"))
            assertEquals(2, quickJs.evaluate<Int>("1 + 1"))
        } finally {
            requestEnded.complete(Unit)
            quickJs.close()
        }
    }
}
