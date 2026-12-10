package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A runtime whose `maxStackSize` is never assigned has the documented default of 256 KB. */
class DefaultStackLimitTest {
    /** How deep a script can recurse before the engine stops it. */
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
            maxStackSize = 256 * 1024L
            evaluate<Int>(depthScript)
        }
        assertTrue(abs(byDefault - assigned) <= 2, "$byDefault by default, $assigned with 256 KB")
    }

    @Test
    fun limitDoesNotChangeAfterAnInterruptedEvaluation() = runTest {
        quickJs {
            val before = evaluate<Int>(depthScript)
            evaluationTimeoutMillis = 50
            assertFailsWith<QuickJsInterruptedException> { evaluate<Any?>("for (;;) {}") }
            evaluationTimeoutMillis = -1
            val after = evaluate<Int>(depthScript)
            assertTrue(abs(after - before) <= 2, "$before before, $after after")
        }
    }
}
