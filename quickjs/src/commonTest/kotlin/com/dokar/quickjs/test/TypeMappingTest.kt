package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.JsObject
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.binding.toJsObject
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TypeMappingTest {
    @Test
    fun jsReturns() = runTest {
        quickJs {
            assertEquals(null, evaluate<Any?>("null"))
            assertEquals(null, evaluate<Any?>("undefined"))
            assertEquals(false, evaluate("false"))
            assertEquals("hello", evaluate("""'hello'"""))
            assertEquals(1, evaluate("""1"""))
            assertEquals(1L, evaluate("""1"""))
            assertEquals(1.0f, evaluate("""1.0"""))
            assertEquals(1.1f, evaluate("""1.1"""))
            assertEquals(1.0, evaluate("""1.0"""))
            assertEquals(1.1, evaluate("""1.1"""))
            assertContentEquals(listOf<Any?>(0L, 1L, null), evaluate("[0, 1, null]"))
            assertEquals(linkedSetOf(0L, 1L), evaluate("new Set([0, 1])"))
            assertEquals(
                mapOf(0L to "Red", 1L to "Pink"),
                evaluate("new Map([[0, 'Red'], [1, 'Pink']])")
            )
            val result = evaluate<JsObject>(
                """
                    const result = { ok: false, error: 'Seems good' };
                    result
                """.trimIndent()
            )
            assertEquals(mapOf("ok" to false, "error" to "Seems good").toJsObject(), result)
        }
    }

    @Test
    fun ktReturns() = runTest {
        quickJs {
            val unsupported = Any()
            function("returnsBoolean") { false }
            function("returnsByte") { 1.toByte() }
            function("returnsShort") { 1.toShort() }
            function("returnsInt") { 1 }
            function("returnsLong") { 1L }
            function("returnsFloat") { 1.2f }
            function("returnsDouble") { 1.2 }
            function("returnsString") { "hello" }
            function("returnsArray") { arrayOf("hello") }
            function("returnsUnsupportedArray") { arrayOf("hello", unsupported) }
            function("returnsList") { listOf("hello") }
            function("returnsSet") { setOf("hello") }
            function("returnsMap") { mapOf("hello" to "world") }
            function("returnsJsObject") { mapOf("hello" to "world").toJsObject() }
            function("returnsAny") { unsupported }

            assertEquals(false, evaluate("returnsBoolean()"))
            assertEquals(1, evaluate("returnsByte()"))
            assertEquals(1, evaluate("returnsShort()"))
            assertEquals(1, evaluate("returnsInt()"))
            assertEquals(1L, evaluate("returnsLong()"))
            assertEquals(1.2f, evaluate("returnsFloat()"))
            assertEquals(1.2, evaluate("returnsDouble()"))
            assertEquals("hello", evaluate("returnsString()"))
            assertContentEquals(listOf<Any?>("hello"), evaluate("returnsArray()"))
            val unsupportedArrayError = assertFailsWith<QuickJsException> {
                evaluate("returnsUnsupportedArray()")
            }
            val unsupportedArrayMessage = unsupportedArrayError.message?.substringBefore('\n')
            assertTrue(
                unsupportedArrayMessage == "TypeError: Cannot convert java type 'java.lang.Object' to a js value." ||
                    unsupportedArrayMessage == "Cannot convert kotlin type 'kotlin.Any' to a js value.",
                "Unexpected error message: $unsupportedArrayMessage",
            )
            assertContentEquals(listOf<Any?>("hello"), evaluate("returnsList()"))
            assertEquals(setOf("hello"), evaluate("returnsSet()"))
            assertEquals(mapOf("hello" to "world"), evaluate("returnsMap()"))
            assertEquals("world", evaluate("returnsJsObject().hello"))
            val anyError = assertFailsWith<IllegalStateException> { evaluate("returnsAny()") }
            assertEquals(
                "Cannot find the kotlin type of object $unsupported (${unsupported::class}), " +
                    "did you forget to add a type converter for it?",
                anyError.message,
            )
        }
    }

    @Test
    fun jsPassesNumbers() = runTest {
        quickJs {
            val ints = mutableListOf<Any?>()
            val floats = mutableListOf<Any?>()
            function("ints") { ints += it[0] }
            function("floats") { floats += it[0] }
            evaluate<Any?>("ints(1); floats(1.0); floats(1.1)")
            assertEquals(listOf<Any?>(1L), ints)
            assertEquals(listOf<Any?>(1L, 1.1), floats)
        }
    }

    @Test
    fun jsPassesBooleans() = runTest {
        quickJs {
            val received = mutableListOf<Any?>()
            function("booleans") { received += it[0] }
            evaluate<Any?>("booleans(false); booleans(true)")
            assertEquals(listOf<Any?>(false, true), received)
        }
    }

    @Test
    fun jsPassesStrings() = runTest {
        quickJs {
            var received: Any? = null
            function("strings") { received = it[0] }
            evaluate<Any?>("strings('Hello')")
            assertEquals("Hello", received)
        }
    }

    @Test
    fun jsPassesArrays() = runTest {
        quickJs {
            var received: Any? = null
            function("arrays") { received = it[0] }
            evaluate<Any?>(
                """
                    arrays([
                        1,
                        1.2,
                        false,
                        "hello",
                        [1, 2],
                        null,
                        undefined,
                    ])
                """.trimIndent()
            )
            assertEquals(
                listOf(1L, 1.2, false, "hello", listOf(1L, 2L), null, null),
                received,
            )
        }
    }

    @Test
    fun jsArrayWithThrowingLength() = runTest {
        quickJs {
            val error = assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    "new Proxy([], { get(t, k) { if (k === 'length') throw new Error('no length'); return t[k]; } })"
                )
            }
            assertEquals("Error: no length", error.message?.substringBefore('\n'))
        }
    }

    @Test
    fun jsArrayWithInvalidLength() = runTest {
        quickJs {
            val error = assertFailsWith<QuickJsException> {
                evaluate<Any?>("new Proxy([], { get: (t, k) => k === 'length' ? 2 ** 32 + 1 : t[k] })")
            }
            assertEquals("Invalid array length: 4294967297", error.message)
        }
    }

    @Test
    fun jsPassesSets() = runTest {
        quickJs {
            var received: Any? = null
            function("sets") { received = it[0] }
            evaluate<Any?>("sets(new Set([0, 1]))")
            assertEquals(setOf(0L, 1L), received)
        }
    }

    @Test
    fun jsPassesObjectsAndMaps() = runTest {
        quickJs {
            val received = mutableListOf<Any?>()
            function("objects") { received += it[0] }
            evaluate<Any?>(
                """
                    objects(new Map([["ok", false], ["error", "Nothing"]]))
                    objects({ ok: false, error: "Nothing" })
                """.trimIndent()
            )
            val expected = mapOf("ok" to false, "error" to "Nothing")
            assertEquals(listOf<Any?>(expected, expected.toJsObject()), received)
        }
    }

    @Test
    fun jsNestedObjects() = runTest {
        quickJs {
            val result = evaluate<Map<Any?, Any?>>(
                """
                const obj = {
                    id: 1,
                    request: {
                        method: "GET",
                        http: {
                            http_proxy: "NO_PROXY",
                        },
                    },
                    response: {
                        status: 200,
                    }
                };
                obj;
            """.trimIndent()
            )
            assertEquals(1L, result["id"])
            val request = result["request"] as Map<*, *>
            assertEquals(request["method"], "GET")
            assertEquals((request["http"] as Map<*, *>)["http_proxy"], "NO_PROXY")
            val response = result["response"] as Map<*, *>
            assertEquals(200L, response["status"])
        }
    }

    @Test
    fun ktNestedObjects() = runTest {
        quickJs {
            val request = mutableMapOf<String, Any?>()
            request["request"] = mapOf(
                "url" to "https://www.example.com",
                "method" to "GET",
                "headers" to mapOf(
                    "Content-Type" to "application/json",
                ),
            )

            function("getRequest") { request }

            assertEquals(request, evaluate("getRequest()"))
        }
    }

    @Test
    fun jsListNodes() = runTest {
        quickJs {
            val error = assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    """
                        const head = { prev: null, next: null, val: 0 };
                        const next = { prev: null, next: null, val: 1 }
                        const tail = { prev: null, next: null, val: 2 }
                        head.next = next;
                        next.prev = head;
                        next.next = tail;
                        tail.prev = next;
                        head;
                    """.trimIndent()
                )
            }
            assertEquals("TypeError: circular reference", error.message?.substringBefore('\n'))
        }
    }

    @Test
    fun jsCircularRefObjects() = runTest {
        quickJs {
            val error = assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    """
                        const object = {};
                        object.self = object;
                        object;
                    """.trimIndent()
                )
            }
            assertEquals("TypeError: circular reference", error.message?.substringBefore('\n'))

            val globalThis = evaluate<Map<Any?, Any?>>("globalThis")
            assertEquals("[object global]", globalThis["globalThis"])
        }
    }

    @Test
    fun jsCircularRefArrays() = runTest {
        val scripts = listOf(
            "const a = []; a.push(a); a",
            "const a = []; a.push(a); new Set([a])",
            "const a = []; a.push(a); new Map([[1, a]])",
            "const s = new Set(); s.add(s); s",
            "const m = new Map(); m.set(1, m); m",
            "const m = new Map(); m.set(m, 1); m",
            // toJSON hides the cycle from the JSON.stringify check of objects
            "const a = []; a.push(a); a.toJSON = () => null; ({ a })",
        )
        for (script in scripts) {
            val error = assertFailsWith<QuickJsException>(script) { quickJs { evaluate<Any?>(script) } }
            assertEquals(
                "Unable to map objects with circular reference.",
                error.message?.substringBefore('\n'),
                script,
            )
        }
    }

    @Test
    fun jsTooDeeplyNestedArrays() = runTest {
        val scripts = listOf(
            "const a = []; a.push([a]); a",
            "let a = []; for (let i = 0; i < 100000; i++) a = [a]; a",
            "const a = []; a.push([a]); size(a)",
            "const a = []; a.push([a]); throw a",
            "const a = []; a.push([a]); Promise.reject(a); 1",
            "const a = []; a.push([a]); (async () => { throw a })(); 1",
        )
        for (script in scripts) {
            val error = assertFailsWith<QuickJsException>(script) {
                quickJs {
                    function("size") { it.size }
                    evaluate<Any?>(script)
                }
            }
            assertEquals(
                "Unable to map objects nested too deeply.",
                error.message?.substringBefore('\n'),
                script,
            )
        }
    }

    @Test
    fun ktCircularRefObjects() = runTest {
        quickJs {
            function("circularRefArray") {
                val arr = arrayOf<Any?>(null)
                arr[0] = arr
                arr
            }

            function("circularRefList") {
                val list = mutableListOf<Any?>(null)
                list[0] = list
                list
            }

            function("circularRefSet") {
                val set = mutableSetOf<Any?>()
                set.add(set)
                set
            }

            function("circularRefMap") {
                val map = mutableMapOf<String, Map<*, *>?>()
                map["next"] = map
                map
            }

            for (call in listOf("circularRefArray()", "circularRefList()", "circularRefSet()", "circularRefMap()")) {
                val error = assertFailsWith<QuickJsException> { evaluate<Any?>(call) }
                val header = error.message?.substringBefore('\n')
                assertTrue(
                    header == "Error: Unable to map objects with circular reference." ||
                        header == "Unable to map objects with circular reference.",
                    "Unexpected error for $call: $header",
                )
            }
        }
    }

    @Test
    fun ktDeepLevelCircularRefs() = runTest {
        quickJs {
            function("circularRefArray") {
                val arr = arrayOf<Any?>(null)
                arr[0] = listOf(arrayOf(arr))
                arr
            }

            function("circularRefList") {
                val list = mutableListOf<Any?>(null)
                list[0] = arrayOf(1, 2, list)
                list
            }

            function("circularRefSet") {
                val set = mutableSetOf<Any?>()
                set.add(arrayOf(setOf(1, set)))
                set
            }

            function("circularRefMap") {
                val map = mutableMapOf<String, Any?>()
                map["next"] = arrayOf(map)
                map
            }

            for (call in listOf("circularRefArray()", "circularRefList()", "circularRefSet()", "circularRefMap()")) {
                val error = assertFailsWith<QuickJsException> { evaluate<Any?>(call) }
                val header = error.message?.substringBefore('\n')
                assertTrue(
                    header == "Error: Unable to map objects with circular reference." ||
                        header == "Unable to map objects with circular reference.",
                    "Unexpected error for $call: $header",
                )
            }
        }
    }

    @Test
    fun typedParameters() = runTest {
        quickJs {
            function<String, String>("greet") { "Hello, $it!" }

            function<String?, String>("nullableGreet") { "Hello, $it!" }

            asyncFunction<String, String>("greetAsync") { "Hello, $it!" }

            define("http") {
                function<String, String>("fetchSync") { "OK" }

                asyncFunction<String, String>("fetch") { "OK" }
            }

            val missingParam = assertFailsWith<QuickJsException> { evaluate<String>("greet()") }
            assertEquals(
                "Function 'greet' requires 1 parameter but none was passed.",
                missingParam.message?.substringBefore('\n'),
            )
            val extraParams = assertFailsWith<QuickJsException> { evaluate<String>("greet(1, 2)") }
            assertEquals(
                "Function 'greet' requires 1 parameter but 2 were passed.",
                extraParams.message?.substringBefore('\n'),
            )
            val nullParam = assertFailsWith<QuickJsException> { evaluate<String>("greet(null)") }
            assertEquals(
                "Function 'greet' requires 1 non-null parameter but null was passed.",
                nullParam.message?.substringBefore('\n'),
            )
            assertEquals("Hello, null!", evaluate<String>("""nullableGreet(null)"""))
            assertEquals("Hello, Jack!", evaluate<String>("""greet("Jack")"""))
            assertEquals("Hello, Jack!", evaluate<String>("""await greetAsync("Jack")"""))

            assertEquals("OK", evaluate<String>("""http.fetchSync("something")"""))
            assertEquals("OK", evaluate<String>("""await http.fetch("something")"""))
        }
    }

    @Test
    fun typeParametersWithAutoCasting() = runTest {
        quickJs {
            function<Int, Int>("numberToInt") { it }
            function<Short, Short>("numberToShort") { it }
            function<Byte, Byte>("numberToByte") { it }
            function<Float, Float>("numberToFloat") { it }

            assertEquals(10, evaluate("numberToInt(10)"))
            assertEquals(10.toShort(), evaluate("numberToShort(10)"))
            assertEquals(10.toByte(), evaluate("numberToByte(10)"))
            assertEquals(1.5f, evaluate("numberToFloat(1.5)"))
        }
    }

    @Test
    fun ktCollectionAndJsObjectConversionErrorsPropagate() = runTest {
        quickJs {
            function("unsupportedJsObjectValue") {
                mapOf<String, Any?>("bad" to Any()).toJsObject()
            }

            function("circularJsObject") {
                val map = mutableMapOf<String, Any?>()
                val jsObject = map.toJsObject()
                map["self"] = jsObject
                jsObject
            }

            function("unsupportedSetElement") {
                setOf<Any?>(Any())
            }

            function("unsupportedNestedSetInArray") {
                arrayOf<Any?>(setOf<Any?>(Any()))
            }

            assertFailsWith<QuickJsException> {
                evaluate<Any?>("unsupportedJsObjectValue()")
            }
            val circularError = assertFailsWith<QuickJsException> {
                evaluate<Any?>("circularJsObject()")
            }
            val circularHeader = circularError.message?.substringBefore('\n')
            assertTrue(
                circularHeader == "Error: Unable to map objects with circular reference." ||
                    circularHeader == "Unable to map objects with circular reference.",
                "Unexpected error: $circularHeader",
            )
            assertFailsWith<QuickJsException> {
                evaluate<Any?>("unsupportedSetElement()")
            }
            assertFailsWith<QuickJsException> {
                evaluate<Any?>("unsupportedNestedSetInArray()")
            }
        }
    }
}