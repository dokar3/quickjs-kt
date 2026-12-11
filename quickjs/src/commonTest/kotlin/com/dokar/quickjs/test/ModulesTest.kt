package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Suppress("DEPRECATION")
class ModulesTest {
    @Test
    fun codeAsModule() = runTest {
        quickJs {
            setupHelloModule()

            var result: String? = null
            function("returns") { result = it.first() as String}

            evaluate<Any?>(
                """
                    import * as hello from "hello";
                    returns(hello.greeting());
                """.trimIndent(),
                asModule = true,
            )
            assertEquals("Hi from the hello module!", result)
        }
    }

    @Test
    fun bytecodeAsModule() = runTest {
        quickJs {
            setupHelloModuleBytecode()

            var result: String? = null
            function("returns") { result = it.first() as String }

            evaluate<Any?>(
                """
                    import * as hello from "hello";
                    returns(hello.greeting());
                """.trimIndent(),
                asModule = true,
            )
            assertEquals("Hi from the hello module!", result)
        }
    }

    @Test
    fun withNoReturns() = runTest {
        quickJs {
            setupHelloModule()

            val result = evaluate<String?>(
                """
                    import * as hello from "hello";
                    hello.greeting();
                """.trimIndent(),
                asModule = true,
            )
            assertEquals(null, result)
        }
    }

    @Test
    fun returnsInBytecode() = runTest {
        quickJs {
            var result: String? = null
            function("returns") { result = it.first() as String }

            val bytecode = compile(
                code = "returns('OK');",
                asModule = true,
            )
            evaluate<Any?>(bytecode)
            assertEquals("OK", result)
        }
    }

    @Test
    fun nonModuleBytecodeAsModule() = runTest {
        quickJs {
            val helloModuleCode = """
                function greeting() {
                    return "Hi from the hello module!";
                }
            """.trimIndent()
            val bytecode = compile(
                code = helloModuleCode,
                filename = "hello",
                asModule = false,
            )
            addModule(bytecode)

            val error = assertFailsWith<QuickJsException> {
                evaluate<String>(
                    """
                        import * as hello from "hello";
                        returns(hello.greeting());
                    """.trimIndent(),
                    asModule = true,
                )
            }
            assertEquals(
                "ReferenceError: could not load module 'hello'",
                error.message?.substringBefore('\n'),
            )

        }
    }

    private fun QuickJs.setupHelloModule() {
        val helloModuleCode = """
                export function greeting() {
                    return "Hi from the hello module!";
                }
            """.trimIndent()
        addModule(name = "hello", code = helloModuleCode)
    }

    private fun QuickJs.setupHelloModuleBytecode() {
        val helloModuleCode = """
                export function greeting() {
                    return "Hi from the hello module!";
                }
            """.trimIndent()
        val bytecode = compile(
            code = helloModuleCode,
            filename = "hello",
            asModule = true,
        )
        addModule(bytecode)
    }
}
