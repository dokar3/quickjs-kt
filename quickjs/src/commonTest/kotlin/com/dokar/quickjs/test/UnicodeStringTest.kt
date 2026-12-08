package com.dokar.quickjs.test

import com.dokar.quickjs.ModuleContent
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.binding.toJsObject
import com.dokar.quickjs.moduleLoader
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Verifies that valid Unicode survives every bridge path between Kotlin and QuickJS.
 */
class UnicodeStringTest {
    private val unicodeText = "ASCII 中文 e\u0301 😀 👩‍💻"

    /** Verifies source, result, supplementary-plane identifiers, and bytecode. */
    @Test
    fun evaluateAndBytecodePreserveUnicode() = runTest {
        quickJs {
            assertEquals(unicodeText, evaluate<String>("'$unicodeText'"))
            assertEquals(42, evaluate<Int>("const 𐐀 = 42; 𐐀"))

            val bytecode = compile("'$unicodeText'")
            assertEquals(unicodeText, evaluate<String>(bytecode))
        }
    }

    /** Verifies binding names, property names, arguments, results, and nested object keys. */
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

    /** Verifies Unicode propagation in JavaScript and Kotlin exception messages. */
    @Test
    fun exceptionsPreserveUnicode() = runTest {
        quickJs {
            val jsError = assertFailsWith<QuickJsException> {
                evaluate<Any?>("throw new Error('$unicodeText')")
            }
            assertContains(jsError.message.orEmpty(), unicodeText)

            function("抛出😀") { error(unicodeText) }
            val kotlinError = assertFailsWith<IllegalStateException> {
                evaluate<Any?>("globalThis['抛出😀']()")
            }
            assertEquals(unicodeText, kotlinError.message)
        }
    }

    /** Verifies Unicode in module names, module source, and compilation callbacks. */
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

    /** Texts that are not valid UTF-8 or end early as a C string: every 16-bit unit must cross. */
    private val unitTexts = listOf(
        "a\uD83Db",
        "\uDE00b",
        "a\uD83D",
        "\uDE00",
        // A whole pair, alone and before an unpaired surrogate
        "a😀b",
        "😀\uD83D",
        // Beside characters of two and of three bytes, and beside a zero character
        "é€\uD83Dé€",
        "a\u0000\uDE00",
        // At the end of a long text
        "é€😀x".repeat(100) + "\uD83D",
        // U+FFFD itself
        "a�b",
        "�\uDE00",
        // A zero character, and every code up to 255
        "before\u0000after",
        CharArray(256) { it.toChar() }.concatToString(),
    )

    private fun codes(text: String) = text.map { it.code }.joinToString(",")

    /** JavaScript that makes [text] from the codes of its units. */
    private fun made(text: String) = "String.fromCharCode(${codes(text)})"

    /** JavaScript that gives the codes of the units of the string that [expression] is. */
    private fun codesOf(expression: String) =
        "($expression).split('').map(unit => unit.charCodeAt(0)).join(',')"

    @Test
    fun evaluationResultKeepsUnpairedSurrogatesAndZeroCharacters() = runTest {
        quickJs {
            for (text in unitTexts) {
                assertEquals(codes(text), codes(evaluate<String>(made(text))))
            }
        }
    }

    @Test
    fun functionArgumentKeepsUnpairedSurrogatesAndZeroCharacters() = runTest {
        quickJs {
            var taken: Any? = null
            function("take") { taken = it[0] }

            for (text in unitTexts) {
                evaluate<Any?>("take(${made(text)})")
                assertEquals(codes(text), codes(taken as String))
            }
        }
    }

    @Test
    fun functionResultKeepsUnpairedSurrogatesAndZeroCharacters() = runTest {
        quickJs {
            function("give") { unitTexts[(it[0] as Number).toInt()] }

            for ((index, text) in unitTexts.withIndex()) {
                assertEquals(codes(text), evaluate<String>(codesOf("give($index)")))
            }
        }
    }

    @Test
    fun asyncFunctionKeepsUnpairedSurrogatesAndZeroCharacters() = runTest {
        quickJs {
            var taken: Any? = null
            asyncFunction("echo") {
                taken = it[0]
                it[0]
            }

            for (text in unitTexts) {
                assertEquals(codes(text), evaluate<String>(codesOf("await echo(${made(text)})")))
                assertEquals(codes(text), codes(taken as String))
            }
        }
    }
}
