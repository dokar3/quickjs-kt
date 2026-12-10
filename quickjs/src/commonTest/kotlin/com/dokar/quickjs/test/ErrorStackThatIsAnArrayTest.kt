package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ErrorStackThatIsAnArrayTest {
    @Test
    fun stackWithAnElementThatHasNoText() = runTest {
        val error = errorWithStack("['first', Symbol('second'), 'third']")
        assertContains(error.message!!, "Marked")
    }

    @Test
    fun stackWithALengthThatAScriptMadeUp() = runTest {
        val stack = errorWithStack("Object.assign(['first line'], { 99999: 'last line' })").stack!!
        assertContains(stack, "first line")
        assertFalse("last line" in stack)
    }

    @Test
    fun stackOfLinesThatAreTooLongTogether() = runTest {
        val long = "'x'.repeat(600000)"
        val stack = errorWithStack("['first line', $long, $long, 'last line']").stack!!
        assertContains(stack, "first line")
        assertFalse("last line" in stack)
    }

    @Test
    fun stackThatCannotGiveItsLength() = runTest {
        val error = errorWithStack("new Proxy([], { get() { throw new Error('No length'); } })")
        assertContains(error.message!!, "Marked")
    }

    private suspend fun errorWithStack(stack: String): QuickJsException = quickJs {
        assertFailsWith<QuickJsException> {
            evaluate<Any?>(
                "const e = new Error('Marked'); Object.defineProperty(e, 'stack', { value: $stack }); throw e;"
            )
        }
    }
}
