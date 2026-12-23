package com.dokar.quickjs

import com.dokar.quickjs.binding.function
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test

@OptIn(ExperimentalForeignApi::class)
class StackThresholdProbeTest {
    @Test
    fun probe() {
        val caseName = getenv("QJS_PROBE_CASE")?.toKString() ?: return
        val script = when (caseName) {
            "array-eval" -> "let a = []; for (let i = 0; i < 100000; i++) a = [a]; a"
            "array-indirect-cycle" -> "const a = []; a.push([a]); a"
            "set-nested" -> "let s = 0; for (let i = 0; i < 100000; i++) s = new Set([s]); s"
            "map-nested" -> "let m = 0; for (let i = 0; i < 100000; i++) m = new Map([[0, m]]); m"
            "object-tojson-cycle" -> "const a = []; a.push([a]); a.toJSON = () => null; ({ a })"
            "binding-arg" -> "const a = []; a.push([a]); size(a)"
            "unhandled-rejection" -> "const a = []; a.push([a]); Promise.reject(a); 1"
            "object-nested" -> "let o = null; for (let i = 0; i < 5000; i++) o = { o }; o"
            "deep-js-then-convert" -> """
                const deep = []; deep.push([deep]);
                function dive() { try { return dive(); } catch (e) { return size(deep); } }
                dive();
            """.trimIndent()
            "js-recurse" -> "function r() { return r(); } r()"
            else -> error("Unknown case: $caseName")
        }

        try {
            runBlocking(Dispatchers.Unconfined) {
                quickJs(jobDispatcher = Dispatchers.Unconfined) {
                    maxStackSize = 10L * 1024 * 1024
                    function("size") { it.size }
                    evaluate<Any?>(script)
                }
            }
            println("PROBE_RESULT=NO_ERROR")
            throw AssertionError("Expected failure for $caseName")
        } catch (e: QuickJsException) {
            val header = e.message?.substringBefore('\n').orEmpty()
            val expected = when (caseName) {
                "js-recurse" -> header == "InternalError: stack overflow"
                "object-nested" -> header == "Unable to map objects nested too deeply." ||
                    header == "InternalError: stack overflow"
                else -> header == "Unable to map objects nested too deeply."
            }
            if (expected) {
                println("PROBE_RESULT=PASS($header)")
            } else {
                println("PROBE_RESULT=UNEXPECTED($header)")
                throw AssertionError("Unexpected error for $caseName: $header")
            }
        }
    }
}
