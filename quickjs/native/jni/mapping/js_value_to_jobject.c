#include <string.h>
#include <stdint.h>
#include <stdlib.h>
#include "js_value_to_jobject.h"
#include "js_value_util.h"
#include "jni_globals_generated.h"
#include "exception_util.h"
#include "log_util.h"
#include "jni_types_util.h"
#include "jni_string_util.h"

/**
 * The most elements of an array that are converted. An array can claim any length up to 4 billion
 * without holding anything (new Array(4294967295)); converting one would take hours and more memory
 * than there is.
 */
#define MAX_CONVERTED_ARRAY_LENGTH 16777216u

/**
 * How deep values may be nested in each other when they are converted. Every level takes stack
 * of the thread, about 2 KB of it here.
 */
#define MAX_CONVERSION_DEPTH 128

/**
 * Of the engine: whether the stack it may use is used up. It is the question the engine's regular
 * expressions ask, and the only form of it that the engine lets others ask. It is asked before an
 * array is converted, because nothing else would ask: a Set, a Map and an object are converted
 * with calls into the engine, which refuses them once its stack is used up, and an array is
 * converted without. No script can change the answer, as it could that of a call.
 */
int lre_check_stack_overflow(void *opaque, size_t alloca_size);

/** How many conversions are under way on this thread, one inside the other. */
static __thread int conversion_depth = 0;

/**
 * The objects whose conversion is under way on this thread, the outermost first, and NULL where
 * the value is not an object. A value that is found in here contains itself.
 */
static __thread void *conversion_path[MAX_CONVERSION_DEPTH];

/**
 * Where in the path the conversion under way begins. A conversion can begin inside another one:
 * reading a property may run a getter, and a getter may call a host function, whose arguments are
 * converted. What the outer conversion has on the path is not a part of the inner value. The depth
 * is counted over all of them, because the stack is used by all of them.
 */
static __thread int conversion_start = 0;

/** Converts a value that is a part of the value whose conversion is under way. */
static jobject convert_inside(JNIEnv *env, JSContext *context, JSValue value);

/**
 * Set when the conversion under way on this thread was refused for its size or its depth. Such a
 * refusal ends the whole conversion. An object leaves out a property that cannot be converted, and
 * must not take a refusal for one: the caller would get a part of the value and no error.
 */
static __thread int conversion_refused = 0;

/** Creates a Java string with the shared UTF-8/WTF-8 decoding rules. */
static jobject to_java_string(JNIEnv *env, const char *str, size_t length) {
    return str != NULL ? jni_string_from_utf8(env, str, length) : NULL;
}

void replace_dots_with_slashes(char *str) {
    if (str == NULL) {
        return;
    }
    size_t len = strlen(str);
    for (int i = 0; i < len; ++i) {
        if (str[i] == '.') {
            str[i] = '/';
        }
    }
}

jthrowable js_error_to_java_error(JNIEnv *env, JSContext *context, JSValue error) {
    // Get name
    JSValue js_name = JS_GetPropertyStr(context, error, "name");

    if (JS_IsUndefined(js_name)) {
        // Could be arbitrary types
        const char *c_str = JS_ToCString(context, error);
        const char *str = c_str != NULL ? c_str : "<UNSUPPORTED_ERROR>";
        jthrowable java_error = new_qjs_exception(env, "%s", str);
        if (c_str != NULL) {
            JS_FreeCString(context, c_str);
        }
        JS_FreeValue(context, js_name);
        return java_error;
    }

    size_t original_name_length = 0;
    const char *original_name = JS_ToCStringLen(context, &original_name_length, js_name);
    const char *name = original_name != NULL ? original_name : "<UNKNOWN_ERROR>";
    size_t name_length = original_name != NULL
                         ? original_name_length
                         : sizeof("<UNKNOWN_ERROR>") - 1;

    jclass java_error_cls = NULL;
    if (original_name != NULL &&
        memchr(original_name, '\0', original_name_length) == NULL &&
        original_name_length < SIZE_MAX) {
        char *maybe_cls_name = malloc(original_name_length + 1);
        if (maybe_cls_name != NULL) {
            memcpy(maybe_cls_name, original_name, original_name_length);
            maybe_cls_name[original_name_length] = '\0';
            replace_dots_with_slashes(maybe_cls_name);
            java_error_cls = (*env)->FindClass(env, maybe_cls_name);
            jthrowable exception = try_catch_java_exceptions(env);
            if (exception != NULL) {
                java_error_cls = NULL;
                (*env)->DeleteLocalRef(env, exception);
            }
            // The name of an error is text that a script chooses. Only a class of errors is
            // created from it. Any other class with a constructor that takes a string would be
            // created as well, and what such a constructor does is up to the class:
            // java.io.PrintWriter empties the file its string names.
            if (java_error_cls != NULL &&
                !(*env)->IsAssignableFrom(env, java_error_cls, cls_throwable(env))) {
                (*env)->DeleteLocalRef(env, java_error_cls);
                java_error_cls = NULL;
            }
            free(maybe_cls_name);
        }
    }

    // Get message
    JSValue js_message = JS_GetPropertyStr(context, error, "message");
    size_t original_message_length = 0;
    const char *original_message = JS_ToCStringLen(
            context,
            &original_message_length,
            js_message);
    const char *message = original_message != NULL ? original_message : "<NO_MESSAGE>";
    size_t message_length = original_message != NULL
                            ? original_message_length
                            : sizeof("<NO_MESSAGE>") - 1;

    // Get stack trace
    char *stack = NULL;
    js_error_stack(context, error, &stack);

    if (java_error_cls != NULL) {
        jmethodID constructor = (*env)->GetMethodID(env, java_error_cls, "<init>",
                                                    "(Ljava/lang/String;)V");
        jthrowable e = try_catch_java_exceptions(env);
        if (e == NULL && constructor != NULL) {
            jstring java_message = jni_string_from_utf8(env, message, message_length);
            if (java_message == NULL) {
                if (original_message != NULL) {
                    JS_FreeCString(context, original_message);
                }
                if (original_name != NULL) {
                    JS_FreeCString(context, original_name);
                }
                JS_FreeValue(context, js_name);
                JS_FreeValue(context, js_message);
                (*env)->DeleteLocalRef(env, java_error_cls);
                free(stack);
                return NULL;
            }
            jthrowable java_error = (*env)->NewObject(env, java_error_cls, constructor,
                                                      java_message);
            (*env)->DeleteLocalRef(env, java_message);
            if (original_message != NULL) {
                JS_FreeCString(context, original_message);
            }
            if (original_name != NULL) {
                JS_FreeCString(context, original_name);
            }
            JS_FreeValue(context, js_name);
            JS_FreeValue(context, js_message);
            (*env)->DeleteLocalRef(env, java_error_cls);
            free(stack);
            return java_error;
        } else if (e != NULL) {
            (*env)->DeleteLocalRef(env, e);
        }
    }

    size_t full_message_length = 0;
    char *full_message = js_error_message_join(
            name,
            name_length,
            message,
            message_length,
            stack,
            java_error_cls == NULL,
            &full_message_length);

    // Fallback to the default error class
    const char *fallback_message = full_message != NULL ? full_message : message;
    size_t fallback_message_length = full_message != NULL
                                     ? full_message_length
                                     : message_length;
    jthrowable java_error = new_js_error_exception(
            env,
            context,
            error,
            fallback_message,
            fallback_message_length,
            stack);
    if (original_message != NULL) {
        JS_FreeCString(context, original_message);
    }
    if (original_name != NULL) {
        JS_FreeCString(context, original_name);
    }
    JS_FreeValue(context, js_name);
    JS_FreeValue(context, js_message);
    if (java_error_cls != NULL) {
        (*env)->DeleteLocalRef(env, java_error_cls);
    }
    free(full_message);
    free(stack);
    return java_error;
}

/**
 * Ends the conversion under way with the error that is pending in the engine, or with the message
 * given when there is none.
 */
static void fail_with_engine_error(JNIEnv *env, JSContext *context, const char *fallback) {
    conversion_refused = 1;
    if (!check_js_context_exception(env, context) && !(*env)->ExceptionCheck(env)) {
        jni_throw_qjs_exception(env, "%s", fallback);
    }
}

/**
 * Whether the value is an instance of the global constructor of that name. When the engine cannot
 * tell, which it cannot once its stack is used up, this sets *failed and says no.
 */
static int is_instance(JSContext *context, JSValue global_this, JSValue value,
                       const char *constructor_name, int *failed) {
    if (*failed) {
        return 0;
    }
    JSValue constructor = JS_GetPropertyStr(context, global_this, constructor_name);
    if (JS_IsException(constructor)) {
        // The name could not be read: a script can have given it a getter that fails. Its error
        // is pending, and no other name is read after it
        *failed = 1;
        return 0;
    }
    // A script can assign anything to these names. A value is an instance of nothing that is not
    // an object, and the engine fails when it is asked
    if (!JS_IsObject(constructor)) {
        JS_FreeValue(context, constructor);
        return 0;
    }
    int result = JS_IsInstanceOf(context, value, constructor);
    JS_FreeValue(context, constructor);
    if (result < 0) {
        *failed = 1;
    }
    return result == 1;
}

jobjectArray to_java_list(JNIEnv *env, JSContext *context, JSValue value) {
    uint32_t len = 0, i;
    JSValue js_arr_len = JS_GetPropertyStr(context, value, "length");
    int no_length = JS_IsException(js_arr_len) || JS_ToUint32(context, &len, js_arr_len) < 0;
    JS_FreeValue(context, js_arr_len);
    if (no_length) {
        // A Proxy of an array can fail to give its length
        fail_with_engine_error(env, context, "Cannot read the length of the array.");
        return NULL;
    }
    if (len > MAX_CONVERTED_ARRAY_LENGTH) {
        conversion_refused = 1;
        jni_throw_qjs_exception(env, "An array of %u elements is too large to be converted.", len);
        return NULL;
    }
    if (lre_check_stack_overflow(context, 0)) {
        // The error the engine itself raises when it has no stack left
        JS_ThrowInternalError(context, "stack overflow");
        fail_with_engine_error(env, context, "Cannot convert an array nested this deep.");
        return NULL;
    }
    // Create a new java list
    jclass array_list_cls = cls_array_list(env);
    jmethodID array_list_constructor = method_array_list_init_with_capacity(env);
    jobject list = (*env)->NewObject(env, array_list_cls, array_list_constructor, (jint) len);
    if (list == NULL) {
        // No memory for the list: an object must not take this for a property it can leave out
        conversion_refused = 1;
        return NULL;
    }
    jmethodID list_add_method = method_list_add(env);
    // Convert items
    for (i = 0; i < len; i++) {
        JSValue val = JS_GetPropertyUint32(context, value, i);
        jobject item = convert_inside(env, context, val);
        JS_FreeValue(context, val);
        if ((*env)->ExceptionCheck(env)) {
            // The element cannot be converted. Its error is pending and ends the conversion
            if (item != NULL) {
                (*env)->DeleteLocalRef(env, item);
            }
            (*env)->DeleteLocalRef(env, list);
            return NULL;
        }
        (*env)->CallBooleanMethod(env, list, list_add_method, item);
        (*env)->DeleteLocalRef(env, item);
    }
    return list;
}

jobject to_java_set(JNIEnv *env, JSContext *context, JSValue set) {
    // Create a java set
    jclass set_cls = cls_linked_hash_set(env);
    jmethodID constructor = method_linked_hash_set_init(env);
    jmethodID add_method = method_linked_hash_set_add(env);
    jobject java_set = (*env)->NewObject(env, set_cls, constructor);

    JSValue keys_func = JS_GetPropertyStr(context, set, "keys");
    JSValue iterator = JS_Call(context, keys_func, set, 0, 0);
    if (JS_IsException(iterator)) {
        fail_with_engine_error(env, context, "Cannot read the elements of the Set.");
        JS_FreeValue(context, keys_func);
        (*env)->DeleteLocalRef(env, java_set);
        return NULL;
    }
    JSValue next_func = JS_GetPropertyStr(context, iterator, "next");
    for (;;) {
        JSValue entry = JS_Call(context, next_func, iterator, 0, 0);
        if (JS_IsException(entry)) {
            // The engine could not go on, which it says when its stack is used up. A value that
            // is nested deep enough gets there before it gets to the limit of this file
            fail_with_engine_error(env, context, "Cannot read the next element of the Set.");
            (*env)->DeleteLocalRef(env, java_set);
            java_set = NULL;
            break;
        }

        JSValue done = JS_GetPropertyStr(context, entry, "done");
        int is_done = JS_ToBool(context, done);
        JS_FreeValue(context, done);
        if (is_done) {
            JS_FreeValue(context, entry);
            break;
        }

        JSValue key = JS_GetPropertyStr(context, entry, "value");

        jobject java_key = convert_inside(env, context, key);
        if ((*env)->ExceptionCheck(env)) {
            // The element cannot be converted. Its error is pending and ends the conversion
            if (java_key != NULL) {
                (*env)->DeleteLocalRef(env, java_key);
            }
            JS_FreeValue(context, key);
            JS_FreeValue(context, entry);
            (*env)->DeleteLocalRef(env, java_set);
            java_set = NULL;
            break;
        }
        // Set.add()
        (*env)->CallBooleanMethod(env, java_set, add_method, java_key);
        (*env)->DeleteLocalRef(env, java_key);

        JS_FreeValue(context, key);
        JS_FreeValue(context, entry);
    }

    JS_FreeValue(context, next_func);
    JS_FreeValue(context, iterator);
    JS_FreeValue(context, keys_func);

    return java_set;
}

jobject to_java_map(JNIEnv *env, JSContext *context, JSValue map) {
    // Create a java map
    jclass map_cls = cls_linked_hash_map(env);
    jmethodID constructor = method_linked_hash_map_init(env);
    jmethodID put_method = method_linked_hash_map_put(env);
    jobject java_map = (*env)->NewObject(env, map_cls, constructor);

    JSValue entries_func = JS_GetPropertyStr(context, map, "entries");
    JSValue iterator = JS_Call(context, entries_func, map, 0, 0);
    if (JS_IsException(iterator)) {
        fail_with_engine_error(env, context, "Cannot read the entries of the Map.");
        JS_FreeValue(context, entries_func);
        (*env)->DeleteLocalRef(env, java_map);
        return NULL;
    }
    JSValue next_func = JS_GetPropertyStr(context, iterator, "next");
    for (;;) {
        JSValue entry = JS_Call(context, next_func, iterator, 0, 0);
        if (JS_IsException(entry)) {
            // See to_java_set()
            fail_with_engine_error(env, context, "Cannot read the next entry of the Map.");
            (*env)->DeleteLocalRef(env, java_map);
            java_map = NULL;
            break;
        }
        JSValue done = JS_GetPropertyStr(context, entry, "done");
        int is_done = JS_ToBool(context, done);
        JS_FreeValue(context, done);
        if (is_done) {
            JS_FreeValue(context, entry);
            break;
        }

        // entry_value = [key, value]
        JSValue entry_value = JS_GetPropertyStr(context, entry, "value");
        JSValue key = JS_GetPropertyUint32(context, entry_value, 0);
        JSValue val = JS_GetPropertyUint32(context, entry_value, 1);

        jobject java_key = convert_inside(env, context, key);
        jobject java_val = (*env)->ExceptionCheck(env)
                           ? NULL
                           : convert_inside(env, context, val);
        if ((*env)->ExceptionCheck(env)) {
            // The entry cannot be converted. Its error is pending and ends the conversion
            if (java_key != NULL) {
                (*env)->DeleteLocalRef(env, java_key);
            }
            if (java_val != NULL) {
                (*env)->DeleteLocalRef(env, java_val);
            }
            JS_FreeValue(context, key);
            JS_FreeValue(context, val);
            JS_FreeValue(context, entry_value);
            JS_FreeValue(context, entry);
            (*env)->DeleteLocalRef(env, java_map);
            java_map = NULL;
            break;
        }
        // Map.put(k, v)
        jobject prev = (*env)->CallObjectMethod(env, java_map, put_method, java_key, java_val);
        if (prev != NULL) {
            (*env)->DeleteLocalRef(env, prev);
        }
        (*env)->DeleteLocalRef(env, java_key);
        (*env)->DeleteLocalRef(env, java_val);

        JS_FreeValue(context, key);
        JS_FreeValue(context, val);
        JS_FreeValue(context, entry_value);
        JS_FreeValue(context, entry);
    }

    JS_FreeValue(context, next_func);
    JS_FreeValue(context, iterator);
    JS_FreeValue(context, entries_func);

    return java_map;
}

jobject object_to_java_js_object(JNIEnv *env, JSContext *context, JSValue value) {
    // This can check circular references for us
    JSValue json = JS_JSONStringify(context, value, JS_UNDEFINED, JS_UNDEFINED);
    if (JS_IsException(json)) {
        JSValue js_err = JS_GetException(context);
        if (!JS_IsNull(js_err)) {
            jthrowable java_error = js_error_to_java_error(env, context, js_err);
            if (java_error != NULL) {
                (*env)->Throw(env, java_error);
                (*env)->DeleteLocalRef(env, java_error);
            }
        }
        JS_FreeValue(context, js_err);
        JS_FreeValue(context, json);
        return NULL;
    }
    JS_FreeValue(context, json);

    JSPropertyEnum *props;
    uint32_t prop_len;
    JS_GetOwnPropertyNames(context, &props, &prop_len, value,
                           JS_GPN_STRING_MASK | JS_GPN_SYMBOL_MASK);
    // Create a java map
    jclass map_cls = cls_linked_hash_map(env);
    jmethodID constructor = method_linked_hash_map_init(env);
    jmethodID put_method = method_linked_hash_map_put(env);
    jobject java_map = (*env)->NewObject(env, map_cls, constructor);

    int value_tag = JS_VALUE_GET_TAG(value);
    void *value_ptr = JS_VALUE_GET_PTR(value);
    // Set when a property was refused for its size or depth, which ends the conversion
    int refused = 0;

    for (uint32_t i = 0; i < prop_len; i++) {
        JSAtom prop_atom = props[i].atom;
        JSValue key = JS_AtomToValue(context, prop_atom);
        JSValue val = JS_GetProperty(context, value, prop_atom);

        if (JS_IsNull(key) || JS_IsUndefined(key)) {
            goto free_values;
        }

        if (JS_VALUE_GET_TAG(key) == value_tag &&
            JS_VALUE_GET_PTR(key) == value_ptr) {
            // Avoid infinite recursion
            goto free_values;
        }

        jobject java_key = convert_inside(env, context, key);
        if (conversion_refused && (*env)->ExceptionCheck(env)) {
            refused = 1;
            goto free_values;
        }
        jthrowable key_exception = try_catch_java_exceptions(env);
        if (key_exception != NULL) {
            (*env)->DeleteLocalRef(env, key_exception);
            if (java_key != NULL) {
                (*env)->DeleteLocalRef(env, java_key);
            }
            goto free_values;
        }

        jobject java_val;
        if (JS_VALUE_GET_TAG(val) == value_tag &&
            JS_VALUE_GET_PTR(val) == value_ptr) {
            // Avoid infinite recursion
            size_t val_length = 0;
            const char *val_str = JS_ToCStringLen(context, &val_length, val);
            java_val = to_java_string(env, val_str, val_length);
            if (val_str != NULL) {
                JS_FreeCString(context, val_str);
            }
        } else if (JS_IsFunction(context, val)) {
            const char *function_label = "[Function]";
            java_val = to_java_string(env, function_label, strlen(function_label));
        } else {
            java_val = convert_inside(env, context, val);
            if (conversion_refused && (*env)->ExceptionCheck(env)) {
                (*env)->DeleteLocalRef(env, java_key);
                refused = 1;
                goto free_values;
            }
            jthrowable val_exception = try_catch_java_exceptions(env);
            if (val_exception != NULL) {
                (*env)->DeleteLocalRef(env, val_exception);
                if (java_key != NULL) {
                    (*env)->DeleteLocalRef(env, java_key);
                }
                if (java_val != NULL) {
                    (*env)->DeleteLocalRef(env, java_val);
                }
                goto free_values;
            }
        }

        if (java_val == NULL && (*env)->ExceptionCheck(env)) {
            (*env)->DeleteLocalRef(env, java_key);
            JS_FreeValue(context, key);
            JS_FreeValue(context, val);
            JS_FreeAtom(context, prop_atom);
            for (uint32_t remaining = i + 1; remaining < prop_len; remaining++) {
                JS_FreeAtom(context, props[remaining].atom);
            }
            js_free(context, props);
            (*env)->DeleteLocalRef(env, java_map);
            return NULL;
        }

        // Map.put(k, v)
        jobject prev = (*env)->CallObjectMethod(env, java_map, put_method, java_key, java_val);
        if (prev != NULL) {
            (*env)->DeleteLocalRef(env, prev);
        }

        (*env)->DeleteLocalRef(env, java_key);
        (*env)->DeleteLocalRef(env, java_val);

        free_values:
        JS_FreeValue(context, key);
        JS_FreeValue(context, val);
        JS_FreeAtom(context, prop_atom);
        if (refused) {
            // The error of the refusal is pending and goes to the caller
            for (uint32_t remaining = i + 1; remaining < prop_len; remaining++) {
                JS_FreeAtom(context, props[remaining].atom);
            }
            js_free(context, props);
            (*env)->DeleteLocalRef(env, java_map);
            return NULL;
        }
    }

    js_free(context, props);

    // Wrap java_map as JsObject
    jclass js_object_cls = cls_js_object(env);
    jmethodID js_object_constructor = method_js_object_init(env);
    jobject js_object = (*env)->NewObject(env, js_object_cls, js_object_constructor, java_map);
    (*env)->DeleteLocalRef(env, java_map);

    return js_object;
}

jobject js_int8array_to_java_byte_array(JNIEnv *env, JSContext *context, JSValue value) {
    // An array made with subarray(), or laid over a part of a buffer, shares the buffer of the
    // whole. What it shows is the part from its offset on, of its own length.
    size_t offset = 0;
    size_t length = 0;
    size_t size = 0;
    uint8_t *c_buffer = NULL;
    JSValue buffer = JS_GetTypedArrayBuffer(context, value, &offset, &length, NULL);
    if (JS_IsException(buffer)) {
        JS_FreeValue(context, JS_GetException(context));
    } else {
        c_buffer = JS_GetArrayBuffer(context, &size, buffer);
    }
    if (c_buffer == NULL || offset > size || length > size - offset) {
        JS_FreeValue(context, buffer);
        jni_throw_qjs_exception(env, "Cannot read array buffer.");
        return NULL;
    }
    jbyteArray array = (*env)->NewByteArray(env, (jsize) length);
    if (array != NULL) {
        (*env)->SetByteArrayRegion(env, array, 0, (jsize) length, (jbyte *) (c_buffer + offset));
    }
    JS_FreeValue(context, buffer);
    return array;
}

jobject js_int8array_to_kt_ubyte_array(JNIEnv *env, JSContext *context, JSValue value) {
    jobject bytes = js_int8array_to_java_byte_array(env, context, value);
    if (bytes == NULL) {
        return NULL;
    }
    jobject result = (*env)->NewObject(env, cls_ubyte_array(env), method_ubyte_array_init(env), bytes);
    (*env)->DeleteLocalRef(env, bytes);
    return result;
}

jobject try_handle_promise_result(JNIEnv *env, JSContext *context, JSValue promise) {
    JSPromiseStateEnum state = JS_PromiseState(context, promise);
    if (state == JS_PROMISE_FULFILLED) {
        return (*env)->NewStringUTF(env, "Promise { <state>: \"fulfilled\" }");
    } else if (state == JS_PROMISE_REJECTED) {
        return (*env)->NewStringUTF(env, "Promise { <state>: \"rejected\" }");
    } else {
        return (*env)->NewStringUTF(env, "Promise { <state>: \"pending\" }");
    }
}

static jobject convert_js_value(JNIEnv *env, JSContext *context, JSValue value) {
    int tag = JS_VALUE_GET_NORM_TAG(value);

    if (tag == JS_TAG_NULL || tag == JS_TAG_UNDEFINED || tag == JS_TAG_UNINITIALIZED) {
        return NULL;
    }

    if (tag == JS_TAG_EXCEPTION) {
        JSValue exception = JS_GetException(context);
        jobject java_error = js_error_to_java_error(env, context, exception);
        JS_FreeValue(context, exception);
        if (java_error != NULL) {
            (*env)->Throw(env, java_error);
            (*env)->DeleteLocalRef(env, java_error);
        }
        return NULL;
    }

    if (tag == JS_TAG_BOOL) {
        int val = JS_ToBool(context, value);
        return java_boxed_boolean(env, val == 1 ? JNI_TRUE : JNI_FALSE);
    }

    if (JS_VALUE_IS_NAN(value)) {
        return java_boxed_nan_double(env);
    }

    if (tag == JS_TAG_INT) {
        int64_t i64;
        JS_ToInt64(context, &i64, value);
        return java_boxed_long(env, i64);
    }

    if (tag == JS_TAG_FLOAT64) {
        double f64;
        JS_ToFloat64(context, &f64, value);
        return java_boxed_double(env, f64);
    }

    if (JS_IsString(value)) {
        size_t length = 0;
        const char *str = JS_ToCStringLen(context, &length, value);
        jobject result = to_java_string(env, str, length);
        if (str != NULL) {
            JS_FreeCString(context, str);
        }
        return result;
    }

    if (tag == JS_TAG_FUNCTION_BYTECODE || tag == JS_TAG_MODULE) {
        size_t length;
        uint8_t *buffer = JS_WriteObject(context, &length, value,
                                         JS_WRITE_OBJ_BYTECODE | JS_WRITE_OBJ_REFERENCE);
        if (buffer == NULL) {
            jni_throw_qjs_exception(env, "Failed to compiled JavaScript code.");
            return NULL;
        }

        jbyteArray java_buffer = (*env)->NewByteArray(env, length);
        (*env)->SetByteArrayRegion(env, java_buffer, 0, length, (jbyte *) buffer);

        js_free(context, buffer);

        return java_buffer;
    }

    if (JS_IsArray(context, value)) {
        return to_java_list(env, context, value);
    }

    if (JS_IsError(context, value)) {
        return js_error_to_java_error(env, context, value);
    }

    if (tag == JS_TAG_OBJECT) {
        JSValue global_this = JS_GetGlobalObject(context);
        jobject result;

        int failed = 0;
        if (is_instance(context, global_this, value, "Promise", &failed)) {
            result = try_handle_promise_result(env, context, value);
        } else if (is_instance(context, global_this, value, "Set", &failed)) {
            result = to_java_set(env, context, value);
        } else if (is_instance(context, global_this, value, "Map", &failed)) {
            result = to_java_map(env, context, value);
        } else if (is_instance(context, global_this, value, "Uint8Array", &failed)) {
            result = js_int8array_to_kt_ubyte_array(env, context, value);
        } else if (is_instance(context, global_this, value, "Int8Array", &failed)) {
            result = js_int8array_to_java_byte_array(env, context, value);
        } else if (failed) {
            // Taken for a plain object, a Set or a Map would arrive as an empty object
            fail_with_engine_error(env, context, "Cannot tell what kind of object the value is.");
            result = NULL;
        } else {
            result = object_to_java_js_object(env, context, value);
        }

        JS_FreeValue(context, global_this);

        return result;
    }

    const char *string = JS_ToCString(context, value);
    jni_throw_qjs_exception(env, "Unsupported js value type: %s, tag: %d", string, tag);
    JS_FreeCString(context, string);
    return NULL;
}

jobject js_value_to_jobject(JNIEnv *env, JSContext *context, JSValue value) {
    // A conversion of its own, which may have begun inside another one. What was refused before
    // is over, and what the outer one was refused stays so
    int outer_start = conversion_start;
    int outer_refused = conversion_refused;
    conversion_start = conversion_depth;
    conversion_refused = 0;
    jobject result = convert_inside(env, context, value);
    conversion_start = outer_start;
    conversion_refused = outer_refused;
    return result;
}

static jobject convert_inside(JNIEnv *env, JSContext *context, JSValue value) {
    void *object = JS_VALUE_GET_TAG(value) == JS_TAG_OBJECT ? JS_VALUE_GET_PTR(value) : NULL;
    if (object == NULL) {
        // Nothing is inside it: it is not a level, and a number in 128 arrays is not nested
        // more than 128 levels deep
        return convert_js_value(env, context, value);
    }
    for (int i = conversion_start; i < conversion_depth; i++) {
        if (conversion_path[i] == object) {
            conversion_refused = 1;
            jni_throw_qjs_exception(env, "Unable to map objects with circular reference.");
            return NULL;
        }
    }
    if (conversion_depth >= MAX_CONVERSION_DEPTH) {
        conversion_refused = 1;
        jni_throw_qjs_exception(env, "The value is nested more than %d levels deep.",
                                MAX_CONVERSION_DEPTH);
        return NULL;
    }
    conversion_path[conversion_depth] = object;
    conversion_depth++;
    jobject result = convert_js_value(env, context, value);
    conversion_depth--;
    return result;
}
