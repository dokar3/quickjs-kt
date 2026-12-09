#include "binding_bridge.h"
#include "exception_util.h"
#include "jni_globals.h"
#include "jni_globals_generated.h"
#include "log_util.h"
#include "js_value_to_jobject.h"
#include "jobject_to_js_value.h"
#include "js_value_util.h"
#include "jni_types_util.h"
#include "jni_string_util.h"
#include "quickjs_interrupt.h"

#define COMMON_FUNC_DATA_LEN 3

#define GLOBAL_THIS_HANDLE -1

static JSValue throw_java_exception(JNIEnv *env, JSContext *context, jthrowable exception) {
    return JS_Throw(context, java_throwable_to_js_error(env, context, exception));
}

JSValue jni_invoke_getter(JSContext *context, jobject call_host, int64_t object_handle,
                          const char *property_name, size_t property_name_length) {
    JNIEnv *env = get_jni_env();
    if (env == NULL) {
        return JS_EXCEPTION;
    }
    // QuickJS returns standard UTF-8, so decode its explicit length instead of using Modified UTF-8.
    jstring java_name = jni_string_from_utf8(env, property_name, property_name_length);
    if (java_name == NULL) {
        return JS_EXCEPTION;
    }
    jobject result = (*env)->CallObjectMethod(env, call_host,
                                              method_quick_js_on_call_getter(env),
                                              object_handle, java_name);
    (*env)->DeleteLocalRef(env, java_name);
    // Check java exceptions
    jthrowable exception = try_catch_java_exceptions(env);
    if (exception != NULL) {
        JSValue js_exception = throw_java_exception(env, context, exception);
        (*env)->DeleteLocalRef(env, exception);
        return js_exception;
    }
    if (result == NULL) {
        return JS_NULL;
    }
    JSValue js_result = jobject_to_js_value(env, context, NULL, result);
    (*env)->DeleteLocalRef(env, result);
    return js_result;
}

JSValue jni_invoke_setter(JSContext *context, jobject call_host, int64_t object_handle,
                          const char *property_name, size_t property_name_length,
                          int argc, JSValueConst *argv) {
    JNIEnv *env = get_jni_env();
    if (env == NULL) {
        return JS_EXCEPTION;
    }
    if (argc < 1) {
        return JS_EXCEPTION;
    }
    jobject value = js_value_to_jobject(env, context, argv[0]);
    // Check mapping exceptions
    jthrowable mapping_exception = try_catch_java_exceptions(env);
    if (mapping_exception != NULL) {
        JSValue js_exception = throw_java_exception(env, context, mapping_exception);
        (*env)->DeleteLocalRef(env, value);
        (*env)->DeleteLocalRef(env, mapping_exception);
        return js_exception;
    }
    jstring java_name = jni_string_from_utf8(env, property_name, property_name_length);
    if (java_name == NULL) {
        (*env)->DeleteLocalRef(env, value);
        return JS_EXCEPTION;
    }
    (*env)->CallVoidMethod(env, call_host, method_quick_js_on_call_setter(env),
                           object_handle, java_name, value);
    (*env)->DeleteLocalRef(env, java_name);
    (*env)->DeleteLocalRef(env, value);
    // Check java exceptions
    jthrowable exception = try_catch_java_exceptions(env);
    if (exception != NULL) {
        JSValue js_exception = throw_java_exception(env, context, exception);
        (*env)->DeleteLocalRef(env, exception);
        return js_exception;
    }
    return JS_UNDEFINED;
}

JSValue jni_invoke_function(JSContext *context, jobject call_host, int64_t object_handle,
                            const char *function_name, size_t function_name_length,
                            int argc, JSValueConst *argv) {
    JNIEnv *env = get_jni_env();
    if (env == NULL) {
        return JS_EXCEPTION;
    }
    jobjectArray args = (*env)->NewObjectArray(env, argc, cls_object(env), NULL);
    for (uint32_t i = 0; i < argc; i++) {
        jobject arg = js_value_to_jobject(env, context, argv[i]);
        // Check mapping exceptions
        jthrowable exception = try_catch_java_exceptions(env);
        if (exception != NULL) {
            JSValue js_exception = throw_java_exception(env, context, exception);
            (*env)->DeleteLocalRef(env, arg);
            (*env)->DeleteLocalRef(env, exception);
            (*env)->DeleteLocalRef(env, args);
            return js_exception;
        }
        (*env)->SetObjectArrayElement(env, args, i, arg);
        (*env)->DeleteLocalRef(env, arg);
    }
    jstring java_name = jni_string_from_utf8(env, function_name, function_name_length);
    if (java_name == NULL) {
        (*env)->DeleteLocalRef(env, args);
        return JS_EXCEPTION;
    }
    jobject result = (*env)->CallObjectMethod(env, call_host,
                                              method_quick_js_on_call_function(env),
                                              object_handle,
                                              java_name,
                                              args);
    (*env)->DeleteLocalRef(env, java_name);
    (*env)->DeleteLocalRef(env, args);
    // Check java exceptions
    jthrowable exception = try_catch_java_exceptions(env);
    if (exception != NULL) {
        JSValue js_exception = throw_java_exception(env, context, exception);
        (*env)->DeleteLocalRef(env, exception);
        return js_exception;
    }
    JSValue js_result = jobject_to_js_value(env, context, NULL, result);
    (*env)->DeleteLocalRef(env, result);
    return js_result;
}

JSValue jni_invoke_async_function(JSContext *context, jobject call_host,
                                  int64_t object_handle,
                                  const char *function_name, size_t function_name_length,
                                  uint64_t resolve_handle,
                                  uint64_t reject_handle,
                                  int argc, JSValueConst *argv) {
    JNIEnv *env = get_jni_env();
    if (env == NULL) {
        return JS_EXCEPTION;
    }
    int args_len = argc + 2;
    jobjectArray args = (*env)->NewObjectArray(env, args_len, cls_object(env), NULL);
    // Set promise handles
    jobject resolve = java_boxed_long(env, resolve_handle);
    jobject reject = java_boxed_long(env, reject_handle);
    (*env)->SetObjectArrayElement(env, args, 0, resolve);
    (*env)->SetObjectArrayElement(env, args, 1, reject);
    (*env)->DeleteLocalRef(env, resolve);
    (*env)->DeleteLocalRef(env, reject);
    // Fill args
    for (uint32_t i = 0; i < argc; i++) {
        jobject arg = js_value_to_jobject(env, context, argv[i]);
        // Check mapping exceptions
        jthrowable exception = try_catch_java_exceptions(env);
        if (exception != NULL) {
            JSValue js_exception = throw_java_exception(env, context, exception);
            (*env)->DeleteLocalRef(env, arg);
            (*env)->DeleteLocalRef(env, exception);
            (*env)->DeleteLocalRef(env, args);
            return js_exception;
        }
        (*env)->SetObjectArrayElement(env, args, i + (args_len - argc), arg);
        (*env)->DeleteLocalRef(env, arg);
    }
    jstring java_name = jni_string_from_utf8(env, function_name, function_name_length);
    if (java_name == NULL) {
        (*env)->DeleteLocalRef(env, args);
        return JS_EXCEPTION;
    }
    jobject result = (*env)->CallObjectMethod(env, call_host,
                                              method_quick_js_on_call_function(env),
                                              object_handle,
                                              java_name,
                                              args);
    (*env)->DeleteLocalRef(env, java_name);
    (*env)->DeleteLocalRef(env, args);
    (*env)->DeleteLocalRef(env, result);
    // Check java exceptions
    jthrowable exception = try_catch_java_exceptions(env);
    if (exception != NULL) {
        JSValue js_exception = throw_java_exception(env, context, exception);
        (*env)->DeleteLocalRef(env, exception);
        return js_exception;
    }
    // No return value needs to handle
    return JS_UNDEFINED;
}

JSValue
property_getter(JSContext *context, JSValueConst this_val, int argc, JSValueConst *argv, int magic,
                JSValue *func_data) {
    int64_t globals_address;
    JS_ToInt64Ext(context, &globals_address, func_data[2]);
    Globals *globals = (Globals *) (intptr_t) globals_address;
    if (globals != NULL && qjs_interrupt_check_or_throw(context, globals->interrupt_state)) {
        return JS_EXCEPTION;
    }

    int64_t host_address;
    JS_ToInt64Ext(context, &host_address, func_data[0]);
    jobject call_host = (jobject) host_address;
    int64_t object_handle;
    JS_ToInt64Ext(context, &object_handle, func_data[1]);
    size_t prop_name_length;
    const char *prop_name = JS_ToCStringLen(context, &prop_name_length, func_data[3]);
    if (prop_name == NULL) {
        return JS_EXCEPTION;
    }

    if (globals != NULL) {
        globals->host_call_depth++;
    }
    JSValue result = jni_invoke_getter(
            context, call_host, object_handle, prop_name, prop_name_length);
    if (globals != NULL) {
        globals->host_call_depth--;
    }

    JS_FreeCString(context, prop_name);

    return qjs_interrupt_check_result(context, globals != NULL ? globals->interrupt_state : NULL,
                                      result);
}

JSValue
property_setter(JSContext *context, JSValueConst this_val, int argc, JSValueConst *argv, int magic,
                JSValue *func_data) {
    int64_t globals_address;
    JS_ToInt64Ext(context, &globals_address, func_data[2]);
    Globals *globals = (Globals *) (intptr_t) globals_address;
    if (globals != NULL && qjs_interrupt_check_or_throw(context, globals->interrupt_state)) {
        return JS_EXCEPTION;
    }

    int64_t host_address;
    JS_ToInt64Ext(context, &host_address, func_data[0]);
    jobject call_host = (jobject) host_address;
    int64_t object_handle;
    JS_ToInt64Ext(context, &object_handle, func_data[1]);
    size_t prop_name_length;
    const char *prop_name = JS_ToCStringLen(context, &prop_name_length, func_data[3]);
    if (prop_name == NULL) {
        return JS_EXCEPTION;
    }

    if (globals != NULL) {
        globals->host_call_depth++;
    }
    JSValue result = jni_invoke_setter(
            context, call_host, object_handle, prop_name, prop_name_length, argc, argv);
    if (globals != NULL) {
        globals->host_call_depth--;
    }

    JS_FreeCString(context, prop_name);

    return qjs_interrupt_check_result(context, globals != NULL ? globals->interrupt_state : NULL,
                                      result);
}

JSValue
function_invoke(JSContext *context, JSValueConst this_val, int argc, JSValueConst *argv, int magic,
                JSValue *func_data) {
    int64_t globals_address;
    JS_ToInt64Ext(context, &globals_address, func_data[2]);
    Globals *globals = (Globals *) (intptr_t) globals_address;
    if (globals != NULL && qjs_interrupt_check_or_throw(context, globals->interrupt_state)) {
        return JS_EXCEPTION;
    }

    int64_t host_address;
    JS_ToInt64Ext(context, &host_address, func_data[0]);
    jobject call_host = (jobject) host_address;
    int64_t object_handle;
    JS_ToInt64Ext(context, &object_handle, func_data[1]);
    size_t func_name_length;
    const char *func_name = JS_ToCStringLen(context, &func_name_length, func_data[3]);
    if (func_name == NULL) {
        return JS_EXCEPTION;
    }

    if (globals != NULL) {
        globals->host_call_depth++;
    }
    JSValue result = jni_invoke_function(
            context, call_host, object_handle, func_name, func_name_length, argc, argv);
    if (globals != NULL) {
        globals->host_call_depth--;
    }

    JS_FreeCString(context, func_name);

    return qjs_interrupt_check_result(context, globals != NULL ? globals->interrupt_state : NULL,
                                      result);
}

JSValue async_function_invoke(JSContext *context, JSValueConst this_val,
                              int argc, JSValueConst *argv, int magic,
                              JSValue *func_data) {
    // Get globals
    int64_t globals_address;
    JS_ToInt64Ext(context, &globals_address, func_data[2]);
    Globals *globals = (Globals *) (intptr_t) globals_address;
    if (globals != NULL && qjs_interrupt_check_or_throw(context, globals->interrupt_state)) {
        return JS_EXCEPTION;
    }

    JNIEnv *env = get_jni_env();
    if (env == NULL) {
        return JS_EXCEPTION;
    }

    // Get the jni host
    int64_t host_address;
    JS_ToInt64Ext(context, &host_address, func_data[0]);
    jobject call_host = (jobject) host_address;

    // Get the parent handle
    int64_t object_handle;
    JS_ToInt64Ext(context, &object_handle, func_data[1]);

    // Get the function name
    size_t function_name_length;
    const char *function_name = JS_ToCStringLen(
            context, &function_name_length, func_data[3]);
    if (function_name == NULL) {
        return JS_EXCEPTION;
    }

    JSValue promise_functions[2];
    JSValue promise = JS_NewPromiseCapability(context, promise_functions);
    if (JS_IsException(promise)) {
        JS_FreeCString(context, function_name);
        return qjs_interrupt_check_result(context, globals->interrupt_state, promise);
    }

    int64_t resolve_handle = add_js_function(globals, promise_functions[0]);
    int64_t reject_handle = add_js_function(globals, promise_functions[1]);

    // Call java function
    globals->host_call_depth++;
    JSValue result = jni_invoke_async_function(context, call_host, object_handle,
                                               function_name, function_name_length,
                                               resolve_handle, reject_handle,
                                               argc, argv);
    globals->host_call_depth--;

    JS_FreeCString(context, function_name);

    if (JS_IsException(result)) {
        // Error before launching coroutine: release the promise and resolve/reject handles
        JS_FreeValue(context, promise);
        jlong handles[2] = {resolve_handle, reject_handle};
        release_js_function_by_handles(context, globals, handles, 2);
        return qjs_interrupt_check_result(context, globals->interrupt_state, result);
    } else {
        // Ignore the async return
        JS_FreeValue(context, result);
    }

    // Transfer ownership of the newly created promise directly to the JS caller.
    return qjs_interrupt_check_result(context, globals->interrupt_state, promise);
}

void define_async_js_function_on(JSContext *context,
                                 Globals *globals,
                                 JSValue parent,
                                 const char *name,
                                 size_t name_length,
                                 int func_data_len,
                                 JSValue *func_data) {
    (void) globals;
    JSValue invoke = JS_NewCFunctionData(context, async_function_invoke, 0, 0,
                                         func_data_len,
                                         func_data);
    int flags = JS_PROP_CONFIGURABLE;
    JSAtom prop = JS_NewAtomLen(context, name, name_length);
    // Define async function
    JS_DefinePropertyValue(context, parent, prop, invoke, flags);
    JS_FreeAtom(context, prop);
}

void define_js_function_on(JSContext *context,
                           JSValue parent,
                           const char *name,
                           size_t name_length,
                           int func_data_len,
                           JSValue *func_data) {
    JSValue invoke = JS_NewCFunctionData(context, function_invoke, 0, 0, func_data_len, func_data);
    int flags = JS_PROP_CONFIGURABLE;
    JSAtom prop = JS_NewAtomLen(context, name, name_length);
    // Define function
    JS_DefinePropertyValue(context, parent, prop, invoke, flags);
    JS_FreeAtom(context, prop);
}

void define_js_functions_on(JNIEnv *env,
                            JSContext *context,
                            Globals *globals,
                            JSValue parent,
                            jobjectArray functions,
                            JSValue *common_func_data) {
    jsize func_size = (*env)->GetArrayLength(env, functions);

    jfieldID field_name = field_js_function_name(env);
    jfieldID field_is_async = field_js_function_is_async(env);

    // Add functions
    for (jsize i = 0; i < func_size; i++) {
        jobject j_fun = (*env)->GetObjectArrayElement(env, functions, i);
        jstring j_fun_name = (*env)->GetObjectField(env, j_fun, field_name);
        JniUtf8String func_name;
        if (!jni_string_to_utf8(env, j_fun_name, &func_name)) {
            (*env)->DeleteLocalRef(env, j_fun_name);
            (*env)->DeleteLocalRef(env, j_fun);
            return;
        }
        jboolean is_async = (*env)->GetBooleanField(env, j_fun, field_is_async);

        // Function data
        uint32_t data_len = COMMON_FUNC_DATA_LEN + 1;
        JSValue func_data[data_len];
        for (int j = 0; j < data_len - 1; j++) {
            func_data[j] = common_func_data[j];
        }
        JSValue js_func_name = JS_NewStringLen(context, func_name.data, func_name.length);
        cvector_push_back(globals->managed_js_values, js_func_name);
        func_data[data_len - 1] = js_func_name;

        if (is_async) {
            define_async_js_function_on(
                    context, globals, parent, func_name.data, func_name.length,
                    data_len, func_data);
        } else {
            define_js_function_on(
                    context, parent, func_name.data, func_name.length, data_len, func_data);
        }

        jni_utf8_string_release(&func_name);
        (*env)->DeleteLocalRef(env, j_fun_name);
        (*env)->DeleteLocalRef(env, j_fun);
    }
}

static jobject get_or_create_global_host(JNIEnv *env, Globals *globals, jobject host) {
    if (globals->global_object_refs != NULL && cvector_size(globals->global_object_refs) > 0 &&
        (*env)->IsSameObject(env, globals->global_object_refs[0], host)) {
        return globals->global_object_refs[0];
    }
    jobject global_host = (*env)->NewGlobalRef(env, host);
    cvector_push_back(globals->global_object_refs, global_host);
    return global_host;
}

JSValue define_js_object(JNIEnv *env, JSContext *context,
                         Globals *globals,
                         jobject host,
                         JSValue *parent,
                         int64_t handle,
                         jstring name,
                         jobjectArray properties,
                         jobjectArray functions) {
    jobject global_host = get_or_create_global_host(env, globals, host);

    jsize prop_size = (*env)->GetArrayLength(env, properties);

    JSValue common_func_data[COMMON_FUNC_DATA_LEN] = {
            JS_NewBigInt64(context, (int64_t) global_host), // host address
            JS_NewBigInt64(context, handle), // object handle
            JS_NewBigInt64(context, (int64_t) (intptr_t) globals), // globals address
    };

    // Free these values before freeing the runtime
    for (uint32_t i = 0; i < COMMON_FUNC_DATA_LEN; i++) {
        cvector_push_back(globals->managed_js_values, common_func_data[i]);
    }

    JSValue object = JS_NewObject(context);

    // Add properties
    for (jsize i = 0; i < prop_size; i++) {
        jobject element = (*env)->GetObjectArrayElement(env, properties, i);

        jstring j_prop_name = (*env)->GetObjectField(env, element, field_js_property_name(env));
        JniUtf8String prop_name;
        if (!jni_string_to_utf8(env, j_prop_name, &prop_name)) {
            (*env)->DeleteLocalRef(env, j_prop_name);
            (*env)->DeleteLocalRef(env, element);
            JS_FreeValue(context, object);
            return JS_EXCEPTION;
        }
        jboolean configurable = (*env)->GetBooleanField(env, element,
                                                        field_js_property_configurable(env));
        jboolean writable = (*env)->GetBooleanField(env, element, field_js_property_writable(env));
        jboolean enumerable = (*env)->GetBooleanField(env, element,
                                                      field_js_property_enumerable(env));

        // Function data
        uint32_t data_len = COMMON_FUNC_DATA_LEN + 1;
        JSValue func_data[data_len];
        for (int j = 0; j < data_len - 1; j++) {
            func_data[j] = common_func_data[j];
        }
        JSValue js_prop_name = JS_NewStringLen(context, prop_name.data, prop_name.length);
        cvector_push_back(globals->managed_js_values, js_prop_name);
        func_data[data_len - 1] = js_prop_name;

        JSValue getter = JS_NewCFunctionData(context, property_getter, 0, 0, data_len, func_data);
        int flags = JS_PROP_C_W_E;
        if (configurable == JNI_FALSE) {
            flags = flags & ~JS_PROP_CONFIGURABLE;
        }
        if (writable == JNI_FALSE) {
            flags = flags & ~JS_PROP_WRITABLE;
        }
        if (enumerable == JNI_FALSE) {
            flags = flags & ~JS_PROP_ENUMERABLE;
        }

        JSAtom prop = JS_NewAtomLen(context, prop_name.data, prop_name.length);

        // Define property
        if (writable == JNI_FALSE) {
            JS_DefinePropertyGetSet(context, object, prop, getter, JS_UNDEFINED, 0);
        } else {
            JSValue setter = JS_NewCFunctionData(context, property_setter, 0, 0, data_len,
                                                 func_data);
            JS_DefinePropertyGetSet(context, object, prop, getter, setter, flags);
        }

        JS_FreeAtom(context, prop);

        jni_utf8_string_release(&prop_name);
        (*env)->DeleteLocalRef(env, j_prop_name);
        (*env)->DeleteLocalRef(env, element);
    }

    // Add functions
    define_js_functions_on(env, context, globals, object, functions, common_func_data);

    JniUtf8String c_name;
    if (!jni_string_to_utf8(env, name, &c_name)) {
        JS_FreeValue(context, object);
        return JS_EXCEPTION;
    }
    JSValue retained_object = JS_DupValue(context, object);
    int define_result;
    JSAtom object_name = JS_NewAtomLen(context, c_name.data, c_name.length);

    if (parent == NULL) {
        JSValue global_this = JS_GetGlobalObject(context);
        // Attach object to globalThis
        define_result = JS_DefinePropertyValue(context, global_this, object_name, object, 0);
        JS_FreeValue(context, global_this);
    } else {
        // Attach object to parent
        define_result = JS_DefinePropertyValue(context, *parent, object_name, object, 0);
    }

    JS_FreeAtom(context, object_name);
    jni_utf8_string_release(&c_name);

    if (define_result < 0) {
        JS_FreeValue(context, retained_object);
        return JS_EXCEPTION;
    }

    return retained_object;
}

void define_js_function(JNIEnv *env, JSContext *context,
                        Globals *globals,
                        jobject host,
                        jstring name,
                        jboolean is_async) {
    jobject global_host = get_or_create_global_host(env, globals, host);

    JniUtf8String func_name;
    if (!jni_string_to_utf8(env, name, &func_name)) {
        return;
    }

    // Function data
    uint32_t data_len = COMMON_FUNC_DATA_LEN + 1;
    JSValue func_data[4] = {
            JS_NewBigInt64(context, (int64_t) global_host), // host address
            JS_NewBigInt64(context, GLOBAL_THIS_HANDLE), // parent object handle
            JS_NewBigInt64(context, (int64_t) (intptr_t) globals), // globals address
            JS_NewStringLen(context, func_name.data, func_name.length), // function name
    };

    for (uint32_t i = 0; i < data_len; i++) {
        cvector_push_back(globals->managed_js_values, func_data[i]);
    }

    JSValue global_this = JS_GetGlobalObject(context);
    if (is_async) {
        define_async_js_function_on(
                context, globals, global_this, func_name.data, func_name.length,
                data_len, func_data);
    } else {
        define_js_function_on(
                context, global_this, func_name.data, func_name.length, data_len, func_data);
    }
    JS_FreeValue(context, global_this);

    jni_utf8_string_release(&func_name);
}
