package com.dokar.quickjs.test

import com.dokar.quickjs.binding.function
import com.dokar.quickjs.binding.toJsObject
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * When a value in a [com.dokar.quickjs.binding.JsObject] cannot be converted, the function binding
 * that returned the object must fail with the error, and the runtime must go on working.
 *
 * On Kotlin/Native the conversion freed the JavaScript object it had begun and then returned it
 * anyway, so the script was handed freed memory.
 */
class ObjectThatCannotBeConvertedTest {
    @Test
    fun objectWithAValueOfAnUnsupportedTypeIsRefusedWithAnError() = runTest {
        quickJs {
            function("unsupported") { mapOf("value" to Any()).toJsObject() }

            // Many calls: what a freed object does is not the same every time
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

    @Test
    fun objectThatContainsItselfIsRefusedWithAnError() = runTest {
        quickJs {
            function("circular") {
                val inner = mutableListOf<Any?>()
                val outer = mapOf("list" to inner).toJsObject()
                inner.add(outer)
                outer
            }

            val message = evaluate<String>("try { circular(); 'returned' } catch (e) { e.message }")

            assertTrue(message != "returned", "The object was returned to the script")
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    private companion object {
        /** Not more: on Kotlin/Native every refusal takes some 30 ms, for the stack trace of its error. */
        const val CALLS = 200
    }
}
