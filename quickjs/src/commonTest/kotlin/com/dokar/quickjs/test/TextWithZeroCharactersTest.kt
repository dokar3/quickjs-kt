package com.dokar.quickjs.test

import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A zero character is a character like any other in a JavaScript string and in a Kotlin string, so
 * a text that has one must cross between the two whole. On Kotlin/Native it used to be cut at its
 * first zero character, in both directions, because it was handed over as a C string.
 */
class TextWithZeroCharactersTest {
    private val text = "before\u0000after"

    @Test
    fun evaluationResult() = runTest {
        quickJs {
            assertEquals(text, evaluate<String>("'before' + String.fromCharCode(0) + 'after'"))
        }
    }

    @Test
    fun functionArgument() = runTest {
        quickJs {
            var taken: Any? = null
            function("take") { taken = it[0] }

            evaluate<Any?>("take('before' + String.fromCharCode(0) + 'after')")

            assertEquals(text, taken)
        }
    }

    @Test
    fun functionResult() = runTest {
        quickJs {
            function("give") { text }

            assertEquals(codesOf(text), evaluate<String>("${CODES_OF}; codesOf(give())"))
        }
    }

    @Test
    fun asyncFunctionArgumentAndResult() = runTest {
        quickJs {
            asyncFunction("echo") { it[0] }

            val echoed = evaluate<String>("await echo('before' + String.fromCharCode(0) + 'after')")

            assertEquals(text, echoed)
        }
    }

    @Test
    fun everyCharacterCodeUpTo255() = runTest {
        // Text made of raw bytes, one character for each: zero is the first of them
        val bytes = CharArray(256) { it.toChar() }.concatToString()
        quickJs {
            function("echo") { it[0] }

            val echoed = evaluate<String>(
                """
                let text = '';
                for (let code = 0; code < 256; code++) text += String.fromCharCode(code);
                echo(text)
                """.trimIndent()
            )

            assertEquals(codesOf(bytes), codesOf(echoed))
        }
    }

    private fun codesOf(text: String): String = text.map { it.code }.joinToString(",")

    private companion object {
        /** The character codes of a text as the script sees it, so that nothing is lost on the way back. */
        const val CODES_OF =
            "function codesOf(text) { const codes = []; for (let i = 0; i < text.length; i++) codes.push(text.charCodeAt(i)); return codes.join(','); }"
    }
}
