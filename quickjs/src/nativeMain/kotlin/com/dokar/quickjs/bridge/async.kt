package com.dokar.quickjs.bridge

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.qjsError
import com.dokar.quickjs.util.isPromise
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import quickjs.JSContext
import quickjs.JSPromiseStateEnum
import quickjs.JSRuntime
import quickjs.JS_ExecutePendingJob
import quickjs.JS_FreeAtom
import quickjs.JS_NewAtom
import quickjs.JS_TAG_NULL
import quickjs.JS_TAG_OBJECT
import quickjs.JS_TAG_UNINITIALIZED
import quickjs.JsValueGetNormTag
import quickjs.JsValueGetPtr
import quickjs.QJSValue
import quickjs.qjs_free_value
import quickjs.qjs_get_exception
import quickjs.qjs_get_property_str
import quickjs.qjs_has_property
import quickjs.qjs_is_error
import quickjs.qjs_is_exception
import quickjs.qjs_promise_result
import quickjs.qjs_promise_state

@PublishedApi
@OptIn(ExperimentalForeignApi::class)
internal value class JsPromise(
    private val value: CValue<QJSValue>
) {
    val identity: Long
        get() = JsValueGetPtr(value)!!.toLong()

    fun isPending(context: CPointer<JSContext>): Boolean {
        return qjs_promise_state(context, value) == JSPromiseStateEnum.JS_PROMISE_PENDING
    }

    fun result(context: CPointer<JSContext>): Any? {
        val ctxException = qjs_get_exception(context)
        val ctxExTag = JsValueGetNormTag(ctxException)
        if (ctxExTag != JS_TAG_NULL && ctxExTag != JS_TAG_UNINITIALIZED) {
            ctxException.use(context) {
                if (qjs_is_error(context, this) == 1) {
                    throw jsErrorToKtError(context, this)
                } else {
                    throw QuickJsException(toKtString(context))
                }
            }
        } else {
            qjs_free_value(context, ctxException)
        }

        return when (val state = qjs_promise_state(context, value)) {
            JSPromiseStateEnum.JS_PROMISE_FULFILLED -> {
                qjs_promise_result(context, value).unwrapIfWrapped(context).use(context) {
                    if (isPromise(context)) {
                        when (val retState = qjs_promise_state(context, this)) {
                            JSPromiseStateEnum.JS_PROMISE_PENDING -> STATE_PENDING
                            JSPromiseStateEnum.JS_PROMISE_FULFILLED -> STATE_FULFILLED
                            JSPromiseStateEnum.JS_PROMISE_REJECTED -> STATE_REJECTED
                            else -> qjsError("Unknown promise state: $retState")
                        }
                    } else {
                        toKtValue(context)
                    }
                }
            }

            JSPromiseStateEnum.JS_PROMISE_REJECTED -> {
                qjs_promise_result(context, value).unwrapIfWrapped(context).use(context) {
                    if (qjs_is_error(context, this) == 1) {
                        throw jsErrorToKtError(context, this)
                    } else {
                        throw QuickJsException(toKtString(context))
                    }
                }
            }

            JSPromiseStateEnum.JS_PROMISE_PENDING -> STATE_PENDING

            else -> qjsError("Unknown promise state: $state")
        }
    }

    fun free(context: CPointer<JSContext>) {
        qjs_free_value(context, value)
    }

    companion object {
        private const val STATE_FULFILLED = """Promise { <state>: "fulfilled" }"""
        private const val STATE_REJECTED = """Promise { <state>: "rejected" }"""
        private const val STATE_PENDING = """Promise { <state>: "pending" }"""
    }
}

internal sealed interface ExecuteJobResult {
    data object Success : ExecuteJobResult
    data object NoJobs : ExecuteJobResult
    class Failure(val error: Throwable) : ExecuteJobResult
}

@OptIn(ExperimentalForeignApi::class)
private fun CValue<QJSValue>.unwrapIfWrapped(context: CPointer<JSContext>): CValue<QJSValue> {
    if (JsValueGetNormTag(this) != JS_TAG_OBJECT || this.isPromise(context)) {
        return this
    }
    // The evaluation result is wrapped in {value: ...} if it's not a module eval.
    val atom = JS_NewAtom(context, "value")
    val hasProperty = qjs_has_property(context, this, atom)
    JS_FreeAtom(context, atom)
    if (hasProperty < 0) {
        qjs_free_value(context, this)
        return qjs_get_exception(context)
    }
    if (hasProperty == 1) {
        val valueProp = qjs_get_property_str(context, this, "value")
        if (qjs_is_exception(valueProp) != 1) {
            qjs_free_value(context, this)
            return valueProp
        } else {
            qjs_free_value(context, this)
            return valueProp
        }
    }
    return this
}

@OptIn(ExperimentalForeignApi::class)
internal fun executePendingJob(
    runtime: CPointer<JSRuntime>,
    interruptState: COpaquePointer?,
    insideHostCall: Boolean,
): ExecuteJobResult = memScoped {
    updateStackTopIfNotInHostCall(runtime, interruptState, insideHostCall)
    val ctx = alloc<CPointerVar<JSContext>>()
    val ret = JS_ExecutePendingJob(runtime, ctx.ptr)
    if (ret < 0) {
        val context = ctx.value ?: return@memScoped ExecuteJobResult.Failure(
            QuickJsException("Unknown execute error.")
        )
        val jsError = qjs_get_exception(context)
        val error = jsError.use(context) { jsErrorToKtError(context, this) }
        return ExecuteJobResult.Failure(error)
    } else if (ret == 1) {
        return ExecuteJobResult.Success
    } else {
        return ExecuteJobResult.NoJobs
    }
}
