package com.dokar.quickjs.test

import com.dokar.quickjs.ModuleContent
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.binding.toJsObject
import com.dokar.quickjs.moduleLoader
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UnicodeStringTest {
    private val unicodeText = "ASCII 中文 e\u0301 😀 👩‍💻"

    @Test
    fun evaluateAndBytecodePreserveUnicode() = runTest {
        quickJs {
            assertEquals(unicodeText, evaluate<String>("'$unicodeText'"))
            assertEquals(42, evaluate<Int>("const 𐐀 = 42; 𐐀"))

            val bytecode = compile("'$unicodeText'")
            assertEquals(unicodeText, evaluate<String>(bytecode))
        }
    }

    @Test
    fun bindingsAndObjectsPreserveUnicode() = runTest {
        quickJs {
            function("函数😀") { args -> args.single() }
            define("对象😀") {
                property("属性😀") {
                    getter { unicodeText }
                }
                function("回声😀") { args -> args.single() }
            }
            function("返回对象😀") {
                mapOf("键😀" to unicodeText).toJsObject()
            }

            assertEquals(
                unicodeText,
                evaluate<String>("globalThis['函数😀']('$unicodeText')"),
            )
            assertEquals(
                unicodeText,
                evaluate<String>("globalThis['对象😀']['属性😀']"),
            )
            assertEquals(
                unicodeText,
                evaluate<String>("globalThis['对象😀']['回声😀']('$unicodeText')"),
            )
            val result = evaluate<Map<String, Any?>>("globalThis['返回对象😀']()")
            assertEquals(unicodeText, result["键😀"])
        }
    }

    @Test
    fun exceptionsPreserveUnicode() = runTest {
        quickJs {
            val jsError = assertFailsWith<QuickJsException> {
                evaluate<Any?>("throw new Error('$unicodeText')")
            }
            assertEquals("Error: $unicodeText", jsError.message?.substringBefore('\n'))

            function("抛出😀") { error(unicodeText) }
            val kotlinError = assertFailsWith<IllegalStateException> {
                evaluate<Any?>("globalThis['抛出😀']()")
            }
            assertEquals(unicodeText, kotlinError.message)
        }
    }

    @Test
    fun moduleLoaderPreservesUnicode() = runTest {
        val moduleName = "模块😀"
        val loaded = mutableListOf<String>()
        val compiled = mutableListOf<String>()
        val loader = moduleLoader {
            load { name, _ ->
                loaded += name
                if (name == moduleName) {
                    ModuleContent.Source("export const value = '$unicodeText';")
                } else {
                    null
                }
            }
            onCompiled { name, _ -> compiled += name }
        }

        var result: String? = null
        quickJs(moduleLoader = loader) {
            function("捕获😀") { args -> result = args.single() as String }
            evaluate<Any?>(
                code = """
                    import { value } from '$moduleName';
                    globalThis['捕获😀'](value);
                """.trimIndent(),
                filename = "入口😀",
                asModule = true,
            )
        }

        assertEquals(unicodeText, result)
        assertEquals(listOf(moduleName), loaded)
        assertEquals(listOf(moduleName), compiled)
    }

    private val unitTexts = listOf("a\u0000b", "é€😀\uD83D", "\uDE00a")

    private fun units(text: String) = text.map { it.code }

    private fun fromUnits(text: String) = "String.fromCharCode(${units(text).joinToString()})"

    @Test
    fun javaScriptTextKeepsZeroCharactersAndLoneSurrogates() = runTest {
        quickJs {
            for (text in unitTexts) {
                assertEquals(units(text), units(evaluate<String>(fromUnits(text))))

                val returnedError = assertIs<QuickJsException>(
                    evaluate<Any?>("new Error(${fromUnits(text)})"),
                )
                assertEquals(
                    units("Error: $text"),
                    units(returnedError.message.orEmpty().substringBefore('\n')),
                )

                val thrownError = assertFailsWith<QuickJsException> {
                    evaluate<Any?>("throw new Error(${fromUnits(text)})")
                }
                assertEquals(
                    units("Error: $text"),
                    units(thrownError.message.orEmpty().substringBefore('\n')),
                )
            }
        }
    }

    @Test
    fun kotlinTextKeepsZeroCharactersAndLoneSurrogates() = runTest {
        quickJs {
            var text = ""
            function("give") { text }
            function("fail") { error(text) }

            for (sample in unitTexts) {
                text = sample
                val expected = fromUnits(sample)
                assertTrue(evaluate<Boolean>("give() === $expected"))
                assertTrue(evaluate<Boolean>("try { fail() } catch (e) { e.message === $expected }"))
            }
        }
    }
}
