package com.dokar.quickjs.test

import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * A value is refused when it contains itself, which is found by keeping the objects whose
 * conversion is under way. Reading a property may run a getter, and a getter may call a host
 * function: its arguments are converted while the first conversion is still under way. They are
 * a value of their own. An object of the first value that is among them does not contain itself.
 */
class ConversionInsideAConversionTest {
    @Test
    fun getterMayHandItsObjectToAHostFunction() = runTest {
        quickJs {
            val taken = mutableListOf<String>()
            function("take") { args ->
                taken += (args[0] as Map<*, *>).toMap().toString()
                null
            }

            val result = evaluate<Any?>(
                """
                let first = true;
                const o = {
                    get x() {
                        if (first) {
                            first = false;
                            take(o);
                        }
                        return 7;
                    }
                };
                o
                """.trimIndent()
            )

            assertEquals("{x=7}", (result as Map<*, *>).toMap().toString())
            assertEquals(listOf("{x=7}"), taken)
        }
    }

    @Test
    fun valueThatContainsItselfIsRefusedInsideAnotherConversionToo() = runTest {
        quickJs {
            function("take") { null }

            assertFails {
                evaluate<Any?>(
                    """
                    const inner = {};
                    inner.self = [inner];
                    const o = { get x() { take(inner); return 7; } };
                    o
                    """.trimIndent()
                )
            }.also { assertContains(it.message!!, "circular reference") }
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }
}
