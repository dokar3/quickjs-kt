package com.dokar.quickjs.test

import com.dokar.quickjs.ExperimentalQuickJsApi
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** The stack limit holds when a function binding uses the runtime. */
class StackLimitInHostFunctionsTest {
    @Test
    fun readingMemoryUsageInAFunctionBindingKeepsTheLimit() = keepsTheLimit { memoryUsage }

    @Test
    fun collectingGarbageInAFunctionBindingKeepsTheLimit() = keepsTheLimit { gc() }

    @Test
    fun assigningTheMemoryLimitInAFunctionBindingKeepsTheLimit() = keepsTheLimit {
        memoryLimit = 32L * 1024 * 1024
    }

    @Test
    fun compilingInAFunctionBindingKeepsTheLimit() = keepsTheLimit { compile("1") }

    @OptIn(ExperimentalQuickJsApi::class)
    @Test
    fun usingTheNativeContextInAFunctionBindingKeepsTheLimit() = keepsTheLimit { withNativeContext { } }

    @Test
    fun settlingAnAsyncFunctionInlineKeepsTheLimit() = runTest {
        quickJs(Dispatchers.Unconfined) {
            maxStackSize = 256L * 1024
            function("quiet") { }
            asyncFunction("inlineAsync") { 1 }
            evaluate<Any?>(
                """
                globalThis.descend = function descend(host, most) {
                    host();
                    if (most <= 1) return 1;
                    try { return descend(host, most - 1) + 1; } catch (e) { return 1; }
                };
                """.trimIndent()
            )

            val allowed = evaluate<Int>("descend(quiet, 100000)")
            val reached = evaluate<Int>("descend(inlineAsync, ${allowed * 2})")
            assertTrue(reached <= allowed, "$reached calls deep where the limit allows $allowed")
        }
    }

    /**
     * A recursion that calls a function binding at every level gets no deeper with a binding that
     * does [useRuntime] than with one that leaves the runtime alone.
     */
    private fun keepsTheLimit(useRuntime: QuickJs.() -> Unit) = runTest {
        quickJs {
            maxStackSize = 256L * 1024
            function("quiet") { }
            function("busy") { useRuntime() }
            evaluate<Any?>(
                """
                globalThis.descend = function descend(host, most) {
                    host();
                    if (most <= 1) return 1;
                    try { return descend(host, most - 1) + 1; } catch (e) { return 1; }
                };
                """.trimIndent()
            )

            // More calls than the limit allows
            val allowed = evaluate<Int>("descend(quiet, 100000)")
            // Twice as many and no more: without the limit, the stack of the thread has to hold them
            val reached = evaluate<Int>("descend(busy, ${allowed * 2})")
            assertTrue(reached <= allowed, "$reached calls deep where the limit allows $allowed")
        }
    }
}
