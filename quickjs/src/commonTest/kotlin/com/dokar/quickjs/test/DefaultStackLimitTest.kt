package com.dokar.quickjs.test

import com.dokar.quickjs.DEFAULT_MAX_STACK_SIZE
import com.dokar.quickjs.DEFAULT_RESERVED_STACK_SIZE
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DefaultStackLimitTest {
    private val depthScript = """
        (function () {
            let depth = 0;
            function recurse() { depth++; recurse(); }
            try { recurse(); } catch (e) {}
            return depth;
        })()
    """.trimIndent()

    @Test
    fun defaultIsTheDocumentedLimit() = runTest {
        val byDefault = quickJs { evaluate<Int>(depthScript) }
        val assigned = quickJs {
            maxStackSize = DEFAULT_MAX_STACK_SIZE
            evaluate<Int>(depthScript)
        }
        assertTrue(abs(byDefault - assigned) <= 2, "$byDefault by default, $assigned with ${DEFAULT_MAX_STACK_SIZE} bytes")
    }

    @Test
    fun defaultReservedStackSizeMatchesExplicitAssignment() = runTest {
        val byDefault = quickJs {
            assertEquals(DEFAULT_RESERVED_STACK_SIZE, reservedStackSize)
            evaluate<Int>(depthScript)
        }
        val assigned = quickJs {
            reservedStackSize = DEFAULT_RESERVED_STACK_SIZE
            evaluate<Int>(depthScript)
        }
        assertTrue(
            abs(byDefault - assigned) <= 2,
            "$byDefault by default, $assigned with ${DEFAULT_RESERVED_STACK_SIZE} bytes reserved",
        )
    }

    @Test
    fun negativeReservedStackSizeFails() = runTest {
        quickJs {
            assertFailsWith<IllegalArgumentException> {
                reservedStackSize = -1L
            }
            assertEquals(DEFAULT_RESERVED_STACK_SIZE, reservedStackSize)
        }
    }

    @Test
    fun limitDoesNotChangeAfterAnInterruptedEvaluation() = runTest {
        quickJs {
            maxStackSize = 256 * 1024L
            val before = evaluate<Int>(depthScript)
            evaluationTimeoutMillis = 50
            assertFailsWith<QuickJsInterruptedException> { evaluate<Any?>("for (;;) {}") }
            evaluationTimeoutMillis = -1
            val after = evaluate<Int>(depthScript)
            assertTrue(abs(after - before) <= 2, "$before before, $after after")
        }
    }
}
