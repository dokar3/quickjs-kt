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
        assertSameDepth(assigned, byDefault, "with the default limit")
    }

    @Test
    fun limitDoesNotChangeAfterAnInterruptedEvaluation() = runTest {
        quickJs {
            val before = evaluate<Int>(depthScript)
            evaluationTimeoutMillis = 50
            assertFailsWith<QuickJsInterruptedException> { evaluate<Any?>("for (;;) {}") }
            evaluationTimeoutMillis = -1
            val after = evaluate<Int>(depthScript)
            assertSameDepth(before, after, "after an interrupted evaluation")
        }
    }

    /**
     * Two runs differ by a frame or two, and a debug build reaches only about a dozen frames in
     * 256 KB: the allowance is two frames or a tenth, whichever is larger.
     */
    private fun assertSameDepth(expected: Int, actual: Int, what: String) {
        assertTrue(expected >= 5, "the reference depth is only $expected")
        assertTrue(
            abs(actual - expected) <= maxOf(2, expected / 10),
            "depth $what was $actual, but $expected with 256 KB assigned",
        )
    }
}
