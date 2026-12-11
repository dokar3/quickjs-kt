package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EvalErrorsTest {
    @Test
    fun evalWithSyntaxError() = runTest {
        val error = assertFailsWith<QuickJsException> {
            quickJs {
                evaluate<Any?>("fn test() {}", filename = "syntax.js")
            }
        }
        assertEquals(QuickJsException::class, error::class)
        assertEquals("SyntaxError: expecting ';'", error.message?.substringBefore('\n'))
        assertEquals("syntax.js", error.fileName)
        assertEquals(1, error.lineNumber)
        assertEquals(4, error.columnNumber)
    }

    @Test
    fun evalWithTypeError() = runTest {
        val error = assertFailsWith<QuickJsException> {
            quickJs {
                evaluate<Any?>("const x = 0; x();")
            }
        }
        assertEquals(QuickJsException::class, error::class)
        assertEquals("TypeError: not a function", error.message?.substringBefore('\n'))
    }

    @Test
    fun evalWithReferenceError() = runTest {
        val error = assertFailsWith<QuickJsException> {
            quickJs {
                evaluate<Any?>("x + y")
            }
        }
        assertEquals(QuickJsException::class, error::class)
        assertEquals("ReferenceError: 'x' is not defined", error.message?.substringBefore('\n'))
    }

    @Test
    fun evalThrowArbitrary() = runTest {
        val stringError = assertFailsWith<QuickJsException> {
            quickJs {
                evaluate<Any?>("throw 'Bad'")
            }
        }
        assertEquals(QuickJsException::class, stringError::class)
        assertEquals("Bad", stringError.message)
        assertNull(stringError.fileName)

        val numberError = assertFailsWith<QuickJsException> {
            quickJs {
                evaluate<Any?>("throw 1")
            }
        }
        assertEquals(QuickJsException::class, numberError::class)
        assertEquals("1", numberError.message)
    }

    @Test
    fun evalThrowCustomErrors() = runTest {
        val error = assertFailsWith<QuickJsException> {
            quickJs {
                evaluate<Any?>("throw new Error('Something wrong')")
            }
        }
        assertEquals(QuickJsException::class, error::class)
        assertEquals("Error: Something wrong", error.message?.substringBefore('\n'))
    }

    @Test
    fun evalErrorHasLocationAndStack() = runTest {
        val error = assertFailsWith<QuickJsException> {
            quickJs {
                evaluate<Any?>(
                    code = "function boom() {\n  throw new Error('Something wrong');\n}\nboom();",
                    filename = "app.js",
                )
            }
        }
        assertEquals("app.js", error.fileName)
        assertEquals(2, error.lineNumber)
        assertEquals(18, error.columnNumber)
        assertEquals(
            "    at boom (app.js:2:18)\n    at <eval> (app.js:4:5)\n",
            error.stack,
        )
    }

    @Test
    fun evalAfterClosed() = runTest {
        val error = assertFailsWith<QuickJsException> {
            val quickJs = quickJs { this }
            quickJs.evaluate("1 + 2")
        }
        assertEquals("Already closed.", error.message)
    }

    @Test
    fun evalWithFunctionCallErrors() = runTest {
        val error = assertFailsWith<IllegalStateException> {
            quickJs {
                function("call") { error("Something wrong") }
                evaluate<Any?>("call()")
            }
        }
        assertEquals("Something wrong", error.message)
    }

    @Test
    fun syncBindingExceptionAfterAwaitPreservesTypeAndMessage() = runTest {
        quickJs {
            asyncFunction("doNothing") {}
            function("throwError") { throw IllegalArgumentException("boom") }

            val exception = assertFailsWith<IllegalArgumentException> {
                evaluate<Any?>(
                    "await doNothing(); throwError()",
                    filename = "test.js",
                    asModule = true,
                )
            }

            assertEquals(IllegalArgumentException::class, exception::class)
            assertEquals("boom", exception.message)
        }
    }

    @Test
    fun syncBindingExceptionAfterAwaitCanBeCaughtByJavaScript() = runTest {
        quickJs {
            var caughtName: String? = null
            var caughtMessage: String? = null
            asyncFunction("doNothing") {}
            function("throwError") { throw IllegalArgumentException("boom") }
            function("capture") { args ->
                caughtName = args[0] as String
                caughtMessage = args[1] as String
            }

            evaluate<Any?>(
                """
                    await doNothing();
                    try {
                        throwError();
                    } catch (e) {
                        capture(e.name, e.message);
                    }
                """.trimIndent(),
                filename = "test.js",
                asModule = true,
            )

            assertTrue(
                caughtName == "java.lang.IllegalArgumentException" ||
                    caughtName == "kotlin.IllegalArgumentException",
                "Unexpected exception name: $caughtName",
            )
            assertEquals("boom", caughtMessage)
        }
    }

    @Test
    fun anonymousBindingExceptionCanBeCaughtByJavaScript() = runTest {
        quickJs {
            function("throwError") { throw object : RuntimeException("boom") {} }

            assertEquals(
                "boom",
                evaluate<String>("try { throwError() } catch (e) { e.message }"),
            )
        }
    }

    @Test
    fun hostExceptionHasStringStackWhenCaughtInJavaScript() = runTest {
        quickJs {
            var caughtStackType: String? = null
            var caughtStack: String? = null
            function("throwSync") { throw IllegalStateException("sync boom") }
            asyncFunction("throwAsync") { throw IllegalStateException("async boom") }
            function("capture") { args ->
                caughtStackType = args[0] as? String
                caughtStack = args[1] as? String
            }

            evaluate<Any?>(
                """
                    try {
                        throwSync();
                    } catch (e) {
                        capture(typeof e.stack, e.stack);
                    }
                """.trimIndent(),
            )
            assertEquals("string", caughtStackType)
            assertTrue(!caughtStack.isNullOrEmpty())

            caughtStackType = null
            caughtStack = null
            evaluate<Any?>(
                """
                    try {
                        await throwAsync();
                    } catch (e) {
                        capture(typeof e.stack, e.stack);
                    }
                """.trimIndent(),
            )
            assertEquals("string", caughtStackType)
            assertTrue(!caughtStack.isNullOrEmpty())
        }
    }

    @Test
    fun evalWithObjectBindingErrors() = runTest {
        quickJs {
            define("app") {
                property<String>("version") {
                    getter { error("Get not allowed") }
                    setter { error("Set not allowed") }
                }

                function("launch") { error("Call not allowed") }
            }

            val getError = assertFailsWith<IllegalStateException> { evaluate<Any?>("app.version") }
            assertEquals("Get not allowed", getError.message)

            val setError = assertFailsWith<IllegalStateException> {
                evaluate<Any?>("app.version = '1.0.0'")
            }
            assertEquals("Set not allowed", setError.message)

            val callError = assertFailsWith<IllegalStateException> { evaluate<Any?>("app.launch()") }
            assertEquals("Call not allowed", callError.message)
        }
    }
}
