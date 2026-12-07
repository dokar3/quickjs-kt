package com.dokar.quickjs

import com.dokar.quickjs.binding.function
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Two things about the limits of a conversion to Kotlin that are checked on the JVM only: there
 * the stack that a level takes is small, and an object leaves out a property whose value cannot
 * be converted.
 */
class ConversionLimitsJvmTest {
    @Test
    fun valueNestedAsDeepAsTheLimitArrivesAndOneLevelDeeperIsRefused() = runTest {
        quickJs {
            // Made in a loop: the engine does not read a literal that is nested this deep
            val nested = { levels: Int ->
                "(() => { let v = 7; for (let i = 0; i < $levels; i++) v = [v]; return v; })()"
            }

            // The number is not a level
            var value = evaluate<Any?>(nested(LIMIT))
            var levels = 0
            while (value != 7L) {
                value = (value as List<*>).single()
                levels++
            }
            assertEquals(LIMIT, levels)

            val error = assertFailsWith<QuickJsException> { evaluate<Any?>(nested(LIMIT + 1)) }
            assertContains(error.message!!, "nested more than $LIMIT levels deep")
        }
    }

    @Test
    fun refusalThatAScriptCaughtInAHostCallDoesNotRefuseTheValueAroundIt() = runTest {
        quickJs {
            function("take") { null }

            // The argument of take() is refused for its size, inside the conversion of the
            // object, and the script catches that. It is over then: a property that fails
            // afterwards is left out, as it is without the call, and the object arrives. The
            // getter fails from its second reading on, because the first one is not the
            // conversion: an object is turned into JSON before, to find a value that contains
            // itself, and a getter that fails there fails the evaluation
            val result = evaluate<Any?>(
                """
                let reads = 0;
                ({
                    get probe() {
                        try { take(new Array(16777217)); } catch (e) {}
                        return 1;
                    },
                    keep: 7,
                    get omit() {
                        if (reads++ > 0) throw new Error("skip");
                        return 0;
                    }
                })
                """.trimIndent()
            )

            assertEquals("{probe=1, keep=7}", (result as Map<*, *>).toMap().toString())
        }
    }

    @Test
    fun mapEntryWhoseKeyCannotBeSetEndsWithTheErrorOfTheKey() = runTest {
        quickJs {
            function("map") { mapOf("k" to 1) }

            // A Map is made of an array of [key, value] arrays. With setters on Array.prototype
            // both elements of such an array can fail to be set. The first error ends it
            val message = evaluate<String>(
                """
                Object.defineProperty(Array.prototype, '0', {
                    configurable: true,
                    set(value) { throw new Error('first'); },
                });
                Object.defineProperty(Array.prototype, '1', {
                    configurable: true,
                    set(value) { throw new Error('second'); },
                });
                let message;
                try {
                    map();
                    message = 'converted';
                } catch (e) {
                    message = e.message;
                }
                delete Array.prototype[0];
                delete Array.prototype[1];
                message
                """.trimIndent()
            )

            assertEquals("first", message)
        }
    }

    private companion object {
        /** How deep values may be nested in each other when they are converted. */
        const val LIMIT = 128
    }
}
