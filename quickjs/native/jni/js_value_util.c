#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include "js_value_util.h"
#include "log_util.h"

// js_array_join() copies outside the runtime's memory limit, so it joins no more than this
#define JS_ARRAY_JOIN_MAX_ELEMENTS 4096
#define JS_ARRAY_JOIN_MAX_BYTES (1024 * 1024)

char *js_array_join(JSContext *context, JSValue array, const char *separator) {
    if (!JS_IsArray(context, array) || separator == NULL) {
        return NULL;
    }

    JSValue js_len = JS_GetPropertyStr(context, array, "length");
    int64_t length;
    int no_length = JS_IsException(js_len) || JS_ToInt64(context, &length, js_len) < 0;
    JS_FreeValue(context, js_len);
    if (no_length) {
        // A Proxy of an array can throw here
        JS_FreeValue(context, JS_GetException(context));
        return NULL;
    }

    if (length < 0) {
        fprintf(stderr, "Failed to get array length\n");
        return NULL;
    }
    if (length > JS_ARRAY_JOIN_MAX_ELEMENTS) {
        length = JS_ARRAY_JOIN_MAX_ELEMENTS;
    }

    if (length == 0) {
        char *str = malloc(1);
        str[0] = '\0';
        return str;
    }

    char **parts = malloc(sizeof(char *) * length);
    if (parts == NULL) {
        fprintf(stderr, "Memory allocation failed\n");
        return NULL;
    }

    size_t separator_len = strlen(separator);
    size_t total_len = 0;

    for (int i = 0; i < length; i++) {
        JSValue element = JS_GetPropertyUint32(context, array, i);
        size_t len = 0;
        const char *line = JS_ToCStringLen(context, &len, element);
        if (line == NULL) {
            JS_FreeValue(context, JS_GetException(context));
            len = 0;
        }
        if (total_len + len > JS_ARRAY_JOIN_MAX_BYTES) {
            // This line and the ones after it are left out
            if (line != NULL) {
                JS_FreeCString(context, line);
            }
            JS_FreeValue(context, element);
            length = i;
            break;
        }
        parts[i] = malloc(len + 1);
        if (parts[i] == NULL) {
            if (line != NULL) {
                JS_FreeCString(context, line);
            }
            JS_FreeValue(context, element);
            for (int j = 0; j < i; j++) {
                free(parts[j]);
            }
            free(parts);
            return NULL;
        }
        if (line != NULL) {
            memcpy(parts[i], line, len + 1);
            JS_FreeCString(context, line);
        } else {
            parts[i][0] = '\0';
        }
        JS_FreeValue(context, element);
        total_len += len;
        if (i != length - 1) {
            total_len += separator_len;
        }
    }

    char *result = (char *) malloc(total_len + 1);
    if (result == NULL) {
        fprintf(stderr, "Memory allocation failed\n");
        for (int i = 0; i < length; ++i) {
            free(parts[i]);
        }
        free(parts);
        return NULL;
    }

    size_t position = 0;
    for (int i = 0; i < length; ++i) {
        strcpy(result + position, parts[i]);
        position += strlen(parts[i]);
        if (i != length - 1) {
            strcpy(result + position, separator);
            position += separator_len;
        }
        free(parts[i]);
    }
    free(parts);

    result[position] = '\0';

    return result;
}

char *js_error_message_join(const char *name,
                            size_t name_length,
                            const char *message,
                            size_t message_length,
                            const char *stack,
                            int include_name,
                            size_t *out_length) {
    size_t stack_length = stack != NULL ? strlen(stack) : 0;
    size_t length = message_length;
    if (include_name) {
        if (name_length > SIZE_MAX - 2 || name_length + 2 > SIZE_MAX - length) {
            return NULL;
        }
        length += name_length + 2;
    }
    if (stack != NULL) {
        if (length == SIZE_MAX || stack_length > SIZE_MAX - length - 1) {
            return NULL;
        }
        length += stack_length + 1;
    }

    char *result = (char *) malloc(length + 1);
    if (result == NULL) {
        return NULL;
    }

    size_t position = 0;
    if (include_name) {
        memcpy(result + position, name, name_length);
        position += name_length;
        memcpy(result + position, ": ", 2);
        position += 2;
    }
    memcpy(result + position, message, message_length);
    position += message_length;
    if (stack != NULL) {
        result[position++] = '\n';
        memcpy(result + position, stack, stack_length);
        position += stack_length;
    }
    result[position] = '\0';
    *out_length = length;
    return result;
}

void js_error_to_string(JSContext *context,
                        JSValue error,
                        char **out,
                        size_t *out_length,
                        char **out_stack) {
    *out = NULL;
    *out_length = 0;
    if (out_stack != NULL) {
        *out_stack = NULL;
    }

    // Get name
    JSValue js_name = JS_GetPropertyStr(context, error, "name");

    if (JS_IsUndefined(js_name)) {
        // Could be arbitrary types
        size_t c_str_length = 0;
        const char *c_str = JS_ToCStringLen(context, &c_str_length, error);
        const char *str = c_str != NULL ? c_str : "<UNSUPPORTED_ERROR>";
        size_t str_length = c_str != NULL
                            ? c_str_length
                            : sizeof("<UNSUPPORTED_ERROR>") - 1;
        if (str_length < SIZE_MAX) {
            char *copy = malloc(str_length + 1);
            if (copy != NULL) {
                memcpy(copy, str, str_length);
                copy[str_length] = '\0';
                *out = copy;
                *out_length = str_length;
            }
        }
        if (c_str != NULL) {
            JS_FreeCString(context, c_str);
        }
        JS_FreeValue(context, js_name);
        return;
    }

    size_t c_name_length = 0;
    const char *c_name = JS_ToCStringLen(context, &c_name_length, js_name);
    const char *name = c_name != NULL ? c_name : "<UNKNOWN_ERROR>";
    size_t name_length = c_name != NULL
                         ? c_name_length
                         : sizeof("<UNKNOWN_ERROR>") - 1;

    // Get message
    JSValue js_message = JS_GetPropertyStr(context, error, "message");
    size_t c_message_length = 0;
    const char *c_message = JS_ToCStringLen(context, &c_message_length, js_message);
    const char *message = c_message != NULL ? c_message : "<NO_MESSAGE>";
    size_t message_length = c_message != NULL
                            ? c_message_length
                            : sizeof("<NO_MESSAGE>") - 1;

    // Get stack trace
    char *stack = NULL;
    js_error_stack(context, error, &stack);
    *out = js_error_message_join(
            name,
            name_length,
            message,
            message_length,
            stack,
            1,
            out_length);

    // Hand the stack over to the caller, so it doesn't have to read it again
    if (out_stack != NULL) {
        *out_stack = stack;
    } else {
        free(stack);
    }

    if (c_name != NULL) {
        JS_FreeCString(context, c_name);
    }
    if (c_message != NULL) {
        JS_FreeCString(context, c_message);
    }
    JS_FreeValue(context, js_name);
    JS_FreeValue(context, js_message);
}

void js_error_stack(JSContext *context, JSValue error, char **out) {
    *out = NULL;
    if (!JS_IsObject(error)) {
        return;
    }

    JSValue stack = JS_GetPropertyStr(context, error, "stack");
    if (JS_IsException(stack)) {
        // Reading 'stack' threw, discard the new pending exception, otherwise it
        // would be reported as a second, unrelated error by the next check
        JS_FreeValue(context, JS_GetException(context));
        JS_FreeValue(context, stack);
        return;
    }

    // Older QuickJS builds expose the stack as an array of frames. One that cannot be joined is
    // left out: as a string the engine would join it without the limits
    if (JS_IsArray(context, stack)) {
        *out = js_array_join(context, stack, "\n");
    } else if (!JS_IsUndefined(stack) && !JS_IsNull(stack)) {
        const char *str = JS_ToCString(context, stack);
        if (str != NULL) {
            char *copy = malloc(strlen(str) + 1);
            if (copy != NULL) {
                strcpy(copy, str);
            }
            JS_FreeCString(context, str);
            *out = copy;
        }
    }
    JS_FreeValue(context, stack);
}

JSValue new_simple_js_error(JSContext *context, const char *message) {
    return new_js_error(context, "Error", message, 0, NULL);
}

JSValue new_js_error(JSContext *context,
                     const char *name,
                     const char *message,
                     uint32_t stack_trace_lines,
                     const char **stack_trace) {
    JSValue error = JS_NewError(context);

    JSValue js_name = JS_NewString(context, name);
    JS_SetPropertyStr(context, error, "name", js_name);

    const char *msg = message != NULL ? message : "";
    JSValue js_message = JS_NewString(context, msg);
    JS_SetPropertyStr(context, error, "message", js_message);

    if (stack_trace_lines > 0 && stack_trace != NULL) {
        uint32_t stack_len = 0;
        for (int i = 0; i < stack_trace_lines; i++) {
            stack_len += strlen(stack_trace[i]) + 1;
        }
        char stack[stack_len + 1];
        stack[0] = '\0';
        for (int i = 0; i < stack_trace_lines; i++) {
            strcat(stack, stack_trace[i]);
            strcat(stack, "\n");
        }
        JSValue js_stack = JS_NewString(context, stack);
        JS_SetPropertyStr(context, error, "stack", js_stack);
    }

    return error;
}

int js_is_instance_of(JSContext *context, JSValue global_this, JSValue value,
                      const char *constructor_name) {
    JSValue constructor = JS_GetPropertyStr(context, global_this, constructor_name);
    if (JS_IsUndefined(constructor)) {
        JS_FreeValue(context, constructor);
        return 0;
    }
    int result = JS_IsInstanceOf(context, value, constructor);
    JS_FreeValue(context, constructor);
    return result == 1;
}

int js_is_promise(JSContext *context, JSValue value) {
    JSValue global_this = JS_GetGlobalObject(context);
    int result = js_is_promise_2(context, global_this, value);
    JS_FreeValue(context, global_this);
    return result;
}

int js_is_promise_2(JSContext *context, JSValue global_this, JSValue value) {
    return js_is_instance_of(context, global_this, value, "Promise");
}

int js_is_uint8array(JSContext *context, JSValue global_this, JSValue value) {
    return js_is_instance_of(context, global_this, value, "Uint8Array");
}

int js_is_int8array(JSContext *context, JSValue global_this, JSValue value) {
    return js_is_instance_of(context, global_this, value, "Int8Array");
}

int js_is_set(JSContext *context, JSValue global_this, JSValue value) {
    return js_is_instance_of(context, global_this, value, "Set");
}

int js_is_map(JSContext *context, JSValue global_this, JSValue value) {
    return js_is_instance_of(context, global_this, value, "Map");
}

JSValue js_promise_get_fulfilled_value(JSContext *context, JSValue promise) {
    JSValue result = JS_PromiseResult(context, promise);
    if (JS_IsException(result)) {
        return result;
    }
    if (JS_VALUE_GET_TAG(result) != JS_TAG_OBJECT || js_is_promise(context, result)) {
        return result;
    }
    JSAtom atom = JS_NewAtom(context, "value");
    int has_property = JS_HasProperty(context, result, atom);
    JS_FreeAtom(context, atom);
    if (has_property < 0) {
        JS_FreeValue(context, result);
        return JS_EXCEPTION;
    }
    if (has_property == 1) {
        JSValue value = JS_GetPropertyStr(context, result, "value");
        if (JS_IsException(value)) {
            JS_FreeValue(context, result);
            return JS_EXCEPTION;
        }
        JS_FreeValue(context, result);
        return value;
    }
    return result;
}
