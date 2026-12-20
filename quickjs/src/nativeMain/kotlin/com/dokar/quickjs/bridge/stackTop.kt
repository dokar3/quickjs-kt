package com.dokar.quickjs.bridge

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import quickjs.JSRuntime
import quickjs.qjs_update_stack_top

/**
 * Updates the stack top, unless [insideHostCall]: the calling script is still on the stack,
 * and moving the top would give that script the whole stack limit again.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun updateStackTopIfNotInHostCall(runtime: CPointer<JSRuntime>?, insideHostCall: Boolean) {
    if (!insideHostCall) {
        qjs_update_stack_top(runtime)
    }
}
