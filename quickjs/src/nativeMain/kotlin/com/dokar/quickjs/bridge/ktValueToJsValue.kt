package com.dokar.quickjs.bridge

import com.dokar.quickjs.binding.JsObject
import com.dokar.quickjs.qjsError
import com.dokar.quickjs.util.allocArrayOf
import com.dokar.quickjs.util.freeJsValues
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.identityHashCode
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.CValues
import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toCValues
import kotlinx.cinterop.usePinned
import platform.posix.uint8_tVar
import quickjs.JSContext
import quickjs.JS_PROP_C_W_E
import quickjs.JsNull
import quickjs.JsUndefined
import quickjs.QJSValue
import quickjs.qjs_call_constructor
import quickjs.qjs_define_property_value_str
import quickjs.qjs_free_value
import quickjs.qjs_get_exception
import quickjs.qjs_get_global_object
import quickjs.qjs_get_property_str
import quickjs.qjs_is_exception
import quickjs.qjs_is_null
import quickjs.qjs_is_undefined
import quickjs.qjs_new_array
import quickjs.qjs_new_array_buffer_copy
import quickjs.qjs_new_bool
import quickjs.qjs_new_error
import quickjs.qjs_new_float64
import quickjs.qjs_new_int32
import quickjs.qjs_new_int64
import quickjs.qjs_new_object
import quickjs.qjs_new_string
import quickjs.qjs_new_string_len
import quickjs.qjs_set_property_str
import quickjs.qjs_set_property_uint32

@OptIn(ExperimentalForeignApi::class)
internal fun <T : Any?> T.toJsValue(
    context: CPointer<JSContext>,
    visited: ContainersUnderWay? = null,
): CValue<QJSValue> {
    val value = this ?: return JsNull()
    return when (value) {
        Unit -> JsUndefined()
        is Boolean -> qjs_new_bool(context, if (value) 1 else 0)
        is Byte -> qjs_new_int32(context, value.toInt())
        is Short -> qjs_new_int32(context, value.toInt())
        is Int -> qjs_new_int32(context, value)
        is Long -> qjs_new_int64(context, value)
        is Float -> qjs_new_float64(context, value.toDouble())
        is Double -> qjs_new_float64(context, value)
        is String -> newJsString(context, value)
        is ByteArray -> ktByteArrayToJsInt8Array(context, value)
        is UByteArray -> ktUByteArrayToJsUint8Array(context, value)
        is Array<*> -> ktArrayToJsArray(context, value, visited ?: ContainersUnderWay())
        is Set<*> -> ktSetToJsSet(context, value, visited ?: ContainersUnderWay())
        is JsObject -> ktMapToJsObject(context, value, visited ?: ContainersUnderWay())
        is Map<*, *> -> ktMapToJsMap(context, value, visited ?: ContainersUnderWay())
        is Iterable<*> -> ktIterableToJsArray(context, value, visited ?: ContainersUnderWay())
        is Throwable -> ktErrorToJsError(context, value)
        else -> qjsError("Cannot convert kotlin type '${value::class.qualifiedName}' to a js value.")
    }
}

/** Makes a JS string of [text], passed by its length: it may hold zero characters. */
@OptIn(ExperimentalForeignApi::class)
internal fun newJsString(context: CPointer<JSContext>, text: String): CValue<QJSValue> {
    val utf8 = encodeForEngine(text)
    if (utf8.isEmpty()) return qjs_new_string(context, "".cstr)
    return utf8.usePinned { qjs_new_string_len(context, it.addressOf(0), utf8.size.convert()) }
}

/** The characters of a message that are kept when it does not fit in the runtime's memory. */
private const val MESSAGE_KEPT = 200

/** How deep containers may be nested: every level takes stack of the thread. */
private const val MAX_CONTAINER_DEPTH = 128

/**
 * Sets a property of an error being made. Takes the value. On failure the property is left
 * out and the pending error dropped.
 */
@OptIn(ExperimentalForeignApi::class)
private fun setOrLeaveOut(
    context: CPointer<JSContext>,
    error: CValue<QJSValue>,
    name: String,
    value: CValue<QJSValue>,
) {
    if (qjs_is_exception(value) == 1 || qjs_set_property_str(context, error, name, value) < 0) {
        qjs_free_value(context, qjs_get_exception(context))
    }
}

@OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
internal fun ktErrorToJsError(context: CPointer<JSContext>, error: Throwable): CValue<QJSValue> {
    val jsError = qjs_new_error(context)
    // No memory for an error object: the engine's pending error is the caller's
    if (qjs_is_exception(jsError) == 1) return jsError

    // An anonymous or local class has no qualified name on Kotlin/Native
    val className = error::class.qualifiedName ?: error::class.simpleName ?: "Error"
    setOrLeaveOut(context, jsError, "name", qjs_new_string(context, className.cstr))

    val ktMessage = error.message
    if (ktMessage != null) {
        var message = newJsString(context, ktMessage)
        if (qjs_is_exception(message) == 1) {
            // No memory for the message: pass the error with the beginning of it
            qjs_free_value(context, qjs_get_exception(context))
            message = newJsString(
                context,
                ktMessage.take(MESSAGE_KEPT) + "... (the message of ${ktMessage.length} characters " +
                        "did not fit in the memory of the runtime)",
            )
        }
        setOrLeaveOut(context, jsError, "message", message)
    }

    val ktStack = error.getStackTrace()
    if (ktStack.isNotEmpty()) {
        val stack = newJsString(context, ktStack.joinToString("\n"))
        if (qjs_is_exception(stack) == 1) {
            qjs_free_value(context, qjs_get_exception(context))
        } else if (qjs_define_property_value_str(context, jsError, "stack", stack, JS_PROP_C_W_E) < 0) {
            qjs_free_value(context, qjs_get_exception(context))
        }
    }

    return jsError
}

@OptIn(ExperimentalForeignApi::class)
private inline fun ktByteArrayToJsInt8Array(
    context: CPointer<JSContext>,
    array: ByteArray,
): CValue<QJSValue> {
    return ktByteBufferToJsByteArray(
        context = context,
        buffer = array.toCValues(),
        size = array.size.toULong(),
        arrayType = "Int8Array",
    )
}

@OptIn(ExperimentalForeignApi::class)
private inline fun ktUByteArrayToJsUint8Array(
    context: CPointer<JSContext>,
    array: UByteArray,
): CValue<QJSValue> {
    return ktByteBufferToJsByteArray(
        context = context,
        buffer = array.toCValues(),
        size = array.size.toULong(),
        arrayType = "Uint8Array",
    )
}

@OptIn(ExperimentalForeignApi::class)
private fun ktByteBufferToJsByteArray(
    context: CPointer<JSContext>,
    buffer: CValues<*>,
    size: ULong,
    arrayType: String,
): CValue<QJSValue> = memScoped {
    // The engine copies the bytes, so the runtime's memory limit counts them
    val arrayBuffer = qjs_new_array_buffer_copy(
        ctx = context,
        buf = buffer.getPointer(this).reinterpret<uint8_tVar>(),
        len = size,
    )
    if (qjs_is_exception(arrayBuffer) == 1) {
        return@memScoped arrayBuffer
    }
    try {
        newJsObjectFromConstructor(context, arrayType, 1, allocArrayOf(arrayBuffer))
    } finally {
        qjs_free_value(context, arrayBuffer)
    }
}

/**
 * The containers of one value being converted to JavaScript, known by [Any.identityHashCode]:
 * [Any.hashCode] would not end for a container that contains itself.
 */
internal class ContainersUnderWay {
    /** The containers being converted: one that is found in here contains itself. */
    val path = HashSet<Int>()

    /** The containers whose conversion is over. */
    private val converted = HashSet<Int>()

    /** How many conversions were of a container that had been converted before. */
    private var convertedAgain = 0L

    /**
     * Notes a converted container. Throws when containers were converted again more often than
     * [MAX_CONVERTED_AGAIN], or [CONVERTED_AGAIN_PER_CONTAINER] per container if that is more.
     */
    @OptIn(ExperimentalNativeApi::class)
    fun converted(container: Any) {
        if (converted.add(container.identityHashCode())) return
        convertedAgain++
        if (convertedAgain > MAX_CONVERTED_AGAIN &&
            convertedAgain > CONVERTED_AGAIN_PER_CONTAINER * converted.size
        ) {
            qjsError(
                "The value uses the same lists, sets, maps or arrays in too many places to be " +
                        "converted: they were converted again $convertedAgain times."
            )
        }
    }

    private companion object {
        const val MAX_CONVERTED_AGAIN = 1_048_576L
        const val CONVERTED_AGAIN_PER_CONTAINER = 8L
    }
}

/** The value, or the engine's pending error thrown when the engine could not make it. */
@OptIn(ExperimentalForeignApi::class)
private fun CValue<QJSValue>.orEngineError(context: CPointer<JSContext>): CValue<QJSValue> {
    if (qjs_is_exception(this) == 1) throw takePendingException(context)
    return this
}

/** Throws the error of the engine when setting a property or an element has failed. */
@OptIn(ExperimentalForeignApi::class)
private fun checkSet(context: CPointer<JSContext>, result: Int) {
    if (result < 0) throw takePendingException(context)
}

@OptIn(ExperimentalForeignApi::class)
private fun ktArrayToJsArray(
    context: CPointer<JSContext>,
    array: Array<*>,
    visited: ContainersUnderWay,
): CValue<QJSValue> {
    if (visited.path.isEmpty()) visit(visited, array)
    val jsArray = qjs_new_array(context).orEngineError(context)
    try {
        for (i in array.indices) {
            val element = array[i]
            val jsElement = element.toJsValueInside(context, visited)
            // The engine frees the element when it cannot set it
            checkSet(context, qjs_set_property_uint32(context, jsArray, i.toUInt(), jsElement))
        }
    } catch (e: Throwable) {
        freeJsValues(context, jsArray)
        throw e
    }
    return jsArray
}

@OptIn(ExperimentalForeignApi::class)
private fun ktIterableToJsArray(
    context: CPointer<JSContext>,
    iterable: Iterable<*>,
    visited: ContainersUnderWay,
): CValue<QJSValue> {
    if (visited.path.isEmpty()) visit(visited, iterable)
    val jsArray = qjs_new_array(context).orEngineError(context)
    try {
        for ((i, element) in iterable.withIndex()) {
            val jsElement = element.toJsValueInside(context, visited)
            checkSet(context, qjs_set_property_uint32(context, jsArray, i.toUInt(), jsElement))
        }
    } catch (e: Throwable) {
        freeJsValues(context, jsArray)
        throw e
    }
    return jsArray
}

@OptIn(ExperimentalForeignApi::class)
private fun ktSetToJsSet(
    context: CPointer<JSContext>,
    set: Set<*>,
    visited: ContainersUnderWay,
): CValue<QJSValue> = memScoped {
    if (visited.path.isEmpty()) visit(visited, set)
    val elements = qjs_new_array(context).orEngineError(context)
    try {
        for ((i, element) in set.withIndex()) {
            val jsElement = element.toJsValueInside(context, visited)
            checkSet(context, qjs_set_property_uint32(context, elements, i.toUInt(), jsElement))
        }
    } catch (e: Throwable) {
        freeJsValues(context, elements)
        throw e
    }
    try {
        newJsObjectFromConstructor(
            context = context,
            constructorName = "Set",
            argc = 1,
            argv = allocArrayOf(elements),
        ).orEngineError(context)
    } finally {
        freeJsValues(context, elements)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun ktMapToJsMap(
    context: CPointer<JSContext>,
    map: Map<*, *>,
    visited: ContainersUnderWay,
): CValue<QJSValue> = memScoped {
    if (visited.path.isEmpty()) visit(visited, map)
    val elements = qjs_new_array(context).orEngineError(context)
    try {
        var index = 0
        for ((key, value) in map) {
            var entryArray: CValue<QJSValue>? = qjs_new_array(context).orEngineError(context)
            try {
                val entry = entryArray!!
                checkSet(context, qjs_set_property_uint32(context, entry, 0u, key.toJsValueInside(context, visited)))
                checkSet(context, qjs_set_property_uint32(context, entry, 1u, value.toJsValueInside(context, visited)))
                // The entry is the engine's from here on, also when it cannot be set
                entryArray = null
                checkSet(context, qjs_set_property_uint32(context, elements, index.toUInt(), entry))
            } catch (e: Throwable) {
                entryArray?.let { freeJsValues(context, it) }
                throw e
            }
            index += 1
        }
    } catch (e: Throwable) {
        freeJsValues(context, elements)
        throw e
    }
    try {
        newJsObjectFromConstructor(
            context = context,
            constructorName = "Map",
            argc = 1,
            argv = allocArrayOf(elements),
        ).orEngineError(context)
    } finally {
        freeJsValues(context, elements)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun ktMapToJsObject(
    context: CPointer<JSContext>,
    map: Map<*, *>,
    visited: ContainersUnderWay,
): CValue<QJSValue> = memScoped {
    if (visited.path.isEmpty()) visit(visited, map)
    val jsObject = qjs_new_object(context).orEngineError(context)
    try {
        for ((key, value) in map) {
            if (key !is String) {
                qjsError("Only maps with string keys can be mapped to js objects.")
            }
            checkSet(context, qjs_set_property_str(context, jsObject, key, value.toJsValueInside(context, visited)))
        }
    } catch (e: Throwable) {
        freeJsValues(context, jsObject)
        throw e
    }
    return jsObject
}

@OptIn(ExperimentalForeignApi::class)
private fun newJsObjectFromConstructor(
    context: CPointer<JSContext>,
    constructorName: String,
    argc: Int,
    argv: CValuesRef<QJSValue>?,
): CValue<QJSValue> {
    val globalThis = qjs_get_global_object(context)
    val constructor = qjs_get_property_str(context, globalThis, constructorName)
    return try {
        if (qjs_is_null(constructor) == 1 || qjs_is_undefined(constructor) == 1) {
            qjsError("JS constructor '$constructorName' not found.")
        }
        qjs_call_constructor(context, constructor, argc, argv)
    } finally {
        freeJsValues(context, constructor, globalThis)
    }
}

/**
 * Converts a value inside the containers that [containers] holds. Throws when it is one of
 * them, or when the engine could not make it.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
private fun Any?.toJsValueInside(
    context: CPointer<JSContext>,
    containers: ContainersUnderWay,
): CValue<QJSValue> {
    if (this == null ||
        this !is Array<*> &&
        this !is Iterable<*> &&
        this !is Set<*> &&
        this !is Map<*, *> &&
        this !is JsObject
    ) {
        return toJsValue(context, containers).orEngineError(context)
    }
    val identityHashCode = this.identityHashCode()
    if (containers.path.size >= MAX_CONTAINER_DEPTH) {
        qjsError("The value is nested more than $MAX_CONTAINER_DEPTH levels deep.")
    }
    if (!containers.path.add(identityHashCode)) {
        circularRefError()
    }
    val jsValue = try {
        toJsValue(context, containers).orEngineError(context)
    } finally {
        containers.path.remove(identityHashCode)
    }
    try {
        containers.converted(this)
    } catch (e: Throwable) {
        freeJsValues(context, jsValue)
        throw e
    }
    return jsValue
}

@OptIn(ExperimentalNativeApi::class)
private fun visit(
    visited: ContainersUnderWay,
    current: Any?
) {
    current ?: return
    visited.path.add(current.identityHashCode())
}
