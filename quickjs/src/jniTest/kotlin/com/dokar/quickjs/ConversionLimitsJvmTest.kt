package com.dokar.quickjs

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The limits of a conversion to Kotlin that are checked on the JVM only: there the stack that a
 * level takes is small.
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

    private companion object {
        /** How deep values may be nested in each other when they are converted. */
        const val LIMIT = 128
    }
}
