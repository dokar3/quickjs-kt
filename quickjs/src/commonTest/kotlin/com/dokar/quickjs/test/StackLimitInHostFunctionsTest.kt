package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The stack limit of a runtime must hold whatever the function bindings do that a script calls.
 *
 * It did not hold when a function binding used the runtime itself: memoryUsage, gc() and the limit
 * setters each told the engine to count the stack from where it was at that moment, which was
 * inside the script that had called the binding. A recursion that called such a binding at every
 * level never reached its limit; what stopped it was the end of the thread's stack, and with it
 * the process.
 */
class StackLimitInHostFunctionsTest {
    @Test
    fun readingMemoryUsageInAFunctionBindingKeepsTheLimit() = sameDepthWith("usage") { memoryUsage.mallocSize }

    @Test
    fun collectingGarbageInAFunctionBindingKeepsTheLimit() = sameDepthWith("collect") { gc() }

    @Test
    fun assigningTheMemoryLimitInAFunctionBindingKeepsTheLimit() = sameDepthWith("limit") {
        memoryLimit = MEMORY_LIMIT
    }

    /**
     * Finds how deep a recursion gets that calls a function binding at every level, once with a
     * binding that leaves the runtime alone and once with one that does [useRuntime]. The limit is
     * the same, so the depth must be.
     */
    private fun sameDepthWith(name: String, useRuntime: QuickJs.() -> Unit) = runTest {
        quickJs {
            maxStackSize = STACK_LIMIT
            memoryLimit = MEMORY_LIMIT
            function("quiet") { }
            function(name) { useRuntime() }
            evaluate<Any?>(
                """
                globalThis.descend = function descend(depth, host) {
                    host();
                    if (depth <= 1) return 1;
                    return descend(depth - 1, host) + 1;
                };
                """.trimIndent()
            )

            val allowed = deepestRecursion("quiet", upTo = 100_000)
            // A debug build of the native library needs about 20 KB of stack for one call
            assertTrue(allowed in 3..50_000, "The stack limit allows a recursion $allowed calls deep")

            // Never more than twice as deep as the limit allows: if the limit does not hold,
            // the stack of the thread must still do
            assertEquals(allowed, deepestRecursion(name, upTo = allowed * 2))
        }
    }

    /** The largest depth, not above [upTo], at which `descend` with the binding [host] returns. */
    private suspend fun QuickJs.deepestRecursion(host: String, upTo: Int): Int {
        suspend fun returns(depth: Int): Boolean = try {
            evaluate<Int>("descend($depth, $host)") == depth
        } catch (e: QuickJsException) {
            false
        }

        var low = 0
        var high = 1
        while (high < upTo && returns(high)) {
            low = high
            high = minOf(high * 2, upTo)
        }
        if (high == upTo && low != upTo && returns(upTo)) return upTo
        while (high - low > 1) {
            val middle = low + (high - low) / 2
            if (returns(middle)) low = middle else high = middle
        }
        return low
    }

    private companion object {
        const val STACK_LIMIT = 256L * 1024
        const val MEMORY_LIMIT = 32L * 1024 * 1024
    }
}
