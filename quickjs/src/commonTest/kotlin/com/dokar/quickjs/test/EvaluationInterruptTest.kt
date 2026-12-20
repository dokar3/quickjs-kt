package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EvaluationInterruptTest {
    @Test
    fun withTimeoutInterruptsInfiniteLoop() = runTest {
        withContext(Dispatchers.Default) {
            quickJs {
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(500) { evaluate<Unit>("while(true){}", "test.js") }
                }
                assertEquals(2, evaluate<Int>("1 + 1"))
            }
        }
    }

    @Test
    fun evaluationTimeoutInterruptsInfiniteLoop() = runTest {
        withContext(Dispatchers.Default) {
            quickJs {
                evaluationTimeoutMillis = 500
                assertEquals(
                    499500,
                    evaluate<Int>("let s = 0; for (let i = 0; i < 1000; i++) s += i; s")
                )
                assertFailsWith<QuickJsInterruptedException> {
                    evaluate<Unit>("while(true){}", "test.js")
                }
                assertEquals(2, evaluate<Int>("1 + 1"))
            }
        }
    }

    @Test
    fun evaluationTimeoutDoesNotCountAwaitedAsyncFunctions() = runTest {
        withContext(Dispatchers.Default) {
            quickJs {
                evaluationTimeoutMillis = 200
                asyncFunction("slow") { delay(500); "done" }
                assertEquals("done", evaluate<String>("await slow(); await slow()"))
                assertFailsWith<QuickJsInterruptedException> {
                    evaluate<Unit>("await slow(); while (true) {}")
                }
            }
        }
    }

    @Test
    fun cancellingCoroutineInterruptsInfiniteLoop() = runTest {
        withContext(Dispatchers.Default) {
            val quickJs = QuickJs.create(Dispatchers.Default)
            try {
                val started = CompletableDeferred<Unit>()
                quickJs.function("started") { started.complete(Unit) }
                val evalJob = launch(Dispatchers.Default) {
                    quickJs.evaluate<Unit>("started(); while(true){}", "test.js")
                }
                started.await()
                evalJob.cancel()
                withTimeout(5_000) { evalJob.join() }
                assertTrue(evalJob.isCancelled)
            } finally {
                quickJs.close()
            }
        }
    }

    @Test
    fun interruptEvaluationStopsInfiniteLoop() = runTest {
        withContext(Dispatchers.Default) {
            val quickJs = QuickJs.create(Dispatchers.Default)
            try {
                val started = CompletableDeferred<Unit>()
                quickJs.function("started") { started.complete(Unit) }
                val evalJob = launch(Dispatchers.Default) {
                    assertFailsWith<QuickJsInterruptedException> {
                        quickJs.evaluate<Unit>("started(); while(true){}", "test.js")
                    }
                }
                started.await()
                quickJs.interruptEvaluation()
                withTimeout(5_000) { evalJob.join() }
                assertEquals(2, quickJs.evaluate<Int>("1 + 1"))
            } finally {
                quickJs.close()
            }
        }
    }

    @Test
    fun interruptEvaluationWithNonStopJobQueuing() = runTest {
        withContext(Dispatchers.Default) {
            val jsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val quickJs = QuickJs.create(Dispatchers.Default)
            try {
                val started = CompletableDeferred<Unit>()
                quickJs.function("started") { started.complete(Unit) }
                val evalJob = jsScope.async {
                    assertFailsWith<QuickJsInterruptedException> {
                        quickJs.evaluate<Unit>(
                            """
                            function f() {
                                Promise.resolve().then(f);
                                while (true) {}
                            }
                            started();
                            f();
                            """.trimIndent()
                        )
                    }
                }
                started.await()
                quickJs.interruptEvaluation()
                withTimeout(5_000) { evalJob.await() }
                assertEquals(2, quickJs.evaluate<Int>("1 + 1"))
            } finally {
                // Skip potential dead blockings
                withTimeout(1_000) {
                    jsScope.async { quickJs.close() }.await()
                }
            }
        }
    }

    @Test
    fun interruptInsideSyncBindingCannotBeCaughtByJs() = runTest {
        withContext(Dispatchers.Default) {
            quickJs {
                function("interruptMe") { interruptEvaluation() }
                function("noop") {}
                assertFailsWith<QuickJsInterruptedException> {
                    evaluate<Unit>(
                        """
                        globalThis.caught = false;
                        try {
                            noop({ get a() { interruptMe(); return 1; } });
                        } catch (e) {
                            globalThis.caught = true;
                        }
                        """.trimIndent()
                    )
                }
                assertFalse(evaluate<Boolean>("globalThis.caught"))
            }
        }
    }

    @Test
    fun interruptAfterUnhandledRejectionThrowsInterruptedException() = runTest {
        withContext(Dispatchers.Default) {
            quickJs {
                function("fail") { throw IllegalStateException("boom") }
                function("interruptMe") { interruptEvaluation() }
                assertFailsWith<QuickJsInterruptedException> {
                    evaluate<Unit>(
                        """
                        Promise.resolve().then(() => fail());
                        Promise.resolve().then(() => { interruptMe(); while (true) {} });
                        """.trimIndent()
                    )
                }
            }
        }
    }

    @Test
    fun interruptLoopWithInnerAsyncInfiniteLoop() = runTest {
        withContext(Dispatchers.Default) {
            val jsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val quickJs = QuickJs.create(Dispatchers.Default)
            try {
                quickJs.evaluationTimeoutMillis = 100
                val evalJob = jsScope.async {
                    assertFailsWith<QuickJsInterruptedException> {
                        quickJs.evaluate<Unit>("while (true) { (async () => { while (true) {} })(); }")
                    }
                }
                withTimeout(1_000) { evalJob.await() }
            } finally {
                runCatching {
                    withTimeout(200) {
                        jsScope.async { quickJs.close() }.await()
                    }
                }
                jsScope.cancel()
            }
        }
    }

    @Test
    fun interruptDuringPromiseRejectionReasonConversion() = runTest {
        withContext(Dispatchers.Default) {
            quickJs {
                function("interruptMe") { interruptEvaluation() }
                assertFailsWith<QuickJsInterruptedException> {
                    evaluate<Unit>(
                        """
                        Promise.reject({ get x() { interruptMe(); while (true) {} } });
                        """.trimIndent()
                    )
                }
                assertEquals(2, evaluate<Int>("1 + 1"))
            }
        }
    }
}
