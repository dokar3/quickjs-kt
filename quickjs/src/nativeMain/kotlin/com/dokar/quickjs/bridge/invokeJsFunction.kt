package com.dokar.quickjs.bridge

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.util.allocArrayOf
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.memScoped
import quickjs.JSContext
import quickjs.JS_GetRuntime
import quickjs.JS_HasException
import quickjs.JS_TAG_NULL
import quickjs.JS_TAG_UNINITIALIZED
import quickjs.JsNull
import quickjs.JsValueGetNormTag
import quickjs.QJSValue
import quickjs.qjs_call
import quickjs.qjs_free_value
import quickjs.qjs_get_exception

/**
 * Calls [func] with [args].
 *
 * Throws if an argument cannot be passed to JavaScript, in which case [func] is not called.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun CPointer<JSContext>.invokeJsFunction(
    func: CValue<QJSValue>,
    args: Array<Any?>,
    insideHostCall: Boolean,
): Unit = memScoped {
    val context = this@invokeJsFunction

    updateStackTop(JS_GetRuntime(context), insideHostCall)

    val jsArgs = Array(args.size) { JsNull() }
    for (i in jsArgs.indices) {
        try {
            jsArgs[i] = args[i].toJsValue(context)
            throwPendingException(context)
        } catch (e: Throwable) {
            // What the conversion left in the context must not be taken for the error of
            // whatever runs there next
            qjs_free_value(context, qjs_get_exception(context))
            for (j in 0..i) {
                qjs_free_value(context, jsArgs[j])
            }
            throw e
        }
    }

    val argv = allocArrayOf(*jsArgs)

    val result = qjs_call(
        ctx = context,
        func_obj = func,
        this_obj = JsNull(),
        argc = jsArgs.size,
        argv = argv,
    )

    jsArgs.forEach { qjs_free_value(context, it) }

    qjs_free_value(context, result)
}

/**
 * Throws the exception QuickJS left in [context], if any. Running out of memory leaves one
 * without a Kotlin exception, and it is a bare null when there is no memory for an error either.
 */
@OptIn(ExperimentalForeignApi::class)
private fun throwPendingException(context: CPointer<JSContext>) {
    if (JS_HasException(context) == 0) return
    throw takePendingException(context)
}

/**
 * Takes the exception QuickJS left in [context] out of it, as a Kotlin exception. It is a bare
 * null when the engine had no memory for an error either.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun takePendingException(context: CPointer<JSContext>): Throwable {
    return qjs_get_exception(context).use(context) {
        val tag = JsValueGetNormTag(this)
        if (tag == JS_TAG_NULL || tag == JS_TAG_UNINITIALIZED) {
            QuickJsException("InternalError: out of memory")
        } else {
            jsErrorToKtError(context, this)
        }
    }
}
