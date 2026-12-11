package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class EvaluationAfterItsRequestEndedTest {
    @Test
    fun evaluationOfAHostFunctionIsRefusedOnceItsRequestHasEnded() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        val laterStarted = CompletableDeferred<Unit>()
        val requestEnded = CompletableDeferred<Unit>()
        val laterEvaluation = CompletableDeferred<Result<Any?>>()
        try {
            quickJs.asyncFunction("later") {
                // Keep running after cancellation to simulate non-cooperative host code.
                withContext(NonCancellable) {
                    laterStarted.complete(Unit)
                    requestEnded.await()
                    laterEvaluation.complete(
                        runCatching { quickJs.evaluate<Any?>("globalThis.ranAfterItsRequest = true; 1 + 1") }
                    )
                }
                null
            }

            quickJs.asyncFunction("laterHasStarted") { laterStarted.await() }

            val requestError = assertFailsWith<QuickJsException> {
                quickJs.evaluate<Any?>("later(); await laterHasStarted(); throw new Error('the request fails')")
            }
            assertEquals("Error: the request fails", requestError.message?.substringBefore('\n'))
            requestEnded.complete(Unit)

            val later = laterEvaluation.await()
            assertIs<CancellationException>(later.exceptionOrNull())
            assertEquals(false, quickJs.evaluate<Boolean>("globalThis.ranAfterItsRequest === true"))
            assertEquals(2, quickJs.evaluate<Int>("1 + 1"))
        } finally {
            requestEnded.complete(Unit)
            quickJs.close()
        }
    }
}
