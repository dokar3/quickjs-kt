package com.dokar.quickjs.bridge

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.JsObject
import com.dokar.quickjs.binding.toJsObject
import com.dokar.quickjs.qjsError
import com.dokar.quickjs.util.freeJsValues
import kotlin.native.concurrent.ThreadLocal
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArrayOfPointersTo
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.value
import platform.posix.double_tVar
import platform.posix.int32_tVar
import platform.posix.int64_tVar
import platform.posix.size_tVar
import platform.posix.uint32_tVar
import quickjs.JSContext
import quickjs.JSPropertyEnum
import quickjs.JS_FreeAtom
import quickjs.JS_FreeCString
import quickjs.JS_GPN_STRING_MASK
import quickjs.JS_GPN_SYMBOL_MASK
import quickjs.JS_TAG_BOOL
import quickjs.JS_TAG_EXCEPTION
import quickjs.JS_TAG_FLOAT64
import quickjs.JS_TAG_FUNCTION_BYTECODE
import quickjs.JS_TAG_INT
import quickjs.JS_TAG_MODULE
import quickjs.JS_TAG_NULL
import quickjs.JS_TAG_OBJECT
import quickjs.JS_TAG_UNDEFINED
import quickjs.JS_TAG_UNINITIALIZED
import quickjs.JS_WRITE_OBJ_BYTECODE
import quickjs.JS_WRITE_OBJ_REFERENCE
import quickjs.JsUndefined
import quickjs.JsValueGetNormTag
import quickjs.JsValueGetPtr
import quickjs.QJSValue
import quickjs.js_free
import quickjs.qjs_atom_to_value
import quickjs.qjs_call
import quickjs.qjs_check_stack
import quickjs.qjs_free_value
import quickjs.qjs_get_array_buffer
import quickjs.qjs_get_exception
import quickjs.qjs_get_global_object
import quickjs.qjs_get_own_property_names
import quickjs.qjs_get_property
import quickjs.qjs_get_property_str
import quickjs.qjs_get_property_uint32
import quickjs.qjs_get_typed_array_buffer
import quickjs.qjs_is_array
import quickjs.qjs_is_error
import quickjs.qjs_is_exception
import quickjs.qjs_is_function
import quickjs.qjs_is_instance_of
import quickjs.qjs_is_string
import quickjs.qjs_is_undefined
import quickjs.qjs_json_stringify
import quickjs.qjs_to_bool
import quickjs.qjs_to_c_string_len
import quickjs.qjs_to_float64
import quickjs.qjs_to_int32
import quickjs.qjs_to_int64
import quickjs.qjs_value_is_nan
import quickjs.qjs_write_object

/**
 * The most elements of an array that are converted. An array can claim any length up to 4 billion
 * without holding anything (new Array(4294967295)).
 */
private const val MAX_CONVERTED_ARRAY_LENGTH = 16_777_216L

/**
 * How deep values may be nested in each other when they are converted. Every level takes stack
 * of the thread: a few KB in an optimized build, about 20 KB in a debug build.
 */
private const val MAX_CONVERSION_DEPTH = 128

/**
 * The objects whose conversion is under way on this thread, the outermost first, and null where
 * the value is not an object. A value that is found in here contains itself.
 */
@OptIn(ExperimentalForeignApi::class)
@ThreadLocal
private val conversionPath = ArrayList<COpaquePointer?>()

/**
 * Where in [conversionPath] the conversion under way begins. A conversion can begin inside
 * another one: reading a property may run a getter, and a getter may call a host function, whose
 * arguments are converted. What the outer conversion has on the path is not a part of the inner
 * value. The depth is counted over all of them, because the stack is used by all of them.
 */
@ThreadLocal
private var conversionStart = 0

/** Converts a value of its own: an argument, a result, a reason. */
@OptIn(ExperimentalForeignApi::class)
internal fun CValue<QJSValue>.toKtValue(context: CPointer<JSContext>): Any? {
    val outerStart = conversionStart
    conversionStart = conversionPath.size
    try {
        return toKtValueInside(context)
    } finally {
        conversionStart = outerStart
    }
}

/** Converts a value that is a part of the value whose conversion is under way. */
@OptIn(ExperimentalForeignApi::class)
private fun CValue<QJSValue>.toKtValueInside(context: CPointer<JSContext>): Any? {
    val path = conversionPath
    // Nothing is inside a value that is no object: it is not a level, and a number in 128
    // arrays is not nested more than 128 levels deep
    if (JsValueGetNormTag(this) != JS_TAG_OBJECT) return convert(context)
    val obj = JsValueGetPtr(this)
    if ((conversionStart until path.size).any { path[it] == obj }) {
        circularRefError()
    }
    if (path.size >= MAX_CONVERSION_DEPTH) {
        qjsError("The value is nested more than $MAX_CONVERSION_DEPTH levels deep.")
    }
    path.add(obj)
    try {
        return convert(context)
    } finally {
        path.removeAt(path.lastIndex)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun CValue<QJSValue>.convert(context: CPointer<JSContext>): Any? {
    val tag = JsValueGetNormTag(this)
    return when {
        tag == JS_TAG_NULL || tag == JS_TAG_UNDEFINED || tag == JS_TAG_UNINITIALIZED -> null

        tag == JS_TAG_EXCEPTION -> {
            throw qjs_get_exception(context).use(context) { jsErrorToKtError(context, this) }
        }

        tag == JS_TAG_BOOL -> {
            qjs_to_bool(context, this) == 1
        }

        tag == JS_TAG_INT -> memScoped {
            val out = alloc<int64_tVar>()
            qjs_to_int64(context, out.ptr, this@convert)
            out.value
        }

        tag == JS_TAG_FLOAT64 -> {
            if (qjs_value_is_nan(this) == 1) {
                Double.NaN
            } else {
                memScoped {
                    val out = alloc<double_tVar>()
                    qjs_to_float64(context, out.ptr, this@convert)
                    out.value
                }
            }
        }

        qjs_is_string(this) == 1 -> readText(context)

        tag == JS_TAG_FUNCTION_BYTECODE || tag == JS_TAG_MODULE -> {
            memScoped {
                val flags = JS_WRITE_OBJ_BYTECODE or JS_WRITE_OBJ_REFERENCE
                val length = alloc<size_tVar>()
                val bufferPtr = qjs_write_object(
                    ctx = context,
                    psize = length.ptr,
                    obj = this@convert,
                    flags = flags
                ) ?: qjsError("Cannot write bytecode from the result.")
                val buffer = bufferPtr.readBytes(length.value.toInt())
                js_free(ctx = context, ptr = bufferPtr)
                buffer
            }
        }

        qjs_is_array(context, this) == 1 -> {
            jsArrayToKtList(context, this)
        }

        qjs_is_error(context, this) == 1 -> {
            jsErrorToKtError(context, this)
        }

        tag == JS_TAG_OBJECT -> {
            val globalThis = qjs_get_global_object(context)
            try {
                when (constructorAmong(context, globalThis, CONVERTED_KINDS)) {
                    "Promise" -> JsPromise(value = this)
                    "Uint8Array" -> jsUint8ArrayToKtUByteArray(context, this)
                    "Int8Array" -> jsInt8ArrayToKtByteArray(context, this)
                    "Set" -> jsSetToKtSet(context, this)
                    "Map" -> jsMapToKtMap(context, this)
                    else -> jsObjectToKtJsObject(context, this)
                }
            } finally {
                qjs_free_value(context, globalThis)
            }
        }

        else -> {
            qjsError("Cannot convert js type to kotlin type. JS value tag: $tag")
        }
    }
}

/** The global constructors whose instances are converted in a way of their own. */
private val CONVERTED_KINDS = arrayOf("Promise", "Uint8Array", "Int8Array", "Set", "Map")

/**
 * The first of the global constructors [names] that this value is an instance of, or null when it
 * is an instance of none. Fails when the engine cannot tell, which it cannot once its stack is
 * used up: taken for a plain object, a Set or a Map would arrive as an empty object.
 */
@OptIn(ExperimentalForeignApi::class)
private fun CValue<QJSValue>.constructorAmong(
    context: CPointer<JSContext>,
    globalThis: CValue<QJSValue>,
    names: Array<String>,
): String? {
    for (name in names) {
        val constructor = qjs_get_property_str(context, globalThis, name)
        if (JsValueGetNormTag(constructor) == JS_TAG_EXCEPTION) {
            // The name could not be read: a script can have given it a getter that fails. The
            // conversion ends with its error, and no other name is read after it
            checkContextException(context)
            qjsError("Cannot tell whether the value is a $name.")
        }
        // A script can assign anything to these names. A value is an instance of nothing that
        // is not an object, and the engine fails when it is asked
        if (JsValueGetNormTag(constructor) != JS_TAG_OBJECT) {
            qjs_free_value(context, constructor)
            continue
        }
        val result = qjs_is_instance_of(context, this, constructor)
        qjs_free_value(context, constructor)
        if (result < 0) {
            checkContextException(context)
            qjsError("Cannot tell whether the value is a $name.")
        }
        if (result == 1) return name
    }
    return null
}

@OptIn(ExperimentalForeignApi::class)
internal fun CValue<QJSValue>.toKtString(context: CPointer<JSContext>): String? {
    val tag = JsValueGetNormTag(this)
    if (tag == JS_TAG_NULL || tag == JS_TAG_UNDEFINED) return null
    return readText(context)
}

/**
 * The text of a JS value. Its length comes from the engine: read as a C string, the text would end
 * at its first zero character.
 */
@OptIn(ExperimentalForeignApi::class)
private fun CValue<QJSValue>.readText(context: CPointer<JSContext>): String? = memScoped {
    val length = alloc<size_tVar>()
    val buffer = qjs_to_c_string_len(context, length.ptr, this@readText) ?: return null
    try {
        decodeFromEngine(buffer.readBytes(length.value.toInt()))
    } finally {
        JS_FreeCString(context, buffer)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun jsErrorToKtError(context: CPointer<JSContext>, error: CValue<QJSValue>): Throwable {
    val name = qjs_get_property_str(context, error, "name")
        .use(context = context) { toKtString(context) }
        ?: return QuickJsException(error.toKtString(context) ?: "<NULL>")
    val message = qjs_get_property_str(context, error, "message")
        .use(context) { toKtString(context) }
    val stackValue = qjs_get_property_str(context, error, "stack")
    val stack = when {
        qjs_is_undefined(stackValue) == 1 -> {
            qjs_free_value(context, stackValue)
            null
        }

        qjs_is_string(stackValue) == 1 -> stackValue.use(context) { toKtString(context) }
        // Fallback for array-shaped custom stacks
        else -> stackValue.use(context) { joinStackFrames(context, this) }
    }
    return newKtError(name, message, stack)
}

/** The most lines of an error's stack that are joined. A stack trace has fewer. */
private const val MAX_JOINED_STACK_LINES = 4096

/** The most characters of an error's stack that are joined. */
private const val MAX_JOINED_STACK_LENGTH = 1024 * 1024

@OptIn(ExperimentalForeignApi::class)
private fun joinStackFrames(context: CPointer<JSContext>, stack: CValue<QJSValue>): String? {
    val frameCount = qjs_get_property_str(context, stack, "length").use(context) {
        if (qjs_is_exception(this) == 1) {
            // A Proxy can fail to give its length. Its error is dropped, as the one of a line is
            qjs_free_value(context, qjs_get_exception(context))
            null
        } else if (JsValueGetNormTag(this) == JS_TAG_INT) {
            memScoped {
                val count = alloc<int32_tVar>()
                qjs_to_int32(context, count.ptr, this@use)
                count.value
            }
        } else {
            null
        }
    } ?: return null
    // Only the first lines are joined: the length of an array is whatever a script says it is
    val frames = ArrayList<String>()
    var length = 0
    for (index in 0 until minOf(frameCount, MAX_JOINED_STACK_LINES)) {
        val frame = qjs_get_property_uint32(context, stack, index.toUInt()).use(context) {
            val frame = toKtString(context)
            if (frame == null) {
                // An element that has no text, a Symbol for one. The engine has raised an error
                // of its own for it, which must not take the place of the error that is read here
                qjs_free_value(context, qjs_get_exception(context))
            }
            frame
        } ?: continue
        // This line and the lines after it are left out
        if (length + frame.length > MAX_JOINED_STACK_LENGTH) break
        frames += frame
        length += frame.length + 1
    }
    return frames.joinToString("\n").takeIf { it.isNotEmpty() }
}

private fun newKtError(name: String, message: String?, stack: String?): Throwable {
    val messageWithStack = if (!stack.isNullOrEmpty()) "$message\n$stack" else message
    // Try to restore the error class from the js error name
    @Suppress("DEPRECATION")
    return when (name) {
        Throwable::class.qualifiedName -> Throwable(message)
        Error::class.qualifiedName -> Error(message)
        Exception::class.qualifiedName -> Exception(message)
        RuntimeException::class.qualifiedName -> RuntimeException(message)
        NullPointerException::class.qualifiedName -> NullPointerException(message)
        NoSuchElementException::class.qualifiedName -> NoSuchElementException(message)
        IllegalArgumentException::class.qualifiedName -> IllegalArgumentException(message)
        IllegalStateException::class.qualifiedName -> IllegalStateException(message)
        UnsupportedOperationException::class.qualifiedName -> UnsupportedOperationException(message)
        IndexOutOfBoundsException::class.qualifiedName -> IndexOutOfBoundsException(message)
        ClassCastException::class.qualifiedName -> ClassCastException(message)
        ArithmeticException::class.qualifiedName -> ArithmeticException(message)
        AssertionError::class.qualifiedName -> AssertionError(message)
        OutOfMemoryError::class.qualifiedName -> OutOfMemoryError(message)
        NumberFormatException::class.qualifiedName -> NumberFormatException(message)
        ConcurrentModificationException::class.qualifiedName -> ConcurrentModificationException(message)
        NotImplementedError::class.qualifiedName -> NotImplementedError(message ?: "")
        QuickJsException::class.qualifiedName -> QuickJsException(messageWithStack, stack)
        // Unknown error, add the name back
        else -> QuickJsException("$name: $messageWithStack", stack)
    }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun jsUint8ArrayToKtUByteArray(
    context: CPointer<JSContext>,
    array: CValue<QJSValue>
): UByteArray {
    return jsInt8ArrayToKtByteArray(context, array).asUByteArray()
}

@OptIn(ExperimentalForeignApi::class)
private fun jsInt8ArrayToKtByteArray(
    context: CPointer<JSContext>,
    array: CValue<QJSValue>
): ByteArray = memScoped {
    // An array made with subarray(), or laid over a part of a buffer, shares the buffer of the
    // whole. What it shows is the part from its offset on, of its own length.
    val offset = alloc<size_tVar>()
    val length = alloc<size_tVar>()
    val size = alloc<size_tVar>()
    val arrayBuffer = qjs_get_typed_array_buffer(context, array, offset.ptr, length.ptr, null)
    val cBuffer = if (qjs_is_exception(arrayBuffer) == 1) {
        qjs_free_value(context, qjs_get_exception(context))
        null
    } else {
        qjs_get_array_buffer(context, size.ptr, arrayBuffer)
    }
    if (cBuffer == null || offset.value > size.value || length.value > size.value - offset.value) {
        qjs_free_value(context, arrayBuffer)
        qjsError("Cannot read array buffer.")
    }
    try {
        (cBuffer + offset.value.toLong())!!.readBytes(length.value.toInt())
    } finally {
        qjs_free_value(context, arrayBuffer)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun jsArrayToKtList(
    context: CPointer<JSContext>,
    array: CValue<QJSValue>
): List<Any?> = memScoped {
    val length = alloc<int64_tVar>()
    val hasLength = qjs_get_property_str(context, array, "length").use(context) {
        qjs_is_exception(this) != 1 && qjs_to_int64(context, length.ptr, this) == 0
    }
    if (!hasLength) {
        // A Proxy of an array can fail to give its length
        checkContextException(context)
        qjsError("Cannot read the length of the array.")
    }

    if (length.value !in 0..MAX_CONVERTED_ARRAY_LENGTH) {
        qjsError("An array of ${length.value} elements is too large to be converted.")
    }
    // The engine is asked whether it has stack left, because nothing else would ask: a Set, a Map
    // and an object are converted with calls into the engine, which refuses them once the stack
    // it may use is used up, and an array is converted without. The question is one that no
    // script can change the answer of, as it could that of a call.
    if (qjs_check_stack(context) != 0) {
        checkContextException(context)
        qjsError("Cannot convert an array nested this deep.")
    }

    List(length.value.toInt()) {
        qjs_get_property_uint32(context, array, it.toUInt()).use(context) {
            if (this.isTheSameObject(array)) {
                circularRefError()
            }
            toKtValueInside(context)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun jsSetToKtSet(
    context: CPointer<JSContext>,
    set: CValue<QJSValue>
): Set<Any?> {
    val result = mutableSetOf<Any?>()

    val keysFunc = qjs_get_property_str(context, set, "keys")
    val iterator = qjs_call(context, keysFunc, set, 0, null)
    if (qjs_is_exception(iterator) == 1) {
        freeJsValues(context, keysFunc)
        checkContextException(context)
        qjsError("Cannot read the elements of the Set.")
    }
    val nextFunc = qjs_get_property_str(context, iterator, "next")
    try {
        while (true) {
            val entry = qjs_call(context, nextFunc, iterator, 0, null)
            if (qjs_is_exception(entry) == 1) {
                // The engine could not go on, which it says when its stack is used up. A value
                // that is nested deep enough gets there before it gets to the limit of this file
                checkContextException(context)
                qjsError("Cannot read the next element of the Set.")
            }
            try {
                val isDone = qjs_get_property_str(context, entry, "done").use(context) {
                    qjs_to_bool(context, this) == 1
                }
                if (isDone) {
                    break
                }
                qjs_get_property_str(context, entry, "value").use(context) {
                    if (isTheSameObject(set)) {
                        circularRefError()
                    }
                    result.add(toKtValueInside(context))
                }
            } finally {
                qjs_free_value(context, entry)
            }
        }
    } finally {
        freeJsValues(context, nextFunc, iterator, keysFunc)
    }

    return result
}

@OptIn(ExperimentalForeignApi::class)
private fun jsMapToKtMap(
    context: CPointer<JSContext>,
    set: CValue<QJSValue>
): Map<Any?, Any?> {
    val result = mutableMapOf<Any?, Any?>()

    val entriesFunc = qjs_get_property_str(context, set, "entries")
    val iterator = qjs_call(context, entriesFunc, set, 0, null)
    if (qjs_is_exception(iterator) == 1) {
        freeJsValues(context, entriesFunc)
        checkContextException(context)
        qjsError("Cannot read the entries of the Map.")
    }
    val nextFunc = qjs_get_property_str(context, iterator, "next")
    try {
        while (true) {
            val entry = qjs_call(context, nextFunc, iterator, 0, null)
            if (qjs_is_exception(entry) == 1) {
                // See jsSetToKtSet()
                checkContextException(context)
                qjsError("Cannot read the next entry of the Map.")
            }
            try {
                val isDone = qjs_get_property_str(context, entry, "done").use(context) {
                    qjs_to_bool(context, this) == 1
                }
                if (isDone) {
                    break
                }
                qjs_get_property_str(context, entry, "value").use(context) {
                    val key = qjs_get_property_uint32(context, this, 0.toUInt())
                    val value = qjs_get_property_uint32(context, this, 1.toUInt())
                    try {
                        if (key.isTheSameObject(set) || value.isTheSameObject(set)) {
                            circularRefError()
                        }
                        result[key.toKtValueInside(context)] = value.toKtValueInside(context)
                    } finally {
                        freeJsValues(context, value, key)
                    }
                }
            } finally {
                qjs_free_value(context, entry)
            }
        }
    } finally {
        freeJsValues(context, nextFunc, iterator, entriesFunc)
    }

    return result
}

@OptIn(ExperimentalForeignApi::class)
private fun jsObjectToKtJsObject(
    context: CPointer<JSContext>,
    jsObject: CValue<QJSValue>
): JsObject = memScoped {
    // Check circular refs
    val json = qjs_json_stringify(context, jsObject, JsUndefined(), JsUndefined())
    if (qjs_is_exception(json) == 1) {
        val jsError = qjs_get_exception(context)
        val jsErrorTag = JsValueGetNormTag(jsError)
        val error = if (jsErrorTag != JS_TAG_NULL && jsErrorTag != JS_TAG_UNINITIALIZED) {
            jsErrorToKtError(context, jsError)
        } else {
            null
        }
        freeJsValues(context, jsError, json)
        if (error != null) {
            throw error
        }
    } else {
        freeJsValues(context, json)
    }

    val result = mutableMapOf<String, Any?>()

    val props = allocArrayOfPointersTo<JSPropertyEnum>()
    val propLen = alloc<uint32_tVar>()
    val status = qjs_get_own_property_names(
        ctx = context,
        ptab = props,
        plen = propLen.ptr,
        obj = jsObject,
        flags = JS_GPN_STRING_MASK or JS_GPN_SYMBOL_MASK
    )
    if (status < 0) {
        checkContextException(context)
        qjsError("Failed to enumerate object properties.")
    }

    val propsPointer = props.pointed.value
    val count = propLen.value.toInt()
    if (propsPointer != null) {
        var nextAtomToFree = 0
        try {
            for (i in 0..<count) {
                val atom = propsPointer[i].atom
                val jsKey = qjs_atom_to_value(context, atom)
                if (jsKey.isTheSameObject(jsObject)) {
                    freeJsValues(context, jsKey)
                    JS_FreeAtom(context, atom)
                    nextAtomToFree = i + 1
                    continue
                }

                val key = jsKey.use(context) { toKtString(context) }
                if (key == null) {
                    JS_FreeAtom(context, atom)
                    nextAtomToFree = i + 1
                    continue
                }

                val jsValue = qjs_get_property(context, jsObject, atom)
                JS_FreeAtom(context, atom)
                nextAtomToFree = i + 1
                val value = if (jsValue.isTheSameObject(jsObject)) {
                    jsValue.use(context) { toKtString(context) }
                } else if (qjs_is_function(context, jsValue) == 1) {
                    freeJsValues(context, jsValue)
                    "[Function]"
                } else {
                    jsValue.use(context) { toKtValueInside(context) }
                }
                result[key] = value
            }
        } finally {
            for (remaining in nextAtomToFree..<count) {
                JS_FreeAtom(context, propsPointer[remaining].atom)
            }
            js_free(context, propsPointer)
        }
    }

    result.toJsObject()
}

@OptIn(ExperimentalForeignApi::class)
private fun CValue<QJSValue>.isTheSameObject(other: CValue<QJSValue>): Boolean {
    return JsValueGetNormTag(this) == JS_TAG_OBJECT &&
            JsValueGetNormTag(other) == JS_TAG_OBJECT &&
            JsValueGetPtr(this) == JsValueGetPtr(other)
}
