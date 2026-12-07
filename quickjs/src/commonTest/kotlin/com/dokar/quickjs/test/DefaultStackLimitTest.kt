package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `maxStackSize` says it defaults to 256 KB. A runtime whose limit was never assigned must
 * therefore behave as one whose limit was assigned 256 KB.
 *
 * Before the default was applied at creation, such a runtime ran with the engine's own limit of
 * 1 MB: these tests then end the process on a thread with a 1 MB stack (the stack overflows before
 * the engine notices), and fail on a larger thread (the script gets four times as deep).
 */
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
     * The depths of two runs differ by a frame or two; a different limit differs by a factor of
     * four. A debug build of the native library reaches only about a dozen frames in 256 KB, an
     * optimised one some hundreds, so the allowance is two frames or a tenth, whichever is larger.
     */
    private fun assertSameDepth(expected: Int, actual: Int, what: String) {
        assertTrue(expected >= 5, "the reference depth is only $expected")
        assertTrue(
            abs(actual - expected) <= maxOf(2, expected / 10),
            "depth $what was $actual, but $expected with 256 KB assigned",
        )
    }
}
