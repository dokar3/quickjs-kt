#ifndef QJS_KT_JNI_H
#define QJS_KT_JNI_H

#include <pthread.h>
#include "cvector.h"
#include "quickjs.h"
#include "jni.h"

/**
 * Global objects for the wrapped runtime.
 */
typedef struct {
    /**
     * The owning QuickJs instance used by the synchronous module loader.
     */
    jobject module_loader_host;
    /** QuickJs.normalizeModule(String, String) method used by the module normalizer. */
    jmethodID normalize_module_method;
    /** QuickJs.loadModule(String, int) method used by the module loader. */
    jmethodID load_module_method;
    /** QuickJs.getModuleSource(Object) content accessor. */
    jmethodID get_module_source_method;
    /** QuickJs.getModuleBytecode(Object) content accessor. */
    jmethodID get_module_bytecode_method;
    /** QuickJs.getModuleText(Object) content accessor. */
    jmethodID get_module_text_method;
    /** QuickJs.getModuleJson(Object) content accessor. */
    jmethodID get_module_json_method;
    /** QuickJs.getModuleBytes(Object) content accessor. */
    jmethodID get_module_bytes_method;
    /** QuickJs.onModuleCompiled(String, ByteArray) notification callback. */
    jmethodID on_module_compiled_method;
    /** QuickJs.onModuleLoadFailed(String, int) failure callback. */
    jmethodID on_module_load_failed_method;
    /** Monotonic counter used to suppress parent notifications after a nested failure. */
    uint64_t module_load_failure_version;
    /** Whether the configured module loader has a custom normalizer. */
    int has_module_normalizer;
    /** Opaque pointer to the runtime QjsInterruptState. */
    void *interrupt_state;
    /**
     * Some JS values, used by C functions.
     */
    cvector_vector_type(JSValue)managed_js_values;
    /**
     * Defined JS objects, keep them to support nested define.
     */
    cvector_vector_type(JSValue)defined_js_objects;
    /**
     * Promise resolve/reject functions. Released slots are marked with JS_UNDEFINED for reuse.
     */
    cvector_vector_type(JSValue)created_js_functions;
    /**
     * Global JNI refs.
     */
    cvector_vector_type(jobject)global_object_refs;
    /**
     * Result promises of eval calls. The index is exposed to Kotlin as an evaluation handle.
     */
    cvector_vector_type(JSValue)evaluate_result_promises;
    /**
     * Whether the corresponding evaluation result slot is reserved by Kotlin.
     */
    cvector_vector_type(uint8_t)evaluate_result_active;
    /**
     * Nesting depth of running host calls. While non-zero, the calling script is still on the
     * stack and the stack top must not be moved.
     */
    int host_call_depth;
    /**
     * The mutex which is used to protect the JS stack in a multi-threaded environment.
     * Scopes with a JS_UpdateStackTop() call are required to be locked.
     */
    pthread_mutex_t js_mutex;
} Globals;

static inline void enter_host_call(Globals *globals) {
    if (globals != NULL) {
        globals->host_call_depth++;
    }
}

static inline void exit_host_call(Globals *globals) {
    if (globals != NULL && globals->host_call_depth > 0) {
        globals->host_call_depth--;
    }
}

static inline int is_in_host_call(const Globals *globals) {
    return globals != NULL && globals->host_call_depth > 0;
}

int64_t add_js_function(Globals *globals, JSValue func);

void release_js_function_by_handles(JSContext *context,
                                    Globals *globals,
                                    const jlong *handles,
                                    size_t count);

#endif //QJS_KT_JNI_H
