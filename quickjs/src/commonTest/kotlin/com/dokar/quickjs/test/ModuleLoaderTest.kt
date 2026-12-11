package com.dokar.quickjs.test

import com.dokar.quickjs.ModuleContent
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.moduleLoader
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ModuleLoaderTest {
    @Test
    fun sourceModulesAreLoadedLazilyAndReportedAfterCompilation() = runTest {
        val sources = mapOf(
            "middle" to """
                import { value } from "leaf";
                export const result = value * 2;
            """.trimIndent(),
            "leaf" to "export const value = 21;",
            "unused" to "export const value = 100;",
        )
        val loaded = mutableListOf<String>()
        val compiled = linkedMapOf<String, ByteArray>()
        val loader = moduleLoader {
            load { name, _ ->
                loaded += name
                sources[name]?.let(ModuleContent::Source)
            }
            onCompiled { name, bytecode -> compiled[name] = bytecode }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                code = "import { result } from 'middle'; capture(result);",
                filename = "entry",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(listOf("middle", "leaf"), loaded)
        assertEquals(setOf("middle", "leaf"), compiled.keys)
        assertFalse("unused" in compiled)
    }

    @Test
    fun cachedBytecodeIsLoadedWithoutCompilationCallback() = runTest {
        val cached = quickJs {
            compile(
                code = "export const value = 42;",
                filename = "cached",
                asModule = true,
            )
        }
        var compilationCallbacks = 0
        val loader = moduleLoader {
            load { name, _ ->
                if (name == "cached") ModuleContent.Bytecode(cached) else null
            }
            onCompiled { _, _ -> compilationCallbacks++ }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                "import { value } from 'cached'; capture(value);",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(0, compilationCallbacks)
    }

    @Test
    fun sourceAndBytecodeModulesCanBeMixedInOneGraph() = runTest {
        val leafBytecode = quickJs {
            compile(
                code = "export const value = 21;",
                filename = "leaf",
                asModule = true,
            )
        }
        val compiled = linkedMapOf<String, ByteArray>()
        val loader = moduleLoader {
            load { name, _ ->
                when (name) {
                    "middle" -> ModuleContent.Source(
                        "import { value } from 'leaf'; export const result = value * 2;"
                    )
                    "leaf" -> ModuleContent.Bytecode(leafBytecode)
                    else -> null
                }
            }
            onCompiled { name, bytecode -> compiled[name] = bytecode }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                "import { result } from 'middle'; capture(result);",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(setOf("middle"), compiled.keys)
    }

    @Test
    fun resolveModuleGraphReturnsStaticGraphWithoutEvaluation() = runTest {
        val sources = mapOf(
            "middle" to """
                import { value } from "leaf";
                moduleExecuted();
                export const result = value * 2;
            """.trimIndent(),
            "leaf" to "export const value = 21;",
            "dynamic" to "export const value = 100;",
        )
        var executions = 0
        val loaded = mutableListOf<String>()
        val loader = moduleLoader {
            load { name, _ ->
                loaded += name
                sources[name]?.let(ModuleContent::Source)
            }
        }

        quickJs(moduleLoader = loader) {
            function("moduleExecuted") { executions++ }
            val entry = compile(
                code = """
                    import { result } from "middle";
                    export { result };
                    export async function later() {
                        return (await import("dynamic")).value;
                    }
                """.trimIndent(),
                filename = "entry",
                asModule = true,
            )

            loaded.clear()
            val resolved = resolveModuleGraph(entry)

            assertEquals(setOf("entry", "middle", "leaf"), resolved)
            assertEquals(listOf("middle", "leaf"), loaded)
            assertEquals(0, executions)
            assertFalse("dynamic" in resolved)
        }
    }

    @Test
    fun graphResolutionCanPopulateCacheForLaterEvaluation() = runTest {
        val sources = mapOf(
            "parent" to "import { value } from 'leaf'; export { value };",
            "leaf" to "export const value = 42;",
        )
        val producer = moduleLoader {
            load { name, _ -> sources[name]?.let(ModuleContent::Source) }
        }
        val entryBytecode = quickJs(moduleLoader = producer) {
            compile(
                "import { value } from 'parent'; capture(value);",
                filename = "entry",
                asModule = true,
            )
        }

        val cache = linkedMapOf<String, ByteArray>()
        var sourceLoads = 0
        val cachingLoader = moduleLoader {
            load { name, _ ->
                cache[name]?.let(ModuleContent::Bytecode)
                    ?: sources[name]?.let {
                        sourceLoads++
                        ModuleContent.Source(it)
                    }
            }
            onCompiled { name, bytecode -> cache[name] = bytecode }
        }

        var captured = 0
        quickJs(moduleLoader = cachingLoader) {
            function("capture") { captured = (it.first() as Number).toInt() }

            assertEquals(
                setOf("entry", "parent", "leaf"),
                resolveModuleGraph(entryBytecode),
            )
            assertEquals(2, sourceLoads)
            assertEquals(setOf("parent", "leaf"), cache.keys)

            evaluate<Any?>(entryBytecode)
        }

        assertEquals(42, captured)
        assertEquals(2, sourceLoads)
    }

    @Test
    fun repeatedGraphResolutionReturnsTheCompleteGraph() = runTest {
        val sources = mapOf(
            "parent" to "import { value } from 'leaf'; export { value };",
            "leaf" to "export const value = 42;",
        )
        val loader = moduleLoader {
            load { name, _ -> sources[name]?.let(ModuleContent::Source) }
        }

        quickJs(moduleLoader = loader) {
            val entry = compile(
                "import { value } from 'parent'; export { value };",
                filename = "entry",
                asModule = true,
            )

            val first = resolveModuleGraph(entry)
            val second = resolveModuleGraph(entry)

            assertEquals(setOf("entry", "parent", "leaf"), first)
            assertEquals(first, second)
        }
    }

    @Test
    fun successfullyCompiledSiblingIsReportedBeforeGraphFailure() = runTest {
        val completeLoader = moduleLoader {
            load { name, _ ->
                when (name) {
                    "first" -> ModuleContent.Source("export const first = 20;")
                    "missing" -> ModuleContent.Source("export const second = 22;")
                    else -> null
                }
            }
        }
        val entryBytecode = quickJs(moduleLoader = completeLoader) {
            compile(
                code = """
                    import { first } from "first";
                    import { second } from "missing";
                    export const result = first + second;
                """.trimIndent(),
                filename = "entry",
                asModule = true,
            )
        }

        val compiledBeforeFailure = linkedMapOf<String, ByteArray>()
        val failed = mutableListOf<String>()
        val incompleteLoader = moduleLoader {
            load { name, _ ->
                if (name == "first") {
                    ModuleContent.Source("export const first = 20;")
                } else {
                    null
                }
            }
            onCompiled { name, bytecode -> compiledBeforeFailure[name] = bytecode }
            onLoadFailed { name, _ -> failed += name }
        }

        quickJs(moduleLoader = incompleteLoader) {
            assertFailsWith<QuickJsException> {
                resolveModuleGraph(entryBytecode)
            }
        }

        assertEquals(listOf("missing"), failed)
        assertEquals(setOf("first"), compiledBeforeFailure.keys)
        assertTrue(compiledBeforeFailure.getValue("first").isNotEmpty())
    }

    @Test
    fun dynamicImportUsesTheRuntimeLoaderAndReportsCompiledBytecode() = runTest {
        val compiled = linkedMapOf<String, ByteArray>()
        val loader = moduleLoader {
            load { name, _ ->
                when (name) {
                    "base" -> ModuleContent.Source("export const value = 20;")
                    "dynamic" -> ModuleContent.Source("export const value = 22;")
                    else -> null
                }
            }
            onCompiled { name, bytecode -> compiled[name] = bytecode }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                code = """
                    import { value } from "base";
                    const loaded = await import("dynamic");
                    capture(value + loaded.value);
                """.trimIndent(),
                filename = "entry",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(setOf("base", "dynamic"), compiled.keys)
    }

    @Test
    fun circularDependenciesAreLoadedAndCompiledOnce() = runTest {
        val loadCounts = mutableMapOf<String, Int>()
        val compileCounts = mutableMapOf<String, Int>()
        val loader = moduleLoader {
            load { name, _ ->
                loadCounts[name] = loadCounts.getOrElse(name) { 0 } + 1
                when (name) {
                    "cycle-a" -> ModuleContent.Source(
                        """
                            import { fromB } from "cycle-b";
                            export function fromA() { return 20; }
                            export function total() { return fromA() + fromB(); }
                        """.trimIndent()
                    )
                    "cycle-b" -> ModuleContent.Source(
                        """
                            import { fromA } from "cycle-a";
                            export function fromB() { return fromA() + 2; }
                        """.trimIndent()
                    )
                    else -> null
                }
            }
            onCompiled { name, _ ->
                compileCounts[name] = compileCounts.getOrElse(name) { 0 } + 1
            }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                "import { total } from 'cycle-a'; capture(total());",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(mapOf("cycle-a" to 1, "cycle-b" to 1), loadCounts)
        assertEquals(mapOf("cycle-a" to 1, "cycle-b" to 1), compileCounts)
    }

    @Test
    fun missingModuleFailureReportsItsNormalizedName() = runTest {
        val failed = mutableListOf<String>()
        val loader = moduleLoader {
            load { _, _ -> null }
            onLoadFailed { name, _ -> failed += name }
        }

        val failure = quickJs(moduleLoader = loader) {
            assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    "import './missing.js';",
                    filename = "app/entry.js",
                    asModule = true,
                )
            }
        }

        val message = failure.message?.substringBefore('\n')
        assertTrue(
            message == "ReferenceError: could not load module 'app/missing.js'" ||
                message == "could not load module 'app/missing.js'",
            "Unexpected error message: $message",
        )
        assertEquals(QuickJsException::class, failure::class)
        assertEquals(listOf("app/missing.js"), failed)
    }

    @Test
    fun missingModuleWithoutLoaderKeepsBaseException() = runTest {
        val failure = quickJs {
            assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    "import 'missing';",
                    filename = "entry",
                    asModule = true,
                )
            }
        }

        assertEquals(QuickJsException::class, failure::class)
    }

    @Test
    fun corruptAndMismatchedBytecodeAreRejected() = runTest {
        val actualModule = quickJs {
            compile(
                "export const value = 42;",
                filename = "actual",
                asModule = true,
            )
        }

        val corruptFailures = mutableListOf<String>()
        val corruptLoader = moduleLoader {
            load { _, _ -> ModuleContent.Bytecode(byteArrayOf(0, 1, 2, 3)) }
            onLoadFailed { name, _ -> corruptFailures += name }
        }
        quickJs(moduleLoader = corruptLoader) {
            assertFailsWith<QuickJsException> {
                evaluate<Any?>("import 'corrupt';", asModule = true)
            }
        }
        assertEquals(listOf("corrupt"), corruptFailures)

        val mismatchFailures = mutableListOf<String>()
        val mismatchedLoader = moduleLoader {
            load { _, _ -> ModuleContent.Bytecode(actualModule) }
            onLoadFailed { name, _ -> mismatchFailures += name }
        }
        val mismatch = quickJs(moduleLoader = mismatchedLoader) {
            assertFailsWith<QuickJsException> {
                evaluate<Any?>("import 'expected';", asModule = true)
            }
        }
        val mismatchMessage = mismatch.message?.substringBefore('\n')
        assertTrue(
            mismatchMessage == "ReferenceError: Module bytecode name 'actual' does not match 'expected'." ||
                mismatchMessage == "Module bytecode name 'actual' does not match 'expected'.",
            "Unexpected error message: $mismatchMessage",
        )
        assertEquals(listOf("expected"), mismatchFailures)
    }

    @Test
    fun compileAndUnhandledDynamicImportFailuresInvokeCallbackAndFailOperation() = runTest {
        val failed = mutableListOf<String>()
        val loader = moduleLoader {
            load { _, _ -> null }
            onLoadFailed { name, _ -> failed += name }
        }

        quickJs(moduleLoader = loader) {
            assertFailsWith<QuickJsException> {
                compile(
                    "import 'compile-dependency';",
                    filename = "compile-entry",
                    asModule = true,
                )
            }
        }
        assertEquals(listOf("compile-dependency"), failed)

        quickJs(moduleLoader = loader) {
            assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    "await import('dynamic-dependency');",
                    filename = "dynamic-entry",
                    asModule = true,
                )
            }
        }
        assertEquals(listOf("compile-dependency", "dynamic-dependency"), failed)
    }

    @Test
    fun handledDynamicImportFailureStillInvokesTheFailureCallback() = runTest {
        val failed = mutableListOf<String>()
        val loader = moduleLoader {
            load { _, _ -> null }
            onLoadFailed { name, _ -> failed += name }
        }

        quickJs(moduleLoader = loader) {
            evaluate<Any?>(
                "try { await import('optional'); } catch (_) {}",
                filename = "dynamic-entry",
                asModule = true,
            )
        }

        assertEquals(listOf("optional"), failed)
    }

    @Test
    fun nestedDependencyFailureReportsTheInnermostModuleName() = runTest {
        val failed = mutableListOf<String>()
        val loader = moduleLoader {
            load { name, _ ->
                when (name) {
                    "parent" -> ModuleContent.Source("import 'corrupt-leaf';")
                    "corrupt-leaf" -> ModuleContent.Bytecode(byteArrayOf(0, 1, 2, 3))
                    else -> null
                }
            }
            onLoadFailed { name, _ -> failed += name }
        }

        quickJs(moduleLoader = loader) {
            assertFailsWith<QuickJsException> {
                evaluate<Any?>("import 'parent';", asModule = true)
            }
        }

        assertEquals(listOf("corrupt-leaf"), failed)
    }

    @Test
    fun runtimeFailureAfterModuleLoadingRemainsARegularQuickJsException() = runTest {
        val failed = mutableListOf<String>()
        val loader = moduleLoader {
            load { _, _ -> ModuleContent.Source("export const value = 42;") }
            onLoadFailed { name, _ -> failed += name }
        }

        val failure = quickJs(moduleLoader = loader) {
            assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    "import 'dependency'; throw new Error('execution failed');",
                    filename = "entry",
                    asModule = true,
                )
            }
        }

        assertEquals(QuickJsException::class, failure::class)
        assertEquals("Error: execution failed", failure.message?.substringBefore('\n'))
        assertTrue(failed.isEmpty())
    }

    @Test
    fun invalidatedSourceIsRecompiledAndThenReusableAsBytecode() = runTest {
        val versionOne = quickJs {
            compile(
                "export const value = 21;",
                filename = "value",
                asModule = true,
            )
        }
        val refreshed = linkedMapOf<String, ByteArray>()
        val sourceLoader = moduleLoader {
            load { name, _ ->
                if (name == "value") {
                    ModuleContent.Source("export const value = 42;")
                } else {
                    null
                }
            }
            onCompiled { name, bytecode -> refreshed[name] = bytecode }
        }

        var sourceResult = 0
        quickJs(moduleLoader = sourceLoader) {
            function("capture") { sourceResult = (it.first() as Number).toInt() }
            evaluate<Any?>(
                "import { value } from 'value'; capture(value);",
                asModule = true,
            )
        }

        val versionTwo = refreshed.getValue("value")
        assertEquals(42, sourceResult)
        assertNotEquals(versionOne.toList(), versionTwo.toList())

        var bytecodeResult = 0
        var recompilations = 0
        val bytecodeLoader = moduleLoader {
            load { name, _ ->
                if (name == "value") ModuleContent.Bytecode(versionTwo) else null
            }
            onCompiled { _, _ -> recompilations++ }
        }
        quickJs(moduleLoader = bytecodeLoader) {
            function("capture") { bytecodeResult = (it.first() as Number).toInt() }
            evaluate<Any?>(
                "import { value } from 'value'; capture(value);",
                asModule = true,
            )
        }

        assertEquals(42, bytecodeResult)
        assertEquals(0, recompilations)
    }

    @Test
    fun relativeImportsArePassedToLoaderAsNormalizedNames() = runTest {
        val requested = mutableListOf<String>()
        val loader = moduleLoader {
            load { name, _ ->
                requested += name
                if (name == "app/value.js") {
                    ModuleContent.Source("export const value = 42;")
                } else {
                    null
                }
            }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                "import { value } from './value.js'; capture(value);",
                filename = "app/entry.js",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(listOf("app/value.js"), requested)
    }

    @Test
    fun customNormalizerResolvesPackagesAndPackageRelativeImports() = runTest {
        val normalized = mutableListOf<Pair<String, String>>()
        val loaded = mutableListOf<String>()
        val sources = mapOf(
            "node_modules/@example/package/index.js" to """
                import { value } from "./value.js";
                export const result = value * 2;
            """.trimIndent(),
            "node_modules/@example/package/value.js" to "export const value = 21;",
        )
        val loader = moduleLoader {
            normalize { baseName, requestedName ->
                normalized += baseName to requestedName
                when (requestedName) {
                    "@example/package" -> "node_modules/@example/package/index.js"
                    else -> baseName.substringBeforeLast('/') + "/" +
                            requestedName.removePrefix("./")
                }
            }
            load { name, _ ->
                loaded += name
                sources[name]?.let(ModuleContent::Source)
            }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                code = """
                    import { result } from "@example/package";
                    capture(result);
                """.trimIndent(),
                filename = "lesson/entry.js",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(
            listOf(
                "lesson/entry.js" to "@example/package",
                "node_modules/@example/package/index.js" to "./value.js",
            ),
            normalized,
        )
        assertEquals(
            listOf(
                "node_modules/@example/package/index.js",
                "node_modules/@example/package/value.js",
            ),
            loaded,
        )
    }

    @Test
    fun customNormalizerLoadsCanonicalBytecode() = runTest {
        val canonicalName = "packages/value.js"
        val bytecode = quickJs {
            compile(
                code = "export const value = 42;",
                filename = canonicalName,
                asModule = true,
            )
        }
        val loaded = mutableListOf<String>()
        val compiled = mutableListOf<String>()
        val loader = moduleLoader {
            normalize { _, requestedName ->
                if (requestedName == "value-alias") canonicalName else requestedName
            }
            load { name, _ ->
                loaded += name
                if (name == canonicalName) ModuleContent.Bytecode(bytecode) else null
            }
            onCompiled { name, _ -> compiled += name }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                code = """
                    import { value } from "value-alias";
                    capture(value);
                """.trimIndent(),
                filename = "entry.js",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(listOf(canonicalName), loaded)
        assertTrue(compiled.isEmpty())
    }

    @Test
    fun resolveModuleGraphUsesCustomNormalizer() = runTest {
        val producer = moduleLoader {
            load { name, _ ->
                when (name) {
                    "package-alias" -> ModuleContent.Source(
                        "import { value } from './leaf.js'; export { value };"
                    )
                    "leaf.js" -> ModuleContent.Source("export const value = 42;")
                    else -> null
                }
            }
        }
        val entryBytecode = quickJs(moduleLoader = producer) {
            compile(
                code = "import { value } from 'package-alias'; export { value };",
                filename = "entry.js",
                asModule = true,
            )
        }

        val normalized = mutableListOf<Pair<String, String>>()
        val compiled = mutableListOf<String>()
        val sources = mapOf(
            "packages/parent.js" to """
                import { value } from './leaf.js';
                export { value };
            """.trimIndent(),
            "packages/leaf.js" to "export const value = 42;",
        )
        val loader = moduleLoader {
            normalize { baseName, requestedName ->
                normalized += baseName to requestedName
                when (requestedName) {
                    "package-alias" -> "packages/parent.js"
                    "./leaf.js" -> "packages/leaf.js"
                    else -> requestedName
                }
            }
            load { name, _ -> sources[name]?.let(ModuleContent::Source) }
            onCompiled { name, _ -> compiled += name }
        }

        quickJs(moduleLoader = loader) {
            assertEquals(
                setOf("entry.js", "packages/parent.js", "packages/leaf.js"),
                resolveModuleGraph(entryBytecode),
            )
        }

        assertEquals(
            listOf(
                "entry.js" to "package-alias",
                "packages/parent.js" to "./leaf.js",
            ),
            normalized,
        )
        assertEquals(setOf("packages/parent.js", "packages/leaf.js"), compiled.toSet())
        assertEquals(2, compiled.size)
    }

    @Test
    fun canonicalNamesDeduplicateAliases() = runTest {
        var loads = 0
        val compiled = mutableListOf<String>()
        val loader = moduleLoader {
            normalize { _, _ -> "shared/module.js" }
            load { name, _ ->
                if (name == "shared/module.js") {
                    loads++
                    ModuleContent.Source("export const value = 21;")
                } else {
                    null
                }
            }
            onCompiled { name, _ -> compiled += name }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                code = """
                    import { value as first } from "first-alias";
                    import { value as second } from "second-alias";
                    capture(first + second);
                """.trimIndent(),
                filename = "entry.js",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(1, loads)
        assertEquals(listOf("shared/module.js"), compiled)
    }

    @Test
    fun dynamicImportUsesCustomNormalizer() = runTest {
        val normalized = mutableListOf<Pair<String, String>>()
        val loader = moduleLoader {
            normalize { baseName, requestedName ->
                normalized += baseName to requestedName
                "dynamic/value.js"
            }
            load { name, _ ->
                if (name == "dynamic/value.js") {
                    ModuleContent.Source("export const value = 42;")
                } else {
                    null
                }
            }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            evaluate<Any?>(
                code = """
                    const loaded = await import("dynamic-alias");
                    capture(loaded.value);
                """.trimIndent(),
                filename = "entry.js",
                asModule = true,
            )
        }

        assertEquals(42, captured)
        assertEquals(listOf("entry.js" to "dynamic-alias"), normalized)
    }

    @Test
    fun normalizerExceptionsFailBeforeLoading() = runTest {
        var loads = 0
        val loader = moduleLoader {
            normalize { _, _ -> throw IllegalStateException("normalize failed") }
            load { _, _ ->
                loads++
                ModuleContent.Source("export const value = 42;")
            }
        }

        val failure = quickJs(moduleLoader = loader) {
            assertFailsWith<Exception> {
                evaluate<Any?>(
                    code = "import 'dependency';",
                    filename = "entry.js",
                    asModule = true,
                )
            }
        }

        assertTrue(
            (failure is IllegalStateException && failure.message == "normalize failed") ||
                (failure is QuickJsException && failure.message?.substringBefore('\n') == "java.lang.IllegalStateException: normalize failed"),
            "Unexpected error: $failure",
        )
        assertEquals(0, loads)
    }

    @Test
    fun loaderAndCompilationCallbackExceptionsReportFailureAndFailOperation() = runTest {
        val failed = mutableListOf<String>()
        val loadFailure = moduleLoader {
            load { _, _ -> throw IllegalStateException("load failed") }
            onLoadFailed { name, _ -> failed += name }
        }
        val loadError = quickJs(moduleLoader = loadFailure) {
            assertFailsWith<Exception> {
                evaluate<Any?>("import 'dependency';", asModule = true)
            }
        }
        assertTrue(
            (loadError is IllegalStateException && loadError.message == "load failed") ||
                (loadError is QuickJsException && loadError.message?.substringBefore('\n') == "java.lang.IllegalStateException: load failed"),
            "Unexpected error: $loadError",
        )
        assertEquals(listOf("dependency"), failed)

        val compileError = quickJs(moduleLoader = loadFailure) {
            assertFailsWith<Exception> {
                compile(
                    "import 'dependency';",
                    filename = "compile-entry",
                    asModule = true,
                )
            }
        }
        assertTrue(
            (compileError is IllegalStateException && compileError.message == "load failed") ||
                (compileError is QuickJsException && compileError.message?.substringBefore('\n') == "java.lang.IllegalStateException: load failed"),
            "Unexpected error: $compileError",
        )
        assertEquals(listOf("dependency", "dependency"), failed)

        val compilationCallbackFailures = mutableListOf<String>()
        val callbackFailure = moduleLoader {
            load { _, _ -> ModuleContent.Source("export const value = 42;") }
            onCompiled { _, _ -> throw IllegalStateException("persistence handoff failed") }
            onLoadFailed { name, _ -> compilationCallbackFailures += name }
        }
        val callbackError = quickJs(moduleLoader = callbackFailure) {
            assertFailsWith<Exception> {
                evaluate<Any?>("import 'dependency';", asModule = true)
            }
        }
        assertTrue(
            (callbackError is IllegalStateException && callbackError.message == "persistence handoff failed") ||
                (callbackError is QuickJsException && callbackError.message?.substringBefore('\n') == "java.lang.IllegalStateException: persistence handoff failed"),
            "Unexpected error: $callbackError",
        )
        assertEquals(listOf("dependency"), compilationCallbackFailures)

        val quickJsLoadFailure = moduleLoader {
            load { _, _ -> throw QuickJsException("custom loader failure") }
        }
        val quickJsLoadError = quickJs(moduleLoader = quickJsLoadFailure) {
            assertFailsWith<QuickJsException> {
                evaluate<Any?>("import 'dependency';", asModule = true)
            }
        }
        assertEquals(QuickJsException::class, quickJsLoadError::class)
        assertTrue(
            quickJsLoadError.message?.substringBefore('\n') in setOf(
                "custom loader failure",
                "com.dokar.quickjs.QuickJsException: custom loader failure",
            ),
            "Unexpected error: ${quickJsLoadError.message}",
        )

        val failureCallbackError = moduleLoader {
            load { _, _ -> null }
            onLoadFailed { _, _ -> throw IllegalStateException("invalidation handoff failed") }
        }
        val invalidationError = quickJs(moduleLoader = failureCallbackError) {
            assertFailsWith<Exception> {
                evaluate<Any?>("import 'dependency';", asModule = true)
            }
        }
        assertTrue(
            (invalidationError is IllegalStateException && invalidationError.message == "invalidation handoff failed") ||
                (invalidationError is QuickJsException && invalidationError.message?.substringBefore('\n') == "java.lang.IllegalStateException: invalidation handoff failed"),
            "Unexpected error: $invalidationError",
        )
    }

    @Test
    fun invalidSourceCanBeCorrectedBeforeSuccessfulResolution() = runTest {
        var source = "export const value = ;"
        val failed = mutableListOf<String>()
        val loader = moduleLoader {
            load { name, _ ->
                if (name == "recoverable") ModuleContent.Source(source) else null
            }
            onLoadFailed { name, _ -> failed += name }
        }

        var captured = 0
        quickJs(moduleLoader = loader) {
            function("capture") { captured = (it.first() as Number).toInt() }
            assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    "import { value } from 'recoverable'; capture(value);",
                    filename = "failed-entry",
                    asModule = true,
                )
            }
            assertEquals(listOf("recoverable"), failed)

            source = "export const value = 42;"
            evaluate<Any?>(
                "import { value } from 'recoverable'; capture(value);",
                filename = "recovered-entry",
                asModule = true,
            )
        }

        assertEquals(42, captured)
    }

    @Test
    fun loadedModuleKeepsItsInstanceUntilTheRuntimeIsRecreated() = runTest {
        var source = "export const value = 21;"
        var loads = 0
        val loader = moduleLoader {
            load { name, _ ->
                if (name == "stable") {
                    loads++
                    ModuleContent.Source(source)
                } else {
                    null
                }
            }
        }

        val results = mutableListOf<Int>()
        quickJs(moduleLoader = loader) {
            function("capture") {
                results += (it.first() as Number).toInt()
            }
            evaluate<Any?>(
                "import { value } from 'stable'; capture(value);",
                filename = "first-entry",
                asModule = true,
            )

            source = "export const value = 42;"
            evaluate<Any?>(
                "import { value } from 'stable'; capture(value);",
                filename = "second-entry",
                asModule = true,
            )
        }

        assertEquals(listOf(21, 21), results)
        assertEquals(1, loads)

        quickJs(moduleLoader = loader) {
            function("capture") {
                results += (it.first() as Number).toInt()
            }
            evaluate<Any?>(
                "import { value } from 'stable'; capture(value);",
                filename = "new-runtime-entry",
                asModule = true,
            )
        }

        assertEquals(listOf(21, 21, 42), results)
        assertEquals(2, loads)
    }
}
