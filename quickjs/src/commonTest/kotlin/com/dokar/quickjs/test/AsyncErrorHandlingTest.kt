package com.dokar.quickjs.test

import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AsyncErrorHandlingTest {
    @Test
    fun uncaughtWithAwait() = runTest {
        quickJs {
            asyncFunction("fetch") { error("Error occurred") }

            val error = assertFailsWith<IllegalStateException> { evaluate("await fetch()") }
            assertEquals("Error occurred", error.message)
        }
    }

    @Test
    fun uncaughtWithNoAwait() = runTest {
        quickJs {
            asyncFunction("fetch") { error("Error occurred") }

            val error = assertFailsWith<IllegalStateException> { evaluate("fetch()") }
            assertEquals("Error occurred", error.message)
        }
    }

    @Test
    fun withTryCatch() = runTest {
        quickJs {
            asyncFunction("fetch") { error("Error occurred") }

            val result = evaluate<String>(
                """
                    let result = null;
                    try {
                        await fetch()
                    } catch(e) {
                        result = "Caught";
                    }
                    result;
                """.trimIndent()
            )
            assertEquals("Caught", result)
        }
    }

    @Test
    fun withPromiseCatchNoAwait() = runTest {
        quickJs {
            asyncFunction("fetch") { error("Error occurred") }

            val result = evaluate<String>("fetch().catch((e) => {}); 'Caught';")
            assertEquals("Caught", result)
        }
    }

    @Test
    fun withPromiseCatch() = runTest {
        quickJs {
            asyncFunction("fetch") { error("Error occurred") }

            val result = evaluate<String>("await fetch().catch((e) => {}); 'Caught';")
            assertEquals("Caught", result)
        }
    }

    @Test
    fun jsAsyncFunctionPromiseCatch() = runTest {
        quickJs {
            val result = evaluate<String>(
                """
                    async function doSomething() {
                        throw Error("test error");
                    }

                    let errorMessage = null;
                    await doSomething().catch((e) => {
                        errorMessage = e.message;
                    });
                    errorMessage;
                """.trimIndent()
            )
            assertEquals("test error", result)
        }
    }

    @Test
    fun jobCancelingWithUncaughtNoAwait() = runTest {
        quickJs {
            var isDelayed = false
            asyncFunction("fetch") { error("Error occurred") }

            asyncFunction("delay") {
                delay(500)
                isDelayed = true
            }

            val error = assertFailsWith<IllegalStateException> {
                evaluate("delay(); fetch();")
            }
            assertEquals("Error occurred", error.message)
            assertFalse(isDelayed)
        }
    }

    @Test
    fun jobCancelingWithUncaughtAndAwait() = runTest {
        quickJs {
            var isDelayed = false
            asyncFunction("fetch") { error("Error occurred") }

            asyncFunction("delay") {
                delay(500)
                isDelayed = true
            }

            val error = assertFailsWith<IllegalStateException> {
                evaluate("delay(); await fetch();")
            }
            assertEquals("Error occurred", error.message)
            assertFalse(isDelayed)
        }
    }

    @Test
    fun jobCancelingWithUncaughtAndPromiseAll() = runTest {
        quickJs {
            var isDelayed = false
            asyncFunction("fetch") { error("Error occurred") }

            asyncFunction("delay") {
                delay(500)
                isDelayed = true
            }

            val error = assertFailsWith<IllegalStateException> {
                evaluate("await Promise.all([delay(), fetch()]);")
            }
            assertEquals("Error occurred", error.message)
            assertFalse(isDelayed)
        }
    }

    @Test
    fun jobExecutingWithCaught() = runTest {
        quickJs {
            var isDelayed = false
            asyncFunction("fetch") { error("Error occurred") }

            asyncFunction("delay") {
                delay(500)
                isDelayed = true
            }

            evaluate<Any?>("delay(); fetch().catch((e) => {});")
            assertTrue(isDelayed)
        }
    }

    @Test
    fun typeMappingErrorInAsyncFunc() = runTest {
        quickJs {
            var delayed = false
            val unsupported = Any()

            asyncFunction("fetch") { unsupported }

            asyncFunction("delay") {
                delay(100)
                delayed = true
            }

            val error = assertFailsWith<IllegalStateException> {
                evaluate("fetch(); delay();")
            }
            assertEquals(
                "Cannot find the kotlin type of object $unsupported (${unsupported::class}), " +
                    "did you forget to add a type converter for it?",
                error.message,
            )
            assertFalse(delayed)
        }
    }

    @Test
    fun unconvertibleResultInAsyncFunc() = runTest {
        quickJs {
            asyncFunction("fetch") { listOf(Any()) }

            val result = evaluate<String>(
                """
                    let result = null;
                    try {
                        await fetch()
                    } catch(e) {
                        result = e.message;
                    }
                    result;
                """.trimIndent()
            )
            val message = result.substringBefore('\n')
            assertTrue(
                message == "TypeError: Cannot convert java type 'java.lang.Object' to a js value." ||
                    message == "Cannot convert kotlin type 'kotlin.Any' to a js value.",
                "Unexpected error message: $message",
            )
        }
    }

    @Test
    fun resultOverMemoryLimitInAsyncFunc() = runTest {
        quickJs {
            memoryLimit = 1024 * 1024L
            val large = "a".repeat(2 * 1024 * 1024)
            asyncFunction("fetch") { large }

            val result = evaluate<String>(
                """
                    let result = null;
                    try {
                        await fetch()
                    } catch(e) {
                        result = e.message;
                    }
                    result;
                """.trimIndent()
            )
            assertEquals("InternalError: out of memory", result)
        }
    }

    @Test
    fun evaluateAfterUnhandledAsyncRejection() = runTest {
        quickJs(Dispatchers.Default) {
            asyncFunction("alwaysFails") { error("Expected rejection") }
            val error = assertFailsWith<IllegalStateException> {
                evaluate<Any?>("alwaysFails()")
            }
            assertEquals("Expected rejection", error.message)
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }
}
