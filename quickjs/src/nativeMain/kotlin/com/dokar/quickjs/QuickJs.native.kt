package com.dokar.quickjs

import com.dokar.quickjs.binding.AsyncFunctionBinding
import com.dokar.quickjs.binding.Binding
import com.dokar.quickjs.binding.FunctionBinding
import com.dokar.quickjs.binding.JsObjectHandle
import com.dokar.quickjs.binding.ObjectBinding
import com.dokar.quickjs.bridge.ExecuteJobResult
import com.dokar.quickjs.bridge.JsPromise
import com.dokar.quickjs.bridge.compile
import com.dokar.quickjs.bridge.defineFunction
import com.dokar.quickjs.bridge.defineObject
import com.dokar.quickjs.bridge.evaluate
import com.dokar.quickjs.bridge.executePendingJob
import com.dokar.quickjs.bridge.invokeJsFunction
import com.dokar.quickjs.bridge.ktMemoryUsage
import com.dokar.quickjs.bridge.objectHandleToStableRef
import com.dokar.quickjs.bridge.resolveModuleGraph
import com.dokar.quickjs.bridge.installModuleLoader
import com.dokar.quickjs.bridge.installPromiseRejectionHandler
import com.dokar.quickjs.bridge.updateStackTop
import com.dokar.quickjs.converter.TypeConverter
import com.dokar.quickjs.converter.TypeConverters
import com.dokar.quickjs.converter.castValueOr
import com.dokar.quickjs.converter.typeOfInstance
import com.dokar.quickjs.internal.isInBindingCallback
import com.dokar.quickjs.internal.withBindingCallback
import com.dokar.quickjs.util.jsDetectModule
import com.dokar.quickjs.util.withLockSync
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.toLong
import kotlinx.cinterop.toKStringFromUtf8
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
import quickjs.JSContext
import quickjs.JSRuntime
import quickjs.JS_FreeContext
import quickjs.JS_FreeRuntime
import quickjs.JS_GetRuntime
import quickjs.JS_NewContext
import quickjs.JS_NewRuntime
import quickjs.JS_RunGC
import quickjs.JS_SetMaxStackSize
import quickjs.JS_SetMemoryLimit
import quickjs.JsException
import quickjs.QJSValue
import quickjs.qjs_free_value
import quickjs.qjs_get_exception
import quickjs.qjs_interrupt_check_or_throw
import quickjs.qjs_interrupt_clear_pending_jobs
import quickjs.qjs_interrupt_fired
import quickjs.qjs_interrupt_free
import quickjs.qjs_interrupt_install
import quickjs.qjs_interrupt_poll
import quickjs.qjs_interrupt_request
import quickjs.qjs_interrupt_reset
import quickjs.qjs_module_install_attribute_checker
import quickjs.qjs_module_loader_free
import quickjs.qjs_module_loader_resume
import quickjs.qjs_promise_rejection_tracker_free
import quickjs.qjs_promise_rejection_tracker_resume
import quickjs.qjs_promise_rejection_tracker_suspend
import quickjs.quickjs_version
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlin.reflect.typeOf

/**
 * Kotlin/Native implementation of [QuickJs] backed by C interop pointers ([JSRuntime], [JSContext]).
 *
 * Concurrency & Architecture:
 * - **Threads**: QuickJS is single-threaded; any thread holding [jsMutex] updates the native stack top
 *   before JS execution. Async bindings execute concurrently on [jobDispatcher].
 * - **Mutexes**:
 *   - [rootEvaluationMutex]: Serializes top-level evaluations while allowing nested calls in the same session.
 *   - [jsMutex]: Guards all native runtime/context access across threads (eval, microtasks, bindings, GC, close).
 *   - [jobsMutex]: Protects session state, active promises, and tracked [asyncJobs]. It is only ever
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
 * │ checkException                               │
 * │ • Extract resolved result or throw failure   │
 * └──────────────────────┬───────────────────────┘
 *                        │
 *                        ▼
 * ┌──────────────────────────────────────────────┐
 * │ finally                                      │
 * │ • Free result promise                        │
 * │ • Cancel active jobs & clear pending queue   │
 * └──────────────────────────────────────────────┘
 * ```
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
actual class QuickJs private constructor(
    private val jobDispatcher: CoroutineDispatcher,
    private val moduleLoader: ModuleLoader?,
) {
    private val moduleNormalizer = moduleLoader?.normalizer

    private val runtime: CPointer<JSRuntime> = JS_NewRuntime()
        ?: qjsError("Failed to create js runtime.")

    private val context: CPointer<JSContext> = JS_NewContext(runtime) ?: run {
        JS_FreeRuntime(runtime)
        qjsError("Failed to create js context.")
    }

    private val ref = StableRef.create(this)

    private var interruptState: COpaquePointer? = null
    private var promiseRejectionTrackerState: COpaquePointer? = null
    private var moduleLoaderState: COpaquePointer? = null

    private var evalException: Throwable? = null
    private var currentEvaluationSession: EvaluationSession? = null

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (evalException == null) {
            evalException = throwable
        }
    }
    private val coroutineScope = CoroutineScope(SupervisorJob() + jobDispatcher + exceptionHandler)

    private val objectBindings = mutableMapOf<Long, ObjectBinding>()
    private val globalFunctions = mutableMapOf<String, Binding>()
    private val nativeCloseHandlers = mutableListOf<(QuickJsNativeContext) -> Unit>()

    private val managedJsValues = mutableListOf<CValue<QJSValue>>()

    private val modules = mutableListOf<ByteArray>()
    private var resolvingModuleNames: LinkedHashSet<String>? = null
    /** Suppresses parent notifications after a nested synchronous loader failure. */
    internal var moduleLoadFailureVersion = 0L
        private set

    /** How many host functions are running, one inside the other. Changed under the JS lock. */
    private var hostCallDepth = 0
    private val insideHostCall: Boolean get() = hostCallDepth > 0

    /**
     * Only ever taken with `withLockSync`. A coroutine that waits for a [Mutex] with the suspending
     * `withLock` is handed the lock when its holder lets go, before it runs again. If it needs the
     * engine's thread to run again, and that thread is meanwhile trying the same lock with
     * `withLockSync` (the completion handler of a host call does), neither ever gets on: close()
     * called from another thread used to end like that.
     */
    private val jobsMutex = Mutex()
    private val asyncJobs = mutableListOf<AsyncJob>()
    private val activePromiseFuncs = mutableSetOf<AsyncPromiseFuncs>()
    private val unreleasedPromiseFuncs = mutableListOf<AsyncPromiseFuncs>()
    private val activePromises = mutableListOf<JsPromise>()

    /**
     * Avoid concurrent executions.
     */
    private val jsMutex = Mutex()
    private val interruptMutex = Mutex()
    private val rootEvaluationMutex = Mutex()

    /** Tells the other instances which evaluation holds [rootEvaluationMutex]: see [EvaluationWaits]. */
    private val rootEvaluation = RootEvaluationLock()
    private val runtimeProgress = MutableStateFlow(0L)

    @PublishedApi
    internal actual val typeConverters = TypeConverters()

    private val closed = AtomicBoolean(false)

    actual var isClosed: Boolean
        get() = closed.load()
        private set(value) = closed.store(value)

    actual val version: String
        get() {
            ensureNotClosed()
            return quickjs_version()!!.toKStringFromUtf8()
        }

    actual var memoryLimit: Long = -1
        set(value) {
            withJsLockSync {
                ensureNotClosed()
                field = value
                JS_SetMemoryLimit(runtime, value.toULong())
            }
        }

    actual var maxStackSize: Long = 256 * 1024L
        set(value) {
            withJsLockSync {
                ensureNotClosed()
                field = value
                JS_SetMaxStackSize(runtime, value.toULong())
            }
        }

    actual val memoryUsage: MemoryUsage
        get() = withJsLockSync {
            ensureNotClosed()
            runtime.ktMemoryUsage()
        }

    actual var evaluationTimeoutMillis: Long = -1L

    actual fun interruptEvaluation() {
        interruptMutex.withLockSync {
            ensureNotClosed()
            qjs_interrupt_request(interruptState)
        }
        signalRuntimeProgress()
    }

    @ExperimentalQuickJsApi
    actual fun <T> withNativeContext(block: (QuickJsNativeContext) -> T): T {
        return withJsLockSync {
            ensureNotClosed()
            updateStackTop(runtime, insideHostCall)
            block(
                QuickJsNativeContext(
                    contextAddress = context.toLong(),
                    runtimeAddress = runtime.toLong(),
                )
            )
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
        // Give the runtime the default that maxStackSize states. Until the property is assigned
        // the engine would otherwise keep its own limit of 1 MB, larger than the stack of a
        // secondary thread on iOS: deep recursion then overflows the real stack and ends the
        // process instead of raising an error.
        JS_SetMaxStackSize(runtime, maxStackSize.toULong())
        interruptState = qjs_interrupt_install(runtime)
        val trackerState = installPromiseRejectionHandler(ref, runtime)
        if (trackerState == null) {
            JS_FreeContext(context)
            interruptState?.let { qjs_interrupt_free(runtime, it) }
            interruptState = null
            JS_FreeRuntime(runtime)
            ref.dispose()
            qjsError("Failed to install promise rejection tracker.")
        }
        promiseRejectionTrackerState = trackerState
        if (moduleLoader != null) {
            val loaderState = installModuleLoader(ref, runtime, interruptState)
            if (loaderState == null) {
                JS_FreeContext(context)
                qjs_promise_rejection_tracker_free(runtime, trackerState)
                promiseRejectionTrackerState = null
                interruptState?.let { qjs_interrupt_free(runtime, it) }
                interruptState = null
                JS_FreeRuntime(runtime)
                ref.dispose()
                qjsError("Failed to install module loader.")
            }
            moduleLoaderState = loaderState
        } else {
            qjs_module_install_attribute_checker(runtime)
        }
    }

    actual fun addTypeConverters(vararg converters: TypeConverter<*, *>) {
        typeConverters.addConverters(*converters)
    }

    actual fun defineBinding(
        name: String,
        binding: ObjectBinding,
        parent: JsObjectHandle
    ): JsObjectHandle {
        return withJsLockSync {
            ensureNotClosed()
            val handle = context.defineObject(
                quickJsRef = ref,
                parentHandle = parent.nativeHandle,
                name = name,
                binding = binding,
            )
            objectBindings[handle] = binding
            JsObjectHandle(handle)
        }
    }

    actual fun <R> defineBinding(
        name: String,
        binding: FunctionBinding<R>
    ) {
        withJsLockSync {
            ensureNotClosed()
            context.defineFunction(
                quickJsRef = ref,
                parent = null,
                parentHandle = JsObjectHandle.globalThis.nativeHandle,
                name = name,
                isAsync = false,
            )
            globalFunctions[name] = binding
        }
    }

    actual fun <R> defineBinding(
        name: String,
        binding: AsyncFunctionBinding<R>
    ) {
        withJsLockSync {
            ensureNotClosed()
            context.defineFunction(
                quickJsRef = ref,
                parent = null,
                parentHandle = JsObjectHandle.globalThis.nativeHandle,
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
            modules.add(context.compile(code = code, filename = name, asModule = true, insideHostCall))
        }
    }

    actual fun addModule(bytecode: ByteArray) {
        withJsLockSync {
            ensureNotClosed()
            modules.add(bytecode)
        }
    }

    @Throws(QuickJsException::class)
    actual fun compile(
        code: String,
        filename: String,
        asModule: Boolean
    ): ByteArray {
        return withJsLockSync {
            ensureNotClosed()
            return context.compile(code = code, filename = filename, asModule = asModule, insideHostCall)
        }
    }

    @Throws(QuickJsException::class)
    actual fun resolveModuleGraph(entryBytecode: ByteArray): Set<String> = withJsLockSync {
        ensureNotClosed()
        val graphContext = JS_NewContext(runtime)
            ?: qjsError("Failed to create module graph context.")
        val names = linkedSetOf<String>()
        resolvingModuleNames = names
        try {
            names += graphContext.resolveModuleGraph(entryBytecode, insideHostCall)
            names
        } finally {
            resolvingModuleNames = null
            JS_FreeContext(graphContext)
        }
    }

    @Throws(QuickJsException::class, CancellationException::class)
    actual suspend inline fun <reified T> evaluate(bytecode: ByteArray): T {
        return castValueOr(evalInternal(bytecode = bytecode), typeOf<T>()) {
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
        return castValueOr(
            evalInternal(code = code, filename = filename, asModule = asModule),
            typeOf<T>()
        ) {
            typeConverters.convert(
                source = it,
                sourceType = if (it is JsPromise) typeOf<JsPromise>() else typeOfInstance(typeConverters, it),
                targetType = typeOf<T>()
            )
        }
    }

    @PublishedApi
    @Throws(QuickJsException::class, CancellationException::class)
    internal suspend fun evalInternal(bytecode: ByteArray): Any? = evalAndAwait {
        context.evaluate(bytecode = bytecode, insideHostCall)
    }

    @PublishedApi
    @Throws(QuickJsException::class, CancellationException::class)
    internal suspend fun evalInternal(
        code: String,
        filename: String,
        asModule: Boolean
    ): Any? = evalAndAwait {
        context.evaluate(code = code, filename = filename, asModule = asModule, insideHostCall)
    }

    actual fun gc() {
        withJsLockSync {
            ensureNotClosed()
            JS_RunGC(runtime)
        }
    }

    actual fun close() {
        if (isInBindingCallback(this)) {
            qjsError("Cannot close QuickJs from within a binding callback.")
        }
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
        // A busy evaluation holds the JS lock until it returns, so interrupt it
        // first. Without this, closing while something like 'while(true){}' is
        // running would wait forever.
        requestInterruptIfOpen()
        val (jobsToCancel, promisesToFree, promiseFuncsToFree) = jobsMutex.withLockSync {
            evalException = null
            val jobs = asyncJobs.map { it.job }
            asyncJobs.clear()
            val promises = activePromises.toList()
            activePromises.clear()
            val funcs = activePromiseFuncs.toList()
            activePromiseFuncs.clear()
            unreleasedPromiseFuncs.clear()
            Triple(jobs, promises, funcs)
        }
        // Not under the lock: a job that ends at once runs its completion handler here, and that
        // handler takes the lock
        jobsToCancel.forEach { it.cancel() }
        signalRuntimeProgress()
        var nativeCleanupError: Throwable? = null
        jsMutex.withLockSync {
            updateStackTop(runtime, insideHostCall)
            nativeCloseHandlers.asReversed().forEach { cleanup ->
                try {
                    cleanup(
                        QuickJsNativeContext(
                            contextAddress = context.toLong(),
                            runtimeAddress = runtime.toLong(),
                        )
                    )
                } catch (error: Throwable) {
                    if (nativeCleanupError == null) nativeCleanupError = error
                }
            }
            nativeCloseHandlers.clear()
            promisesToFree.forEach { it.free(context) }
            promiseFuncsToFree.forEach { funcs ->
                if (funcs.released.compareAndSet(expectedValue = false, newValue = true)) {
                    qjs_free_value(context, funcs.resolve)
                    qjs_free_value(context, funcs.reject)
                }
            }
            managedJsValues.forEach { qjs_free_value(context, it) }
            managedJsValues.clear()
            // Dispose stable refs
            objectBindings.keys.forEach { handle ->
                objectHandleToStableRef(handle)?.let {
                    qjs_free_value(context, it.get())
                    it.dispose()
                }
            }
            objectBindings.clear()
            globalFunctions.clear()
            JS_FreeContext(context)
            moduleLoaderState?.let {
                qjs_module_loader_free(runtime, it)
                moduleLoaderState = null
            }
            promiseRejectionTrackerState?.let {
                qjs_promise_rejection_tracker_free(runtime, it)
                promiseRejectionTrackerState = null
            }
            interruptMutex.withLockSync {
                interruptState?.let { qjs_interrupt_free(runtime, it) }
                interruptState = null
            }
            JS_FreeRuntime(runtime)
        }
        modules.clear()
        ref.dispose()
        nativeCleanupError?.let { throw it }
    }

    internal fun registerAsyncPromiseFuncs(
        resolve: CValue<QJSValue>,
        reject: CValue<QJSValue>,
    ): AsyncPromiseFuncs {
        val funcs = AsyncPromiseFuncs(resolve = resolve, reject = reject)
        jobsMutex.withLockSync { activePromiseFuncs += funcs }
        return funcs
    }

    internal fun releasePromiseFuncs(funcs: AsyncPromiseFuncs) {
        if (funcs.released.compareAndSet(expectedValue = false, newValue = true)) {
            qjs_free_value(context, funcs.resolve)
            qjs_free_value(context, funcs.reject)
            jobsMutex.withLockSync { activePromiseFuncs.remove(funcs) }
        }
    }

    /** Bridges a JS async binding call to a Kotlin coroutine, signaling progress on completion. */
    internal actual fun invokeAsyncFunction(
        args: Array<Any?>,
        block: suspend (bindingArgs: Array<Any?>) -> Any?
    ) {
        val promiseFuncs = args[0] as AsyncPromiseFuncs
        if (isClosed) {
            releasePromiseFuncs(promiseFuncs)
            return
        }
        val session = currentEvaluationSession
            ?: qjsError("Async function was invoked outside an evaluation.")
        val job = coroutineScope.launch(context = session, start = CoroutineStart.LAZY) {
            try {
                val result = block(args.sliceArray(2..<args.size))
                jsMutex.withLock {
                    if (isClosed) return@withLock
                    if (isActive && !pollInterrupt()) {
                        withEvaluationSession(session) {
                            context.invokeJsFunction(promiseFuncs.resolve, arrayOf(result), insideHostCall)
                        }
                    }
                    releasePromiseFuncs(promiseFuncs)
                }
            } catch (e: Throwable) {
                val asyncJob = coroutineContext.job
                withContext(NonCancellable) {
                    jsMutex.withLock {
                        if (isClosed || promiseFuncs.released.load()) return@withLock
                        try {
                            if (asyncJob.isActive && !pollInterrupt()) {
                                withEvaluationSession(session) {
                                    rejectAsyncCall(session, promiseFuncs, e)
                                }
                            }
                        } finally {
                            releasePromiseFuncs(promiseFuncs)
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
            releasePromiseFuncs(promiseFuncs)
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
                if (!isClosed && !promiseFuncs.released.load()) {
                    unreleasedPromiseFuncs += promiseFuncs
                }
            }
            signalRuntimeProgress()
        }
    }

    /**
     * Rejects the call of an async function with [error]. The call has to end: left pending, it
     * keeps its script waiting for ever. So when the error cannot be passed to the script, which
     * takes memory, the evaluation fails with it instead.
     * Must be called with [jsMutex] held.
     */
    private fun rejectAsyncCall(session: EvaluationSession, promiseFuncs: AsyncPromiseFuncs, error: Throwable) {
        try {
            context.invokeJsFunction(promiseFuncs.reject, arrayOf(error), insideHostCall)
        } catch (_: Throwable) {
            jobsMutex.withLockSync {
                if (ASYNC_CALL_NOT_REJECTED !in session.unhandledRejections) {
                    session.unhandledRejections[ASYNC_CALL_NOT_REJECTED] = error
                }
            }
        }
    }

    /** Coordinates evaluation, root-level locking, and interrupt/cancellation translation. */
    private suspend inline fun evalAndAwait(
        crossinline block: () -> JsPromise
    ): Any? {
        ensureNotClosed()
        // The session of the evaluation whose host function is making this one, if there is one.
        // A session of this instance is gone on with. A session of another instance is not: this
        // evaluation is a root evaluation here, with a time limit, an interrupt and a clean-up of
        // its own. Taken for a part of the other instance's evaluation it had none of them:
        // cancelling its caller did not stop it, its async functions ran to their end, and its
        // unhandled rejections failed the other instance's evaluation.
        val caller = coroutineContext[EvaluationSession]
        if (caller != null && caller.owner === this) {
            return evalNested(caller, block)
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
                    return evalRoot(block, waitOver)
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
                    block()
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
    private suspend inline fun evalNested(
        session: EvaluationSession,
        crossinline block: () -> JsPromise,
    ): Any? {
        return try {
            evalInSession(session, isRoot = false, block)
        } catch (e: QuickJsException) {
            coroutineContext.ensureActive()
            if (isClosed) throw CancellationException("Already closed.")
            if (pollInterrupt()) {
                throw QuickJsInterruptedException(e.message)
            }
            throw e
        }
    }

    /**
     * Runs a root evaluation: one at a time, with its own time limit, interrupt and clean-up.
     * [ended] is called when it is over, before another root evaluation can begin.
     */
    private suspend inline fun evalRoot(
        crossinline block: () -> JsPromise,
        noinline ended: () -> Unit,
    ): Any? {
        return rootEvaluationMutex.withLock {
            evalException = null
            // A request made between evaluations may have fired in other JS calls.
            if (wasInterrupted()) {
                jsMutex.withLock { if (!isClosed) clearInterruptedRuntime() }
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
                evalInSession(session, isRoot = true, block)
            } catch (e: QuickJsException) {
                // Cancellation wins over the interrupt error
                coroutineContext.ensureActive()
                // close() interrupts too, report it like the other close paths
                if (isClosed) throw CancellationException("Already closed.")
                if (pollInterrupt()) {
                    throw QuickJsInterruptedException(e.message)
                }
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
                        if (!isClosed && wasInterrupted()) clearInterruptedRuntime()
                        resetInterruptState(0L)
                    }
                }
                ended()
                rootEvaluation.holder = null
            }
        }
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
            interruptState?.let { qjs_interrupt_request(it) }
        }
    }

    private fun resetInterruptState(timeoutMillis: Long) {
        interruptMutex.withLockSync {
            interruptState?.let { qjs_interrupt_reset(it, timeoutMillis) }
        }
    }

    private fun wasInterrupted(): Boolean = interruptMutex.withLockSync {
        interruptState?.let { qjs_interrupt_fired(it) != 0 } ?: false
    }

    internal fun pollInterrupt(): Boolean = interruptMutex.withLockSync {
        interruptState?.let { qjs_interrupt_poll(it) != 0 } ?: false
    }

    internal fun checkInterruptOrThrow(ctx: CPointer<JSContext>): Boolean {
        // Called only while jsMutex is held, which guarantees interruptState cannot be freed.
        val state = interruptState ?: return false
        return qjs_interrupt_check_or_throw(ctx, state) != 0
    }

    /**
     * Post-callback interrupt check: an interrupt raised while a host callback ran replaces
     * its result (or catchable error) with the uncatchable interrupt error.
     */
    internal fun checkInterruptResult(
        ctx: CPointer<JSContext>,
        result: CValue<QJSValue>,
    ): CValue<QJSValue> {
        if (!checkInterruptOrThrow(ctx)) return result
        qjs_free_value(ctx, result)
        return JsException()
    }

    private inline fun <T> withJsLockSync(block: () -> T): T {
        if (isInBindingCallback(this)) return block()
        return jsMutex.withLockSync(block)
    }

    /** Runs evaluation within [session], awaiting the result and cleaning up in `finally`. */
    private suspend inline fun evalInSession(
        session: EvaluationSession,
        isRoot: Boolean,
        crossinline block: () -> JsPromise,
    ): Any? {
        var resultPromise: JsPromise? = null
        var evaluation: EvaluationState? = null
        try {
            loadModules(session)
            jsMutex.withLock {
                ensureNotClosed()
                ensureNotEnded(session)
                val promise = withEvaluationSession(session) { block() }
                resultPromise = promise
                val state = EvaluationState(promiseId = promise.identity)
                evaluation = state
                jobsMutex.withLockSync {
                    if (isClosed) {
                        promise.free(context)
                        resultPromise = null
                        throw QuickJsException("Already closed.")
                    }
                    state.exception = session.unhandledRejections.remove(state.promiseId)
                    session.evaluations[state.promiseId] = state
                    activePromises.add(promise)
                }
            }
            val promise = resultPromise ?: qjsError("Evaluation result was not initialized.")
            val state = evaluation ?: qjsError("Evaluation state was not initialized.")
            awaitEvaluateResult(session, promise, state, isRoot)
            checkException(session, state, isRoot)
            jsMutex.withLock {
                ensureNotClosed()
                ensureNotEnded(session)
                updateStackTop(JS_GetRuntime(context), insideHostCall)
                return withEvaluationSession(session) { promise.result(context) }
            }
        } finally {
            // From here on no evaluation of a host function of this one starts or goes on. One
            // that started now could keep the engine for as long as its script runs, with the
            // clean-up below waiting for it, and it would run on with the flags of this
            // evaluation reset.
            if (isRoot) session.ended = true
            val promise = resultPromise
            val clearJobs = isRoot && pollInterrupt()
            if (promise != null || isRoot) {
                withContext(NonCancellable) {
                    val jobsToCancel = jobsMutex.withLockSync {
                        if (promise != null) {
                            evaluation?.let { session.evaluations.remove(it.promiseId) }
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
                    val funcsToRelease = jobsMutex.withLockSync {
                        if (unreleasedPromiseFuncs.isEmpty()) {
                            emptyList()
                        } else {
                            unreleasedPromiseFuncs.toList().also { unreleasedPromiseFuncs.clear() }
                        }
                    }
                    if (promise != null || clearJobs || funcsToRelease.isNotEmpty()) {
                        jsMutex.withLock {
                            // The promise is freed by whoever takes it out of activePromises:
                            // this evaluation, or close(), which frees all it finds there. So it
                            // is taken out only here, with the engine in hand. Taken out before,
                            // a close() that came in between found nothing to free, and this
                            // evaluation then found the engine closed and freed nothing either.
                            // A promise that is never freed keeps the whole runtime allocated.
                            val mine = promise != null &&
                                    jobsMutex.withLockSync { activePromises.remove(promise) }
                            if (mine) promise?.free(context)
                            if (!isClosed) {
                                qjs_free_value(context, qjs_get_exception(context))
                                for (funcs in funcsToRelease) {
                                    releasePromiseFuncs(funcs)
                                }
                                if (clearJobs) clearInterruptedRuntime()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Drops queued jobs and restores the stack size limited by the interrupt handler.
     * Must be called with [jsMutex] held on an open runtime.
     */
    private fun clearInterruptedRuntime() {
        qjs_promise_rejection_tracker_suspend(runtime)
        qjs_interrupt_clear_pending_jobs(runtime, maxStackSize)
        qjs_module_loader_resume(runtime, moduleLoaderState)
        qjs_promise_rejection_tracker_resume(runtime, promiseRejectionTrackerState)
    }

    /** Drives the event loop by draining pending microtasks and awaiting async jobs. */
    private suspend fun awaitEvaluateResult(
        session: EvaluationSession,
        resultPromise: JsPromise,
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
                        val execResult = executePendingJob(runtime, insideHostCall)
                        if (execResult is ExecuteJobResult.Failure) {
                            throw execResult.error
                        }
                        val executed = execResult == ExecuteJobResult.Success
                        executedAny = executedAny || executed
                        if (!executed || pollInterrupt()) break
                    }
                    resultPromise.isPending(context) to executedAny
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

    /** Returns whether the native bridge should install the custom module normalizer. */
    internal fun hasModuleNormalizer(): Boolean = moduleNormalizer != null

    /** Resolves an import specifier to its canonical module name for the native bridge. */
    internal fun normalizeModule(baseName: String, requestedName: String): String =
        requireNotNull(moduleNormalizer) {
            "A module normalizer is not configured."
        }.normalize(baseName, requestedName)

    /** Loads content from the runtime-scoped module loader. */
    internal fun loadModule(name: String, type: ModuleImportType): ModuleContent? {
        resolvingModuleNames?.add(name)
        return moduleLoader?.load(name, type)
    }

    /** Delivers source-compiled bytecode to the runtime-scoped module loader. */
    internal fun onModuleCompiled(name: String, bytecode: ByteArray) {
        moduleLoader?.onCompiled(name, bytecode)
    }

    /** Reports a failed module loading attempt to the runtime's loader. */
    internal fun onModuleLoadFailed(name: String, type: ModuleImportType) {
        moduleLoadFailureVersion++
        moduleLoader?.onLoadFailed(name, type)
    }

    /** Loads queued modules using the legacy addModule behavior. */
    private suspend fun loadModules(session: EvaluationSession) = jsMutex.withLock {
        ensureNotClosed()
        ensureNotEnded(session)
        withEvaluationSession(session) {
            while (modules.isNotEmpty()) {
                val module = modules.removeFirst()
                context.evaluate(module, insideHostCall).free(context)
            }
        }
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
        if (isClosed) {
            qjsError("Already closed.")
        }
    }

    private fun checkException(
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
        if (exception != null) throw exception
    }

    internal fun addManagedJsValues(vararg value: CValue<QJSValue>) {
        managedJsValues.addAll(value)
    }

    /** Runs [block], a host function that a script has called, and counts it while it runs. */
    private inline fun <T> countingHostCall(block: () -> T): T {
        hostCallDepth++
        try {
            return block()
        } finally {
            hostCallDepth--
        }
    }

    internal fun onCallBindingGetter(
        parentHandle: Long,
        name: String,
    ): Any? = withBindingCallback(this) {
        ensureNotClosed()
        val binding = objectBindings[parentHandle] ?: qjsError("Parent not found.")
        countingHostCall { binding.getter(name) }
    }

    internal fun onCallBindingSetter(
        parentHandle: Long,
        name: String,
        value: Any?
    ) = withBindingCallback(this) {
        ensureNotClosed()
        val binding = objectBindings[parentHandle] ?: qjsError("Parent not found.")
        countingHostCall { binding.setter(name, value) }
    }

    internal fun onCallBindingFunction(
        parentHandle: Long,
        name: String,
        args: Array<Any?>,
    ): Any? = withBindingCallback(this) {
        ensureNotClosed()
        countingHostCall {
            if (parentHandle == JsObjectHandle.globalThis.nativeHandle) {
                val binding = globalFunctions[name] ?: qjsError("Global function '$name' not found.")
                when (binding) {
                    is AsyncFunctionBinding<*> -> invokeAsyncFunction(args) { binding.invoke(it) }
                    is FunctionBinding<*> -> binding.invoke(args)
                    is ObjectBinding -> qjsError("Unexpected object binding, require a function binding.")
                }
            } else {
                val binding = objectBindings[parentHandle] ?: qjsError("Parent not found.")
                binding.invoke(name, args)
            }
        }
    }

    internal fun setUnhandledPromiseRejection(promiseId: Long, reason: Any?) {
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

    internal fun clearHandledPromiseRejection(promiseId: Long) {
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

    internal class AsyncPromiseFuncs(
        val resolve: CValue<QJSValue>,
        val reject: CValue<QJSValue>,
        val released: AtomicBoolean = AtomicBoolean(false),
    )

    private data class AsyncJob(
        val job: Job,
        val session: EvaluationSession,
    )

    private data class EvaluationState(
        val promiseId: Long,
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

        @Throws(QuickJsException::class)
        actual fun create(jobDispatcher: CoroutineDispatcher): QuickJs {
            return QuickJs(
                jobDispatcher = jobDispatcher,
                moduleLoader = null,
            )
        }

        @Throws(QuickJsException::class)
        actual fun create(
            jobDispatcher: CoroutineDispatcher,
            moduleLoader: ModuleLoader,
        ): QuickJs {
            return QuickJs(
                jobDispatcher = jobDispatcher,
                moduleLoader = moduleLoader,
            )
        }

        actual fun detectModule(code: String): Boolean = jsDetectModule(code)
    }
}
