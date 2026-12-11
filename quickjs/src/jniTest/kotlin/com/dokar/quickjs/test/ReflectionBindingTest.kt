package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.JsObject
import com.dokar.quickjs.binding.canBeCalledAsSuspend
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.converter.JsObjectConverter
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.Continuation
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReflectionBindingTest {
    @Test
    fun bindInstance(): Unit = runTest {
        quickJs {
            val instance = TestClass()
            define("instance", TestClass::class.java, instance)
            assertTrue(evaluate("instance.privateField === undefined"))
            assertEquals(instance.publicField, evaluate("instance.publicField"))
            val error = assertFailsWith<QuickJsException> { evaluate("instance.privateFunc()") }
            assertEquals("TypeError: not a function", error.message?.substringBefore('\n'))
            assertEquals(instance.publicFunc(), evaluate("instance.publicFunc()"))
        }
    }

    @Test
    fun bindInstanceWithSuspendFunc(): Unit = runTest {
        quickJs {
            val instance = ClassWithSuspendFunc()
            define("instance", ClassWithSuspendFunc::class.java, instance)

            assertEquals("Hello", evaluate("await instance.greet()"))
            assertEquals("No response", evaluate("await instance.fetch('whatever')"))
            assertEquals(
                "No response",
                evaluate("await instance.fetchWithoutSuspendCalls('whatever')")
            )
        }
    }

    @Test
    fun functionParameters(): Unit = runTest {
        quickJs {
            val instance = Functions()
            define<Functions>("functions", instance)
            evaluate<Any?>(
                """
                    functions.boolean(true)
                    functions.int(1)
                    functions.long(2)
                    functions.float(1.5)
                    functions.double(2.5)
                    functions.string("hi")
                    functions.array([1, 2])
                    functions.set(new Set([3]))
                    functions.map(new Map([["a", 1]]))
                    functions.objects({ b: 2 })
                    functions.multiple(0, 1, 2.5, "string", [4])
                """.trimIndent()
            )
            assertEquals(
                listOf<Pair<String, Any?>>(
                    "boolean" to true,
                    "int" to 1,
                    "long" to 2L,
                    "float" to 1.5f,
                    "double" to 2.5,
                    "string" to "hi",
                    "array" to listOf(1L, 2L),
                    "set" to setOf(3L),
                    "map" to mapOf("a" to 1L),
                    "objects" to mapOf("b" to 2L),
                    "multiple" to listOf(0, 1L, 2.5f, "string", listOf(4L)),
                ),
                instance.calls,
            )
        }
    }

    @Test
    fun canMethodsBeCalledAsSuspend() {
        val methods = SuspendFunctions::class.java.methods.associateBy { it.name }
        assertTrue(methods["realSuspend"]!!.canBeCalledAsSuspend())
        assertTrue(methods["realSuspendWithArgs"]!!.canBeCalledAsSuspend())
        assertFalse(methods["notSuspend"]!!.canBeCalledAsSuspend())
        assertFalse(methods["likelyButNotSuspend"]!!.canBeCalledAsSuspend())
        assertTrue(methods["compiledSuspend"]!!.canBeCalledAsSuspend())
        assertTrue(methods["compiledSuspendWithArgs"]!!.canBeCalledAsSuspend())
    }

    @Test
    fun convertCustomTypes() = runTest {
        quickJs {
            addTypeConverters(FetchParamsConverter)

            define<HttpFetch>("http", HttpFetch())

            val syncResult = evaluate<String>(
                """
                    http.fetchSync({ url: "https://example.com", method: "GET" })
                """.trimIndent()
            )
            assertEquals("Fetched https://example.com", syncResult)

            val result = evaluate<String>(
                """
                    await http.fetch({ url: "https://example.com", method: "GET" })
                """.trimIndent()
            )
            assertEquals("Fetched https://example.com", result)
        }
    }


    @Suppress("unused")
    private class TestClass {
        private val privateField = 0

        @JvmField
        val publicField = 0

        private fun privateFunc() {}

        fun publicFunc(): Int {
            return 0
        }
    }

    @Suppress("unused")
    private class Functions {
        val calls = mutableListOf<Pair<String, Any?>>()

        fun boolean(arg: Boolean) { calls += "boolean" to arg }
        fun int(arg: Int) { calls += "int" to arg }
        fun long(arg: Long) { calls += "long" to arg }
        fun float(arg: Float) { calls += "float" to arg }
        fun double(arg: Double) { calls += "double" to arg }
        fun string(arg: String) { calls += "string" to arg }
        fun array(arg: List<Any?>) { calls += "array" to arg }
        fun set(arg: Set<*>) { calls += "set" to arg }
        fun map(arg: Map<*, *>) { calls += "map" to arg }
        fun objects(arg: Map<*, *>) { calls += "objects" to arg }
        fun multiple(int: Int, long: Long, float: Float, string: String, arr: List<*>) {
            calls += "multiple" to listOf(int, long, float, string, arr)
        }
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private class ClassWithSuspendFunc {
        suspend fun greet(): String {
            delay(100)
            return "Hello"
        }

        suspend fun fetch(url: String): String {
            delay(100)
            return "No response"
        }

        suspend fun fetchWithoutSuspendCalls(url: String): String {
            return "No response"
        }
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private class SuspendFunctions {
        suspend fun realSuspend() {}
        suspend fun realSuspendWithArgs(name: String) {}
        fun notSuspend() {}
        fun likelyButNotSuspend(continuation: Continuation<*>) {}
        fun compiledSuspend(continuation: Continuation<*>): Any? = null
        fun compiledSuspendWithArgs(name: String, continuation: Continuation<*>): Any? = null
    }

    private data class FetchParams(
        val url: String,
        val method: String,
    )

    @Suppress("unused")
    private class HttpFetch {
        fun fetchSync(params: FetchParams) = "Fetched ${params.url}"
        suspend fun fetch(params: FetchParams): String = "Fetched ${params.url}"
    }

    private object FetchParamsConverter : JsObjectConverter<FetchParams> {
        override val targetType: KType = typeOf<FetchParams>()

        override fun convertToTarget(value: JsObject): FetchParams = FetchParams(
            url = value["url"] as String,
            method = value["method"] as String,
        )
    }
}