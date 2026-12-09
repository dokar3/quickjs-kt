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
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.TimeSource

/** How many runtimes the engine has freed: each one of the test holds a buffer that tells. */
private val freedRuntimes = AtomicInt(0)

@OptIn(
    ExperimentalForeignApi::class,
    ExperimentalQuickJsApi::class,
    ExperimentalCoroutinesApi::class,
    DelicateCoroutinesApi::class,
)
class NativeCloseFreesRuntimeTest {
    // The engine keeps a closed runtime allocated while one of its values is not freed
    @Test
    fun closeAsAnEvaluationEndsFreesTheRuntime() = runTest {
        val rounds = 200
        freedRuntimes.value = 0
        val evaluator = newSingleThreadContext("evaluator")
        val holder = newSingleThreadContext("holder")
        val closer = newSingleThreadContext("closer")
        try {
            withContext(evaluator) {
                repeat(rounds) { round ->
                    val quickJs = QuickJs.create(evaluator)
                    quickJs.tellWhenFreed()

                    val evaluating = launch(evaluator) {
                        try {
                            while (true) quickJs.evaluate<Any?>("1 + 1")
                        } catch (e: Throwable) {
                            if (!quickJs.isClosed) throw e
                        }
                    }
                    // Takes the engine again and again, so that close() can come in after an
                    // evaluation has ended and before it has cleaned up
                    val holding = launch(holder) {
                        try {
                            while (isActive) quickJs.withNativeContext { }
                        } catch (e: Throwable) {
                            if (!quickJs.isClosed) throw e
                        }
                    }
                    val closing = launch(closer) {
                        // Keeps its thread: a delay is too coarse for this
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
