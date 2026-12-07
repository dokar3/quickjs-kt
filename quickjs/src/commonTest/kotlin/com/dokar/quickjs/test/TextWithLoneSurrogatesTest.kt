package com.dokar.quickjs.test

import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A JavaScript string and a Kotlin string are both rows of 16-bit units, and both may hold a
 * surrogate that stands alone: a high one with no low one after it, or a low one with no high one
 * before it. Text made from bytes that are not text, or cut in the middle of a character, has
 * them. Such a text must cross between the two as it is. On Kotlin/Native every such surrogate
 * arrived as U+FFFD, and from script to Kotlin as three of them.
 */
class TextWithLoneSurrogatesTest {
    private val texts = listOf(
        "a\uD83Db",
        "\uDE00b",
        "a\uD83D",
        "\uDE00",
        // A pair is one character and was always kept
        "a😀b",
        "😀\uD83D",
        // Beside characters of two and of three bytes, and beside a zero character
        "é€\uD83Dé€",
        "a\u0000\uDE00",
        // At the end of a long text
        "é€😀x".repeat(100) + "\uD83D",
        // U+FFFD itself is a character like any other
        "a�b",
        "�\uDE00",
    )

    /** JavaScript that makes [text] from the numbers of its units. */
    private fun made(text: String) = "String.fromCharCode(${codes(text)})"

    private fun codes(text: String) = text.map { it.code }.joinToString(",")

    /** JavaScript that gives the numbers of the units of the string that [expression] is. */
    private fun codesOf(expression: String) =
        "($expression).split('').map(unit => unit.charCodeAt(0)).join(',')"

    @Test
    fun evaluationResult() = runTest {
        quickJs {
            for (text in texts) {
                assertEquals(codes(text), codes(evaluate<String>(made(text))))
            }
        }
    }

    @Test
    fun functionArgument() = runTest {
        quickJs {
            var taken: Any? = null
            function("take") { taken = it[0] }

            for (text in texts) {
                evaluate<Any?>("take(${made(text)})")
                assertEquals(codes(text), codes(taken as String))
            }
        }
    }

    @Test
    fun functionResult() = runTest {
        quickJs {
            function("give") { texts[(it[0] as Number).toInt()] }

            for ((index, text) in texts.withIndex()) {
                assertEquals(codes(text), evaluate<String>(codesOf("give($index)")))
            }
        }
    }

    @Test
    fun asyncFunctionArgumentAndResult() = runTest {
        quickJs {
            var taken: Any? = null
            asyncFunction("echo") {
                taken = it[0]
                it[0]
            }

            for (text in texts) {
                assertEquals(codes(text), evaluate<String>(codesOf("await echo(${made(text)})")))
                assertEquals(codes(text), codes(taken as String))
            }
        }
    }
}
