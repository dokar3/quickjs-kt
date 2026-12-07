package com.dokar.quickjs

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import platform.posix.free
import platform.posix.malloc
import quickjs.JSRuntime
import quickjs.qjs_free_value
import quickjs.qjs_get_global_object
import quickjs.qjs_new_array_buffer
import quickjs.qjs_set_property_str
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.TimeSource

/** How many runtimes the engine has freed. Every runtime of the test holds a buffer that tells. */
private val freedRuntimes = AtomicInt(0)

@OptIn(
    ExperimentalForeignApi::class,
    ExperimentalQuickJsApi::class,
    ExperimentalCoroutinesApi::class,
    DelicateCoroutinesApi::class,
)
class NativeCloseFreesRuntimeTest {
    /**
     * close() frees the context and the runtime, but the engine keeps both allocated for as long as
     * one value of the runtime is still referenced. A result that neither the evaluation nor
     * close() frees is such a value, and nothing shows it: the memory of the runtime just stays.
     */
    @Test
    fun closeAsAnEvaluationEndsFreesTheRuntime() = runTest {
        val rounds = 200
        freedRuntimes.value = 0
        val evaluations = AtomicInt(0)
        val evaluator = newSingleThreadContext("evaluator")
        val holder = newSingleThreadContext("holder")
        val closer = newSingleThreadContext("closer")
        try {
            withContext(evaluator) {
                repeat(rounds) { round ->
                    val quickJs = QuickJs.create(evaluator)
                    quickJs.tellWhenFreed()

                    // Evaluations that end one after the other
                    val evaluating = launch(evaluator) {
                        try {
                            while (true) {
                                quickJs.evaluate<Any?>("1 + 1")
                                evaluations.incrementAndGet()
                            }
                        } catch (e: Throwable) {
                            // Closed. An evaluation that fails before that fails the test
                            if (!quickJs.isClosed) throw e
                        }
                    }
                    // The engine is taken again and again, so that an evaluation that ends often
                    // has to wait for it. That gives close() the time to come in after the
                    // evaluation has ended and before it has cleaned up.
                    val holding = launch(holder) {
                        try {
                            // Not for ever: when an evaluation fails, the runtime is not closed,
                            // and this loop has to end for the failure to be reported
                            while (isActive) quickJs.withNativeContext { }
                        } catch (e: Throwable) {
                            // Closed
                            if (!quickJs.isClosed) throw e
                        }
                    }
                    val closing = launch(closer) {
                        // Keeps its thread: a delay is far too coarse for this
                        val wait = (500 + round % 7 * 250).microseconds
                        val mark = TimeSource.Monotonic.markNow()
                        while (mark.elapsedNow() < wait) continue
                        quickJs.close()
                    }
                    joinAll(evaluating, holding, closing)
                }
            }
        } finally {
            evaluator.close()
            holder.close()
            closer.close()
        }
        assertTrue(evaluations.value > 0, "No evaluation ended before its runtime was closed.")
        assertEquals(rounds, freedRuntimes.value, "runtimes freed, of the $rounds that were closed")
    }

    /** Gives the runtime a global buffer whose memory the engine hands back when it frees it. */
    private fun QuickJs.tellWhenFreed() = withNativeContext { native ->
        val context = native.context
        val buffer = qjs_new_array_buffer(
            ctx = context,
            buf = malloc(1.convert())!!.reinterpret<UByteVar>(),
            len = 1.convert(),
            free_func = staticCFunction { _: CPointer<JSRuntime>?, _: COpaquePointer?, memory: COpaquePointer? ->
                free(memory)
                freedRuntimes.incrementAndGet()
                Unit
            },
            opaque = null,
            is_shared = 0,
        )
        val global = qjs_get_global_object(context)
        qjs_set_property_str(context, global, "tellsWhenFreed", buffer)
        qjs_free_value(context, global)
    }
}
