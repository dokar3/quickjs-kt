package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Errors whose stack is an array, of a function binding or made by a script, reaching Kotlin. */
class ErrorStackThatIsAnArrayTest {
    @Test
    fun stackWithAnElementThatHasNoText() = runTest {
        quickJs {
            val failure = assertFailsWith<QuickJsException> {
                evaluate<Any?>("const e = new Error('Marked'); Object.defineProperty(e, 'stack', { value: ['first', Symbol('second'), 'third'] }); throw e;")
            }

            assertContains(failure.message.orEmpty(), "Marked")
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun stackOfLines() = runTest {
        quickJs {
            val failure = assertFailsWith<QuickJsException> {
                evaluate<Any?>("const e = new Error('Marked'); Object.defineProperty(e, 'stack', { value: ['first line', 'second line'] }); throw e;")
            }

            assertContains(failure.message.orEmpty(), "Marked")
            assertContains(failure.stackTraceToString(), "second line")
        }
    }

    @Test
    fun stackWithALengthThatAScriptMadeUp() = runTest {
        quickJs {
            val failure = assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    """
                    const lines = ['first line'];
                    lines.length = 100000;
                    lines[99999] = 'last line';
                    const e = new Error('Marked');
                    Object.defineProperty(e, 'stack', { value: lines });
                    throw e;
                    """.trimIndent()
                )
            }

            assertContains(failure.message.orEmpty(), "Marked")
            val stack = failure.stackTraceToString()
            assertContains(stack, "first line")
            // Only the first lines are joined: a length is whatever a script says it is
            assertFalse(stack.contains("last line"), "A stack of 100,000 lines was joined whole")
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun stackOfLinesThatAreTooLongTogether() = runTest {
        quickJs {
            val failure = assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    """
                    const long = 'x'.repeat(600000);
                    const e = new Error('Marked');
                    Object.defineProperty(e, 'stack', { value: ['first line', long, long, 'last line'] });
                    throw e;
                    """.trimIndent()
                )
            }

            assertContains(failure.message.orEmpty(), "Marked")
            val stack = failure.stackTraceToString()
            assertContains(stack, "first line")
            // The lines are copied outside the memory limit, so only the first megabyte is joined
            assertFalse(stack.contains("last line"), "A stack of more than a megabyte was joined whole")
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun stackThatCannotGiveItsLength() = runTest {
        quickJs {
            val failure = assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    """
                    const e = new Error('Marked');
                    const stack = new Proxy([], { get() { throw new Error('No length'); } });
                    Object.defineProperty(e, 'stack', { value: stack });
                    throw e;
                    """.trimIndent()
                )
            }

            assertContains(failure.message.orEmpty(), "Marked")
            // The error of the Proxy is not left in the runtime
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun errorOfAFunctionBindingThatTheScriptDoesNotCatch() = runTest {
        quickJs {
            function("fail") { error("Failed in the binding") }

            val failure = assertFailsWith<Throwable> { evaluate<Any?>("fail()") }
            assertContains(failure.message.orEmpty(), "Failed in the binding")
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }
}
