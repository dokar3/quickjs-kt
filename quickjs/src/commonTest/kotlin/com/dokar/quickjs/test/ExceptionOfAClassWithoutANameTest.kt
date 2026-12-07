package com.dokar.quickjs.test

import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A function binding may throw an exception of a class that has no name of its own: an anonymous
 * object, or a class declared inside a function. The script must get it as an error like any
 * other.
 *
 * On Kotlin/Native such a class has no qualified name, and the binding insisted on one. A plain
 * function then failed with a NullPointerException instead of the error, and an async function
 * never settled its promise: the evaluation waited for ever, and so did every later one.
 */
class ExceptionOfAClassWithoutANameTest {
    @Test
    fun functionThrowsAnAnonymousException() = runTest {
        quickJs {
            function("fail") { throw object : RuntimeException("Unnamed") {} }

            assertEquals("caught: Unnamed", evaluate<String>(CATCH.replace("CALL", "fail()")))
        }
    }

    @Test
    fun functionThrowsAnExceptionOfALocalClass() = runTest {
        class Local(message: String) : IllegalStateException(message)
        quickJs {
            function("fail") { throw Local("Local") }

            assertEquals("caught: Local", evaluate<String>(CATCH.replace("CALL", "fail()")))
        }
    }

    @Test
    fun asyncFunctionThrowsAnAnonymousException() = runTest {
        quickJs {
            asyncFunction("fail") { throw object : RuntimeException("Unnamed") {} }
            asyncFunction("next") { 7 }

            // A hang ends at the time limit: with nothing left to run, the test's time moves on
            val caught = withTimeout(WAIT_MILLIS) { evaluate<String>(CATCH.replace("CALL", "await fail()")) }
            assertEquals("caught: Unnamed", caught)
            assertEquals(7, withTimeout(WAIT_MILLIS) { evaluate<Int>("await next()") })
        }
    }

    private companion object {
        const val WAIT_MILLIS = 60_000L
        const val CATCH = "await (async () => { try { CALL; return 'not thrown'; } catch (e) { return 'caught: ' + e.message; } })()"
    }
}
