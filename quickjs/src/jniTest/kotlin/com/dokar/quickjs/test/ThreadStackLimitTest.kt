package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ThreadStackLimitTest {
    private val depthScript = """
        (function () {
            let depth = 0;
            function recurse() { depth++; recurse(); }
            try { recurse(); } catch (e) {}
            return depth;
        })()
    """.trimIndent()

    @Test
    fun recursionFailsOnAThreadWithLessStackThanTheLimit() {
        // The default limit (1 MB) is the whole stack of this thread
        val thread = Executors.newSingleThreadExecutor { Thread(null, it, "1mb-stack", 1024 * 1024L) }
        thread.asCoroutineDispatcher().use { dispatcher ->
            val error = runBlocking(dispatcher) {
                quickJs(jobDispatcher = dispatcher) {
                    assertFailsWith<QuickJsException> { evaluate<Any?>("function r() { return r() } r()") }
                }
            }
            assertEquals("InternalError: stack overflow", error.message?.substringBefore('\n'))
        }
    }

    @Test
    fun largerReservedStackSizeReducesAllowedRecursionDepth() {
        val thread = Executors.newSingleThreadExecutor { Thread(null, it, "1mb-stack-reserve", 1024 * 1024L) }
        thread.asCoroutineDispatcher().use { dispatcher ->
            val (defaultDepth, largerReserveDepth) = runBlocking(dispatcher) {
                quickJs(jobDispatcher = dispatcher) {
                    val withDefault = evaluate<Int>(depthScript)
                    reservedStackSize = 512 * 1024L
                    val withLargerReserve = evaluate<Int>(depthScript)
                    withDefault to withLargerReserve
                }
            }
            assertTrue(
                largerReserveDepth < defaultDepth,
                "Expected larger reserve depth ($largerReserveDepth) < default reserve depth ($defaultDepth)",
            )
        }
    }

    @Test
    fun nestedConversionStillFailsWhenReservedStackSizeIsZero() {
        val thread = Executors.newSingleThreadExecutor { Thread(null, it, "1mb-stack-zero-reserve", 1024 * 1024L) }
        thread.asCoroutineDispatcher().use { dispatcher ->
            val error = runBlocking(dispatcher) {
                quickJs(jobDispatcher = dispatcher) {
                    reservedStackSize = 0L
                    assertFailsWith<QuickJsException> {
                        evaluate<Any?>("let a = []; for (let i = 0; i < 100000; i++) a = [a]; a")
                    }
                }
            }
            assertEquals("Unable to map objects nested too deeply.", error.message?.substringBefore('\n'))
        }
    }
}
