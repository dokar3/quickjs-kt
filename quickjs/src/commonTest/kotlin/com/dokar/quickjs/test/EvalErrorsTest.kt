package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EvalErrorsTest {
    @Test
    fun evalWithSyntaxError() = runTest {
        assertFails {
            quickJs {
                evaluate<Any?>("fn test() {}", filename = "syntax.js")
            }
        }.also {
            assertEquals(QuickJsException::class, it::class)
            assertContains(it.message!!, "SyntaxError")
            assertEquals("syntax.js", (it as QuickJsException).fileName)
            assertEquals(1, it.lineNumber)
        }
    }

    @Test
    fun evalWithTypeError() = runTest {
        assertFails {
            quickJs {
                evaluate<Any?>("const x = 0; x();")
            }
        }.also {
            assertEquals(QuickJsException::class, it::class)
            assertContains(it.message!!, "TypeError")
        }
    }

    @Test
    fun evalWithReferenceError() = runTest {
        assertFails {
            quickJs {
                evaluate<Any?>("x + y")
            }
        }.also {
            assertEquals(QuickJsException::class, it::class)
            assertContains(it.message!!, "ReferenceError")
        }
    }

    @Test
    fun evalThrowArbitrary() = runTest {
        assertFails {
            quickJs {
                evaluate<Any?>("throw 'Bad'")
            }
        }.also {
            assertEquals(QuickJsException::class, it::class)
            assertEquals("Bad", it.message)
            assertNull((it as QuickJsException).fileName)
        }
        assertFails {
            quickJs {
                evaluate<Any?>("throw 1")
            }
        }.also {
            assertEquals(QuickJsException::class, it::class)
            assertEquals("1", it.message)
        }
    }

    @Test
    fun evalThrowCustomErrors() = runTest {
        assertFails {
            quickJs {
                evaluate<Any?>("throw new Error('Something wrong')")
            }
        }.also {
            assertEquals(QuickJsException::class, it::class)
            assertContains(it.message!!, "Something wrong")
        }
    }

    @Test
    fun evalErrorHasLocationAndStack() = runTest {
        assertFails {
            quickJs {
                evaluate<Any?>(
                    code = "function boom() {\n  throw new Error('Something wrong');\n}\nboom();",
                    filename = "app.js",
                )
            }
        }.also {
            val error = it as QuickJsException
            assertEquals("app.js", error.fileName)
            assertEquals(2, error.lineNumber)
            assertNotNull(error.columnNumber)
            assertContains(error.stack!!, "boom")
        }
    }

    @Test
    fun evalAfterClosed() = runTest {
        assertFails {
            val quickJs = quickJs { this }
            quickJs.evaluate("1 + 2")
        }
    }

    @Test
    fun evalWithFunctionCallErrors() = runTest {
        assertFails {
            quickJs {
                function("call") { error("Something wrong") }
                evaluate<Any?>("call()")
            }
        }.also {
            assertContains(it.message!!, "Something wrong")
        }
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

            assertTrue(caughtName.orEmpty().endsWith("IllegalArgumentException"))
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

            assertFails { evaluate<Any?>("app.version") }.also {
                assertContains(it.message!!, "Get not allowed")
            }
            assertFails { evaluate<Any?>("app.version = '1.0.0'") }.also {
                assertContains(it.message!!, "Set not allowed")
            }
            assertFails { evaluate<Any?>("app.launch()") }.also {
                assertContains(it.message!!, "Call not allowed")
            }
        }
    }
}
