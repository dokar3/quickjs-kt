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
import com.dokar.quickjs.util.jsDetectModule
import com.dokar.quickjs.util.withLockSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
 * - **Threads**: QuickJS is single-threaded; any thread holding [jsMutex] updates the native stack top
 *   before JS execution. Async bindings execute concurrently on [jobDispatcher].
 * - **Mutexes**:
 *   - [rootEvaluationMutex]: Serializes top-level evaluations while allowing nested calls in the same session.
 *   - [jsMutex]: Guards all native runtime/context access across threads (eval, microtasks, bindings, GC, close).
 *   - [jobsMutex]: Protects session state, active result handles, and tracked [asyncJobs]. It is only ever
 *     taken with `withLockSync`, never with the suspending `withLock`, and never held while a job is cancelled:
 *     see the property.
 *   - [interruptMutex]: Synchronizes native interrupt requests and polling independently of [jsMutex].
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
        if (evalException == null) {
            evalException = throwable
        }
    }
    private val coroutineScope = CoroutineScope(SupervisorJob() + jobDispatcher + exceptionHandler)

    /**
     * Avoid concurrent executions.
     */
    private val jsMutex = Mutex()
    private val interruptMutex = Mutex()
    private val rootEvaluationMutex = Mutex()

    /** Tells the other instances which evaluation holds [rootEvaluationMutex]: see [EvaluationWaits]. */
    private val rootEvaluation = RootEvaluationLock()
    private val runtimeProgress = MutableStateFlow(0L)

    /**
     * Only ever taken with `withLockSync`. A coroutine that waits for a [Mutex] with the suspending
     * `withLock` is handed the lock when its holder lets go, before it runs again. If it needs the
     * engine's thread to run again, and that thread is meanwhile trying the same lock with
     * `withLockSync` (the completion handler of a host call does), neither ever gets on: close()
     * called from another thread used to end like that.
     */
    private val jobsMutex = Mutex()
    private val asyncJobs = mutableListOf<AsyncJob>()
    private val unreleasedAsyncHandles = mutableListOf<Long>()
    private val activeEvaluateResults = mutableSetOf<Long>()

    @PublishedApi
    internal actual val typeConverters = TypeConverters()

    private val closed = AtomicBoolean(false)

    actual var isClosed: Boolean
        get() = closed.load()
        private set(value) = closed.store(value)

    actual val version: String get() = nativeGetVersion()

    actual var memoryLimit: Long = -1L
        set(value) {
            withJsLockSync {
                ensureNotClosed()
                field = value
                setMemoryLimit(runtime, globals, value)
            }
        }

    actual var maxStackSize: Long = 256 * 1024L
        set(value) {
            withJsLockSync {
                ensureNotClosed()
                field = value
                setMaxStackSize(runtime, globals, value)
            }
        }

    actual val memoryUsage: MemoryUsage
        get() = withJsLockSync {
            ensureNotClosed()
            getMemoryUsage(runtime, globals)
        }

    actual var evaluationTimeoutMillis: Long = -1L

    actual fun interruptEvaluation() {
        interruptMutex.withLockSync {
            ensureNotClosed()
            requestInterrupt(interruptState)
        }
        signalRuntimeProgress()
    }

    @ExperimentalQuickJsApi
    actual fun <T> withNativeContext(block: (QuickJsNativeContext) -> T): T {
        return withJsLockSync {
            ensureNotClosed()
            updateStackTop(runtime, globals)
            block(QuickJsNativeContext(contextAddress = context, runtimeAddress = runtime))
        }
    }

    @ExperimentalQuickJsApi
    actual fun onNativeClose(cleanup: (QuickJsNativeContext) -> Unit) {
        withJsLockSync {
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
            // Give the runtime the default that maxStackSize states. Until the property is
            // assigned the engine would otherwise keep its own limit of 1 MB, which is the whole
            // stack of a thread created with defaults: deep recursion then overflows the real
            // stack and ends the process instead of raising an error.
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
        return withJsLockSync {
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
        withJsLockSync {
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
        withJsLockSync {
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
        withJsLockSync {
            ensureNotClosed()
            modules.add(compile(context, globals, name, code, true))
        }
    }

    actual fun addModule(bytecode: ByteArray) {
        withJsLockSync {
            ensureNotClosed()
            modules.add(bytecode)
        }
    }

    @Throws(QuickJsException::class)
    actual fun compile(code: String, filename: String, asModule: Boolean): ByteArray {
        return withJsLockSync {
            ensureNotClosed()
            return compile(context, globals, filename, code, asModule)
        }
    }

    @Throws(QuickJsException::class)
    actual fun resolveModuleGraph(entryBytecode: ByteArray): Set<String> = withJsLockSync {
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

    /**
     * Rejects the call of an async function with [error]. The call has to end: left pending, it
     * keeps its script waiting for ever. So when the error cannot be passed to the script, which
     * takes memory, the evaluation fails with it instead.
     * Must be called with [jsMutex] held.
     */
    private fun rejectAsyncCall(session: EvaluationSession, rejectHandle: Long, error: Throwable) {
        try {
            // Call reject() on JNI side
            invokeJsFunction(context = context, globals = globals, handle = rejectHandle, args = arrayOf(error))
        } catch (_: Throwable) {
            jobsMutex.withLockSync {
                if (ASYNC_CALL_NOT_REJECTED !in session.unhandledRejections) {
                    session.unhandledRejections[ASYNC_CALL_NOT_REJECTED] = error
                }
            }
        }
    }

    /** Coordinates evaluation, root-level locking, and interrupt/cancellation translation. */
    private suspend fun evalAndAwait(evalBlock: suspend () -> Long): Any? {
        ensureNotClosed()
        // The session of the evaluation whose host function is making this one, if there is one.
        // A session of this instance is gone on with. A session of another instance is not: this
        // evaluation is a root evaluation here, with a time limit, an interrupt and a clean-up of
        // its own. Taken for a part of the other instance's evaluation it had none of them:
        // cancelling its caller did not stop it, its async functions ran to their end, and its
        // unhandled rejections failed the other instance's evaluation.
        val caller = coroutineContext[EvaluationSession]
        if (caller != null && caller.owner === this) {
            return evalNested(caller, evalBlock)
        }
        while (true) {
            // The root evaluation that is under way here may be waiting for the caller. Waiting
            // for it would never end, so this one runs as a part of it: see [EvaluationWaits].
            val holder = if (caller == null) {
                null
            } else {
                EvaluationWaits.waitOrJoin(caller.waitNode, rootEvaluation)
            }
            if (caller == null || holder == null) {
                // The caller waits until this evaluation has ended, and no longer: the wait is
                // taken back before another evaluation can hold this runtime. Left a moment
                // longer, it would say that the caller waits for that one
                val waiting = caller?.waitNode
                var noted = waiting != null
                val waitOver = {
                    if (noted && waiting != null) {
                        noted = false
                        EvaluationWaits.waitEnded(waiting, rootEvaluation)
                    }
                }
                try {
                    return evalRoot(evalBlock, waitOver)
                } finally {
                    // For an evaluation that did not get as far as holding the runtime
                    waitOver()
                }
            }
            val holderSession = holder.session as EvaluationSession
            var started = false
            try {
                return evalNested(holderSession) {
                    started = true
                    evalBlock()
                }
            } catch (e: CancellationException) {
                // The holder ended before this evaluation began. It waits for nothing any more,
                // so the question is asked again
                if (started || !holderSession.ended) throw e
                coroutineContext.ensureActive()
            } finally {
                EvaluationWaits.waitEnded(caller.waitNode, holder)
            }
        }
    }

    /** Runs an evaluation that a host function makes as a part of the evaluation of [session]. */
    private suspend fun evalNested(session: EvaluationSession, evalBlock: suspend () -> Long): Any? {
        return try {
            evalInSession(session, isRoot = false, evalBlock)
        } catch (e: QuickJsException) {
            coroutineContext.ensureActive()
            if (isClosed) throw CancellationException("Already closed.")
            if (pollInterrupt()) throw QuickJsInterruptedException(e.message)
            throw e
        }
    }

    /**
     * Runs a root evaluation: one at a time, with its own time limit, interrupt and clean-up.
     * [ended] is called when it is over, before another root evaluation can begin.
     */
    private suspend fun evalRoot(evalBlock: suspend () -> Long, ended: () -> Unit): Any? {
        return rootEvaluationMutex.withLock {
            evalException = null
            // A request made between evaluations may have fired in other JS calls.
            if (wasInterrupted()) {
                jsMutex.withLock {
                    if (!isClosed) clearPendingJobs(runtime, globals, maxStackSize)
                }
            }
            resetInterruptState(evaluationTimeoutMillis)
            // Cancellation alone can't stop busy JavaScript, so hook it up
            // to a native interrupt.
            val session = EvaluationSession(this)
            rootEvaluation.holder = session.waitNode
            val interruptOnCancel = Job(coroutineContext.job)
            interruptOnCancel.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    requestInterruptIfOpen()
                    // The async functions are cancelled here too, and not only at the end of the
                    // evaluation: getting there needs this runtime's thread, and one of them may be
                    // keeping it with a busy script of another runtime. Cancelling that async
                    // function from here is what interrupts the script.
                    cancelAsyncJobsOf(session)
                }
            }
            try {
                evalInSession(session, isRoot = true, evalBlock)
            } catch (e: QuickJsException) {
                // Cancellation wins over the interrupt error
                coroutineContext.ensureActive()
                // close() interrupts too, report it like the other close paths
                if (isClosed) throw CancellationException("Already closed.")
                if (pollInterrupt()) throw QuickJsInterruptedException(e.message)
                throw e
            } finally {
                // The flags are reset with the engine in hand, and the stack limit is restored
                // first when an interrupt has fired. An interrupt sets the limit to 1 byte.
                // Reset without the engine, the flags could be cleared just after a script
                // that a host function of this evaluation was still running had been
                // interrupted. Nothing then said that the limit was to be restored, and every
                // later evaluation failed with "stack overflow".
                withContext(NonCancellable) {
                    jsMutex.withLock {
                        // Not before the engine is in hand: a host function of this evaluation
                        // may be running a script that keeps it, and until then cancelling the
                        // caller has to go on interrupting that script
                        interruptOnCancel.complete()
                        if (!isClosed && wasInterrupted()) {
                            clearPendingJobs(runtime, globals, maxStackSize)
                        }
                        resetInterruptState(0L)
                    }
                }
                ended()
                rootEvaluation.holder = null
            }
        }
    }

    /** Runs evaluation within [session], awaiting the result and cleaning up in `finally`. */
    private suspend fun evalInSession(
        session: EvaluationSession,
        isRoot: Boolean,
        evalBlock: suspend () -> Long,
    ): Any? {
        var resultHandle: Long? = null
        val evaluation = EvaluationState()
        try {
            loadModules(session)
            resultHandle = jsMutex.withLock {
                ensureNotClosed()
                ensureNotEnded(session)
                val handle = withEvaluation(session, evaluation) { evalBlock() }
                resultHandle = handle
                evaluation.handle = handle
                evaluation.promiseId = getEvaluateResultPromiseId(
                    context = context,
                    globals = globals,
                    handle = handle,
                )
                jobsMutex.withLockSync {
                    if (isClosed) throw CancellationException("Already closed.")
                    val rejection = session.unhandledRejections.remove(evaluation.promiseId)
                    if (evaluation.exception == null) evaluation.exception = rejection
                    session.evaluations[evaluation.promiseId] = evaluation
                    activeEvaluateResults += handle
                }
                handle
            }
            awaitEvaluateResult(session, evaluation, isRoot)
            if (pollInterrupt()) {
                handleException(session, evaluation, isRoot)
            }
            val result = jsMutex.withLock {
                if (isClosed) throw CancellationException("Already closed.")
                ensureNotEnded(session)
                withEvaluation(session, evaluation) {
                    getEvaluateResult(context, globals, resultHandle)
                }
            }
            handleException(session, evaluation, isRoot)
            return result
        } finally {
            // From here on no evaluation of a host function of this one starts or goes on. One
            // that started now could keep the engine for as long as its script runs, with the
            // clean-up below waiting for it, and it would run on with the flags of this
            // evaluation reset.
            if (isRoot) session.ended = true
            val handle = resultHandle
            val clearJobs = isRoot && pollInterrupt()
            if (handle != null || isRoot) {
                withContext(NonCancellable) {
                    val jobsToCancel = jobsMutex.withLockSync {
                        if (handle != null) {
                            session.evaluations.remove(evaluation.promiseId)
                            activeEvaluateResults.remove(handle)
                        }
                        if (isRoot) {
                            // Also one that is listed and not started yet
                            asyncJobs.filter { it.session === session && !it.job.isCompleted }
                                .map { it.job }
                        } else {
                            emptyList()
                        }
                    }
                    jobsToCancel.forEach { it.cancel() }
                    val handlesToRelease = jobsMutex.withLockSync {
                        if (unreleasedAsyncHandles.isEmpty()) {
                            null
                        } else {
                            unreleasedAsyncHandles.toLongArray().also { unreleasedAsyncHandles.clear() }
                        }
                    }
                    if (handle != null || clearJobs || handlesToRelease != null) {
                        jsMutex.withLock {
                            if (!isClosed) {
                                if (handle != null) {
                                    releaseEvaluateResult(context, globals, handle)
                                }
                                if (handlesToRelease != null) {
                                    releaseJsFunctionByHandles(context, globals, *handlesToRelease)
                                }
                                if (clearJobs) {
                                    clearPendingJobs(runtime, globals, maxStackSize)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    actual fun gc() {
        withJsLockSync {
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
        val jobsToCancel = jobsMutex.withLockSync {
            val jobs = asyncJobs.map { it.job }
            asyncJobs.clear()
            unreleasedAsyncHandles.clear()
            activeEvaluateResults.clear()
            jobs
        }
        // Not under the lock: a job that ends at once runs its completion handler here, and that
        // handler takes the lock
        jobsToCancel.forEach { it.cancel() }
        var nativeCleanupError: Throwable? = null
        jsMutex.withLockSync {
            if (context != 0L && runtime != 0L) {
                updateStackTop(runtime, globals)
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
            if (globals != 0L) {
                releaseGlobals(context, globals)
                globals = 0
            }
            if (context != 0L) {
                releaseContext(context)
                context = 0
            }
            if (runtime != 0L) {
                interruptMutex.withLockSync {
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

    /** Cancels the async functions of [session] that are still running. May be called on any thread. */
    private fun cancelAsyncJobsOf(session: EvaluationSession) {
        val jobs = jobsMutex.withLockSync {
            // Not only the active ones: an async function is in the list a moment before it
            // is started, and one that is cancelled then does not start
            asyncJobs.filter { it.session === session && !it.job.isCompleted }.map { it.job }
        }
        jobs.forEach { it.cancel() }
    }

    private fun requestInterruptIfOpen() {
        interruptMutex.withLockSync {
            if (interruptState != 0L) requestInterrupt(interruptState)
        }
    }

    private fun resetInterruptState(timeoutMillis: Long) {
        interruptMutex.withLockSync {
            if (interruptState != 0L) resetInterrupt(interruptState, timeoutMillis)
        }
    }

    private fun wasInterrupted(): Boolean = interruptMutex.withLockSync {
        interruptState != 0L && wasInterrupted(interruptState)
    }

    private fun pollInterrupt(): Boolean = interruptMutex.withLockSync {
        interruptState != 0L && pollInterrupt(interruptState)
    }

    private inline fun <T> withJsLockSync(block: () -> T): T {
        if (isInBindingCallback(this)) return block()
        return jsMutex.withLockSync(block)
    }

    /** Drives the event loop by draining pending microtasks and awaiting async jobs. */
    private suspend fun awaitEvaluateResult(
        session: EvaluationSession,
        evaluation: EvaluationState,
        isRoot: Boolean,
    ) {
        while (true) {
            val observedProgress = runtimeProgress.value
            val (resultPending, executedJobs) = jsMutex.withLock {
                if (isClosed) throw CancellationException("Already closed.")
                ensureNotEnded(session)
                withEvaluationSession(session) {
                    var executedAny = false
                    // Not stopped by an unhandled rejection: one can be handled by a job still queued.
                    while (!pollInterrupt() && evaluation.exception == null) {
                        val executed = executePendingJob(context, globals)
                        executedAny = executedAny || executed
                        if (!executed || pollInterrupt()) break
                    }
                    isEvaluateResultPending(context, globals, evaluation.handle) to executedAny
                }
            }

            val interrupted = pollInterrupt()
            var hasUnhandledException = false
            val activeJobs = if (isRoot) {
                jobsMutex.withLockSync {
                    hasUnhandledException = evaluation.exception != null ||
                            session.unhandledRejections.isNotEmpty()
                    asyncJobs.filter { it.session === session && it.job.isActive }
                        .map { it.job }
                }
            } else {
                emptyList()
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
            jobsMutex.withLockSync {
                evaluation.exception = null
                if (isRoot) {
                    session.unhandledRejections.clear()
                    evalException = null
                }
            }
            throw QuickJsException("InternalError: interrupted")
        }
        val exception = jobsMutex.withLockSync {
            evaluation.exception.also { evaluation.exception = null }
                ?: if (isRoot) {
                    session.unhandledRejections.entries.firstOrNull()?.let {
                        session.unhandledRejections.remove(it.key)
                    }
                } else {
                    null
                }
                ?: evalException.also { evalException = null }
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
        requireNotNull(moduleNormalizer) {
            "A module normalizer is not configured."
        }.normalize(baseName, requestedName)

    /** Loads module content synchronously for the JNI bridge. */
    @Suppress("unused")
    private fun loadModule(name: String, importType: Int): Any? {
        resolvingModuleNames?.add(name)
        return moduleLoader?.load(name, importTypeFromNativeCode(importType))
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
        moduleLoader?.onCompiled(name, bytecode)
    }

    /** Reports a failed module loading attempt to the runtime's loader. */
    @Suppress("unused")
    private fun onModuleLoadFailed(name: String, importType: Int) {
        moduleLoader?.onLoadFailed(name, importTypeFromNativeCode(importType))
    }

    private fun importTypeFromNativeCode(code: Int): ModuleImportType = when (code) {
        0 -> ModuleImportType.Js
        1 -> ModuleImportType.Text
        2 -> ModuleImportType.Json
        3 -> ModuleImportType.Bytes
        else -> qjsError("Unknown module import type code: $code")
    }

    /** Loads queued modules using the legacy addModule behavior. */
    private suspend fun loadModules(session: EvaluationSession) = jsMutex.withLock {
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
        val released = AtomicBoolean(false)
        val job = coroutineScope.launch(context = session, start = CoroutineStart.LAZY) {
            try {
                val result = block(args.sliceArray(2..<args.size))
                jsMutex.withLock {
                    if (isClosed) return@withLock
                    if (isActive && !pollInterrupt()) {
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
                    if (released.compareAndSet(expectedValue = false, newValue = true)) {
                        releaseJsFunctionByHandles(context, globals, resolveHandle, rejectHandle)
                    }
                }
            } catch (e: Throwable) {
                val asyncJob = coroutineContext.job
                withContext(NonCancellable) {
                    jsMutex.withLock {
                        if (isClosed || released.load()) return@withLock
                        try {
                            if (asyncJob.isActive && !pollInterrupt()) {
                                withEvaluationSession(session) {
                                    rejectAsyncCall(session, rejectHandle, e)
                                }
                            }
                        } finally {
                            if (released.compareAndSet(expectedValue = false, newValue = true)) {
                                releaseJsFunctionByHandles(context, globals, resolveHandle, rejectHandle)
                            }
                        }
                    }
                }
            } finally {
                signalRuntimeProgress()
            }
        }
        val added = jobsMutex.withLockSync {
            if (isClosed) {
                false
            } else {
                asyncJobs += AsyncJob(job, session)
                true
            }
        }
        if (!added) {
            job.cancel()
            return
        }
        try {
            job.start()
        } catch (e: Throwable) {
            jobsMutex.withLockSync { asyncJobs.removeAll { it.job == job } }
            throw e
        }
        job.invokeOnCompletion {
            jobsMutex.withLockSync {
                asyncJobs.removeAll { it.job == job }
                if (!isClosed && !released.load()) {
                    unreleasedAsyncHandles += resolveHandle
                    unreleasedAsyncHandles += rejectHandle
                }
            }
            signalRuntimeProgress()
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
        jobsMutex.withLockSync {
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
        jobsMutex.withLockSync {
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
        jobsMutex.withLockSync {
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

    private fun signalRuntimeProgress() {
        runtimeProgress.update { it + 1 }
    }

    /**
     * Refuses to go on with an evaluation that a host function has made when the evaluation that
     * called the host function has ended. Must be called with [jsMutex] held.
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

    private external fun updateStackTop(runtime: Long, globals: Long)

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
        /** The instance whose root evaluation this session was made for. */
        val owner: QuickJs,
    ) : AbstractCoroutineContextElement(Key) {
        val evaluations = mutableMapOf<Long, EvaluationState>()
        val unhandledRejections = linkedMapOf<Long, Throwable>()

        /** What the host functions of this session wait for on other instances. */
        val waitNode = EvaluationWaitNode(this)

        /**
         * Set when the evaluation that this session was made for begins its clean-up. Its host
         * functions are cancelled then, and an evaluation that one of them still makes on this
         * instance must not run: no time limit and no cancellation would apply to it any more.
         * Set once, by the root evaluation. Read with [jsMutex] held where an evaluation is
         * refused, so that one that was let in is over before the flags are reset.
         */
        @Volatile
        var ended = false

        companion object Key : CoroutineContext.Key<EvaluationSession>
    }

    actual companion object {
        /**
         * Under this key an evaluation session keeps the error of an async function whose call
         * could not be rejected. No promise has this id.
         */
        private const val ASYNC_CALL_NOT_REJECTED = Long.MIN_VALUE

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
