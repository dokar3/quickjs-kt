package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.JsObject
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Values that one line of script can build and that have no end, or that claim a size they do not
 * have. Handing one to Kotlin must end with an error and leave the runtime usable. It must not
 * end the process, keep the thread for hours or give a part of the value without saying so.
 */
class ValueLimitsTest {
    @Test
    fun arrayThatClaimsTooManyElementsIsRefusedAsAResult() = runTest {
        quickJs {
            // One element more than is converted. The array holds nothing, so it costs the engine
            // no memory and no memory limit stops it.
            val error = assertFailsWith<QuickJsException> {
                evaluate<Any?>("new Array($MAX_ARRAY_LENGTH + 1)")
            }
            assertContains(error.message!!, "too large")
            // The longest array there is
            assertFailsWith<QuickJsException> { evaluate<Any?>("new Array(4294967295)") }

            assertEquals(MAX_ARRAY_LENGTH, evaluate<Int>("new Array($MAX_ARRAY_LENGTH).length"))
            assertEquals(listOf<Any?>(null, null, null), evaluate<List<Any?>>("new Array(3)"))
        }
    }

    @Test
    fun arrayThatCannotGiveItsLengthIsRefused() = runTest {
        quickJs {
            val error = assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    """
                    new Proxy([], {
                        get(target, key) {
                            if (key === 'length') throw new Error('No length');
                            return target[key];
                        }
                    })
                    """.trimIndent()
                )
            }
            assertContains(error.message!!, "No length")
            // The error of the Proxy is not left in the runtime
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun arrayThatClaimsTooManyElementsIsRefusedAsAnArgument() = runTest {
        quickJs {
            var calls = 0
            function("take") { args ->
                calls++
                (args[0] as List<*>).size
            }

            for (length in listOf("$MAX_ARRAY_LENGTH + 1", "4294967295")) {
                val result = evaluate<String>(handedToTake("const v = new Array($length);"))
                assertContains(result, "the script caught", message = result)
                assertContains(result, "too large", message = result)
            }
            assertEquals(0, calls)

            assertEquals(3, evaluate<Int>("take(new Array(3))"))
        }
    }

    @Test
    fun arrayThatClaimsTooManyElementsIsNotLeftOutOfItsObject() = runTest {
        quickJs {
            // An object leaves out a property it cannot convert. This one must not be left out:
            // the caller would get an object without its list and no error.
            assertFailsWith<QuickJsException> {
                evaluate<Any?>("({ list: new Array($MAX_ARRAY_LENGTH + 1), other: 1 })")
            }
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun valuesThatContainThemselvesAreRefusedAsAResult() = runTest {
        for ((name, build) in CYCLIC_VALUES) {
            quickJs {
                val error = assertFailsWith<QuickJsException>(name) {
                    evaluate<Any?>("(function () { $build return v; })()")
                }
                assertContains(error.message!!, "circular reference", message = name)
                assertEquals(2, evaluate<Int>("1 + 1"), name)
            }
        }
    }

    @Test
    fun valuesThatContainThemselvesAreRefusedAsAnArgument() = runTest {
        for ((name, build) in CYCLIC_VALUES) {
            quickJs {
                var calls = 0
                function("take") {
                    calls++
                    "taken"
                }

                val result = evaluate<String>(handedToTake(build))
                assertContains(result, "the script caught", message = "$name: $result")
                assertContains(result, "circular reference", message = "$name: $result")
                assertEquals(0, calls, name)
                assertEquals(2, evaluate<Int>("1 + 1"), name)
            }
        }
    }

    @Test
    fun valuesNestedDeeperThanTheLimitAreRefused() = runTest {
        for ((name, wrap) in NESTINGS) {
            quickJs {
                maxStackSize = STACK_LIMIT
                val nested = { levels: Int ->
                    "(function () { let v = 7; for (let i = 0; i < $levels; i++) v = $wrap; return v; })()"
                }

                // Not deep: all of it arrives
                var value = evaluate<Any?>(nested(NOT_DEEP))
                var levels = 0
                while (value != 7L) {
                    value = when (value) {
                        is List<*> -> value.single()
                        is Set<*> -> value.single()
                        is Map<*, *> -> value.values.single()
                        is JsObject -> value.values.single()
                        else -> error("$name: unexpected ${value?.let { it::class }} at level $levels")
                    }
                    levels++
                }
                assertEquals(NOT_DEEP, levels, name)

                // Too deep: an error, and not the levels of the value that there was stack for.
                // It is the limit of this conversion that ends it, or the stack the engine may
                // use, whichever comes first: a level takes ten times the stack in a debug build
                // of Kotlin/Native that it takes elsewhere.
                for (depth in listOf(150, 100_000)) {
                    val error = assertFailsWith<QuickJsException>("$name, $depth levels") {
                        evaluate<Any?>(nested(depth))
                    }
                    val message = error.message!!
                    assertTrue("levels deep" in message || "stack overflow" in message, "$name: $message")
                }

                assertEquals(2, evaluate<Int>("1 + 1"), name)
            }
        }
    }

    @Test
    fun nestedArraysArriveWhenTheScriptHasReplacedArray() = runTest {
        quickJs {
            // Stack for ten levels in every build
            maxStackSize = 2 * STACK_LIMIT
            // Whether there is stack left for an array is not asked of anything a script can
            // replace. It was asked of the global Array from the ninth level on, and so this
            // value was refused once Array was gone
            val depth = 10
            var value = evaluate<Any?>(
                "globalThis.Array = null; " + "[".repeat(depth) + "7" + "]".repeat(depth)
            )
            var levels = 0
            while (value != 7L) {
                value = (value as List<*>).single()
                levels++
            }
            assertEquals(depth, levels)
        }
    }

    @Test
    fun objectsArriveWhenTheScriptHasReplacedAKindOfObjectWithNothing() = runTest {
        // An object is asked whether it is an instance of each of these, to be converted in the
        // way of that kind. A script can assign anything to the names. Asked about null the
        // engine fails, which was taken for not being able to tell, and the object was refused
        for (kind in listOf("Uint8Array", "Int8Array", "Set", "Map")) {
            quickJs {
                assertEquals(
                    "{a=1}",
                    (evaluate<Any?>("globalThis.$kind = null; ({ a: 1 })") as Map<*, *>).toMap().toString(),
                    "with $kind = null",
                )
                assertEquals(
                    "[{a=1}]",
                    (evaluate<Any?>("globalThis.$kind = 7; [{ a: 1 }]") as List<*>)
                        .map { (it as Map<*, *>).toMap() }.toString(),
                    "with $kind = 7",
                )
            }
        }
    }

    @Test
    fun conversionEndsWhenTheNameOfAKindOfObjectCannotBeRead() = runTest {
        quickJs {
            // A script can give one of the names a getter that fails. The conversion of an object
            // ends there, with that error, and no other name is read after it. Both converters
            // read Uint8Array before Int8Array
            evaluate<Any?>(
                """
                globalThis.read = [];
                Object.defineProperty(globalThis, 'Uint8Array', {
                    configurable: true,
                    get() { throw new Error('No Uint8Array here'); },
                });
                Object.defineProperty(globalThis, 'Int8Array', {
                    configurable: true,
                    get() { read.push('Int8Array'); return undefined; },
                });
                0
                """.trimIndent()
            )

            val error = assertFailsWith<QuickJsException> { evaluate<Any?>("({ a: 1 })") }
            assertContains(error.message.orEmpty(), "No Uint8Array here")
            assertEquals("none", evaluate<String>("read.join() || 'none'"))
        }
    }

    @Test
    fun valueFromKotlinNestedDeeperThanTheLimitIsRefused() = runTest {
        quickJs {
            function("nested") { args ->
                var value: Any = 7
                repeat((args[0] as Number).toInt()) { value = listOf(value) }
                value
            }
            // The script counts the levels: handed back, the value would meet the limit of the
            // other direction
            val levelsOf = { levels: Int ->
                "(() => { let v = nested($levels); let n = 0; while (Array.isArray(v)) { v = v[0]; n++; } return n; })()"
            }

            assertEquals(MAX_DEPTH, evaluate<Int>(levelsOf(MAX_DEPTH)))
            val error = assertFailsWith<QuickJsException> { evaluate<Int>(levelsOf(MAX_DEPTH + 1)) }
            assertContains(error.message.orEmpty(), "nested more than $MAX_DEPTH levels deep")
        }
    }

    @Test
    fun deepSetIsRefusedWhenTheStackIsNearlyUsedUp() = runTest {
        quickJs {
            maxStackSize = STACK_LIMIT
            var calls = 0
            function("take") {
                calls++
                "taken"
            }

            // With most of the stack used up by the script, the engine ends the walk through the
            // Sets: it refuses to say what kind of object the next one is, or to call next() of
            // its iterator. That must not be read as an empty object, or as the end of a Set.
            val result = evaluate<String>(
                """
                    let v = 7; for (let i = 0; i < 100; i++) v = new Set([v]);
                    function howDeep(n) { try { return howDeep(n + 1); } catch (e) { return n; } }
                    function descend(n) { return n > 0 ? descend(n - 1) : take(v); }
                    // Caught up here, where there is stack to say what was caught
                    let result;
                    try {
                        result = 'take returned ' + descend(Math.floor(howDeep(0) * 0.9));
                    } catch (e) {
                        result = 'the script caught ' + e;
                    }
                    result;
                """.trimIndent()
            )
            assertContains(result, "the script caught", message = result)
            assertEquals(0, calls)
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    private fun handedToTake(build: String): String =
        "(function () { $build try { return 'take returned ' + take(v); } catch (e) { return 'the script caught ' + e; } })()"

    private companion object {
        /**
         * The stack the engine may use in the tests that count on its limit. Assigned, because a
         * limit that was never assigned is not the one the property shows.
         */
        const val STACK_LIMIT = 256 * 1024L

        /** A nesting that there is stack for in every build. */
        const val NOT_DEEP = 8

        /** How deep lists may be nested in a value from Kotlin. */
        const val MAX_DEPTH = 128

        /** The most elements of an array that are converted. */
        const val MAX_ARRAY_LENGTH = 16_777_216

        /** What builds a value `v` that contains itself, by the kind of value. */
        val CYCLIC_VALUES = mapOf(
            "arrays" to "const v = []; const w = [v]; v.push(w);",
            "sets" to "const v = new Set(); const w = new Set([v]); v.add(w);",
            "maps" to "const v = new Map(); const w = new Map([['k', v]]); v.set('k', w);",
            // The object is checked for references to itself, which does not look into a Set
            "an array in an object in a set" to "const v = []; v.push(new Set([{ inner: [v] }]));",
        )

        /** What wraps a value `v` in one more level, by the kind of value. */
        val NESTINGS = mapOf(
            "arrays" to "[v]",
            "sets" to "new Set([v])",
            "maps" to "new Map([['k', v]])",
            "objects" to "({ k: v })",
        )
    }
}
