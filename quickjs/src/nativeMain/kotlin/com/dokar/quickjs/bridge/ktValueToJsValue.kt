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

/**
 * Makes a JS string of [text]. The engine is given the length of the text: a C string would end at
 * the first zero character of the text.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun newJsString(context: CPointer<JSContext>, text: String): CValue<QJSValue> {
    val utf8 = encodeForEngine(text)
    if (utf8.isEmpty()) return qjs_new_string(context, "".cstr)
    return utf8.usePinned { qjs_new_string_len(context, it.addressOf(0), utf8.size.convert()) }
}

/** How much of a message is kept when all of it does not fit in the memory of the runtime. */
private const val MESSAGE_KEPT = 200

/** How deep lists, sets, maps, objects and arrays may be nested in a value for a script. */
private const val MAX_CONTAINER_DEPTH = 128

/**
 * Sets a property of an error that is being made. Takes the value. A value or a property the
 * engine has no memory for is left out, and its error with it: the error being made is passed.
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
    // No memory for an error object. The error of the engine is pending and is the caller's:
    // nothing is set on what is no object, and nothing below may take the pending error away
    if (qjs_is_exception(jsError) == 1) return jsError

    // A class without a name of its own, an anonymous object or a class declared inside a
    // function, has no qualified name on Kotlin/Native
    val className = error::class.qualifiedName ?: error::class.simpleName ?: "Error"
    setOrLeaveOut(context, jsError, "name", qjs_new_string(context, className.cstr))

    val ktMessage = error.message
    if (ktMessage != null) {
        var message = newJsString(context, ktMessage)
        if (qjs_is_exception(message) == 1) {
            // The message does not fit in the memory the runtime may use. The error is passed
            // all the same, with the beginning of its message: an error that cannot be passed
            // leaves the call it was to reject pending, and its script waiting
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
    // The engine copies the bytes into memory of its own, so the runtime's memory limit counts
    // them and they are freed with the array buffer.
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
 * What the conversion of one value to JavaScript keeps of the containers (arrays, lists, sets,
 * maps, objects) in it. Containers are known by [Any.identityHashCode]: [Any.hashCode] would not
 * end for a container that contains itself.
 */
internal class ContainersUnderWay {
    /** The containers whose conversion is under way: one that is found in here contains itself. */
    val path = HashSet<Int>()

    /** The containers whose conversion is over. */
    private val converted = HashSet<Int>()

    /** How many conversions were of a container that had been converted before. */
    private var convertedAgain = 0L

    /**
     * To be called when the conversion of a container is over. A container that is used in two
     * places is converted twice, to two values that a script can change apart. A few containers
     * that are used in each other again and again are as many values as a tree without shared
     * parts would be, 2^30 for thirty lists that each hold the one before twice. So there is an
     * end to it: [MAX_CONVERTED_AGAIN] such conversions, or [CONVERTED_AGAIN_PER_CONTAINER] for
     * every container of the value if that is more.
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

/**
 * The value, when the engine has made it. Throws the error of the engine when it has not: a
 * container must not go on with a part that is missing, and nothing must be left pending in the
 * engine for whatever runs there next. The engine fails when the memory limit is reached.
 */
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
 * Converts a value that is inside the containers that [containers] holds. Fails when the value is
 * one of them, which is to say when it contains itself. The value is on the path only while it is
 * converted: a value that is used in two places of an answer does not contain itself.
 *
 * Fails also when the engine could not make the value, with the error of the engine.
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
    // Every level takes stack, here and in the engine: a value that is nested without an end
    // would use up the stack of the thread. The limit is the one of the JNI converter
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
