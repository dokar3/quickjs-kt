package com.dokar.quickjs.binding

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.converter.typeOfClass
import com.dokar.quickjs.qjsError
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume

/**
 * Define a binding for an instance.
 * Reflection will be used to read fields and call methods, property setters are not supported.
 */
inline fun <reified T> QuickJs.define(
    name: String,
    instance: Any,
    parent: JsObjectHandle = JsObjectHandle.globalThis,
) {
    define(
        name = name,
        type = T::class.java,
        instance = instance,
        parent = parent,
    )
}

/**
 * Define a binding for an instance.
 * Reflection will be used to read fields and call methods, property setters are not supported.
 */
fun <T> QuickJs.define(
    name: String,
    type: Class<T>,
    instance: Any,
    parent: JsObjectHandle = JsObjectHandle.globalThis,
) {
    val fields = type.declaredFields
        .filter { Modifier.isPublic(it.modifiers) }
        .associateBy {
            it.isAccessible = true
            it.name
        }
    val jsFields = fields.values.map(Field::toJsProperty)
    val methods = type.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) }
        .associateBy {
            it.isAccessible = true
            it.name
        }

    val binding = object : ObjectBinding {
        override val properties: List<JsProperty> = jsFields
        override val functions: List<JsFunction> = methods.values.map {
            JsFunction(name = it.name, isAsync = it.canBeCalledAsSuspend())
        }

        override fun getter(name: String): Any? {
            val field = fields[name] ?: throw QuickJsException(
                "Field '$name' not found in instance $instance"
            )
            return field.get(instance)
        }

        override fun setter(name: String, value: Any?) {
            throw QuickJsException("Setters are not available on reflection bindings.")
        }

        override fun invoke(name: String, args: Array<Any?>): Any? {
            val method = methods[name] ?: throw QuickJsException(
                "Method '$name' not found in instance $instance"
            )
            val isSuspend = method.canBeCalledAsSuspend()
            val parameters = convertArguments(method, args, isSuspend)
            try {
                if (!isSuspend) return method.invoke(instance, *parameters)
                invokeAsyncFunction(args) {
                    suspendCancellableCoroutine { continuation ->
                        val ret = method.invoke(instance, *parameters, continuation)
                        if (ret != COROUTINE_SUSPENDED) {
                            continuation.resume(ret)
                        }
                    }
                }
                return null
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        private fun convertArguments(
            method: Method,
            args: Array<Any?>,
            isSuspend: Boolean,
        ): Array<Any?> {
            // Suspend calls receive two promise handles and take a trailing Continuation.
            val offset = if (isSuspend) 2 else 0
            if (args.size < offset) {
                qjsError(
                    "Unexpected internal parameter count: ${args.size}, no promise " +
                            "handles are provided."
                )
            }
            val parameterTypes = method.parameterTypes
            val expected = if (isSuspend) parameterTypes.lastIndex else parameterTypes.size
            val actual = args.size - offset
            if (actual != expected) {
                qjsError(
                    "Parameter count mismatched on method '$name', " +
                            "js: $actual, java: $expected"
                )
            }
            return Array(actual) { index ->
                val targetType = typeOfClass(typeConverters, parameterTypes[index].kotlin)
                typeConverters.castOrConvert<Any?>(args[index + offset], targetType)
            }
        }
    }

    defineBinding(name = name, binding = binding, parent = parent)
}

private fun Field.toJsProperty(): JsProperty = JsProperty(
    name = this.name,
    configurable = true,
    writable = false,
    enumerable = true,
)

internal fun Method.canBeCalledAsSuspend(): Boolean {
    val lastArg = this.parameterTypes.lastOrNull() ?: return false
    return Continuation::class.java.isAssignableFrom(lastArg) &&
            this.returnType == Any::class.java
}
