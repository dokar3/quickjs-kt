package com.dokar.quickjs.test

import com.dokar.quickjs.binding.function
import com.dokar.quickjs.binding.toJsObject
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * A value that a host function hands to a script is refused when it contains itself. A value that
 * is merely used in two places does not, and neither does one that has the identity hash code of
 * another.
 */
class SharedValuesTest {
    @Test
    fun valueUsedTwiceInAnAnswerIsNotACircularReference() = runTest {
        quickJs {
            val shared = listOf(1, 2)
            function("inAList") { listOf(shared, shared) }
            function("inAnArray") { arrayOf(shared, shared) }
            function("inASet") { setOf(listOf(shared), listOf(shared, shared)) }
            function("inAMap") { mapOf("first" to shared, "second" to shared) }
            function("inAnObject") { mapOf("first" to shared, "second" to shared).toJsObject() }
            function("asKeyAndValue") { mapOf(shared to shared) }
            // emptyList() is one object, so every answer with two empty lists is such an answer
            function("emptyLists") { listOf(emptyList<Int>(), emptyList<Int>()) }

            assertEquals("[[1,2],[1,2]]", evaluate<String>("JSON.stringify(inAList())"))
            assertEquals("[[1,2],[1,2]]", evaluate<String>("JSON.stringify(inAnArray())"))
            assertEquals("[[[1,2]],[[1,2],[1,2]]]", evaluate<String>("JSON.stringify([...inASet()])"))
            assertEquals("[[1,2],[1,2]]", evaluate<String>("JSON.stringify([...inAMap().values()])"))
            assertEquals(
                """{"first":[1,2],"second":[1,2]}""",
                evaluate<String>("JSON.stringify(inAnObject())"),
            )
            assertEquals("[[[1,2],[1,2]]]", evaluate<String>("JSON.stringify([...asKeyAndValue()])"))
            assertEquals("[[],[]]", evaluate<String>("JSON.stringify(emptyLists())"))
        }
    }

    @Test
    fun answerOfManyContainersIsNotRefused() = runTest {
        quickJs {
            // Identity hash codes are not unique. Among this many lists two have the same one on
            // a JVM, nearly every time.
            function("many") { List(MANY) { listOf(it) } }

            assertEquals(MANY, evaluate<Int>("many().length"))
        }
    }

    @Test
    fun valueUsedInManyPlacesIsNotRefused() = runTest {
        quickJs {
            val shared = listOf(1, 2)
            function("sameListManyTimes") { List(MANY) { shared } }

            assertEquals(MANY, evaluate<Int>("sameListManyTimes().length"))
            assertEquals("[1,2]", evaluate<String>("JSON.stringify(sameListManyTimes()[${MANY - 1}])"))
        }
    }

    @Test
    fun fewValuesUsedInEachOtherAgainAndAgainAreRefused() = runTest {
        quickJs {
            // Thirty-one lists, each with the one before in it twice. Converted place by place
            // that is 2^30 lists: it has to be given up, and long before the memory is
            function("doubled") {
                var list: List<Any?> = listOf(0)
                repeat(30) { list = listOf(list, list) }
                list
            }

            assertFails { evaluate<Any?>("doubled()") }
                .also { assertContains(it.message!!, "in too many places") }
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun valueThatContainsItselfIsStillRefused() = runTest {
        quickJs {
            function("throughAnother") {
                val shared = listOf(1, 2)
                val outer = mutableListOf<Any?>(shared, shared)
                outer.add(mapOf("back" to arrayOf(setOf(outer))))
                outer
            }

            assertFails { evaluate<Any?>("throughAnother()") }
                .also { assertContains(it.message!!, "circular reference") }
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    private companion object {
        const val MANY = 200_000
    }
}
