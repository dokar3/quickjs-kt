/// Generated source file
#include "jni_globals_generated.h"

// Cached classes
static jclass _cls_unit = NULL;
static jclass _cls_ubyte_array = NULL;
static jclass _cls_short = NULL;
static jclass _cls_byte = NULL;
static jclass _cls_integer = NULL;
static jclass _cls_long = NULL;
static jclass _cls_float = NULL;
static jclass _cls_double = NULL;
static jclass _cls_boolean = NULL;
static jclass _cls_string = NULL;
static jclass _cls_object = NULL;
static jclass _cls_system = NULL;
static jclass _cls_class = NULL;
static jclass _cls_throwable = NULL;
static jclass _cls_set = NULL;
static jclass _cls_iterator = NULL;
static jclass _cls_list = NULL;
static jclass _cls_array_list = NULL;
static jclass _cls_map = NULL;
static jclass _cls_map_entry = NULL;
static jclass _cls_hash_set = NULL;
static jclass _cls_linked_hash_map = NULL;
static jclass _cls_linked_hash_set = NULL;
static jclass _cls_quick_js_exception = NULL;
static jclass _cls_quick_js = NULL;
static jclass _cls_memory_usage = NULL;
static jclass _cls_js_property = NULL;
static jclass _cls_js_function = NULL;
static jclass _cls_js_object = NULL;

// Cached methods
static jmethodID _method_ubyte_array_init = NULL;
static jmethodID _method_short_short_value = NULL;
static jmethodID _method_byte_byte_value = NULL;
static jmethodID _method_integer_value_of = NULL;
static jmethodID _method_integer_int_value = NULL;
static jmethodID _method_long_value_of = NULL;
static jmethodID _method_long_long_value = NULL;
static jmethodID _method_float_float_value = NULL;
static jmethodID _method_double_value_of = NULL;
static jmethodID _method_double_double_value = NULL;
static jmethodID _method_boolean_value_of = NULL;
static jmethodID _method_boolean_boolean_value = NULL;
static jmethodID _method_object_to_string = NULL;
static jmethodID _method_system_identity_hash_code = NULL;
static jmethodID _method_class_get_name = NULL;
static jmethodID _method_class_is_array = NULL;
static jmethodID _method_throwable_get_message = NULL;
static jmethodID _method_throwable_get_stack_trace = NULL;
static jmethodID _method_set_iterator = NULL;
static jmethodID _method_set_add = NULL;
static jmethodID _method_set_contains = NULL;
static jmethodID _method_set_is_empty = NULL;
static jmethodID _method_iterator_has_next = NULL;
static jmethodID _method_iterator_next = NULL;
static jmethodID _method_list_size = NULL;
static jmethodID _method_list_get = NULL;
static jmethodID _method_list_add = NULL;
static jmethodID _method_array_list_init = NULL;
static jmethodID _method_array_list_init_with_capacity = NULL;
static jmethodID _method_map_entry_set = NULL;
static jmethodID _method_map_entry_get_key = NULL;
static jmethodID _method_map_entry_get_value = NULL;
static jmethodID _method_hash_set_init = NULL;
static jmethodID _method_linked_hash_map_init = NULL;
static jmethodID _method_linked_hash_map_put = NULL;
static jmethodID _method_linked_hash_set_init = NULL;
static jmethodID _method_linked_hash_set_add = NULL;
static jmethodID _method_quick_js_exception_init = NULL;
static jmethodID _method_quick_js_exception_init_with_stack = NULL;
static jmethodID _method_quick_js_on_call_getter = NULL;
static jmethodID _method_quick_js_on_call_setter = NULL;
static jmethodID _method_quick_js_on_call_function = NULL;
static jmethodID _method_quick_js_set_eval_exception = NULL;
static jmethodID _method_quick_js_set_unhandled_promise_rejection = NULL;
static jmethodID _method_quick_js_clear_handled_promise_rejection = NULL;
static jmethodID _method_memory_usage_init = NULL;
static jmethodID _method_js_object_init = NULL;

// Cached fields
static jfieldID _field_ubyte_array_storage = NULL;
static jfieldID _field_double_na_n = NULL;
static jfieldID _field_js_property_name = NULL;
static jfieldID _field_js_property_configurable = NULL;
static jfieldID _field_js_property_writable = NULL;
static jfieldID _field_js_property_enumerable = NULL;
static jfieldID _field_js_function_name = NULL;
static jfieldID _field_js_function_is_async = NULL;

static jclass get_or_cache_class(JNIEnv *env, jclass *slot, const char *name) {
    jclass cached = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (cached != NULL) {
        return cached;
    }
    jclass local = (*env)->FindClass(env, name);
    if (local == NULL) {
        return NULL;
    }
    jclass global_cls = (*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    if (global_cls == NULL) {
        return NULL;
    }
    jclass expected = NULL;
    if (!__atomic_compare_exchange_n(
            slot, &expected, global_cls, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        (*env)->DeleteGlobalRef(env, global_cls);
        return expected;
    }
    return global_cls;
}

static void cache_provided_class(JNIEnv *env, jclass *slot, jclass cls) {
    if (cls == NULL || __atomic_load_n(slot, __ATOMIC_ACQUIRE) != NULL) {
        return;
    }
    jclass global_cls = (*env)->NewGlobalRef(env, cls);
    if (global_cls == NULL) {
        return;
    }
    jclass expected = NULL;
    if (!__atomic_compare_exchange_n(
            slot, &expected, global_cls, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        (*env)->DeleteGlobalRef(env, global_cls);
    }
}

static jmethodID get_or_cache_method(JNIEnv *env,
                                     jmethodID *slot,
                                     jclass (*get_cls)(JNIEnv *),
                                     const char *name,
                                     const char *sig,
                                     int is_static) {
    jmethodID cached = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (cached != NULL) {
        return cached;
    }
    jclass cls = get_cls(env);
    if (cls == NULL) {
        return NULL;
    }
    jmethodID id = is_static
            ? (*env)->GetStaticMethodID(env, cls, name, sig)
            : (*env)->GetMethodID(env, cls, name, sig);
    if (id != NULL) {
        __atomic_store_n(slot, id, __ATOMIC_RELEASE);
    }
    return id;
}

static jfieldID get_or_cache_field(JNIEnv *env,
                                   jfieldID *slot,
                                   jclass (*get_cls)(JNIEnv *),
                                   const char *name,
                                   const char *sig,
                                   int is_static) {
    jfieldID cached = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (cached != NULL) {
        return cached;
    }
    jclass cls = get_cls(env);
    if (cls == NULL) {
        return NULL;
    }
    jfieldID id = is_static
            ? (*env)->GetStaticFieldID(env, cls, name, sig)
            : (*env)->GetFieldID(env, cls, name, sig);
    if (id != NULL) {
        __atomic_store_n(slot, id, __ATOMIC_RELEASE);
    }
    return id;
}

static void delete_cached_class(JNIEnv *env, jclass *slot) {
    jclass ref = __atomic_exchange_n(slot, NULL, __ATOMIC_ACQ_REL);
    if (ref != NULL) {
        (*env)->DeleteGlobalRef(env, ref);
    }
}

int has_cls_unit(void) {
    return __atomic_load_n(&_cls_unit, __ATOMIC_ACQUIRE) != NULL;
}

jclass cls_unit(JNIEnv *env) {
    jclass cached = __atomic_load_n(&_cls_unit, __ATOMIC_ACQUIRE);
    if (cached == NULL) {
        jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (cls != NULL) {
            (*env)->ThrowNew(env, cls, "Global class reference for 'kotlin/Unit' is not initialized. Ensure set_cls_unit is called.");
            (*env)->DeleteLocalRef(env, cls);
        }
        return NULL;
    }
    return cached;
}

int has_cls_ubyte_array(void) {
    return __atomic_load_n(&_cls_ubyte_array, __ATOMIC_ACQUIRE) != NULL;
}

jclass cls_ubyte_array(JNIEnv *env) {
    jclass cached = __atomic_load_n(&_cls_ubyte_array, __ATOMIC_ACQUIRE);
    if (cached == NULL) {
        jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (cls != NULL) {
            (*env)->ThrowNew(env, cls, "Global class reference for 'kotlin/UByteArray' is not initialized. Ensure set_cls_ubyte_array is called.");
            (*env)->DeleteLocalRef(env, cls);
        }
        return NULL;
    }
    return cached;
}

jclass cls_short(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_short, "java/lang/Short");
}

jclass cls_byte(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_byte, "java/lang/Byte");
}

jclass cls_integer(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_integer, "java/lang/Integer");
}

jclass cls_long(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_long, "java/lang/Long");
}

jclass cls_float(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_float, "java/lang/Float");
}

jclass cls_double(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_double, "java/lang/Double");
}

jclass cls_boolean(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_boolean, "java/lang/Boolean");
}

jclass cls_string(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_string, "java/lang/String");
}

jclass cls_object(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_object, "java/lang/Object");
}

jclass cls_system(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_system, "java/lang/System");
}

jclass cls_class(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_class, "java/lang/Class");
}

jclass cls_throwable(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_throwable, "java/lang/Throwable");
}

jclass cls_set(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_set, "java/util/Set");
}

jclass cls_iterator(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_iterator, "java/util/Iterator");
}

jclass cls_list(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_list, "java/util/List");
}

jclass cls_array_list(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_array_list, "java/util/ArrayList");
}

jclass cls_map(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_map, "java/util/Map");
}

jclass cls_map_entry(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_map_entry, "java/util/Map$Entry");
}

jclass cls_hash_set(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_hash_set, "java/util/HashSet");
}

jclass cls_linked_hash_map(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_linked_hash_map, "java/util/LinkedHashMap");
}

jclass cls_linked_hash_set(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_linked_hash_set, "java/util/LinkedHashSet");
}

jclass cls_quick_js_exception(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_quick_js_exception, "com/dokar/quickjs/QuickJsException");
}

jclass cls_quick_js(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_quick_js, "com/dokar/quickjs/QuickJs");
}

jclass cls_memory_usage(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_memory_usage, "com/dokar/quickjs/MemoryUsage");
}

jclass cls_js_property(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_js_property, "com/dokar/quickjs/binding/JsProperty");
}

jclass cls_js_function(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_js_function, "com/dokar/quickjs/binding/JsFunction");
}

jclass cls_js_object(JNIEnv *env) {
    return get_or_cache_class(env, &_cls_js_object, "com/dokar/quickjs/binding/JsObject");
}

void set_cls_unit(JNIEnv *env, jclass cls) {
    cache_provided_class(env, &_cls_unit, cls);
}

void set_cls_ubyte_array(JNIEnv *env, jclass cls) {
    cache_provided_class(env, &_cls_ubyte_array, cls);
}

jmethodID method_ubyte_array_init(JNIEnv *env) {
    return get_or_cache_method(env, &_method_ubyte_array_init, cls_ubyte_array, "<init>", "([B)V", 0);
}

jmethodID method_short_short_value(JNIEnv *env) {
    return get_or_cache_method(env, &_method_short_short_value, cls_short, "shortValue", "()S", 0);
}

jmethodID method_byte_byte_value(JNIEnv *env) {
    return get_or_cache_method(env, &_method_byte_byte_value, cls_byte, "byteValue", "()B", 0);
}

jmethodID method_integer_value_of(JNIEnv *env) {
    return get_or_cache_method(env, &_method_integer_value_of, cls_integer, "valueOf", "(I)Ljava/lang/Integer;", 1);
}

jmethodID method_integer_int_value(JNIEnv *env) {
    return get_or_cache_method(env, &_method_integer_int_value, cls_integer, "intValue", "()I", 0);
}

jmethodID method_long_value_of(JNIEnv *env) {
    return get_or_cache_method(env, &_method_long_value_of, cls_long, "valueOf", "(J)Ljava/lang/Long;", 1);
}

jmethodID method_long_long_value(JNIEnv *env) {
    return get_or_cache_method(env, &_method_long_long_value, cls_long, "longValue", "()J", 0);
}

jmethodID method_float_float_value(JNIEnv *env) {
    return get_or_cache_method(env, &_method_float_float_value, cls_float, "floatValue", "()F", 0);
}

jmethodID method_double_value_of(JNIEnv *env) {
    return get_or_cache_method(env, &_method_double_value_of, cls_double, "valueOf", "(D)Ljava/lang/Double;", 1);
}

jmethodID method_double_double_value(JNIEnv *env) {
    return get_or_cache_method(env, &_method_double_double_value, cls_double, "doubleValue", "()D", 0);
}

jmethodID method_boolean_value_of(JNIEnv *env) {
    return get_or_cache_method(env, &_method_boolean_value_of, cls_boolean, "valueOf", "(Z)Ljava/lang/Boolean;", 1);
}

jmethodID method_boolean_boolean_value(JNIEnv *env) {
    return get_or_cache_method(env, &_method_boolean_boolean_value, cls_boolean, "booleanValue", "()Z", 0);
}

jmethodID method_object_to_string(JNIEnv *env) {
    return get_or_cache_method(env, &_method_object_to_string, cls_object, "toString", "()Ljava/lang/String;", 0);
}

jmethodID method_system_identity_hash_code(JNIEnv *env) {
    return get_or_cache_method(env, &_method_system_identity_hash_code, cls_system, "identityHashCode", "(Ljava/lang/Object;)I", 1);
}

jmethodID method_class_get_name(JNIEnv *env) {
    return get_or_cache_method(env, &_method_class_get_name, cls_class, "getName", "()Ljava/lang/String;", 0);
}

jmethodID method_class_is_array(JNIEnv *env) {
    return get_or_cache_method(env, &_method_class_is_array, cls_class, "isArray", "()Z", 0);
}

jmethodID method_throwable_get_message(JNIEnv *env) {
    return get_or_cache_method(env, &_method_throwable_get_message, cls_throwable, "getMessage", "()Ljava/lang/String;", 0);
}

jmethodID method_throwable_get_stack_trace(JNIEnv *env) {
    return get_or_cache_method(env, &_method_throwable_get_stack_trace, cls_throwable, "getStackTrace", "()[Ljava/lang/StackTraceElement;", 0);
}

jmethodID method_set_iterator(JNIEnv *env) {
    return get_or_cache_method(env, &_method_set_iterator, cls_set, "iterator", "()Ljava/util/Iterator;", 0);
}

jmethodID method_set_add(JNIEnv *env) {
    return get_or_cache_method(env, &_method_set_add, cls_set, "add", "(Ljava/lang/Object;)Z", 0);
}

jmethodID method_set_contains(JNIEnv *env) {
    return get_or_cache_method(env, &_method_set_contains, cls_set, "contains", "(Ljava/lang/Object;)Z", 0);
}

jmethodID method_set_is_empty(JNIEnv *env) {
    return get_or_cache_method(env, &_method_set_is_empty, cls_set, "isEmpty", "()Z", 0);
}

jmethodID method_iterator_has_next(JNIEnv *env) {
    return get_or_cache_method(env, &_method_iterator_has_next, cls_iterator, "hasNext", "()Z", 0);
}

jmethodID method_iterator_next(JNIEnv *env) {
    return get_or_cache_method(env, &_method_iterator_next, cls_iterator, "next", "()Ljava/lang/Object;", 0);
}

jmethodID method_list_size(JNIEnv *env) {
    return get_or_cache_method(env, &_method_list_size, cls_list, "size", "()I", 0);
}

jmethodID method_list_get(JNIEnv *env) {
    return get_or_cache_method(env, &_method_list_get, cls_list, "get", "(I)Ljava/lang/Object;", 0);
}

jmethodID method_list_add(JNIEnv *env) {
    return get_or_cache_method(env, &_method_list_add, cls_list, "add", "(Ljava/lang/Object;)Z", 0);
}

jmethodID method_array_list_init(JNIEnv *env) {
    return get_or_cache_method(env, &_method_array_list_init, cls_array_list, "<init>", "()V", 0);
}

jmethodID method_array_list_init_with_capacity(JNIEnv *env) {
    return get_or_cache_method(env, &_method_array_list_init_with_capacity, cls_array_list, "<init>", "(I)V", 0);
}

jmethodID method_map_entry_set(JNIEnv *env) {
    return get_or_cache_method(env, &_method_map_entry_set, cls_map, "entrySet", "()Ljava/util/Set;", 0);
}

jmethodID method_map_entry_get_key(JNIEnv *env) {
    return get_or_cache_method(env, &_method_map_entry_get_key, cls_map_entry, "getKey", "()Ljava/lang/Object;", 0);
}

jmethodID method_map_entry_get_value(JNIEnv *env) {
    return get_or_cache_method(env, &_method_map_entry_get_value, cls_map_entry, "getValue", "()Ljava/lang/Object;", 0);
}

jmethodID method_hash_set_init(JNIEnv *env) {
    return get_or_cache_method(env, &_method_hash_set_init, cls_hash_set, "<init>", "()V", 0);
}

jmethodID method_linked_hash_map_init(JNIEnv *env) {
    return get_or_cache_method(env, &_method_linked_hash_map_init, cls_linked_hash_map, "<init>", "()V", 0);
}

jmethodID method_linked_hash_map_put(JNIEnv *env) {
    return get_or_cache_method(env, &_method_linked_hash_map_put, cls_linked_hash_map, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", 0);
}

jmethodID method_linked_hash_set_init(JNIEnv *env) {
    return get_or_cache_method(env, &_method_linked_hash_set_init, cls_linked_hash_set, "<init>", "()V", 0);
}

jmethodID method_linked_hash_set_add(JNIEnv *env) {
    return get_or_cache_method(env, &_method_linked_hash_set_add, cls_linked_hash_set, "add", "(Ljava/lang/Object;)Z", 0);
}

jmethodID method_quick_js_exception_init(JNIEnv *env) {
    return get_or_cache_method(env, &_method_quick_js_exception_init, cls_quick_js_exception, "<init>", "(Ljava/lang/String;)V", 0);
}

jmethodID method_quick_js_exception_init_with_stack(JNIEnv *env) {
    return get_or_cache_method(env, &_method_quick_js_exception_init_with_stack, cls_quick_js_exception, "<init>", "(Ljava/lang/String;Ljava/lang/String;)V", 0);
}

jmethodID method_quick_js_on_call_getter(JNIEnv *env) {
    return get_or_cache_method(env, &_method_quick_js_on_call_getter, cls_quick_js, "onCallGetter", "(JLjava/lang/String;)Ljava/lang/Object;", 0);
}

jmethodID method_quick_js_on_call_setter(JNIEnv *env) {
    return get_or_cache_method(env, &_method_quick_js_on_call_setter, cls_quick_js, "onCallSetter", "(JLjava/lang/String;Ljava/lang/Object;)V", 0);
}

jmethodID method_quick_js_on_call_function(JNIEnv *env) {
    return get_or_cache_method(env, &_method_quick_js_on_call_function, cls_quick_js, "onCallFunction", "(JLjava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;", 0);
}

jmethodID method_quick_js_set_eval_exception(JNIEnv *env) {
    return get_or_cache_method(env, &_method_quick_js_set_eval_exception, cls_quick_js, "setEvalException", "(Ljava/lang/Throwable;)V", 0);
}

jmethodID method_quick_js_set_unhandled_promise_rejection(JNIEnv *env) {
    return get_or_cache_method(env, &_method_quick_js_set_unhandled_promise_rejection, cls_quick_js, "setUnhandledPromiseRejection", "(JLjava/lang/Object;)V", 0);
}

jmethodID method_quick_js_clear_handled_promise_rejection(JNIEnv *env) {
    return get_or_cache_method(env, &_method_quick_js_clear_handled_promise_rejection, cls_quick_js, "clearHandledPromiseRejection", "(J)V", 0);
}

jmethodID method_memory_usage_init(JNIEnv *env) {
    return get_or_cache_method(env, &_method_memory_usage_init, cls_memory_usage, "<init>", "(JJJJJJJJJJJJJJJJJJJJJJJJJJ)V", 0);
}

jmethodID method_js_object_init(JNIEnv *env) {
    return get_or_cache_method(env, &_method_js_object_init, cls_js_object, "<init>", "(Ljava/util/Map;)V", 0);
}

jfieldID field_ubyte_array_storage(JNIEnv *env) {
    return get_or_cache_field(env, &_field_ubyte_array_storage, cls_ubyte_array, "storage", "[B", 0);
}

jfieldID field_double_na_n(JNIEnv *env) {
    return get_or_cache_field(env, &_field_double_na_n, cls_double, "NaN", "D", 1);
}

jfieldID field_js_property_name(JNIEnv *env) {
    return get_or_cache_field(env, &_field_js_property_name, cls_js_property, "name", "Ljava/lang/String;", 0);
}

jfieldID field_js_property_configurable(JNIEnv *env) {
    return get_or_cache_field(env, &_field_js_property_configurable, cls_js_property, "configurable", "Z", 0);
}

jfieldID field_js_property_writable(JNIEnv *env) {
    return get_or_cache_field(env, &_field_js_property_writable, cls_js_property, "writable", "Z", 0);
}

jfieldID field_js_property_enumerable(JNIEnv *env) {
    return get_or_cache_field(env, &_field_js_property_enumerable, cls_js_property, "enumerable", "Z", 0);
}

jfieldID field_js_function_name(JNIEnv *env) {
    return get_or_cache_field(env, &_field_js_function_name, cls_js_function, "name", "Ljava/lang/String;", 0);
}

jfieldID field_js_function_is_async(JNIEnv *env) {
    return get_or_cache_field(env, &_field_js_function_is_async, cls_js_function, "isAsync", "Z", 0);
}

void clear_jni_refs_cache(JNIEnv *env) {
    delete_cached_class(env, &_cls_unit);
    delete_cached_class(env, &_cls_ubyte_array);
    delete_cached_class(env, &_cls_short);
    delete_cached_class(env, &_cls_byte);
    delete_cached_class(env, &_cls_integer);
    delete_cached_class(env, &_cls_long);
    delete_cached_class(env, &_cls_float);
    delete_cached_class(env, &_cls_double);
    delete_cached_class(env, &_cls_boolean);
    delete_cached_class(env, &_cls_string);
    delete_cached_class(env, &_cls_object);
    delete_cached_class(env, &_cls_system);
    delete_cached_class(env, &_cls_class);
    delete_cached_class(env, &_cls_throwable);
    delete_cached_class(env, &_cls_set);
    delete_cached_class(env, &_cls_iterator);
    delete_cached_class(env, &_cls_list);
    delete_cached_class(env, &_cls_array_list);
    delete_cached_class(env, &_cls_map);
    delete_cached_class(env, &_cls_map_entry);
    delete_cached_class(env, &_cls_hash_set);
    delete_cached_class(env, &_cls_linked_hash_map);
    delete_cached_class(env, &_cls_linked_hash_set);
    delete_cached_class(env, &_cls_quick_js_exception);
    delete_cached_class(env, &_cls_quick_js);
    delete_cached_class(env, &_cls_memory_usage);
    delete_cached_class(env, &_cls_js_property);
    delete_cached_class(env, &_cls_js_function);
    delete_cached_class(env, &_cls_js_object);

    __atomic_store_n(&_method_ubyte_array_init, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_short_short_value, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_byte_byte_value, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_integer_value_of, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_integer_int_value, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_long_value_of, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_long_long_value, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_float_float_value, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_double_value_of, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_double_double_value, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_boolean_value_of, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_boolean_boolean_value, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_object_to_string, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_system_identity_hash_code, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_class_get_name, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_class_is_array, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_throwable_get_message, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_throwable_get_stack_trace, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_set_iterator, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_set_add, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_set_contains, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_set_is_empty, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_iterator_has_next, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_iterator_next, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_list_size, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_list_get, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_list_add, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_array_list_init, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_array_list_init_with_capacity, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_map_entry_set, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_map_entry_get_key, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_map_entry_get_value, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_hash_set_init, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_linked_hash_map_init, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_linked_hash_map_put, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_linked_hash_set_init, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_linked_hash_set_add, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_quick_js_exception_init, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_quick_js_exception_init_with_stack, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_quick_js_on_call_getter, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_quick_js_on_call_setter, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_quick_js_on_call_function, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_quick_js_set_eval_exception, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_quick_js_set_unhandled_promise_rejection, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_quick_js_clear_handled_promise_rejection, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_memory_usage_init, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_method_js_object_init, NULL, __ATOMIC_RELEASE);

    __atomic_store_n(&_field_ubyte_array_storage, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_field_double_na_n, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_field_js_property_name, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_field_js_property_configurable, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_field_js_property_writable, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_field_js_property_enumerable, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_field_js_function_name, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&_field_js_function_is_async, NULL, __ATOMIC_RELEASE);
}
