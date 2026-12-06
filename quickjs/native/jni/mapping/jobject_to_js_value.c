#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include "jobject_to_js_value.h"
#include "jni_string_util.h"
#include "js_value_util.h"
#include "exception_util.h"
#include "log_util.h"
#include "jni_globals.h"
#include "jni_globals_generated.h"

/** Converts a Java string to a QuickJS string with the shared UTF-8/WTF-8 rules. */
static JSValue java_string_to_js_string(JNIEnv *env, JSContext *context, jstring value) {
    JniUtf8String utf8;
    if (!jni_string_to_utf8(env, value, &utf8)) {
        return JS_EXCEPTION;
    }
    JSValue result = JS_NewStringLen(context, utf8.data, utf8.length);
    jni_utf8_string_release(&utf8);
    return result;
}

void throw_circular_ref_error(JSContext *context) {
    const char *msg = "Unable to map objects with circular reference.";
    JSValue err = new_simple_js_error(context, msg);
    JS_Throw(context, err);
}

void visit_first(JNIEnv *env, jobject visited_set, jobject current) {
    if (current == NULL) {
        return;
    }
    if (!(*env)->CallBooleanMethod(env, visited_set, method_set_is_empty(env))) {
        return;
    }
    jint hash = (*env)->CallStaticIntMethod(env, cls_system(env),
                                            method_system_identity_hash_code(env), current);
    jobject hash_boxed = (*env)->CallStaticObjectMethod(env, cls_integer(env),
                                                        method_integer_value_of(env), hash);
    (*env)->CallBooleanMethod(env, visited_set, method_set_add(env), hash_boxed);
    (*env)->DeleteLocalRef(env, hash_boxed);
}

int visit_or_circular_ref_error(JNIEnv *env, JSContext *context,
                                jobject visited_set, jobject current) {
    if (current == NULL) {
        return 0;
    }
    jclass cls = (*env)->GetObjectClass(env, current);
    jboolean is_array = (*env)->CallBooleanMethod(env, cls, method_class_is_array(env));
    (*env)->DeleteLocalRef(env, cls);
    if (!is_array &&
        !(*env)->IsInstanceOf(env, current, cls_list(env)) &&
        !(*env)->IsInstanceOf(env, current, cls_set(env)) &&
        !(*env)->IsInstanceOf(env, current, cls_map(env)) &&
        !(*env)->IsInstanceOf(env, current, cls_js_object(env))) {
        return 0;
    }
    jint hash = (*env)->CallStaticIntMethod(env, cls_system(env),
                                            method_system_identity_hash_code(env), current);
    jobject hash_boxed = (*env)->CallStaticObjectMethod(env, cls_integer(env),
                                                        method_integer_value_of(env), hash);
    if ((*env)->CallBooleanMethod(env, visited_set, method_set_contains(env), hash_boxed)) {
        (*env)->DeleteLocalRef(env, hash_boxed);
        throw_circular_ref_error(context);
        return 1;
    } else {
        (*env)->CallBooleanMethod(env, visited_set, method_set_add(env), hash_boxed);
        (*env)->DeleteLocalRef(env, hash_boxed);
        return 0;
    }
}

JSValue java_list_to_js_array(JNIEnv *env, JSContext *context,
                              jobject visited_set, jobject java_list) {
    int delete_global_visited_ref = 0;
    if (visited_set == NULL) {
        jobject visited = (*env)->NewObject(env, cls_hash_set(env), method_hash_set_init(env));
        visited_set = (*env)->NewGlobalRef(env, visited);
        (*env)->DeleteLocalRef(env, visited);
        delete_global_visited_ref = 1;
    }
    visit_first(env, visited_set, java_list);

    JSValue js_array = JS_NewArray(context);
    jmethodID method_get = method_list_get(env);
    jint size = (*env)->CallIntMethod(env, java_list, method_list_size(env));
    int has_exception = 0;
    for (int i = 0; i < size && has_exception == 0; i++) {
        jobject element = (*env)->CallObjectMethod(env, java_list, method_get, i);
        // Check circular refs
        if (visit_or_circular_ref_error(env, context, visited_set, element)) {
            (*env)->DeleteLocalRef(env, element);
            has_exception = 1;
            break;
        }
        JSValue js_element = jobject_to_js_value(env, context, visited_set, element);
        if (!JS_IsException(js_element)) {
            JS_SetPropertyUint32(context, js_array, i, js_element);
        } else {
            has_exception = 1;
        }
        (*env)->DeleteLocalRef(env, element);
    }

    if (delete_global_visited_ref) {
        (*env)->DeleteGlobalRef(env, visited_set);
    }

    if (has_exception) {
        JS_FreeValue(context, js_array);
        return JS_EXCEPTION;
    } else {
        return js_array;
    }
}

JSValue new_js_object_from_constructor(JSContext *context, const char *constructor,
                                       int argc, JSValue *argv) {
    JSValue result;

    JSValue global_this = JS_GetGlobalObject(context);
    JSValue js_constructor = JS_GetPropertyStr(context, global_this, constructor);
    if (JS_IsUndefined(js_constructor)) {
        char message[100];
        sprintf(message, "JS constructor '%s' not found.", constructor);
        JS_Throw(context, new_js_error(context, "TypeMappingError", message, 0, NULL));
        result = JS_EXCEPTION;
    } else {
        result = JS_CallConstructor(context, js_constructor, argc, argv);
    }

    JS_FreeValue(context, js_constructor);
    JS_FreeValue(context, global_this);

    return result;
}

JSValue java_set_to_js_set(JNIEnv *env, JSContext *context,
                           jobject visited_set, jobject java_set) {
    int delete_global_visited_ref = 0;
    if (visited_set == NULL) {
        jobject visited = (*env)->NewObject(env, cls_hash_set(env), method_hash_set_init(env));
        visited_set = (*env)->NewGlobalRef(env, visited);
        (*env)->DeleteLocalRef(env, visited);
        delete_global_visited_ref = 1;
    }
    visit_first(env, visited_set, java_set);

    jobject iterator = (*env)->CallObjectMethod(env, java_set, method_set_iterator(env));

    jmethodID method_has_next = method_iterator_has_next(env);
    jmethodID method_next = method_iterator_next(env);

    JSValue js_array = JS_NewArray(context);
    uint32_t index = 0;

    while ((*env)->CallBooleanMethod(env, iterator, method_has_next)) {
        jobject key = (*env)->CallObjectMethod(env, iterator, method_next);
        // Check circular refs
        if (visit_or_circular_ref_error(env, context, visited_set, key)) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }
        JSValue item = jobject_to_js_value(env, context, visited_set, key);
        if (JS_IsException(item)) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }
        JS_SetPropertyUint32(context, js_array, index, item);
        (*env)->DeleteLocalRef(env, key);
        index++;
    }

    (*env)->DeleteLocalRef(env, iterator);

    if (delete_global_visited_ref) {
        (*env)->DeleteGlobalRef(env, visited_set);
    }

    int argc = 1;
    JSValue argv[] = {js_array};
    JSValue result = new_js_object_from_constructor(context, "Set", argc, argv);

    JS_FreeValue(context, js_array);

    return result;
}

JSValue java_map_to_js_map(JNIEnv *env, JSContext *context,
                           jobject visited_set, jobject java_map) {
    int delete_global_visited_ref = 0;
    if (visited_set == NULL) {
        jobject visited = (*env)->NewObject(env, cls_hash_set(env), method_hash_set_init(env));
        visited_set = (*env)->NewGlobalRef(env, visited);
        (*env)->DeleteLocalRef(env, visited);
        delete_global_visited_ref = 1;
    }
    visit_first(env, visited_set, java_map);

    jobject entry_set = (*env)->CallObjectMethod(env, java_map, method_map_entry_set(env));
    jobject iterator = (*env)->CallObjectMethod(env, entry_set, method_set_iterator(env));

    jmethodID method_has_next = method_iterator_has_next(env);
    jmethodID method_next = method_iterator_next(env);

    jmethodID method_get_key = method_map_entry_get_key(env);
    jmethodID method_get_val = method_map_entry_get_value(env);

    JSValue js_array = JS_NewArray(context);
    uint32_t index = 0;

    while ((*env)->CallBooleanMethod(env, iterator, method_has_next)) {
        jobject entry = (*env)->CallObjectMethod(env, iterator, method_next);
        jobject key = (*env)->CallObjectMethod(env, entry, method_get_key);

        // Check circular refs
        if (visit_or_circular_ref_error(env, context, visited_set, key)) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }

        JSValue js_key = jobject_to_js_value(env, context, visited_set, key);
        if (JS_IsException(js_key)) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }

        jobject value = (*env)->CallObjectMethod(env, entry, method_get_val);

        // Check circular refs
        if (visit_or_circular_ref_error(env, context, visited_set, value)) {
            JS_FreeValue(context, js_key);
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, value);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }

        JSValue js_value = jobject_to_js_value(env, context, visited_set, value);
        if (JS_IsException(js_value)) {
            JS_FreeValue(context, js_key);
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, value);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }

        JSValue js_entry = JS_NewArray(context);
        JS_SetPropertyUint32(context, js_entry, 0, js_key);
        JS_SetPropertyUint32(context, js_entry, 1, js_value);

        JS_SetPropertyUint32(context, js_array, index, js_entry);

        (*env)->DeleteLocalRef(env, entry);
        (*env)->DeleteLocalRef(env, key);
        (*env)->DeleteLocalRef(env, value);

        index++;
    }

    (*env)->DeleteLocalRef(env, iterator);
    (*env)->DeleteLocalRef(env, entry_set);

    if (delete_global_visited_ref) {
        (*env)->DeleteGlobalRef(env, visited_set);
    }

    int argc = 1;
    JSValue argv[] = {js_array};
    JSValue result = new_js_object_from_constructor(context, "Map", argc, argv);

    JS_FreeValue(context, js_array);

    return result;
}

static int append_stack_frame(char **buf, size_t *len, size_t *cap,
                              const char *data, size_t data_len) {
    size_t sep_len = *len > 0 ? 1 : 0;
    if (data_len > SIZE_MAX - *len - sep_len - 1) {
        return 0;
    }
    size_t needed = *len + sep_len + data_len + 1;
    if (needed > *cap) {
        size_t new_cap = *cap == 0 ? 256 : *cap;
        while (new_cap < needed) {
            if (new_cap > SIZE_MAX / 2) {
                new_cap = needed;
                break;
            }
            new_cap *= 2;
        }
        char *resized = realloc(*buf, new_cap);
        if (resized == NULL) {
            return 0;
        }
        *buf = resized;
        *cap = new_cap;
    }

    if (sep_len > 0) {
        (*buf)[(*len)++] = '\n';
    }
    memcpy(*buf + *len, data, data_len);
    *len += data_len;
    (*buf)[*len] = '\0';
    return 1;
}

static char *java_throwable_stack_trace_to_utf8(JNIEnv *env, jthrowable throwable,
                                                size_t *out_len) {
    *out_len = 0;

    jmethodID get_stack_trace = method_throwable_get_stack_trace(env);
    jobjectArray j_stack_trace = (jobjectArray) (*env)->CallObjectMethod(env, throwable,
                                                                         get_stack_trace);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        if (j_stack_trace != NULL) {
            (*env)->DeleteLocalRef(env, j_stack_trace);
        }
        return NULL;
    }
    if (j_stack_trace == NULL) {
        return NULL;
    }

    jsize line_count = (*env)->GetArrayLength(env, j_stack_trace);
    if (line_count <= 0) {
        (*env)->DeleteLocalRef(env, j_stack_trace);
        return NULL;
    }

    jmethodID to_string = method_object_to_string(env);
    char *stack_buf = NULL;
    size_t stack_len = 0;
    size_t stack_cap = 0;
    int stack_ok = 1;

    for (jsize i = 0; i < line_count; i++) {
        jobject element = (*env)->GetObjectArrayElement(env, j_stack_trace, i);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            if (element != NULL) {
                (*env)->DeleteLocalRef(env, element);
            }
            stack_ok = 0;
            break;
        }
        if (element == NULL) {
            continue;
        }

        jstring j_string = (jstring) (*env)->CallObjectMethod(env, element, to_string);
        (*env)->DeleteLocalRef(env, element);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            if (j_string != NULL) {
                (*env)->DeleteLocalRef(env, j_string);
            }
            stack_ok = 0;
            break;
        }
        if (j_string == NULL) {
            continue;
        }

        JniUtf8String utf8;
        if (!jni_string_to_utf8(env, j_string, &utf8)) {
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            }
            (*env)->DeleteLocalRef(env, j_string);
            stack_ok = 0;
            break;
        }
        (*env)->DeleteLocalRef(env, j_string);

        int appended = append_stack_frame(&stack_buf, &stack_len, &stack_cap,
                                          utf8.data, utf8.length);
        jni_utf8_string_release(&utf8);
        if (!appended) {
            stack_ok = 0;
            break;
        }
    }

    (*env)->DeleteLocalRef(env, j_stack_trace);

    if (!stack_ok || stack_len == 0) {
        free(stack_buf);
        return NULL;
    }
    *out_len = stack_len;
    return stack_buf;
}

static void set_js_error_stack(JNIEnv *env, JSContext *context, JSValue error,
                               jthrowable throwable) {
    size_t stack_len = 0;
    char *stack_buf = java_throwable_stack_trace_to_utf8(env, throwable, &stack_len);
    if (stack_buf == NULL) {
        return;
    }

    JSValue js_stack = JS_NewStringLen(context, stack_buf, stack_len);
    free(stack_buf);

    if (JS_IsException(js_stack)) {
        JS_FreeValue(context, JS_GetException(context));
    } else if (JS_DefinePropertyValueStr(context, error, "stack", js_stack,
                                         JS_PROP_C_W_E) < 0) {
        JS_FreeValue(context, JS_GetException(context));
    }
}

JSValue java_throwable_to_js_error(JNIEnv *env, JSContext *context, jthrowable throwable) {
    JSValue error = JS_NewError(context);

    jclass exceptionClass = (*env)->GetObjectClass(env, throwable);

    // Get class js_name
    jstring j_cls_name = (jstring) (*env)->CallObjectMethod(env, exceptionClass,
                                                            method_class_get_name(env));
    (*env)->DeleteLocalRef(env, exceptionClass);
    // Set error name
    JSValue js_name = java_string_to_js_string(env, context, j_cls_name);
    JS_SetPropertyStr(context, error, "name", js_name);
    (*env)->DeleteLocalRef(env, j_cls_name);

    // Get message
    jstring j_message = (jstring) (*env)->CallObjectMethod(env, throwable,
                                                           method_throwable_get_message(env));
    if (j_message != NULL) {
        // Set message name
        JSValue js_message = java_string_to_js_string(env, context, j_message);
        JS_SetPropertyStr(context, error, "message", js_message);
        (*env)->DeleteLocalRef(env, j_message);
    } else {
        JSValue js_message = JS_NewString(context, "");
        JS_SetPropertyStr(context, error, "message", js_message);
    }

    // Set stack trace as a newline-joined string (Error.prototype.stack requires a string)
    set_js_error_stack(env, context, error, throwable);

    return error;
}

JSValue java_map_to_js_object(JNIEnv *env, JSContext *context,
                              jobject visited_set, jobject java_map) {
    int delete_global_visited_ref = 0;
    if (visited_set == NULL) {
        jobject visited = (*env)->NewObject(env, cls_hash_set(env), method_hash_set_init(env));
        visited_set = (*env)->NewGlobalRef(env, visited);
        (*env)->DeleteLocalRef(env, visited);
        delete_global_visited_ref = 1;
    }
    visit_first(env, visited_set, java_map);

    jobject entry_set = (*env)->CallObjectMethod(env, java_map, method_map_entry_set(env));
    jobject iterator = (*env)->CallObjectMethod(env, entry_set, method_set_iterator(env));

    jclass cls_str = cls_string(env);

    jmethodID method_has_next = method_iterator_has_next(env);
    jmethodID method_next = method_iterator_next(env);

    jmethodID method_get_key = method_map_entry_get_key(env);
    jmethodID method_get_val = method_map_entry_get_value(env);

    JSValue js_object = JS_NewObject(context);

    while ((*env)->CallBooleanMethod(env, iterator, method_has_next)) {
        jobject entry = (*env)->CallObjectMethod(env, iterator, method_next);

        jobject key = (*env)->CallObjectMethod(env, entry, method_get_key);

        // Check circular refs
        if (visit_or_circular_ref_error(env, context, visited_set, key)) {
            JS_FreeValue(context, js_object);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }

        // Check key type
        if ((*env)->IsInstanceOf(env, key, cls_str) == JNI_FALSE) {
            JS_FreeValue(context, js_object);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            const char *message = "Cannot convert java map to js value: "
                                  "only string keys are supported.";
            JS_Throw(context, new_js_error(context, "TypeMappingError", message, 0, NULL));
            return JS_EXCEPTION;
        }
        JniUtf8String str_key;
        if (!jni_string_to_utf8(env, (jstring) key, &str_key)) {
            JS_FreeValue(context, js_object);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }

        jobject value = (*env)->CallObjectMethod(env, entry, method_get_val);

        // Check circular refs
        if (visit_or_circular_ref_error(env, context, visited_set, value)) {
            JS_FreeValue(context, js_object);
            jni_utf8_string_release(&str_key);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, value);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return JS_EXCEPTION;
        }

        JSAtom js_key = JS_NewAtomLen(context, str_key.data, str_key.length);
        JSValue js_value = jobject_to_js_value(env, context, visited_set, value);
        if (JS_IsException(js_value)) {
            JS_FreeAtom(context, js_key);
            JS_FreeValue(context, js_object);
            jni_utf8_string_release(&str_key);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, value);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            if (delete_global_visited_ref) {
                (*env)->DeleteGlobalRef(env, visited_set);
            }
            return js_value;
        }
        JS_SetProperty(context, js_object, js_key, js_value);
        JS_FreeAtom(context, js_key);

        jni_utf8_string_release(&str_key);
        (*env)->DeleteLocalRef(env, entry);
        (*env)->DeleteLocalRef(env, key);
        (*env)->DeleteLocalRef(env, value);
    }

    (*env)->DeleteLocalRef(env, iterator);
    (*env)->DeleteLocalRef(env, entry_set);

    if (delete_global_visited_ref) {
        (*env)->DeleteGlobalRef(env, visited_set);
    }

    return js_object;
}

void js_free_array_buffer(JSRuntime *runtime, void *opaque, void *ptr) {
    free(ptr);
}

JSValue byte_array_to_js_byte_array(JNIEnv *env, JSContext *context, jobject value,
                                    const char *array_constructor_name) {
    size_t size = (*env)->GetArrayLength(env, value);
    jbyte *bytes = (*env)->GetByteArrayElements(env, value, NULL);
    if (bytes == NULL) {
        return JS_EXCEPTION;
    }
    size_t alloc_size = size > 0 ? size : 1;
    uint8_t *c_buffer = malloc(alloc_size);
    if (c_buffer == NULL) {
        (*env)->ReleaseByteArrayElements(env, value, bytes, JNI_ABORT);
        return JS_ThrowOutOfMemory(context);
    }
    if (size > 0) {
        memcpy(c_buffer, bytes, size);
    }
    (*env)->ReleaseByteArrayElements(env, value, bytes, JNI_ABORT);
    JSValue array_buffer = JS_NewArrayBuffer(context, c_buffer, size,
                                             js_free_array_buffer, NULL, 0);
    if (JS_IsException(array_buffer)) {
        free(c_buffer);
        return JS_EXCEPTION;
    }
    int argc = 1;
    JSValue argv[1] = {array_buffer};
    JSValue result = new_js_object_from_constructor(context, array_constructor_name,
                                                    argc, argv);
    JS_FreeValue(context, array_buffer);
    return result;
}

JSValue byte_array_to_js_int8array(JNIEnv *env, JSContext *context, jobject value) {
    return byte_array_to_js_byte_array(env, context, value, "Int8Array");
}

JSValue kt_ubyte_array_to_js_uint8array(JNIEnv *env, JSContext *context, jobject value) {
    jobject storage = (*env)->GetObjectField(env, value, field_ubyte_array_storage(env));
    JSValue result = byte_array_to_js_byte_array(env, context, storage, "Uint8Array");
    (*env)->DeleteLocalRef(env, storage);
    return result;
}

JSValue jobject_to_js_value(JNIEnv *env, JSContext *context, jobject visited_set, jobject value) {
    if (value == NULL) {
        return JS_NULL;
    }

    jclass cls = (*env)->GetObjectClass(env, value);
    if (cls == NULL) {
        return JS_EXCEPTION;
    }

    // Fast path for final classes ordered by frequency, using pointer equality via IsSameObject.
    if (has_cls_unit() && (*env)->IsSameObject(env, cls, cls_unit(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return JS_UNDEFINED;
    }
    if ((*env)->IsSameObject(env, cls, cls_string(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return java_string_to_js_string(env, context, (jstring) value);
    }
    if ((*env)->IsSameObject(env, cls, cls_integer(env))) {
        (*env)->DeleteLocalRef(env, cls);
        jint unboxed = (*env)->CallIntMethod(env, value, method_integer_int_value(env));
        return JS_NewInt32(context, unboxed);
    }
    if ((*env)->IsSameObject(env, cls, cls_long(env))) {
        (*env)->DeleteLocalRef(env, cls);
        jlong unboxed = (*env)->CallLongMethod(env, value, method_long_long_value(env));
        return JS_NewInt64(context, unboxed);
    }
    if ((*env)->IsSameObject(env, cls, cls_double(env))) {
        (*env)->DeleteLocalRef(env, cls);
        jdouble unboxed = (*env)->CallDoubleMethod(env, value, method_double_double_value(env));
        return JS_NewFloat64(context, unboxed);
    }
    if ((*env)->IsSameObject(env, cls, cls_boolean(env))) {
        (*env)->DeleteLocalRef(env, cls);
        jboolean unboxed = (*env)->CallBooleanMethod(env, value, method_boolean_boolean_value(env));
        return unboxed == JNI_TRUE ? JS_TRUE : JS_FALSE;
    }
    if ((*env)->IsSameObject(env, cls, cls_float(env))) {
        (*env)->DeleteLocalRef(env, cls);
        jfloat unboxed = (*env)->CallFloatMethod(env, value, method_float_float_value(env));
        return JS_NewFloat64(context, unboxed);
    }
    if ((*env)->IsSameObject(env, cls, cls_byte(env))) {
        (*env)->DeleteLocalRef(env, cls);
        jbyte unboxed = (*env)->CallByteMethod(env, value, method_byte_byte_value(env));
        return JS_NewInt32(context, unboxed);
    }
    if ((*env)->IsSameObject(env, cls, cls_short(env))) {
        (*env)->DeleteLocalRef(env, cls);
        jshort unboxed = (*env)->CallShortMethod(env, value, method_short_short_value(env));
        return JS_NewInt32(context, unboxed);
    }
    if ((*env)->IsSameObject(env, cls, cls_js_object(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return java_map_to_js_object(env, context, visited_set, value);
    }
    if (has_cls_ubyte_array() && (*env)->IsSameObject(env, cls, cls_ubyte_array(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return kt_ubyte_array_to_js_uint8array(env, context, value);
    }

    // Interface and superclass checks.
    if ((*env)->IsAssignableFrom(env, cls, cls_list(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return java_list_to_js_array(env, context, visited_set, value);
    }
    if ((*env)->IsAssignableFrom(env, cls, cls_map(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return java_map_to_js_map(env, context, visited_set, value);
    }
    if ((*env)->IsAssignableFrom(env, cls, cls_set(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return java_set_to_js_set(env, context, visited_set, value);
    }
    if ((*env)->IsAssignableFrom(env, cls, cls_throwable(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return java_throwable_to_js_error(env, context, (jthrowable) value);
    }

    jstring j_cls_name = (jstring) (*env)->CallObjectMethod(env, cls, method_class_get_name(env));
    (*env)->DeleteLocalRef(env, cls);
    JniUtf8String cls_name;
    if (!jni_string_to_utf8(env, j_cls_name, &cls_name)) {
        (*env)->DeleteLocalRef(env, j_cls_name);
        return JS_EXCEPTION;
    }
    (*env)->DeleteLocalRef(env, j_cls_name);

    JSValue result;

    // Try by the class name (primitive/object arrays and fallback error).
    if (strcmp("[B", cls_name.data) == 0) {
        jni_utf8_string_release(&cls_name);
        return byte_array_to_js_int8array(env, context, value);
    } else if (strcmp("[Z", cls_name.data) == 0) {
        // boolean array
        int size = (*env)->GetArrayLength(env, value);
        jboolean *arr = (*env)->GetBooleanArrayElements(env, value, NULL);
        JSValue js_array = JS_NewArray(context);
        for (uint32_t i = 0; i < size; i++) {
            JSValue js_element = JS_NewBool(context, arr[i] == JNI_TRUE);
            JS_SetPropertyUint32(context, js_array, i, js_element);
        }
        result = js_array;
        (*env)->ReleaseBooleanArrayElements(env, value, arr, JNI_ABORT);
    } else if (strcmp("[I", cls_name.data) == 0) {
        // int array
        int size = (*env)->GetArrayLength(env, value);
        jint *arr = (*env)->GetIntArrayElements(env, value, NULL);
        JSValue js_array = JS_NewArray(context);
        for (uint32_t i = 0; i < size; i++) {
            JSValue js_element = JS_NewInt32(context, arr[i]);
            JS_SetPropertyUint32(context, js_array, i, js_element);
        }
        result = js_array;
        (*env)->ReleaseIntArrayElements(env, value, arr, JNI_ABORT);
    } else if (strcmp("[J", cls_name.data) == 0) {
        // long array
        int size = (*env)->GetArrayLength(env, value);
        jlong *arr = (*env)->GetLongArrayElements(env, value, NULL);
        JSValue js_array = JS_NewArray(context);
        for (uint32_t i = 0; i < size; i++) {
            JSValue js_element = JS_NewInt64(context, arr[i]);
            JS_SetPropertyUint32(context, js_array, i, js_element);
        }
        result = js_array;
        (*env)->ReleaseLongArrayElements(env, value, arr, JNI_ABORT);
    } else if (strcmp("[F", cls_name.data) == 0) {
        // float array
        int size = (*env)->GetArrayLength(env, value);
        jfloat *arr = (*env)->GetFloatArrayElements(env, value, NULL);
        JSValue js_array = JS_NewArray(context);
        for (uint32_t i = 0; i < size; i++) {
            JSValue js_element = JS_NewFloat64(context, arr[i]);
            JS_SetPropertyUint32(context, js_array, i, js_element);
        }
        result = js_array;
        (*env)->ReleaseFloatArrayElements(env, value, arr, JNI_ABORT);
    } else if (strcmp("[D", cls_name.data) == 0) {
        // double array
        int size = (*env)->GetArrayLength(env, value);
        jdouble *arr = (*env)->GetDoubleArrayElements(env, value, NULL);
        JSValue js_array = JS_NewArray(context);
        for (uint32_t i = 0; i < size; i++) {
            JSValue js_element = JS_NewFloat64(context, arr[i]);
            JS_SetPropertyUint32(context, js_array, i, js_element);
        }
        result = js_array;
        (*env)->ReleaseDoubleArrayElements(env, value, arr, JNI_ABORT);
    } else if ('[' == cls_name.data[0]) {
        // Object array
        jni_utf8_string_release(&cls_name);
        int size = (*env)->GetArrayLength(env, value);
        JSValue js_array = JS_NewArray(context);
        int has_exception = 0;
        for (uint32_t i = 0; i < size; i++) {
            jobject element = (*env)->GetObjectArrayElement(env, value, i);
            // Check circular refs
            if ((*env)->IsSameObject(env, value, element)) {
                JS_FreeValue(context, js_array);
                (*env)->DeleteLocalRef(env, element);
                throw_circular_ref_error(context);
                has_exception = 1;
                break;
            }
            JSValue js_element = jobject_to_js_value(env, context, visited_set, element);
            if (JS_IsException(js_element)) {
                JS_FreeValue(context, js_array);
                (*env)->DeleteLocalRef(env, element);
                has_exception = 1;
                break;
            }
            JS_SetPropertyUint32(context, js_array, i, js_element);
            (*env)->DeleteLocalRef(env, element);
        }
        return has_exception ? JS_EXCEPTION : js_array;
    } else {
        JS_ThrowTypeError(context, "Cannot convert java type '%s' to a js value.", cls_name.data);
        result = JS_EXCEPTION;
    }

    jni_utf8_string_release(&cls_name);
    return result;
}
