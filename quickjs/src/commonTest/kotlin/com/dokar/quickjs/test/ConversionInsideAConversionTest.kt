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
    fun hostFunctionCalledByAReplacedConstructorMayReturnAPartOfTheOuterValue() = runTest {
        quickJs {
            // A Map from Kotlin is made by calling the global Map, which this script replaces
            // with a function that calls a host function. Its answer holds the map that is
            // being converted: a value of its own, in which that map does not contain itself
            val map = mapOf("k" to 1)
            function("outer") { map }
            function("inner") { listOf(map) }

            val sizes = evaluate<String>(
                """
                const OriginalMap = Map;
                let first = true;
                let inside = 'not called';
                globalThis.Map = function (entries) {
                    if (first) {
                        first = false;
                        inside = inner().length + ' in the list';
                    }
                    return new OriginalMap(entries);
                };
                outer().size + ' in the map, ' + inside
                """.trimIndent()
            )

            assertEquals("1 in the map, 1 in the list", sizes)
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
