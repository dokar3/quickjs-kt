package com.dokar.quickjs.test

import com.dokar.quickjs.binding.function
import com.dokar.quickjs.binding.toJsObject
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A function binding that returns a JsObject with a value that cannot be converted. */
class ObjectThatCannotBeConvertedTest {
    @Test
    fun objectWithAValueOfAnUnsupportedTypeIsRefusedWithAnError() = runTest {
        quickJs {
            function("unsupported") { mapOf("value" to Any()).toJsObject() }

            // Many calls: a refusal that leaves the engine in a bad state does not show every time
            val refused = evaluate<Int>(
                """
                let refused = 0;
                for (let i = 0; i < $CALLS; i++) {
                    try {
                        JSON.stringify(unsupported());
                    } catch (e) {
                        refused++;
                    }
                }
                refused
                """.trimIndent()
            )

            assertEquals(CALLS, refused)
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    private companion object {
        /** Not more: on Kotlin/Native every refusal takes some 30 ms, for the stack trace of its error. */
        const val CALLS = 200
    }
}
