package com.dokar.quickjs.bridge

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import quickjs.JSRuntime
import quickjs.qjs_update_stack_top

/**
 * Updates the stack top, unless [insideHostCall]: the calling script is still on the stack,
 * and moving the top would give that script the whole stack limit again. [interruptState]
 * keeps the max stack size, which is limited to the stack the current thread has left.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun updateStackTopIfNotInHostCall(
    runtime: CPointer<JSRuntime>?,
    interruptState: COpaquePointer?,
    insideHostCall: Boolean,
) {
    if (!insideHostCall) {
        qjs_update_stack_top(runtime, interruptState)
    }
}
