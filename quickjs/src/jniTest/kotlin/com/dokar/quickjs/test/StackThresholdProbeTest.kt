package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test

private val PROBE_THRESHOLDS_KB = listOf(0, 4, 8, 16, 24, 32, 48, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256)
private val PROBE_RESERVES_KB = listOf(0, 4, 8, 16, 24, 32, 48, 64, 80, 96, 112, 128, 160, 192, 224, 256)

private val CONVERSION_CASES = listOf(
    "array-eval" to "let a = []; for (let i = 0; i < 100000; i++) a = [a]; a",
    "array-indirect-cycle" to "const a = []; a.push([a]); a",
    "set-nested" to "let s = 0; for (let i = 0; i < 100000; i++) s = new Set([s]); s",
    "map-nested" to "let m = 0; for (let i = 0; i < 100000; i++) m = new Map([[0, m]]); m",
    "object-tojson-cycle" to "const a = []; a.push([a]); a.toJSON = () => null; ({ a })",
    "binding-arg" to "const a = []; a.push([a]); size(a)",
    "unhandled-rejection" to "const a = []; a.push([a]); Promise.reject(a); 1",
    "deep-js-then-convert" to """
        const deep = []; deep.push([deep]);
        function dive() { try { return dive(); } catch (e) { return size(deep); } }
        dive();
    """.trimIndent(),
)

private const val JS_RECURSE_SCRIPT = "function r() { return r(); } r()"
private const val THREAD_STACK_BYTES = 1024 * 1024L

object StackThresholdProbeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val caseName = args.getOrNull(0) ?: error("Missing case name")
        val script = if (caseName == "js-recurse") {
            JS_RECURSE_SCRIPT
        } else {
            CONVERSION_CASES.firstOrNull { it.first == caseName }?.second
                ?: error("Unknown case: $caseName")
        }
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(null, runnable, "probe-1m", THREAD_STACK_BYTES)
        }
        try {
            val status = executor.submit<Pair<Int, String>> {
                try {
                    runBlocking(Dispatchers.Unconfined) {
                        quickJs(jobDispatcher = Dispatchers.Unconfined) {
                            maxStackSize = 10L * 1024 * 1024
                            function("size") { it.size }
                            evaluate<Any?>(script)
                        }
                    }
                    3 to "NO_ERROR"
                } catch (e: QuickJsException) {
                    val header = e.message?.substringBefore('\n').orEmpty()
                    val expected = when (caseName) {
                        "js-recurse" -> header == "InternalError: stack overflow"
                        else -> header == "Unable to map objects nested too deeply."
                    }
                    if (expected) {
                        0 to "PASS($header)"
                    } else {
                        3 to "UNEXPECTED_QJS($header)"
                    }
                } catch (e: StackOverflowError) {
                    2 to "SOE"
                } catch (e: Throwable) {
                    3 to "ERR(${e::class.simpleName}: ${e.message?.substringBefore('\n')})"
                }
            }.get(15, TimeUnit.SECONDS)
            println("RESULT=${status.second}")
            kotlin.system.exitProcess(status.first)
        } finally {
            executor.shutdownNow()
        }
    }
}

class StackThresholdProbeTest {
    @Test
    fun probe() {
        if (System.getenv("QJS_PROBE_RUN") != "1") return

        val javaBin = ProcessHandle.current().info().command().orElse("java")
        val classpath = System.getProperty("java.class.path")

        println("=== JVM Stack Threshold Probe (os=${System.getProperty("os.name")}, arch=${System.getProperty("os.arch")}, java=${System.getProperty("java.version")}, threadStack=${THREAD_STACK_BYTES / 1024}KB) ===")

        runChild(javaBin, classpath, "array-eval", reserveKb = 128, thresholdKb = 192, verbose = true)
            .stderr.lines().filter { it.startsWith("PROBE_") }.forEach { println(it) }

        val minPass = linkedMapOf<String, Int?>()
        for (reserveKb in listOf(0, 128)) {
            println("\n--- Conversion binary search (reserve=${reserveKb}KB, maxStackSize=10MB) ---")
            for ((caseName, _) in CONVERSION_CASES) {
                if (reserveKb == 0 && caseName == "deep-js-then-convert") continue
                val (lowestSafe, trace) = binarySearch(PROBE_THRESHOLDS_KB) { kb ->
                    runChild(javaBin, classpath, caseName, reserveKb = reserveKb, thresholdKb = kb, verbose = false)
                }
                if (reserveKb == 0) minPass[caseName] = lowestSafe
                println(caseName.padEnd(22) + " minSafe=${lowestSafe?.let { "${it}KB" } ?: "NONE"} | $trace")
            }
        }

        println("\n--- Pure JS recursion reserve binary search (threshold=0KB, maxStackSize=10MB) ---")
        val (jsLowest, jsTrace) = binarySearch(PROBE_RESERVES_KB) { kb ->
            runChild(javaBin, classpath, "js-recurse", reserveKb = kb, thresholdKb = 0, verbose = false)
        }
        println("js-recurse".padEnd(22) + " minSafe=${jsLowest?.let { "${it}KB" } ?: "NONE"} | $jsTrace")

        val worst = minPass.values.filterNotNull().maxOrNull()
        println("\nSUMMARY_JVM_WORST_MIN_SAFE_KB=${worst ?: "NONE"} JS_RECURSE_MIN_RESERVE_KB=${jsLowest ?: "NONE"}")
    }

    private fun binarySearch(
        values: List<Int>,
        run: (Int) -> ChildResult,
    ): Pair<Int?, String> {
        val trace = mutableListOf<String>()
        var lo = 0
        var hi = values.lastIndex
        // Check upper bound first to avoid searching when even max fails.
        val hiRes = run(values[hi])
        trace += "${values[hi]}:${formatResult(hiRes)}"
        if (hiRes.exitCode != 0) {
            return null to trace.joinToString(" ")
        }
        var best = values[hi]
        hi -= 1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val res = run(values[mid])
            trace += "${values[mid]}:${formatResult(res)}"
            if (res.exitCode == 0) {
                best = values[mid]
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return best to trace.joinToString(" ")
    }

    private data class ChildResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runChild(
        javaBin: String,
        classpath: String,
        caseName: String,
        reserveKb: Int,
        thresholdKb: Int,
        verbose: Boolean,
    ): ChildResult {
        val pb = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "com.dokar.quickjs.test.StackThresholdProbeMain",
            caseName,
        )
        pb.environment()["QJS_PROBE_RESERVE_KB"] = reserveKb.toString()
        pb.environment()["QJS_PROBE_THRESHOLD_KB"] = thresholdKb.toString()
        if (verbose) {
            pb.environment()["QJS_PROBE_VERBOSE"] = "1"
        } else {
            pb.environment().remove("QJS_PROBE_VERBOSE")
        }
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        val err = proc.errorStream.bufferedReader().readText()
        val finished = proc.waitFor(20, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return ChildResult(-1, out, err)
        }
        return ChildResult(proc.exitValue(), out, err)
    }

    private fun formatResult(res: ChildResult): String = when (res.exitCode) {
        0 -> "OK"
        2 -> "SOE"
        3 -> res.stdout.lines().firstOrNull { it.startsWith("RESULT=") }?.removePrefix("RESULT=") ?: "ERR"
        -1 -> "TIMEOUT"
        else -> "CRASH(${res.exitCode})"
    }
}
