package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MultiRuntimeTest {
    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun runMultipleRuntimes() = runTest {
        val apps = createApps()
        val results = evaluateApps(apps, coroutineContext[CoroutineDispatcher]!!)

        for (i in apps.indices) {
            assertEquals(apps[i].name, results[i].name)
            assertEquals(apps[i].version, results[i].version)
            assertTrue(apps[i].launched)
        }
    }

    @Test
    fun runMultipleRuntimesInMultiThreads() = runTest {
        val apps = createApps()
        val results = evaluateApps(apps, Dispatchers.IO)

        for (i in apps.indices) {
            assertEquals(apps[i].name, results[i].name)
            assertEquals(apps[i].version, results[i].version)
            assertTrue(apps[i].launched)
        }
    }

    // https://github.com/dokar3/quickjs-kt/issues/136
    @Test
    fun nestedQuickJsBlocks() = runTest {
        val result = quickJs {
            function("foo") { 2 }
            quickJs {}
            evaluate<Int>("foo()")
        }
        assertEquals(2, result)
    }

    @Test
    fun crossRuntimeEvaluationIsolatesSessionsAndSupportsReentry() = runTest {
        val outer = QuickJs.create(Dispatchers.IO)
        val inner = QuickJs.create(Dispatchers.IO)
        try {
            outer.asyncFunction("evalRejectionOnInner") {
                assertFailsWith<QuickJsException> {
                    inner.evaluate<Any?>("Promise.reject(new Error('from inner'))")
                }.message.orEmpty()
            }
            inner.asyncFunction("evalOnOuter") {
                outer.evaluate<Int>("40 + 2")
            }
            outer.asyncFunction("roundTripViaInner") {
                inner.evaluate<Int>("await evalOnOuter()")
            }

            val innerError = outer.evaluate<String>("await evalRejectionOnInner()")
            assertEquals("Error: from inner", innerError.substringBefore('\n'))
            assertEquals(42, outer.evaluate<Int>("await roundTripViaInner()"))
        } finally {
            inner.close()
            outer.close()
        }
    }

    private fun createApps() = List(10) {
        App(
            name = "App $it",
            version = "1.0.$it",
        )
    }

    private suspend fun evaluateApps(
        apps: List<App>,
        dispatcher: CoroutineDispatcher,
    ): List<AppEvalResult> {
        val runtimes = apps.map { initRuntime(it, dispatcher) }
        return try {
            runtimes.map { runtime ->
                val name = runtime.evaluate<String>("app.name")
                val version = runtime.evaluate<String>("app.version")
                runtime.evaluate<Any?>("app.launch()")
                AppEvalResult(name = name, version = version)
            }
        } finally {
            runtimes.forEach { it.close() }
        }
    }

    private fun initRuntime(
        app: App,
        dispatcher: CoroutineDispatcher,
    ) = QuickJs.create(jobDispatcher = dispatcher).apply {
        define("app") {
            property("name") {
                getter { app.name }
            }

            property("version") {
                getter { app.version }
            }

            function("launch") { app.launched = true }
        }
    }

    private class App(
        val name: String,
        val version: String,
        var launched: Boolean = false,
    )

    private data class AppEvalResult(
        val name: String,
        val version: String,
    )
}