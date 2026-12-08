#include <stdint.h>
#include <stdio.h>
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

/** How deep containers may be nested in each other. Every level takes stack of the thread. */
#define MAX_CONTAINER_DEPTH 128

/**
 * The containers (lists, sets, maps, objects, arrays) whose conversion is under way on this
 * thread, the outermost first. A value that is found in here contains itself.
 *
 * It is the containers under way that are kept, and not every container that was seen. A value
 * that is used in two places of an answer does not contain itself. And they are compared as
 * objects, not by their identity hash codes: two objects can have the same one, and in an answer
 * of tens of thousands of containers two of them usually do.
 */
static __thread jobject container_path[MAX_CONTAINER_DEPTH];
static __thread int container_depth = 0;

/**
 * Where in the path the value under way begins. A Set and a Map are made by calling their global
 * constructors, which a script can have replaced with a function of its own, and that function
 * can call a host function. What it returns is converted while the Set or Map is still on the
 * path, and is a value of its own: a container of the outer value that is in it does not contain
 * itself. The depth is counted over all of them, because the stack is used by all of them.
 */
static __thread int container_start = 0;

/** Puts a container on the path. Says no, with an error thrown, when the path is full. */
static int enter_container(JSContext *context, jobject container) {
    if (container_depth >= MAX_CONTAINER_DEPTH) {
        JS_ThrowRangeError(context, "The value is nested more than %d levels deep.",
                           MAX_CONTAINER_DEPTH);
        return 0;
    }
    container_path[container_depth++] = container;
    return 1;
}

/**
 * How often containers that were converted before may be converted again in one value: this many
 * times, or CONVERTED_AGAIN_PER_CONTAINER times for every container of the value if that is more.
 *
 * A container that is used in two places is converted twice, to two values that a script can
 * change apart. A few containers that are used in each other again and again are as many values as
 * a tree without shared parts would be, 2^30 for thirty lists that each hold the one before twice.
 */
#define MAX_CONVERTED_AGAIN 1048576
#define CONVERTED_AGAIN_PER_CONTAINER 8

/**
 * The identity hash codes of the containers of the value under way whose conversion is over: a
 * table with open addressing, 0 where a place is free. Two containers can have the same hash
 * code. One of them is then counted as converted again, which the allowance above has room for.
 */
static __thread jint *converted_hashes = NULL;
static __thread uint32_t converted_capacity = 0;
static __thread uint32_t converted_count = 0;
static __thread int64_t converted_again = 0;

static void forget_converted(void) {
    free(converted_hashes);
    converted_hashes = NULL;
    converted_capacity = 0;
    converted_count = 0;
    converted_again = 0;
}

/** Notes a hash code. Says whether it was noted before. */
static int converted_before(jint hash) {
    if (hash == 0) {
        hash = 1;
    }
    if (converted_count * 2 >= converted_capacity) {
        uint32_t capacity = converted_capacity == 0 ? 64 : converted_capacity * 2;
        jint *hashes = calloc(capacity, sizeof(jint));
        // Without memory for a larger table the one there is goes on being used
        if (hashes != NULL) {
            for (uint32_t i = 0; i < converted_capacity; i++) {
                jint moved = converted_hashes[i];
                if (moved != 0) {
                    uint32_t at = ((uint32_t) moved * 2654435761u) & (capacity - 1);
                    while (hashes[at] != 0) {
                        at = (at + 1) & (capacity - 1);
                    }
                    hashes[at] = moved;
                }
            }
            free(converted_hashes);
            converted_hashes = hashes;
            converted_capacity = capacity;
        }
    }
    if (converted_capacity == 0) {
        // No table at all: the value is converted as if nothing in it were used twice
        return 0;
    }
    uint32_t at = ((uint32_t) hash * 2654435761u) & (converted_capacity - 1);
    while (converted_hashes[at] != 0) {
        if (converted_hashes[at] == hash) {
            return 1;
        }
        at = (at + 1) & (converted_capacity - 1);
    }
    if (converted_count + 1 >= converted_capacity) {
        // The table could not grow and has one free place left, which ends the search above.
        // Not noted: a container that is in the table is still found there
        return 0;
    }
    converted_hashes[at] = hash;
    converted_count++;
    return 0;
}

/**
 * Takes the innermost container off the path, and hands on what it was converted to: or an error,
 * when containers that were converted before have been converted again too often.
 */
static JSValue leave_container(JNIEnv *env, JSContext *context, JSValue converted) {
    container_depth--;
    if (container_depth == 0) {
        // The outermost container: the value is over
        forget_converted();
        return converted;
    }
    if (JS_IsException(converted)) {
        return converted;
    }
    jint hash = (*env)->CallStaticIntMethod(env, cls_system(env),
                                            method_system_identity_hash_code(env),
                                            container_path[container_depth]);
    if (converted_before(hash)) {
        converted_again++;
        if (converted_again > MAX_CONVERTED_AGAIN &&
            converted_again > CONVERTED_AGAIN_PER_CONTAINER * (int64_t) converted_count) {
            JS_FreeValue(context, converted);
            JS_ThrowRangeError(context,
                               "The value uses the same lists, sets, maps or arrays in too many "
                               "places to be converted: they were converted again %lld times.",
                               (long long) converted_again);
            return JS_EXCEPTION;
        }
    }
    return converted;
}

int visit_or_circular_ref_error(JNIEnv *env, JSContext *context,
                                jobject visited_set, jobject current) {
    if (current == NULL) {
        return 0;
    }
    for (int i = container_start; i < container_depth; i++) {
        if ((*env)->IsSameObject(env, container_path[i], current)) {
            throw_circular_ref_error(context);
            return 1;
        }
    }
    return 0;
}

JSValue java_list_to_js_array(JNIEnv *env, JSContext *context,
                              jobject visited_set, jobject java_list) {
    JSValue js_array = JS_NewArray(context);
    if (JS_IsException(js_array)) {
        return JS_EXCEPTION;
    }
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
        // The engine frees the element when it cannot set it, and leaves its error
        if (JS_IsException(js_element) ||
            JS_SetPropertyUint32(context, js_array, i, js_element) < 0) {
            has_exception = 1;
        }
        (*env)->DeleteLocalRef(env, element);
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
        // What a host function returns while the constructor runs is a value of its own
        int outer_start = container_start;
        container_start = container_depth;
        result = JS_CallConstructor(context, js_constructor, argc, argv);
        container_start = outer_start;
    }

    JS_FreeValue(context, js_constructor);
    JS_FreeValue(context, global_this);

    return result;
}

JSValue java_set_to_js_set(JNIEnv *env, JSContext *context,
                           jobject visited_set, jobject java_set) {
    jobject iterator = (*env)->CallObjectMethod(env, java_set, method_set_iterator(env));

    jmethodID method_has_next = method_iterator_has_next(env);
    jmethodID method_next = method_iterator_next(env);

    JSValue js_array = JS_NewArray(context);
    if (JS_IsException(js_array)) {
        (*env)->DeleteLocalRef(env, iterator);
        return JS_EXCEPTION;
    }
    uint32_t index = 0;

    while ((*env)->CallBooleanMethod(env, iterator, method_has_next)) {
        jobject key = (*env)->CallObjectMethod(env, iterator, method_next);
        // Check circular refs
        if (visit_or_circular_ref_error(env, context, visited_set, key)) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            return JS_EXCEPTION;
        }
        JSValue item = jobject_to_js_value(env, context, visited_set, key);
        if (JS_IsException(item)) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            return JS_EXCEPTION;
        }
        if (JS_SetPropertyUint32(context, js_array, index, item) < 0) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            return JS_EXCEPTION;
        }
        (*env)->DeleteLocalRef(env, key);
        index++;
    }

    (*env)->DeleteLocalRef(env, iterator);

    int argc = 1;
    JSValue argv[] = {js_array};
    JSValue result = new_js_object_from_constructor(context, "Set", argc, argv);

    JS_FreeValue(context, js_array);

    return result;
}

JSValue java_map_to_js_map(JNIEnv *env, JSContext *context,
                           jobject visited_set, jobject java_map) {
    jobject entry_set = (*env)->CallObjectMethod(env, java_map, method_map_entry_set(env));
    jobject iterator = (*env)->CallObjectMethod(env, entry_set, method_set_iterator(env));

    jmethodID method_has_next = method_iterator_has_next(env);
    jmethodID method_next = method_iterator_next(env);

    jmethodID method_get_key = method_map_entry_get_key(env);
    jmethodID method_get_val = method_map_entry_get_value(env);

    JSValue js_array = JS_NewArray(context);
    if (JS_IsException(js_array)) {
        (*env)->DeleteLocalRef(env, iterator);
        (*env)->DeleteLocalRef(env, entry_set);
        return JS_EXCEPTION;
    }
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
            return JS_EXCEPTION;
        }

        JSValue js_key = jobject_to_js_value(env, context, visited_set, key);
        if (JS_IsException(js_key)) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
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
            return JS_EXCEPTION;
        }

        JSValue js_entry = JS_NewArray(context);
        int entry_failed = JS_IsException(js_entry);
        if (entry_failed) {
            JS_FreeValue(context, js_key);
            JS_FreeValue(context, js_value);
        } else {
            // The engine frees what it is given to set, also when it fails. The value is not
            // set when the key could not be: a script can have given Array.prototype setters,
            // and the error of the second would take the place of the first
            entry_failed = JS_SetPropertyUint32(context, js_entry, 0, js_key) < 0;
            if (entry_failed) {
                JS_FreeValue(context, js_value);
            } else {
                entry_failed = JS_SetPropertyUint32(context, js_entry, 1, js_value) < 0;
            }
            if (entry_failed) {
                JS_FreeValue(context, js_entry);
            } else {
                entry_failed = JS_SetPropertyUint32(context, js_array, index, js_entry) < 0;
            }
        }
        if (entry_failed) {
            JS_FreeValue(context, js_array);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, value);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            return JS_EXCEPTION;
        }

        (*env)->DeleteLocalRef(env, entry);
        (*env)->DeleteLocalRef(env, key);
        (*env)->DeleteLocalRef(env, value);

        index++;
    }

    (*env)->DeleteLocalRef(env, iterator);
    (*env)->DeleteLocalRef(env, entry_set);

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

/** How much of a message is kept when all of it does not fit in the memory of the runtime. */
#define MESSAGE_KEPT 200

/**
 * Sets a property of an error that is being made. Takes the value. A value or a property the
 * engine has no memory for is left out, and its error with it: the error being made is passed.
 */
static void set_or_leave_out(JSContext *context, JSValue error, const char *name, JSValue value) {
    if (JS_IsException(value) || JS_SetPropertyStr(context, error, name, value) < 0) {
        JS_FreeValue(context, JS_GetException(context));
    }
}

JSValue java_throwable_to_js_error(JNIEnv *env, JSContext *context, jthrowable throwable) {
    JSValue error = JS_NewError(context);
    if (JS_IsException(error)) {
        // No memory for an error object. The error of the engine is pending and is the caller's:
        // nothing is set on what is no object, and nothing below may take the pending error away
        return error;
    }

    jclass exceptionClass = (*env)->GetObjectClass(env, throwable);

    // Get class js_name
    jstring j_cls_name = (jstring) (*env)->CallObjectMethod(env, exceptionClass,
                                                            method_class_get_name(env));
    (*env)->DeleteLocalRef(env, exceptionClass);
    // Set error name
    set_or_leave_out(context, error, "name", java_string_to_js_string(env, context, j_cls_name));
    (*env)->DeleteLocalRef(env, j_cls_name);

    // Get message
    jstring j_message = (jstring) (*env)->CallObjectMethod(env, throwable,
                                                           method_throwable_get_message(env));
    if (j_message != NULL) {
        // Set message name
        JniUtf8String utf8;
        if (jni_string_to_utf8(env, j_message, &utf8)) {
            JSValue js_message = JS_NewStringLen(context, utf8.data, utf8.length);
            if (JS_IsException(js_message)) {
                // The message does not fit in the memory the runtime may use. The error is passed
                // all the same, with the beginning of its message: an error that cannot be passed
                // leaves the call it was to reject pending, and its script waiting
                JS_FreeValue(context, JS_GetException(context));
                size_t kept = utf8.length < MESSAGE_KEPT ? utf8.length : MESSAGE_KEPT;
                // Not in the middle of a character
                while (kept > 0 && kept < utf8.length &&
                       ((unsigned char) utf8.data[kept] & 0xC0) == 0x80) {
                    kept--;
                }
                // Copied by its length: the message may have zero characters in it
                char shortened[MESSAGE_KEPT + 128];
                memcpy(shortened, utf8.data, kept);
                int note = snprintf(shortened + kept, sizeof(shortened) - kept,
                                    "... (the message of %llu bytes did not fit in the memory of "
                                    "the runtime)", (unsigned long long) utf8.length);
                js_message = JS_NewStringLen(context, shortened, kept + (size_t) note);
            }
            jni_utf8_string_release(&utf8);
            set_or_leave_out(context, error, "message", js_message);
        }
        (*env)->DeleteLocalRef(env, j_message);
    } else {
        set_or_leave_out(context, error, "message", JS_NewString(context, ""));
    }

    // Set stack trace as a newline-joined string (Error.prototype.stack requires a string)
    set_js_error_stack(env, context, error, throwable);

    return error;
}

JSValue java_map_to_js_object(JNIEnv *env, JSContext *context,
                              jobject visited_set, jobject java_map) {
    jobject entry_set = (*env)->CallObjectMethod(env, java_map, method_map_entry_set(env));
    jobject iterator = (*env)->CallObjectMethod(env, entry_set, method_set_iterator(env));

    jclass cls_str = cls_string(env);

    jmethodID method_has_next = method_iterator_has_next(env);
    jmethodID method_next = method_iterator_next(env);

    jmethodID method_get_key = method_map_entry_get_key(env);
    jmethodID method_get_val = method_map_entry_get_value(env);

    JSValue js_object = JS_NewObject(context);
    if (JS_IsException(js_object)) {
        (*env)->DeleteLocalRef(env, iterator);
        (*env)->DeleteLocalRef(env, entry_set);
        return JS_EXCEPTION;
    }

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
            return JS_EXCEPTION;
        }

        // Check key type
        if ((*env)->IsInstanceOf(env, key, cls_str) == JNI_FALSE) {
            JS_FreeValue(context, js_object);
            (*env)->DeleteLocalRef(env, entry);
            (*env)->DeleteLocalRef(env, key);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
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
            return js_value;
        }
        int set = JS_SetProperty(context, js_object, js_key, js_value);
        JS_FreeAtom(context, js_key);

        jni_utf8_string_release(&str_key);
        (*env)->DeleteLocalRef(env, entry);
        (*env)->DeleteLocalRef(env, key);
        (*env)->DeleteLocalRef(env, value);
        if (set < 0) {
            JS_FreeValue(context, js_object);
            (*env)->DeleteLocalRef(env, iterator);
            (*env)->DeleteLocalRef(env, entry_set);
            return JS_EXCEPTION;
        }
    }

    (*env)->DeleteLocalRef(env, iterator);
    (*env)->DeleteLocalRef(env, entry_set);

    return js_object;
}

JSValue byte_array_to_js_byte_array(JNIEnv *env, JSContext *context, jobject value,
                                    const char *array_constructor_name) {
    size_t size = (*env)->GetArrayLength(env, value);
    jbyte *bytes = (*env)->GetByteArrayElements(env, value, NULL);
    if (bytes == NULL) {
        // The VM could not give access to the elements and has raised OutOfMemoryError.
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        return JS_ThrowOutOfMemory(context);
    }
    // The engine copies the bytes into memory of its own, so the runtime's memory limit counts
    // them and they are freed with the array buffer.
    JSValue array_buffer = JS_NewArrayBufferCopy(context, (const uint8_t *) bytes, size);
    // Nothing was written to the elements, so there is nothing to copy back.
    (*env)->ReleaseByteArrayElements(env, value, bytes, JNI_ABORT);
    if (JS_IsException(array_buffer)) {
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
        return enter_container(context, value)
               ? leave_container(env, context, java_map_to_js_object(env, context, visited_set, value))
               : JS_EXCEPTION;
    }
    if (has_cls_ubyte_array() && (*env)->IsSameObject(env, cls, cls_ubyte_array(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return kt_ubyte_array_to_js_uint8array(env, context, value);
    }

    // Interface and superclass checks.
    if ((*env)->IsAssignableFrom(env, cls, cls_list(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return enter_container(context, value)
               ? leave_container(env, context, java_list_to_js_array(env, context, visited_set, value))
               : JS_EXCEPTION;
    }
    if ((*env)->IsAssignableFrom(env, cls, cls_map(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return enter_container(context, value)
               ? leave_container(env, context, java_map_to_js_map(env, context, visited_set, value))
               : JS_EXCEPTION;
    }
    if ((*env)->IsAssignableFrom(env, cls, cls_set(env))) {
        (*env)->DeleteLocalRef(env, cls);
        return enter_container(context, value)
               ? leave_container(env, context, java_set_to_js_set(env, context, visited_set, value))
               : JS_EXCEPTION;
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
        if (JS_IsException(js_array)) {
            return JS_EXCEPTION;
        }
        int entered = enter_container(context, value);
        int has_exception = !entered;
        for (uint32_t i = 0; i < size && !has_exception; i++) {
            jobject element = (*env)->GetObjectArrayElement(env, value, i);
            // Check circular refs
            if (visit_or_circular_ref_error(env, context, visited_set, element)) {
                (*env)->DeleteLocalRef(env, element);
                has_exception = 1;
                break;
            }
            JSValue js_element = jobject_to_js_value(env, context, visited_set, element);
            if (JS_IsException(js_element) ||
                JS_SetPropertyUint32(context, js_array, i, js_element) < 0) {
                has_exception = 1;
            }
            (*env)->DeleteLocalRef(env, element);
        }
        if (has_exception) {
            JS_FreeValue(context, js_array);
            js_array = JS_EXCEPTION;
        }
        return entered ? leave_container(env, context, js_array) : js_array;
    } else {
        JS_ThrowTypeError(context, "Cannot convert java type '%s' to a js value.", cls_name.data);
        result = JS_EXCEPTION;
    }

    jni_utf8_string_release(&cls_name);
    return result;
}
