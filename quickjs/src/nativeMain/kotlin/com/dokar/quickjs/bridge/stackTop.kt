package com.dokar.quickjs.bridge

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import quickjs.JSRuntime
import quickjs.JS_UpdateStackTop
import quickjs.qjs_update_stack_limit_if_not_interrupted

/**
 * Updates the stack top and reapplies the thread-capped stack limit (unless interrupted),
 * unless [insideHostCall]: the calling script is still on the stack, and moving the top
 * would give that script the whole stack limit again.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun updateStackTopIfNotInHostCall(
    runtime: CPointer<JSRuntime>?,
    interruptState: COpaquePointer?,
    insideHostCall: Boolean,
) {
    if (!insideHostCall) {
        JS_UpdateStackTop(runtime)
        qjs_update_stack_limit_if_not_interrupted(runtime, interruptState)
    }
}
