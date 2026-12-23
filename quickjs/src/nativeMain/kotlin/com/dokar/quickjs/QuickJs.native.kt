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
import com.dokar.quickjs.bridge.updateStackTopIfNotInHostCall
import com.dokar.quickjs.converter.TypeConverter
import com.dokar.quickjs.converter.TypeConverters
import com.dokar.quickjs.converter.castValueOr
import com.dokar.quickjs.converter.typeOfInstance
import com.dokar.quickjs.internal.isInBindingCallback
import com.dokar.quickjs.internal.withBindingCallback
import com.dokar.quickjs.util.PlatformLock
import com.dokar.quickjs.util.jsDetectModule
import com.dokar.quickjs.util.withLock
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.toLong
import kotlinx.cinterop.toKStringFromUtf8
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
import quickjs.JSContext
import quickjs.JSRuntime
import quickjs.JS_FreeContext
import quickjs.JS_FreeRuntime
import quickjs.JS_GetRuntime
import quickjs.JS_NewContext
import quickjs.JS_NewRuntime
import quickjs.JS_RunGC
import quickjs.JS_SetMemoryLimit
import quickjs.JS_UpdateStackTop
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
import quickjs.qjs_set_max_stack_size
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

    private val jobsLock = PlatformLock()
    private val jsLock = PlatformLock()
    private val interruptLock = PlatformLock()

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
        jobsLock.withLock {
            if (evalException == null) {
                evalException = throwable
            }
        }
        signalRuntimeProgress()
    }
    private val coroutineScope = CoroutineScope(SupervisorJob() + jobDispatcher + exceptionHandler)

    private val objectBindings = mutableMapOf<Long, ObjectBinding>()
    private val globalFunctions = mutableMapOf<String, Binding>()
    private val nativeCloseHandlers = mutableListOf<(QuickJsNativeContext) -> Unit>()

    private val managedJsValues = mutableListOf<CValue<QJSValue>>()
    private val activePromiseFuncs = mutableSetOf<AsyncPromiseFuncs>()
    private val activePromises = mutableListOf<JsPromise>()

    private val modules = mutableListOf<ByteArray>()
    private var resolvingModuleNames: LinkedHashSet<String>? = null
    /** Suppresses parent notifications after a nested synchronous loader failure. */
    internal var moduleLoadFailureVersion = 0L
        private set

    private val asyncJobs = mutableListOf<AsyncJob>()
    private val unreleasedPromiseFuncs = mutableListOf<AsyncPromiseFuncs>()

    private val rootEvaluationMutex = Mutex()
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

    @Volatile
    actual var memoryLimit: Long = -1
        set(value) {
            jsLock.withLock {
                ensureNotClosed()
                field = value
                JS_SetMemoryLimit(runtime, value.toULong())
            }
        }

    @Volatile
    actual var maxStackSize: Long = DEFAULT_MAX_STACK_SIZE
        set(value) {
            jsLock.withLock {
                ensureNotClosed()
                field = value
                qjs_set_max_stack_size(runtime, interruptState, value.toULong(), reservedStackSize.toULong())
            }
        }

    @Volatile
    actual var reservedStackSize: Long = DEFAULT_RESERVED_STACK_SIZE
        set(value) {
            jsLock.withLock {
                ensureNotClosed()
                require(value >= 0L) { "reservedStackSize must be non-negative, got $value." }
                field = value
                qjs_set_max_stack_size(runtime, interruptState, maxStackSize.toULong(), value.toULong())
            }
        }

    actual val memoryUsage: MemoryUsage
        get() = jsLock.withLock {
            ensureNotClosed()
            runtime.ktMemoryUsage()
        }

    @Volatile
    actual var evaluationTimeoutMillis: Long = -1L

    actual fun interruptEvaluation() {
        interruptLock.withLock {
            ensureNotClosed()
            qjs_interrupt_request(interruptState)
        }
        signalRuntimeProgress()
    }

    @ExperimentalQuickJsApi
    actual fun <T> withNativeContext(block: (QuickJsNativeContext) -> T): T {
        return jsLock.withLock {
            ensureNotClosed()
            updateStackTopIfNotInHostCall(runtime, interruptState, insideHostCall)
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
        jsLock.withLock {
            ensureNotClosed()
            nativeCloseHandlers += cleanup
        }
    }

    init {
        interruptState = qjs_interrupt_install(runtime)
        qjs_set_max_stack_size(runtime, interruptState, maxStackSize.toULong(), reservedStackSize.toULong())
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
        return jsLock.withLock {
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
        jsLock.withLock {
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
        jsLock.withLock {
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
        jsLock.withLock {
            ensureNotClosed()
            modules.add(context.compile(code = code, filename = name, asModule = true, interruptState, insideHostCall))
        }
    }

    actual fun addModule(bytecode: ByteArray) {
        jsLock.withLock {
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
        return jsLock.withLock {
            ensureNotClosed()
            return context.compile(code = code, filename = filename, asModule = asModule, interruptState, insideHostCall)
        }
    }

    @Throws(QuickJsException::class)
    actual fun resolveModuleGraph(entryBytecode: ByteArray): Set<String> = jsLock.withLock {
        ensureNotClosed()
        val graphContext = JS_NewContext(runtime)
            ?: qjsError("Failed to create module graph context.")
        val names = linkedSetOf<String>()
        resolvingModuleNames = names
        try {
            names += graphContext.resolveModuleGraph(entryBytecode, interruptState, insideHostCall)
            names
        } finally {
            resolvingModuleNames = null
            JS_FreeContext(graphContext)
        }
    }

    @Throws(QuickJsException::class, CancellationException::class)
    actual suspend inline fun <reified T> evaluate(bytecode: ByteArray): T {
        return typeConverters.castOrConvert(evalInternal(bytecode = bytecode), typeOf<T>())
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
        context.evaluate(bytecode = bytecode, interruptState = interruptState, insideHostCall = insideHostCall)
    }

    @PublishedApi
    @Throws(QuickJsException::class, CancellationException::class)
    internal suspend fun evalInternal(
        code: String,
        filename: String,
        asModule: Boolean
    ): Any? = evalAndAwait {
        context.evaluate(
            code = code,
            filename = filename,
            asModule = asModule,
            interruptState = interruptState,
            insideHostCall = insideHostCall,
        )
    }

    actual fun gc() {
        jsLock.withLock {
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
        signalRuntimeProgress()
        val jobsToCancel = jobsLock.withLock {
            evalException = null
            val jobs = asyncJobs.map { it.job }
            asyncJobs.clear()
            unreleasedPromiseFuncs.clear()
            jobs
        }
        // Not under the lock: a job that ends at once runs its completion handler here, and that
        // handler takes the lock
        jobsToCancel.forEach { it.cancel() }
        coroutineScope.cancel()
        var nativeCleanupError: Throwable? = null
        jsLock.withLock {
            JS_UpdateStackTop(runtime)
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
            activePromises.forEach { it.free(context) }
            activePromises.clear()
            activePromiseFuncs.forEach { funcs ->
                if (funcs.released.compareAndSet(expectedValue = false, newValue = true)) {
                    qjs_free_value(context, funcs.resolve)
                    qjs_free_value(context, funcs.reject)
                }
            }
            activePromiseFuncs.clear()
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
            modules.clear()
            JS_FreeContext(context)
            moduleLoaderState?.let {
                qjs_module_loader_free(runtime, it)
                moduleLoaderState = null
            }
            promiseRejectionTrackerState?.let {
                qjs_promise_rejection_tracker_free(runtime, it)
                promiseRejectionTrackerState = null
            }
            interruptLock.withLock {
                interruptState?.let { qjs_interrupt_free(runtime, it) }
                interruptState = null
            }
            JS_FreeRuntime(runtime)
        }
        ref.dispose()
        nativeCleanupError?.let { throw it }
    }

    internal fun registerAsyncPromiseFuncs(
        resolve: CValue<QJSValue>,
        reject: CValue<QJSValue>,
    ): AsyncPromiseFuncs {
        val funcs = AsyncPromiseFuncs(resolve = resolve, reject = reject)
        activePromiseFuncs += funcs
        return funcs
    }

    internal fun releasePromiseFuncs(funcs: AsyncPromiseFuncs) {
        if (funcs.released.compareAndSet(expectedValue = false, newValue = true)) {
            qjs_free_value(context, funcs.resolve)
            qjs_free_value(context, funcs.reject)
            activePromiseFuncs.remove(funcs)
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
                jsLock.withLock {
                    if (isClosed) return@withLock
                    if (isActive && !session.ended && !pollInterruptLocked()) {
                        withEvaluationSession(session) {
                            context.invokeJsFunction(promiseFuncs.resolve, arrayOf(result), interruptState, insideHostCall)
                        }
                    }
                    releasePromiseFuncs(promiseFuncs)
                }
            } catch (e: Throwable) {
                val asyncJob = coroutineContext.job
                withContext(NonCancellable) {
                    jsLock.withLock {
                        if (isClosed || promiseFuncs.released.load()) return@withLock
                        try {
                            if (asyncJob.isActive && !session.ended && !pollInterruptLocked()) {
                                withEvaluationSession(session) {
                                    context.invokeJsFunction(promiseFuncs.reject, arrayOf(e), interruptState, insideHostCall)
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
        job.invokeOnCompletion {
            jobsLock.withLock {
                asyncJobs.removeAll { it.job == job }
                if (!isClosed && !promiseFuncs.released.load()) {
                    unreleasedPromiseFuncs += promiseFuncs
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
            if (!isClosed) releasePromiseFuncs(promiseFuncs)
            job.cancel()
            return
        }
        try {
            job.start()
        } catch (e: Throwable) {
            releasePromiseFuncs(promiseFuncs)
            jobsLock.withLock {
                asyncJobs.removeAll { it.job == job }
                if (evalException === e) evalException = null
            }
            job.cancel()
            throw e
        }
    }

    /** Coordinates evaluation, root-level locking, and interrupt/cancellation translation. */
    private suspend fun evalAndAwait(
        block: () -> JsPromise,
    ): Any? {
        ensureNotClosed()
        val inheritedSession = findEvaluationSession(coroutineContext)
        if (inheritedSession != null) {
            return evalInSession(inheritedSession, isRoot = false, block = block)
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
                    clearInterruptedRuntime()
                }
                resetInterruptLocked(evaluationTimeoutMillis)
            }
            val session = EvaluationSession(owner = this, parent = coroutineContext[EvaluationSession])
            // Cancellation alone can't stop busy JavaScript, so hook it up
            // to a native interrupt.
            val interruptOnCancel = Job(coroutineContext.job)
            interruptOnCancel.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    requestInterruptIfOpen()
                    // An async function may be running a busy script of another instance
                    cancelAsyncJobsOf(session)
                }
            }
            evalInSession(session, isRoot = true, block = block, interruptOnCancel = interruptOnCancel)
        }
    }

    private fun cancelAsyncJobsOf(session: EvaluationSession) {
        // Also the ones listed and not started yet
        val jobs = jobsLock.withLock {
            asyncJobs.filter { it.session === session && !it.job.isCompleted }.map { it.job }
        }
        // Newest first: an older job's clean-up may wait for the lock the newest one holds
        jobs.asReversed().forEach { it.cancel() }
    }

    private fun requestInterruptIfOpen() {
        interruptLock.withLock {
            interruptState?.let { qjs_interrupt_request(it) }
        }
    }

    private fun pollInterrupt(): Boolean = interruptLock.withLock {
        interruptState?.let { qjs_interrupt_poll(it) != 0 } ?: false
    }

    // Must be called with jsLock held; also acquires interruptLock so a concurrent pollInterrupt()
    // outside jsLock cannot re-latch fired after the reset.
    private fun resetInterruptLocked(timeoutMillis: Long) {
        interruptLock.withLock {
            interruptState?.let { qjs_interrupt_reset(it, timeoutMillis) }
        }
    }

    private fun wasInterruptedLocked(): Boolean =
        interruptState?.let { qjs_interrupt_fired(it) != 0 } ?: false

    internal fun pollInterruptLocked(): Boolean =
        interruptState?.let { qjs_interrupt_poll(it) != 0 } ?: false

    internal fun checkInterruptOrThrow(ctx: CPointer<JSContext>): Boolean {
        // Called only while jsLock is held, which guarantees interruptState cannot be freed.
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

    private val insideHostCall: Boolean get() = isInBindingCallback(this)

    /** Runs evaluation within [session], awaiting the result and cleaning up in `finally`. */
    private suspend fun evalInSession(
        session: EvaluationSession,
        isRoot: Boolean,
        block: () -> JsPromise,
        interruptOnCancel: CompletableJob? = null,
    ): Any? {
        var resultPromise: JsPromise? = null
        var evaluation: EvaluationState? = null
        try {
            loadModules(session)
            jsLock.withLock {
                coroutineContext.ensureActive()
                ensureNotClosed()
                ensureNotEnded(session)
                val promise = withEvaluationSession(session) { block() }
                resultPromise = promise
                activePromises.add(promise)
                val state = EvaluationState(promiseId = promise.identity)
                evaluation = state
                jobsLock.withLock {
                    if (isClosed) throw CancellationException("Already closed.")
                    state.exception = session.unhandledRejections.remove(state.promiseId)
                    session.evaluations[state.promiseId] = state
                }
            }
            val promise = resultPromise ?: qjsError("Evaluation result was not initialized.")
            val state = evaluation ?: qjsError("Evaluation state was not initialized.")
            awaitEvaluateResult(session, promise, state, isRoot)
            checkException(session, state, isRoot)
            jsLock.withLock {
                coroutineContext.ensureActive()
                ensureNotClosed()
                ensureNotEnded(session)
                updateStackTopIfNotInHostCall(JS_GetRuntime(context), interruptState, insideHostCall)
                return withEvaluationSession(session) { promise.result(context) }
            }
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
            val promise = resultPromise
            if (promise != null || isRoot) {
                withContext(NonCancellable) {
                    val jobsToCancel = jobsLock.withLock {
                        if (isRoot) {
                            // From here on no evaluation or async job in this session starts or goes on
                            session.ended = true
                        }
                        if (promise != null) {
                            evaluation?.let { session.evaluations.remove(it.promiseId) }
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
                    val funcsToRelease = jobsLock.withLock {
                        if (unreleasedPromiseFuncs.isEmpty()) {
                            emptyList()
                        } else {
                            unreleasedPromiseFuncs.toList().also { unreleasedPromiseFuncs.clear() }
                        }
                    }
                    if (promise != null || isRoot || funcsToRelease.isNotEmpty()) {
                        jsLock.withLock {
                            // Complete only with the engine in hand so cancellation keeps interrupting
                            // a script that a host function may still be running.
                            interruptOnCancel?.complete()
                            if (!isClosed) {
                                if (promise != null && activePromises.remove(promise)) {
                                    promise.free(context)
                                }
                                qjs_free_value(context, qjs_get_exception(context))
                                for (funcs in funcsToRelease) {
                                    releasePromiseFuncs(funcs)
                                }
                                if (isRoot && pollInterruptLocked()) {
                                    clearInterruptedRuntime()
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

    /**
     * Drops queued jobs and restores the stack size limited by the interrupt handler.
     * Must be called with [jsLock] held on an open runtime.
     */
    private fun clearInterruptedRuntime() {
        qjs_promise_rejection_tracker_suspend(runtime)
        qjs_interrupt_clear_pending_jobs(runtime, interruptState)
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
            val (resultPending, executedJobs) = jsLock.withLock {
                coroutineContext.ensureActive()
                if (isClosed) throw CancellationException("Already closed.")
                ensureNotEnded(session)
                withEvaluationSession(session) {
                    var executedAny = false
                    // Not stopped by an unhandled rejection: one can be handled by a job still queued.
                    while (!pollInterruptLocked() && evaluation.exception == null) {
                        val execResult = executePendingJob(runtime, interruptState, insideHostCall)
                        if (execResult is ExecuteJobResult.Failure) {
                            throw execResult.error
                        }
                        val executed = execResult == ExecuteJobResult.Success
                        executedAny = executedAny || executed
                        if (!executed || pollInterruptLocked()) break
                    }
                    resultPromise.isPending(context) to executedAny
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

    /** Returns whether the native bridge should install the custom module normalizer. */
    internal fun hasModuleNormalizer(): Boolean = moduleNormalizer != null

    /** Resolves an import specifier to its canonical module name for the native bridge. */
    internal fun normalizeModule(baseName: String, requestedName: String): String =
        withBindingCallback(this) {
            requireNotNull(moduleNormalizer) {
                "A module normalizer is not configured."
            }.normalize(baseName, requestedName)
        }

    /** Loads content from the runtime-scoped module loader. */
    internal fun loadModule(name: String, type: ModuleImportType): ModuleContent? =
        withBindingCallback(this) {
            resolvingModuleNames?.add(name)
            moduleLoader?.load(name, type)
        }

    /** Delivers source-compiled bytecode to the runtime-scoped module loader. */
    internal fun onModuleCompiled(name: String, bytecode: ByteArray) {
        withBindingCallback(this) {
            moduleLoader?.onCompiled(name, bytecode)
        }
    }

    /** Reports a failed module loading attempt to the runtime's loader. */
    internal fun onModuleLoadFailed(name: String, type: ModuleImportType) {
        withBindingCallback(this) {
            moduleLoadFailureVersion++
            moduleLoader?.onLoadFailed(name, type)
        }
    }

    /** Loads queued modules using the legacy addModule behavior. */
    private suspend fun loadModules(session: EvaluationSession) = jsLock.withLock {
        coroutineContext.ensureActive()
        ensureNotClosed()
        ensureNotEnded(session)
        withEvaluationSession(session) {
            while (modules.isNotEmpty()) {
                val module = modules.removeFirst()
                context.evaluate(module, interruptState = interruptState, insideHostCall = insideHostCall).free(context)
            }
        }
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
        if (exception != null) throw exception
    }

    internal fun addManagedJsValues(vararg value: CValue<QJSValue>) {
        managedJsValues.addAll(value)
    }

    internal fun onCallBindingGetter(
        parentHandle: Long,
        name: String,
    ): Any? = withBindingCallback(this) {
        ensureNotClosed()
        val binding = objectBindings[parentHandle] ?: qjsError("Parent not found.")
        binding.getter(name)
    }

    internal fun onCallBindingSetter(
        parentHandle: Long,
        name: String,
        value: Any?
    ) = withBindingCallback(this) {
        ensureNotClosed()
        val binding = objectBindings[parentHandle] ?: qjsError("Parent not found.")
        binding.setter(name, value)
    }

    internal fun onCallBindingFunction(
        parentHandle: Long,
        name: String,
        args: Array<Any?>,
    ): Any? = withBindingCallback(this) {
        ensureNotClosed()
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

    internal fun setUnhandledPromiseRejection(promiseId: Long, reason: Any?) {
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

    internal fun clearHandledPromiseRejection(promiseId: Long) {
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
