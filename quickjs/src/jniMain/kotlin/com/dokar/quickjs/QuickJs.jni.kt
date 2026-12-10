package com.dokar.quickjs

import com.dokar.quickjs.binding.AsyncFunctionBinding
import com.dokar.quickjs.binding.Binding
import com.dokar.quickjs.binding.FunctionBinding
import com.dokar.quickjs.binding.JsFunction
import com.dokar.quickjs.binding.JsObjectHandle
import com.dokar.quickjs.binding.JsProperty
import com.dokar.quickjs.binding.ObjectBinding
import com.dokar.quickjs.converter.TypeConverter
import com.dokar.quickjs.converter.TypeConverters
import com.dokar.quickjs.converter.castValueOr
import com.dokar.quickjs.converter.typeOfClass
import com.dokar.quickjs.converter.typeOfInstance
import com.dokar.quickjs.internal.isInBindingCallback
import com.dokar.quickjs.internal.withBindingCallback
import com.dokar.quickjs.util.PlatformLock
import com.dokar.quickjs.util.jsDetectModule
import com.dokar.quickjs.util.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Evaluate QuickJS-compiled bytecode.
 *
 * This function provides a [type] parameter, useful when the inline version of
 * [QuickJs.evaluate] is not available. You can use [typeOf] to get the type of a class.
 *
 * @see [QuickJs.evaluate]
 */
@Throws(QuickJsException::class)
suspend fun <T> QuickJs.evaluate(
    bytecode: ByteArray,
    type: KType
): T {
    return castValueOr(evaluateInternal(bytecode), type) {
        typeConverters.convert(
            source = it,
            sourceType = typeOfInstance(typeConverters, it),
            targetType = type
        )
    }
}

/**
 * Evaluate QuickJS-compiled bytecode.
 *
 * This function provides a [type] parameter, useful when the inline version of
 * [QuickJs.evaluate] is not available.
 *
 * @see [QuickJs.evaluate]
 */
@Throws(QuickJsException::class)
@Deprecated(
    message = "Use evaluate(ByteArray, KType) instead.",
    replaceWith = ReplaceWith("evaluate<T>(bytecode, typeOf<T>())"),
)
suspend fun <T> QuickJs.evaluate(
    bytecode: ByteArray,
    type: Class<T>
): T {
    val kType = typeOfClass(typeConverters, (type as Class<*>).kotlin)
    return castValueOr(evaluateInternal(bytecode), kType) {
        typeConverters.convert(
            source = it,
            sourceType = typeOfInstance(typeConverters, it),
            targetType = kType
        )
    }
}

/**
 * Evaluate JavaScript code.
 *
 * This function provides a [type] parameter, useful when the inline version of
 * [QuickJs.evaluate] is not available. You can use [typeOf] to get the type of a class.
 *
 * @see [QuickJs.evaluate]
 */
@Throws(QuickJsException::class)
suspend fun <T> QuickJs.evaluate(
    code: String,
    type: KType,
    filename: String = "main.js",
    asModule: Boolean = false
): T {
    return castValueOr(evaluateInternal(code, filename, asModule), type) {
        typeConverters.convert(
            source = it,
            sourceType = typeOfInstance(typeConverters, it),
            targetType = type
        )
    }
}

/**
 * Evaluate JavaScript code.
 *
 * This function provides a [type] parameter, useful when the inline version of
 * [QuickJs.evaluate] is not available.
 *
 * @see [QuickJs.evaluate]
 */
@Throws(QuickJsException::class)
@Deprecated(
    message = "Use evaluate(String, KType, String, Boolean) instead.",
    replaceWith = ReplaceWith("evaluate<T>(code, typeOf<T>())"),
)
suspend fun <T> QuickJs.evaluate(
    code: String,
    type: Class<T>,
    filename: String = "main.js",
    asModule: Boolean = false
): T {
    val kType = typeOfClass(typeConverters, (type as Class<*>).kotlin)
    return castValueOr(evaluateInternal(code, filename, asModule), kType) {
        typeConverters.convert(
            source = it,
            sourceType = typeOfInstance(typeConverters, it),
            targetType = kType,
        )
    }
}

/**
 * JVM/Android implementation of [QuickJs] backed by JNI native pointers (`runtime`, `context`, `globals`).
 *
 * Concurrency & Architecture:
 * - **Threads**: QuickJS is single-threaded; any thread holding [jsLock] updates the native stack top
 *   before JS execution. Async bindings execute concurrently on [jobDispatcher].
 * - **Locks**:
 *   - [rootEvaluationMutex]: Serializes top-level evaluations while allowing nested calls in the same session.
 *   - [jsLock]: Guards all native runtime/context access across threads (eval, microtasks, bindings, GC, close).
 *   - [jobsLock]: Protects session state and tracked [asyncJobs]. Never held while a job is cancelled.
 *   - [interruptLock]: Guards [interruptState] lifetime for cross-thread interrupt calls outside [jsLock].
 * - **Sessions**: [EvaluationSession] scopes an evaluation tree (root eval + child evals triggered by async bindings),
 *   tracking active evaluations, unhandled promise rejections, and background coroutine cancellation.
 *
 * Execution Flow (Vertical):
 * ```
 * ┌──────────────────────────────────────────────┐
 * │ evaluate(code / bytecode)                    │
 * └──────────────────────┬───────────────────────┘
 *                        │
 *                        ▼
 * ┌──────────────────────────────────────────────┐
 * │ evalAndAwait                                 │
 * │ • Lock rootEvaluationMutex (if root)         │
 * │ • Setup interrupt deadline & cancel hook     │
 * └──────────────────────┬───────────────────────┘
 *                        │
 *                        ▼
 * ┌──────────────────────────────────────────────┐
 * │ evalInSession                                │
 * │ • Load queued ES modules                     │
 * │ • Evaluate via JS_EVAL_FLAG_ASYNC -> Promise │
 * └──────────────────────┬───────────────────────┘
 *                        │
 *                        ▼
 * ┌──────────────────────────────────────────────┐
 * │ awaitEvaluateResult                          │◄───┐
 * │ • Drain microtasks (executePendingJob)       │    │
 * │ • Check interrupt & unhandled rejections     │    │ progress
 * └──────────────────────┬───────────────────────┘    │ signal
 *                        │                            │
 *                        ▼                            │
 *               [Result completed & ]──── No ─────────┘
 *               [no active asyncJobs] (suspend on runtimeProgress)
 *                        │
 *                       Yes
 *                        ▼
 * ┌──────────────────────────────────────────────┐
 * │ handleException                              │
 * │ • Extract resolved result or throw failure   │
 * └──────────────────────┬───────────────────────┘
 *                        │
 *                        ▼
 * ┌──────────────────────────────────────────────┐
 * │ finally                                      │
 * │ • Release result handle                      │
 * │ • Cancel active jobs & clear pending queue   │
 * └──────────────────────────────────────────────┘
 * ```
 */
@OptIn(ExperimentalUnsignedTypes::class, ExperimentalAtomicApi::class)
actual class QuickJs private constructor(
    private val jobDispatcher: CoroutineDispatcher,
    private val moduleLoader: ModuleLoader?,
) : Closeable {
    private val moduleNormalizer = moduleLoader?.normalizer

    // Native pointers
    private var globals: Long = 0
    private var runtime: Long = 0
    private var context: Long = 0
    private var interruptState: Long = 0

    private val objectBindings = mutableMapOf<Long, ObjectBinding>()
    private val globalFunctions = mutableMapOf<String, Binding>()
    private val nativeCloseHandlers = mutableListOf<(QuickJsNativeContext) -> Unit>()

    private val modules = mutableListOf<ByteArray>()
    private var resolvingModuleNames: LinkedHashSet<String>? = null

    private var evalException: Throwable? = null
    private var currentEvaluationSession: EvaluationSession? = null
    private var currentEvaluation: EvaluationState? = null

    // Coroutines and async jobs related
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        jobsLock.withLock {
            if (evalException == null) {
                evalException = throwable
            }
        }
        signalRuntimeProgress()
    }
    private val coroutineScope = CoroutineScope(SupervisorJob() + jobDispatcher + exceptionHandler)

    /**
     * Avoid concurrent executions.
     */
    private val jsLock = PlatformLock()
    private val interruptLock = PlatformLock()
    private val rootEvaluationMutex = Mutex()
    private val runtimeProgress = MutableStateFlow(0L)

    private val jobsLock = PlatformLock()
    private val asyncJobs = mutableListOf<AsyncJob>()
    private val unreleasedAsyncHandles = mutableListOf<AsyncPromiseHandles>()
    private val activeEvaluateResults = mutableSetOf<Long>()

    @PublishedApi
    internal actual val typeConverters = TypeConverters()

    private val closed = AtomicBoolean(false)

    actual var isClosed: Boolean
        get() = closed.load()
        private set(value) = closed.store(value)

    actual val version: String get() = nativeGetVersion()

    @Volatile
    actual var memoryLimit: Long = -1L
        set(value) {
            jsLock.withLock {
                ensureNotClosed()
                field = value
                setMemoryLimit(runtime, globals, value)
            }
        }

    @Volatile
    actual var maxStackSize: Long = 256 * 1024L
        set(value) {
            jsLock.withLock {
                ensureNotClosed()
                field = value
                setMaxStackSize(runtime, globals, value)
            }
        }

    actual val memoryUsage: MemoryUsage
        get() = jsLock.withLock {
            ensureNotClosed()
            getMemoryUsage(runtime, globals)
        }

    @Volatile
    actual var evaluationTimeoutMillis: Long = -1L

    actual fun interruptEvaluation() {
        interruptLock.withLock {
            if (isClosed || interruptState == 0L) qjsError("Already closed.")
            requestInterrupt(interruptState)
        }
        signalRuntimeProgress()
    }

    @ExperimentalQuickJsApi
    actual fun <T> withNativeContext(block: (QuickJsNativeContext) -> T): T {
        return jsLock.withLock {
            ensureNotClosed()
            updateStackTopIfNotInHostCall(runtime, globals)
            block(QuickJsNativeContext(contextAddress = context, runtimeAddress = runtime))
        }
    }

    @ExperimentalQuickJsApi
    actual fun onNativeClose(cleanup: (QuickJsNativeContext) -> Unit) {
        jsLock.withLock {
            ensureNotClosed()
            nativeCloseHandlers += cleanup
        }
    }

    init {
        try {
            runtime = newRuntime()
            interruptState = installInterrupt(runtime)
            context = newContext(runtime)
        } catch (error: QuickJsException) {
            close()
            throw error
        }
        try {
            // Module-loader installation performs JNI lookups that may throw
            // exceptions outside the QuickJsException hierarchy.
            globals = initGlobals(
                runtime,
                interruptState,
                preloadedClasses,
                moduleLoader != null,
            )
            setMaxStackSize(runtime, globals, maxStackSize)
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    actual fun addTypeConverters(vararg converters: TypeConverter<*, *>) {
        typeConverters.addConverters(*converters)
    }

    actual fun defineBinding(
        name: String,
        binding: ObjectBinding,
        parent: JsObjectHandle,
    ): JsObjectHandle {
        return jsLock.withLock {
            ensureNotClosed()
            val nativeHandle = defineObject(
                globals = globals,
                context = context,
                parent = parent.nativeHandle,
                name = name,
                properties = binding.properties.toTypedArray(),
                functions = binding.functions.toTypedArray(),
            )
            if (nativeHandle < 0L) {
                throw QuickJsException("Failed to define object '$name'.")
            }
            objectBindings[nativeHandle] = binding
            JsObjectHandle(nativeHandle)
        }
    }

    actual fun <R> defineBinding(name: String, binding: FunctionBinding<R>) {
        jsLock.withLock {
            ensureNotClosed()
            defineFunction(
                globals = globals,
                context = context,
                name = name,
                isAsync = false,
            )
            globalFunctions[name] = binding
        }
    }

    actual fun <R> defineBinding(name: String, binding: AsyncFunctionBinding<R>) {
        jsLock.withLock {
            ensureNotClosed()
            defineFunction(
                globals = globals,
                context = context,
                name = name,
                isAsync = true,
            )
            globalFunctions[name] = binding
        }
    }

    @Throws(QuickJsException::class)
    actual fun addModule(name: String, code: String) {
        jsLock.withLock {
            ensureNotClosed()
            modules.add(compile(context, globals, name, code, true))
        }
    }

    actual fun addModule(bytecode: ByteArray) {
        jsLock.withLock {
            ensureNotClosed()
            modules.add(bytecode)
        }
    }

    @Throws(QuickJsException::class)
    actual fun compile(code: String, filename: String, asModule: Boolean): ByteArray {
        return jsLock.withLock {
            ensureNotClosed()
            return compile(context, globals, filename, code, asModule)
        }
    }

    @Throws(QuickJsException::class)
    actual fun resolveModuleGraph(entryBytecode: ByteArray): Set<String> = jsLock.withLock {
        ensureNotClosed()
        val names = linkedSetOf<String>()
        resolvingModuleNames = names
        try {
            names += resolveModuleGraphBytecode(
                runtime = runtime,
                globals = globals,
                bytecode = entryBytecode,
            )
            names
        } finally {
            resolvingModuleNames = null
        }
    }

    @Throws(QuickJsException::class, CancellationException::class)
    actual suspend inline fun <reified T> evaluate(bytecode: ByteArray): T {
        return castValueOr(evaluateInternal(bytecode), typeOf<T>()) {
            typeConverters.convert(
                source = it,
                sourceType = typeOfInstance(typeConverters, it),
                targetType = typeOf<T>()
            )
        }
    }

    @Throws(QuickJsException::class, CancellationException::class)
    actual suspend inline fun <reified T> evaluate(
        code: String,
        filename: String,
        asModule: Boolean
    ): T {
        return castValueOr(evaluateInternal(code, filename, asModule), typeOf<T>()) {
            typeConverters.convert(
                source = it,
                sourceType = typeOfInstance(typeConverters, it),
                targetType = typeOf<T>()
            )
        }
    }

    @PublishedApi
    internal suspend fun evaluateInternal(bytecode: ByteArray): Any? = evalAndAwait {
        evaluateBytecode(context = context, globals = globals, buffer = bytecode)
    }

    @PublishedApi
    internal suspend fun evaluateInternal(
        code: String,
        filename: String,
        asModule: Boolean,
    ): Any? = evalAndAwait {
        evaluate(context, globals, filename, code, asModule)
    }

    /** Coordinates evaluation, root-level locking, and interrupt/cancellation translation. */
    private suspend fun evalAndAwait(evalBlock: () -> Long): Any? {
        if (isClosed) qjsError("Already closed.")
        val inheritedSession = findEvaluationSession(coroutineContext)
        if (inheritedSession != null) {
            return evalInSession(inheritedSession, isRoot = false, evalBlock = evalBlock)
        }
        if (isInBindingCallback(this)) {
            qjsError("Cannot call evaluate() from within a synchronous binding callback.")
        }
        return rootEvaluationMutex.withLock {
            jobsLock.withLock { evalException = null }
            jsLock.withLock {
                coroutineContext.ensureActive()
                if (isClosed) throw CancellationException("Already closed.")
                // A request made between evaluations may have fired in other JS calls.
                if (wasInterruptedLocked()) {
                    clearPendingJobs(runtime, globals, maxStackSize)
                }
                resetInterruptLocked(evaluationTimeoutMillis)
            }
            // Cancellation alone can't stop busy JavaScript, so hook it up
            // to a native interrupt.
            val interruptOnCancel = Job(coroutineContext.job)
            interruptOnCancel.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    requestInterruptIfOpen()
                }
            }
            val session = EvaluationSession(owner = this, parent = coroutineContext[EvaluationSession])
            evalInSession(session, isRoot = true, evalBlock = evalBlock, interruptOnCancel = interruptOnCancel)
        }
    }

    /** Runs evaluation within [session], awaiting the result and cleaning up in `finally`. */
    private suspend fun evalInSession(
        session: EvaluationSession,
        isRoot: Boolean,
        evalBlock: () -> Long,
        interruptOnCancel: CompletableJob? = null,
    ): Any? {
        var resultHandle: Long? = null
        val evaluation = EvaluationState()
        try {
            loadModules(session)
            resultHandle = jsLock.withLock {
                coroutineContext.ensureActive()
                ensureNotClosed()
                ensureNotEnded(session)
                val handle = withEvaluation(session, evaluation) { evalBlock() }
                resultHandle = handle
                activeEvaluateResults += handle
                evaluation.handle = handle
                evaluation.promiseId = getEvaluateResultPromiseId(
                    context = context,
                    globals = globals,
                    handle = handle,
                )
                jobsLock.withLock {
                    if (isClosed) throw CancellationException("Already closed.")
                    val rejection = session.unhandledRejections.remove(evaluation.promiseId)
                    if (evaluation.exception == null) evaluation.exception = rejection
                    session.evaluations[evaluation.promiseId] = evaluation
                }
                handle
            }
            awaitEvaluateResult(session, evaluation, isRoot)
            if (pollInterrupt()) {
                handleException(session, evaluation, isRoot)
            }
            val result = jsLock.withLock {
                coroutineContext.ensureActive()
                if (isClosed) throw CancellationException("Already closed.")
                ensureNotEnded(session)
                withEvaluation(session, evaluation) {
                    getEvaluateResult(context, globals, resultHandle)
                }
            }
            handleException(session, evaluation, isRoot)
            return result
        } catch (e: QuickJsException) {
            // Cancellation wins over the interrupt error
            coroutineContext.ensureActive()
            // close() interrupts too, report it like the other close paths
            if (isClosed) throw CancellationException("Already closed.")
            if (pollInterrupt()) throw QuickJsInterruptedException(e.message)
            throw e
        } finally {
            val handle = resultHandle
            if (handle != null || isRoot) {
                withContext(NonCancellable) {
                    val jobsToCancel = jobsLock.withLock {
                        if (isRoot) {
                            // From here on no evaluation or async job in this session starts or goes on
                            session.ended = true
                        }
                        if (handle != null) {
                            session.evaluations.remove(evaluation.promiseId)
                        }
                        if (isRoot) {
                            asyncJobs.filter { it.session === session && it.job.isActive }
                                .map { it.job }
                        } else {
                            emptyList()
                        }
                    }
                    if (isRoot) signalRuntimeProgress()
                    jobsToCancel.forEach { it.cancel() }
                    val handlesToRelease = jobsLock.withLock {
                        if (unreleasedAsyncHandles.isEmpty()) {
                            emptyList()
                        } else {
                            unreleasedAsyncHandles.toList().also { unreleasedAsyncHandles.clear() }
                        }
                    }
                    if (handle != null || isRoot || handlesToRelease.isNotEmpty()) {
                        jsLock.withLock {
                            // Complete only with the engine in hand so cancellation keeps interrupting
                            // a script that a host function may still be running.
                            interruptOnCancel?.complete()
                            if (!isClosed) {
                                if (handle != null) {
                                    releaseEvaluateResult(context, globals, handle)
                                    activeEvaluateResults.remove(handle)
                                }
                                if (handlesToRelease.isNotEmpty()) {
                                    val rawHandles = LongArray(handlesToRelease.size * 2)
                                    var count = 0
                                    for (item in handlesToRelease) {
                                        if (item.released.compareAndSet(expectedValue = false, newValue = true)) {
                                            rawHandles[count++] = item.resolve
                                            rawHandles[count++] = item.reject
                                        }
                                    }
                                    if (count > 0) {
                                        releaseJsFunctionByHandles(context, globals, *rawHandles.copyOf(count))
                                    }
                                }
                                if (isRoot && pollInterruptLocked()) {
                                    clearPendingJobs(runtime, globals, maxStackSize)
                                }
                            }
                            if (isRoot) {
                                resetInterruptLocked(0L)
                            }
                        }
                    }
                }
            }
        }
    }

    actual fun gc() {
        jsLock.withLock {
            ensureNotClosed()
            gc(runtime, globals)
        }
    }

    actual override fun close() {
        if (isInBindingCallback(this)) {
            qjsError("Cannot close QuickJs from within a binding callback.")
        }
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
        // A busy evaluation holds the JS lock until it returns, so interrupt it
        // first. Without this, closing while something like 'while(true){}' is
        // running would wait forever.
        requestInterruptIfOpen()
        signalRuntimeProgress()
        val jobsToCancel = jobsLock.withLock {
            evalException = null
            val jobs = asyncJobs.map { it.job }
            asyncJobs.clear()
            unreleasedAsyncHandles.clear()
            jobs
        }
        // Not under the lock: a job that ends at once runs its completion handler here, and that
        // handler takes the lock
        jobsToCancel.forEach { it.cancel() }
        coroutineScope.cancel()
        var nativeCleanupError: Throwable? = null
        jsLock.withLock {
            if (context != 0L && runtime != 0L) {
                // No globals: the constructor failed before it made them
                if (globals != 0L) updateStackTopIfNotInHostCall(runtime, globals)
                nativeCloseHandlers.asReversed().forEach { cleanup ->
                    try {
                        cleanup(
                            QuickJsNativeContext(
                                contextAddress = context,
                                runtimeAddress = runtime,
                            )
                        )
                    } catch (error: Throwable) {
                        if (nativeCleanupError == null) nativeCleanupError = error
                    }
                }
                nativeCloseHandlers.clear()
            }
            objectBindings.clear()
            globalFunctions.clear()
            modules.clear()
            activeEvaluateResults.clear()
            if (globals != 0L) {
                releaseGlobals(context, globals)
                globals = 0
            }
            if (context != 0L) {
                releaseContext(context)
                context = 0
            }
            if (runtime != 0L) {
                interruptLock.withLock {
                    if (interruptState != 0L) {
                        freeInterrupt(runtime, interruptState)
                        interruptState = 0
                    }
                }
                releaseRuntime(runtime)
                runtime = 0
            }
        }
        nativeCleanupError?.let { throw it }
    }

    private fun requestInterruptIfOpen() {
        interruptLock.withLock {
            if (interruptState != 0L) requestInterrupt(interruptState)
        }
    }

    private fun pollInterrupt(): Boolean = interruptLock.withLock {
        interruptState != 0L && pollInterrupt(interruptState)
    }

    // Must be called with jsLock held; also acquires interruptLock so a concurrent pollInterrupt()
    // outside jsLock cannot re-latch fired after the reset.
    private fun resetInterruptLocked(timeoutMillis: Long) {
        interruptLock.withLock {
            if (interruptState != 0L) resetInterrupt(interruptState, timeoutMillis)
        }
    }

    private fun wasInterruptedLocked(): Boolean =
        interruptState != 0L && wasInterrupted(interruptState)

    private fun pollInterruptLocked(): Boolean =
        interruptState != 0L && pollInterrupt(interruptState)

    /** Drives the event loop by draining pending microtasks and awaiting async jobs. */
    private suspend fun awaitEvaluateResult(
        session: EvaluationSession,
        evaluation: EvaluationState,
        isRoot: Boolean,
    ) {
        while (true) {
            val observedProgress = runtimeProgress.value
            val (resultPending, executedJobs) = jsLock.withLock {
                coroutineContext.ensureActive()
                if (isClosed) throw CancellationException("Already closed.")
                ensureNotEnded(session)
                withEvaluationSession(session) {
                    var executedAny = false
                    // Not stopped by an unhandled rejection: one can be handled by a job still queued.
                    while (!pollInterruptLocked() && evaluation.exception == null) {
                        val executed = executePendingJob(context, globals)
                        executedAny = executedAny || executed
                        if (!executed || pollInterruptLocked()) break
                    }
                    isEvaluateResultPending(context, globals, evaluation.handle) to executedAny
                }
            }

            val interrupted = pollInterrupt()
            var hasUnhandledException = false
            val activeJobs = jobsLock.withLock {
                hasUnhandledException = evaluation.exception != null ||
                        (isRoot && (session.unhandledRejections.isNotEmpty() || evalException != null))
                if (isRoot) {
                    asyncJobs.filter { it.session === session && it.job.isActive }
                        .map { it.job }
                } else {
                    emptyList()
                }
            }
            if (interrupted || hasUnhandledException) {
                activeJobs.forEach { it.cancel() }
                return
            }
            val hasActiveJobs = activeJobs.isNotEmpty()
            val progressUnchanged = runtimeProgress.value == observedProgress

            if (executedJobs) signalRuntimeProgress()

            if (!resultPending && !hasActiveJobs && progressUnchanged) {
                return
            }

            if (!resultPending && !hasActiveJobs) continue
            runtimeProgress.first { it != observedProgress }
        }
    }

    private fun handleException(
        session: EvaluationSession,
        evaluation: EvaluationState,
        isRoot: Boolean,
    ) {
        // An interrupt (timeout, cancellation, close) wins over pending failures,
        // which may be unrelated rejections or non-QuickJsException errors.
        if (pollInterrupt()) {
            jobsLock.withLock {
                evaluation.exception = null
                if (isRoot) {
                    session.unhandledRejections.clear()
                    evalException = null
                }
            }
            throw QuickJsException("InternalError: interrupted")
        }
        val exception = jobsLock.withLock {
            evaluation.exception.also { evaluation.exception = null }
                ?: if (isRoot) {
                    session.unhandledRejections.entries.firstOrNull()?.let {
                        session.unhandledRejections.remove(it.key)
                    } ?: evalException.also { evalException = null }
                } else {
                    null
                }
        }
        if (exception != null) {
            throw exception
        }
    }

    /** Returns whether JNI should install the custom module normalizer. */
    @Suppress("unused")
    private fun hasModuleNormalizer(): Boolean = moduleNormalizer != null

    /** Resolves an import specifier to its canonical module name for JNI. */
    @Suppress("unused")
    private fun normalizeModule(baseName: String, requestedName: String): String =
        withBindingCallback(this) {
            requireNotNull(moduleNormalizer) {
                "A module normalizer is not configured."
            }.normalize(baseName, requestedName)
        }

    /** Loads module content synchronously for the JNI bridge. */
    @Suppress("unused")
    private fun loadModule(name: String, importType: Int): Any? = withBindingCallback(this) {
        resolvingModuleNames?.add(name)
        moduleLoader?.load(name, importTypeFromNativeCode(importType))
    }

    /** Returns source when [content] represents a JavaScript source module. */
    @Suppress("unused")
    private fun getModuleSource(content: Any): String? =
        (content as? ModuleContent.Source)?.code

    /** Returns bytecode when [content] represents a compiled JavaScript module. */
    @Suppress("unused")
    private fun getModuleBytecode(content: Any): ByteArray? =
        (content as? ModuleContent.Bytecode)?.bytes

    /** Returns raw text when [content] represents a text module. */
    @Suppress("unused")
    private fun getModuleText(content: Any): String? =
        (content as? ModuleContent.Text)?.text

    /** Returns JSON text when [content] represents a JSON module. */
    @Suppress("unused")
    private fun getModuleJson(content: Any): String? =
        (content as? ModuleContent.Json)?.json

    /** Returns raw bytes when [content] represents a bytes module. */
    @Suppress("unused")
    private fun getModuleBytes(content: Any): ByteArray? =
        (content as? ModuleContent.Bytes)?.bytes

    /** Delivers source-compiled bytecode to the runtime's loader. */
    @Suppress("unused")
    private fun onModuleCompiled(name: String, bytecode: ByteArray) {
        withBindingCallback(this) {
            moduleLoader?.onCompiled(name, bytecode)
        }
    }

    /** Reports a failed module loading attempt to the runtime's loader. */
    @Suppress("unused")
    private fun onModuleLoadFailed(name: String, importType: Int) {
        withBindingCallback(this) {
            moduleLoader?.onLoadFailed(name, importTypeFromNativeCode(importType))
        }
    }

    private fun importTypeFromNativeCode(code: Int): ModuleImportType = when (code) {
        0 -> ModuleImportType.Js
        1 -> ModuleImportType.Text
        2 -> ModuleImportType.Json
        3 -> ModuleImportType.Bytes
        else -> qjsError("Unknown module import type code: $code")
    }

    /** Loads queued modules using the legacy addModule behavior. */
    private suspend fun loadModules(session: EvaluationSession) = jsLock.withLock {
        coroutineContext.ensureActive()
        ensureNotClosed()
        ensureNotEnded(session)
        withEvaluationSession(session) {
            while (modules.isNotEmpty()) {
                val module = modules.removeAt(0)
                val handle = evaluateBytecode(context = context, globals = globals, buffer = module)
                releaseEvaluateResult(context, globals, handle)
            }
        }
    }

    /** Bridges a JS async binding call to a Kotlin coroutine, signaling progress on completion. */
    internal actual fun invokeAsyncFunction(
        args: Array<Any?>,
        block: suspend (bindingArgs: Array<Any?>) -> Any?,
    ) {
        if (isClosed) return
        val session = currentEvaluationSession
            ?: qjsError("Async function was invoked outside an evaluation.")
        val (resolveHandle, rejectHandle) = promiseHandlesFromArgs(args)
        val promiseHandles = AsyncPromiseHandles(resolve = resolveHandle, reject = rejectHandle)
        val job = coroutineScope.launch(context = session, start = CoroutineStart.LAZY) {
            try {
                val result = block(args.sliceArray(2..<args.size))
                jsLock.withLock {
                    if (isClosed) return@withLock
                    if (isActive && !session.ended && !pollInterruptLocked()) {
                        withEvaluationSession(session) {
                            // Call resolve() on JNI side
                            invokeJsFunction(
                                context = context,
                                globals = globals,
                                handle = resolveHandle,
                                args = arrayOf(result)
                            )
                        }
                    }
                    if (promiseHandles.released.compareAndSet(expectedValue = false, newValue = true)) {
                        releaseJsFunctionByHandles(context, globals, resolveHandle, rejectHandle)
                    }
                }
            } catch (e: Throwable) {
                val asyncJob = coroutineContext.job
                withContext(NonCancellable) {
                    jsLock.withLock {
                        if (isClosed || promiseHandles.released.load()) return@withLock
                        try {
                            if (asyncJob.isActive && !session.ended && !pollInterruptLocked()) {
                                withEvaluationSession(session) {
                                    // Call reject() on JNI side
                                    invokeJsFunction(
                                        context = context,
                                        globals = globals,
                                        handle = rejectHandle,
                                        args = arrayOf(e)
                                    )
                                }
                            }
                        } finally {
                            if (promiseHandles.released.compareAndSet(expectedValue = false, newValue = true)) {
                                releaseJsFunctionByHandles(context, globals, resolveHandle, rejectHandle)
                            }
                        }
                    }
                }
            } finally {
                signalRuntimeProgress()
            }
        }
        job.invokeOnCompletion {
            jobsLock.withLock {
                asyncJobs.removeAll { it.job == job }
                if (!isClosed && !promiseHandles.released.load()) {
                    unreleasedAsyncHandles += promiseHandles
                }
            }
            signalRuntimeProgress()
        }
        val added = jobsLock.withLock {
            if (isClosed || session.ended) {
                false
            } else {
                asyncJobs += AsyncJob(job, session)
                true
            }
        }
        if (!added) {
            if (!isClosed && promiseHandles.released.compareAndSet(expectedValue = false, newValue = true)) {
                releaseJsFunctionByHandles(context, globals, resolveHandle, rejectHandle)
            }
            job.cancel()
            return
        }
        try {
            job.start()
        } catch (e: Throwable) {
            promiseHandles.released.store(true)
            jobsLock.withLock {
                asyncJobs.removeAll { it.job == job }
                if (evalException === e) evalException = null
            }
            job.cancel()
            throw e
        }
    }

    private fun promiseHandlesFromArgs(args: Array<Any?>): Pair<Long, Long> {
        require(args.size >= 2) {
            "Invoking async functions requires resolve and reject handles."
        }
        val resolveFunctionHandle = args[0]
        require(resolveFunctionHandle is Long) {
            val type = resolveFunctionHandle?.let { it::class.qualifiedName }
            "Unexpected resolve handle type $type, expected: Long"
        }
        val rejectFunctionHandle = args[1]
        require(rejectFunctionHandle is Long) {
            val type = rejectFunctionHandle?.let { it::class.qualifiedName }
            "Unexpected reject handle type $type, expected: Long"
        }
        return resolveFunctionHandle to rejectFunctionHandle
    }

    /**
     * Called from JNI.
     */
    private fun onCallGetter(
        handle: Long,
        name: String,
    ): Any? = withBindingCallback(this) {
        ensureNotClosed()
        val binding = objectBindings[handle] ?: throw QuickJsException(
            "JavaScript called getter of '$name' on an unknown binding"
        )
        binding.getter(name)
    }

    /**
     * Called from JNI.
     */
    private fun onCallSetter(
        handle: Long,
        name: String,
        value: Any?,
    ) = withBindingCallback(this) {
        ensureNotClosed()
        val binding = objectBindings[handle] ?: throw QuickJsException(
            "JavaScript called setter of '$name' on an unknown binding"
        )
        binding.setter(name, value)
    }

    /**
     * Called from JNI.
     */
    private fun onCallFunction(
        handle: Long,
        name: String,
        args: Array<Any?>,
    ): Any? = withBindingCallback(this) {
        ensureNotClosed()
        if (handle == JsObjectHandle.globalThis.nativeHandle) {
            val binding = globalFunctions[name] ?: throw QuickJsException(
                "'$name()' does not found in global functions."
            )
            when (binding) {
                is AsyncFunctionBinding<*> -> invokeAsyncFunction(args) { binding.invoke(it) }
                is FunctionBinding<*> -> binding.invoke(args)
                is ObjectBinding -> qjsError("Object call not be invoked.")
            }
        } else {
            val binding = objectBindings[handle] ?: throw QuickJsException(
                "JavaScript called function '$name' on an unknown binding"
            )
            binding.invoke(name, args)
        }
    }

    /**
     * Called from JNI.
     */
    private fun setEvalException(exception: Throwable) {
        ensureNotClosed()
        jobsLock.withLock {
            val evaluation = currentEvaluation
            if (evaluation != null) {
                if (evaluation.exception == null) evaluation.exception = exception
            } else if (evalException == null) {
                evalException = exception
            }
        }
    }

    /**
     * Called from JNI.
     */
    private fun setUnhandledPromiseRejection(promiseId: Long, reason: Any?) {
        if (isClosed) return
        val exception = reason as? Throwable ?: QuickJsException(reason.toString())
        val session = currentEvaluationSession
        jobsLock.withLock {
            if (session == null) {
                if (evalException == null) evalException = exception
            } else {
                val evaluation = session.evaluations[promiseId]
                if (evaluation != null) {
                    if (evaluation.exception == null) evaluation.exception = exception
                } else if (promiseId !in session.unhandledRejections) {
                    session.unhandledRejections[promiseId] = exception
                }
            }
        }
        signalRuntimeProgress()
    }

    /**
     * Called from JNI when a previously unhandled promise rejection is handled.
     */
    private fun clearHandledPromiseRejection(promiseId: Long) {
        if (isClosed) return
        val session = currentEvaluationSession
        jobsLock.withLock {
            if (session == null) evalException = null
            else {
                session.evaluations[promiseId]?.exception = null
                session.unhandledRejections.remove(promiseId)
            }
        }
    }

    private inline fun <T> withEvaluation(
        session: EvaluationSession,
        evaluation: EvaluationState,
        block: () -> T,
    ): T {
        val previousEvaluation = currentEvaluation
        currentEvaluation = evaluation
        return try {
            withEvaluationSession(session, block)
        } finally {
            currentEvaluation = previousEvaluation
        }
    }

    private inline fun <T> withEvaluationSession(
        session: EvaluationSession,
        block: () -> T,
    ): T {
        val previous = currentEvaluationSession
        currentEvaluationSession = session
        return try {
            block()
        } finally {
            currentEvaluationSession = previous
        }
    }

    private fun findEvaluationSession(context: CoroutineContext): EvaluationSession? {
        var session = context[EvaluationSession]
        while (session != null) {
            if (session.owner === this) return session
            session = session.parent
        }
        return null
    }

    private fun signalRuntimeProgress() {
        runtimeProgress.update { it + 1 }
    }

    /**
     * Throws when the root evaluation of [session] has ended: no evaluation made by one of its
     * host functions may go on. Must be called with [jsLock] held.
     */
    private fun ensureNotEnded(session: EvaluationSession) {
        if (session.ended) {
            throw CancellationException("The evaluation that started this one has ended.")
        }
    }

    private fun ensureNotClosed() {
        if (isClosed || runtime == 0L || context == 0L || globals == 0L) {
            qjsError("Already closed.")
        }
    }

    private external fun newRuntime(): Long

    @Throws(QuickJsException::class)
    private external fun newContext(runtime: Long): Long

    private external fun initGlobals(
        runtime: Long,
        interruptState: Long,
        classes: Array<Class<*>>,
        enableModuleLoader: Boolean,
    ): Long

    @Throws(QuickJsException::class)
    private external fun releaseGlobals(context: Long, globals: Long)

    @Throws(QuickJsException::class)
    private external fun releaseRuntime(runtime: Long)

    @Throws(QuickJsException::class)
    private external fun releaseContext(context: Long)

    @Throws(QuickJsException::class)
    private external fun defineObject(
        globals: Long,
        context: Long,
        parent: Long,
        name: String,
        properties: Array<JsProperty>,
        functions: Array<JsFunction>,
    ): Long

    @Throws(QuickJsException::class)
    private external fun defineFunction(
        globals: Long,
        context: Long,
        name: String,
        isAsync: Boolean,
    )

    @Throws(QuickJsException::class)
    private external fun gc(runtime: Long, globals: Long)

    @Throws(QuickJsException::class)
    private external fun nativeGetVersion(): String

    @Throws(QuickJsException::class)
    private external fun setMemoryLimit(runtime: Long, globals: Long, byteCount: Long)

    @Throws(QuickJsException::class)
    private external fun setMaxStackSize(runtime: Long, globals: Long, byteCount: Long)

    private external fun installInterrupt(runtime: Long): Long

    private external fun freeInterrupt(runtime: Long, state: Long)

    private external fun requestInterrupt(state: Long)

    private external fun updateStackTopIfNotInHostCall(runtime: Long, globals: Long)

    private external fun resetInterrupt(state: Long, timeoutMillis: Long)

    private external fun wasInterrupted(state: Long): Boolean

    private external fun pollInterrupt(state: Long): Boolean

    private external fun clearPendingJobs(
        runtime: Long,
        globals: Long,
        maxStackSize: Long,
    )

    @Throws(QuickJsException::class)
    private external fun getMemoryUsage(runtime: Long, globals: Long): MemoryUsage

    @Throws(QuickJsException::class)
    private external fun compile(
        context: Long,
        globals: Long,
        filename: String,
        code: String,
        asModule: Boolean
    ): ByteArray

    @Throws(QuickJsException::class)
    private external fun resolveModuleGraphBytecode(
        runtime: Long,
        globals: Long,
        bytecode: ByteArray,
    ): String

    @Throws(QuickJsException::class)
    private external fun evaluate(
        context: Long,
        globals: Long,
        filename: String,
        code: String,
        asModule: Boolean
    ): Long

    @Throws(QuickJsException::class)
    private external fun evaluateBytecode(
        context: Long,
        globals: Long,
        buffer: ByteArray,
    ): Long

    @Throws(QuickJsException::class)
    private external fun invokeJsFunction(
        context: Long,
        globals: Long,
        handle: Long,
        args: Array<Any?>?,
    )

    private external fun releaseJsFunctionByHandles(
        context: Long,
        globals: Long,
        vararg handles: Long,
    )

    @Throws(QuickJsException::class)
    private external fun executePendingJob(context: Long, globals: Long): Boolean

    @Throws(QuickJsException::class)
    private external fun getEvaluateResult(context: Long, globals: Long, handle: Long): Any?

    @Throws(QuickJsException::class)
    private external fun isEvaluateResultPending(
        context: Long,
        globals: Long,
        handle: Long,
    ): Boolean

    @Throws(QuickJsException::class)
    private external fun getEvaluateResultPromiseId(
        context: Long,
        globals: Long,
        handle: Long,
    ): Long

    private external fun releaseEvaluateResult(context: Long, globals: Long, handle: Long)

    private class AsyncPromiseHandles(
        val resolve: Long,
        val reject: Long,
        val released: AtomicBoolean = AtomicBoolean(false),
    )

    private data class AsyncJob(
        val job: Job,
        val session: EvaluationSession,
    )

    private data class EvaluationState(
        var handle: Long = -1,
        var promiseId: Long = 0,
        var exception: Throwable? = null,
    )

    private class EvaluationSession(
        val owner: QuickJs,
        val parent: EvaluationSession? = null,
    ) : AbstractCoroutineContextElement(Key) {
        val evaluations = mutableMapOf<Long, EvaluationState>()
        val unhandledRejections = linkedMapOf<Long, Throwable>()

        /**
         * Set when the root evaluation of this session begins its clean-up. Read with [jsLock]
         * held, so that an evaluation that was let in is over before the flags are reset.
         */
        @Volatile
        var ended = false

        companion object Key : CoroutineContext.Key<EvaluationSession>
    }

    actual companion object {
        private val preloadedClasses: Array<Class<*>> = arrayOf(
            Unit::class.java,
            UByteArray::class.java,
        )

        init {
            NativeLibraryLoader.loadLibrary("quickjs")
        }

        @Throws(QuickJsException::class)
        actual fun create(
            jobDispatcher: CoroutineDispatcher,
        ): QuickJs = QuickJs(
            jobDispatcher = jobDispatcher,
            moduleLoader = null,
        )

        @Throws(QuickJsException::class)
        actual fun create(
            jobDispatcher: CoroutineDispatcher,
            moduleLoader: ModuleLoader,
        ): QuickJs = QuickJs(
            jobDispatcher = jobDispatcher,
            moduleLoader = moduleLoader,
        )

        actual fun detectModule(code: String): Boolean = jsDetectModule(code)
    }
}
