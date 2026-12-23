package com.dokar.quickjs.test

import com.dokar.quickjs.ModuleContent
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.JsFunction
import com.dokar.quickjs.binding.JsObjectHandle
import com.dokar.quickjs.binding.JsProperty
import com.dokar.quickjs.binding.ObjectBinding
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.moduleLoader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LifetimeRegressionTest {
    @Test
    fun nestedCrossRuntimeBindingTracksAllActiveRuntimes() = runTest {
        val outer = QuickJs.create(Dispatchers.Default)
        val inner = QuickJs.create(Dispatchers.Default)
        try {
            inner.function("touchOuterRuntime") {
                outer.memoryUsage
                assertFailsWith<QuickJsException> { outer.close() }.message.orEmpty()
            }
            outer.function("enterInnerRuntime") {
                runBlocking {
                    inner.evaluate<String>("touchOuterRuntime()")
                }
            }

            val closeError = outer.evaluate<String>("enterInnerRuntime()")
            assertEquals(
                "Cannot close QuickJs from within a binding callback.",
                closeError,
            )
            assertFalse(outer.isClosed)
            assertEquals(3L, outer.evaluate<Long>("1 + 2"))
        } finally {
            inner.close()
            outer.close()
        }
    }

    @Test
    fun closeFromSynchronousBindingFailsWithoutClosingRuntime() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.function("closeFromBinding") {
                quickJs.close()
            }

            val error = assertFailsWith<QuickJsException> {
                quickJs.evaluate<Any?>("closeFromBinding()")
            }
            assertEquals(
                "Cannot close QuickJs from within a binding callback.",
                error.message?.substringBefore('\n'),
            )
            assertFalse(quickJs.isClosed)
            assertEquals(3L, quickJs.evaluate<Long>("1 + 2"))
        } finally {
            quickJs.close()
        }
    }

    @Test
    fun synchronousBindingCanCallRuntimeApis() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            val moduleBytecode = quickJs.compile(
                code = "export const fromBytecode = 20;",
                filename = "callback-bytecode",
                asModule = true,
            )

            quickJs.function("touchRuntimeApis") {
                quickJs.memoryUsage
                quickJs.memoryLimit = quickJs.memoryLimit
                quickJs.maxStackSize = quickJs.maxStackSize
                quickJs.reservedStackSize = quickJs.reservedStackSize
                quickJs.gc()
                quickJs.addModule(moduleBytecode)
                quickJs.addModule(
                    name = "callback-source",
                    code = "export const fromSource = 22;",
                )
                quickJs.compile("40 + 2").isNotEmpty()
            }

            assertEquals(true, quickJs.evaluate<Boolean>("touchRuntimeApis()"))
            var moduleSum: Long? = null
            quickJs.function("captureModuleSum") { args ->
                moduleSum = args.single() as Long
            }
            quickJs.evaluate<Any?>(
                code = """
                    import { fromBytecode } from "callback-bytecode";
                    import { fromSource } from "callback-source";
                    captureModuleSum(fromBytecode + fromSource);
                """.trimIndent(),
                asModule = true,
            )
            assertEquals(42L, moduleSum)
        } finally {
            quickJs.close()
        }
    }

    @Test
    fun evaluateFromSynchronousBindingFailsFast() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.function("evalFromBinding") {
                runBlocking {
                    quickJs.evaluate<Long>("1 + 1")
                }
            }

            val error = assertFailsWith<QuickJsException> {
                quickJs.evaluate<Any?>("evalFromBinding()")
            }
            assertEquals(
                "Cannot call evaluate() from within a synchronous binding callback.",
                error.message?.substringBefore('\n'),
            )
            assertEquals(3L, quickJs.evaluate<Long>("1 + 2"))
        } finally {
            quickJs.close()
        }
    }

    @Test
    fun moduleLoaderCallbackRejectsCloseWithoutClosingRuntime() = runTest {
        lateinit var quickJs: QuickJs
        var closeErrorMessage: String? = null
        val loader = moduleLoader {
            load { name, _ ->
                if (name == "dep.js") {
                    closeErrorMessage = assertFailsWith<QuickJsException> {
                        quickJs.close()
                    }.message
                    ModuleContent.Source("export const value = 42;")
                } else {
                    null
                }
            }
        }
        quickJs = QuickJs.create(Dispatchers.Default, loader)
        try {
            var captured: Long? = null
            quickJs.function("capture") { args -> captured = args.single() as Long }
            quickJs.evaluate<Any?>(
                code = """
                    import { value } from "dep.js";
                    capture(value);
                """.trimIndent(),
                asModule = true,
            )
            assertEquals(
                "Cannot close QuickJs from within a binding callback.",
                closeErrorMessage,
            )
            assertFalse(quickJs.isClosed)
            assertEquals(42L, captured)
            assertEquals(3L, quickJs.evaluate<Long>("1 + 2"))
        } finally {
            quickJs.close()
        }
    }

    @Test
    fun failedObjectDefinitionDoesNotLeaveDanglingHandle() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            val parent = quickJs.defineBinding(
                name = "Infinity",
                binding = EmptyObjectBinding,
                parent = JsObjectHandle.globalThis,
            )

            // Defining on the non-configurable global property fails internally and
            // must not leave the returned handle pointing at a freed JSValue.
            try {
                quickJs.defineBinding(
                    name = "child",
                    binding = EmptyObjectBinding,
                    parent = parent,
                )
            } catch (_: QuickJsException) {
                // A safe implementation may reject the invalid parent handle.
            }

            assertEquals(3L, quickJs.evaluate<Long>("1 + 2"))
        } finally {
            quickJs.close()
        }
    }

    @Test
    fun repeatedAsyncCallsDoNotLeakPromisesOrResolvingFunctions() = runTest {
        withContext(Dispatchers.Default) {
            val quickJs = QuickJs.create(Dispatchers.Default)
            try {
                quickJs.asyncFunction("okAsync") { args ->
                    (args[0] as Long) + 1L
                }
                quickJs.asyncFunction("failAsync") {
                    throw IllegalStateException("expected failure")
                }
                var entered = CompletableDeferred<Unit>()
                var exited = CompletableDeferred<Unit>()
                quickJs.asyncFunction("hangAsync") {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        exited.complete(Unit)
                    }
                }

                assertEquals(2L, quickJs.evaluate<Long>("await okAsync(1)"))
                quickJs.gc()
                val baselineObjCount = quickJs.memoryUsage.objCount

                val script = """
                    let sum = 0;
                    for (let i = 0; i < 400; i++) {
                        sum += await okAsync(i);
                        try {
                            await failAsync();
                        } catch (_) {}
                    }
                    sum;
                """.trimIndent()
                val expectedSum = (0 until 400).sumOf { it.toLong() + 1L }
                assertEquals(expectedSum, quickJs.evaluate<Long>(script))

                // Verify deterministically cancelled async calls release their resolve/reject handles
                repeat(50) {
                    entered = CompletableDeferred()
                    exited = CompletableDeferred()
                    val evalJob = launch(Dispatchers.Default) {
                        quickJs.evaluate<Any?>("await hangAsync()")
                    }
                    entered.await()
                    evalJob.cancel()
                    evalJob.join()
                    exited.await()
                }

                var afterObjCount = Long.MAX_VALUE
                for (attempt in 0 until 20) {
                    quickJs.gc()
                    afterObjCount = quickJs.memoryUsage.objCount
                    if (afterObjCount - baselineObjCount < 50) break
                    delay(10)
                }
                assertTrue(
                    afterObjCount - baselineObjCount < 50,
                    "Expected QuickJS object count to stay bounded after async calls, " +
                        "baseline=$baselineObjCount, after=$afterObjCount",
                )
            } finally {
                quickJs.close()
            }
        }
    }

    @Test
    fun failedAsyncJobStartDoesNotCorruptOrDoubleFreeHandles() = runTest {
        withContext(Dispatchers.Default) {
            val dispatcher = object : CoroutineDispatcher() {
                @Volatile
                var rejectDispatch = false

                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    if (rejectDispatch) {
                        throw IllegalStateException("Dispatcher rejected task.")
                    }
                    Dispatchers.Default.dispatch(context, block)
                }
            }
            val quickJs = QuickJs.create(dispatcher)
            try {
                var allowDoubleAsyncSettle: CompletableDeferred<Unit>? = null
                quickJs.asyncFunction("doubleAsync") { args ->
                    allowDoubleAsyncSettle?.await()
                    (args[0] as Long) * 2L
                }
                quickJs.function("enableDispatch") {
                    dispatcher.rejectDispatch = false
                }
                quickJs.asyncFunction("nestedNoop") {
                    try {
                        quickJs.evaluate<Long>("1 + 1")
                    } finally {
                        allowDoubleAsyncSettle?.complete(Unit)
                    }
                }

                dispatcher.rejectDispatch = true
                val error = assertFailsWith<IllegalStateException> {
                    quickJs.evaluate<Any?>("await doubleAsync(1)")
                }
                assertEquals("Dispatcher rejected task.", error.message)

                // Catch dispatch failure in JS, reuse the freed handle slot, then drain
                // unreleasedAsyncHandles via a nested eval before the reused promise settles.
                allowDoubleAsyncSettle = CompletableDeferred()
                dispatcher.rejectDispatch = true
                val reusedResult = quickJs.evaluate<Long>(
                    """
                    let caught = false;
                    try {
                        doubleAsync(1);
                    } catch (_) {
                        caught = true;
                    }
                    enableDispatch();
                    const p = doubleAsync(21);
                    await nestedNoop();
                    caught ? await p : -1;
                    """.trimIndent(),
                )
                allowDoubleAsyncSettle = null
                assertEquals(42L, reusedResult)

                // Subsequent async calls reuse released handles and must still settle cleanly.
                dispatcher.rejectDispatch = false
                repeat(10) { i ->
                    assertEquals(i.toLong() * 2L, quickJs.evaluate<Long>("await doubleAsync($i)"))
                }
            } finally {
                quickJs.close()
            }
        }
    }

    @Test
    fun customAsyncObjectBindingDoesNotLeakOnClose() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.defineBinding(
                name = "customAsync",
                binding = object : ObjectBinding {
                    override val properties: List<JsProperty> = emptyList()
                    override val functions: List<JsFunction> = listOf(
                        JsFunction(name = "noop", isAsync = true),
                    )

                    override fun getter(name: String): Any? = error("No properties")
                    override fun setter(name: String, value: Any?) = error("No properties")
                    override fun invoke(name: String, args: Array<Any?>): Any? = null
                },
            )

            assertEquals(2L, quickJs.evaluate<Long>("customAsync.noop(); 1 + 1"))
        } finally {
            quickJs.close()
        }
    }

    @Test
    fun lifecycleAccessorsCanRaceClose() = runTest {
        repeat(50) {
            val quickJs = QuickJs.create(Dispatchers.Default)
            val start = CompletableDeferred<Unit>()
            val accessors = listOf(
                launch(Dispatchers.Default) {
                    start.await()
                    repeat(64) {
                        ignoreClosed { quickJs.memoryUsage }
                    }
                },
                launch(Dispatchers.Default) {
                    start.await()
                    repeat(64) {
                        ignoreClosed { quickJs.memoryLimit = -1L }
                        ignoreClosed { quickJs.maxStackSize = 256 * 1024L }
                        ignoreClosed { quickJs.reservedStackSize = 128 * 1024L }
                    }
                },
                launch(Dispatchers.Default) {
                    start.await()
                    repeat(64) {
                        ignoreClosed { quickJs.interruptEvaluation() }
                    }
                },
                launch(Dispatchers.Default) {
                    start.await()
                    quickJs.close()
                },
            )

            start.complete(Unit)
            accessors.joinAll()
            quickJs.close()
        }
    }

    private inline fun ignoreClosed(block: () -> Unit) {
        try {
            block()
        } catch (_: QuickJsException) {
            // Closing concurrently is allowed to make the operation fail normally.
        }
    }

    private object EmptyObjectBinding : ObjectBinding {
        override val properties: List<JsProperty> = emptyList()
        override val functions: List<JsFunction> = emptyList()

        override fun getter(name: String): Any? = error("No properties")

        override fun setter(name: String, value: Any?) = error("No properties")

        override fun invoke(name: String, args: Array<Any?>): Any? = error("No functions")
    }
}
