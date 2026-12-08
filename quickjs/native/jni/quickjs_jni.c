#include <string.h>
#include "jni.h"
#include "quickjs.h"
#include "quickjs_jni.h"
#include "jni_globals.h"
#include "jni_globals_generated.h"
#include "binding_bridge.h"
#include "exception_util.h"
#include "log_util.h"
#include "js_value_to_jobject.h"
#include "jobject_to_js_value.h"
#include "js_value_util.h"
#include "quickjs_version.h"
#include "quickjs_interrupt.h"
#include "promise_rejection_handler.h"
#include "module_loader.h"
#include "jni_string_util.h"

/**
 * Tell the engine where the stack is now: that is the place it counts the stack limit from.
 *
 * Not while a host function is running. Its call came from a script that is still on the stack,
 * and counting from here anew would give that script the whole limit again: a recursion that
 * calls such a host function at every level would never reach its limit, and would end the
 * process when the stack of the thread runs out instead.
 */
static void update_stack_top(JSRuntime *runtime) {
    Globals *globals = JS_GetRuntimeOpaque(runtime);
    if (globals == NULL || globals->host_call_depth == 0) {
        JS_UpdateStackTop(runtime);
    }
}

JSRuntime *runtime_from_ptr(JNIEnv *env, jlong ptr) {
    if (ptr == 0) {
        jni_throw_qjs_exception(env, "JS runtime is destroyed.");
        return NULL;
    }
    return (JSRuntime *) ptr;
}

JSContext *context_from_ptr(JNIEnv *env, jlong ptr) {
    if (ptr == 0) {
        jni_throw_qjs_exception(env, "JS context is destroyed.");
        return NULL;
    }
    return (JSContext *) ptr;
}

Globals *globals_from_ptr(JNIEnv *env, jlong ptr) {
    if (ptr == 0) {
        jni_throw_qjs_exception(env, "Globals is destroyed.");
        return NULL;
    }
    return (Globals *) ptr;
}

/**
 * Releases resources owned by an initGlobals call that cannot return a usable handle.
 *
 * Java exceptions must be cleared before entering this function and restored by
 * the caller after cleanup.
 */
static void release_failed_globals_init(JNIEnv *env,
                                        JSRuntime *runtime,
                                        Globals *globals) {
    if (runtime != NULL) {
        JS_SetHostPromiseRejectionTracker(runtime, NULL, NULL);
    }

    cvector_vector_type(jobject) global_object_refs = globals->global_object_refs;
    if (global_object_refs != NULL) {
        size_t size = cvector_size(global_object_refs);
        for (uint32_t i = 0; i < size; i++) {
            if (global_object_refs[i] != NULL) {
                (*env)->DeleteGlobalRef(env, global_object_refs[i]);
            }
        }
        cvector_free(global_object_refs);
    }

    pthread_mutex_destroy(&globals->js_mutex);
    free(globals);
}

/**
 * Initialize global resources.
 */
JNIEXPORT jlong JNICALL Java_com_dokar_quickjs_QuickJs_initGlobals(JNIEnv *env,
                                                                   jobject this,
                                                                   jlong runtime_ptr,
                                                                   jlong interrupt_state_ptr,
                                                                   jobjectArray classes,
                                                                   jboolean enable_module_loader) {
    // Suppress lint: We will free it in releaseGlobals()
#pragma clang diagnostic push
#pragma ide diagnostic ignored "MemoryLeak"
    Globals *globals = calloc(1, sizeof(Globals));
#pragma clang diagnostic pop
    if (globals == NULL) {
        jni_throw_qjs_exception(env, "Cannot allocate global resources.");
        return 0;
    }

    globals->interrupt_state = (void *) (intptr_t) interrupt_state_ptr;

    pthread_mutexattr_t mutex_attributes;
    pthread_mutexattr_init(&mutex_attributes);
    pthread_mutexattr_settype(&mutex_attributes, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(&globals->js_mutex, &mutex_attributes);
    pthread_mutexattr_destroy(&mutex_attributes);

    cache_java_vm(env);

    if (!has_cls_unit()) {
        jclass cls_unit = (*env)->GetObjectArrayElement(env, classes, 0);
        if (!(*env)->ExceptionCheck(env)) {
            set_cls_unit(env, cls_unit);
        }
        if (cls_unit != NULL) {
            (*env)->DeleteLocalRef(env, cls_unit);
        }
    }
    if (!(*env)->ExceptionCheck(env) && !has_cls_ubyte_array()) {
        jclass cls_ubyte_array = (*env)->GetObjectArrayElement(env, classes, 1);
        if (!(*env)->ExceptionCheck(env)) {
            set_cls_ubyte_array(env, cls_ubyte_array);
        }
        if (cls_ubyte_array != NULL) {
            (*env)->DeleteLocalRef(env, cls_ubyte_array);
        }
    }

    jthrowable class_exception = try_catch_java_exceptions(env);
    if (class_exception != NULL) {
        release_failed_globals_init(env, NULL, globals);
        (*env)->Throw(env, class_exception);
        (*env)->DeleteLocalRef(env, class_exception);
        return 0;
    }
    if (!has_cls_unit() || !has_cls_ubyte_array()) {
        release_failed_globals_init(env, NULL, globals);
        jni_throw_qjs_exception(env, "Cannot cache required JNI classes.");
        return 0;
    }

    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    if (runtime == NULL) {
        jthrowable exception = try_catch_java_exceptions(env);
        if (exception == NULL) {
            exception = new_qjs_exception(env, "JS runtime is destroyed.");
        }
        release_failed_globals_init(env, NULL, globals);
        if (exception != NULL) {
            (*env)->Throw(env, exception);
            (*env)->DeleteLocalRef(env, exception);
        }
        return 0;
    }

    jobject global_host_ref = (*env)->NewGlobalRef(env, this);
    if (global_host_ref == NULL) {
        jthrowable exception = try_catch_java_exceptions(env);
        if (exception == NULL) {
            exception = new_qjs_exception(
                    env,
                    "Cannot allocate module loader host reference.");
        }
        release_failed_globals_init(env, runtime, globals);
        if (exception != NULL) {
            (*env)->Throw(env, exception);
            (*env)->DeleteLocalRef(env, exception);
        }
        return 0;
    }
    cvector_push_back(globals->global_object_refs, global_host_ref);

    // Handle unhandled promise rejections
    JS_SetHostPromiseRejectionTracker(runtime, promise_rejection_handler, globals);
    if (enable_module_loader == JNI_TRUE) {
        if (!install_module_loader(env, runtime, globals, global_host_ref)) {
            jthrowable exception = try_catch_java_exceptions(env);
            if (exception == NULL) {
                exception = new_qjs_exception(env, "Cannot install module loader.");
            }
            release_failed_globals_init(env, runtime, globals);
            if (exception != NULL) {
                (*env)->Throw(env, exception);
                (*env)->DeleteLocalRef(env, exception);
            }
            return 0;
        }
    } else {
        restore_module_loader(runtime, globals);
    }

    // From here on update_stack_top() finds the globals of this runtime
    JS_SetRuntimeOpaque(runtime, globals);

    return (jlong) globals;
}

/**
 * Create a new QuickJS JavaScript runtime.
 *
 * @return Runtime pointer.
 */
JNIEXPORT jlong JNICALL Java_com_dokar_quickjs_QuickJs_newRuntime(JNIEnv *env, jobject this) {
    JSRuntime *runtime = JS_NewRuntime();
    return (jlong) runtime;
}

/**
 * Create a new QuickJS JavaScript Context from the given runtime pointer.
 *
 * @param runtime_ptr The runtime pointer.
 * @return Context pointer.
 */
JNIEXPORT jlong JNICALL
Java_com_dokar_quickjs_QuickJs_newContext(JNIEnv *env, jobject this, jlong runtime_ptr) {
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    if (runtime == NULL) {
        return 0;
    }
    JSContext *context = JS_NewContext(runtime);
    return (jlong) context;
}

/**
 * Release globals.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_releaseGlobals(JNIEnv *env, jobject this, jlong context_ptr,
                                              jlong globals_ptr) {
    if (globals_ptr == 0) {
        return;
    }
    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        jni_throw_qjs_exception(env, "Context is already destroyed.");
        return;
    }

    Globals *globals = globals_from_ptr(env, globals_ptr);

    cvector_vector_type(JSValue)created_js_functions = globals->created_js_functions;
    if (created_js_functions != NULL) {
        size_t size = cvector_size(created_js_functions);
        for (uint32_t i = 0; i < size; i++) {
            JSValue item = created_js_functions[i];
            if (!JS_IsUndefined(item)) {
                JS_FreeValue(context, item);
            }
        }
        cvector_free(created_js_functions);
    }

    // Check and free js values that are used by bindings
    cvector_vector_type(JSValue)managed_js_values = globals->managed_js_values;
    if (managed_js_values != NULL) {
        size_t size = cvector_size(managed_js_values);
        for (uint32_t i = 0; i < size; i++) {
            JSValue value = managed_js_values[i];
            JS_FreeValue(context, value);
        }
        cvector_free(managed_js_values);
    }

    cvector_vector_type(JSValue)defined_js_objects = globals->defined_js_objects;
    if (defined_js_objects != NULL) {
        size_t size = cvector_size(defined_js_objects);
        for (uint32_t i = 0; i < size; i++) {
            JS_FreeValue(context, defined_js_objects[i]);
        }
        cvector_free(defined_js_objects);
    }

    // Check and free global jni object refs
    cvector_vector_type(jobject)global_object_refs = globals->global_object_refs;
    if (global_object_refs != NULL) {
        size_t size = cvector_size(global_object_refs);
        for (uint32_t i = 0; i < size; i++) {
            (*env)->DeleteGlobalRef(env, global_object_refs[i]);
        }
        cvector_free(global_object_refs);
    }

    // Free result promises even if their evaluations were cancelled.
    cvector_vector_type(JSValue)evaluate_result_promises = globals->evaluate_result_promises;
    if (evaluate_result_promises != NULL) {
        size_t size = cvector_size(evaluate_result_promises);
        for (uint32_t i = 0; i < size; i++) {
            JS_FreeValue(context, evaluate_result_promises[i]);
        }
        cvector_free(evaluate_result_promises);
    }
    cvector_free(globals->evaluate_result_active);

    // Destroy js mutex
    pthread_mutex_destroy(&globals->js_mutex);

    // The runtime outlives its globals for a moment
    JS_SetRuntimeOpaque(JS_GetRuntime(context), NULL);

    // Free the globals struct
    free(globals);
}

/**
 * Release JavaScript context.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_releaseContext(JNIEnv *env, jobject this, jlong context_ptr) {
    if (context_ptr == 0) {
        return;
    }
    JSContext *context = context_from_ptr(env, context_ptr);
    JS_FreeContext(context);
}

/**
 * Release JavaScript runtime.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_releaseRuntime(JNIEnv *env, jobject this, jlong runtime_ptr) {
    if (runtime_ptr == 0) {
        return;
    }
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    JS_FreeRuntime(runtime);
}

/**
 * Define an object to the 'parent'.
 */
JNIEXPORT jlong JNICALL
Java_com_dokar_quickjs_QuickJs_defineObject(JNIEnv *env, jobject this,
                                            jlong globals_ptr,
                                            jlong context_ptr,
                                            jlong parent,
                                            jstring name,
                                            jobjectArray properties,
                                            jobjectArray function_names) {
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (globals == NULL) {
        return -1;
    }
    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        return -1;
    }
    int64_t parent_index = parent;
    uint32_t defined_size = cvector_size(globals->defined_js_objects);
    if (parent_index >= defined_size) {
        jni_throw_qjs_exception(env, "Parent handle out of the bounds.");
        return -1;
    }
    JSValue *parent_val = parent_index < 0 ? NULL : &globals->defined_js_objects[parent_index];
    // The global js value index
    int64_t handle = defined_size;
    JSValue result = define_js_object(env,
                                      context,
                                      globals,
                                      this,
                                      parent_val,
                                      handle,
                                      name,
                                      properties,
                                      function_names);
    if (JS_IsException(result)) {
        check_js_context_exception(env, context);
        return -1;
    }
    // Insert at the target index
    cvector_push_back(globals->defined_js_objects, result);
    // Return the handle
    return handle;
}

/**
 * Define an object to the 'parent'.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_defineFunction(JNIEnv *env, jobject this,
                                              jlong globals_ptr,
                                              jlong context_ptr,
                                              jstring name,
                                              jboolean is_async) {
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (globals == NULL) {
        return;
    }
    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        return;
    }
    define_js_function(env, context, globals, this, name, is_async);
}

/**
 * Run QuickJS GC.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_gc(JNIEnv *env, jobject this, jlong runtime_ptr, jlong globals_ptr) {
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);
    pthread_mutex_lock(&globals->js_mutex);
    update_stack_top(runtime);
    JS_RunGC(runtime);
    pthread_mutex_unlock(&globals->js_mutex);
}

/**
 * Get QuickJS version.
 */
JNIEXPORT jstring JNICALL
Java_com_dokar_quickjs_QuickJs_nativeGetVersion(JNIEnv *env, jobject this) {
    return (*env)->NewStringUTF(env, quickjs_version());
}

/**
 * Set memory limit for the runtime.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_setMemoryLimit(JNIEnv *env, jobject this, jlong runtime_ptr,
                                              jlong globals_ptr,
                                              jlong byte_count) {
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);

    pthread_mutex_lock(&globals->js_mutex);

    update_stack_top(runtime);
    JS_SetMemoryLimit(runtime, byte_count);

    pthread_mutex_unlock(&globals->js_mutex);
}

/**
 * Set max stack size for the runtime.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_setMaxStackSize(JNIEnv *env, jobject this, jlong runtime_ptr,
                                               jlong globals_ptr,
                                               jlong byte_count) {
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);

    pthread_mutex_lock(&globals->js_mutex);

    update_stack_top(runtime);
    JS_SetMaxStackSize(runtime, byte_count);

    pthread_mutex_unlock(&globals->js_mutex);
}

/**
 * Register the interrupt handler, returns the state handle.
 */
JNIEXPORT jlong JNICALL
Java_com_dokar_quickjs_QuickJs_installInterrupt(JNIEnv *env, jobject this, jlong runtime_ptr) {
    if (runtime_ptr == 0) {
        return 0;
    }
    return (jlong) qjs_interrupt_install((JSRuntime *) runtime_ptr);
}

/**
 * Unregister the interrupt handler and free the state.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_freeInterrupt(JNIEnv *env, jobject this, jlong runtime_ptr,
                                             jlong state_ptr) {
    if (runtime_ptr == 0 || state_ptr == 0) {
        return;
    }
    qjs_interrupt_free((JSRuntime *) runtime_ptr, (void *) state_ptr);
}

/**
 * Request the running evaluation to be interrupted. No mutex and no throwing
 * here: called from cancellation handlers while an eval blocks the js thread.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_requestInterrupt(JNIEnv *env, jobject this, jlong state_ptr) {
    qjs_interrupt_request((void *) state_ptr);
}

JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_updateStackTop(JNIEnv *env, jobject this, jlong runtime_ptr) {
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    if (runtime == NULL) {
        return;
    }
    update_stack_top(runtime);
}

/**
 * Reset the interrupt flags and deadline (now + timeout_millis, <= 0 for none).
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_resetInterrupt(JNIEnv *env, jobject this, jlong state_ptr,
                                              jlong timeout_millis) {
    qjs_interrupt_reset((void *) state_ptr, timeout_millis);
}

/**
 * Whether the interrupt handler aborted an evaluation since the last reset.
 */
JNIEXPORT jboolean JNICALL
Java_com_dokar_quickjs_QuickJs_wasInterrupted(JNIEnv *env, jobject this, jlong state_ptr) {
    return qjs_interrupt_fired((void *) state_ptr) ? JNI_TRUE : JNI_FALSE;
}

/**
 * Poll whether the current evaluation should be interrupted, latching the
 * fired flag when a request or deadline is due.
 */
JNIEXPORT jboolean JNICALL
Java_com_dokar_quickjs_QuickJs_pollInterrupt(JNIEnv *env, jobject this, jlong state_ptr) {
    return qjs_interrupt_poll((void *) state_ptr) ? JNI_TRUE : JNI_FALSE;
}

/**
 * Drain queued jobs left behind by an interrupted evaluation without executing
 * their JavaScript callbacks.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_clearPendingJobs(JNIEnv *env,
                                                jobject this,
                                                jlong runtime_ptr,
                                                jlong globals_ptr,
                                                jlong max_stack_size) {
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (runtime == NULL || globals == NULL) {
        return;
    }
    pthread_mutex_lock(&globals->js_mutex);
    JS_SetHostPromiseRejectionTracker(runtime, NULL, NULL);
    qjs_interrupt_clear_pending_jobs(runtime, max_stack_size);
    restore_module_loader(runtime, globals);
    if (globals->global_object_refs != NULL && cvector_size(globals->global_object_refs) > 0) {
        JS_SetHostPromiseRejectionTracker(runtime, promise_rejection_handler, globals);
    }
    pthread_mutex_unlock(&globals->js_mutex);
}

/**
 * Get the runtime memory usage.
 */
JNIEXPORT jobject JNICALL
Java_com_dokar_quickjs_QuickJs_getMemoryUsage(JNIEnv *env, jobject this,
                                              jlong runtime_ptr,
                                              jlong globals_ptr) {
    JSMemoryUsage memory_usage;
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);

    pthread_mutex_lock(&globals->js_mutex);

    update_stack_top(runtime);
    JS_ComputeMemoryUsage(runtime, &memory_usage);
    jclass cls = cls_memory_usage(env);
    jobject usage = (*env)->NewObject(env, cls, method_memory_usage_init(env),
                                      memory_usage.malloc_limit,
                                      memory_usage.malloc_count,
                                      memory_usage.malloc_size,
                                      memory_usage.memory_used_count,
                                      memory_usage.memory_used_size,
                                      memory_usage.atom_count, memory_usage.atom_size,
                                      memory_usage.str_count, memory_usage.str_size,
                                      memory_usage.obj_count, memory_usage.obj_size,
                                      memory_usage.prop_count, memory_usage.prop_size,
                                      memory_usage.shape_count, memory_usage.shape_size,
                                      memory_usage.js_func_count, memory_usage.js_func_size,
                                      memory_usage.js_func_code_size,
                                      memory_usage.js_func_pc2line_count,
                                      memory_usage.js_func_pc2line_size,
                                      memory_usage.c_func_count, memory_usage.array_count,
                                      memory_usage.fast_array_count,
                                      memory_usage.fast_array_elements,
                                      memory_usage.binary_object_count,
                                      memory_usage.binary_object_size);

    pthread_mutex_unlock(&globals->js_mutex);

    return usage;
}

jobject handle_eval_result(JNIEnv *env,
                           JSContext *context,
                           Globals *globals,
                           JSValue value,
                           int async) {
    if (check_js_context_exception(env, context)) {
        JS_FreeValue(context, value);
        return NULL;
    }

    if (JS_IsException(value)) {
        // TODO: Handle this case
        return NULL;
    }

    int tag = JS_VALUE_GET_NORM_TAG(value);
    int is_compiled_value = tag == JS_TAG_FUNCTION_BYTECODE || tag == JS_TAG_MODULE;
    if (async && !is_compiled_value) {
        jni_throw_qjs_exception(env, "Unexpected evaluation result.");
        JS_FreeValue(context, value);
        return NULL;
    }

    jobject result = js_value_to_jobject(env, context, value);
    JS_FreeValue(context, value);
    return result;
}

/**
 * Validate and store an evaluation result promise, returning its stable index.
 */
jlong store_evaluate_result(JNIEnv *env,
                            JSContext *context,
                            Globals *globals,
                            JSValue value) {
    pthread_mutex_lock(&globals->js_mutex);
    update_stack_top(JS_GetRuntime(context));
    if (check_js_context_exception(env, context)) {
        JS_FreeValue(context, value);
        pthread_mutex_unlock(&globals->js_mutex);
        return -1;
    }
    if (JS_IsException(value)) {
        JS_FreeValue(context, value);
        pthread_mutex_unlock(&globals->js_mutex);
        return -1;
    }
    if (!js_is_promise(context, value)) {
        if (!check_js_context_exception(env, context)) {
            jni_throw_qjs_exception(env, "Require the async eval flag.");
        }
        JS_FreeValue(context, value);
        pthread_mutex_unlock(&globals->js_mutex);
        return -1;
    }

    size_t size = cvector_size(globals->evaluate_result_promises);
    jlong handle = -1;
    for (uint32_t i = 0; i < size; i++) {
        if (!globals->evaluate_result_active[i]) {
            handle = (jlong) i;
            globals->evaluate_result_promises[i] = value;
            globals->evaluate_result_active[i] = 1;
            break;
        }
    }
    if (handle < 0) {
        handle = (jlong) size;
        cvector_push_back(globals->evaluate_result_promises, value);
        cvector_push_back(globals->evaluate_result_active, 1);
    }
    pthread_mutex_unlock(&globals->js_mutex);
    return handle;
}

jobject eval(JNIEnv *env, jlong context_ptr,
             jlong globals_ptr,
             jstring jfilename,
             jstring jcode,
             int eval_flags) {
    JniUtf8String filename;
    if (!jni_string_to_utf8(env, jfilename, &filename)) {
        if (!(*env)->ExceptionCheck(env)) {
            jni_throw_qjs_exception(env, "Cannot read filename.");
        }
        return NULL;
    }

    JniUtf8String code;
    if (!jni_string_to_utf8(env, jcode, &code)) {
        jni_utf8_string_release(&filename);
        if (!(*env)->ExceptionCheck(env)) {
            jni_throw_qjs_exception(env, "Cannot read code.");
        }
        return NULL;
    }

    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        jni_utf8_string_release(&code);
        jni_utf8_string_release(&filename);
        return NULL;
    }

    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (globals == NULL) {
        jni_utf8_string_release(&code);
        jni_utf8_string_release(&filename);
        return NULL;
    }

    pthread_mutex_lock(&globals->js_mutex);

    // Update the stack top pointer before running the code, otherwise, when calling
    // this in a different thread rather than the initialization, unexpected stack overflow
    // errors may occur.
    update_stack_top(JS_GetRuntime(context));

    // Run code
    JSValue value = JS_Eval(
            context,
            code.data,
            code.length,
            filename.data,
            eval_flags);

    // QuickJS does not retain these conversion buffers after JS_Eval returns.
    jni_utf8_string_release(&code);
    jni_utf8_string_release(&filename);

    int async = (eval_flags & JS_EVAL_FLAG_ASYNC) != 0;

    pthread_mutex_unlock(&globals->js_mutex);

    return handle_eval_result(env, context, globals, value, async);
}

/**
 * Compile JavaScript code to bytecode.
 */
JNIEXPORT jbyteArray JNICALL
Java_com_dokar_quickjs_QuickJs_compile(JNIEnv *env, jobject this, jlong context_ptr,
                                       jlong globals_ptr,
                                       jstring jfilename,
                                       jstring jcode,
                                       jboolean as_module) {
    int eval_flags = JS_EVAL_FLAG_COMPILE_ONLY | JS_EVAL_FLAG_ASYNC;
    if (as_module) {
        eval_flags |= JS_EVAL_TYPE_MODULE;
    }
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (globals == NULL) {
        return NULL;
    }
    return eval(env, context_ptr, globals_ptr, jfilename, jcode, eval_flags);
}

/**
 * Resolves an ES module graph in a temporary context without evaluating it.
 *
 * A fresh context ensures every static dependency reaches the runtime loader,
 * even when the main context already contains modules with the same names.
 */
JNIEXPORT jstring JNICALL
Java_com_dokar_quickjs_QuickJs_resolveModuleGraphBytecode(JNIEnv *env,
                                                         jobject this,
                                                         jlong runtime_ptr,
                                                         jlong globals_ptr,
                                                         jbyteArray jbuffer) {
    JSRuntime *runtime = runtime_from_ptr(env, runtime_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (runtime == NULL || globals == NULL) {
        return NULL;
    }

    jsize buffer_length = (*env)->GetArrayLength(env, jbuffer);
    jbyte *buffer = (*env)->GetByteArrayElements(env, jbuffer, NULL);
    if (buffer == NULL) {
        // Preserve an exception such as OutOfMemoryError raised by the JNI call.
        if (!(*env)->ExceptionCheck(env)) {
            jni_throw_qjs_exception(env, "Cannot read ES module entry bytecode.");
        }
        return NULL;
    }

    pthread_mutex_lock(&globals->js_mutex);
    JSContext *context = JS_NewContext(runtime);
    if (context == NULL) {
        (*env)->ReleaseByteArrayElements(env, jbuffer, buffer, JNI_ABORT);
        pthread_mutex_unlock(&globals->js_mutex);
        jni_throw_qjs_exception(env, "Cannot create module graph context.");
        return NULL;
    }
    update_stack_top(runtime);
    JSValue entry = JS_ReadObject(
            context,
            (uint8_t *) buffer,
            (size_t) buffer_length,
            JS_READ_OBJ_BYTECODE | JS_READ_OBJ_REFERENCE);
    (*env)->ReleaseByteArrayElements(env, jbuffer, buffer, JNI_ABORT);

    if (JS_IsException(entry)) {
        if (!check_js_context_exception(env, context)) {
            jni_throw_qjs_exception(env, "Cannot read ES module entry bytecode.");
        }
        JS_FreeContext(context);
        pthread_mutex_unlock(&globals->js_mutex);
        return NULL;
    }
    if (JS_VALUE_GET_TAG(entry) != JS_TAG_MODULE) {
        JS_FreeValue(context, entry);
        JS_FreeContext(context);
        pthread_mutex_unlock(&globals->js_mutex);
        jni_throw_qjs_exception(env, "Bytecode is not an ES module.");
        return NULL;
    }

    JSAtom module_name_atom = JS_GetModuleName(context, JS_VALUE_GET_PTR(entry));
    const char *module_name = JS_AtomToCString(context, module_name_atom);
    JS_FreeAtom(context, module_name_atom);
    if (module_name == NULL) {
        JS_FreeValue(context, entry);
        if (!check_js_context_exception(env, context)) {
            jni_throw_qjs_exception(env, "Cannot read the ES module entry name.");
        }
        JS_FreeContext(context);
        pthread_mutex_unlock(&globals->js_mutex);
        return NULL;
    }

    jstring result = jni_string_from_utf8_c_string(env, module_name);
    JS_FreeCString(context, module_name);
    if (result == NULL) {
        JS_FreeValue(context, entry);
        JS_FreeContext(context);
        pthread_mutex_unlock(&globals->js_mutex);
        return NULL;
    }

    if (JS_ResolveModule(context, entry) < 0) {
        JS_FreeValue(context, entry);
        (*env)->DeleteLocalRef(env, result);
        if (!check_js_context_exception(env, context)) {
            jni_throw_qjs_exception(env, "Cannot resolve ES module entry bytecode.");
        }
        JS_FreeContext(context);
        pthread_mutex_unlock(&globals->js_mutex);
        return NULL;
    }

    JS_FreeValue(context, entry);
    JS_FreeContext(context);
    pthread_mutex_unlock(&globals->js_mutex);
    return result;
}

/**
 * Evaluate JavaScript code.
 */
JNIEXPORT jlong JNICALL
Java_com_dokar_quickjs_QuickJs_evaluate(JNIEnv *env,
                                        jobject this,
                                        jlong context_ptr,
                                        jlong globals_ptr,
                                        jstring jfilename,
                                        jstring jcode,
                                        jboolean as_module) {
    int eval_flags = JS_EVAL_FLAG_ASYNC;
    eval_flags |= as_module ? JS_EVAL_TYPE_MODULE : JS_EVAL_TYPE_GLOBAL;
    JniUtf8String filename;
    if (!jni_string_to_utf8(env, jfilename, &filename)) {
        if (!(*env)->ExceptionCheck(env)) {
            jni_throw_qjs_exception(env, "Cannot read filename.");
        }
        return -1;
    }
    JniUtf8String code;
    if (!jni_string_to_utf8(env, jcode, &code)) {
        jni_utf8_string_release(&filename);
        if (!(*env)->ExceptionCheck(env)) {
            jni_throw_qjs_exception(env, "Cannot read code.");
        }
        return -1;
    }
    JSContext *context = context_from_ptr(env, context_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (context == NULL || globals == NULL) {
        jni_utf8_string_release(&code);
        jni_utf8_string_release(&filename);
        return -1;
    }

    pthread_mutex_lock(&globals->js_mutex);
    update_stack_top(JS_GetRuntime(context));
    JSValue value = JS_Eval(
            context,
            code.data,
            code.length,
            filename.data,
            eval_flags);
    pthread_mutex_unlock(&globals->js_mutex);

    jni_utf8_string_release(&code);
    jni_utf8_string_release(&filename);
    return store_evaluate_result(env, context, globals, value);
}

/**
 * Evaluate compiled bytecode.
 */
JNIEXPORT jlong JNICALL
Java_com_dokar_quickjs_QuickJs_evaluateBytecode(JNIEnv *env, jobject this, jlong context_ptr,
                                                jlong globals_ptr,
                                                jbyteArray jbuffer) {
    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        return -1;
    }

    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (globals == NULL) {
        return -1;
    }

    jlong buf_len = (*env)->GetArrayLength(env, jbuffer);
    jbyte *buffer = (*env)->GetByteArrayElements(env, jbuffer, NULL);

    pthread_mutex_lock(&globals->js_mutex);

    update_stack_top(JS_GetRuntime(context));

    // Read buffer
    JSValue bytecode = JS_ReadObject(context, (uint8_t *) buffer, buf_len, JS_READ_OBJ_BYTECODE | JS_READ_OBJ_REFERENCE);
    if (JS_IsException(bytecode)) {
        (*env)->ReleaseByteArrayElements(env, jbuffer, buffer, JNI_ABORT);
        if (!check_js_context_exception(env, context)) {
            jni_throw_qjs_exception(env, "Cannot read buffer as bytecode.");
        }
        pthread_mutex_unlock(&globals->js_mutex);
        return -1;
    }

    // Module bytecode only contains dependency names. Resolve the complete graph
    // before evaluation so QuickJS never observes null dependency pointers.
    if (JS_VALUE_GET_TAG(bytecode) == JS_TAG_MODULE &&
        JS_ResolveModule(context, bytecode) < 0) {
        (*env)->ReleaseByteArrayElements(env, jbuffer, buffer, JNI_ABORT);
        JS_FreeValue(context, bytecode);
        if (!check_js_context_exception(env, context)) {
            jni_throw_qjs_exception(env, "Cannot resolve module bytecode.");
        }
        pthread_mutex_unlock(&globals->js_mutex);
        return -1;
    }

    // Eval
    JSValue value = JS_EvalFunction(context, bytecode);

    (*env)->ReleaseByteArrayElements(env, jbuffer, buffer, JNI_ABORT);

    pthread_mutex_unlock(&globals->js_mutex);

    return store_evaluate_result(env, context, globals, value);
}

int64_t add_js_function(Globals *globals, JSValue func) {
    size_t size = cvector_size(globals->created_js_functions);
    for (size_t i = 0; i < size; i++) {
        if (JS_IsUndefined(globals->created_js_functions[i])) {
            globals->created_js_functions[i] = func;
            return (int64_t) i;
        }
    }
    int64_t handle = (int64_t) size;
    cvector_push_back(globals->created_js_functions, func);
    return handle;
}

void release_js_function_by_handles(JSContext *context,
                                    Globals *globals,
                                    const jlong *handles,
                                    size_t count) {
    if (globals == NULL || globals->created_js_functions == NULL || handles == NULL) {
        return;
    }
    size_t size = cvector_size(globals->created_js_functions);
    for (size_t i = 0; i < count; i++) {
        jlong handle = handles[i];
        if (handle < 0 || (uint64_t) handle >= size) {
            continue;
        }
        JSValue func = globals->created_js_functions[handle];
        if (!JS_IsUndefined(func)) {
            JS_FreeValue(context, func);
            globals->created_js_functions[handle] = JS_UNDEFINED;
        }
    }
}

/**
 * Call a JavaScript function.
 *
 * Promise resolve() and reject() handles are passed as the first two parameters to onCallFunction.
 * Other functions not currently supported.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_invokeJsFunction(JNIEnv *env,
                                                jobject this,
                                                jlong context_ptr,
                                                jlong globals_ptr,
                                                jlong handle,
                                                jobjectArray args) {
    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        return;
    }

    if (handle < 0) {
        jni_throw_qjs_exception(env, "Invalid handle: %ld", handle);
        return;
    }

    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (globals == NULL) {
        return;
    }

    pthread_mutex_lock(&globals->js_mutex);

    if (globals->created_js_functions == NULL) {
        pthread_mutex_unlock(&globals->js_mutex);
        jni_throw_qjs_exception(env, "Function not found.");
        return;
    }

    size_t size = cvector_size(globals->created_js_functions);
    uint64_t index = (uint64_t) handle;
    if (index >= size) {
        pthread_mutex_unlock(&globals->js_mutex);
        jni_throw_qjs_exception(env, "Invalid handle: %ld", handle);
        return;
    }

    JSValue func = globals->created_js_functions[index];
    if (!JS_IsFunction(context, func)) {
        pthread_mutex_unlock(&globals->js_mutex);
        jni_throw_qjs_exception(env, "Can't get a valid function.");
        return;
    }

    update_stack_top(globals, JS_GetRuntime(context));

    // Map args
    int argc = args != NULL ? (*env)->GetArrayLength(env, args) : 0;
    JSValue argv[argc];
    for (int i = 0; i < argc; ++i) {
        jobject element = (*env)->GetObjectArrayElement(env, args, i);
        JSValue item = jobject_to_js_value(env, context, element);
        if (JS_IsException(item)) {
            // Mapping has failed, cleanup and return
            for (int j = 0; j < i; ++j) {
                JS_FreeValue(context, argv[j]);
            }
            (*env)->DeleteLocalRef(env, element);

            // The value cannot be passed to JavaScript. Throw the reason to the caller, which
            // rejects the call with it. Left in the context it would fail whatever runs there
            // next, and the call would never be settled.
            if (!(*env)->ExceptionCheck(env)) {
                check_js_context_exception(env, context);
            }

            pthread_mutex_unlock(&globals->js_mutex);

            return;
        }
        argv[i] = item;
        (*env)->DeleteLocalRef(env, element);
    }

    JSValue result = JS_Call(context, func, JS_NULL, argc, argv);

    // Free arguments
    for (int i = 0; i < argc; ++i) {
        JS_FreeValue(context, argv[i]);
    }

    // Do nothing with the result
    JS_FreeValue(context, result);

    pthread_mutex_unlock(&globals->js_mutex);
}

/**
 * Release JS functions stored in created_js_functions by their handles.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_releaseJsFunctionByHandles(JNIEnv *env,
                                                          jobject this,
                                                          jlong context_ptr,
                                                          jlong globals_ptr,
                                                          jlongArray jhandles) {
    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        return;
    }
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (globals == NULL || jhandles == NULL) {
        return;
    }
    jsize count = (*env)->GetArrayLength(env, jhandles);
    if (count <= 0) {
        return;
    }
    jlong *handles = (*env)->GetLongArrayElements(env, jhandles, NULL);
    if (handles == NULL) {
        return;
    }
    pthread_mutex_lock(&globals->js_mutex);
    update_stack_top(JS_GetRuntime(context));
    release_js_function_by_handles(context, globals, handles, (size_t) count);
    pthread_mutex_unlock(&globals->js_mutex);
    (*env)->ReleaseLongArrayElements(env, jhandles, handles, JNI_ABORT);
}

/**
 * Try to execute a pending JS job.
 *
 * @return true if executed, false if no job, or failed to execute.
 */
JNIEXPORT jboolean JNICALL
Java_com_dokar_quickjs_QuickJs_executePendingJob(JNIEnv *env,
                                                 jobject this,
                                                 jlong context_ptr,
                                                 jlong globals_ptr) {
    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        return JNI_FALSE;
    }
    JSRuntime *runtime = JS_GetRuntime(context);
    Globals *globals = globals_from_ptr(env, globals_ptr);

    pthread_mutex_lock(&globals->js_mutex);

    update_stack_top(runtime);
    if (check_js_context_exception(env, context)) {
        pthread_mutex_unlock(&globals->js_mutex);

        return JNI_FALSE;
    }
    JSContext *ctx;
    int ret = JS_ExecutePendingJob(runtime, &ctx);
    if (ret == 0) {
        pthread_mutex_unlock(&globals->js_mutex);

        // No jobs
        return JNI_FALSE;
    }
    if (ret < 0) {
        jni_throw_qjs_exception(env, "Failed to execute pending jobs.");

        pthread_mutex_unlock(&globals->js_mutex);

        return JNI_FALSE;
    }

    pthread_mutex_unlock(&globals->js_mutex);

    return JNI_TRUE;
}

/**
 * Check whether an evaluation result promise is still pending without consuming it.
 */
JNIEXPORT jboolean JNICALL
Java_com_dokar_quickjs_QuickJs_isEvaluateResultPending(JNIEnv *env,
                                                       jobject this,
                                                       jlong context_ptr,
                                                       jlong globals_ptr,
                                                       jlong handle) {
    JSContext *context = context_from_ptr(env, context_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (context == NULL || globals == NULL) {
        return JNI_FALSE;
    }

    pthread_mutex_lock(&globals->js_mutex);
    update_stack_top(JS_GetRuntime(context));
    if (handle < 0 || (uint64_t) handle >= cvector_size(globals->evaluate_result_promises) ||
        !globals->evaluate_result_active[handle]) {
        jni_throw_qjs_exception(env, "Invalid evaluation handle: %ld", handle);
        pthread_mutex_unlock(&globals->js_mutex);
        return JNI_FALSE;
    }

    JSValue result_promise = globals->evaluate_result_promises[handle];
    if (!js_is_promise(context, result_promise)) {
        if (!check_js_context_exception(env, context)) {
            jni_throw_qjs_exception(env, "Invalid result promise object.");
        }
        pthread_mutex_unlock(&globals->js_mutex);
        return JNI_FALSE;
    }

    jboolean pending = JS_PromiseState(context, result_promise) == JS_PROMISE_PENDING;
    pthread_mutex_unlock(&globals->js_mutex);
    return pending;
}

/**
 * Return the stable identity of an evaluation result promise.
 */
JNIEXPORT jlong JNICALL
Java_com_dokar_quickjs_QuickJs_getEvaluateResultPromiseId(JNIEnv *env,
                                                          jobject this,
                                                          jlong context_ptr,
                                                          jlong globals_ptr,
                                                          jlong handle) {
    JSContext *context = context_from_ptr(env, context_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (context == NULL || globals == NULL) {
        return 0;
    }

    pthread_mutex_lock(&globals->js_mutex);
    if (handle < 0 || (uint64_t) handle >= cvector_size(globals->evaluate_result_promises) ||
        !globals->evaluate_result_active[handle]) {
        jni_throw_qjs_exception(env, "Invalid evaluation handle: %ld", handle);
        pthread_mutex_unlock(&globals->js_mutex);
        return 0;
    }

    JSValue result_promise = globals->evaluate_result_promises[handle];
    jlong promise_id = (jlong) (uintptr_t) JS_VALUE_GET_PTR(result_promise);
    pthread_mutex_unlock(&globals->js_mutex);
    return promise_id;
}

/**
 * Try get result from the evaluate result promise. This function cannot be called multiple times.
 */
JNIEXPORT jobject JNICALL
Java_com_dokar_quickjs_QuickJs_getEvaluateResult(JNIEnv *env,
                                                 jobject this,
                                                 jlong context_ptr,
                                                 jlong globals_ptr,
                                                 jlong handle) {
    JSContext *context = context_from_ptr(env, context_ptr);
    if (context == NULL) {
        return NULL;
    }
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (globals == NULL) {
        return NULL;
    }
    if (handle < 0 || (uint64_t) handle >= cvector_size(globals->evaluate_result_promises) ||
        !globals->evaluate_result_active[handle]) {
        jni_throw_qjs_exception(env, "Invalid evaluation handle: %ld", handle);
        return NULL;
    }

    JSRuntime *runtime = JS_GetRuntime(context);

    pthread_mutex_lock(&globals->js_mutex);

    update_stack_top(runtime);

    JSValue result_promise = globals->evaluate_result_promises[handle];
    if (JS_IsUndefined(result_promise)) {
        jni_throw_qjs_exception(env, "Evaluation result has already been released.");
        pthread_mutex_unlock(&globals->js_mutex);
        return NULL;
    }
    if (!js_is_promise(context, result_promise)) {
        JS_FreeValue(context, result_promise);
        globals->evaluate_result_promises[handle] = JS_UNDEFINED;
        jni_throw_qjs_exception(env, "Invalid result promise object.");

        pthread_mutex_unlock(&globals->js_mutex);

        return NULL;
    }
    JSPromiseStateEnum state = JS_PromiseState(context, result_promise);
    jobject result;
    if (state == JS_PROMISE_FULFILLED) {
        JSValue js_result = js_promise_get_fulfilled_value(context, result_promise);
        if (JS_IsException(js_result)) {
            // Is it safe to ignore the exception? This happens when executing a compiled module.
            result = NULL;
        } else {
            result = js_value_to_jobject(env, context, js_result);
        }
        JS_FreeValue(context, js_result);
    } else if (state == JS_PROMISE_REJECTED) {
        JSValue js_result = JS_PromiseResult(context, result_promise);
        result = js_value_to_jobject(env, context, js_result);

        // Avoid resetting jni exception to null
        int res_tag = JS_VALUE_GET_TAG(js_result);
        if (res_tag != JS_TAG_NULL && res_tag != JS_TAG_UNINITIALIZED) {
            jthrowable error;
            if ((*env)->IsInstanceOf(env, result, cls_throwable(env))) {
                error = (jthrowable) result;
            } else {
                const char *str = JS_ToCString(context, js_result);
                error = new_qjs_exception(env, "%s", str != NULL ? str : "<NULL>");
                if (str != NULL) {
                    JS_FreeCString(context, str);
                }
            }
            // Set exception
            jmethodID set_exception_method = method_quick_js_set_eval_exception(env);
            (*env)->CallVoidMethod(env, this, set_exception_method, error);
        }

        JS_FreeValue(context, js_result);
    } else {
        // Code bug!
        log("The result promise is still pending, it may be a bug in the bridge library.");
        result = (*env)->NewStringUTF(env, "Promise { <state>: \"pending\" }");
    }
    // Clear the promise
    JS_FreeValue(context, result_promise);
    globals->evaluate_result_promises[handle] = JS_UNDEFINED;

    pthread_mutex_unlock(&globals->js_mutex);

    return result;
}

/**
 * Release an evaluation result that was not consumed, usually due to cancellation.
 */
JNIEXPORT void JNICALL
Java_com_dokar_quickjs_QuickJs_releaseEvaluateResult(JNIEnv *env,
                                                     jobject this,
                                                     jlong context_ptr,
                                                     jlong globals_ptr,
                                                     jlong handle) {
    JSContext *context = context_from_ptr(env, context_ptr);
    Globals *globals = globals_from_ptr(env, globals_ptr);
    if (context == NULL || globals == NULL) {
        return;
    }

    pthread_mutex_lock(&globals->js_mutex);
    JS_FreeValue(context, JS_GetException(context));
    if (handle >= 0 && (uint64_t) handle < cvector_size(globals->evaluate_result_promises)) {
        JSValue value = globals->evaluate_result_promises[handle];
        if (!JS_IsUndefined(value)) {
            JS_FreeValue(context, value);
            globals->evaluate_result_promises[handle] = JS_UNDEFINED;
        }
        globals->evaluate_result_active[handle] = 0;
    }
    pthread_mutex_unlock(&globals->js_mutex);
}
