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

class StackLimitInHostFunctionsTest {
    @Test
    fun readingMemoryUsageInAFunctionBindingKeepsTheLimit() = runTest {
        val (allowed, reached) = measureRecursionDepths { memoryUsage }
        assertTrue(reached <= allowed, "$reached calls deep where the limit allows $allowed")
    }

    @Test
    fun collectingGarbageInAFunctionBindingKeepsTheLimit() = runTest {
        val (allowed, reached) = measureRecursionDepths { gc() }
        assertTrue(reached <= allowed, "$reached calls deep where the limit allows $allowed")
    }

    @Test
    fun assigningTheMemoryLimitInAFunctionBindingKeepsTheLimit() = runTest {
        val (allowed, reached) = measureRecursionDepths { memoryLimit = 32L * 1024 * 1024 }
        assertTrue(reached <= allowed, "$reached calls deep where the limit allows $allowed")
    }

    @Test
    fun compilingInAFunctionBindingKeepsTheLimit() = runTest {
        val (allowed, reached) = measureRecursionDepths { compile("1") }
        assertTrue(reached <= allowed, "$reached calls deep where the limit allows $allowed")
    }

    @OptIn(ExperimentalQuickJsApi::class)
    @Test
    fun usingTheNativeContextInAFunctionBindingKeepsTheLimit() = runTest {
        val (allowed, reached) = measureRecursionDepths { withNativeContext { } }
        assertTrue(reached <= allowed, "$reached calls deep where the limit allows $allowed")
    }

    @Test
    fun settlingAnAsyncFunctionInlineKeepsTheLimit() = runTest {
        val (allowed, reached) = quickJs(Dispatchers.Unconfined) {
            maxStackSize = 256L * 1024
            function("quiet") { }
            asyncFunction("inlineAsync") { 1 }
            evaluate<Any?>(DESCEND_SCRIPT)

            val allowed = evaluate<Int>("descend(quiet, 100000)")
            val reached = evaluate<Int>("descend(inlineAsync, ${allowed * 2})")
            allowed to reached
        }
        assertTrue(reached <= allowed, "$reached calls deep where the limit allows $allowed")
    }

    private suspend fun measureRecursionDepths(useRuntime: QuickJs.() -> Unit): Pair<Int, Int> {
        return quickJs {
            maxStackSize = 256L * 1024
            function("quiet") { }
            function("busy") { useRuntime() }
            evaluate<Any?>(DESCEND_SCRIPT)

            val allowed = evaluate<Int>("descend(quiet, 100000)")
            // Twice as many and no more: without the limit, the stack of the thread has to hold them.
            val reached = evaluate<Int>("descend(busy, ${allowed * 2})")
            allowed to reached
        }
    }

    private companion object {
        val DESCEND_SCRIPT = """
            globalThis.descend = function descend(host, most) {
                host();
                if (most <= 1) return 1;
                try { return descend(host, most - 1) + 1; } catch (e) { return 1; }
            };
        """.trimIndent()
    }
}
